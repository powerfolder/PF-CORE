package de.dal33t.powerfolder.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Login URLs opened in the browser carry a one-time password in the query; the log shows the URL without it.
 */
public class BrowserLauncherTest {

    private static final String LOGIN_URL = "https://example.com/login?PasswordOBF=secret&originalURI=myaccount";

    @Test
    public void queryIsCutForTheLog() {
        assertEquals("https://example.com/login?...", BrowserLauncher.withoutQuery(LOGIN_URL));
    }

    @Test
    public void urlWithoutQueryIsLoggedAsIs() {
        assertEquals("https://example.com/files", BrowserLauncher.withoutQuery("https://example.com/files"));
    }

    @Test
    public void failureMessagesKeepThePasswordOut() {
        IOException browse = new IOException("Failed to open " + LOGIN_URL + ". Error message: no browser");
        String described = BrowserLauncher.describe(new IllegalStateException("launch", browse), LOGIN_URL);
        assertFalse(described.contains("secret"), described);
        assertTrue(described.contains("IOException: Failed to open https://example.com/login?..."), described);

        URISyntaxException syntax = new URISyntaxException("PasswordOBF=secret&originalURI=myaccount", "Illegal");
        assertFalse(BrowserLauncher.describe(syntax, LOGIN_URL).contains("secret"));
    }

    @Test
    public void openerOutputKeepsThePasswordOut() {
        String output = "gio: " + LOGIN_URL + ": Operation not supported";
        assertEquals("gio: https://example.com/login?...: Operation not supported",
            BrowserLauncher.mask(output, "open", LOGIN_URL));
        assertEquals("no url here", BrowserLauncher.mask("no url here", "https://example.com/?"));
    }
}
