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
package de.dal33t.powerfolder.disk;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import de.dal33t.powerfolder.disk.dao.FileInfoDAO;
import de.dal33t.powerfolder.disk.dao.FileInfoDAOHashMapImpl;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.logging.LoggingManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class FileInfoDAOHashTest extends FileInfoDAOTestCase {
    private FileInfoDAO dao;
    private DiskItemFilter filter;

    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        filter = new DiskItemFilter();
        dao = new FileInfoDAOHashMapImpl("ME", filter);
    }

    @AfterEach
    protected void tearDown() throws Exception {
        dao.stop();
        super.tearDown();
    }

    @Test
    public void testIndexFileInfo() {
        testIndexFileInfo(dao);
    }

    @Test
    public void testFindNewestVersion() {
        testFindNewestVersion(dao);
    }

    @Test
    public void testFindAll() {
        LoggingManager.setConsoleLogging(Level.SEVERE);
        testFindAll(dao, 5000);
    }

    @Test
    public void testFindInDir() {
        testFindInDir(dao, 1);
        testFindInDir(dao, 100);
        testFindInDir(dao, 5000);
    }

    @Test
    public void testFindByOID() {
        String[] domains = new String[]{null, "anydomain"};
        FileInfo noID = createFileInfo("subdir/relative/NameNoID.txt", 1, false);
        dao.store(null, noID);

        FileInfo fInfoWithID = createFileInfo("dir/FileWITH_ID.txt", 1, false);
        String testID = IdGenerator.makeFileId();
        fInfoWithID = FileInfoFactory.setOID(fInfoWithID, testID);
        dao.store(null, fInfoWithID);

        // 1) Call with ID only
        FileInfo found = dao.findNewestByOID(testID, domains);
        assertNotNull(found);
        testAssertEquals(fInfoWithID, found);

        // 2) Call with ID and hint FileInfo
        found = dao.findNewestByOID(testID, domains);
        assertNotNull(found);
        testAssertEquals(fInfoWithID, found);

        // 3) Call with ID and WRONG hint FileInfo
        found = dao.findNewestByOID(testID, domains);
        assertNotNull(found);
        testAssertEquals(fInfoWithID, found);

        // Don't find any
        assertNull(dao.findNewestByOID("ID_OTHER", domains));

        // Advanced: Different files (higher version) with same ID:
        FileInfo fInfoWithID_2 = createFileInfo(
            "dir/another/FileWITH_ID_version2.txt", 2, false);
        fInfoWithID_2 = FileInfoFactory.setOID(fInfoWithID_2, testID);
        dao.store(null, fInfoWithID_2);

        found = dao.findNewestByOID(testID, domains);
        assertNotNull(found);
        testAssertEquals(fInfoWithID_2, found);
    }

    /**
     * PFC-3676: Domains are created lock-free. Threads racing on the first access of a domain must all end up in
     * the same domain - a second, lost domain would swallow their stores.
     */
    @Test
    public void testConcurrentStoreAndFindAcrossDomains() throws Exception {
        int nThreads = 16;
        int nDomains = 4;
        int nFiles = 500;
        ExecutorService executor = Executors.newFixedThreadPool(nThreads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < nThreads; t++) {
                String domain = "domain-" + (t % nDomains);
                String name = "thread-" + t;
                results.add(executor.submit(() -> {
                    start.await();
                    int found = 0;
                    for (int i = 0; i < nFiles; i++) {
                        FileInfo fInfo = createRandomFileInfo(i, name);
                        dao.store(domain, fInfo);
                        if (dao.find(fInfo, domain) != null) {
                            found++;
                        }
                    }
                    return found;
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                assertEquals(nFiles, result.get(60, TimeUnit.SECONDS).intValue());
            }
        } finally {
            executor.shutdownNow();
        }
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        int filesPerDomain = nThreads / nDomains * nFiles;
        for (int d = 0; d < nDomains; d++) {
            assertEquals(filesPerDomain, dao.count("domain-" + d, true, false), "Lost stores in domain-" + d);
        }
    }

    /**
     * PFC-3676: deleteDomain keeps its semantics - a new initial size leaves an empty domain, zero removes it.
     */
    @Test
    public void testDeleteDomainKeepsReplaceAndRemove() {
        dao.store("other", createRandomFileInfo(1, "file"));
        assertTrue(dao.hasDomainWithFiles("other"));
        dao.deleteDomain("other", 10);
        assertFalse(dao.hasDomainWithFiles("other"));
        assertEquals(0, dao.count("other", true, false));
        dao.store("other", createRandomFileInfo(2, "file"));
        assertEquals(1, dao.count("other", true, false));
        dao.deleteDomain("other", 0);
        assertFalse(dao.hasDomainWithFiles("other"));
    }
}
