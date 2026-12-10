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
 */
package de.dal33t.powerfolder.folder;


import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

import de.dal33t.powerfolder.disk.FileArchiver;
import de.dal33t.powerfolder.disk.FileArchiverImpl;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.test.Condition;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;
import static org.junit.jupiter.api.Assertions.*;

public class FileArchiverTest extends TwoControllerTestCase {
    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        deleteTestFolderContents();
        connectBartAndLisa();
        // Join on testfolder
        joinTestFolder(SyncProfile.AUTOMATIC_DOWNLOAD);
        TestHelper.waitMilliSeconds(500);
    }

    @Test
    public void testCopyOrMoveFileArchiver() throws IOException {
        Folder fb = getFolderAtBart();
        Path tb = TestHelper.createRandomFile(fb.getLocalBase(), 1024);

        scanFolder(fb);
        TestHelper.waitMilliSeconds(3000);

        FileInfo fib = fb.getKnownFiles().iterator().next();

        Path archive = fb.getSystemSubDir().resolve("archive");
        Files.createDirectories(archive);
        FileArchiver fa = new FileArchiverImpl(archive,
            getContollerBart().getMySelf().getInfo());
        try {
            fa.archive(fib, tb, false);
        } catch (IOException e) {
            fail(e.toString());
        }

        Path expected = fb.getSystemSubDir().resolve("archive");
        expected = expected.resolve(
            fib.getRelativeName().replace(".", "_K_" + fib.getVersion() + "."));
        assertTrue(Files.exists(expected));
        assertEquals(Files.getLastModifiedTime(expected).toMillis(),
            fib.getModifiedDate().getTime());

        FileInfo fia = fa.getArchivedFilesInfos(fib).get(0);
        assertEquals(fib.getRelativeName(), fia.getRelativeName());
    }

    /**
     * The version marker belongs to the file, not to a directory on the way. A file without an
     * extension below a directory whose name carries a dot put the _K_n into the DIRECTORY name,
     * so every version got a directory of its own and the archived file carried no marker at all:
     * the versions were not listed, not restorable, and the nightly maintenance skipped them for
     * good with "File not in archive".
     */
    @Test
    public void testArchiveFileWithoutExtensionBelowDottedDirectory() throws IOException {
        Folder fb = getFolderAtBart();
        Path dir = Files.createDirectories(fb.getLocalBase().resolve("2. Facharbeitsgruppe"));
        Path tb = TestHelper.createRandomFile(dir, "Betriebsartenliste");

        scanFolder(fb);
        TestHelper.waitMilliSeconds(3000);

        FileInfo fib = fb.getKnownFiles().iterator().next();
        assertEquals("2. Facharbeitsgruppe/Betriebsartenliste", fib.getRelativeName());

        Path archive = fb.getSystemSubDir().resolve("archive");
        Files.createDirectories(archive);
        FileArchiver fa = new FileArchiverImpl(archive, getContollerBart().getMySelf().getInfo());
        fa.archive(fib, tb, false);

        Path expected = archive.resolve("2. Facharbeitsgruppe")
            .resolve("Betriebsartenliste_K_" + fib.getVersion());
        assertTrue(Files.exists(expected), "Not archived at " + expected);

        List<FileInfo> versions = fa.getArchivedFilesInfos(fib);
        assertEquals(1, versions.size());
        assertEquals(fib.getRelativeName(), versions.get(0).getRelativeName());
    }

    @Test
    public void testBackupOnDownload() {
        final Folder fb = getFolderAtBart();

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);

        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });

        FileInfo fib = fb.getKnownFiles().iterator().next();
        Path eBart = fb.getSystemSubDir().resolve("archive");
        eBart = eBart.resolve(
            fib.getRelativeName().replace(".", "_K_" + fib.getVersion() + "."));
        Path eLisa = fl.getSystemSubDir().resolve("archive");
        eLisa = eLisa.resolve(
            fib.getRelativeName().replace(".", "_K_" + fib.getVersion() + "."));

        TestHelper.waitMilliSeconds(3000);
        modLisaFile(tl, fib);

        assertTrue(Files.exists(eBart));
        assertFalse(Files.exists(eLisa));
    }

    @Test
    public void testLimitedVersions() {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(3);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);

        scanFolder(fl);

        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }

            public String message() {
                return "Known files: " + fb.getKnownFiles();
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();

        for (int i = 0; i < 4; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }

        Path ver[] = new Path[4];
        Path archdir = fb.getSystemSubDir().resolve("archive");
        for (int i = 0; i < ver.length; i++) {
            ver[i] = archdir
                .resolve(fib.getRelativeName().replace(".", "_K_" + i + "."));
        }

        // PFC-3679: versions over the limit are deleted by the flush of the persister
        fb.getFileArchiver().flush();
        assertFalse(Files.exists(ver[0]));
        assertTrue(Files.exists(ver[1]));

        TestHelper.waitMilliSeconds(2100);
        modLisaFile(tl, fib);
        fb.getFileArchiver().flush();
        assertFalse(Files.exists(ver[1]));
        assertTrue(Files.exists(ver[2]));

        fb.setArchiveVersions(5);
        modLisaFile(tl, fib);
        fb.getFileArchiver().flush();
        assertTrue(Files.exists(ver[2]));

        modLisaFile(tl, fib);
        fb.getFileArchiver().flush();
        assertTrue(Files.exists(ver[2]));

        modLisaFile(tl, fib);
        fb.getFileArchiver().flush();
        assertFalse(Files.exists(ver[2]));
        assertTrue(Files.exists(ver[3]));
    }

    @Test
    public void testChangeVersionsPerFile() {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(3);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);

        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();
        assertEquals(0, fb.getFileArchiver().getSize());

        Path ver[] = new Path[5];
        for (int i = 0; i < ver.length; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }
        Path archdir = fb.getSystemSubDir().resolve("archive");
        for (int i = 0; i < ver.length; i++) {
            ver[i] = archdir
                .resolve(fib.getRelativeName().replace(".", "_K_" + i + "."));
        }
        assertEquals(0, fl.getFileArchiver().getSize());
        fb.getFileArchiver().flush();
        assertFalse(Files.exists(ver[0]));
        assertFalse(Files.exists(ver[1]));
        assertTrue(Files.exists(ver[2]));
        assertTrue(Files.exists(ver[3]));
        assertTrue(Files.exists(ver[4]));

        fb.setArchiveVersions(1);
        fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(), getContollerBart().getMySelf().getAccountInfo());
        assertTrue(fb.getFileArchiver().getSize() > 0);
        assertFalse(Files.exists(ver[0]));
        assertFalse(Files.exists(ver[1]));
        assertFalse(Files.exists(ver[2]));
        assertFalse(Files.exists(ver[3]));
        assertTrue(Files.exists(ver[4]));

        fb.setArchiveVersions(0);
        fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(), getContollerBart().getMySelf().getAccountInfo());
        assertEquals(0, fb.getFileArchiver().getSize());
        assertFalse(Files.exists(ver[0]));
        assertFalse(Files.exists(ver[1]));
        assertFalse(Files.exists(ver[2]));
        assertFalse(Files.exists(ver[3]));
        assertFalse(Files.exists(ver[4]));
    }

    @Test
    public void testUnlimitedFileArchive() throws IOException {
        int nVersion = 6;
        getFolderAtBart().setArchiveVersions(-1);

        Path f = TestHelper.createRandomFile(getFolderAtLisa().getLocalBase());
        scanFolder(getFolderAtLisa());
        FileInfo fInfo = getFolderAtLisa().getKnownFiles().iterator().next();
        TestHelper.waitMilliSeconds(2100);
        modLisaFile(f, fInfo);

        FileArchiver aBart = getFolderAtBart().getFileArchiver();
        for (int i = 0; i < nVersion - 1; i++) {
            TestHelper.waitMilliSeconds(2100);
            assertEquals(i + 2, modLisaFile(f, fInfo).getVersion());
            assertTrue(
                aBart.getArchivedFilesInfos(fInfo).size() > 0,
                "Archived versions not found. Got: "
                    + aBart.getArchivedFilesInfos(fInfo));
        }
        assertTrue(getFolderAtBart().getFileArchiver().getSize() > 0);
        assertEquals(nVersion, aBart.getArchivedFilesInfos(fInfo).size());

        List<FileInfo> archived = aBart.getArchivedFilesInfos(fInfo);
        assertEquals(nVersion, archived.size());

        // Now restore
        FileInfo versionInfo = archived.get(4);
        Path restoreTo = versionInfo
            .getDiskFile(getContollerBart().getFolderRepository());
        aBart.restore(versionInfo, restoreTo);
        getFolderAtBart().scanChangedFile(versionInfo);

        archived = aBart.getArchivedFilesInfos(fInfo);
        assertEquals(nVersion, archived.size());
    }

    @Test
    public void testRestoreInDeletedSubdir() throws IOException {
        getFolderAtLisa().setArchiveVersions(1);
        Path f = TestHelper.createRandomFile(
            getFolderAtLisa().getLocalBase().resolve("subdir"));
        scanFolder(getFolderAtLisa());
        FileInfo fInfo = FileInfoFactory.lookupInstance(getFolderAtLisa(), f);
        FileInfo dInfo = FileInfoFactory.lookupInstance(getFolderAtLisa(),
            f.getParent());
        getFolderAtLisa().removeFilesLocal(dInfo);

        assertTrue(getFolderAtLisa().getFileArchiver().restore(fInfo, f));
        assertTrue(Files.exists(f));
    }

    @Test
    public void testNoConflictOnRestore() throws IOException {
        Path fileAtBart = TestHelper
            .createRandomFile(getFolderAtBart().getLocalBase());
        scanFolder(getFolderAtBart());
        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return getFolderAtLisa().getKnownItemCount() == 1;
            }

            public String message() {
                return "Files at lisa: " + getFolderAtLisa().getKnownFiles();
            }
        });
        TestHelper.waitMilliSeconds(3000);
        TestHelper.changeFile(fileAtBart);
        scanFolder(getFolderAtBart());

        final FileInfo fInfo = getFolderAtBart().getFile(
            FileInfoFactory.lookupInstance(getFolderAtBart(), fileAtBart));
        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return getFolderAtLisa().getFileArchiver()
                    .getArchivedFilesInfos(fInfo).size() == 1;
            }

            public String message() {
                return "Archived files at lisa: " + getFolderAtLisa()
                    .getFileArchiver().getArchivedFilesInfos(fInfo);
            }
        });

        TestHelper.waitMilliSeconds(2500);
        Path fileAtLisa = fInfo
            .getDiskFile(getContollerLisa().getFolderRepository());

        FileInfo archiveFileInfo = FileInfoFactory.archivedFile(
            fInfo.getFolderInfo(), fInfo.getRelativeName(), null,
            fInfo.getSize(), fInfo.getModifiedBy(),
            fInfo.getModifiedByAccount(),
            new Date(System.currentTimeMillis() - 10000), 0, null, null);

        assertTrue(getFolderAtLisa().getFileArchiver().restore(archiveFileInfo,
            fileAtLisa));
        getFolderAtLisa().scanChangedFile(fInfo);

        TestHelper.waitMilliSeconds(2500);
        assertEquals(2, getFolderAtLisa().getFile(fInfo).getVersion());
        assertEquals(1, getFolderAtLisa().getKnownItemCount());
        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return getFolderAtBart().getFileArchiver()
                    .getArchivedFilesInfos(fInfo).size() == 1;
            }

            public String message() {
                return "Archived files at bart: " + getFolderAtBart()
                    .getFileArchiver().getArchivedFilesInfos(fInfo);
            }
        });
        assertEquals(0, getFolderAtBart().countProblems());
    }

    @Test
    public void testMaintainAndCleanup() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(5);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();

        for (int i = 0; i < 4; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }

        FileArchiver archiver = fb.getFileArchiver();
        assertTrue(archiver.getSize() > 0);

        // Combined maintain + cleanup with future date (no cleanup)
        List<FileInfo> lost = archiver.maintainAndCleanup(null,
            fb.getDAO(), fb.getInfo(), getContollerBart().getMySelf().getAccountInfo());
        assertEquals(0, lost.size());

        // Size should be recalculated after maintainAndCleanup
        long sizeAfter = archiver.getSize();
        assertTrue(sizeAfter > 0);

        // Reduce versions, then run combined maintenance
        fb.setArchiveVersions(1);
        lost = archiver.maintainAndCleanup(null,
            fb.getDAO(), fb.getInfo(), getContollerBart().getMySelf().getAccountInfo());
        assertEquals(0, lost.size());
        assertTrue(archiver.getSize() > 0);
        assertEquals(1, archiver.getArchivedFilesInfos(fib).size());
    }

    @Test
    public void testMaintainAndCleanupWithDate() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(-1);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();

        for (int i = 0; i < 3; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }

        FileArchiver archiver = fb.getFileArchiver();
        assertEquals(3, archiver.getArchivedFilesInfos(fib).size());

        // Cleanup with future date should delete all
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DATE, 1);
        archiver.maintainAndCleanup(cal.getTime(),
            fb.getDAO(), fb.getInfo(), getContollerBart().getMySelf().getAccountInfo());

        assertEquals(0, archiver.getArchivedFilesInfos(fib).size());
        assertEquals(0, archiver.getSize());
    }

    /** Versions archived without a _K_n marker (old dotted-directory bug) age out like any other version. */
    @Test
    public void testCleanupFileWithoutVersionMarker() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        Path legacy = TestHelper.createRandomFile(Files.createDirectories(archive.resolve("list.user")), "Betrieb");
        FileArchiver archiver = new FileArchiverImpl(archive, getContollerBart().getMySelf().getInfo());
        AccountInfo me = getContollerBart().getMySelf().getAccountInfo();

        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DATE, -1);
        archiver.maintainAndCleanup(cal.getTime(), fb.getDAO(), fb.getInfo(), me);
        assertTrue(Files.exists(legacy), "Within retention, must be kept");

        cal.add(Calendar.DATE, 2);
        archiver.maintainAndCleanup(cal.getTime(), fb.getDAO(), fb.getInfo(), me);
        assertFalse(Files.exists(legacy), "Past retention, must be deleted");
    }

    /** PFC-3542: versions the old code put into a dotted directory move to the file name and are restorable. */
    @Test
    public void testRelocateMisplacedVersions() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        createMisplaced(archive, "2_K_0. Gruppe", "Liste");
        createMisplaced(archive, "2_K_1. Gruppe", "Liste");
        createMisplaced(archive, "Top/3_K_4. Sub/Deep", "Notes");
        createMisplaced(archive, "Top/3_K_4. Sub", "My_K_Notes");

        fb.nightlyArchiveMaintenance(null);

        assertTrue(Files.exists(archive.resolve("2. Gruppe/Liste_K_0")));
        assertTrue(Files.exists(archive.resolve("2. Gruppe/Liste_K_1")));
        assertTrue(Files.exists(archive.resolve("Top/3. Sub/Deep/Notes_K_4")));
        assertTrue(Files.exists(archive.resolve("Top/3. Sub/My_K_Notes_K_4")));
        assertFalse(Files.exists(archive.resolve("2_K_0. Gruppe")), "Emptied directory must be removed");
        assertFalse(Files.exists(archive.resolve("2_K_1. Gruppe")), "Emptied directory must be removed");
        assertFalse(Files.exists(archive.resolve("Top/3_K_4. Sub")), "Emptied directory must be removed");

        FileInfo liste = fb.getFile(FileInfoFactory.lookupInstance(fb.getInfo(), "2. Gruppe/Liste"));
        assertNotNull(liste, "FileInfo must be recovered in the same run");
        List<FileInfo> versions = fb.getFileArchiver().getArchivedFilesInfos(liste);
        assertEquals(2, versions.size());
        assertTrue(fb.getFileArchiver().restore(versions.get(0), fb.getLocalBase().resolve("restored")));
        FileInfo notes = fb.getFile(FileInfoFactory.lookupInstance(fb.getInfo(), "Top/3. Sub/Deep/Notes"));
        assertNotNull(notes, "FileInfo must be recovered in the same run");
        assertEquals(1, fb.getFileArchiver().getArchivedFilesInfos(notes).size());
        FileInfo myNotes = fb.getFile(FileInfoFactory.lookupInstance(fb.getInfo(), "Top/3. Sub/My_K_Notes"));
        assertNotNull(myNotes, "FileInfo must be recovered in the same run");
        assertEquals(1, fb.getFileArchiver().getArchivedFilesInfos(myNotes).size());

        fb.nightlyArchiveMaintenance(null);
        assertTrue(Files.exists(archive.resolve("2. Gruppe/Liste_K_0")), "Second run must not move again");
        assertEquals(2, fb.getFileArchiver().getArchivedFilesInfos(liste).size());
        assertEquals(1, fb.getFileArchiver().getArchivedFilesInfos(notes).size());
    }

    /** PFC-3542: a version already in place is never overwritten by a misplaced one. */
    @Test
    public void testRelocateKeepsExistingVersion() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        Path misplaced = createMisplaced(archive, "2_K_0. Gruppe", "Liste");
        Path existing = TestHelper.createRandomFile(Files.createDirectories(archive.resolve("2. Gruppe")), "Liste_K_0");
        byte[] before = Files.readAllBytes(existing);

        fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(),
            getContollerBart().getMySelf().getAccountInfo());

        assertArrayEquals(before, Files.readAllBytes(existing));
        assertTrue(Files.exists(misplaced), "Misplaced version must stay when the target exists");
    }

    /**
     * PFC-3542: the metadata moves with its version, also over leftover metadata, so the old directory empties. A
     * target that is no metadata (version of a user file named '.meta') is kept.
     */
    @Test
    public void testRelocateMovesMeta() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        Path placed = Files.createDirectories(archive.resolve("2. Gruppe"));
        byte[] meta0 = writeMeta(createMisplaced(archive, "2_K_0. Gruppe", "Liste"), fb, 0);
        byte[] meta1 = writeMeta(createMisplaced(archive, "2_K_1. Gruppe", "Liste"), fb, 1);
        writeMeta(placed.resolve("Liste_K_1"), fb, 9);
        Path v2 = createMisplaced(archive, "2_K_2. Gruppe", "Liste");
        byte[] meta2 = writeMeta(v2, fb, 2);
        Files.write(placed.resolve("Liste_K_2.meta"), new byte[]{7});

        fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(),
            getContollerBart().getMySelf().getAccountInfo());

        assertArrayEquals(meta0, Files.readAllBytes(placed.resolve("Liste_K_0.meta")));
        assertArrayEquals(meta1, Files.readAllBytes(placed.resolve("Liste_K_1.meta")), "Leftover metadata replaced");
        assertFalse(Files.exists(archive.resolve("2_K_0. Gruppe")), "Emptied directory must be removed");
        assertFalse(Files.exists(archive.resolve("2_K_1. Gruppe")), "Emptied directory must be removed");
        assertTrue(Files.exists(placed.resolve("Liste_K_2")));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(placed.resolve("Liste_K_2.meta")), "No metadata: kept");
        assertArrayEquals(meta2, Files.readAllBytes(v2.resolveSibling("Liste.meta")));
    }

    /** PFC-3542: a moved version joining a name the walk already recovered gives one FileInfo, not two. */
    @Test
    public void testRelocateJoinsRecoveredName() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        TestHelper.createRandomFile(Files.createDirectories(archive.resolve("2. Gruppe")), "Liste_K_5");
        createMisplaced(archive, "2_K_0. Gruppe", "Liste");

        List<FileInfo> lost = fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(),
            getContollerBart().getMySelf().getAccountInfo());

        assertEquals(1, lost.size(), "Recovered: " + lost);
        assertEquals("2. Gruppe/Liste", lost.get(0).getRelativeName());
        assertEquals(2, fb.getFileArchiver().getArchivedFilesInfos(lost.get(0)).size());
    }

    /** PFC-3542: a directory that legitimately reads like a marker is no misplaced version. */
    @Test
    public void testRelocateLeavesLegitDirectoryAlone() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        Path dir = Files.createDirectories(archive.resolve("a_K_1.x"));
        Path withExtension = TestHelper.createRandomFile(dir, "f_K_3.txt");
        Path withoutExtension = TestHelper.createRandomFile(dir, "g_K_2");
        Path unversioned = TestHelper.createRandomFile(dir, "h.txt");

        fb.getFileArchiver().maintainAndCleanup(null, fb.getDAO(), fb.getInfo(),
            getContollerBart().getMySelf().getAccountInfo());

        assertTrue(Files.exists(withExtension));
        assertTrue(Files.exists(withoutExtension));
        assertTrue(Files.exists(unversioned));
        assertFalse(Files.exists(archive.resolve("a.x")));
    }

    /**
     * PFC-3542 (reopen of 01.07.): a file placed into the archive by hand is recovered by the nightly maintenance
     * when its name carries the version marker; a plain file name is no version and stays unlisted.
     */
    @Test
    public void testManuallyPlacedVersionRecovered() throws IOException {
        Folder fb = getFolderAtBart();
        Path archive = Files.createDirectories(fb.getSystemSubDir().resolve("archive"));
        Path lost = Files.createDirectories(archive.resolve("lost"));
        TestHelper.createRandomFile(lost, "Report_K_3.txt");
        TestHelper.createRandomFile(lost, "Plain.txt");
        FileInfo report = FileInfoFactory.lookupInstance(fb.getInfo(), "lost/Report.txt");
        assertNull(fb.getFile(report));
        assertEquals(1, fb.getFileArchiver().getArchivedFilesInfos(report).size(), "Listed even before the run");

        fb.nightlyArchiveMaintenance(null);

        FileInfo recovered = fb.getFile(report);
        assertNotNull(recovered, "FileInfo must be recovered from the archive");
        assertTrue(recovered.isDeleted());
        List<FileInfo> versions = fb.getFileArchiver().getArchivedFilesInfos(recovered);
        assertEquals(1, versions.size());
        assertEquals(3, versions.get(0).getVersion());
        assertNull(fb.getFile(FileInfoFactory.lookupInstance(fb.getInfo(), "lost/Plain.txt")));
    }

    /** Writes the archive metadata next to the version, as the archiver does, and returns its bytes. */
    private static byte[] writeMeta(Path version, Folder folder, int number) throws IOException {
        FileInfo info = FileInfoFactory.archivedFile(folder.getInfo(), "2. Gruppe/Liste", null, 1L,
            folder.getController().getMySelf().getInfo(), FileInfo.UNKNOWN_FROM_ARCHIVE, new Date(), number, null,
            null);
        Path meta = version.resolveSibling(version.getFileName() + ".meta");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(meta))) {
            out.writeObject(info);
        }
        return Files.readAllBytes(meta);
    }

    private static Path createMisplaced(Path archive, String directory, String name) throws IOException {
        return TestHelper.createRandomFile(Files.createDirectories(archive.resolve(directory)), name);
    }

    @Test
    public void testRecoverLostFileInfos() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(-1);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();

        // Create some versions
        for (int i = 0; i < 3; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }

        FileArchiver archiver = fb.getFileArchiver();
        assertTrue(archiver.hasArchivedFileInfo(fib));

        // Delete the file and verify DAO has deleted entry
        fb.removeFilesLocal(fib);
        FileInfo deleted = fb.getFile(fib);
        assertNotNull(deleted);
        assertTrue(deleted.isDeleted());

        // Simulate lost DAO entry by removing it
        fb.removeDeletedFileInfo(deleted);
        assertNull(fb.getFile(fib));

        // Archive still exists
        assertTrue(archiver.hasArchivedFileInfo(fib));

        // Run nightly maintenance — should recover the lost entry
        fb.nightlyArchiveMaintenance(null);

        // Verify DAO entry was recovered
        FileInfo recovered = fb.getFile(fib);
        assertNotNull(recovered, "FileInfo should have been recovered from archive");
        assertTrue(recovered.isDeleted(), "Recovered FileInfo should be marked as deleted");
    }

    @Test
    public void testNightlyArchiveMaintenanceSizeRecalculated() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(5);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new Condition() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }
        });
        FileInfo fib = fb.getKnownFiles().iterator().next();

        for (int i = 0; i < 4; i++) {
            TestHelper.waitMilliSeconds(2100);
            modLisaFile(tl, fib);
        }

        FileArchiver archiver = fb.getFileArchiver();
        long sizeBefore = archiver.getSize();
        assertTrue(sizeBefore > 0);

        // Reduce to 1 version and run nightly maintenance
        fb.setArchiveVersions(1);
        fb.nightlyArchiveMaintenance(null);

        // Size must be recalculated (not stale)
        long sizeAfterMaintain = archiver.getSize();
        assertTrue(sizeAfterMaintain > 0);
        assertTrue(sizeAfterMaintain < sizeBefore);

        // Cleanup all with future date
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DATE, 1);
        fb.nightlyArchiveMaintenance(cal.getTime());
        assertEquals(0, archiver.getSize());
    }

    @Test
    public void testRestoreWithCurrentFile() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(-1);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }

            public String message() {
                return "Known files at bart: " + fb.getKnownFiles();
            }
        });

        FileInfo fib = fb.getKnownFiles().iterator().next();

        // Create version 1
        TestHelper.waitMilliSeconds(2100);
        modLisaFile(tl, fib);

        FileArchiver archiver = fb.getFileArchiver();
        List<FileInfo> archived = archiver.getArchivedFilesInfos(fib);
        assertEquals(1, archived.size());
        FileInfo archivedVersion = archived.get(0);

        // Get current file info and path
        FileInfo currentFile = fb.getFile(fib);
        assertNotNull(currentFile);
        assertFalse(currentFile.isDeleted());
        Path target = currentFile.getDiskFile(
            getContollerBart().getFolderRepository());
        assertTrue(Files.exists(target));
        long currentSize = Files.size(target);

        // Restore archived version, passing currentFile
        boolean restored = archiver.restore(
            archivedVersion, currentFile, target);
        assertTrue(restored, "Restore should succeed");
        assertTrue(Files.exists(target), "Restored file should exist");

        // The current file should now be archived as well
        List<FileInfo> archivedAfter =
            archiver.getArchivedFilesInfos(fib);
        assertEquals(2, archivedAfter.size(),
            "Current file should have been archived before restoring");
    }

    @Test
    public void testRestoreWithCurrentFileNull() throws IOException {
        final Folder fb = getFolderAtBart();
        fb.setArchiveVersions(-1);

        Folder fl = getFolderAtLisa();
        Path tl = TestHelper.createRandomFile(fl.getLocalBase(), 1024);
        scanFolder(fl);

        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            public boolean reached() {
                return fb.getKnownFiles().size() > 0;
            }

            public String message() {
                return "Known files at bart: " + fb.getKnownFiles();
            }
        });

        FileInfo fib = fb.getKnownFiles().iterator().next();

        // Create a version
        TestHelper.waitMilliSeconds(2100);
        modLisaFile(tl, fib);

        FileArchiver archiver = fb.getFileArchiver();
        List<FileInfo> archived = archiver.getArchivedFilesInfos(fib);
        assertEquals(1, archived.size());
        FileInfo archivedVersion = archived.get(0);

        Path restoreTarget = fb.getLocalBase().resolve(
            "restored_null_current.txt");

        // Restore with null currentFile — should not archive anything
        boolean restored = archiver.restore(
            archivedVersion, null, restoreTarget);
        assertTrue(restored, "Restore should succeed");
        assertTrue(Files.exists(restoreTarget),
            "Restored file should exist");

        // No additional version should have been archived
        assertEquals(1, archiver.getArchivedFilesInfos(fib).size(),
            "No additional version should be archived");
    }

    private FileInfo modLisaFile(Path file, final FileInfo fInfo) {
        TestHelper.changeFile(file);
        scanFolder(getFolderAtLisa());

        final FileInfo scanned = getFolderAtLisa().getFile(fInfo);

        TestHelper.waitForCondition(20, new ConditionWithMessage() {
            public boolean reached() {
                for (FileInfo fi : getFolderAtBart().getKnownFiles()) {
                    if (fi.isVersionDateAndSizeIdentical(scanned)) {
                        return true;
                    }
                }
                return false;
            }

            @Override
            public String message() {
                String s = "Expected: " + scanned.toDetailString() + ". Got: ";
                for (FileInfo fi : getFolderAtBart().getKnownFiles()) {
                    s += fi.toDetailString() + ", ";
                }
                return s;
            }
        });
        return fInfo.getLocalFileInfo(getContollerLisa().getFolderRepository());
    }
}
