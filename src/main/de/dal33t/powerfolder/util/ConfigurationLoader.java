/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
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
 *
 */
package de.dal33t.powerfolder.util;

import com.dd.plist.NSDictionary;
import com.dd.plist.PropertyListParser;
import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.FolderSettings;
import de.dal33t.powerfolder.message.ConfigurationLoadRequest;
import de.dal33t.powerfolder.util.os.OSUtil;
import org.apache.commons.cli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.prefs.Preferences;

/**
 * Helper class around configuration
 *
 * @author Christian Sprajc
 * @version $Revision$
 */
public class ConfigurationLoader {
    private static final String INITIAL_STARTUP_CONFIG_FILENAME = "initial_startup.config";
    public static final String DEFAULT_CONFIG_NAME = "Default";
    public static final String DEFAULT_CONFIG_FILENAME = DEFAULT_CONFIG_NAME + ".config";
    public static final String LDAP_CONFIG_NAME = "LDAP";
    public static final String RADIUS_CONFIG_NAME = "RADIUS";
    public static final String SHIBBOLETH_CONFIG_NAME = "Shibboleth";
    public static final String DEFAULT_PROPERTIES_URI = "/client_deployment/"
        + DEFAULT_CONFIG_FILENAME;
    public static final String PREFERENCES_PREFIX = "pref.";
    private static final int URL_CONNECT_TIMEOUT_SECONDS = 10;
    public static final String SUFFIX_OVERWRITE = ".overwrite";

    private static Logger LOG = Logger.getLogger(ConfigurationLoader.class
        .getName());

    /**
     * INT-1829: Keys only the node's own config file sets. They make the server run a command, so they are never
     * merged from a pre-configuration (config URL, installer file, Cluster.config) and never set by a
     * {@link ConfigurationLoadRequest} - whoever can push configuration must not choose that command. INT-1981: so is
     * the switch for the generic configuration API - PFS-6020: switching it off comes from a pre-configuration too
     * ({@link #isConfigApiSwitchedOff}). INT-1992: so is login.admin.client.enabled - server admin logins
     * over the client protocol, from any address. INT-1993: so are the admin account a server installs at start, the
     * maintenance folder that tells a server ran before, and the switch that lets it run with the default password.
     * INT-1982: so is the switch that lets a server start processes. INT-2048: not the switch of the password hash,
     * it is set cluster-wide.
     */
    private static final Set<String> LOCAL_ONLY_KEYS = Set.of("login.script", "login.script.wait",
        ConfigurationEntry.CONFIG_API_ENABLED.getConfigKey(), "login.admin.client.enabled",
        "plugin.webinterface.username", "plugin.webinterface.password", "plugin.server.maintenancefolderid",
        "security.admin.default_password.allowed", "security.process.start.enabled");

    /**
     * INT-1981: Keys the generic configuration API and the SetConfig cluster message never touch, also with
     * {@link ConfigurationEntry#CONFIG_API_ENABLED}: they pick the database and its driver, load classes or programs,
     * load configuration from elsewhere or put a folder into a directory of the server. The local-only keys as well.
     */
    // INT-1983: create.folder.basedir.only - on a server the boundary of every folder base
    private static final Set<String> FILE_ONLY_KEYS = Set.of("plugins", "plugins.disabled", "config.url",
        "installer.file", "create.folder.basedir.only");
    private static final String[] FILE_ONLY_PREFIXES = {"hibernate.", "database.", "update."};
    /** INT-1981: a key naming a class, driver, program or library to load. Scripts: see {@link #isFileOnly}. */
    private static final String[] FILE_ONLY_PARTS = {"class", "driver", "exec", "command", "program", "binary", "jar",
        "sdk_path", "librar"};

