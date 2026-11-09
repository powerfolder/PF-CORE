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
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.security.SecurityManager;
import de.dal33t.powerfolder.util.test.ControllerTestCase;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * INT-1876: A FileHistoryRequest is only answered for a member with read permission on the folder.
 */
public class FileHistoryRequestPermissionTest extends ControllerTestCase {

    private SecurityManager original;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        setupTestFolder(SyncProfile.HOST_FILES);
        original = getController().getSecurityManager();
    }

    @Override
    protected void tearDown() throws Exception {
        getController().setSecurityManager(original);
        super.tearDown();
    }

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

    private Member peer() {
        return new Member(getController(), new MemberInfo("peer", "peer-" + System.nanoTime(), null));
    }
}
