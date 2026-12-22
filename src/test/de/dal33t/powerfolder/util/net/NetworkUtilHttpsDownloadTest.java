/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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
package de.dal33t.powerfolder.util.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;

/**
 * INT-2031: {@link NetworkUtil#openHttpsDownload(String)} against a local HTTPS server with a self-signed certificate:
 * status, redirects and certificate validation, also with "trust any certificate".
 */
public class NetworkUtilHttpsDownloadTest {

    private static final String ALIAS = "download";
    private static final char[] PASSWORD = "changeit".toCharArray();

    @TempDir
    static Path tlsDir;

    private static KeyStore serverKeys;
    private static HttpsServer server;
    private static String base;

    @BeforeAll
    public static void startServer() throws Exception {
        serverKeys = selfSignedKeyStore();
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(serverKeys, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        int port = server.getAddress().getPort();
        base = "https://127.0.0.1:" + port;
        server.createContext("/ok", ex -> respond(ex, 200, null, "installer"));
        server.createContext("/missing", ex -> respond(ex, 404, null, "not found"));
        server.createContext("/choices", ex -> respond(ex, 300, null, "<html>choices</html>"));
        server.createContext("/moved", ex -> respond(ex, 302, "/ok", ""));
        server.createContext("/to-http", ex -> respond(ex, 302, "http://127.0.0.1:" + port + "/ok", ""));
        server.createContext("/loop", ex -> respond(ex, 302, "/loop", ""));
        server.createContext("/sni", ex -> respond(ex, 200, null, requestedServerNames(ex)));
        server.start();
    }

    @AfterAll
    public static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void downloadAnswered() throws Exception {
        HttpsURLConnection con = NetworkUtil.openHttpsDownload(base + "/ok", trusting(), null);
        try (InputStream in = con.getInputStream()) {
            assertEquals("installer", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    public void notFoundRefused() {
        IOException e = assertThrows(IOException.class,
            () -> NetworkUtil.openHttpsDownload(base + "/missing", trusting(), null));
        assertTrue(e.getMessage().contains("404"), e.getMessage());
    }

    @Test
    public void redirectWithoutLocationRefused() {
        // Like Apache's 300 Multiple Choices for a missing file: its page must not become the installer
        IOException e = assertThrows(IOException.class,
            () -> NetworkUtil.openHttpsDownload(base + "/choices", trusting(), null));
        assertTrue(e.getMessage().contains("300"), e.getMessage());
    }

    @Test
    public void redirectFollowedOnHttps() throws Exception {
        HttpsURLConnection con = NetworkUtil.openHttpsDownload(base + "/moved", trusting(), null);
        assertEquals(200, con.getResponseCode());
        assertTrue(con.getURL().toExternalForm().endsWith("/ok"), con.getURL().toExternalForm());
        con.disconnect();
    }

    @Test
    public void redirectToHttpRefused() {
        IOException e = assertThrows(IOException.class,
            () -> NetworkUtil.openHttpsDownload(base + "/to-http", trusting(), null));
        assertTrue(e.getMessage().startsWith("Refused redirect to http://"), e.getMessage());
    }

    @Test
    public void redirectLimit() {
        IOException e = assertThrows(IOException.class,
            () -> NetworkUtil.openHttpsDownload(base + "/loop", trusting(), null));
        assertTrue(e.getMessage().startsWith("Too many redirects"), e.getMessage());
    }

    @Test
    public void untrustedCertificateRefusedAlsoWithTrustAny() throws Exception {
        // The default trust store does not know the self-signed certificate
        assertThrows(SSLHandshakeException.class, () -> NetworkUtil.openHttpsDownload(base + "/ok"));

        SSLSocketFactory defaultFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HostnameVerifier defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
        try {
            NetworkUtil.installAllTrustingSSLManager();
            HttpsURLConnection plain = (HttpsURLConnection) new URL(base + "/ok").openConnection();
            assertEquals(200, plain.getResponseCode(), "Any certificate trusted outside of downloads");
            plain.disconnect();

            assertThrows(SSLHandshakeException.class, () -> NetworkUtil.openHttpsDownload(base + "/ok"));
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(defaultFactory);
            HttpsURLConnection.setDefaultHostnameVerifier(defaultVerifier);
        }
    }

    /** PFS-6230: Hosts like OpenAI's file CDN require the server name (SNI), also with "trust any certificate" */
    @Test
    public void serverNameSentAlsoWithTrustAny() throws Exception {
        SSLSocketFactory defaultFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HostnameVerifier defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
        try {
            NetworkUtil.installAllTrustingSSLManager();
            // Read once per JVM by the JDK: "false" would drop SNI for every later connection
            assertNotEquals("false", System.getProperty("jsse.enableSNIExtension"));
            SSLSocketFactory factory = HttpsURLConnection.getDefaultSSLSocketFactory();
            try (SSLSocket socket = (SSLSocket) factory.createSocket("127.0.0.1", server.getAddress().getPort())) {
                socket.setSoTimeout(10 * 1000);
                SSLParameters params = socket.getSSLParameters();
                params.setServerNames(List.of(new SNIHostName("files.example.test")));
                socket.setSSLParameters(params);
                socket.getOutputStream().write(("GET /sni HTTP/1.1\r\nHost: files.example.test\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertTrue(response.endsWith("[files.example.test]"), response);
            }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(defaultFactory);
            HttpsURLConnection.setDefaultHostnameVerifier(defaultVerifier);
        }
    }

    /** The server names the client asked for in the TLS handshake */
    private static String requestedServerNames(HttpExchange exchange) {
        ExtendedSSLSession session = (ExtendedSSLSession) ((HttpsExchange) exchange).getSSLSession();
        return session.getRequestedServerNames().stream().map(name -> ((SNIHostName) name).getAsciiName()).toList()
            .toString();
    }

    private static void respond(HttpExchange exchange, int code, String location, String body) throws IOException {
        if (location != null) {
            exchange.getResponseHeaders().set("Location", location);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** Validates against the self-signed certificate of the local server only */
    private static SSLSocketFactory trusting() throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry(ALIAS, serverKeys.getCertificate(ALIAS));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context.getSocketFactory();
    }

    /** A self-signed certificate for 127.0.0.1, created once with the keytool of the running JDK */
    private static KeyStore selfSignedKeyStore() throws Exception {
        Path file = tlsDir.resolve("download.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", ALIAS, "-keyalg", "EC",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", file.toString(), "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD))
            .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, process.exitValue(), output);
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            keyStore.load(in, PASSWORD);
        }
        return keyStore;
    }
}
