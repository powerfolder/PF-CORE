/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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

import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.message.FileList;
import de.dal33t.powerfolder.message.FileListRequest;
import de.dal33t.powerfolder.message.FolderFilesChanged;
import de.dal33t.powerfolder.message.Message;
import de.dal33t.powerfolder.net.NodeManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PFS-6146: On a server a node that is neither member of the folder, server nor permitted on it gets its folder
 * messages dropped - e.g. one that declares itself a supernode ("Server" in the log) with an unknown key and no
 * account.
 */
public class MemberFolderMessageTest {

    private final Controller controller = mock(Controller.class);
    private final ServerClient osClient = mock(ServerClient.class);
    private final FolderRepository repository = mock(FolderRepository.class);
    private final Folder folder = mock(Folder.class);
    private final FolderInfo folderInfo = FolderInfoFactory.newTopFolderForTest("Target");
    private final FileList fileList = new FileList(folderInfo, new FileInfo[0], 0);
    private final List<Message> sent = new ArrayList<>();
    private boolean mySelfServer = true;
    private boolean nodeServer;

    @BeforeEach
    public void setUp() {
        // A real subclass, no spy: the test runs with the Mockito of the hotfix lines too
        Member mySelf = new Member(controller, new MemberInfo("myself", "MYSELF_ID", null)) {
            @Override
            public boolean isServer() {
                return mySelfServer;
            }
        };
        when(controller.getMySelf()).thenReturn(mySelf);
        when(controller.getOSClient()).thenReturn(osClient);
        when(controller.getFolderRepository()).thenReturn(repository);
        when(controller.getNodeManager()).thenReturn(mock(NodeManager.class));
        when(repository.getFolder(any(FolderInfo.class))).thenReturn(folder);
        when(folder.getInfo()).thenReturn(folderInfo);
    }

    @Test
    public void testSupernodeWithoutPermissionDropped() {
        Member node = node();
        node.getInfo().isSupernode = true;

        assertTrue(node.refusesFolderMessage(folder, fileList));
        node.handleMessage(fileList, null);
        verify(folder, never()).fileListChanged(any(Member.class), any(FileList.class));
    }

    @Test
    public void testPermittedNodeNotMemberYetAccepted() {
        // Its file list may arrive before the folder join completed (FolderList is processed in the background)
        Member node = node();
        when(folder.hasReadPermission(node)).thenReturn(true);

        assertFalse(node.refusesFolderMessage(folder, fileList));
        node.handleMessage(fileList, null);
        verify(folder).fileListChanged(same(node), same(fileList));
    }

    @Test
    public void testMemberOfFolderAccepted() {
        Member node = node();
        when(folder.hasMember(node)).thenReturn(true);

        assertFalse(node.refusesFolderMessage(folder, fileList));
    }

    @Test
    public void testServerAccepted() {
        nodeServer = true;

        assertFalse(node().refusesFolderMessage(folder, fileList), "Server: its key was checked (INT-1849)");
    }

    @Test
    public void testClusterServerOfOwnNodeListAccepted() {
        Member node = node();
        when(osClient.isClusterServer(node)).thenReturn(true);

        assertFalse(node.refusesFolderMessage(folder, fileList));
    }

    @Test
    public void testClientUnchanged() {
        mySelfServer = false;

        assertFalse(node().refusesFolderMessage(folder, fileList), "Only a server drops");
    }

    @Test
    public void testDroppedFileListRequestedOnceAccepted() {
        // E.g. a new server of the cluster, marked as server only after its first file list
        Member node = node();
        assertTrue(node.refusesFolderMessage(folder, fileList));
        assertTrue(sent.isEmpty());

        nodeServer = true;
        FolderFilesChanged changes = mock(FolderFilesChanged.class);
        assertFalse(node.refusesFolderMessage(folder, changes));
        assertEquals(1, sent.size(), sent.toString());
        assertTrue(sent.get(0) instanceof FileListRequest, sent.toString());

        assertFalse(node.refusesFolderMessage(folder, changes));
        assertEquals(1, sent.size(), "Requested once: " + sent);
    }

    @Test
    public void testDroppedFileListNotRequestedIfFullListComes() {
        Member node = node();
        assertTrue(node.refusesFolderMessage(folder, fileList));

        nodeServer = true;
        assertFalse(node.refusesFolderMessage(folder, fileList));
        assertFalse(node.refusesFolderMessage(folder, mock(FolderFilesChanged.class)));
        assertTrue(sent.isEmpty(), sent.toString());
    }

    private Member node() {
        return new Member(controller, new MemberInfo("node", "NODE_ID", null)) {
            @Override
            public boolean isServer() {
                return nodeServer;
            }

            @Override
            public void sendMessageAsynchron(Message message) {
                sent.add(message);
            }
        };
    }
}
