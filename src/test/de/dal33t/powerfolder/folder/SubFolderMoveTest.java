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
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        // Process-wide and off by default in production - the interrupted cases need it.
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        setupTestFolder(SyncProfile.HOST_FILES);
    }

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
    public void testRenamingCarriesTheShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path oldDir = subFolder.getLocalBase();
        Path newDir = oldDir.resolveSibling("renamed");

        subFolder = subFolder.move(PARENT_DIR + "/renamed");

        assertNotNull("The rename must not be refused", subFolder);
        assertTrue("The data is at the new path", Files.exists(newDir.resolve("content.txt")));
        assertFalse("Nothing is left at the old path", Files.exists(oldDir));
        assertEquals("The share must follow the directory it stands for",
            PARENT_DIR + "/renamed", subFolder.getInfo().locationPath());
        // correctSubFolderBaseDir derives the base from the location on every mount - so the location
        // is what decides whether the folder finds its data again after a restart.
        Path derivedBase = getFolder().getLocalBase().resolve(subFolder.getInfo().locationPath());
        assertEquals("The derived base must be the directory that holds the data", newDir, derivedBase);
    }

    /**
     * Moving the directory the way the web does it - copy to the target, then delete the source -
     * dissolves the share on the way: {@code unshareSubFoldersIn} removes every share at or below the
     * deleted directory, and the data reappears at the target as an ordinary directory.
     */
    public void testMovingCarriesTheShare() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());
        Path target = getFolder().getLocalBase().resolve("moved");

        subFolder = subFolder.move("moved");

        assertNotNull("The move must not be refused", subFolder);
        assertTrue("The content is at the target", Files.exists(target.resolve("content.txt")));
        assertNotNull("The share must survive the move - it is a folder, not a directory",
            getController().getFolderRepository().getFolder(subFolder.getInfo()));
        assertEquals("...and it must name its new location",
            "moved", subFolder.getInfo().locationPath());
    }

    /**
     * A move unmounts the folder, moves the directory and mounts it again. In that window two
     * self-healers would "repair" the very disagreement the move is making: the hierarchy correction
     * derives the parent from the filesystem, and a scan of the folder above sees the old directory
     * gone and dissolves the share. Both have to recognise a move in flight - and let go of it again
     * when it is over.
     */
    public void testAMoveInFlightIsProtectedFromTheSelfHealers() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        FolderRepository repository = getController().getFolderRepository();
        assertFalse("Nothing is moving yet", repository.isMoving(subFolder.getInfo()));

        Folder moved = subFolder.move("moved");
        assertNotNull("The move must not be refused", moved);

        assertFalse("The mark is gone once the move is done",
            repository.isMoving(moved.getInfo()));
        // The correction runs in the constructor of the mounted instance - with the mark set it must
        // have kept its hands off, so the folder is still a subfolder at its new place.
        assertTrue("The moved folder is still a subfolder", moved.getInfo().isSubFolder());
        assertEquals("moved", moved.getInfo().locationPath());
        assertSame("...and the share is still registered", moved,
            repository.findSubFolder(FileInfoFactory.lookupDirectory(getFolder().getInfo(), "moved")));
    }

    /**
     * The rows of the moved subtree keep their identity: same OID, one version further. A move that let
     * the scanner rediscover the content instead would hand out new OIDs - and every public link into
     * the subtree points at one, so they would all die on a rename.
     */
    public void testMovingKeepsTheIdentityOfTheRows() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        scanFolder(getFolder());

        FileInfo before = getFolder().getFileInfo(SHARED_DIR + "/content.txt");
        assertNotNull("Precondition: the row is known", before);
        String oidBefore = before.getOID();

        subFolder.move("moved");
        scanFolder(getFolder());

        FileInfo after = getFolder().getFileInfo("moved/content.txt");
        assertNotNull("The row must be at the new location", after);
        assertEquals("...and it must be the same row", oidBefore, after.getOID());
        assertTrue("...one version further, so peers take it", after.getVersion() > before.getVersion());
    }

    /**
     * PFS-5976: the old names go; a deletion among them is not re-addressed - written as an existing file at the new
     * place, it came back to life.
     */
    public void testMovingDropsTheOldNamesAndDoesNotReviveADeletion() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "content.txt");
        Path gone = TestHelper.createRandomFile(subFolder.getLocalBase(), "gone.txt");
        scanFolder(getFolder());
        Files.delete(gone);
        scanFolder(getFolder());
        FileInfo deletion = getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            SHARED_DIR + "/gone.txt"), null);
        assertTrue("Sanity: the deletion is recorded", deletion != null && deletion.isDeleted());

        subFolder.move("moved");

        assertNull("The old name is gone",
            getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            SHARED_DIR + "/content.txt"), null));
        assertFalse("The moved one is alive", getFolder().getFileInfo("moved/content.txt").isDeleted());
        FileInfo revived = getFolder().getDAO().find(FileInfoFactory.lookupInstance(getFolder().getInfo(),
            "moved/gone.txt"), null);
        assertTrue("A deleted file does not come back at the new place", revived == null || revived.isDeleted());
    }

    /** A move onto an existing directory is refused, and refusing must leave everything as it was. */
    public void testMoveOntoAnExistingDirectoryChangesNothing() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        Files.createDirectories(getFolder().getLocalBase().resolve("occupied"));
        scanFolder(getFolder());

        assertNull("The move must be refused", subFolder.move("occupied"));

        assertEquals("The share keeps its location", SHARED_DIR, subFolder.getInfo().locationPath());
        assertSame("...and stays the folder it was", subFolder,
            getController().getFolderRepository().getFolder(subFolder.getInfo()));
        assertTrue("...with its data where it was", Files.exists(subFolder.getLocalBase()));
    }

    /**
     * The subfolders below a moved one travel with it. Their location is stored in TOP-folder
     * coordinates, so re-pointing only the moved folder would leave every nested one naming a path
     * that is gone - and the base derived from it an empty directory beside the real data.
     */
    public void testMovingCarriesNestedShares() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
        scanFolder(getFolder());

        outer = outer.move("moved");
        assertNotNull("The move must not be refused", outer);

        assertEquals("The nested share must follow its parent", "moved/inner", inner.getInfo().locationPath());
        assertTrue("...and its content moved with it",
            Files.exists(getFolder().getLocalBase().resolve("moved/inner/deep.txt")));
    }

    /**
     * PFS-5926: the nested share is mounted where its data now is. Its identity followed the move, its base did
     * not - opened by its own id it read the old place, and every file of it failed.
     */
    public void testANestedShareIsMountedAtItsNewPlace() throws IOException {
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder inner = shareSubDirectory(SHARED_DIR + "/inner");
        TestHelper.createRandomFile(inner.getLocalBase(), "deep.txt");
        scanFolder(getFolder());

        assertNotNull("The move must not be refused", outer.move("moved"));

        Folder mounted = getController().getFolderRepository().getFolder(inner.getInfo());
        assertNotNull("The nested share stays mounted", mounted);
        assertEquals("...at the new place", getFolder().getLocalBase().resolve("moved/inner").toAbsolutePath(),
            mounted.getLocalBase().toAbsolutePath());
        assertTrue("...where its content is", Files.exists(mounted.getLocalBase().resolve("deep.txt")));
    }

    /**
     * PFS-5976: a share inside an interrupted one borrows that one's database. Moving the outer share
     * remounted the inheriting one while the fileInfos it reads still named the old place - "FileInfo not in
     * subfolder", the remaining nested shares were never rebased and the database never learned the move.
     */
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

        assertNotNull("The move must not be refused", outer.move("moved"));

        FolderRepository repository = getController().getFolderRepository();
        Path movedBase = getFolder().getLocalBase().resolve("moved");
        Folder movedBarrier = repository.getFolder(barrier.getInfo());
        assertNotNull("The interrupted share stays mounted", movedBarrier);
        assertEquals(movedBase.resolve("barrier").toAbsolutePath(), movedBarrier.getLocalBase().toAbsolutePath());
        assertNotNull("...and reads its fileInfos", movedBarrier.getFileInfo("restricted.txt"));
        for (Folder inner : inners) {
            Folder movedInner = repository.getFolder(inner.getInfo());
            assertNotNull(inner + ": the share behind the barrier stays mounted", movedInner);
            assertEquals(inner + ": at the new place", movedBase.resolve("barrier/" + inner.getName()).toAbsolutePath(),
                movedInner.getLocalBase().toAbsolutePath());
            assertNotNull(inner + ": still reads its fileInfos", movedInner.getFileInfo("deep.txt"));
        }
    }

    /**
     * PFS-5976: the open search index of an interrupted share below holds a file inside the directory - Windows
     * refused to rename it, and the move of the share around it with it.
     */
    public void testAnOpenIndexBelowDoesNotBlockTheMove() throws IOException {
        ConfigurationEntry.SEARCH_INDEX_ENABLED.setValue(getController(), true);
        Folder outer = shareSubDirectory(SHARED_DIR);
        Folder barrier = shareSubDirectory(SHARED_DIR + "/barrier");
        TestHelper.createRandomFile(barrier.getLocalBase(), "restricted.txt");
        scanFolder(getFolder());
        barrier.setInheritsPermissions(false);
        Folder interrupted = getController().getFolderRepository().getFolder(barrier.getInfo());
        assertTrue("Precondition: its index is open", interrupted.getSearchIndexManager().isSearchable());

        assertNotNull("The move must not be refused", outer.move("moved"));
        Folder moved = getController().getFolderRepository().getFolder(barrier.getInfo());
        assertNotNull("The share below has its index again", moved.getSearchIndexManager());
    }

    /**
     * PFS-5976: a nested share that cannot be rebased is unmounted - the others are rebased all the same, its
     * identity names the new place for the server to store, and the barrier of an interrupted one guards the new
     * place instead of the old one that is gone.
     */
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

        assertNotNull("The move goes through", outer.move("moved"));

        Path movedBase = getFolder().getLocalBase().resolve("moved");
        assertEquals("The others are rebased", movedBase.resolve("other").toAbsolutePath(),
            repository.getFolder(other.getInfo()).getLocalBase().toAbsolutePath());
        assertNull("The failing one is unmounted", repository.getFolder(failing.getInfo()));
        assertEquals("...its identity names the new place", "moved/failing", interrupted.getInfo().locationPath());
        assertTrue("...and its barrier guards it there",
            getFolder().isInInterruptedSubFolder(movedBase.resolve("failing/restricted.txt")));
    }

    /**
     * PFS-5976: a share whose location names a place without data while its configured base holds the data and its
     * identity - a rename that failed halfway. Mounted, it takes the place of its data as its location: the barrier
     * and the base agree again, and the next mount does not ask once more.
     */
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

        assertEquals("The location follows the data", PARENT_DIR + "/renamed", mounted.getInfo().locationPath());
        assertEquals("...the base stays with it", data.toAbsolutePath(), mounted.getLocalBase().toAbsolutePath());
        assertFalse("No empty directory at the old place", Files.exists(oldBase));
        assertEquals("Mounted once", 1, created.size());
        assertEquals("The server is told where the share was", SHARED_DIR, created.get(0).getOldLocationPath());

        repository.removeFolder(mounted, false);
        repository.createFolder(mounted.getInfo(), settings.changeBaseDir(data));
        assertNull("...and only when it moved", created.get(1).getOldLocationPath());
    }

    /**
     * PFS-5976: a rebase that fails after the unmount kept nothing of the share - without its config entry the static
     * mounter never mounted it again. It stays configured at the new place.
     */
    public void testARebaseThatFailsKeepsTheShareConfiguredAtTheNewPlace() throws IOException {
        Folder share = shareSubDirectory(SHARED_DIR);
        FolderRepository repository = getController().getFolderRepository();
        Path newBase = Files.createDirectories(getFolder().getLocalBase().resolve(PARENT_DIR + "/elsewhere"));
        // Refuses every mount below the top folder
        ConfigurationEntry.FOLDER_CREATE_IN_BASEDIR_ONLY.setValue(getController(), true);
        try {
            repository.rebaseLocalFolder(share, newBase);
            fail("The rebase must fail");
        } catch (IllegalStateException expected) {
            // The mount below the top folder is refused
        } finally {
            ConfigurationEntry.FOLDER_CREATE_IN_BASEDIR_ONLY.setValue(getController(), false);
        }

        FolderSettings kept = FolderSettings.load(getController(), share.getConfigEntryId());
        assertNotNull("The share stays configured", kept);
        assertEquals("...at the new place", newBase.toAbsolutePath(), kept.getLocalBaseDir().toAbsolutePath());
    }

    /** PFS-5976: a client follows the location of its server - only the server can store a moved one. */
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

        assertEquals("The location stays", info.locationPath(), mounted.getInfo().locationPath());
    }

    /**
     * An interrupted subfolder owns its rows, so its directory row leaves the top folder (PFC-3575) -
     * it cannot be addressed through a row of its parent any more. What must stay is the resolution by
     * LOCATION: that is how a file operation names the subfolder it is about to move or copy.
     */
    public void testInterruptedSubFolderStaysResolvableByItsLocation() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo location = FileInfoFactory.lookupDirectory(getFolder().getInfo(), SHARED_DIR);
        assertNull("The directory row leaves the top folder with the content (PFC-3575)",
            getFolder().getDAO().find(location, null));
        assertSame("...but the subfolder must still be resolvable by its location", subFolder,
            getController().getFolderRepository().findSubFolder(location));
    }

    /**
     * AK-8 (BVL spec 5): copying a directory that holds a subfolder with interrupted inheritance must
     * carry the interruption - the copy is decoupled from the target parent and takes over the explicit
     * permissions of the template. Today the copy is bytes and nothing else.
     */
    public void testCopyingCarriesTheInterruption() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        subFolder.setInheritsPermissions(false);

        Map<FolderInfo, Folder> created = getFolder().copyTree(PARENT_DIR, "copy-of-structure");

        assertNotNull("The copy must not be refused", created);
        assertEquals("AK-8: the copy of the interrupted subfolder must be a subfolder of its own", 1,
            created.size());
        Folder copy = created.get(subFolder.getInfo());
        assertNotNull("...keyed by the template it was copied from", copy);
        assertEquals("...at the copied location", "copy-of-structure/shared",
            copy.getInfo().locationPath());
        assertFalse("...with the interruption of the template",
            copy.getInfo().inheritsPermissions());
        assertTrue("...and the content of the template",
            Files.exists(copy.getLocalBase().resolve("secret.txt")));
        assertFalse("The template keeps its own identity", copy.getId().equals(subFolder.getId()));
    }

    /**
     * The copy is an unfiltered walk of the file tree, so the system directory of a share travels with
     * it - a second folder database inside a directory that is not a folder.
     */
    public void testCopyingCarriesTheSystemDirectory() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo sourceDir = (DirectoryInfo) getFolder().getFileInfo(PARENT_DIR);
        Path target = getFolder().getLocalBase().resolve("copy-of-structure");
        assertTrue(getFolder().copy(sourceDir, target));

        assertFalse("The system directory of the nested share must not be copied along",
            Files.exists(target.resolve("shared").resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR)));
    }

    /**
     * Copying a directory that CONTAINS an interrupted subfolder copies everything behind the barrier,
     * whatever the caller may read. The barrier is a permission boundary; the copy walks straight
     * through it.
     */
    public void testCopyingReadsPastABarrier() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        DirectoryInfo parentDir = (DirectoryInfo) getFolder().getFileInfo(PARENT_DIR);
        Path target = getFolder().getLocalBase().resolve("copy-of-structure");
        assertTrue(getFolder().copy(parentDir, target));

        assertFalse("Content behind the barrier must not travel into the copy unchecked",
            Files.exists(target.resolve("shared/secret.txt")));
    }

    /**
     * The barrier index keeps an ABSOLUTE path per interrupted subfolder. After the directory moved,
     * that path names a directory that no longer exists, while the real data sits unguarded.
     */
    public void testMovedInterruptedSubFolderTakesItsBarrierAlong() throws IOException {
        Folder subFolder = shareSubDirectory(SHARED_DIR);
        TestHelper.createRandomFile(subFolder.getLocalBase(), "secret.txt");
        scanFolder(getFolder());
        // The interruption moves the rows into the subfolder's own database.
        subFolder.setInheritsPermissions(false);

        subFolder = subFolder.move("moved");
        assertNotNull("The move must not be refused", subFolder);

        FolderInfo[] barriers = InterruptedSubFolderIndex.barriersOf(getFolder().getInfo());
        assertEquals("Precondition: the subfolder is still a barrier", 1, barriers.length);
        assertEquals("The barrier must follow the data, not stay at the old location",
            "moved", barriers[0].locationPath());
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

    // Helpers ****************************************************************

    /** Creates the directory, scans it in and turns it into a shared subfolder. */
    private Folder shareSubDirectory(String relativeName) throws IOException {
        Files.createDirectories(getFolder().getPhysicalDir().resolve(relativeName));
        scanFolder(getFolder());
        DirectoryInfo subDirInfo = (DirectoryInfo) getFolder().getFileInfo(relativeName);
        assertNotNull(relativeName + ": not scanned in", subDirInfo);
        Folder subFolder = getFolder().share(subDirInfo);
        assertNotNull(relativeName + ": not shared", subFolder);
        return subFolder;
    }
}
