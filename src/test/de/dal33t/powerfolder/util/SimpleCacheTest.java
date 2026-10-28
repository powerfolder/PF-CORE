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
package de.dal33t.powerfolder.util;


import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.LinkedList;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.SimpleCache;
import de.dal33t.powerfolder.util.Util;
import de.dal33t.powerfolder.util.test.TestHelper;
import junit.framework.TestCase;

public class SimpleCacheTest extends TestCase {

    public void testValidCache() {
        Collection<String> expected = new LinkedList<>();
        SimpleCache<String, String> cache = new SimpleCache<>(
            Util.createConcurrentHashMap(), 100, TimeUnit.MILLISECONDS);

        for (int i = 0; i < 1000; i++) {
            String id = IdGenerator.makeId();
            expected.add(id);
            cache.put(id, id);

            String aId = cache.getValidEntry(id);
            assertEquals(id, aId);
        }
        assertEquals(1000, cache.getCacheHits());
        assertEquals(0, cache.getCacheMisses());

        TestHelper.waitMilliSeconds(200);

        for (String eId : expected) {
            String aId = cache.getValidEntry(eId);
            assertNull(aId);
        }
        assertEquals(1000, cache.getCacheHits());
        assertEquals(1000, cache.getCacheMisses());
    }


    /** INT-1809: a bounded cache drops the expired entries first, then any but the new one - never beyond its limit. */
    public void testMaxEntries() {
        SimpleCache<String, String> cache = new SimpleCache<>(1, TimeUnit.HOURS, 3);
        for (int i = 0; i < 10; i++) {
            cache.put("key" + i, "value" + i);
            assertTrue(cache.size() <= 3, "Size " + cache.size() + " after " + (i + 1) + " puts");
            assertEquals(cache.getValidEntry("key" + i), "The entry just added stays", "value" + i);
        }
        try {
            new SimpleCache<String, String>(1, TimeUnit.HOURS, 0);
            fail("IllegalArgumentException expected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    public void testMaxEntriesShrinksWithRoomToSpare() {
        SimpleCache<String, String> cache = new SimpleCache<>(1, TimeUnit.HOURS, 100);
        for (int i = 0; i <= 100; i++) {
            cache.put("key" + i, "value" + i);
        }
        assertEquals(cache.size(), "Over the limit the cache shrinks to 90 % - not one entry per put", 90);
    }

    /** Logins of many request threads fill the cache at once - it must neither fail nor outgrow its limit by much. */
    public void testMaxEntriesUnderConcurrentPuts() throws Exception {
        SimpleCache<String, String> cache = new SimpleCache<>(1, TimeUnit.HOURS, 1000);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> puts = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                String prefix = "thread" + t + "-";
                puts.add(pool.submit(() -> {
                    for (int i = 0; i < 5000; i++) {
                        cache.put(prefix + i, "value");
                    }
                }));
            }
            for (Future<?> put : puts) {
                put.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue("Size " + cache.size(), cache.size() <= 1000 + threads);
    }

    public void testMaxEntriesDropsExpiredFirst() {
        SimpleCache<String, String> cache = new SimpleCache<>(50, TimeUnit.MILLISECONDS, 2);
        cache.put("old1", "x");
        cache.put("old2", "x");
        TestHelper.waitMilliSeconds(100);
        cache.put("new", "y");
        assertEquals(cache.size(), "Both expired entries are gone, the new one stays", 1);
        assertEquals("y", cache.getValidEntry("new"));
    }
}
