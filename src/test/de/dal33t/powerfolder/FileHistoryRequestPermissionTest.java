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
package de.dal33t.powerfolder;

import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.security.SecurityManager;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.ControllerTestCase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * INT-1876: A FileHistoryRequest is only answered for a member with read permission on the folder - and on the
 * interrupted subfolder around the file, if there is one.
 */
public class FileHistoryRequestPermissionTest extends ControllerTestCase {

    private SecurityManager original;

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        setupTestFolder(SyncProfile.HOST_FILES);
        original = getController().getSecurityManager();
    }

    @AfterEach
    @Override
    protected void tearDown() throws Exception {
        getController().setSecurityManager(original);
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.disable();
        super.tearDown();
    }

    @Test
    public void testNoFolderPermissionRefused() {
        Folder top = getFolder();
        Member peer = peer();
        SecurityManager sm = mock(SecurityManager.class);
        getController().setSecurityManager(sm);

        FileInfo file = FileInfoFactory.lookupInstance(top.getInfo(), "open/x.txt");
        assertFalse(peer.mayReadFileHistory(top, file));

        when(sm.hasReadPermission(peer, top.getInfo())).thenReturn(true);
        assertTrue(peer.mayReadFileHistory(top, file));
        assertTrue(peer.mayReadFileHistory(top, FileInfoFactory.lookupInstance(top.getInfo(), "x.txt")));
    }

    @Test
    public void testInterruptedSubFolderIsBarrier() throws Exception {
        Folder top = getFolder();
        FolderInfo topInfo = top.getInfo();
        Path root = top.getPhysicalDir();
        Files.createDirectories(root.resolve("secret/inside"));
        Files.createDirectories(root.resolve("open"));
        TestHelper.scanFolder(top);
        Folder secret = top.share((DirectoryInfo) top.getFileInfo("secret"));
        assertNotNull(secret);
        secret.setInheritsPermissions(false);

        Member peer = peer();
        SecurityManager sm = mock(SecurityManager.class);
        when(sm.hasReadPermission(peer, topInfo)).thenReturn(true);
        getController().setSecurityManager(sm);

        FileInfo inside = FileInfoFactory.lookupInstance(topInfo, "secret/inside/x.txt");
        assertFalse(peer.mayReadFileHistory(top, inside), "Top folder permission must not reach into the barrier");
        assertTrue(peer.mayReadFileHistory(top, FileInfoFactory.lookupInstance(topInfo, "open/x.txt")));
        // The subfolder's root directory stays in the top folder
        assertTrue(peer.mayReadFileHistory(top, FileInfoFactory.lookupInstance(topInfo, "secret")));

        when(sm.hasReadPermission(peer, secret.getInfo())).thenReturn(true);
        assertTrue(peer.mayReadFileHistory(top, inside));
    }

    private Member peer() {
        return new Member(getController(), new MemberInfo("peer", "peer-" + System.nanoTime(), null));
    }
}
