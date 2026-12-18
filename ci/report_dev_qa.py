#!/usr/bin/env python3
"""Post the test result of a scheduled pipeline to Slack #dev-qa (INT-2084).

Runs as the last job (stage .post) of scheduled pipelines. Reads the pipeline's test
report summary and job states from the GitLab API and posts one message to a Slack
Incoming Webhook. Python standard library only.

Required CI/CD variables (masked, never in the repository):
  REPORTER_API_TOKEN     project access token with scope read_api (role Reporter)
                         (REPORT_API_TOKEN is accepted as well)
  SLACK_WEBHOOK_DEV_QA   Slack Incoming Webhook URL of #dev-qa
Optional:
  REPORT_TEST_STAGE      stage whose jobs are reported (default: test)
  REPORT_WAIT_SECONDS    max. wait for GitLab to finish parsing the JUnit reports (default: 600)
  DRY_RUN=1              print the message instead of posting it
"""

import json
import os
import sys
import time
import urllib.error
import urllib.request

API = os.environ.get("CI_API_V4_URL", "")
PROJECT_ID = os.environ.get("CI_PROJECT_ID", "")
PROJECT_NAME = os.environ.get("CI_PROJECT_NAME", "project")
PROJECT_URL = os.environ.get("CI_PROJECT_URL", "")
PIPELINE_ID = os.environ.get("CI_PIPELINE_ID", "")
PIPELINE_URL = os.environ.get("CI_PIPELINE_URL", "")
REF = os.environ.get("CI_COMMIT_REF_NAME", "?")
TITLE = os.environ.get("CI_COMMIT_TITLE", "")
TOKEN = os.environ.get("REPORT_API_TOKEN") or os.environ.get("REPORTER_API_TOKEN", "")
WEBHOOK = os.environ.get("SLACK_WEBHOOK_DEV_QA", "")
TEST_STAGE = os.environ.get("REPORT_TEST_STAGE", "test")
WAIT_SECONDS = int(os.environ.get("REPORT_WAIT_SECONDS", "600"))
DRY_RUN = os.environ.get("DRY_RUN", "") == "1"
MAX_FAILED_LISTED = 10


def api_get(path):
    req = urllib.request.Request(f"{API}{path}", headers={"PRIVATE-TOKEN": TOKEN})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def pct(success, total, skipped):
    executed = total - skipped
    if executed <= 0:
        return "n/a"
    value = 100.0 * success / executed
    return "100 %" if success == executed else f"{value:.2f} %"


def wait_for_summary(test_job_names):
    """GitLab parses JUnit reports asynchronously: wait until every finished test job
    with a report is in the summary and the numbers are stable."""
    deadline = time.time() + WAIT_SECONDS
    last = None
    while True:
        summary = api_get(f"/projects/{PROJECT_ID}/pipelines/{PIPELINE_ID}/test_report_summary")
        names = {s.get("name") for s in summary.get("test_suites", [])}
        key = json.dumps(summary.get("total", {}), sort_keys=True)
        if test_job_names <= names and key == last:
            return summary
        if time.time() >= deadline:
            return summary
        last = key
        time.sleep(30)


def failed_cases():
    """Names and first message line of failed/errored tests (only fetched if needed)."""
    report = api_get(f"/projects/{PROJECT_ID}/pipelines/{PIPELINE_ID}/test_report")
    result = []
    for suite in report.get("test_suites", []):
        for case in suite.get("test_cases", []):
            if case.get("status") in ("failed", "error"):
                msg = (case.get("system_output") or "").strip().splitlines()
                first = msg[0][:200] if msg else ""
                name = f"{case.get('classname', '')}.{case.get('name', '')}".strip(".")
                result.append((suite.get("name", "?"), name, first))
    return result


