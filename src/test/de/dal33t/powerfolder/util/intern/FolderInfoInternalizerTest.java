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
 *
 */
package de.dal33t.powerfolder.util.intern;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PFS-6192: the pool is read without a lock - one instance per folder and the newest name for any number of threads. */
@Timeout(120)
public class FolderInfoInternalizerTest {
    private static final int THREADS = 16;

    private final FolderInfoInternalizer pool = new FolderInfoInternalizer();
    private final ExecutorService executor = Executors.newFixedThreadPool(THREADS);

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    public void internAndPeekAnswerTheFirstInstance() {
        FolderInfo first = folder("id", "Name");
        FolderInfo copy = folder("id", "Name");

        assertSame(copy, pool.peek(copy), "Nothing held");
        FolderInfo another = folder("id", "Name");
        assertSame(another, pool.peek(another), "A peek puts nothing into the pool");
        assertSame(first, pool.intern(first));
        assertSame(first, pool.intern(copy));
        assertSame(first, pool.peek(copy));
        FolderInfo lookup = FolderInfoFactory.lookupInstance("id");
        assertSame(first, pool.intern(lookup));
        assertSame(first, pool.rename(lookup), "A lookup instance renames nothing");
    }

    @Test
    public void neitherLookupNorNamelessFoldersArePooled() {
        FolderInfo lookup = FolderInfoFactory.lookupInstance("lookup", "Name");
        FolderInfo nameless = folder("nameless", "");

        assertSame(lookup, pool.intern(lookup));
        assertSame(lookup, pool.rename(lookup));
        assertSame(nameless, pool.intern(nameless));
        FolderInfo other = FolderInfoFactory.lookupInstance("lookup");
        assertSame(other, pool.peek(other));
        other = FolderInfoFactory.lookupInstance("nameless");
        assertSame(other, pool.peek(other));
    }

    @Test
    public void renameReplacesTheInstanceForEveryCopy() {
        FolderInfo old = pool.intern(folder("id", "Old"));
        FolderInfo copy = folder("id", "Old");
        FolderInfo renamed = folder("id", "New");

        assertSame(old, pool.rename(copy), "Same name and version - no rename");
        assertSame(renamed, pool.rename(renamed));
        assertSame(renamed, pool.peek(old));
        assertSame(renamed, pool.peek(copy));
        assertSame(renamed, pool.intern(folder("id", "Old")));
        assertSame(old, pool.rename(old), "Back to the first instance");
        assertSame(old, pool.peek(renamed));
    }

    /** All threads intern their own copy of the same and of different folders at once. */
    @Test
    public void parallelInternAnswersOneInstancePerFolder() throws Exception {
        int rounds = 2000;
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<FolderInfo[]> results = inAllThreads(thread -> {
            FolderInfo[] interned = new FolderInfo[rounds];
            for (int i = 0; i < rounds; i++) {
                if (i % 20 == 0) {
                    barrier.await();
                }
                FolderInfo own = folder("id" + i, "Name");
                // Half of them enter through rename - a folder that gets mounted
                interned[i] = thread % 2 == 0 ? pool.intern(own) : pool.rename(own);
                assertSame(interned[i], pool.peek(own));
            }
            return interned;
        });
        for (FolderInfo[] result : results) {
            for (int i = 0; i < rounds; i++) {
                assertSame(results.get(0)[i], result[i]);
            }
        }
    }

    private volatile int renamedTo;

    /** A rename is visible to every thread the moment it returned - through old copies and through new ones. */
    @Test
    public void everyThreadSeesTheLatestName() throws Exception {
        int renames = 50_000;
        FolderInfo other = pool.intern(folder("other", "Other"));
        FolderInfo first = pool.intern(folder("id", "0"));
        inAllThreads(thread -> {
            if (thread == 0) {
                for (int i = 1; i <= renames; i++) {
                    FolderInfo renamed = folder("id", String.valueOf(i));
                    assertSame(renamed, pool.rename(renamed));
                    renamedTo = i;
                }
                return null;
            }
            FolderInfo copy = folder("id", "0");
            int before;
            do {
                before = renamedTo;
                assertTrue(number(pool.peek(copy)) >= before);
                assertTrue(number(pool.peek(first)) >= before);
                assertTrue(number(pool.intern(folder("id", "0"))) >= before);
                assertSame(other, pool.intern(folder("other", "Other")));
            } while (before < renames);
            return null;
        });
        assertEquals(String.valueOf(renames), pool.peek(first).getName());
    }

    /** The instance replaced by a rename was the key of the pool once: collected, it took the new name with it. */
    @Test
    public void theNewNameOutlivesTheReplacedInstance() throws Exception {
        WeakReference<FolderInfo> replaced = new WeakReference<>(pool.intern(folder("id", "Old")));
        pool.rename(folder("id", "New"));
        for (int i = 0; i < 300 && replaced.get() != null; i++) {
            System.gc();
            Thread.sleep(100);
        }
        assertNull(replaced.get(), "The pool holds the current instance only");
        assertEquals("New", pool.peek(folder("id", "Old")).getName());
        assertEquals("New", pool.intern(folder("id", "Old")).getName());
    }

    private interface Task<T> {
        T run(int thread) throws Exception;
    }

    private <T> List<T> inAllThreads(Task<T> task) throws Exception {
        List<Callable<T>> calls = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int thread = i;
            calls.add(() -> task.run(thread));
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : executor.invokeAll(calls)) {
            results.add(future.get());
        }
        return results;
    }

    private static int number(FolderInfo folderInfo) {
        return Integer.parseInt(folderInfo.getName());
    }

    /** Not through the pool of the application. */
    private static FolderInfo folder(String id, String name) {
        return FolderInfoFactory.newTopFolderForTest(name, id);
    }
}
