/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
 * Copyright 2024 - 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
 *
 * This file is part of PowerFolder.
 *
 * PowerFolder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation.
 *
 * PowerFolder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with PowerFolder. If not, see <http://www.gnu.org/licenses/>.
 *
 */
package de.dal33t.powerfolder.transfer;


import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.StreamUtils;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the script execution ability of PowerFolder.
 * <P>
 * #1538
 * <P>
 * http://www.powerfolder.com/wiki/Script_execution
 *
 * @author sprajc
 */
public class ScriptExecuteTest extends TwoControllerTestCase {
    private Path outputFile;
    private Path testScript;
    private Set<Long> processesBefore;

    @BeforeEach
    protected void setUp() throws Exception {
        processesBefore = ProcessHandle.current().descendants().map(ProcessHandle::pid).collect(Collectors.toSet());
        super.setUp();
        connectBartAndLisa();
        joinTestFolder(SyncProfile.AUTOMATIC_DOWNLOAD);
        getFolderAtLisa().setDownloadScript(createTestScript());
    }

    @AfterEach
    protected void tearDown() throws Exception {
        Throwable tearDownFailure = null;
        try {
            super.tearDown();
        } catch (Exception | Error e) {
            tearDownFailure = e;
        }
        // Processes first: a running script may keep its .bat open
        List<String> survivors = endScriptProcesses();
        deleteTempFile(testScript);
        deleteTempFile(outputFile);
        if (!survivors.isEmpty()) {
            AssertionError error = new AssertionError("Script processes did not end: " + survivors);
            if (tearDownFailure != null) {
                error.addSuppressed(tearDownFailure);
            }
            throw error;
        }
        if (tearDownFailure instanceof Exception e) {
            throw e;
        } else if (tearDownFailure != null) {
            throw (Error) tearDownFailure;
        }
    }

