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
import de.dal33t.powerfolder.util.Pair;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectOutputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1991: Server keys only over a validated HTTPS connection and never for a server of another service.
 */
public class ServerClientLoadPublicKeysTest extends ControllerTestCase {
    private static final String KEYS_PATH = ServerClient.SERVER_PUBLIC_KEYS_URI;

    private final AtomicInteger requests = new AtomicInteger();

    @Test
    public void httpUrlIsNotRequested() throws Exception {
        MemberInfo server = ServerClientServerKeysTest.node("A");
        URL url = url("http", keyList(server));

        assertFalse(getController().getOSClient().loadPublicKeysFrom(url, Collections.singleton(server)));
        assertEquals(0, requests.get());
    }

    @Test
    public void trustAnyIsNotRequested() throws Exception {
        MemberInfo server = ServerClientServerKeysTest.node("A");
        URL url = url("https", keyList(server));
        ConfigurationEntry.SECURITY_SSL_TRUST_ANY.setValue(getController(), true);
        try {
            assertFalse(getController().getOSClient().loadPublicKeysFrom(url, Collections.singleton(server)));
        } finally {
            ConfigurationEntry.SECURITY_SSL_TRUST_ANY.setValue(getController(), false);
        }
        assertEquals(0, requests.get());
    }

    @Test
    public void validatedHttpsUrlIsRequested() throws Exception {
        MemberInfo server = ServerClientServerKeysTest.node("A");
        MemberInfo other = ServerClientServerKeysTest.node("B");
        URL url = url("https", keyList(other));

        assertTrue(getController().getOSClient().loadPublicKeysFrom(url, Collections.singleton(server)));
        assertEquals(1, requests.get());
    }

    @Test
    public void keyOfAServerOfAnotherServiceIsRefused() throws Exception {
        ServerClient primary = getController().getOSClient();
        MemberInfo primaryServer = primary.getServer().getInfo();
        primaryServer.getNode(getController(), true);
        ServerClient federated = new ServerClient(getController(), new Properties(), "federated", "localhost:1",
            null, false, false);
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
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
        Logger logger = Logger.getLogger(ServerClient.class.getName());
        logger.addHandler(handler);
        try {
            URL url = url("https", keyList(primaryServer));
            assertFalse(federated.loadPublicKeysFrom(url, Collections.singleton(primaryServer)));
        } finally {
            logger.removeHandler(handler);
        }
        assertEquals(1, requests.get());
        assertTrue(warnings.contains(primaryServer + ": Refused public key from https://localhost:443" + KEYS_PATH
            + ", a server of another service"), warnings.toString());
    }

    private static byte[] keyList(MemberInfo server) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        ArrayList<Pair<MemberInfo, java.security.PublicKey>> keys = new ArrayList<>();
        keys.add(new Pair<>(server, generator.generateKeyPair().getPublic()));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(keys);
        }
        return bytes.toByteArray();
    }

    /**
     * @return a URL that answers with {@code content} and counts the requests, without a network connection
     */
    private URL url(String protocol, byte[] content) throws IOException {
        return new URL(protocol, "localhost", 443, KEYS_PATH, new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) {
                requests.incrementAndGet();
                return new URLConnection(u) {
                    @Override
                    public void connect() {
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(content);
                    }
                };
            }
        });
    }
}
