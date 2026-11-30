package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * INT-1980: The log of refused entries inside the system directory of a folder. The refusal itself happens where it
 * is decided - this only keeps the log readable: a member sends its file list again on every connect, so the same
 * entries are refused in bursts. One WARNING per folder, member and kind with the count and the first paths, after
 * that a summary at most once an hour; every single refusal at FINE.
 */
public final class SystemSubDirRefusals {

    private static final Logger LOG = Logger.getLogger(SystemSubDirRefusals.class.getName());
    static final int MAX_PATHS = 5;
    static final int MAX_PATH_LENGTH = 120;
    static final int MAX_KEYS = 1000;
    static final long SUMMARY_INTERVAL_MS = TimeUnit.HOURS.toMillis(1);

    private static final Map<String, Counter> COUNTERS = new ConcurrentHashMap<>();

    private static final class Counter {
        private long lastWarning;
        private long notWarned;
    }

    private SystemSubDirRefusals() {
    }

    /**
     * @param folder  the folder
     * @param member  the member that sent or asked for the entries, or null (a local scan, a download)
     * @param kind    what was refused, e.g. "storing", "deletion", "upload"
     * @param files   the refused entries
     */
    public static void refused(FolderInfo folder, Member member, String kind, Collection<? extends FileInfo> files) {
        refused(folder, member != null ? member.getId() : null,
            member != null ? member.getNick() + " / " + member.getAccountInfo() : null, kind, files);
    }

    /**
     * @param folder   the folder
     * @param whoId    the member's id, or null for a refusal without a member (a local scan, a download)
     * @param whoText  how the member appears in the log, or null
     * @param kind     what was refused, e.g. "storing", "deletion", "upload"
     * @param files    the refused entries
     */
    public static void refused(FolderInfo folder, String whoId, String whoText, String kind,
        Collection<? extends FileInfo> files)
    {
        refused(folder, whoId, whoText, kind, files, System.currentTimeMillis());
    }

    /** @return the WARNING written, null if only at FINE */
    static String refused(FolderInfo folder, String whoId, String whoText, String kind,
        Collection<? extends FileInfo> files, long now)
    {
        if (files == null || files.isEmpty()) {
            return null;
        }
        String key = (folder != null ? folder.getId() : "-") + '|' + whoId + '|' + kind;
        if (COUNTERS.size() >= MAX_KEYS && !COUNTERS.containsKey(key)) {
            // Bounded: first the pairs quiet for an hour, only a flood of members starts over
            COUNTERS.values().removeIf(c -> now - c.lastWarning >= SUMMARY_INTERVAL_MS);
            if (COUNTERS.size() >= MAX_KEYS) {
                COUNTERS.clear();
            }
        }
        Counter counter = COUNTERS.computeIfAbsent(key, k -> new Counter());
        String from = whoText != null ? " from " + whoText : "";
        String line;
        synchronized (counter) {
            if (counter.lastWarning == 0) {
                line = folder + ": Refused " + kind + " of " + entries(files.size()) + " inside the system directory"
                    + from + ", e.g. " + paths(files) + " - further refusals of the same kind summarised hourly";
            } else if (now - counter.lastWarning >= SUMMARY_INTERVAL_MS) {
                long count = counter.notWarned + files.size();
                line = folder + ": Refused " + kind + " of another " + entries(count) + " inside the system directory"
                    + from + " since the last report, e.g. " + paths(files);
            } else {
                counter.notWarned += files.size();
                line = null;
            }
            if (line != null) {
                counter.lastWarning = now;
                counter.notWarned = 0;
            }
        }
        if (line != null) {
            LOG.warning(line);
        } else if (LOG.isLoggable(Level.FINE)) {
            LOG.fine(folder + ": Refused " + kind + " of " + files.size() + " entries inside the system directory"
                + from + ": " + paths(files));
        }
        return line;
    }

    private static String entries(long count) {
        return count + (count == 1 ? " entry" : " entries");
    }

    /** The first relative paths, without control characters and cut to a sane length */
    static String paths(Collection<? extends FileInfo> files) {
        String listed = files.stream().limit(MAX_PATHS).map(SystemSubDirRefusals::path)
            .collect(Collectors.joining(", "));
        return files.size() > MAX_PATHS ? listed + ", ..." : listed;
    }

    private static String path(FileInfo fInfo) {
        // Control, format (bidi) and line separator characters would forge or hide log lines
        String name = String.valueOf(fInfo.getRelativeName()).replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "_");
        return name.length() > MAX_PATH_LENGTH ? name.substring(0, MAX_PATH_LENGTH) + "..." : name;
    }

    /** For tests */
    static void reset() {
        COUNTERS.clear();
    }
}
