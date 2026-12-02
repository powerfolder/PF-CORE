package de.dal33t.powerfolder.security;

import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;

import java.util.Date;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PFS-5966: the permission check with the interrupted subfolders of a tree given instead of taken from the index -
 * which knows those of the trees mounted here only. Nothing is mounted in this test, so the index knows none and the
 * index-based check lets an inheritance run past every barrier.
 * <pre>
 * Top
 * ├── open                 inheriting
 * └── barred               interrupted
 *     └── inner            inheriting
 *         └── deep         inheriting
 * </pre>
 */
public class StoredBarriersPermissionTest {

    private FolderInfo top;
    private FolderInfo open;
    private FolderInfo barred;
    private FolderInfo inner;
    private FolderInfo deep;
    private FolderInfo[] barriers;

    @BeforeEach
    public void setUp() {
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        top = FolderInfoFactory.newTopFolderForTest("Top");
        open = newSubFolder(top, "open");
        barred = FolderInfoFactory.changeInheritsPermissions(newSubFolder(top, "barred"), false);
        inner = newSubFolder(top, "barred/inner");
        deep = newSubFolder(top, "barred/inner/deep");
        barriers = new FolderInfo[] {barred};
    }

    @AfterEach
    public void tearDown() {
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.disable();
    }

    /** A grant on the top folder stops at the given barrier - the index, knowing none, lets it through. */
    @Test
    public void aGrantAboveTheBarrierStopsThere() {
        FolderPermission onTop = FolderPermission.readWrite(top);

        assertTrue(onTop.implies(FolderPermission.read(inner)), "No barrier known to the index");
        assertFalse(onTop.implies(FolderPermission.read(inner), barriers));
        assertFalse(onTop.implies(FolderPermission.read(barred), barriers));
        assertTrue(onTop.implies(FolderPermission.read(open), barriers));
    }

    /** A grant on the barrier, or behind it, reaches down. */
    @Test
    public void aGrantAtOrBehindTheBarrierReachesDown() {
        assertTrue(FolderPermission.read(barred).implies(FolderPermission.read(deep), barriers));
        assertTrue(FolderPermission.read(inner).implies(FolderPermission.read(deep), barriers));
        assertFalse(FolderPermission.read(inner).implies(FolderPermission.read(barred), barriers));
    }

    /** No barriers given is no barrier - an empty array is not the index. */
    @Test
    public void noBarriersGivenIsNoBarrier() {
        assertTrue(FolderPermission.read(top).implies(FolderPermission.read(inner), new FolderInfo[0]));
    }

    /** Account and group, nested groups included, decide by the same rule. */
    @Test
    public void accountsAndGroupsUseTheGivenBarriers() {
        Group parent = new Group("Parent");
        parent.grant(FolderPermission.admin(top));
        Group child = new Group("Child");
        child.addParent(parent);
        Account member = new Account();
        member.addGroup(child);

        assertEquals(AccessMode.ADMIN, member.getAllowedAccess(inner), "No barrier known to the index");
        assertEquals(AccessMode.NO_ACCESS, member.getAllowedAccess(inner, barriers));
        assertFalse(member.hasReadPermissions(deep, barriers));
        assertTrue(member.hasReadPermissions(open, barriers));
        assertFalse(child.hasPermission(FolderPermission.read(inner), barriers));

        Account reader = new Account();
        reader.grant(FolderPermission.read(barred));
        assertEquals(AccessMode.READ, reader.getAllowedAccess(deep, barriers));
    }

    /** The innermost barrier governs: a grant on the outer one does not reach past the inner one. */
    @Test
    public void theInnermostBarrierGoverns() {
        FolderInfo innerBarrier = FolderInfoFactory.changeInheritsPermissions(inner, false);
        FolderInfo[] nested = {barred, innerBarrier};

        assertFalse(FolderPermission.read(barred).implies(FolderPermission.read(deep), nested));
        assertTrue(FolderPermission.read(innerBarrier).implies(FolderPermission.read(deep), nested));
    }

    /** An inheriting row at the location of a barrier - a stale one - is governed by the barrier. */
    @Test
    public void aRowAtTheBarrierIsGovernedByIt() {
        FolderInfo stale = newSubFolder(top, "barred");

        assertFalse(FolderPermission.read(top).implies(FolderPermission.read(stale), barriers));
    }

    private static FolderInfo newSubFolder(FolderInfo top, String path) {
        DirectoryInfo location = (DirectoryInfo) FileInfoFactory.unmarshallExistingFile(top, path,
            null, 0, null, null, new Date(), 1, null, true, null);
        return FolderInfoFactory.newFolder(location);
    }
}
