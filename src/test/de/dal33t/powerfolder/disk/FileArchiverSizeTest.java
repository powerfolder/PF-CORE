/*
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
package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.disk.dao.FileInfoDAO;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3679: Archiving a version changes the archive size in memory only - flush() writes the Size file and deletes
 * the versions over the limit, not every archived version. A missing or broken Size file is counted again, a stale
 * one after a crash is corrected by the nightly maintenance.
 */
public class FileArchiverSizeTest {

    private static final byte[] CONTENT = "ten bytes!".getBytes(StandardCharsets.UTF_8);
    private static final MemberInfo ME = new MemberInfo("me", "myId", null);

    private final FolderInfo folderInfo = FolderInfoFactory.newTopFolderForTest("Archived", "archivedFolderId");

    @TempDir
    Path dir;
    private Path archiveDir;
    private Path sizeFile;

    @BeforeEach
    public void setUp() throws IOException {
        archiveDir = Files.createDirectories(dir.resolve("archive"));
        sizeFile = archiveDir.resolve("Size");
    }

    @Test
    public void manyVersionsWriteTheSizeOnlyOnFlush() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        archive(archiver, "first.txt", 1);
        assertEquals(CONTENT.length, archiver.getSize(), "Counted once");
        assertEquals(String.valueOf(CONTENT.length), readSizeFile());

        for (int version = 1; version <= 200; version++) {
            archive(archiver, "doc.txt", version);
        }

        assertEquals(201L * CONTENT.length, archiver.getSize(), "Known in memory");
        assertEquals(String.valueOf(CONTENT.length), readSizeFile(), "Not written while archiving");

        archiver.flush();
        assertEquals(String.valueOf(201L * CONTENT.length), readSizeFile(), "Written by the flush");
        assertEquals(201L * CONTENT.length, new FileArchiverImpl(archiveDir, ME).getSize(), "Read after a restart");
        assertNoTempFileLeft();

