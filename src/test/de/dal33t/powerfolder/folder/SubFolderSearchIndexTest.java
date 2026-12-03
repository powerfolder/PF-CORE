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
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PFC-3632: A subfolder that inherits its permissions has no search index of its own - the top folder's
 * index holds its rows and answers its searches. Only an interrupted subfolder, which owns its database,
 * owns an index; the restore hands the rows back to the top folder's index and drops its own.
 */
public class SubFolderSearchIndexTest extends TwoControllerTestCase {

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        // The index worker waits before its first pass and between commits - not in a test.
        System.setProperty("powerfolder.index.startupDelayMs", "0");
        System.setProperty("powerfolder.index.minCommitIntervalMs", "0");
        super.setUp();
        // Without the feature every subfolder reports "inherits", and nothing here could be interrupted.
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        for (Controller controller : new Controller[]{getContollerBart(), getContollerLisa()}) {
            ConfigurationEntry.SEARCH_INDEX_ENABLED.setValue(controller, true);
            ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACTION_ENABLED.setValue(controller, false);
            ConfigurationEntry.SEARCH_INDEX_OCR_ENABLED.setValue(controller, false);
        }
        connectBartAndLisa();
        joinTestFolder(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
    }

    @AfterEach
    @Override
    protected void tearDown() throws Exception {
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.disable();
        super.tearDown();
    }

    @Test
    public void testInheritingSubFolderSearchesTheTopFolderIndex() throws IOException {
        final Folder topFolder = getFolderAtBart();
        assertNotNull(topFolder.getSearchIndexManager(), "Sanity: the top folder has an index");

        Path reports = Files.createDirectories(topFolder.getPhysicalDir().resolve("reports"));
        TestHelper.createRandomFile(reports, "Quarterly Report.txt");
        TestHelper.scanFolder(topFolder);
        waitForIndex(topFolder);
        // The queue is empty before the commit is visible - wait for the hit, not for the queue.
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return topFolder.searchFiles(criteria(topFolder, "quarterly")).size() == 1;
            }

