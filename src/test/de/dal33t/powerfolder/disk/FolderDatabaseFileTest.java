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

import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ObjectOutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1990: The folder database (.db and .bak in the system directory) is read with the classes of a folder database
 * only. A refused file is ignored like a broken one, never fatal.
 */
public class FolderDatabaseFileTest extends ControllerTestCase {
    private FolderInfo foInfo;
    private Path baseDir;
    private Path dbFile;
    private Path backupFile;
    private byte[] database;

    @Override
    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        setupTestFolder(SyncProfile.HOST_FILES);
        Folder folder = getFolder();
        foInfo = folder.getInfo();
        baseDir = folder.getLocalBase();
        dbFile = folder.getSystemSubDir().resolve(Constants.DB_FILENAME);
        backupFile = folder.getSystemSubDir().resolve(Constants.DB_BACKUP_FILENAME);

        // A deleted file is known from the database only, no scan brings it back.
        Path file = TestHelper.createRandomFile(baseDir, "gone.txt");
        scanFolder(folder);
        Files.delete(file);
        scanFolder(folder);
        assertTrue(folder.getFile(gone()).isDeleted());
        getController().getFolderRepository().removeFolder(folder, false);
        assertTrue(Files.exists(dbFile), "No database written on removal");
        database = Files.readAllBytes(dbFile);
    }

    @Test
    public void databaseIsRead() {
        FileInfo known = rejoin().getFile(gone());
        assertNotNull(known, "The database of the folder was not read");
        assertTrue(known.isDeleted());
    }

    @Test
    public void refusedDatabaseFallsBackToTheBackup() throws Exception {
        plant(dbFile);
        Files.write(backupFile, database);
        FileInfo known = rejoin().getFile(gone());
        assertNotNull(known, "The backup of the database was not read");
        assertTrue(known.isDeleted());
    }

    @Test
    public void refusedDatabaseAndBackupStartClean() throws Exception {
        plant(dbFile);
        plant(backupFile);
        Folder folder = rejoin();
        assertNotNull(folder);
        assertNull(folder.getFile(gone()));
    }

    private Folder rejoin() {
        return joinFolder(foInfo, baseDir, SyncProfile.HOST_FILES);
    }

    private FileInfo gone() {
        return FileInfoFactory.lookupInstance(foInfo, "gone.txt");
    }

    private static void plant(Path file) throws Exception {
        Map<String, Object> planted = new HashMap<>();
        planted.put("link", new URL("http://localhost/"));
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            out.writeObject(planted);
        }
    }
}
