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
package de.dal33t.powerfolder.util.logging.handlers;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PFS-4549: the TLS syslog connection accepts only a receiver whose certificate matches the configured host.
 */
public class TCPTLSSyslogHandlerTest {

    private static final String ALIAS = "receiver";
    private static final char[] PASSWORD = "changeit".toCharArray();

    @TempDir
    Path tempDir;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private SSLServerSocket server;
    private TCPTLSSyslogHandler handler;

    @AfterEach
    public void tearDown() throws IOException {
        if (handler != null) {
            handler.close();
        }
        if (server != null) {
            server.close();
        }
        executor.shutdownNow();
    }

    @Test
    public void certificateForAnotherHostIsRefused() throws Exception {
        // Trusted, but issued for another host name: was accepted before PFS-4549
        KeyStore keyStore = keyStore("evil.example.org");
        startServer(keyStore);
        handler = handler(trusting(keyStore));

        List<LogRecord> warnings = new ArrayList<>();
        Logger log = Logger.getLogger(TCPTLSSyslogHandler.class.getName());
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                warnings.add(record);
                // The syslog handler itself never queues its own diagnostics
                handler.publish(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Level oldLevel = log.getLevel();
        log.setLevel(Level.ALL);
        log.addHandler(capture);
        try {
            IOException e = assertThrows(IOException.class, handler::connect);
            assertThrows(IOException.class, handler::connect);

            assertTrue(hasCause(e, SSLHandshakeException.class), String.valueOf(e));
            assertFalse(handler.isConnected());
        } finally {
            log.removeHandler(capture);
            log.setLevel(oldLevel);
        }
        // Logged once, not on every retry
        assertEquals(1, warnings.size(), String.valueOf(warnings));
        assertEquals(Level.WARNING, warnings.get(0).getLevel());
        assertTrue(warnings.get(0).getMessage().startsWith("Syslog receiver localhost:" + server.getLocalPort() + ": "),
            warnings.get(0).getMessage());
        assertEquals(0, handler.getBufferSize());
    }

    @Test
    public void certificateForTheHostIsAccepted() throws Exception {
        KeyStore keyStore = keyStore("localhost");
        Future<String> received = startServer(keyStore);
        handler = handler(trusting(keyStore));

        handler.publish(new LogRecord(Level.WARNING, "syslog over TLS"));

        String line = received.get(30, TimeUnit.SECONDS);
        assertNotNull(line);
        assertTrue(line.endsWith("syslog over TLS"), line);
    }

    private TCPTLSSyslogHandler handler(SSLSocketFactory factory) {
        TCPTLSSyslogHandler tlsHandler = new TCPTLSSyslogHandler() {
            @Override
            protected SSLSocketFactory getSSLSocketFactory() {
                return factory;
            }
        };
        tlsHandler.init("test", "localhost", server.getLocalPort(), true);
        return tlsHandler;
    }

    /**
     * @return the first line the receiver reads after a successful handshake
     */
    private Future<String> startServer(KeyStore keyStore) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        server = (SSLServerSocket) context.getServerSocketFactory()
            .createServerSocket(0, 1, InetAddress.getByName("localhost"));
        // Completed before the socket closes: a TLS close waits for the sender's close_notify
        CompletableFuture<String> line = new CompletableFuture<>();
        executor.execute(() -> {
            while (!line.isDone()) {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.setSoTimeout(30_000);
                    socket.startHandshake();
                    line.complete(new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8)).readLine());
                } catch (IOException e) {
                    // A refused handshake: wait for the next connection attempt
                    if (server.isClosed()) {
                        line.completeExceptionally(e);
                    }
                }
            }
        });
        return line;
    }

    private static SSLSocketFactory trusting(KeyStore keyStore) throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry(ALIAS, keyStore.getCertificate(ALIAS));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context.getSocketFactory();
    }

    /**
     * A self-signed certificate for the given DNS name, created with the keytool of the running JDK.
     */
    private KeyStore keyStore(String dnsName) throws Exception {
        Path file = tempDir.resolve(dnsName + ".p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", ALIAS, "-keyalg", "EC",
            "-dname", "CN=" + dnsName, "-ext", "SAN=dns:" + dnsName, "-validity", "2", "-storetype", "PKCS12",
            "-keystore", file.toString(), "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD))
            .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, process.exitValue(), output);
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            keyStore.load(in, PASSWORD);
        }
        return keyStore;
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (Throwable t = throwable; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }
}
