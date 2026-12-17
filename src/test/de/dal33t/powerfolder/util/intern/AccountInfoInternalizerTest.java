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

import de.dal33t.powerfolder.light.AccountInfo;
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

/** PFC-3689: one instance per account and the newest name for any number of threads. */
@Timeout(120)
public class AccountInfoInternalizerTest {
    private static final int THREADS = 16;

    private final AccountInfoInternalizer pool = new AccountInfoInternalizer();
    private final ExecutorService executor = Executors.newFixedThreadPool(THREADS);

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    public void internAnswersTheFirstInstance() {
        AccountInfo first = new AccountInfo("oid", "user");

        assertSame(first, pool.intern(first));
        assertSame(first, pool.intern(new AccountInfo("oid", "user")));
        assertSame(first, pool.intern(new AccountInfo("oid", "other")), "Only a rename brings a new name");
        assertSame(first, pool.intern(new AccountInfo("oid", "")));
        AccountInfo other = new AccountInfo("OID", "user");
        assertSame(other, pool.intern(other), "The OID is the account, not the username");
    }

    @Test
    public void accountsWithoutOidAreHandedBack() {
        assertNull(pool.intern(null));
        assertNull(pool.rename(null));
        for (String oid : new String[]{null, "", " "}) {
            for (int i = 0; i < 2; i++) {
                AccountInfo account = new AccountInfo(oid, "user");
                assertSame(account, pool.intern(account));
                assertSame(account, pool.rename(account));
            }
        }
    }

    @Test
    public void accountWithoutUsernameIsNotPooledByIntern() {
        for (String username : new String[]{null, "", " "}) {
            AccountInfo nameless = new AccountInfo("oid", username);
            assertSame(nameless, pool.intern(nameless));
        }
        AccountInfo named = new AccountInfo("oid", "user");
        assertSame(named, pool.intern(named));
    }

    @Test
    public void renameReplacesTheInstanceForEveryCopy() {
        AccountInfo old = pool.intern(new AccountInfo("oid", "old"));
        AccountInfo renamed = new AccountInfo("oid", "new");

        assertSame(old, pool.rename(new AccountInfo("oid", "old")), "Same name - no rename");
        assertSame(renamed, pool.rename(renamed));
        assertSame(renamed, pool.intern(old));
        assertSame(renamed, pool.intern(new AccountInfo("oid", "old")));
        assertSame(old, pool.rename(old), "Back to the first instance");
        assertSame(old, pool.intern(renamed));
    }

    @Test
    public void renameNeedsANewUsernameAndANewDisplayName() {
        AccountInfo old = pool.rename(new AccountInfo("oid", "old", "Old Name"));

        assertSame(old, pool.rename(new AccountInfo("oid", "old", "New Name")));
        assertSame(old, pool.rename(new AccountInfo("oid", "new", "Old Name")));
        AccountInfo renamed = new AccountInfo("oid", "new", "New Name");
        assertSame(renamed, pool.rename(renamed));
    }

    @Test
    public void renameGivesANameToANamelessAccount() {
        AccountInfo nameless = new AccountInfo("oid", null);
        assertSame(nameless, pool.rename(nameless));
        AccountInfo named = new AccountInfo("oid", "user");
        assertSame(named, pool.rename(named));
        assertSame(named, pool.intern(nameless));
    }

    /** All threads intern their own copy of the same and of different accounts at once. */
    @Test
    public void parallelInternAnswersOneInstancePerAccount() throws Exception {
        int rounds = 2000;
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<AccountInfo[]> results = inAllThreads(thread -> {
            AccountInfo[] interned = new AccountInfo[rounds];
            for (int i = 0; i < rounds; i++) {
                if (i % 20 == 0) {
                    barrier.await();
                }
                AccountInfo own = new AccountInfo("oid" + i, "user");
                // Half of them enter through rename - an account info the server answered
                interned[i] = thread % 2 == 0 ? pool.intern(own) : pool.rename(own);
                assertSame(interned[i], pool.intern(own));
                AccountInfo ofThread = new AccountInfo("oid" + i + "-" + thread, "user");
                assertSame(ofThread, pool.intern(ofThread));
            }
            return interned;
        });
        for (AccountInfo[] result : results) {
            for (int i = 0; i < rounds; i++) {
                assertSame(results.get(0)[i], result[i]);
            }
        }
    }

    private volatile int renamedTo;
    private volatile boolean finished;

    /** A rename is visible to every thread the moment it returned. */
    @Test
    public void everyThreadSeesTheLatestName() throws Exception {
        int renames = 50_000;
        AccountInfo other = pool.intern(new AccountInfo("other", "other"));
        AccountInfo first = pool.intern(new AccountInfo("oid", "0"));
        inAllThreads(thread -> {
            if (thread == 0) {
                try {
                    for (int i = 1; i <= renames; i++) {
                        AccountInfo renamed = new AccountInfo("oid", String.valueOf(i));
                        assertSame(renamed, pool.rename(renamed));
                        renamedTo = i;
                    }
                } finally {
                    finished = true;
                }
                return null;
            }
            boolean last;
            do {
                last = finished;
                int before = renamedTo;
                assertTrue(number(pool.intern(first)) >= before);
                assertTrue(number(pool.intern(new AccountInfo("oid", "0"))) >= before);
                assertSame(other, pool.intern(new AccountInfo("other", "other")));
            } while (!last);
            return null;
        });
        assertEquals(String.valueOf(renames), pool.intern(first).getUsername());
    }

    /** The instance replaced by a rename was the key of the pool once: collected, it took the new name with it. */
    @Test
    public void theNewNameOutlivesTheReplacedInstance() throws Exception {
        WeakReference<AccountInfo> replaced = new WeakReference<>(pool.intern(new AccountInfo("oid", "old")));
        pool.rename(new AccountInfo("oid", "new"));
        for (int i = 0; i < 300 && replaced.get() != null; i++) {
            System.gc();
            Thread.sleep(100);
        }
        assertNull(replaced.get(), "The pool holds the current instance only");
        assertEquals("new", pool.intern(new AccountInfo("oid", "old")).getUsername());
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

    private static int number(AccountInfo accountInfo) {
        return Integer.parseInt(accountInfo.getUsername());
    }
}