            @Override
            public String message() {
                return "Sanity: the top folder's index does not find the file ("
                    + topFolder.getSearchIndexManager().getIndexEntryCount() + " entries)";
            }
        });
        FileInfoCriteria scoped = criteria(topFolder, "quarterly");
        scoped.setPath("reports");
        assertEquals(1, topFolder.searchFiles(scoped).size(), "Sanity: the top folder's index finds the file below the path");

        final Folder subFolder = topFolder.share((DirectoryInfo) topFolder.getFileInfo("reports"));
        assertNull(subFolder.getSearchIndexManager(), "An inheriting subfolder has no index of its own");
        assertFalse(Files.exists(subFolder.getSystemSubDir().resolve("index")), "... and no index directory");

        List<FileInfo> fromSub = subFolder.searchFiles(criteria(subFolder, "quarterly"));
        assertEquals(1, fromSub.size(), "The subfolder search answers from the top folder's index");
        assertEquals(subFolder.getInfo(), fromSub.get(0).getFolderInfo(), "... and the hit is a row of the subfolder");
        assertEquals("Quarterly Report.txt", fromSub.get(0).getRelativeName());
        assertEquals(1, topFolder.searchFiles(criteria(topFolder, "quarterly")).size(), "The top folder finds the file exactly once");

        // --- Interrupt: the subfolder owns its rows and gets an index for them ---
        subFolder.setInheritsPermissions(false);
        assertNotNull(subFolder.getSearchIndexManager(), "An interrupted subfolder owns an index");
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return subFolder.searchFiles(criteria(subFolder, "quarterly")).size() == 1;
            }

            @Override
            public String message() {
                return "The interrupted subfolder's own index did not pick up its file";
            }
        });
        assertEquals(0, topFolder.searchFiles(criteria(topFolder, "quarterly")).size(), "The top folder's index let go of the rows");

        // --- Restore: the rows are the top folder's again, the own index is gone ---
        subFolder.setInheritsPermissions(true);
        assertNull(subFolder.getSearchIndexManager(), "A restored subfolder has no index of its own");
        assertFalse(Files.exists(subFolder.getSystemSubDir().resolve("index")), "... and its index directory is gone");
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return topFolder.searchFiles(criteria(topFolder, "quarterly")).size() == 1;
            }

            @Override
            public String message() {
                return "The top folder's index did not take the rows back (pending "
                    + topFolder.getSearchIndexManager().getPendingCount() + ", entries "
                    + topFolder.getSearchIndexManager().getIndexEntryCount() + ")";
            }
        });
        assertEquals(1, subFolder.searchFiles(criteria(subFolder, "quarterly")).size(), "The subfolder finds it through the top folder's index");
    }

    /**
     * PFS-6096: a tag set through an inheriting subfolder reaches the top folder's index. Without it the index
     * kept the file without the tag, and with nothing pending there is no DAO fallback to find it.
     */
    @Test
    public void testTagSetInInheritingSubFolderIsSearchable() throws IOException {
        final Folder topFolder = getFolderAtBart();
        Path reports = Files.createDirectories(topFolder.getPhysicalDir().resolve("reports"));
        TestHelper.createRandomFile(reports, "Quarterly Report.txt");
        TestHelper.scanFolder(topFolder);
        waitForIndex(topFolder);
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return topFolder.searchFiles(criteria(topFolder, "quarterly")).size() == 1;
            }

            @Override
            public String message() {
                return "Sanity: the top folder's index does not find the file";
            }
        });

        final Folder subFolder = topFolder.share((DirectoryInfo) topFolder.getFileInfo("reports"));
        assertNull(subFolder.getSearchIndexManager(), "Sanity: an inheriting subfolder has no index of its own");
        FileInfo tagged = subFolder.updateTags(
            FileInfoFactory.lookupInstance(subFolder.getInfo(), "Quarterly Report.txt"), "xyz");
        assertNotNull(tagged, "Sanity: the subfolder knows the file");

        // Nothing pending: the hit comes from the index alone, not from the DAO fallback.
        waitForIndexHit(topFolder, topFolder, "xyz");
        assertTaggedFileFound(subFolder, "xyz");
    }

    /**
     * PFS-6096: below an interrupted subfolder, the index of that interrupted subfolder takes the tag - it holds
     * the database the inheriting subfolder borrows - and answers the inheriting subfolder's search. The top folder
     * behind the barrier does not see it.
     */
    @Test
    public void testTagSetBelowInterruptedSubFolderIsSearchable() throws IOException {
        final Folder topFolder = getFolderAtBart();
        Path q1 = Files.createDirectories(topFolder.getPhysicalDir().resolve("reports").resolve("q1"));
        TestHelper.createRandomFile(q1, "Quarterly Report.txt");
        TestHelper.scanFolder(topFolder);
        waitForIndex(topFolder);

        Folder inheriting = topFolder.share((DirectoryInfo) topFolder.getFileInfo("reports/q1"));
        Folder interrupted = topFolder.share((DirectoryInfo) topFolder.getFileInfo("reports"));
        interrupted.setInheritsPermissions(false);
        assertNotNull(interrupted.getSearchIndexManager(), "Sanity: the interrupted subfolder owns an index");
        assertNull(inheriting.getSearchIndexManager(), "Sanity: the inheriting subfolder has none");
        waitForIndex(interrupted);

        FileInfo tagged = inheriting.updateTags(
            FileInfoFactory.lookupInstance(inheriting.getInfo(), "Quarterly Report.txt"), "xyz");
        assertNotNull(tagged, "Sanity: the inheriting subfolder knows the file");

        waitForIndexHit(interrupted, interrupted, "xyz");
        assertTaggedFileFound(inheriting, "xyz");
        assertEquals(0, topFolder.searchFiles(tagCriteria(topFolder, "xyz")).size(),
            "The top folder's index does not get the file behind the barrier");
    }

    private static void waitForIndexHit(final Folder indexOwner, final Folder searched, final String tag) {
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return indexOwner.getSearchIndexManager().getPendingCount() == 0
                    && searched.searchFiles(tagCriteria(searched, tag)).size() == 1;
            }

            @Override
            public String message() {
                return searched + ": the index of " + indexOwner + " does not find the file by its tag (pending "
                    + indexOwner.getSearchIndexManager().getPendingCount() + ")";
            }
        });
    }

    private static void assertTaggedFileFound(Folder subFolder, String tag) {
        List<FileInfo> fromSub = subFolder.searchFiles(tagCriteria(subFolder, tag));
        assertEquals(1, fromSub.size(), "The subfolder finds the file by its tag");
        assertEquals("Quarterly Report.txt", fromSub.get(0).getRelativeName());
        assertEquals(subFolder.getInfo(), fromSub.get(0).getFolderInfo(), "... as a file of the subfolder");
    }

    private static FileInfoCriteria tagCriteria(Folder folder, String tag) {
        FileInfoCriteria criteria = criteria(folder, null);
        criteria.addTag(tag);
        return criteria;
    }

    private static FileInfoCriteria criteria(Folder folder, String keyword) {
        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addMySelf(folder);
        criteria.addKeyWord(keyword);
        criteria.setRecursive(true);
        criteria.setPath("");
        return criteria;
    }

    private static void waitForIndex(final Folder folder) {
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return folder.getSearchIndexManager() != null && !folder.getSearchIndexManager().isRebuilding()
                    && folder.getSearchIndexManager().getPendingCount() == 0;
            }

            @Override
            public String message() {
                return folder + ": index still busy";
            }
        });
    }
}
