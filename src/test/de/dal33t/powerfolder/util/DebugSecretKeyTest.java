package de.dal33t.powerfolder.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** INT-1907: secrets found in clear text in real debug reports are masked; harmless settings stay readable. */
public class DebugSecretKeyTest {

    @Test
    public void secretsFromRealReportsAreMasked() {
        for (String key : new String[]{"server.connect.token", "server.connect.token.webdav",
            "web.inline_view.onlyoffice.jwt", "stripe.webhook.endpoint.secret", "avangate.secrect.key",
            "amplitude.api.key", "database.password", "ldap.bind.dn", "smtp.credentials",
            "security.version.api.secret.key", "login.admin.iplist", "license.key", "Some.APIKEY"})
        {
            assertTrue(Debug.isSecretKey(key), key);
        }
    }

    @Test
    public void harmlessSettingsStayReadable() {
        for (String key : new String[]{"authentication.order", "server.name", "folders.mount.keep.seconds",
            "web.port", "database.url", "net.bindaddress", "cmis.binding",
            "security.tokens.webdav.valid.time.seconds"})
        {
            assertFalse(Debug.isSecretKey(key), key);
        }
    }
}
