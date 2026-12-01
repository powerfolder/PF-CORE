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
package de.dal33t.powerfolder;

import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PFC-3640: where a folder lies is decided by the server. A client derived the hierarchy from its own disk and the
 * server took the version-bumped result over from its folder list - the folder was detached from its data.
 */
public class MemberHierarchyChangeTest {

    private final FolderInfo top = FolderInfoFactory.newTopFolderForTest("top");
    private final FolderInfo otherTop = FolderInfoFactory.newTopFolderForTest("otherTop");
    private final FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "a/shared"));

    @Test
    public void testAServerTakesNoHierarchyChangeFromAClient() {
        FolderInfo moved = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(top, "b"), "shared");
        FolderInfo promoted = FolderInfoFactory.changeParent(sub, null);
        FolderInfo demoted = FolderInfoFactory.changeParent(otherTop, FileInfoFactory.lookupDirectory(top, "x"));

        assertTrue(Member.refusesHierarchyChange(sub, moved, true, false), "A moved subfolder");
        assertTrue(Member.refusesHierarchyChange(sub, promoted, true, false), "A promoted subfolder");
        assertTrue(Member.refusesHierarchyChange(otherTop, demoted, true, false), "A demoted top folder");
    }

    @Test
    public void testAClientTakesNoHierarchyChangeFromAnotherClient() {
        FolderInfo moved = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(top, "b"), "shared");

        assertTrue(Member.refusesHierarchyChange(sub, moved, false, false));
    }

    @Test
    public void testARenamedSubFolderIsAMove() {
        FolderInfo renamed = FolderInfoFactory.rename(sub, "renamed");

        assertTrue(Member.refusesHierarchyChange(sub, renamed, true, false), "Its name is part of its location");
        assertFalse(Member.refusesHierarchyChange(sub, renamed, true, true), "...which a server may change");
    }

    @Test
    public void testARenamedTopFolderIsNoHierarchyChange() {
        FolderInfo renamed = FolderInfoFactory.rename(top, "renamed");

        assertFalse(Member.refusesHierarchyChange(top, renamed, true, false));
        assertFalse(Member.refusesHierarchyChange(top, renamed, false, false));
    }

    /** PFS-5850: a move inside the top folder done on one server reaches the other nodes of the cluster. */
    @Test
    public void testAServerTakesAMoveInsideTheTopFolderFromAServer() {
        FolderInfo moved = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(top, "b"), "shared");

        assertFalse(Member.refusesHierarchyChange(sub, moved, true, true));
    }

    @Test
    public void testAServerTakesNoTopFolderChangeFromAServer() {
        FolderInfo promoted = FolderInfoFactory.changeParent(sub, null);
        FolderInfo demoted = FolderInfoFactory.changeParent(otherTop, FileInfoFactory.lookupDirectory(top, "x"));

        assertTrue(Member.refusesHierarchyChange(sub, promoted, true, true));
        assertTrue(Member.refusesHierarchyChange(otherTop, demoted, true, true));
    }

    /** A client follows its server - also a folder that lost its identity on disk and is filed as a top folder. */
    @Test
    public void testAClientTakesTheHierarchyFromItsServer() {
        FolderInfo moved = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(top, "b"), "shared");
        FolderInfo asSubFolder = FolderInfoFactory.changeParent(otherTop, FileInfoFactory.lookupDirectory(top, "x"));

        assertFalse(Member.refusesHierarchyChange(sub, moved, false, true));
        assertFalse(Member.refusesHierarchyChange(otherTop, asSubFolder, false, true));
    }

    /** PFC-3640: a subfolder never moves into another top folder - not even when its server says so. */
    @Test
    public void testNoSubFolderMovesIntoAnotherTopFolder() {
        FolderInfo intoOtherTop = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(otherTop, "a"), "shared");

        assertTrue(Member.refusesHierarchyChange(sub, intoOtherTop, false, true), "On a client from its server");
        assertTrue(Member.refusesHierarchyChange(sub, intoOtherTop, true, true), "On a server from a server");
    }

    /** PFC-3637: a subfolder at another place inside the top folder mounted here - the data follows. */
    @Test
    public void testAMovedSubFolderIsAReceivedMove() {
        FolderInfo moved = FolderInfoFactory.move(sub, FileInfoFactory.lookupDirectory(top, "b"), "shared");
        FolderInfo renamed = FolderInfoFactory.rename(sub, "renamed");

        assertTrue(Member.isReceivedMove(sub, moved));
        assertTrue(Member.isReceivedMove(sub, renamed), "A renamed subfolder moves its directory");
    }

    /** PFC-3637: the same place, or no subfolder on both sides, is no move. */
    @Test
    public void testNoReceivedMoveWithoutAChangeOfPlace() {
        assertFalse(Member.isReceivedMove(sub, FolderInfoFactory.resolveConflict(sub)));
        assertFalse(Member.isReceivedMove(top, FolderInfoFactory.rename(top, "renamed")));
        assertFalse(Member.isReceivedMove(sub, FolderInfoFactory.changeParent(sub, null)), "A promotion");
    }
}
