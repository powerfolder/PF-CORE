package de.dal33t.powerfolder.util;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.message.ConfigurationLoadRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * INT-1981: database, plugin, script and folder directory settings and the switch config.api.enabled only come from
 * the node's own config file (PFS-6020: switching it off also from a pre-configuration). A server takes a SetConfig
 * from another node only with the switch on, and never for a file-only key. No value is ever logged.
 */
public class ConfigurationLoaderFileOnlyTest {

    private static final String SWITCH = ConfigurationEntry.CONFIG_API_ENABLED.getConfigKey();
    private static final String SECRET = "s3cret-value";
    /** INT-1992: server admin logins over the client protocol, from any address */
    private static final String ADMIN_CLIENT = "login.admin.client.enabled";

    private final Logger logger = Logger.getLogger(ConfigurationLoader.class.getName());
    private final List<LogRecord> records = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private Properties config;
    private Controller controller;

    @BeforeEach
    public void setUp() {
        logger.addHandler(handler);
        config = new Properties();
        controller = mock(Controller.class);
        when(controller.getConfig()).thenReturn(config);
        when(controller.getPreferences()).thenReturn(mock(Preferences.class));
    }

    @AfterEach
    public void tearDown() {
        logger.removeHandler(handler);
    }

    @Test
    public void codeExecutionKeysAreFileOnly() {
        String[] fileOnly = {"hibernate.connection.url", "hibernate.connection.driver_class", "database.url",
            "database.connections.max", "plugins", "plugins.disabled", "config.url", "installer.file", "login.script",
            "login.script.wait", "f.ABCDEF.dlscript", SWITCH, "plugin.webinterface.username",
            "plugin.webinterface.password", "plugin.server.maintenancefolderid", "update.check.url",
            "avira.savapi.sdk_path", "dist.classname", "dist.binaryname", "ldap.0.factory.class", "x.exec",
            "x.command", "x.program", "x.jar", "x.library", "f.ABCDEF.dir", "f.ABCDEF.commit-dir",
            "folderbase.deleteddir", " Plugins ", "LOGIN.SCRIPT", "create.folder.basedir.only", ADMIN_CLIENT,
            "LOGIN.ADMIN.CLIENT.ENABLED"};
        for (String key : fileOnly) {
            assertTrue(ConfigurationLoader.isFileOnly(key), key);
        }
        String[] generic = {"web.title", "dist.description", "mail.smtp.host", "mail.smtp.password",
            "mfa.database.required", "ldap.0.search.base", "login.admin.iplist", "files.archive.dir.name",
            "smb.dir.cache.ttl", "foldersbase", "nick"};
        for (String key : generic) {
            assertFalse(ConfigurationLoader.isFileOnly(key), key);
        }
        assertFalse(ConfigurationLoader.isFileOnly(null));
    }

    @Test
    public void switchIsLocalOnly() {
        assertTrue(ConfigurationLoader.isLocalOnly(SWITCH));
        assertTrue(ConfigurationEntry.CONFIG_API_ENABLED.getValueBoolean(controller), "PFS-6020: missing entry = on");

        // Switching on never comes from a pre-configuration, config URL or Cluster.config - an own false stays
        config.setProperty(SWITCH, "false");
        Properties pre = new Properties();
        pre.setProperty(SWITCH, "true");
        pre.setProperty(SWITCH + ConfigurationLoader.SUFFIX_OVERWRITE, "true");
        pre.setProperty("web.title", "Remote");
        ConfigurationLoader.mergeConfigs(pre, config, true);
        assertEquals("false", config.getProperty(SWITCH));
        assertFalse(ConfigurationEntry.CONFIG_API_ENABLED.getValueBoolean(controller));
        assertEquals("Remote", config.getProperty("web.title"));

        // ... and a node without an own entry gets none
        Properties empty = new Properties();
        assertEquals(1, ConfigurationLoader.mergeConfigs(pre, empty, true), "Only web.title merged");
        assertFalse(empty.containsKey(SWITCH));
    }