    /** INT-2031: The update URLs of older versions, their defaults on powerfolder.com over plain http */
    private static final ConfigurationEntry[] UPDATE_URL_ENTRIES = {ConfigurationEntry.UPDATE_VERSION_URL,
        ConfigurationEntry.UPDATE_DOWNLOADLINK_INFO_URL, ConfigurationEntry.UPDATE_WINDOWS_EXE_URL};
    private static final String[] OWN_HTTP_UPDATE_PREFIXES = {"http://checkversion.powerfolder.com/",
        "http://download.powerfolder.com/"};

    private ConfigurationLoader() {
    }

    /**
     * INT-2031: Older versions stored the http defaults of the update URLs on powerfolder.com in the config file. Moves
     * exactly these to https; every other http URL stays and the update check refuses it.
     *
     * @return the number of update URLs moved to https.
     */
    public static int upgradeOwnUpdateURLs(Properties config) {
        int n = 0;
        for (ConfigurationEntry entry : UPDATE_URL_ENTRIES) {
            String key = entry.getConfigKey();
            String value = config.getProperty(key);
            if (value == null) {
                continue;
            }
            for (String prefix : OWN_HTTP_UPDATE_PREFIXES) {
                if (value.trim().startsWith(prefix)) {
                    String upgraded = "https://" + value.trim().substring("http://".length());
                    config.setProperty(key, upgraded);
                    LOG.info(key + ": Moved to " + upgraded);
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    /**
     * INT-1829
     *
     * @return true if only the node's own config file may set this key.
     */
    public static boolean isLocalOnly(String key) {
        return key != null && LOCAL_ONLY_KEYS.contains(key.trim());
    }

    /**
     * INT-1981
     *
     * @return true if the generic configuration API and the SetConfig cluster message never read or write this key.
     */
    public static boolean isFileOnly(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.trim().toLowerCase();
        if (isLocalOnly(lower) || FILE_ONLY_KEYS.contains(lower)) {
            return true;
        }
        for (String prefix : FILE_ONLY_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        for (String part : FILE_ONLY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        // f.<id>.dir, f.<id>.commit-dir, folderbase.deleteddir: a folder in the server's own directories writes there
        if (lower.substring(lower.lastIndexOf('.') + 1).endsWith("dir")) {
            return true;
        }
        // login.script, f.<id>.dlscript - but not dist.description
        for (String segment : lower.split("[._]")) {
            if (segment.startsWith("script") || segment.endsWith("script")) {
                return true;
            }
        }
        return false;
    }

    /**
     * PFS-6020: {@link ConfigurationEntry#CONFIG_API_ENABLED} switched off. Unlike the other local-only keys it is
     * taken from a pre-configuration or Cluster.config too - the restrictive value only, so a cloud is locked down
     * centrally. Off like {@link ConfigurationEntry#getValueBoolean}: any value but blank or "true".
     */
    public static boolean isConfigApiSwitchedOff(String key, String value) {
        return key != null && ConfigurationEntry.CONFIG_API_ENABLED.getConfigKey().equals(key.trim())
            && StringUtils.isNotBlank(value) && !"true".equalsIgnoreCase(value.trim());
    }

    /**
     * PFS-6020: takes a switch-off of {@link ConfigurationEntry#CONFIG_API_ENABLED} from {@code preConfig} into
     * {@code targetConfig} - always, also over an own true. Nothing else.
     *
     * @return true if the target changed
     */
    public static boolean mergeConfigApiSwitchOff(Properties preConfig, Properties targetConfig) {
        String key = ConfigurationEntry.CONFIG_API_ENABLED.getConfigKey();
        if (!isConfigApiSwitchedOff(key, preConfig.getProperty(key))
            || isConfigApiSwitchedOff(key, targetConfig.getProperty(key)))
        {
            return false;
        }
        targetConfig.setProperty(key, "false");
        LOG.info(key + ": Switched off by the pre-configuration");
        return true;
    }

    /**
     * INT-1981: Drops the file-only keys from a configuration that does not come from the node's own config file.
     * PFS-6020: config.api.enabled=false stays.
     *
     * @return the number of keys dropped
     */
    public static int removeFileOnly(Properties config) {
        int n = 0;
        for (String key : config.stringPropertyNames()) {
            if (isFileOnly(key) && !isConfigApiSwitchedOff(key, config.getProperty(key))) {
                config.remove(key);
                n++;
            }
        }
        return n;
    }

    /**
     * INT-1981: A server takes a SetConfig from another node only while {@link ConfigurationEntry#CONFIG_API_ENABLED}
     * is on, and never for a {@link #isFileOnly(String) file-only} key. A refused message is logged
     * with sender and key, never with the value.
     *
     * @param from the node that sent the message
     * @return true if the message may be processed.
     */
    public static boolean acceptsFromCluster(Controller controller, ConfigurationLoadRequest clr, String from) {
        if (!clr.isKeyValue()) {
            LOG.warning("Ignored config reload request from " + from + " (" + clr.getConfigURL()
                + "), a server only loads its own config file");
            return false;
        }
        if (!ConfigurationEntry.CONFIG_API_ENABLED.getValueBoolean(controller)) {
            LOG.warning(clr.getKey() + ": Ignored SetConfig from " + from + ", "
                + ConfigurationEntry.CONFIG_API_ENABLED.getConfigKey() + " is off");
            return false;
        }
        if (isFileOnly(clr.getKey())) {
            LOG.warning(clr.getKey() + ": Ignored SetConfig from " + from + ", only the local config file sets it");
            return false;
        }
        return true;
    }

    public static boolean overwriteConfigEntries(Properties p) {
        boolean overWrite = Boolean
            .valueOf(ConfigurationEntry.CONFIG_OVERWRITE_VALUES
                .getDefaultValue());
        String owStr = p.getProperty(ConfigurationEntry.CONFIG_OVERWRITE_VALUES
            .getConfigKey());
        try {
            overWrite = Boolean.parseBoolean(owStr);
        } catch (Exception e) {
            LOG.warning("Unable to parse pre-config overwrite value. Problem value: "
                + owStr + ". Now using: " + overWrite + ". " + e);
        }
        return overWrite;
    }

    private static boolean dropFolderSettings(Properties p) {
        boolean drop = Boolean
            .valueOf(ConfigurationEntry.CONFIG_DROP_FOLDER_SETTINGS
                .getDefaultValue());
        String owStr = p
            .getProperty(ConfigurationEntry.CONFIG_DROP_FOLDER_SETTINGS
                .getConfigKey());
        try {
            drop = Boolean.parseBoolean(owStr);
        } catch (Exception e) {
            LOG.warning("Unable to parse pre-config drop folders settings value. Problem value: "
                + owStr + ". Now using: " + drop + ". " + e);
        }
        return drop;
    }

    /**
     * Processes/Handles a configuration (re-) load request.
     *
     * @param controller
     * @param clr
     */
    public static void processMessage(final Controller controller,
        ConfigurationLoadRequest clr)
    {
        Reject.ifNull(controller, "Controller");
        Reject.ifNull(clr, "Message");
        try {
            LOG.info("Processing message: " + clr);
            if (StringUtils.isBlank(clr.getConfigURL())) {
                // Single Key=value option
                if (clr.isKeyValue() && isLocalOnly(clr.getKey())) {
                    // INT-1981: never the value, it may be a secret
                    LOG.warning(clr.getKey() + ": Refused configuration request, only the local config file sets it");
                } else if (clr.isKeyValue()) {
                    boolean hasValue = controller.getConfig().containsKey(
                        clr.getKey());
                    if (clr.isOverwrite() == null
                        || clr.isOverwrite()
                        || (!hasValue && !clr.isOverwrite()))
                    {
                        if (clr.getValue() == null) {
                            controller.getConfig().remove(clr.getKey());
                        } else {
                            controller.getConfig().put(clr.getKey(),
                                clr.getValue());
                        }
                        // Seems to be valid, store.
                        controller.saveConfig();
                        LOG.info(clr.getKey() + ": Updated configuration by request");
                    }
                }
            } else {
                Properties preConfig = ConfigurationLoader
                    .loadPreConfiguration(clr.getConfigURL());
                if (preConfig != null) {
                    boolean overwrite;
                    if (clr.isOverwrite() != null) {
                        overwrite = clr.isOverwrite();
                    } else {
                        overwrite = overwriteConfigEntries(preConfig);
                    }
                    if (dropFolderSettings(preConfig)) {
                        Set<String> entryIds = FolderSettings
                            .loadEntryIds(controller.getConfig());
                        for (String entryId : entryIds) {
                            FolderSettings.removeEntries(
                                controller.getConfig(), entryId);
                        }
                    }
                    int i = ConfigurationLoader.merge(preConfig,
                        controller.getConfig(), controller.getPreferences(),
                        overwrite);
                    LOG.log(Level.FINE, "Loaded/Merged " + i
                        + " config/prefs entries from: " + clr.getConfigURL());
                    ConfigurationEntry.CONFIG_URL.setValue(controller,
                        clr.getConfigURL());
                    // Seems to be valid, store.
                    controller.saveConfig();
                } else {
                    LOG.log(Level.WARNING,
                        "Unable to load config from " + clr.getConfigURL());
                }
            }
            if (clr.isRestartRequired() && controller.isStarted()) {
                // PFC-2827:
                controller.schedule(() -> {
                    controller.shutdownAndRequestRestart();
                } , 10000L);
            }
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "Unable to reload configuration: " + clr
                + ". " + e, e);
        }
    }

    /**
     * #2467: Set server URL via command line option in installer
     *
     * @param controller
     * @return
     */
    public static boolean loadAndMergeFromInstaller(Controller controller) {
        Path initFile = null;
        String windir = System.getenv("WINDIR");
        if (StringUtils.isNotBlank(windir)) {
            Path tempDir = Paths.get(windir).resolve("TEMP");
            initFile = tempDir.resolve(INITIAL_STARTUP_CONFIG_FILENAME);
        }
        if (initFile == null || Files.notExists(initFile)) {
            String tempStr = System.getProperty("java.io.tmpdir");
            initFile = Paths.get(tempStr).resolve(
                INITIAL_STARTUP_CONFIG_FILENAME);
            if (Files.notExists(initFile)) {
                return false;
            }
        }
        String url = "";
        boolean delete = false;
        try (InputStream in = Files.newInputStream(initFile)) {
            Properties props = new Properties();
            props.load(in);

            url = props.getProperty(ConfigurationEntry.CONFIG_URL
                    .getConfigKey());
            if (StringUtils.isBlank(url)) {
                String fn = props
                        .getProperty(ConfigurationEntry.INSTALLER_FILENAME
                                .getConfigKey());
                if (StringUtils.isNotBlank(fn)) {
                    url = PathUtils.decodeURLFromFilename(fn);
                }
            }
            if (StringUtils.isBlank(url)) {
                return false;
            }
            Properties preConfig = loadPreConfiguration(url);
            if (preConfig == null) {
                return false;
            }
            int i = merge(preConfig, controller);
            LOG.info("Startup " + i + " with server " + url);
            if (i > 0) {
                ConfigurationEntry.CONFIG_URL.setValue(controller, url);
                controller.saveConfig();
            }
            delete = true;
            return true;
        } catch (AccessDeniedException e) {
            LOG.fine("Access denied to read configuration " + initFile + " / "
                    + url + ". " + e);
        } catch (Exception e) {
            LOG.warning("Unable to read configuration " + initFile + " / "
                + url + ". " + e);
        } finally {
            if (delete) {
                try {
                    Files.delete(initFile);
                } catch (IOException ioe) {
                    LOG.fine("Unable to deleted file " + initFile + ". " + ioe);
                }
            }
        }

        return false;
    }

    /**
     * #2179 Loads the the config URL from the command line interface and merges
     * it with the controllers config.
     *
     * @param controller
     * @return if a config was successfully loaded
     */
    public static boolean loadAndMergeCLI(Controller controller) {
        CommandLine cli = controller.getCommandLine();
        if (cli == null) {
            return false;
        }
        String configName = cli.getOptionValue("c");
        if (StringUtils.isNotBlank(configName)
            && (configName.startsWith("http:") || configName
                .startsWith("https:")))
        {
            return loadAndMergeURL(controller, configName);
        }
        return false;
    }

    /**
     * #2179 Loads the the config from the server and merges it with the
     * controllers config.
     *
     * @param controller
     * @return if a config was successfully loaded
     */
    public static boolean loadAndMergeConfigURL(Controller controller) {
        return loadAndMergeURL(controller, ConfigurationEntry.CONFIG_URL.getValue(controller));
    }

    /**
     * #2179 Loads the the config from the URL and merges it with the
     * controllers config.
     *
     * @param controller
     * @return if a config was successfully loaded
     */
    public static boolean loadAndMergeURL(Controller controller,
        String configURL)
    {
        Reject.ifNull(controller, "Controller is null");
        if (StringUtils.isBlank(configURL)) {
            return false;
        }
        String un = controller.getCLIUsername();
        char[] pw = Util.toCharArray(controller.getCLIPassword());
        try {
            Properties serverConfig = loadPreConfiguration(configURL, un, pw);
            boolean overWrite = overwriteConfigEntries(serverConfig);
            if (dropFolderSettings(serverConfig)) {
                Set<String> entryIds = FolderSettings.loadEntryIds(controller
                    .getConfig());
                for (String entryId : entryIds) {
                    FolderSettings.removeEntries(controller.getConfig(),
                        entryId);
                }
            }
            int i = merge(serverConfig, controller.getConfig(),
                controller.getPreferences(), overWrite);

            LOG.info("Loaded " + i + " config entries (overwrite? "
                + overWrite + ") from: " + configURL);

            if (i > 0) {
                controller.saveConfig();
            }
            return true;
        } catch (Exception e) {
            LOG.warning("Unable to load config from server: " + configURL
                + ". " + e);
            return false;
        }
    }

    /**
     * PFC-3470 Loads the the config macs plist
     *
     * @param controller
     * @return if a plist was successfully loaded
     */
    public static boolean loadAndMergePList(Controller controller) {
        Reject.ifNull(controller, "Controller is null");
        if (!OSUtil.isMacOS()) {
            return false;
        }

        try {
            String binaryName;
            if (controller.getDistribution() != null) {
                binaryName = controller.getDistribution().getBinaryName();
            } else {
                binaryName = ConfigurationEntry.DIST_BINARY_NAME.getValue(controller);
            }
            Properties plistProperties = loadMacOSPlist(binaryName);
            boolean overWrite = overwriteConfigEntries(plistProperties);
            if (dropFolderSettings(plistProperties)) {
                Set<String> entryIds = FolderSettings.loadEntryIds(controller.getConfig());
                for (String entryId : entryIds) {
                    FolderSettings.removeEntries(controller.getConfig(), entryId);
                }
            }
            int i = merge(plistProperties, controller.getConfig(), controller.getPreferences(), overWrite);

            LOG.info("Loaded " + i + " config entries (overwrite? " + overWrite + ") from mac plist");

            if (i > 0) {
                controller.saveConfig();
            }
            return true;
        } catch (Exception e) {
            LOG.warning("Unable to load config from mac plist. " + e);
            return false;
        }
    }

    /**
     * Loads a pre-configuration from a server. Automatically adds HTTP:// and
     * url suffix.
     *
     * @param server
     * @return the loaded config.
     * @throws IOException
     */
    public static Properties loadPreConfiguration(String server)
        throws IOException
    {
        return loadPreConfiguration(server, null, null);
    }

    /**
     * Loads a pre-configuration from a server. Automatically adds HTTP:// and
     * url suffix.
     *
     * @param server
     * @return the loaded config.
     * @throws IOException
     */
    public static Properties loadPreConfiguration(String server, String un,
        char[] pw) throws IOException
    {
        Reject.ifBlank(server, "Server URL is blank");
        String finalURL = Util.removeLastSlashFromURI(server.replace(
            "download_client", ""));
        if (!finalURL.startsWith("http")) {
            finalURL = "http://" + finalURL;
        }
        if (!finalURL.endsWith(".config")
            && !finalURL.contains(DEFAULT_PROPERTIES_URI))
        {
            finalURL += DEFAULT_PROPERTIES_URI;
        }
        return loadPreConfiguration(new URL(finalURL.replace(" ", "%20")), un, pw);
    }

    /**
     * Loads a pre-configuration from the URL
     *
     * @param from
     *            the URL to load from
     * @return the loaded properties WITHOUT those in config.
     * @throws IOException
     */
    private static Properties loadPreConfiguration(URL from, String un,
        char[] pw) throws IOException
    {
        Reject.ifNull(from, "URL is null");
        URLConnection con = from.openConnection();
        if (StringUtils.isNotBlank(un)) {
            String s = un + ":" + Util.toString(pw);
            LoginUtil.clear(pw);
            String base64 = "Basic " + Base64.encodeBytes(s.getBytes("UTF-8"));
            con.setRequestProperty("Authorization", base64);
        }
        con.setConnectTimeout(1000 * URL_CONNECT_TIMEOUT_SECONDS);
        con.setReadTimeout(1000 * URL_CONNECT_TIMEOUT_SECONDS);
        con.connect();
        InputStream in = con.getInputStream();
        try {
            return loadPreConfiguration(in);
        } finally {
            try {
                in.close();
            } catch (Exception e) {
            }
        }
    }

    /**
     * Loads the pre configuration from file from the classpath.
     *
     * @param filename
     *            the filename to load
     * @return the loaded properties
     * @throws IOException
     */
    public static Properties loadPreConfigFromClasspath(String filename)
        throws IOException
    {
        InputStream in = Thread.currentThread().getContextClassLoader()
            .getResourceAsStream(filename);
        if (in == null) {
            throw new FileNotFoundException("File '" + filename
                + "' not found in classpath");
        }
        try {
            return loadPreConfiguration(in);
        } finally {
            try {
                in.close();
            } catch (Exception e) {
            }
        }
    }

    public static int merge(Properties preConfig, Controller controller) {
        boolean overWrite = overwriteConfigEntries(preConfig);
        if (dropFolderSettings(preConfig)) {
            Set<String> entryIds = FolderSettings.loadEntryIds(controller
                .getConfig());
            for (String entryId : entryIds) {
                FolderSettings.removeEntries(controller.getConfig(), entryId);
            }
        }
        return merge(preConfig, controller.getConfig(),
            controller.getPreferences(), overWrite);
    }

    /**
     * Convenient method to combine
     * {@link #mergeConfigs(Properties, Properties, boolean)} and
     * {@link #mergePreferences(Properties, Preferences, boolean)}
     *
     * @param preConfig
     *            the pre config
     * @param targetConfig
     *            the config file to set the pre-configuration values into.
     * @param targetPreferences
     *            the preferences to set the pre-configuration values into.
     * @param overwrite
     *            if existing key/value pairs will be overwritten by pairs of
     *            pre config.
     * @return the sum of merged entries.
     */
    public static int merge(Properties preConfig, Properties targetConfig,
        Preferences targetPreferences, boolean overwrite)
    {
        return mergeConfigs(preConfig, targetConfig, overwrite)
            + mergePreferences(preConfig, targetPreferences, overwrite);
    }

    /**
     * Merges the give pre configuration properties into the target config
     * properties. It can be choosen if existing keys in the target properties
     * should be replaced or not.
     *
     * @param preConfig
     *            the pre config
     * @param targetConfig
     *            the config file to set the pre-configuration values into.
     * @param overwrite
     *            if existing key/value pairs will be overwritten by pairs of
     *            pre config.
     * @return the number of merged entries.
     */
    public static int mergeConfigs(Properties preConfig,
        Properties targetConfig, boolean overwrite)
    {
        Reject.ifNull(preConfig, "PreConfig is null");
        Reject.ifNull(targetConfig, "TargetConfig is null");
        int n = 0;
        for (Object obj : preConfig.keySet()) {
            String key = (String) obj;
            String value = preConfig.getProperty(key);

            // PFC-2747 / PFS-1574
            if (key.endsWith(SUFFIX_OVERWRITE)) {
                continue;
            }
            // PFS-6020: switching the config API off always wins, also over the own config file and without .overwrite
            if (isConfigApiSwitchedOff(key, value)) {
                if (mergeConfigApiSwitchOff(preConfig, targetConfig)) {
                    n++;
                }
                continue;
            }
            // INT-1829
            if (isLocalOnly(key)) {
                if (!value.equals(targetConfig.getProperty(key))) {
                    // INT-1993: never a secret, e.g. the admin password
                    LOG.warning(key + ": Not taken from the pre-configuration, only the local config file sets it."
                        + (Debug.isSecretKey(key) ? "" : " Refused value: " + value));
                }
                continue;
            }
            boolean overwriteThis = overwrite;
            try {
                String owStr = preConfig.getProperty(key + SUFFIX_OVERWRITE);
                if (StringUtils.isNotBlank(owStr)) {
                    overwriteThis = Boolean.valueOf(owStr);
                }
            } catch (RuntimeException e) {
                LOG.warning("Unable to parse entry '" + key + ".overwrite': " + e);
            }

            if (!targetConfig.containsKey(key) || overwriteThis) {
                Object oldValue = targetConfig.setProperty(key, value);
                if (!key.startsWith(PREFERENCES_PREFIX)
                    && !value.equals(oldValue))
                {
                    n++;
                }
                LOG.finer("Preconfigured " + key + "=" + value);
            }
        }
        if (n > 0) {
            LOG.fine(n + " default configurations set");
        } else {
            LOG.finer("No additional default configurations set");
        }
        return n;
    }

    /**
     * PUBLIC because of tests. DO NOT USE. Use
     * {@link #merge(Properties, Properties, Preferences, boolean)} instead.
     * <p>
     * Merges the give pre configuration properties into the target preferences.
     * It can be choosen if existing keys in the target preferences should be
     * replaced or not. Will only set those values from preConfig where the key
     * begins with "pref." and cut it off. "pref.xxx=true" will be set to
     * "xxx=true" in preferences.
     *
     * @param preConfig
     *            the pre config
     * @param targetPreferences
     *            the preferences to set the pre-configuration values into.
     * @param overwrite
     *            if existing key/value pairs will be overwritten by pairs of
     *            pre config.
     * @return the number of merged entries.
     */
    public static int mergePreferences(Properties preConfig,
        Preferences targetPreferences, boolean overwrite)
    {
        Reject.ifNull(preConfig, "PreConfig is null");
        Reject.ifNull(targetPreferences, "TargetPreferences is null");
        int n = 0;
        for (Object obj : preConfig.keySet()) {
            String key = (String) obj;
            String value = preConfig.getProperty(key);
            if (!key.startsWith(PREFERENCES_PREFIX)) {
                continue;
            } else if (key.endsWith(SUFFIX_OVERWRITE)) {
                // PFC-2747 / PFS-1574
                continue;
            } else {
                key = key.substring(PREFERENCES_PREFIX.length(), key.length());
            }
            boolean entryMissing = "-XXWEIRED-DEFAULT-VALUE"
                .equals(targetPreferences.get(key, "-XXWEIRED-DEFAULT-VALUE"));

            boolean overwriteThis = overwrite;
            // PFC-2747 / PFS-1574
            try {
                String owStr = preConfig.getProperty(key + SUFFIX_OVERWRITE);
                if (StringUtils.isNotBlank(owStr)) {
                    overwriteThis = Boolean.valueOf(owStr);
                }
            } catch (RuntimeException e) {
                LOG.warning("Unable to parse entry '" + key + ".overwrite': " + e);
            }

            if (entryMissing || overwriteThis) {
                targetPreferences.put(key, value);
                n++;
                LOG.finer("Preconfigured " + key + "=" + value);
            }
        }
        if (n > 0) {
            LOG.fine(n + " default preferences set");
        } else {
            LOG.finer("No additional default preferences set");
        }
        return n;
    }

    /**
     * Loads a configuration file from the given input stream.
     *
     * @param in
     *            the input stream to read the pre-config from
     * @return the loaded properties.
     * @throws IOException
     */
    private static Properties loadPreConfiguration(InputStream in)
        throws IOException
    {
        Reject.ifNull(in,
            "Unable to load Preconfiguration. Input stream is null");
        Properties preConfig = new Properties();
        preConfig.load(in);
        return preConfig;
    }

    private static final int DEFAULTS_TIMEOUT_SECONDS = 10;

    /**
     * Uses 'defaults export' to read the effective preference domain,
     * which includes MDM / Managed Preferences via CFPreferences.
     */
    private static Properties loadMacOSPlist(String binaryName) throws Exception {
        Reject.ifBlank(binaryName, "Domain is blank");
        String domain = "de.dal33t.powerfolder." + binaryName;
        Properties props = loadDefaultsDomain(domain);
        LOG.info("Loaded " + props.size() + " entries from defaults domain: " + domain);
        return props;
    }

    /**
     * Executes 'defaults export domain -' and parses the XML plist output.
     * Returns empty properties if the domain does not exist.
     */
    private static Properties loadDefaultsDomain(String domain) throws Exception {
        Properties props = new Properties();
        ProcessBuilder pb = new ProcessBuilder("/usr/bin/defaults", "export", domain, "-");
        pb.redirectErrorStream(false);

        Process process = pb.start();
        try {
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();

            Thread stdoutReader = new Thread(() -> {
                try (InputStream is = process.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        stdout.write(buf, 0, n);
                    }
                } catch (IOException e) {
                    LOG.log(Level.FINE, "Error reading defaults stdout", e);
                }
            });
            Thread stderrReader = new Thread(() -> {
                try (InputStream is = process.getErrorStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        stderr.write(buf, 0, n);
                    }
                } catch (IOException e) {
                    LOG.log(Level.FINE, "Error reading defaults stderr", e);
                }
            });

            stdoutReader.start();
            stderrReader.start();

            boolean exited = process.waitFor(DEFAULTS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!exited) {
                process.destroyForcibly();
                throw new IOException("defaults command timed out for domain: " + domain);
            }

            stdoutReader.join(2000);
            stderrReader.join(2000);

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String errMsg = stderr.toString("UTF-8").trim();
                if (errMsg.contains("does not exist")) {
                    LOG.fine("Defaults domain not found: " + domain);
                    return props;
                }
                throw new IOException("defaults export failed (exit " + exitCode + ") for domain "
                    + domain + ": " + errMsg);
            }

            byte[] plistData = stdout.toByteArray();
            if (plistData.length == 0) {
                LOG.fine("Empty output from defaults for domain: " + domain);
                return props;
            }

            NSDictionary rootDict = (NSDictionary) PropertyListParser.parse(plistData);
            for (String key : rootDict.allKeys()) {
                String value = rootDict.objectForKey(key).toString();
                props.setProperty(key, value);
                LOG.finer("Plist key=" + key + ", value=" + value);
            }
        } finally {
            process.destroyForcibly();
        }

        return props;
    }


}
