package de.dal33t.powerfolder.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Login URLs opened in the browser carry a one-time password in the query; the log shows the URL without it.
 */
public class BrowserLauncherTest {

    @Test
    public void queryIsCutForTheLog() {
        assertEquals("https://example.com/login?...",
            BrowserLauncher.withoutQuery("https://example.com/login?PasswordOBF=secret&originalURI=myaccount"));
    }

    @Test
    public void urlWithoutQueryIsLoggedAsIs() {
        assertEquals("https://example.com/files", BrowserLauncher.withoutQuery("https://example.com/files"));
    }
}
