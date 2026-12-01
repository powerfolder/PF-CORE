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

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.FolderSettings;
import de.dal33t.powerfolder.disk.InterruptedSubFolderIndex;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.event.FolderRepositoryAdapter;
import de.dal33t.powerfolder.event.FolderRepositoryEvent;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PFS-5850 / PFS-5528: what happens today when a shared subfolder is moved, renamed or copied.
 * <p>
 * A shared subfolder is a folder of its own whose identity IS its location inside the top folder
 * ({@link FolderInfo#locationPath()}), and an interrupted one owns its content database on top of
 * that. The web offers copy, cut/paste, rename and drag&drop on its row like on any other directory,
 * and the execution behind those actions knows nothing about it. These tests pin what that costs -
 * they are written to FAIL until the move operation carries the folder along, and each one names the behaviour it
 * expects instead.
 * <p>
 * One controller, no network: everything here happens inside one repository.
 */
public class SubFolderMoveTest extends ControllerTestCase {

    private static final String PARENT_DIR = "structure";
    private static final String SHARED_DIR = PARENT_DIR + "/shared";

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        // Process-wide and off by default in production - the interrupted cases need it.
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        setupTestFolder(SyncProfile.HOST_FILES);
    }

    @AfterEach
    @Override
    protected void tearDown() throws Exception {
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.disable();
        super.tearDown();
    }

    /**
     * Renaming the directory of a share on disk - what {@code FilesAPIServlet.rename} does - leaves the
     * registration pointing at the old path. The next mount derives the base dir from that stale
     * location and hands the folder an empty directory next to its own data.
     */
    @Test
    public void testRenamingCarriesTheShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path oldDir = subFolder.getLocalBase();
        Path newDir = oldDir.resolveSibling("renamed");

        subFolder = subFolder.move(PARENT_DIR + "/renamed");

        assertNotNull(subFolder, "The rename must not be refused");
        assertTrue(Files.exists(newDir.resolve("content.txt")), "The data is at the new path");
        assertFalse(Files.exists(oldDir), "Nothing is left at the old path");
        assertEquals(PARENT_DIR + "/renamed", subFolder.getInfo().locationPath(), "The share must follow the directory it stands for");
        // correctSubFolderBaseDir derives the base from the location on every mount - so the location
        // is what decides whether the folder finds its data again after a restart.
        Path derivedBase = getFolder().getLocalBase().resolve(subFolder.getInfo().locationPath());
        assertEquals(newDir, derivedBase, "The derived base must be the directory that holds the data");
    }

    /**
     * Moving the directory the way the web does it - copy to the target, then delete the source -
     * dissolves the share on the way: {@code unshareSubFoldersIn} removes every share at or below the
     * deleted directory, and the data reappears at the target as an ordinary directory.
     */
    @Test
    public void testMovingCarriesTheShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path target = getFolder().getLocalBase().resolve("moved");

        subFolder = subFolder.move("moved");

        assertNotNull(subFolder, "The move must not be refused");
        assertTrue(Files.exists(target.resolve("content.txt")), "The content is at the target");
        assertNotNull(getController().getFolderRepository().getFolder(subFolder.getInfo()), "The share must survive the move - it is a folder, not a directory");
        assertEquals("moved", subFolder.getInfo().locationPath(), "...and it must name its new location");
    }

    /**
     * A move unmounts the folder, moves the directory and mounts it again. In that window a scan of
     * the folder above would "repair" the very disagreement the move is making: it sees the old
     * directory gone and dissolves the share. It has to recognise a move in flight - and let go of it
     * again when it is over.
     */
    @Test
    public void testAMoveInFlightIsProtectedFromTheSelfHealers() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        FolderRepository repository = getController().getFolderRepository();
        assertFalse(repository.isMoving(subFolder.getInfo()), "Nothing is moving yet");

        Folder moved = subFolder.move("moved");
        assertNotNull(moved, "The move must not be refused");

        assertFalse(repository.isMoving(moved.getInfo()), "The mark is gone once the move is done");
        // The hierarchy check in the constructor of the mounted instance changes nothing (PFC-3640).
        assertTrue(moved.getInfo().isSubFolder(), "The moved folder is still a subfolder");
        assertEquals("moved", moved.getInfo().locationPath());
        assertSame(moved, repository.findSubFolder(FileInfoFactory.lookupDirectory(getFolder().getInfo(), "moved")), "...and the share is still registered");
    }

    /**
     * The rows of the moved subtree keep their identity: same OID, one version further. A move that let
     * the scanner rediscover the content instead would hand out new OIDs - and every public link into
     * the subtree points at one, so they would all die on a rename.
     */
    @Test
    public void testMovingKeepsTheIdentityOfTheRows() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());

        FileInfo before = getFolder().getFileInfo(SHARED_DIR + "/content.txt");
        assertNotNull(before, "Precondition: the row is known");
        String oidBefore = before.getOID();

        subFolder.move("moved");
        scanFolder(getFolder());

        FileInfo after = getFolder().getFileInfo("moved/content.txt");
        assertNotNull(after, "The row must be at the new location");
        assertEquals(oidBefore, after.getOID(), "...and it must be the same row");
        assertTrue(after.getVersion() > before.getVersion(), "...one version further, so peers take it");
    }

    /**
     * PFS-5976: the old names go; a deletion among them is not re-addressed - written as an existing file at the new
     * place, it came back to life.
     */
    @Test
    public void testMovingDropsTheOldNamesAndDoesNotReviveADeletion() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        Path gone = TestHelper.createRandomFile(subFolder.getLocalBase(), "gone.txt");
        scanFolder(getFolder());
        Files.delete(gone);
        scanFolder(getFolder());
        FileInfo deletion = getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            SHARED_DIR + "/gone.txt"), null);
        assertTrue(deletion != null && deletion.isDeleted(), "Sanity: the deletion is recorded");

        subFolder.move("moved");

        assertNull(getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            SHARED_DIR + "/content.txt"), null), "The old name is gone");
        assertFalse(getFolder().getFileInfo("moved/content.txt").isDeleted(), "The moved one is alive");
        FileInfo revived = getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            "moved/gone.txt"), null);
        assertTrue(revived == null || revived.isDeleted(), "A deleted file does not come back at the new place");
    }

    /** A move onto an existing directory is refused, and refusing must leave everything as it was. */
    @Test
    public void testMoveOntoAnExistingDirectoryChangesNothing() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        Files.createDirectories(getFolder().getLocalBase().resolve("occupied"));
        scanFolder(getFolder());

        assertNull(subFolder.move("occupied"), "The move must be refused");

        assertEquals(SHARED_DIR, subFolder.getInfo().locationPath(), "The share keeps its location");
        assertSame(subFolder, getController().getFolderRepository().getFolder(subFolder.getInfo()), "...and stays the folder it was");
        assertTrue(Files.exists(subFolder.getLocalBase()), "...with its data where it was");
    }

    /**
     * The subfolders below a moved one travel with it. Their location is stored in TOP-folder
     * coordinates, so re-pointing only the moved folder would leave every nested one naming a path
     * that is gone - and the base derived from it an empty directory beside the real data.
     */
    @Test
    public void testMovingCarriesNestedShares() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
        scanFolder(getFolder());

        outer = outer.move("moved");
        assertNotNull(outer, "The move must not be refused");

        assertEquals("moved/inner", inner.getInfo().locationPath(), "The nested share must follow its parent");
        assertTrue(Files.exists(getFolder().getLocalBase().resolve("moved/inner/deep.txt")), "...and its content moved with it");
    }

    /**
     * PFS-5926: the nested share is mounted where its data now is. Its identity followed the move, its base did
     * not - opened by its own id it read the old place, and every file of it failed.
     */
    @Test
    public void testANestedShareIsMountedAtItsNewPlace() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
        scanFolder(getFolder());

        assertNotNull(outer.move("moved"), "The move must not be refused");

        Folder mounted = getController().getFolderRepository().getFolder(inner.getInfo());
        assertNotNull(mounted, "The nested share stays mounted");
        assertEquals(getFolder().getLocalBase().resolve("moved/inner").toAbsolutePath(),
            mounted.getLocalBase().toAbsolutePath(),
            "...at the new place");
        assertTrue(Files.exists(mounted.getLocalBase().resolve("deep.txt")), "...where its content is");
    }

    /**
     * PFS-5976: a share inside an interrupted one borrows that one's database. Moving the outer share
     * remounted the inheriting one while the fileInfos it reads still named the old place - "FileInfo not in
     * subfolder", the remaining nested shares were never rebased and the database never learned the move.
     */
    @Test
    public void testMovingCarriesSharesNestedBehindABarrier() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder barrier = shareSubDirectory(SHARED_DIR + "/barrier");
        TestHelper.createRandomFile(barrier.getLocalBase(), "restricted.txt");
        // Several, so that one of them comes before the barrier - the repository hands them out in hash order
        List<Folder> inners = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Folder inner = shareSubDirectory(SHARED_DIR + "/barrier/inner" + i);
            TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
            inners.add(inner);
        }
        scanFolder(getFolder());
        barrier.setInheritsPermissions(false);
        scanFolder(getController().getFolderRepository().getFolder(barrier.getInfo()));

        assertNotNull(outer.move("moved"), "The move must not be refused");

        FolderRepository repository = getController().getFolderRepository();
        Path movedBase = getFolder().getLocalBase().resolve("moved");
        Folder movedBarrier = repository.getFolder(barrier.getInfo());
        assertNotNull(movedBarrier, "The interrupted share stays mounted");
        assertEquals(movedBase.resolve("barrier").toAbsolutePath(), movedBarrier.getLocalBase().toAbsolutePath());
        assertNotNull(movedBarrier.getFileInfo("restricted.txt"), "...and reads its fileInfos");
        for (Folder inner : inners) {
            Folder movedInner = repository.getFolder(inner.getInfo());
            assertNotNull(movedInner, inner + ": the share behind the barrier stays mounted");
            assertEquals(movedBase.resolve("barrier/" + inner.getName()).toAbsolutePath(),
                movedInner.getLocalBase().toAbsolutePath(), inner + ": at the new place");
            assertNotNull(movedInner.getFileInfo("deep.txt"), inner + ": still reads its fileInfos");
        }
    }

    /**
     * PFS-5976: the open search index of an interrupted share below holds a file inside the directory - Windows
     * refused to rename it, and the move of the share around it with it.
     */
    @Test
    public void testAnOpenIndexBelowDoesNotBlockTheMove() throws IOException {
        ConfigurationEntry.SEARCH_INDEX_ENABLED.setValue(getController(), true);
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder barrier = shareSubDirectory(SHARED_DIR + "/barrier");
        TestHelper.createRandomFile(barrier.getLocalBase(), "restricted.txt");
        scanFolder(getFolder());
        barrier.setInheritsPermissions(false);
        Folder interrupted = getController().getFolderRepository().getFolder(barrier.getInfo());
        assertTrue(interrupted.getSearchIndexManager().isSearchable(), "Precondition: its index is open");

        assertNotNull(outer.move("moved"), "The move must not be refused");
        Folder moved = getController().getFolderRepository().getFolder(barrier.getInfo());
        assertNotNull(moved.getSearchIndexManager(), "The share below has its index again");
    }

    /**
     * PFS-5976: a nested share that cannot be rebased is unmounted - the others are rebased all the same, its
     * identity names the new place for the server to store, and the barrier of an interrupted one guards the new
     * place instead of the old one that is gone.
     */
    @Test
    public void testANestedShareThatCannotBeRebasedStaysGuardedAtTheNewPlace() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder failing = shareSubDirectory(SHARED_DIR + "/failing");
        TestHelper.createRandomFile(failing.getLocalBase(), "restricted.txt");
        Folder other = shareSubDirectory(SHARED_DIR + "/other");
        scanFolder(getFolder());
        failing.setInheritsPermissions(false);
        FolderRepository repository = getController().getFolderRepository();
        Folder interrupted = repository.getFolder(failing.getInfo());
        // Without its settings the rebase throws
        FolderSettings.removeEntries(getController().getConfig(), interrupted.getConfigEntryId());

        assertNotNull(outer.move("moved"), "The move goes through");

        Path movedBase = getFolder().getLocalBase().resolve("moved");
        assertEquals(movedBase.resolve("other").toAbsolutePath(),
            repository.getFolder(other.getInfo()).getLocalBase().toAbsolutePath(), "The others are rebased");
        assertNull(repository.getFolder(failing.getInfo()), "The failing one is unmounted");
        assertEquals("moved/failing", interrupted.getInfo().locationPath(), "...its identity names the new place");
        assertTrue(getFolder().isInInterruptedSubFolder(movedBase.resolve("failing/restricted.txt")),
            "...and its barrier guards it there");
    }

    /**
     * PFS-5976: a share whose location names a place without data while its configured base holds the data and its
     * identity - a rename that failed halfway. Mounted, it takes the place of its data as its location: the barrier
     * and the base agree again, and the next mount does not ask once more.
     */
    @Test
    public void testAShareMountsWhereItsDataIs() throws IOException {
        getController().getMySelf().setServer(true);
        Folder share = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(share.getLocalBase(), "kept.txt");
        FolderRepository repository = getController().getFolderRepository();
        FolderSettings settings = FolderSettings.load(getController(), share.getConfigEntryId());
        FolderInfo info = share.getInfo();
        Path oldBase = share.getLocalBase();
        repository.removeFolder(share, false);
        Path data = getFolder().getLocalBase().resolve(PARENT_DIR + "/renamed");
        Files.move(oldBase, data);
        List<FolderRepositoryEvent> created = new CopyOnWriteArrayList<>();
        repository.addFolderRepositoryListener(new FolderRepositoryAdapter() {
            @Override
            public void folderCreated(FolderRepositoryEvent e) {
                created.add(e);
            }

            @Override
            public boolean fireInEventDispatchThread() {
                return false;
            }
        });

        Folder mounted = repository.createFolder(info, settings.changeBaseDir(data));

        assertEquals(PARENT_DIR + "/renamed", mounted.getInfo().locationPath(), "The location follows the data");
        assertEquals(data.toAbsolutePath(), mounted.getLocalBase().toAbsolutePath(), "...the base stays with it");
        assertFalse(Files.exists(oldBase), "No empty directory at the old place");
        assertEquals(1, created.size(), "Mounted once");
        assertEquals(SHARED_DIR, created.get(0).getOldLocationPath(), "The server is told where the share was");

        repository.removeFolder(mounted, false);
        repository.createFolder(mounted.getInfo(), settings.changeBaseDir(data));
        assertNull(created.get(1).getOldLocationPath(), "...and only when it moved");
    }

    /**
     * PFS-5976: a rebase that fails after the unmount kept nothing of the share - without its config entry the static
     * mounter never mounted it again. It stays configured at the new place.
     */
    @Test
    public void testARebaseThatFailsKeepsTheShareConfiguredAtTheNewPlace() throws IOException {
        Folder share = shareSubDirectory(SHARED_DIR);
        FolderRepository repository = getController().getFolderRepository();
        Path newBase = Files.createDirectories(getFolder().getLocalBase().resolve(PARENT_DIR + "/elsewhere"));
        // Refuses every mount below the top folder
        ConfigurationEntry.FOLDER_CREATE_IN_BASEDIR_ONLY.setValue(getController(), true);
        try {
            assertThrows(IllegalStateException.class, () -> repository.rebaseLocalFolder(share, newBase));
        } finally {
            ConfigurationEntry.FOLDER_CREATE_IN_BASEDIR_ONLY.setValue(getController(), false);
        }

        FolderSettings kept = FolderSettings.load(getController(), share.getConfigEntryId());
        assertNotNull(kept, "The share stays configured");
        assertEquals(newBase.toAbsolutePath(), kept.getLocalBaseDir().toAbsolutePath(), "...at the new place");
    }

    /** PFS-5976: a client follows the location of its server - only the server can store a moved one. */
    @Test
    public void testAClientKeepsTheLocationOfItsServer() throws IOException {
        Folder share = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(share.getLocalBase(), "kept.txt");
        FolderRepository repository = getController().getFolderRepository();
        FolderSettings settings = FolderSettings.load(getController(), share.getConfigEntryId());
        FolderInfo info = share.getInfo();
        repository.removeFolder(share, false);
        Path data = getFolder().getLocalBase().resolve(PARENT_DIR + "/renamed");
        Files.move(share.getLocalBase(), data);

        Folder mounted = repository.createFolder(info, settings.changeBaseDir(data));

        assertEquals(info.locationPath(), mounted.getInfo().locationPath(), "The location stays");
    }

    /**
     * An interrupted subfolder owns its rows, so its directory row leaves the top folder (PFC-3575) -
     * it cannot be addressed through a row of its parent any more. What must stay is the resolution by
     * LOCATION: that is how a file operation names the subfolder it is about to move or copy.
     */
    @Test
    public void testInterruptedSubFolderStaysResolvableByItsLocation() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo location = FileInfoFactory.lookupDirectory(getFolder().getInfo(), SHARED_DIR);
        assertNull(getFolder().getDAO().find(location, null), "The directory row leaves the top folder with the content (PFC-3575)");
        assertSame(subFolder, getController().getFolderRepository().findSubFolder(location), "...but the subfolder must still be resolvable by its location");
    }

    /**
     * AK-8 (customer spec 5): copying a directory that holds a subfolder with interrupted inheritance must
     * carry the interruption - the copy is decoupled from the target parent and takes over the explicit
     * permissions of the template. Today the copy is bytes and nothing else.
     */
    @Test
    public void testCopyingCarriesTheInterruption() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        subFolder.setInheritsPermissions(false);

        Map<FolderInfo, Folder> created = getFolder().copyTree(PARENT_DIR, "copy-of-structure");

        assertNotNull(created, "The copy must not be refused");
        assertEquals(1, created.size(), "AK-8: the copy of the interrupted subfolder must be a subfolder of its own");
        Folder copy = created.get(subFolder.getInfo());
        assertNotNull(copy, "...keyed by the template it was copied from");
        assertEquals("copy-of-structure/shared", copy.getInfo().locationPath(), "...at the copied location");
        assertFalse(copy.getInfo().inheritsPermissions(), "...with the interruption of the template");
        assertTrue(Files.exists(copy.getLocalBase().resolve("secret.txt")), "...and the content of the template");
        assertFalse(copy.getId().equals(subFolder.getId()), "The template keeps its own identity");
    }

    /**
     * The copy is an unfiltered walk of the file tree, so the system directory of a share travels with
     * it - a second folder database inside a directory that is not a folder.
     */
    @Test
    public void testCopyingCarriesTheSystemDirectory() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo sourceDir = (DirectoryInfo) getFolder().getFileInfo(PARENT_DIR);
        Path target = getFolder().getLocalBase().resolve("copy-of-structure");
        assertTrue(getFolder().copy(sourceDir, target));

        assertFalse(Files.exists(target.resolve("shared").resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR)), "The system directory of the nested share must not be copied along");
    }

    /**
     * Copying a directory that CONTAINS an interrupted subfolder copies everything behind the barrier,
     * whatever the caller may read. The barrier is a permission boundary; the copy walks straight
     * through it.
     */
    @Test
    public void testCopyingReadsPastABarrier() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo parentDir = (DirectoryInfo) getFolder().getFileInfo(PARENT_DIR);
        Path target = getFolder().getLocalBase().resolve("copy-of-structure");
        assertTrue(getFolder().copy(parentDir, target));

        assertFalse(Files.exists(target.resolve("shared/secret.txt")), "Content behind the barrier must not travel into the copy unchecked");
    }

    /**
     * The barrier index keeps an ABSOLUTE path per interrupted subfolder. After the directory moved,
     * that path names a directory that no longer exists, while the real data sits unguarded.
     */
    @Test
    public void testMovedInterruptedSubFolderTakesItsBarrierAlong() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        subFolder = subFolder.move("moved");
        assertNotNull(subFolder, "The move must not be refused");

        FolderInfo[] barriers = InterruptedSubFolderIndex.barriersOf(getFolder().getInfo());
        assertEquals(1, barriers.length, "Precondition: the subfolder is still a barrier");
        assertEquals("moved", barriers[0].locationPath(), "The barrier must follow the data, not stay at the old location");
    }

    /** INT-1978: a copy reads and writes inside the folder only - no absolute path, no '..', no system directory. */
    @Test
    public void testCopyingStaysInsideTheFolder() throws IOException {
        Path base = getFolder().getLocalBase();
        TestHelper.createRandomFile(Files.createDirectories(base.resolve(PARENT_DIR)), "content.txt");
        Path outside = Files.createDirectories(base.toAbsolutePath().getParent().resolveSibling("outside-1978"));
        TestHelper.createRandomFile(outside, "secret.txt");
        scanFolder(getFolder());

        String[] sources = {outside.toAbsolutePath().toString(), "../" + outside.getFileName(),
            PARENT_DIR + "/../../" + outside.getFileName()};
        for (String source : sources) {
            assertNull(getFolder().copyTree(source, "copies"), source + ": a source outside the folder");
        }
        String[] targets = {".PowerFolder/lp" + getFolder().getId() + ".json", ".powerfolder/x", ".PowerFolder./x",
            outside.resolve("stolen").toAbsolutePath().toString(), "../stolen", PARENT_DIR + "/inner"};
        for (String target : targets) {
            assertNull(getFolder().copyTree(PARENT_DIR, target), target + ": a target outside the folder or the source");
        }
        assertFalse(Files.exists(base.resolve("copies")), "Nothing was copied");
        assertFalse(Files.exists(base.resolve(PARENT_DIR + "/inner")), "...not into the source either");
        assertFalse(Files.exists(base.resolve(".PowerFolder/x")), "...not into the system directory");
        assertFalse(Files.exists(outside.resolve("stolen")), "...nor outside");

        assertNotNull(getFolder().copyTree(PARENT_DIR, "copies"), "A copy inside the folder still works");
        assertTrue(Files.exists(base.resolve("copies/content.txt")));
    }

    /** INT-1978: the copy follows links - a source holding one that leads out is not copied at all. */
    @Test
    public void testCopyingRefusesALinkLeadingOut() throws IOException {
        Path base = getFolder().getLocalBase();
        Path outside = Files.createDirectories(base.toAbsolutePath().getParent().resolveSibling("outside-link"));
        TestHelper.createRandomFile(outside, "secret.txt");
        Path dir = Files.createDirectories(base.resolve(PARENT_DIR));
        TestHelper.createRandomFile(dir, "content.txt");
        Assumptions.assumeTrue(FolderLocationTest.createLink(dir.resolve("link"), outside),
            "Links cannot be created here");
        scanFolder(getFolder());

        assertNull(getFolder().copyTree(PARENT_DIR, "copies"), "A directory holding the link");
        assertNull(getFolder().copyTree(PARENT_DIR + "/link", "copies"), "The link itself");
        assertFalse(Files.exists(base.resolve("copies")), "Nothing was copied");

        DirectoryInfo sourceDir = (DirectoryInfo) getFolder().getFileInfo(PARENT_DIR);
        assertNotNull(sourceDir, "Precondition: the directory is scanned in");
        assertFalse(getFolder().copy(sourceDir, base.resolve("plain-copy")), "The plain copy (web move) as well");
        assertFalse(Files.exists(base.resolve("plain-copy/link/secret.txt")), "...reads nothing through the link");
    }

    /** INT-1978: what the copy leaves out is not checked for links either - the system directory of a share. */
    @Test
    public void testALinkInsideTheSystemDirectoryDoesNotStopTheCopy() throws IOException {
        Path base = getFolder().getLocalBase();
        Path outside = Files.createDirectories(base.toAbsolutePath().getParent().resolveSibling("outside-sys"));
        Path systemDir = Files.createDirectories(base.resolve(PARENT_DIR + "/" + Constants.POWERFOLDER_SYSTEM_SUBDIR));
        TestHelper.createRandomFile(base.resolve(PARENT_DIR), "content.txt");
        Assumptions.assumeTrue(FolderLocationTest.createLink(systemDir.resolve("link"), outside),
            "Links cannot be created here");
        scanFolder(getFolder());

        assertNotNull(getFolder().copyTree(PARENT_DIR, "copies"));
        assertTrue(Files.exists(base.resolve("copies/content.txt")));
        assertFalse(Files.exists(base.resolve("copies/" + Constants.POWERFOLDER_SYSTEM_SUBDIR)));
    }

    /** INT-1978: a subfolder moves to a place inside its top folder only. */
    @Test
    public void testMovingStaysInsideTheTopFolder() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path outside = getFolder().getLocalBase().toAbsolutePath().getParent().resolveSibling("outside-move");

        String[] targets = {outside.toAbsolutePath().toString(), "../outside-move", "moved/../../outside-move",
            ".PowerFolder/moved", "moved/.powerfolder", ".PowerFolder./moved"};
        for (String target : targets) {
            assertNull(subFolder.move(target), target + ": not a place inside the top folder");
        }
        assertEquals(SHARED_DIR, subFolder.getInfo().locationPath(), "Nothing moved");
        assertTrue(Files.exists(subFolder.getLocalBase().resolve("content.txt")));
        assertFalse(Files.exists(outside), "...nothing outside");

        assertNotNull(subFolder.move("moved"), "A move inside the top folder still works");
    }

    /**
     * PFC-3637: a move done on the server reaches this node as the moved identity. The data follows it, and the
     * received version is kept - one raised here once more is answered with a higher one, back and forth.
     */
    @Test
    public void testAReceivedMoveCarriesTheDataOfAnInterruptedShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        subFolder.setInheritsPermissions(false);
        subFolder = getController().getFolderRepository().getFolder(subFolder.getInfo());
        Path oldDir = subFolder.getLocalBase();
        FolderInfo received = Folder.atLocation(getFolder(), subFolder.getInfo(), "moved");

        Folder moved = subFolder.moveTo(received);

        assertNotNull(moved, "The move must not be refused");
        assertEquals(received.getVersion(), moved.getInfo().getVersion(), "The version of the sender is kept");
        assertEquals("moved", moved.getInfo().locationPath());
        assertTrue(Files.exists(getFolder().getLocalBase().resolve("moved/secret.txt")), "The data followed");
        assertFalse(Files.exists(oldDir), "...nothing is left at the old place");
        assertEquals("moved", InterruptedSubFolderIndex.barriersOf(getFolder().getInfo())[0].locationPath(),
            "The barrier guards the new place");
    }

    /** PFC-3637: an inheriting share - its fileInfos keep their identity like on the sending side. */
    @Test
    public void testAReceivedMoveCarriesTheDataOfAnInheritingShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        String oid = getFolder().getFileInfo(SHARED_DIR + "/content.txt").getOID();
        FolderInfo received = Folder.atLocation(getFolder(), subFolder.getInfo(), PARENT_DIR + "/renamed");

        Folder moved = subFolder.moveTo(received);

        assertNotNull(moved, "The move must not be refused");
        assertEquals(received.getVersion(), moved.getInfo().getVersion());
        assertTrue(Files.exists(getFolder().getLocalBase().resolve(PARENT_DIR + "/renamed/content.txt")));
        assertEquals(oid, getFolder().getFileInfo(PARENT_DIR + "/renamed/content.txt").getOID(), "Same fileInfo");
    }

    /**
     * PFC-3637: the data got to the new place on its own - the identity follows it, and the share and the one nested
     * in it are mounted there.
     */
    @Test
    public void testAReceivedMoveOntoItsDataTakesTheLocation() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path newBase = Files.createDirectories(getFolder().getLocalBase().resolve("moved/inner")).getParent();
        FolderInfo received = Folder.atLocation(getFolder(), subFolder.getInfo(), "moved");

        Folder moved = subFolder.moveTo(received);

        assertNotNull(moved, "An inheriting share takes the location");
        assertEquals(received.getVersion(), moved.getInfo().getVersion());
        assertEquals("moved", moved.getInfo().locationPath());
        assertEquals(newBase.toAbsolutePath(), moved.getLocalBase().toAbsolutePath(), "Mounted at its new place");
        Folder movedInner = getController().getFolderRepository().getFolder(inner.getInfo());
        assertEquals("moved/inner", movedInner.getInfo().locationPath(), "The nested share follows");
        assertEquals(newBase.resolve("inner").toAbsolutePath(), movedInner.getLocalBase().toAbsolutePath());
    }

    /**
     * PFC-3637: a received move whose directory cannot move is put back completely - the identity as it was, and the
     * fileInfos at their old place with their identity.
     */
    @Test
    public void testAReceivedMoveThatIsRefusedOnDiskChangesNothing() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        String oid = getFolder().getFileInfo(SHARED_DIR + "/content.txt").getOID();
        FolderInfo before = subFolder.getInfo();
        Path oldBase = subFolder.getLocalBase();
        FolderRepository repository = getController().getFolderRepository();
        repository.setBasePathGuard((folderInfo, base) -> !base.endsWith("moved"));
        try {
            assertNull(subFolder.moveTo(Folder.atLocation(getFolder(), before, "moved")), "The move fails");
        } finally {
            repository.setBasePathGuard(null);
        }

        Folder mounted = repository.getFolder(before);
        assertEquals(before.getVersion(), mounted.getInfo().getVersion(), "The identity as it was");
        assertEquals(SHARED_DIR, mounted.getInfo().locationPath());
        assertEquals(oldBase.toAbsolutePath(), mounted.getLocalBase().toAbsolutePath());
        assertEquals(oid, getFolder().getFileInfo(SHARED_DIR + "/content.txt").getOID(), "The fileInfo is back");
        FileInfo atNewPlace = getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            "moved/content.txt"), null);
        assertNull(atNewPlace, "...and not at the new place");
    }

    /**
     * PFC-3637: the directory move itself fails - Windows refuses to rename a directory with a file open inside. The
     * folder was mounted again under the new identity at the new place; it is put back at its old place.
     */
    @Test
    public void testAReceivedMoveThatFailsOnDiskIsPutBack() throws IOException {
        Assumptions.assumeTrue(OSUtil.isWindowsSystem(), "Needs a directory Windows refuses to rename");
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        Path file = TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        FolderInfo before = subFolder.getInfo();
        Path oldBase = subFolder.getLocalBase();
        Path newBase = getFolder().getLocalBase().resolve("moved");

        try (RandomAccessFile open = new RandomAccessFile(file.toFile(), "rw")) {
            assertNull(subFolder.moveTo(Folder.atLocation(getFolder(), before, "moved")), "The move fails");
        }

        Folder mounted = getController().getFolderRepository().getFolder(before);
        assertEquals(before.getVersion(), mounted.getInfo().getVersion(), "The identity as it was");
        assertEquals(SHARED_DIR, mounted.getInfo().locationPath());
        assertEquals(oldBase.toAbsolutePath(), mounted.getLocalBase().toAbsolutePath(), "Mounted at its old place");
        assertTrue(Files.exists(oldBase.resolve("content.txt")));
        assertFalse(Files.exists(newBase), "Nothing left at the new place");
        assertNotNull(getFolder().getFileInfo(SHARED_DIR + "/content.txt"), "The fileInfo is back");
    }

    /** PFC-3637: a refused received move is not tried again with every folder list - only with a higher version. */
    @Test
    public void testARefusedReceivedMoveWaitsForAHigherVersion() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        subFolder.setInheritsPermissions(false);
        FolderRepository repository = getController().getFolderRepository();
        FolderInfo before = repository.getFolder(subFolder.getInfo()).getInfo();
        Path occupied = Files.createDirectories(getFolder().getLocalBase().resolve("occupied"));
        FolderInfo received = Folder.atLocation(getFolder(), before, "occupied");

        repository.moveReceivedSubFolders(List.of(received));
        Files.delete(occupied);
        repository.moveReceivedSubFolders(List.of(received));

        assertEquals(SHARED_DIR, repository.getFolder(before).getInfo().locationPath(), "Not tried again");

        FolderInfo higher = FolderInfoFactory.resolveConflict(received);
        repository.moveReceivedSubFolders(List.of(higher));

        assertEquals("occupied", repository.getFolder(before).getInfo().locationPath(), "A higher version moves it");
    }

    /** PFC-3637: an interrupted share whose old place still holds its data does not move onto another directory. */
    @Test
    public void testAReceivedMoveOfAnInterruptedShareOntoAnExistingDirectoryIsRefused() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        subFolder.setInheritsPermissions(false);
        subFolder = getController().getFolderRepository().getFolder(subFolder.getInfo());
        Files.createDirectories(getFolder().getLocalBase().resolve("occupied"));
        FolderInfo before = subFolder.getInfo();

        assertNull(subFolder.moveTo(Folder.atLocation(getFolder(), before, "occupied")), "Refused");

        assertEquals(before.getVersion(), subFolder.getInfo().getVersion(), "Nothing changed");
        assertEquals(SHARED_DIR, subFolder.getInfo().locationPath());
        assertTrue(Files.exists(subFolder.getLocalBase().resolve("secret.txt")));
    }

    /** PFC-3637: a move into another top folder stays refused. */
    @Test
    public void testAReceivedMoveIntoAnotherTopFolderIsRefused() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        FolderInfo otherTop = FolderInfoFactory.newTopFolderForTest("otherTop");
        FolderInfo received = FolderInfoFactory.move(subFolder.getInfo(),
            FileInfoFactory.lookupDirectory(otherTop, PARENT_DIR), "shared");

        assertNull(subFolder.moveTo(received));

        assertEquals(getFolder().getInfo(), subFolder.getInfo().getTopFolder(), "Stays in its top folder");
        assertEquals(SHARED_DIR, subFolder.getInfo().locationPath());
    }

    /**
     * PFC-3637: a folder list carries the moved share and the share nested in it, in any order. The outer one moves
     * first and takes the nested one along - moved first, the nested one would block the place of the outer one.
     */
    @Test
    public void testReceivedMovesApplyOutermostFirst() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
        scanFolder(getFolder());
        FolderInfo receivedOuter = Folder.atLocation(getFolder(), outer.getInfo(), "moved");
        FolderInfo receivedInner = Folder.atLocation(getFolder(), inner.getInfo(), "moved/inner");

        getController().getFolderRepository().moveReceivedSubFolders(List.of(receivedInner, receivedOuter));

        FolderRepository repository = getController().getFolderRepository();
        assertEquals("moved", repository.getFolder(receivedOuter).getInfo().locationPath());
        Folder movedInner = repository.getFolder(receivedInner);
        assertEquals("moved/inner", movedInner.getInfo().locationPath());
        assertEquals(receivedInner.getVersion(), movedInner.getInfo().getVersion(), "The same version as the sender");
        assertTrue(Files.exists(getFolder().getLocalBase().resolve("moved/inner/deep.txt")));
    }

    /** PFC-3637: a received identity naming the place the folder already has is taken over without a move. */
    @Test
    public void testAReceivedIdentityAtTheSamePlaceIsTakenOver() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        FolderInfo received = FolderInfoFactory.resolveConflict(subFolder.getInfo());

        getController().getFolderRepository().moveReceivedSubFolders(List.of(received));

        Folder folder = getController().getFolderRepository().getFolder(received);
        assertSame(subFolder, folder, "Not remounted");
        assertEquals(received.getVersion(), folder.getInfo().getVersion());
    }

    /**
     * PFC-3637: an interrupted share already mounted at the place a received move names - its data is there, only the
     * identity follows.
     */
    @Test
    public void testAReceivedMoveOfAnInterruptedShareMountedThereTakesTheLocation() throws IOException {
        Folder mounted = mountAwayFromItsLocation(true);
        Path base = mounted.getLocalBase();
        FolderInfo received = Folder.atLocation(topFolder(), mounted.getInfo(), "moved");

        Folder moved = mounted.moveTo(received);

        assertNotNull(moved, "Not refused - the data is where the identity points now");
        assertEquals("moved", moved.getInfo().locationPath());
        assertEquals(received.getVersion(), moved.getInfo().getVersion());
        assertEquals(base.toAbsolutePath(), moved.getLocalBase().toAbsolutePath());
        assertTrue(Files.exists(base.resolve("secret.txt")));
    }

    /**
     * PFC-3637: a share not mounted where its location points has no data at that place to carry along - a received
     * move changes its identity only.
     */
    @Test
    public void testAReceivedMoveOfAShareAwayFromItsLocationChangesTheIdentityOnly() throws IOException {
        Folder mounted = mountAwayFromItsLocation(false);
        Path base = mounted.getLocalBase();
        FolderInfo received = Folder.atLocation(topFolder(), mounted.getInfo(), "elsewhere");

        getController().getFolderRepository().moveReceivedSubFolders(List.of(received));

        Folder after = getController().getFolderRepository().getFolder(received);
        assertEquals("elsewhere", after.getInfo().locationPath(), "The identity is taken over");
        assertEquals(received.getVersion(), after.getInfo().getVersion());
        assertEquals(base.toAbsolutePath(), after.getLocalBase().toAbsolutePath(), "...the data is not moved");
        assertTrue(Files.exists(base.resolve("secret.txt")));
        assertFalse(Files.exists(topFolder().getLocalBase().resolve("elsewhere")));
    }

    // Helpers ****************************************************************

    /** The top folder as mounted now - a test may have mounted it again. */
    private Folder topFolder() {
        return getController().getFolderRepository().getFolder(getFolder().getInfo());
    }

    /**
     * A share at {@code SHARED_DIR} whose data moved to {@code moved} and which is mounted there - it was mounted
     * while its top folder was not, so its base was not derived from its location.
     */
    private Folder mountAwayFromItsLocation(boolean interrupted) throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        FolderRepository repository = getController().getFolderRepository();
        if (interrupted) {
            subFolder.setInheritsPermissions(false);
            subFolder = repository.getFolder(subFolder.getInfo());
        }
        Folder top = getFolder();
        FolderSettings topSettings = FolderSettings.load(getController(), top.getConfigEntryId());
        FolderSettings subSettings = FolderSettings.load(getController(), subFolder.getConfigEntryId());
        FolderInfo subInfo = subFolder.getInfo();
        Path away = top.getLocalBase().resolve("moved");
        repository.removeFolder(subFolder, false);
        Files.move(subFolder.getLocalBase(), away);
        repository.removeFolder(top, false);

        Folder mounted = repository.createFolder(subInfo, subSettings.changeBaseDir(away));
        repository.createFolder(top.getInfo(), topSettings);

        assertEquals(SHARED_DIR, mounted.getInfo().locationPath(), "Precondition: its location names the old place");
        assertEquals(away.toAbsolutePath(), mounted.getLocalBase().toAbsolutePath(), "...it is mounted elsewhere");
        assertFalse(mounted.isMountedAtItsLocation());
        return mounted;
    }

    /** Creates the directory, scans it in and turns it into a shared subfolder. */
    private Folder shareSubDirectory(String relativeName) throws IOException {
        Files.createDirectories(getFolder().getPhysicalDir().resolve(relativeName));
        scanFolder(getFolder());
        DirectoryInfo subDirInfo = (DirectoryInfo) getFolder().getFileInfo(relativeName);
        assertNotNull(subDirInfo, relativeName + ": not scanned in");
        Folder subFolder = getFolder().share(subDirInfo);
        assertNotNull(subFolder, relativeName + ": not shared");
        return subFolder;
    }
}
