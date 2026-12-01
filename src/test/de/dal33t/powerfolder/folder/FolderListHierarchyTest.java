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

import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.util.test.Condition;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PFC-3640: where a folder lies is decided by the server. Bart sends his folder list to Lisa, the server: a hierarchy
 * he invented is refused there, a move inside the top folder from another server is taken over.
 */
public class FolderListHierarchyTest extends TwoControllerTestCase {

    private static final String LOCATION = "area/shared";

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        connectBartAndLisa();
        joinTestFolder(SyncProfile.HOST_FILES);
        getContollerLisa().getMySelf().setServer(true);
    }

    /**
     * A client's subfolder at another place, one version up: the server keeps it where it is. The client keeps its
     * local divergence - the server does not answer.
     */
    @Test
    public void testAServerKeepsTheSubFolderAClientMoved() throws IOException {
        FolderInfo shared = shareAtBoth(LOCATION);
        FolderInfo atLisa = repository(false).getFolder(shared).getInfo();
        FolderInfo invented = FolderInfoFactory.move(repository(true).getFolder(shared).getInfo(),
            FileInfoFactory.lookupDirectory(getFolderAtBart().getInfo(), "elsewhere"), "shared");

        repository(true).renameFolder(invented, false, null);
        waitUntilLisaProcessedBartsFolderList();

        FolderInfo atLisaNow = repository(false).getFolder(shared).getInfo();
        assertEquals(LOCATION, atLisaNow.locationPath(), "The server keeps it");
        assertEquals(atLisa.getVersion(), atLisaNow.getVersion(), "...and takes nothing over");
        assertEquals("elsewhere/shared", repository(true).getFolder(shared).getInfo().locationPath(),
            "The client is refused, not answered");
    }

    /** A client's top folder made the subfolder of another one: the server keeps it a top folder. */
    @Test
    public void testAServerKeepsTheTopFolderAClientDemoted() {
        FolderInfo other = FolderInfoFactory.newTopFolderForTest("other");
        joinFolder(other, TESTFOLDER_BASEDIR_BART.resolveSibling("other-bart"),
            TESTFOLDER_BASEDIR_LISA.resolveSibling("other-lisa"));
        FolderInfo invented = FolderInfoFactory.changeParent(repository(true).getFolder(other).getInfo(),
            FileInfoFactory.lookupDirectory(getFolderAtBart().getInfo(), "x"));

        repository(true).renameFolder(invented, false, null);
        waitUntilLisaProcessedBartsFolderList();

        assertTrue(repository(false).getFolder(other).getInfo().isTopFolder(), "The server keeps it a top folder");
        assertTrue(repository(false).getFolder(other).getInfo().getVersion() < invented.getVersion());
    }

    /** PFS-5850: a move inside the top folder done on another server of the cluster is taken over. */
    @Test
    public void testAServerTakesAMoveFromAnotherServer() throws IOException {
        FolderInfo shared = shareAtBoth(LOCATION);
        bartAtLisa().setServer(true);

        Folder moved = repository(true).getFolder(shared).move("moved");
        assertNotNull(moved, "The move at Bart must not be refused");

        // The move remounts the folder - wait until it is mounted at the new place, the data with it (PFC-3637)
        Path movedAtLisa = getFolderAtLisa().getLocalBase().resolve("moved");
        TestHelper.waitForCondition(30, () -> {
            Folder mounted = repository(false).getFolder(shared);
            return mounted != null && movedAtLisa.toAbsolutePath().equals(mounted.getLocalBase().toAbsolutePath());
        });
        FolderInfo atLisa = repository(false).getFolder(shared).getInfo();
        assertEquals("moved", atLisa.locationPath());
        assertEquals(moved.getInfo().getVersion(), atLisa.getVersion(), "The version of the sender");
        assertTrue(Files.exists(movedAtLisa.resolve("content.txt")), "The data is at the new place");
        assertFalse(Files.exists(getFolderAtLisa().getLocalBase().resolve(LOCATION)), "Nothing at the old place");
    }

    // Helpers ****************************************************************

    /**
     * A rename of the top folder at Bart travels in the same folder list as everything changed before it - once Lisa
     * has taken the rename, she has processed the rest.
     */
    private void waitUntilLisaProcessedBartsFolderList() {
        FolderInfo top = getFolderAtBart().getInfo();
        String name = "renamed-" + top.getVersion();
        repository(true).renameFolder(FolderInfoFactory.rename(top, name), false, null);
        TestHelper.waitForCondition(30, () -> name.equals(getFolderAtLisa().getInfo().getName()));
    }

    /** Shares the directory at Bart and mounts the same subfolder at Lisa, both members of it. */
    private FolderInfo shareAtBoth(String location) throws IOException {
        Folder topAtBart = getFolderAtBart();
        Files.createDirectories(topAtBart.getLocalBase().resolve(location));
        TestHelper.createRandomFile(topAtBart.getLocalBase().resolve(location), "content.txt");
        scanFolder(topAtBart);
        Folder atBart = topAtBart.share((DirectoryInfo) topAtBart.getFileInfo(location));
        assertNotNull(atBart, location + ": not shared");
        Path atLisaBase = getFolderAtLisa().getLocalBase().resolve(location);
        Files.createDirectories(atLisaBase);
        TestHelper.createRandomFile(atLisaBase, "content.txt");
        Folder atLisa = joinFolder(atBart.getInfo(), atLisaBase, getContollerLisa(), SyncProfile.HOST_FILES);
        TestHelper.waitForCondition(60, (Condition) () -> atBart.getMembersCount() >= 2
            && atLisa.getMembersCount() >= 2);
        return atBart.getInfo();
    }

    private FolderRepository repository(boolean bart) {
        return (bart ? getContollerBart() : getContollerLisa()).getFolderRepository();
    }

    private Member bartAtLisa() {
        return getContollerBart().getMySelf().getInfo().getNode(getContollerLisa(), true);
    }
}
