package de.dal33t.powerfolder.folder;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.disk.ScanResult.ResultState;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PFC-3661: A directory replaced by a file on one side becomes that file on the other side. The download of the file
 * does not try to delta-match against the directory (which failed and was requested again forever), and the content
 * of the directory ends in the archive.
 */
public class DirectoryReplacedByFileTest extends TwoControllerTestCase {

    private static final String NAME = "test.jpg";

    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        ConfigurationEntry.FOLDER_WATCHER_ENABLED.setValue(getContollerBart(), false);
        ConfigurationEntry.FOLDER_WATCHER_ENABLED.setValue(getContollerLisa(), false);
        // Delta matching is what tripped over the directory
        ConfigurationEntry.USE_DELTA_ON_LAN.setValue(getContollerBart(), true);
        ConfigurationEntry.USE_DELTA_ON_LAN.setValue(getContollerLisa(), true);
        connectBartAndLisa();
        // No own scans (every minute without watcher): a scan of Lisa would sync her unscanned content to Bart
        joinTestFolder(SyncProfile.SCAN_EVERY_24_HOURS);
        // The first scan after the join comes from the maintenance, up to a second later: done before the test starts
        TestHelper.waitForCondition(10, () -> getFolderAtBart().getLastScanResultState() == ResultState.SCANNED
            && getFolderAtLisa().getLastScanResultState() == ResultState.SCANNED);
    }

    @Test
    public void directoryBecomesTheNewerFile() throws Exception {
        Path dirBart = getFolderAtBart().getLocalBase().resolve(NAME);
        Path innerBart = TestHelper.createTestFile(getFolderAtBart().getLocalBase(), NAME + "/inner.txt",
            "Content of the file inside the directory".getBytes());
        scanFolder(getFolderAtBart());

        Path dirLisa = getFolderAtLisa().getLocalBase().resolve(NAME);
        Path innerLisa = dirLisa.resolve("inner.txt");
        TestHelper.waitForCondition(20, () -> Files.isRegularFile(innerLisa));

        // Replace the directory by a file, large enough for delta transfers
        Files.delete(innerBart);
        Files.delete(dirBart);
        TestHelper.waitMilliSeconds(1500);
        Path fileBart = TestHelper.createRandomFile(getFolderAtBart().getLocalBase(), NAME);
        Files.write(fileBart, new byte[256 * 1024], java.nio.file.StandardOpenOption.APPEND);
        scanFolder(getFolderAtBart());
        FileInfo fInfoBart = getFolderAtBart().getFile(FileInfoFactory.lookupInstance(getFolderAtBart(), fileBart));
        assertTrue(fInfoBart.isFile(), fInfoBart.toDetailString());

        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return Files.isRegularFile(dirLisa);
            }

            @Override
            public String message() {
                return "Directory at Lisa not replaced by the file: " + dirLisa + ", directory? "
                    + Files.isDirectory(dirLisa);
            }
        });
        assertTrue(TestHelper.compareFiles(fileBart, dirLisa));
        FileInfo fInfoLisa = getFolderAtLisa().getFile(fInfoBart);
        assertTrue(fInfoLisa.isFile(), fInfoLisa.toDetailString());
        assertFalse(fInfoLisa.isDeleted(), fInfoLisa.toDetailString());

        FileInfo innerInfo = FileInfoFactory.lookupInstance(getFolderAtLisa().getInfo(), NAME + "/inner.txt");
        assertEquals(1, getFolderAtLisa().getFileArchiver().getArchivedFilesInfos(innerInfo).size(),
            "Content of the replaced directory in the archive");
    }

    /**
     * Content the folder does not know (not scanned yet) would be lost without a trace: the directory stays, and the
     * file is not downloaded at all instead of again and again.
     */
    @Test
    public void directoryWithUnknownContentStays() throws Exception {
        Path innerBart = TestHelper.createTestFile(getFolderAtBart().getLocalBase(), NAME + "/inner.txt",
            "Content of the file inside the directory".getBytes());
        scanFolder(getFolderAtBart());
        Path dirLisa = getFolderAtLisa().getLocalBase().resolve(NAME);
        TestHelper.waitForCondition(20, () -> Files.isRegularFile(dirLisa.resolve("inner.txt")));
        // Lisa does not scan, so she does not know this one
        Path unknown = TestHelper.createTestFile(dirLisa, "unknown.txt", "Not scanned yet".getBytes());

        Files.delete(innerBart);
        Files.delete(innerBart.getParent());
        TestHelper.waitMilliSeconds(1500);
        Path fileBart = TestHelper.createRandomFile(getFolderAtBart().getLocalBase(), NAME);
        scanFolder(getFolderAtBart());
        FileInfo fInfoBart = getFolderAtBart().getFile(FileInfoFactory.lookupInstance(getFolderAtBart(), fileBart));
        assertTrue(fInfoBart.isFile(), fInfoBart.toDetailString());

        int completed = getContollerLisa().getTransferManager().countCompletedDownloads();
        TestHelper.waitMilliSeconds(5000);
        assertTrue(Files.isDirectory(dirLisa), "Directory kept");
        assertTrue(Files.isRegularFile(unknown), "Unknown content kept");
        assertFalse(getFolderAtLisa().isReplaceableByFile(fInfoBart));
        assertFalse(getContollerLisa().getTransferManager().isDownloading(fInfoBart), "No download of the file");
        assertEquals(completed, getContollerLisa().getTransferManager().countCompletedDownloads());
    }
}