    /** PFS-6020: switching off comes from a pre-configuration or Cluster.config - the cloud is locked down centrally */
    @Test
    public void switchOffComesFromThePreConfiguration() {
        config.setProperty(SWITCH, "true");
        Properties pre = new Properties();
        pre.setProperty(SWITCH, " FALSE ");
        assertEquals(1, ConfigurationLoader.mergeConfigs(pre, config, false), "Also without overwrite");
        assertFalse(ConfigurationEntry.CONFIG_API_ENABLED.getValueBoolean(controller));

        Properties empty = new Properties();
        assertEquals(1, ConfigurationLoader.mergeConfigs(pre, empty, false));
        assertEquals("false", empty.getProperty(SWITCH), "Missing entry switched off");

        Properties cluster = new Properties();
        cluster.setProperty(SWITCH, "false");
        assertEquals(0, ConfigurationLoader.removeFileOnly(cluster), "Cluster.config keeps the off value");
        assertEquals("false", cluster.getProperty(SWITCH));

        // Off like getValueBoolean: any value but blank or true
        for (String off : new String[]{"no", "0", "off"}) {
            Properties own = new Properties();
            Properties offPre = new Properties();
            offPre.setProperty(SWITCH, off);
            assertTrue(ConfigurationLoader.mergeConfigApiSwitchOff(offPre, own), off);
            assertEquals("false", own.getProperty(SWITCH), off);
        }
        Properties blank = new Properties();
        blank.setProperty(SWITCH, " ");
        assertFalse(ConfigurationLoader.mergeConfigApiSwitchOff(blank, new Properties()), "Blank is no switch-off");
    }

    /** INT-1992: never from a pre-configuration, config URL, Cluster.config or SetConfig - also with the API on */
    @Test
    public void adminClientSwitchOnlyFromTheOwnConfigFile() {
        assertTrue(ConfigurationLoader.isLocalOnly(ADMIN_CLIENT));

        Properties pre = new Properties();
        pre.setProperty(ADMIN_CLIENT, "true");
        pre.setProperty(ADMIN_CLIENT + ConfigurationLoader.SUFFIX_OVERWRITE, "true");
        ConfigurationLoader.mergeConfigs(pre, config, true);
        assertFalse(config.containsKey(ADMIN_CLIENT), "Pre-configuration");

        ConfigurationLoader.processMessage(controller, new ConfigurationLoadRequest(ADMIN_CLIENT, "true", true, false));
        assertFalse(config.containsKey(ADMIN_CLIENT), "SetConfig");

        config.setProperty(SWITCH, "true");
        assertFalse(ConfigurationLoader.acceptsFromCluster(controller,
            new ConfigurationLoadRequest(ADMIN_CLIENT, "true", true, true), "node2"), "SetConfig, API on");

        Properties cluster = new Properties();
        cluster.setProperty(ADMIN_CLIENT, "true");
        assertEquals(1, ConfigurationLoader.removeFileOnly(cluster), "Cluster.config");
    }

    @Test
    public void clusterSetConfigRefusedWhileSwitchOff() {
        config.setProperty(SWITCH, "false");
        ConfigurationLoadRequest clr = new ConfigurationLoadRequest("web.title", SECRET, true, true);

        assertFalse(ConfigurationLoader.acceptsFromCluster(controller, clr, "node2"));

        assertEquals(1, records.size());
        assertEquals(Level.WARNING, records.get(0).getLevel());
        String line = records.get(0).getMessage();
        assertTrue(line.startsWith("web.title: Ignored SetConfig from node2"), line);
        assertTrue(line.contains(SWITCH + " is off"), line);
        assertFalse(line.contains(SECRET), line);
    }

    @Test
    public void clusterSetConfigWithSwitchOn() {
        config.setProperty(SWITCH, "true");

        assertTrue(ConfigurationLoader.acceptsFromCluster(controller,
            new ConfigurationLoadRequest("web.title", "Pushed", true, false), "node2"));
        for (String key : new String[]{"hibernate.connection.url", "database.url", "plugins", "login.script",
            "f.ABCDEF.dlscript", SWITCH, "plugin.webinterface.password"})
        {
            assertFalse(ConfigurationLoader.acceptsFromCluster(controller,
                new ConfigurationLoadRequest(key, SECRET, true, true), "node2"), key);
        }
        assertEquals(7, records.size());
        for (LogRecord record : records) {
            assertTrue(record.getMessage().contains("only the local config file sets it"), record.getMessage());
            assertFalse(record.getMessage().contains(SECRET), record.getMessage());
        }
    }

    @Test
    public void clusterReloadFromURLNeverAccepted() {
        config.setProperty(SWITCH, "true");
        assertFalse(ConfigurationLoader.acceptsFromCluster(controller,
            new ConfigurationLoadRequest("http://example.com/x.config", true, true), "node2"));
    }

