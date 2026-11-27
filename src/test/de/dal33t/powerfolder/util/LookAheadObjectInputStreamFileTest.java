/*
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
package de.dal33t.powerfolder.util;

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;
import java.util.logging.Level;

import static org.junit.Assert.*;

/**
 * INT-1990: Files PowerFolder writes into a folder, its system directory or the maintenance folder are read with the
 * classes of the file only.
 */
public class LookAheadObjectInputStreamFileTest {
    private static final Set<String> LIGHT = LookAheadObjectInputStream.fileClasses("de.dal33t.powerfolder.light.");

    private Path dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("int1990");
    }

    @After
    public void tearDown() throws IOException {
        PathUtils.recursiveDelete(dir);
    }

    /** What a folder database holds on a server: addresses of all kinds and dates Hibernate loaded. */
    @Test
    public void folderDataWithAddressesAndHibernateDatesIsRead() throws Exception {
        MemberInfo resolved = member("resolved");
        resolved.setConnectAddress(new InetSocketAddress(InetAddress.getByAddress(new byte[]{10, 0, 0, 1}), 1337));
        resolved.setLastConnectTime(new Timestamp(1_000_000L));
        MemberInfo unresolved = member("unresolved");
        unresolved.setConnectAddress(InetSocketAddress.createUnresolved("node.invalid", 1337));
        MemberInfo ipv6 = member("ipv6");
        ipv6.setConnectAddress(new InetSocketAddress(InetAddress.getByName("::1"), 1337));
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("int1990");
        FileInfo[] files = {FileInfoFactory.lookupInstanceForTest(foInfo, "a.txt", new Date(5000))};
        List<Object> data = new ArrayList<>(List.of(new Date(), new BigDecimal("12.50"), new AtomicInteger(3),
            new CopyOnWriteArrayList<>(List.of("x")), new HashMap<>(Map.of("k", 1L))));

        Path file = write(files, new MemberInfo[]{resolved, unresolved, ipv6}, data);
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(file, LIGHT)) {
            assertEquals("a.txt", ((FileInfo[]) in.readObject())[0].getRelativeName());
            MemberInfo[] members = (MemberInfo[]) in.readObject();
            assertEquals(resolved.getConnectAddress(), members[0].getConnectAddress());
            assertEquals(new Timestamp(1_000_000L), members[0].getLastConnectTime());
            assertEquals("node.invalid", members[1].getConnectAddress().getHostString());
            assertEquals(ipv6.getConnectAddress(), members[2].getConnectAddress());
            // AtomicInteger has no equals
            assertEquals(data.toString(), in.readObject().toString());
        }
    }

    @Test
    public void foreignClassIsRefused() throws Exception {
        Map<String, Object> planted = new HashMap<>();
        planted.put("link", new URL("http://localhost/"));
        assertRefused(write(planted), LIGHT);
        assertRefused(write((Object) new URL[]{new URL("http://localhost/")}), LIGHT);
        // Allowed by the protocol whitelist, not by a file.
        assertRefused(write(new LogRecord(Level.INFO, "planted")), LIGHT);
        assertRefused(write(new StringBuilder("planted")), LIGHT);
    }

    @Test
    public void arraysNestedClassesAndPackagesFollowTheList() {
        Set<String> classes = Set.of("de.dal33t.powerfolder.light.", "java.lang.String");
        assertTrue(LookAheadObjectInputStream.isAllowed("[[B", classes));
        assertTrue(LookAheadObjectInputStream.isAllowed("[Ljava.lang.String;", classes));
        assertTrue(LookAheadObjectInputStream.isAllowed("[[Lde.dal33t.powerfolder.light.FileInfo;", classes));
        assertTrue(LookAheadObjectInputStream.isAllowed("java.lang.String$CaseInsensitiveComparator", classes));
        assertTrue(LookAheadObjectInputStream.isAllowed("de.dal33t.powerfolder.light.FileInfo$Inner", classes));
        assertFalse(LookAheadObjectInputStream.isAllowed("[Ljava.net.URL;", classes));
        assertFalse(LookAheadObjectInputStream.isAllowed("java.lang.StringBuilder", classes));
        assertFalse(LookAheadObjectInputStream.isAllowed("de.dal33t.powerfolder.light.sub.Planted", classes));
        assertFalse(LookAheadObjectInputStream.isAllowed("[Lde.dal33t.powerfolder.light", classes));
        assertTrue(LookAheadObjectInputStream.isAllowed("java.util.HashMap", LIGHT));
        assertFalse(LookAheadObjectInputStream.isAllowed("java.util.logging.LogRecord", LIGHT));
    }

    @Test
    public void proxyIsRefused() throws Exception {
        Object proxy = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Runnable.class},
            new Handler());
        assertRefused(write(proxy), LookAheadObjectInputStream.fileClasses(Handler.class.getName()));
    }

    @Test
    public void fileLargerThanAMessageIsRead() throws Exception {
        // The file bounds itself, larger than the 64 MB a message may hold on later versions.
        byte[] large = new byte[64 * 1024 * 1024 + 1024];
        Path file = write((Object) large);
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(file, LIGHT)) {
            assertEquals(large.length, ((byte[]) in.readObject()).length);
        }
    }

    @Test
    public void arrayLargerThanTheFileIsRefused() throws Exception {
        Path file = write((Object) new byte[100_000]);
        // Cut the file: the array announces more than the rest holds.
        Files.write(file, java.util.Arrays.copyOf(Files.readAllBytes(file), 1000));
        assertRefused(file, LIGHT);
    }

    @Test
    public void depthBeyondTheBoundIsRefused() throws Exception {
        Path file = write(nestedLists(40));
        assertRefused(file, LIGHT);
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(file, 80, LIGHT)) {
            assertNotNull(in.readObject());
        }
        assertRefused(write(nestedLists(100)), 80, LIGHT);
    }

    /** A deep file still bounds what a hash table holds: hashing nested lists doubles the CPU per level. */
    @Test
    public void hashBombInADeepFileIsRefused() throws Exception {
        Set<Object> bomb = new HashSet<>();
        List<Object> top = new ArrayList<>();
        // Hashed while still empty, filled afterwards: only the reader hashes the whole tree.
        bomb.add(top);
        List<Object> deep = sharedNestedLists(60);
        top.add(deep);
        top.add(deep);
        Path file = write(bomb);
        long start = System.currentTimeMillis();
        assertRefused(file, 256, LIGHT);
        assertTrue("Refused before hashing", System.currentTimeMillis() - start < 2000);

        // Same in a ConcurrentHashMap, which older folder statistics hold.
        Map<Object, Object> concurrent = new ConcurrentHashMap<>();
        List<Object> key = new ArrayList<>();
        concurrent.put(key, "value");
        key.add(deep);
        key.add(deep);
        start = System.currentTimeMillis();
        assertRefused(write(concurrent), 256, LIGHT);
        assertTrue("Refused before hashing", System.currentTimeMillis() - start < 2000);

        // A table with flat keys next to a deep tree is fine.
        Map<String, Object> report = new HashMap<>(Map.of("site", "a"));
        Path legit = write(report, nestedLists(100));
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(legit, 256, LIGHT)) {
            assertEquals(report, in.readObject());
            assertNotNull(in.readObject());
        }
    }

    // Helpers ****************************************************************

    private static MemberInfo member(String id) {
        return new MemberInfo(id, id, null);
    }

    private static List<Object> nestedLists(int depth) {
        List<Object> root = new ArrayList<>();
        List<Object> current = root;
        for (int i = 0; i < depth; i++) {
            List<Object> next = new ArrayList<>();
            current.add(next);
            current = next;
        }
        return root;
    }

    // Each level holds the next one twice: 2^depth hash codes on reading.
    private static List<Object> sharedNestedLists(int depth) {
        List<Object> current = new ArrayList<>();
        for (int i = 0; i < depth; i++) {
            List<Object> outer = new ArrayList<>();
            outer.add(current);
            outer.add(current);
            current = outer;
        }
        return current;
    }

    private Path write(Object... objects) throws IOException {
        Path file = Files.createTempFile(dir, "file", ".ser");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            for (Object object : objects) {
                out.writeObject(object);
            }
        }
        return file;
    }

    private static void assertRefused(Path file, Set<String> classes) {
        assertRefused(file, LookAheadObjectInputStream.MAX_DEPTH, classes);
    }

    private static void assertRefused(Path file, long maxDepth, Set<String> classes) {
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(file, maxDepth, classes)) {
            in.readObject();
            fail("Not refused: " + file);
        } catch (InvalidClassException e) {
            // Refused
        } catch (IOException | ClassNotFoundException e) {
            throw new AssertionError("Not refused but failed: " + file, e);
        }
    }

    private static class Handler implements InvocationHandler, Serializable {
        private static final long serialVersionUID = 1L;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            return null;
        }
    }
}
