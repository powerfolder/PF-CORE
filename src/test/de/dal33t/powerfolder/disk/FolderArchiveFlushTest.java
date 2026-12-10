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

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * PFC-3679: The folder flushes its archiver - the size archiving kept in memory is written and the versions over the
 * limit are deleted on shutdown and before the archiver is replaced.
 */
public class FolderArchiveFlushTest extends ControllerTestCase {

    private static final byte[] CONTENT = "ten bytes!".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        getController().setPaused(true);
        setupTestFolder(SyncProfile.HOST_FILES);
        // Past the first run of the persister (1 s after the start), the next one is a minute away
        TestHelper.waitMilliSeconds(2000);
    }

    @Test
    public void shutdownTrimsVersionsAndWritesTheSize() throws IOException {
        Folder folder = getFolder();
        folder.setArchiveVersions(2);
        FileArchiverImpl archiver = (FileArchiverImpl) folder.getFileArchiver();
        Path archiveDir = archiver.getArchiveDir();
        archive(archiver, 1);
        assertEquals(CONTENT.length, archiver.getSize(), "Counted and written once");
        for (int version = 2; version <= 5; version++) {
            archive(archiver, version);
        }
        assertEquals(5, archiver.getArchivedFilesInfos(fileInfo(0)).size(), "Not trimmed while archiving");

        getController().getFolderRepository().removeFolder(folder, false);

        assertEquals(String.valueOf(2L * CONTENT.length), readSizeFile(archiveDir), "Written on shutdown");
        FileArchiverImpl restarted = new FileArchiverImpl(archiveDir, getController().getMySelf().getInfo());
        assertEquals(2L * CONTENT.length, restarted.getSize());
        assertEquals(2, restarted.getArchivedFilesInfos(fileInfo(0)).size(), "Trimmed on shutdown");
    }

    @Test
    public void aReplacedArchiverHandsOverItsSize() throws Exception {
        Folder folder = getFolder();
        FileArchiverImpl before = (FileArchiverImpl) folder.getFileArchiver();
        archive(before, 1);
        assertEquals(CONTENT.length, before.getSize(), "Counted and written once");
        archive(before, 2);
        archive(before, 3);

        Method initFileArchiver = Folder.class.getDeclaredMethod("initFileArchiver", int.class);
        initFileArchiver.setAccessible(true);
        initFileArchiver.invoke(folder, before.getVersionsPerFile());

        FileArchiver after = folder.getFileArchiver();
        assertNotSame(before, after);
        assertEquals(String.valueOf(3L * CONTENT.length), readSizeFile(before.getArchiveDir()), "Written first");
        assertEquals(3L * CONTENT.length, after.getSize());
    }

    private FileInfo fileInfo(int version) {
        return FileInfoFactory.archivedFile(getFolder().getInfo(), "doc.txt", "oid-doc", CONTENT.length,
            getController().getMySelf().getInfo(), null, new Date(), version, null, null);
    }

    private void archive(FileArchiver archiver, int version) throws IOException {
        Path source = getFolder().getSystemSubDir().resolve("source.txt");
        Files.write(source, CONTENT);
        archiver.archive(fileInfo(version), source, false);
    }

    private static String readSizeFile(Path archiveDir) throws IOException {
        return new String(Files.readAllBytes(archiveDir.resolve("Size")), StandardCharsets.US_ASCII);
    }
}