    private static void deleteTempFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            file.toFile().deleteOnExit();
        }
    }

    /**
     * Ends the script processes this test started and returns those that did not end. A script left waiting (the
     * broken one) would keep its working directory, the test's, in use after the JVM ends.
     */
    private List<String> endScriptProcesses() throws InterruptedException {
        List<ProcessHandle> started = ProcessHandle.current().descendants()
            .filter(p -> !processesBefore.contains(p.pid())).collect(Collectors.toList());
        started.forEach(ProcessHandle::destroyForcibly);
        List<String> survivors = new ArrayList<>();
        for (ProcessHandle process : started) {
            try {
                process.onExit().get(10, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException e) {
                survivors.add(process.pid() + " " + process.info().command().orElse("") + " (" + e + ")");
            }
        }
        return survivors;
    }

    @Test
    public void testExecuteAfterDownloadMutli() throws Exception {
        for (int i = 0; i < 15; i++) {
            testExecuteAfterDownload();
            tearDown();
            setUp();
        }
    }

    @Test
    public void testExecuteAfterDownload() throws IOException {
        assertEquals(0, Files.size(outputFile));
        Path f = TestHelper.createRandomFile(getFolderAtBart()
            .getLocalBase().resolve("subdir1"));
        scanFolder(getFolderAtBart());
        FileInfo fInfo = getFolderAtBart().getKnownFiles().iterator().next();
        assertFileMatch(f, fInfo, getContollerBart());

        TestHelper.waitForCondition(60, new ConditionWithMessage() {
            public boolean reached() {
                try {
                    return Files.size(outputFile) > 0;
                } catch (IOException ioe) {
                    return false;
                }
            }

            public String message() {
                try {
                    InputStream in = Files.newInputStream(outputFile);
                    String content = new String(StreamUtils
                        .readIntoByteArray(in));
                    in.close();
                    return "Output file does contain: '" + content + "'";
                } catch (Exception e) {
                    e.printStackTrace();
                    return "Error reading output file: " + e;
                }
            }
        });
        assertTrue(Files.size(outputFile) > 0);
        InputStream in = Files.newInputStream(outputFile);
        String content = new String(StreamUtils.readIntoByteArray(in));
        in.close();

        Path fLisa = fInfo
            .getDiskFile(getContollerLisa().getFolderRepository());
        assertNotNull(fInfo);
        assertTrue(Files.exists(fLisa));

        // Content of output file should contain name with full path info of
        // downloaded file
        String expected = fLisa.toAbsolutePath().toString();
        expected += " ";
        expected += fLisa.getParent();
        expected += " ";
        expected += getFolderAtLisa().getLocalBase().toAbsolutePath().toString();
        expected += " Bart";

        assertEquals(expected, content.trim());
    }

    @Test
    public void testMultiDownloadExecute() throws IOException {
        assertEquals(0, Files.size(outputFile));
        int nFiles = 20;
        List<Path> testFiles = new ArrayList<Path>();
        for (int i = 0; i < nFiles; i++) {
            Path f = TestHelper.createRandomFile(getFolderAtBart()
                .getLocalBase().resolve("subdir1"));
            testFiles.add(f);
        }

        scanFolder(getFolderAtBart());
        assertEquals(nFiles, getFolderAtBart().getKnownFiles().size());

        TestHelper.waitForCondition(60, new ConditionWithMessage() {
            public boolean reached() {
                try {
                    InputStream in = Files.newInputStream(outputFile);
                    String content = new String(StreamUtils
                        .readIntoByteArray(in));
                    in.close();
                    for (Path file : testFiles) {
                        if (!content.contains(file.getFileName().toString())) {
                            return false;
                        }
                    }
                    return true;
                } catch (IOException ioe) {
                    return false;
                }
            }

            public String message() {
                try {
                    InputStream in = Files.newInputStream(outputFile);
                    String content = new String(StreamUtils
                        .readIntoByteArray(in));
                    in.close();
                    return "Output file does contain: '" + content + "'";
                } catch (Exception e) {
                    e.printStackTrace();
                    return "Error reading output file: " + e;
                }
            }
        });

        assertTrue(Files.size(outputFile) > 0);
        InputStream in = Files.newInputStream(outputFile);
        String content = new String(StreamUtils.readIntoByteArray(in));
        in.close();

        for (Path file : testFiles) {
            assertTrue( content.contains(file.getFileName().toString()),
                "Content file did not contain filename " + file.getFileName().toString()
                    + ":\n" + content);
        }
        System.out.println(content);
    }

    @Test
    public void testExecuteBrokenScript() throws IOException {
        getFolderAtLisa().setDownloadScript(createBrokenScript());
        assertEquals(0, Files.size(outputFile));
        Path f = TestHelper.createRandomFile(getFolderAtBart()
            .getLocalBase().resolve("subdir1"));
        scanFolder(getFolderAtBart());
        FileInfo fInfo = getFolderAtBart().getKnownFiles().iterator().next();
        assertFileMatch(f, fInfo, getContollerBart());

        TestHelper.waitForCondition(3, new ConditionWithMessage() {
            public boolean reached() {
                return getContollerLisa().getTransferManager()
                    .countCompletedDownloads() == 1;
            }

            public String message() {
                return "Lisa did not complete the download in time: "
                    + getContollerLisa().getTransferManager()
                        .countCompletedDownloads();
            }
        });
    }

    private String createTestScript() throws IOException {
        testScript = Files.createTempFile("script", ".bat");
        outputFile = Files.createTempFile("output", ".txt");
        byte[] content;
        String cmdLine;
        String params = "$file $path $folderpath $sources";

        if (OSUtil.isWindowsSystem()) {
            content = ("echo %1 %2 %3 %4 %5 >>" + outputFile.toAbsolutePath().toString() + "\nexit")
                .getBytes();
            // No "start": the script stays a child of this JVM, so the auto-kill and tearDown can end it
            cmdLine = "cmd /C " + testScript.toAbsolutePath() + ' ' + params;
        } else {
            content = ("echo $* >>\"" + outputFile.toAbsolutePath().toString() + '"')
                .getBytes();
            cmdLine = "sh " + testScript.toAbsolutePath().toString() + ' ' + params;
        }
        PathUtils.copyFromStreamToFile(new ByteArrayInputStream(content),
            testScript);

        return cmdLine;

    }

    private String createBrokenScript() throws IOException {
        testScript = Files.createTempFile("script", ".bat");
        outputFile = Files.createTempFile("output", ".txt");
        byte[] content;
        String cmdLine;
        String params = "$file $path $folderpath $sources";

        if (OSUtil.isWindowsSystem()) {
            content = ("echo %1 %2 %3 %4 %5 >>" + outputFile.toAbsolutePath().toString() + "\npause")
                .getBytes();
            // No "start": the script stays a child of this JVM, so the auto-kill and tearDown can end it
            cmdLine = "cmd /C " + testScript.toAbsolutePath() + ' ' + params;
        } else {
            content = ("echo $* >>\"" + outputFile.toAbsolutePath().toString() + "\"\nread -p \"Press any key ...\"")
                .getBytes();
            cmdLine = "sh " + testScript.toAbsolutePath().toString() + ' ' + params;
        }
        PathUtils.copyFromStreamToFile(new ByteArrayInputStream(content),
            testScript);

        return cmdLine;

    }
}