    @Test
    public void setConfigMessageNeverSetsSwitch() {
        ConfigurationLoader.processMessage(controller, new ConfigurationLoadRequest(SWITCH, "true", true, false));
        assertFalse(config.containsKey(SWITCH));
        for (LogRecord record : records) {
            assertFalse(record.getMessage().contains("=true"), record.getMessage());
        }
    }

    @Test
    public void clusterConfigDropsFileOnlyKeys() {
        // What MaintenanceFolder does with a Cluster.config before it takes anything from it
        Properties cluster = new Properties();
        cluster.setProperty("plugins", "a.B");
        cluster.setProperty("hibernate.connection.url", "jdbc:h2:mem:x");
        cluster.setProperty("hibernate.connection.INIT", "RUNSCRIPT FROM 'x'");
        cluster.setProperty(SWITCH, "true");
        cluster.setProperty("web.title", "Cluster");

        assertEquals(4, ConfigurationLoader.removeFileOnly(cluster));
        assertEquals(1, cluster.size());
        assertEquals("Cluster", cluster.getProperty("web.title"));
    }

    /**
     * INT-1993: the admin account a server installs at start, the maintenance folder that tells it ran before and the
     * switch for the default admin password only come from the node's own config file - never logged with a secret.
     */
    @Test
    public void adminInstallationKeysOnlyFromTheOwnConfigFile() {
        String[] keys = {"plugin.webinterface.username", "plugin.webinterface.password",
            "plugin.server.maintenancefolderid", "security.admin.default_password.allowed"};
        config.setProperty(SWITCH, "true");
        for (String key : keys) {
            assertTrue(ConfigurationLoader.isLocalOnly(key), key);

            Properties pre = new Properties();
            pre.setProperty(key, SECRET);
            pre.setProperty(key + ConfigurationLoader.SUFFIX_OVERWRITE, "true");
            ConfigurationLoader.mergeConfigs(pre, config, true);
            assertFalse(config.containsKey(key), "Pre-configuration: " + key);

            ConfigurationLoader.processMessage(controller, new ConfigurationLoadRequest(key, SECRET, true, false));
            assertFalse(config.containsKey(key), "SetConfig: " + key);

            assertFalse(ConfigurationLoader.acceptsFromCluster(controller,
                new ConfigurationLoadRequest(key, SECRET, true, true), "node2"), "SetConfig, API on: " + key);

            Properties cluster = new Properties();
            cluster.setProperty(key, SECRET);
            assertEquals(1, ConfigurationLoader.removeFileOnly(cluster), "Cluster.config: " + key);
        }
        // The refused admin password never in the log
        for (LogRecord record : records) {
            String line = record.getMessage();
            assertFalse(line.startsWith("plugin.webinterface.password") && line.contains(SECRET), line);
        }
    }

    /**
     * INT-2048: the switch of the password hash is set cluster-wide - Cluster.config and SetConfig take it. A SetConfig
     * only stores the value, the server applies it at its next cluster config check.
     */
    @Test
    public void passwordHashSwitchFromTheCluster() {
        String key = "security.password.argon2";
        assertFalse(ConfigurationLoader.isLocalOnly(key));
        assertFalse(ConfigurationLoader.isFileOnly(key));
        config.setProperty(SWITCH, "true");
        config.setProperty(key, "true");

        Properties cluster = new Properties();
        cluster.setProperty(key, "false");
        assertEquals(0, ConfigurationLoader.removeFileOnly(cluster));
        ConfigurationLoader.mergeConfigs(cluster, config, true);
        assertEquals("false", config.getProperty(key));

        config.setProperty(key, "true");
        assertTrue(ConfigurationLoader.acceptsFromCluster(controller,
            new ConfigurationLoadRequest(key, "false", true, false), "node2"));
        ConfigurationLoader.processMessage(controller, new ConfigurationLoadRequest(key, "false", true, false));
        assertEquals("false", config.getProperty(key));
    }

    @Test
    public void requestToStringWithoutValue() {
        String text = new ConfigurationLoadRequest("mail.smtp.password", SECRET, true, true).toString();
        assertTrue(text.contains("mail.smtp.password"), text);
        assertFalse(text.contains(SECRET), text);
    }
}
