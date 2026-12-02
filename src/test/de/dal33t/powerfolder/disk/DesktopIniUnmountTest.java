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
package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.pattern.DefaultExcludes;
import de.dal33t.powerfolder.util.test.ControllerTestCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * PFS-6085: Unmounting a folder on a server deleted the desktop.ini of its folder icon and the next mount wrote it
 * again - a DELETED and a RESTORED version per mount of the tree. The server keeps it, a client still removes it.
 */
public class DesktopIniUnmountTest extends ControllerTestCase {

    private static final String INI = "[.ShellClassInfo]\r\nIconIndex=0\r\n";

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        // Only Windows writes and removes the desktop.ini of a folder.
        assumeTrue(OSUtil.isWindowsSystem(), "Windows only");
        setupTestFolder(SyncProfile.HOST_FILES);
    }

    @AfterEach
    @Override
    protected void tearDown() throws Exception {
        getController().getMySelf().setServer(false);
        super.tearDown();
    }

    @Test
    public void testAMountCycleOnAServerKeepsTheDesktopIni() throws IOException {
        getController().getMySelf().setServer(true);
        // As in production: a mount keeps an existing folder icon (the test configurations turn it off).
        ConfigurationEntry.USE_PF_ICON.setValue(getController(), true);
        FolderRepository repository = getController().getFolderRepository();
        Folder topFolder = getFolder();
        // A folder from before the default excludes: its desktop.ini files are FileInfos of the tree.
        topFolder.removePattern(DefaultExcludes.DESKTOP_INI.getPattern());
        Path exportDir = Files.createDirectories(topFolder.getLocalBase().resolve("Export"));
        scanFolder(topFolder);
        Folder subFolder = topFolder.share((DirectoryInfo) topFolder.getFileInfo("Export"));
        Path topIni = writeIni(topFolder.getLocalBase());
        Path subIni = writeIni(exportDir);
        scanFolder(topFolder);
        FileInfo topBefore = desktopIni(topFolder, PathUtils.DESKTOP_INI_FILENAME);
        FileInfo subBefore = desktopIni(topFolder, "Export/" + PathUtils.DESKTOP_INI_FILENAME);
        assertNotNull(topBefore, "Sanity: the top folder's desktop.ini is known");
        assertNotNull(subBefore, "Sanity: the subfolder's desktop.ini is known");
        long subModified = Files.getLastModifiedTime(subIni).toMillis();

        FolderInfo topInfo = topFolder.getInfo();
        FolderInfo subInfo = subFolder.getInfo();
        FolderSettings topSettings = FolderSettings.load(getController(), topFolder.getConfigEntryId());
        FolderSettings subSettings = FolderSettings.load(getController(), subFolder.getConfigEntryId());
        // Unmount as a tree does: subfolders first.
        repository.removeFolder(subFolder, false);
        repository.removeFolder(topFolder, false);

        assertTrue(Files.exists(topIni), "Unmounting keeps the top folder's desktop.ini");
        assertTrue(Files.exists(subIni), "... and the subfolder's");

        Folder remounted = repository.createFolder(topInfo, topSettings);
        repository.createFolder(subInfo, subSettings);
        remounted.removePattern(DefaultExcludes.DESKTOP_INI.getPattern());
        scanFolder(remounted);

        assertEquals(subModified, Files.getLastModifiedTime(subIni).toMillis(), "The mount did not rewrite it");
        assertUnchanged(topBefore, desktopIni(remounted, PathUtils.DESKTOP_INI_FILENAME));
        assertUnchanged(subBefore, desktopIni(remounted, "Export/" + PathUtils.DESKTOP_INI_FILENAME));
    }

    @Test
    public void testAClientStillRemovesTheFolderIcon() throws IOException {
        Path ini = writeIni(getFolder().getLocalBase());

        getController().getFolderRepository().removeFolder(getFolder(), false);

        assertFalse(Files.exists(ini), "A client removes the folder icon of a folder it no longer syncs");
    }

    @Test
    public void testAServerRemovingTheDataRemovesTheFolderIcon() throws IOException {
        getController().getMySelf().setServer(true);
        Path ini = writeIni(getFolder().getLocalBase());

        getController().getFolderRepository().removeFolder(getFolder(), true);

        assertFalse(Files.exists(ini), "Removed with its system directory, the folder icon goes too");
    }

    private static Path writeIni(Path dir) throws IOException {
        Path ini = dir.resolve(PathUtils.DESKTOP_INI_FILENAME);
        Files.write(ini, INI.getBytes(StandardCharsets.UTF_8));
        PathUtils.setAttributesOnWindows(ini, true, true);
        return ini;
    }

    private static FileInfo desktopIni(Folder folder, String relativeName) {
        return folder.getDAO().find(FileInfoFactory.lookupInstance(folder.getInfo(), relativeName), null);
    }

    private static void assertUnchanged(FileInfo before, FileInfo after) {
        assertNotNull(after, before.getRelativeName() + ": still known");
        assertFalse(after.isDeleted(), before.getRelativeName() + ": not deleted");
        assertEquals(before.getVersion(), after.getVersion(), before.getRelativeName() + ": no new version");
    }
}