def build_message(summary, jobs, failures):
    total = summary.get("total", {})
    count = total.get("count", 0)
    failed = total.get("failed", 0)
    errors = total.get("error", 0)
    skipped = total.get("skipped", 0)
    success = total.get("success", 0)

    test_jobs = [j for j in jobs if j.get("stage") == TEST_STAGE]
    not_ok = [j for j in test_jobs if j.get("status") != "success"]
    suites = {s.get("name"): s for s in summary.get("test_suites", [])}

    if failed or errors:
        icon = ":x:"
    elif not_ok or count == 0:
        icon = ":warning:"
    else:
        icon = ":white_check_mark:"

    lines = [
        f"*{PROJECT_NAME}: {pct(success, count, skipped)} "
        f"({count} Tests, {failed} Failures, {errors} Errors, {skipped} Skipped)* {icon}",
        f"Scheduled Pipeline {PIPELINE_ID} auf `{REF}`" + (f" – {TITLE}" if TITLE else ""),
        "",
    ]
    for job in sorted(test_jobs, key=lambda j: j.get("name", "")):
        name = job.get("name", "?")
        status = job.get("status", "?")
        suite = suites.get(name)
        if suite and suite.get("total_count", 0):
            s_count = suite.get("total_count", 0)
            s_skip = suite.get("skipped_count", 0)
            lines.append(
                f"• {name}: {s_count} Tests, {suite.get('failed_count', 0)} Failures, "
                f"{suite.get('error_count', 0)} Errors, {s_skip} Skipped – "
                f"{pct(suite.get('success_count', 0), s_count, s_skip)}"
                + ("" if status == "success" else f" (Job: {status})")
            )
        else:
            lines.append(f"• {name}: kein Testergebnis (Job: {status})")

    if failures:
        lines += ["", "*Fehlgeschlagene Tests:*"]
        for suite_name, case, first in failures[:MAX_FAILED_LISTED]:
            lines.append(f"• [{suite_name}] {case}" + (f": {first}" if first else ""))
        if len(failures) > MAX_FAILED_LISTED:
            lines.append(f"• … und {len(failures) - MAX_FAILED_LISTED} weitere")

    lines += [
        "",
        f"*Pipeline:* <{PIPELINE_URL}|{PROJECT_NAME}/pipelines/{PIPELINE_ID}>",
        f"*Test report:* <{PROJECT_URL}/-/pipelines/{PIPELINE_ID}/test_report|test_report>",
    ]
    return "\n".join(lines)


def post(text):
    if DRY_RUN:
        print(text)
        return
    data = json.dumps({"text": text}).encode("utf-8")
    req = urllib.request.Request(WEBHOOK, data=data, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        if resp.status != 200:
            raise RuntimeError(f"Slack answered HTTP {resp.status}")


def main():
    missing = [n for n, v in (("CI_API_V4_URL", API), ("CI_PROJECT_ID", PROJECT_ID),
                              ("CI_PIPELINE_ID", PIPELINE_ID), ("REPORTER_API_TOKEN", TOKEN))
               if not v]
    if not DRY_RUN and not WEBHOOK:
        missing.append("SLACK_WEBHOOK_DEV_QA")
    if missing:
        print("Missing variables: " + ", ".join(missing), file=sys.stderr)
        return 1

    jobs = api_get(f"/projects/{PROJECT_ID}/pipelines/{PIPELINE_ID}/jobs?per_page=100&include_retried=false")
    # test jobs that uploaded a JUnit report - only these can appear in the summary
    with_junit = {j["name"] for j in jobs
                  if j.get("stage") == TEST_STAGE
                  and any(a.get("file_type") == "junit" for a in j.get("artifacts", []))}
    summary = wait_for_summary(with_junit)
    total = summary.get("total", {})
    failures = failed_cases() if (total.get("failed", 0) or total.get("error", 0)) else []
    post(build_message(summary, jobs, failures))
    print("Report posted." if not DRY_RUN else "(dry run)")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except urllib.error.HTTPError as exc:
        print(f"HTTP error {exc.code} for {exc.url}", file=sys.stderr)
        sys.exit(1)
