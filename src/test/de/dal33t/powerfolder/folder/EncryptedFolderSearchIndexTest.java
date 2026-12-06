package de.dal33t.powerfolder.folder;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.disk.EncryptedFileSystemUtils;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.search.LuceneIndexManager;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PFS-6082: the search index of an encrypted folder lives in its vault and is committed and opened again like any
 * other.
 */
public class EncryptedFolderSearchIndexTest extends ControllerTestCase {

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        System.setProperty("powerfolder.index.startupDelayMs", "0");
        System.setProperty("powerfolder.index.minCommitIntervalMs", "0");
        super.setUp();
        ConfigurationEntry.SEARCH_INDEX_ENABLED.setValue(getController(), true);
        ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACTION_ENABLED.setValue(getController(), false);
        ConfigurationEntry.SEARCH_INDEX_OCR_ENABLED.setValue(getController(), false);
        ConfigurationEntry.ENCRYPTED_STORAGE.setValue(getController(), true);
        EncryptedFileSystemUtils.setEncryptionPassphrase(getController());
        setupEncryptedTestFolder(SyncProfile.HOST_FILES);
    }

    @Test
    public void indexOfEncryptedFolderIsCommittedAndOpenedAgain() throws Exception {
        final Folder folder = getFolder();
        assertTrue(EncryptedFileSystemUtils.isCryptoInstance(folder.getLocalBase()), folder + " is not encrypted");
        final LuceneIndexManager index = folder.getSearchIndexManager();
        assertNotNull(index);

        TestHelper.createRandomFile(folder.getLocalBase(), "seed.txt");
        scanFolder(folder);
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return !index.isRebuilding() && index.getPendingCount() == 0 && index.getIndexEntryCount() >= 1
                    && index.searchFiles(criteria(folder)).size() == 1;
            }

            @Override
            public String message() {
                return folder + ": index holds " + index.getIndexEntryCount() + " entries, pending "
                    + index.getPendingCount();
            }
        });

        // What a restart does: a new manager opens the committed index files in the vault.
        index.shutdown();
        LuceneIndexManager reopened = new LuceneIndexManager(getController(), folder);
        try {
            assertTrue(reopened.isSearchable());
            List<FileInfo> hits = reopened.searchFiles(criteria(folder));
            assertEquals(1, hits.size());
            assertEquals("seed.txt", hits.get(0).getRelativeName());
        } finally {
            reopened.shutdown();
        }
    }

    private static FileInfoCriteria criteria(Folder folder) {
        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addMySelf(folder);
        criteria.addKeyWord("seed");
        criteria.setRecursive(true);
        criteria.setPath("");
        return criteria;
    }
}
