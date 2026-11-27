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

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.net.NodeList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1991: Streams received from a server are read with an allow-list, a size bound and a flat nesting.
 */
public class AllowListObjectInputFilterTest {
    private static final String NETWORK_ID = ConfigurationEntry.NETWORK_ID.getDefaultValue();
    private static final Set<String> LIST_CLASSES = AllowListObjectInputFilter.classes(MemberInfo.SERIAL_CLASSES,
        "java.util.ArrayList");

    private final Logger logger = Logger.getLogger(AllowListObjectInputFilter.class.getName());
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel() == Level.WARNING) {
                warnings.add(record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        logger.addHandler(handler);
        dir = Files.createTempDirectory("int1991");
    }

    @AfterEach
    public void tearDown() throws IOException {
        logger.removeHandler(handler);
        Files.deleteIfExists(dir.resolve("server.nodes"));
        Files.deleteIfExists(dir);
    }

    @Test
    public void nodeListOfTheServerIsRead() throws Exception {
        // Like the server writes it: the nodes from its database with a Timestamp, IPv4, IPv6 and unresolved address
        MemberInfo v4 = node("v4", new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 1337));
        MemberInfo v6 = node("v6", new InetSocketAddress(InetAddress.getByName("::1"), 1338));
        MemberInfo unresolved = node("unresolved", InetSocketAddress.createUnresolved("cluster.example.com", 1339));
        Set<MemberInfo> servers = new HashSet<>(Arrays.asList(v4, v6, unresolved));
        Path file = dir.resolve("server.nodes");
        new NodeList(new LinkedList<>(), new LinkedList<>(), new LinkedList<>(servers)).save(file);

        NodeList loaded = new NodeList();
        assertTrue(loaded.load(file.toUri().toURL()));

        assertEquals(servers, loaded.getServersSet());
        for (MemberInfo server : loaded.getServersSet()) {
            MemberInfo sent = server.equals(v4) ? v4 : server.equals(v6) ? v6 : unresolved;
            assertEquals(sent.getConnectAddress(), server.getConnectAddress());
            assertEquals(sent.getLastConnectTime(), server.getLastConnectTime());
        }
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    public void nodeListWithOtherElementsIsRefused() throws Exception {
        Path file = dir.resolve("server.nodes");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            out.writeObject(new ArrayList<>(Collections.singletonList("no node")));
            out.writeObject(null);
            out.writeObject(null);
        }
        assertThrows(ClassCastException.class, () -> new NodeList().load(file.toUri().toURL()));
    }

    @Test
    public void foreignClassIsRefused() throws Exception {
        Bomb.read = false;
        ArrayList<Object> list = new ArrayList<>();
        list.add(new Bomb());
        assertRefused(serialize(list), Bomb.class.getName());
        assertFalse(Bomb.read);

        assertRefused(serialize(new TreeMap<>(Collections.singletonMap("a", "b"))), TreeMap.class.getName());
    }

    @Test
    public void proxyIsRefused() throws Exception {
        Object proxy = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Runnable.class},
            new Handle());
        ArrayList<Object> list = new ArrayList<>();
        list.add(proxy);
        assertThrows(InvalidClassException.class, () -> read(serialize(list), LIST_CLASSES));
        assertEquals(1, warnings.size(), warnings.toString());
    }

    @Test
    public void largerStreamIsRefused() throws Exception {
        byte[] content = serialize(new byte[AllowListObjectInputFilter.MAX_BYTES]);
        assertThrows(InvalidObjectException.class, () -> AllowListObjectInputFilter.open(
            new ByteArrayInputStream(content), "test", AllowListObjectInputFilter.MAX_BYTES, LIST_CLASSES));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("test: Refused deserialization, more than"), warnings.get(0));

        byte[] small = serialize(new byte[100]);
        assertThrows(InvalidObjectException.class, () -> AllowListObjectInputFilter.open(
            new ByteArrayInputStream(small), "test", small.length - 1, LIST_CLASSES));
        assertArrayEquals(new byte[100], (byte[]) AllowListObjectInputFilter.open(new ByteArrayInputStream(small),
            "test", small.length, LIST_CLASSES).readObject());
    }

    @Test
    public void deepNestingIsRefused() throws Exception {
        assertNotNull(read(serialize(nested(9)), LIST_CLASSES));
        assertRefused(serialize(nested(12)), "");
    }

    @Test
    public void arrayLongerThanTheStreamIsRefused() throws Exception {
        long marker = 0x7FEEDDCCBBAA9988L;
        byte[] content = serialize(new long[]{marker});
        // The array length precedes its single element.
        int element = indexOf(content, bytesOf(marker));
        content[element - 4] = 0x00;
        content[element - 3] = 0x10;
        content[element - 2] = 0x00;
        content[element - 1] = 0x00;
        assertRefused(content, "[J");
    }

    private void assertRefused(byte[] content, String className) throws IOException {
        warnings.clear();
        assertThrows(InvalidClassException.class, () -> read(content, LIST_CLASSES));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("test: Refused deserialization of " + className),
            warnings.get(0));
    }

    private static Object read(byte[] content, Set<String> classes) throws IOException, ClassNotFoundException {
        try (ObjectInputStream in = AllowListObjectInputFilter.open(new ByteArrayInputStream(content), "test",
            AllowListObjectInputFilter.MAX_BYTES, classes))
        {
            return in.readObject();
        }
    }

    private static MemberInfo node(String id, InetSocketAddress address) {
        MemberInfo node = new MemberInfo("nick " + id, id, NETWORK_ID);
        node.setConnectAddress(address);
        node.setLastConnectTime(new Timestamp(1_700_000_000_000L));
        node.isSupernode = true;
        return node;
    }

    private static ArrayList<Object> nested(int levels) {
        ArrayList<Object> list = new ArrayList<>();
        for (int i = 1; i < levels; i++) {
            ArrayList<Object> outer = new ArrayList<>();
            outer.add(list);
            list = outer;
        }
        return list;
    }

    static byte[] serialize(Object object) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(object);
        }
        return bytes.toByteArray();
    }

    private static byte[] bytesOf(long value) {
        byte[] bytes = new byte[8];
        for (int i = 7; i >= 0; i--) {
            bytes[i] = (byte) value;
            value >>>= 8;
        }
        return bytes;
    }

    private static int indexOf(byte[] content, byte[] part) {
        for (int i = 0; i <= content.length - part.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(content, i, i + part.length), part)) {
                return i;
            }
        }
        throw new AssertionError("not found");
    }

    /**
     * A class with a side effect on deserialization, outside the allow-list.
     */
    static class Bomb implements Serializable {
        private static final long serialVersionUID = 1L;
        static volatile boolean read;

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            read = true;
        }
    }

    static class Handle implements InvocationHandler, Serializable {
        private static final long serialVersionUID = 1L;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            return null;
        }
    }
}