        writeSizeFile("777");
        archiver.flush();
        assertEquals("777", readSizeFile(), "Nothing changed: no write");
        assertEquals(777L, new FileArchiverImpl(archiveDir, ME).getSize(), "Read, not counted");
    }

    @Test
    public void versionsOverTheLimitAreDeletedByTheFlush() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        archiver.setVersionsPerFile(2);
        archive(archiver, "doc.txt", 1);
        assertEquals(CONTENT.length, archiver.getSize());

        for (int version = 2; version <= 10; version++) {
            archive(archiver, "doc.txt", version);
        }

        assertEquals(10, archiver.getArchivedFilesInfos(fileInfo("doc.txt", 11)).size(), "Not deleted while archiving");
        assertEquals(10L * CONTENT.length, archiver.getSize());
        assertEquals(String.valueOf(CONTENT.length), readSizeFile(), "Not written while archiving");

        archiver.flush();
        List<FileInfo> versions = archiver.getSortedArchivedFilesInfos(fileInfo("doc.txt", 11));
        assertEquals(2, versions.size(), "Only the two newest versions stay");
        assertEquals(9, versions.get(0).getVersion());
        assertEquals(String.valueOf(2L * CONTENT.length), readSizeFile());
        assertEquals(2L * CONTENT.length, new FileArchiverImpl(archiveDir, ME).getSize());
        assertNoTempFileLeft();
    }

    @Test
    public void aFailedWriteIsDoneByTheNextFlush() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        archive(archiver, "doc.txt", 1);
        assertEquals(CONTENT.length, archiver.getSize());
        archive(archiver, "doc.txt", 2);
        Path inTheWay = Files.createDirectories(archiveDir.resolve("Size.meta.writing").resolve("in the way"));

        archiver.flush();
        assertEquals(String.valueOf(CONTENT.length), readSizeFile(), "Not written");

        Files.delete(inTheWay);
        Files.delete(inTheWay.getParent());
        archiver.flush();
        assertEquals(String.valueOf(2L * CONTENT.length), readSizeFile(), "Written by the next flush");
    }

    @Test
    public void purgingAFileWritesTheReducedSize() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        archive(archiver, "doc.txt", 1);
        assertEquals(CONTENT.length, archiver.getSize());
        archive(archiver, "doc.txt", 2);
        archive(archiver, "other.txt", 1);
        archive(archiver, "other.txt", 2);
        Folder folder = mock(Folder.class);
        when(folder.getFileArchiver()).thenReturn(archiver);

        archiver.purge(fileInfo("doc.txt", 3), folder, null);

        assertEquals(String.valueOf(2L * CONTENT.length), readSizeFile(), "Written right away");
        assertEquals(2L * CONTENT.length, new FileArchiverImpl(archiveDir, ME).getSize());
    }

    @Test
    public void aMissingSizeFileIsCountedAgain() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        for (int version = 1; version <= 5; version++) {
            archive(archiver, "doc.txt", version);
        }
        assertEquals(5L * CONTENT.length, archiver.getSize());
        archiver.flush();

        Files.delete(sizeFile);
        assertEquals(5L * CONTENT.length, new FileArchiverImpl(archiveDir, ME).getSize(), "Counted after a restart");
        assertEquals(String.valueOf(5L * CONTENT.length), readSizeFile(), "And written");
    }

    @Test
    public void aBrokenSizeFileIsCountedAgain() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        for (int version = 1; version <= 3; version++) {
            archive(archiver, "doc.txt", version);
        }
        writeSizeFile("12x");

        assertEquals(3L * CONTENT.length, new FileArchiverImpl(archiveDir, ME).getSize());
    }

    @Test
    public void aFigureKnownBeforeTheArchiveDirectoryExistsIsWritten() throws IOException {
        Files.delete(archiveDir);
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        assertEquals(0L, archiver.getSize());
        assertFalse(Files.exists(archiveDir), "Not created by the size");
        archive(archiver, "doc.txt", 1);
        archive(archiver, "doc.txt", 2);

        archiver.flush();

        assertEquals(String.valueOf(2L * CONTENT.length), readSizeFile(), "Kept in memory, not dropped");
    }

    @Test
    public void versionsMovedInDropTheFigureInMemory() throws IOException {
        FileArchiverImpl target = new FileArchiverImpl(archiveDir, ME);
        archive(target, "doc.txt", 1);
        assertEquals(CONTENT.length, target.getSize());
        archive(target, "doc.txt", 2);
        FileArchiverImpl source = new FileArchiverImpl(Files.createDirectories(dir.resolve("other")), ME);
        archive(source, "sub/inside.txt", 1);

        source.moveVersions("sub", target, "moved");
        target.flush();

        assertEquals(3L * CONTENT.length, target.getSize());
    }

    @Test
    public void aStaleSizeAfterACrashIsCorrectedByTheMaintenance() throws IOException {
        FileArchiverImpl archiver = new FileArchiverImpl(archiveDir, ME);
        archive(archiver, "doc.txt", 1);
        assertEquals(CONTENT.length, archiver.getSize());
        for (int version = 2; version <= 4; version++) {
            archive(archiver, "doc.txt", version);
        }
        // Crash: no flush, the next start reads what was written last

        FileArchiverImpl restarted = new FileArchiverImpl(archiveDir, ME);
        assertEquals(CONTENT.length, restarted.getSize(), "Stale until the maintenance");
        FileInfoDAO dao = mock(FileInfoDAO.class);
        when(dao.find(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        restarted.maintainAndCleanup(null, dao, folderInfo, null);

        assertEquals(4L * CONTENT.length, restarted.getSize(), "Corrected");
        assertEquals(String.valueOf(4L * CONTENT.length), readSizeFile());
    }

    private void archive(FileArchiver archiver, String name, int version) throws IOException {
        Path source = dir.resolve("source").resolve(name);
        Files.createDirectories(source.getParent());
        Files.write(source, CONTENT);
        archiver.archive(fileInfo(name, version), source, false);
    }

    private FileInfo fileInfo(String name, int version) {
        return FileInfoFactory.archivedFile(folderInfo, name, "oid-" + name, CONTENT.length, ME, null, new Date(),
            version, null, null);
    }

    /** Hidden on Windows: replaced, not overwritten. */
    private void writeSizeFile(String content) throws IOException {
        Files.deleteIfExists(sizeFile);
        Files.write(sizeFile, content.getBytes(StandardCharsets.US_ASCII));
    }

    private String readSizeFile() throws IOException {
        return new String(Files.readAllBytes(sizeFile), StandardCharsets.US_ASCII);
    }

    private void assertNoTempFileLeft() {
        assertFalse(Files.exists(archiveDir.resolve("Size.meta.writing")));
    }
}
