package de.dal33t.powerfolder.light;


import de.dal33t.powerfolder.security.FolderPermission;

import java.lang.ref.WeakReference;
import java.util.Collections;


import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
/**
 * PFS-5926: a permission carries a copy of its folder, location included, and the access to a path is resolved from
 * it. After the subfolder moved, an account still holding the old copy - cached for minutes - opened the subfolder
 * empty: its own permission no longer enclosed the path, and the barrier above it answered instead.
 */
public class FolderInfoMovedSubFolderTest {

    @Test
    public void testThePathIsResolvedAtTheCurrentLocation() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Workspace");
        String id = "pfs5926-moved-" + System.nanoTime();
        // Two copies of the same folder - not through the factory, which interns and would hand back the first
        FolderInfo held = new FolderInfo("S", id, 1, FileInfoFactory.lookupDirectory(top, "old"));
        FolderInfo moved = new FolderInfo("S", id, 2, FileInfoFactory.lookupDirectory(top, "new"));
        moved.intern(true);

        FolderInfo governing = FolderInfo.findEnclosingSubFolder(Collections.singletonList(held), top,
            "new/S/file.txt");

        assertNotNull(governing, "The permission still encloses the moved subfolder");
        assertEquals(id, governing.getId());
        assertEquals("new/S", governing.locationPath());
        assertSame(moved, governing);
    }

    /** PFS-6192: the replaced instance is gone and nobody but the pool has the moved folder - a permission follows. */
    @Test
    public void testAPermissionFollowsTheMoveAfterGarbageCollection() throws InterruptedException {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Top");
        String id = "pfs6192-moved-" + System.nanoTime();
        FolderPermission copy = FolderPermission.read(
            new FolderInfo("S", id, 1, FileInfoFactory.lookupDirectory(top, "old")));
        WeakReference<FolderInfo> replaced = new WeakReference<>(
            new FolderInfo("S", id, 1, FileInfoFactory.lookupDirectory(top, "old")).intern());
        assertEquals("old/S", copy.getFolder().locationPath());
        new FolderInfo("S", id, 2, FileInfoFactory.lookupDirectory(top, "new")).intern(true);
        for (int i = 0; i < 300 && replaced.get() != null; i++) {
            System.gc();
            Thread.sleep(100);
        }
        assertNull(replaced.get(), "The replaced instance is collected");

        assertEquals("new/S", copy.getFolder().locationPath());
    }

    /** A folder nobody mounted is not in the pool - its copy is all there is, and it is not put there. */
    @Test
    public void testACopyOfAFolderNotInThePoolIsTakenAsItIs() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Workspace");
        FolderInfo held = new FolderInfo("S", "pfs5926-alone-" + System.nanoTime(), 1,
            FileInfoFactory.lookupDirectory(top, "area"));

        assertSame(held, FolderInfo.findEnclosingSubFolder(Collections.singletonList(held), top, "area/S/file.txt"));
        assertSame(held, held.latest(), "Not put into the pool by the lookup");
    }

    /** PFC-3640: the same folder at the same place - same top folder, same location; a moved one is not there. */
    @Test
    public void testIsAtLocationOf() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Top");
        FolderInfo otherTop = FolderInfoFactory.newTopFolderForTest("Other");
        String id = "pfc3640-place-" + System.nanoTime();
        FolderInfo here = new FolderInfo("S", id, 1, FileInfoFactory.lookupDirectory(top, "area"));

        assertTrue(here.isAtLocationOf(new FolderInfo("S", id, 2, FileInfoFactory.lookupDirectory(top, "area"))));
        assertFalse(here.isAtLocationOf(new FolderInfo("S", id, 2, FileInfoFactory.lookupDirectory(top, "other"))));
        assertFalse(here.isAtLocationOf(new FolderInfo("T", id, 2, FileInfoFactory.lookupDirectory(top, "area"))));
        assertFalse(here.isAtLocationOf(new FolderInfo("S", id, 2, FileInfoFactory.lookupDirectory(otherTop, "area"))));
        assertTrue(top.isAtLocationOf(new FolderInfo("Renamed", top.getId(), 1, null)), "A renamed top folder stays");
        assertFalse(top.isAtLocationOf(otherTop), "Two top folders are not one");
    }

    /** PFC-3669: the depth of a folder inside its top folder. */
    @Test
    public void testLocationDepth() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Top");

        assertEquals(-1, top.locationDepth());
        assertEquals(0, new FolderInfo("S", "pfc3669-a-" + System.nanoTime(), 1,
            FileInfoFactory.lookupDirectory(top, "")).locationDepth());
        assertEquals(1, new FolderInfo("S", "pfc3669-b-" + System.nanoTime(), 1,
            FileInfoFactory.lookupDirectory(top, "area")).locationDepth());
    }
}
