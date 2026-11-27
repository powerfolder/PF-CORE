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
package de.dal33t.powerfolder.clientserver;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.util.AllowListObjectInputFilter;
import de.dal33t.powerfolder.util.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1991: The server keys received from the own server: allow-list, only for the servers of its node list, a known
 * key is kept.
 */
public class ServerClientServerKeysTest {
    private static final String NETWORK_ID = ConfigurationEntry.NETWORK_ID.getDefaultValue();
    private static PublicKey keyA;
    private static PublicKey keyB;

    private final MemberInfo serverA = node("A");
    private final MemberInfo serverB = node("B");
    private final Logger logger = Logger.getLogger(ServerClient.class.getName());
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

    @BeforeAll
    public static void generateKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyA = generator.generateKeyPair().getPublic();
        keyB = generator.generateKeyPair().getPublic();
    }

    @BeforeEach
    public void setUp() {
        logger.addHandler(handler);
    }

    @AfterEach
    public void tearDown() {
        logger.removeHandler(handler);
    }

    @Test
    public void keyListOfTheServerIsRead() throws Exception {
        // Like the server writes it: an ArrayList of pairs of node and key
        Object pkList = read(serialize(keys(new Pair<>(serverA, keyA), new Pair<>(serverB, keyB))));

        Map<MemberInfo, PublicKey> newKeys = ServerClient.newServerKeys(pkList, servers(serverA, serverB),
            node -> null, "test");

        assertEquals(2, newKeys.size());
        assertEquals(keyA, newKeys.get(serverA));
        assertEquals(keyB, newKeys.get(serverB));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    public void keyOfANodeOutsideItsNodeListIsRefused() throws Exception {
        Object pkList = read(serialize(keys(new Pair<>(serverA, keyA), new Pair<>(serverB, keyB))));

        Map<MemberInfo, PublicKey> newKeys = ServerClient.newServerKeys(pkList, servers(serverA), node -> null,
            "test");

        assertEquals(Collections.singletonMap(serverA, keyA), newKeys);
        assertEquals(Collections.singletonList(serverB + ": Refused public key from test, not a server of its node "
            + "list"), warnings);
    }

    @Test
    public void knownKeyIsKept() throws Exception {
        Object pkList = read(serialize(keys(new Pair<>(serverA, keyB), new Pair<>(serverB, keyB))));

        Map<MemberInfo, PublicKey> newKeys = ServerClient.newServerKeys(pkList, servers(serverA, serverB),
            node -> node.equals(serverA) ? keyA : keyB, "test");

        assertTrue(newKeys.isEmpty(), newKeys.toString());
        assertEquals(Collections.singletonList(serverA + ": Kept known public key, test sent a different one"),
            warnings);
    }

    @Test
    public void malformedKeyListTakesNoKey() throws Exception {
        Set<MemberInfo> servers = servers(serverA, serverB);
        Object stringNode = read(serialize(keys(new Pair<>(serverA, keyA), new Pair<>("B", keyB))));
        assertThrows(ClassCastException.class, () -> ServerClient.newServerKeys(stringNode, servers, node -> null,
            "test"));

        Object stringKey = read(serialize(keys(new Pair<>(serverA, keyA), new Pair<>(serverB, "key"))));
        assertThrows(ClassCastException.class, () -> ServerClient.newServerKeys(stringKey, servers, node -> null,
            "test"));

        Object noPair = read(serialize(keys(new Pair<>(serverA, keyA), serverB)));
        assertThrows(ClassCastException.class, () -> ServerClient.newServerKeys(noPair, servers, node -> null,
            "test"));
    }

    @Test
    public void foreignClassInKeyListIsRefused() throws Exception {
        byte[] content = serialize(keys(new Pair<>(serverA, keyA), new TreeMap<>(Collections.singletonMap("a", "b"))));
        assertThrows(InvalidClassException.class, () -> read(content));
    }

    private static Object read(byte[] content) throws IOException, ClassNotFoundException {
        try (ObjectInputStream in = AllowListObjectInputFilter.open(new ByteArrayInputStream(content), "test",
            AllowListObjectInputFilter.MAX_BYTES, ServerClient.PUBLIC_KEYS_CLASSES))
        {
            return in.readObject();
        }
    }

    private static byte[] serialize(Object object) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(object);
        }
        return bytes.toByteArray();
    }

    private static ArrayList<Object> keys(Object... keys) {
        return new ArrayList<>(Arrays.asList(keys));
    }

    private static Set<MemberInfo> servers(MemberInfo... servers) {
        return new HashSet<>(Arrays.asList(servers));
    }

    static MemberInfo node(String id) {
        MemberInfo node = new MemberInfo("nick " + id, id, NETWORK_ID);
        try {
            node.setConnectAddress(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 1337));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        node.setLastConnectTime(new Timestamp(1_700_000_000_000L));
        return node;
    }
}
