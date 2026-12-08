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
package de.dal33t.powerfolder.util.os.Win32;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.util.StreamUtils;
import de.dal33t.powerfolder.util.StringUtils;
import de.dal33t.powerfolder.util.Translation;
import de.dal33t.powerfolder.util.logging.Loggable;
import de.dal33t.powerfolder.util.os.OSUtil;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map.Entry;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.prefs.Preferences;

import static de.dal33t.powerfolder.util.StringUtils.isBlank;
import static de.dal33t.powerfolder.util.StringUtils.isNotBlank;

/**
 * Utilities for windows. http://vbnet.mvps.org/index.html?code/browse/csidl.htm
 *
 * @author <A HREF="mailto:bytekeeper@powerfolder.com">Dennis Waldherr</A>
 * @version $Revision$
 */
public class WinUtils extends Loggable {
    private static final Logger LOG = Logger
        .getLogger(WinUtils.class.getName());

    private static final String REGQUERY_UTIL = "reg query ";
    private static final String REGSTR_TOKEN = "REG_SZ";
    private static final String DESKTOP_FOLDER_CMD = REGQUERY_UTIL
        + "\"HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\"
        + "Explorer\\Shell Folders\" /v DESKTOP";
    private static final String MSI_MARKER_FILE = "MSI_INSTALLATION.txt";

    /**
     * The file system directory that contains the programs that appear in the
     * Startup folder for all users. A typical path is C:\Documents and
     * Settings\All Users\Start Menu\Programs\Startup. Valid only for Windows NT
     * systems.
     */
    public static final int CSIDL_COMMON_STARTUP = 0x0018;

    /**
     * The file system directory that corresponds to the user's Startup program
     * group. The system starts these programs whenever any user logs onto
     * Windows NT or starts Windows 95. A typical path is C:\Documents and
     * Settings\\username\\Start Menu\\Programs\\Startup.
     */
    public static final int CSIDL_STARTUP = 0x0007;

    public static final int CSIDL_DESKTOP = 0x0000;

    // Eigene Dokumente / My Documents
    public static final int CSIDL_PERSONAL = 0x0005;

    // Favoriten / Favorites
    public static final int CSIDL_FAVORITES = 0x0006;

    // Start Menu / Start Menu (personal)
    public static final int CSIDL_START_MENU = 0x000B;

    // Meine Musik / My Music
    public static final int CSIDL_MYMUSIC = 0x000d;

    // Meine Videos / My Videaos
    public static final int CSIDL_MYVIDEO = 0x000e;

    // Meine Bilder / My Pictures
    public static final int CSIDL_MYPICTURES = 0x0027;

    // e.g. C:\Windows
    public static final int CSIDL_WINDOWS = 0x0024;

    // Application Data of current user. Roaming and Local
    public static final int CSIDL_APP_DATA = 0x001A;
    public static final int CSIDL_LOCAL_APP_DATA = 0x001C;

    // Application Data of ALL USERs.
    public static final int CSIDL_COMMON_APP_DATA = 0x0023;

    /*
     * Other CSLIDs:
     * http://vbnet.mvps.org/index.html?code/browse/csidlversions.htm
     */

    /**
     * PFI-86: the installer writes the autostart choice of an installation (autostart=true|false) into this file in the
     * installation folder. Readable by every user, never deleted by the client; the uninstaller removes it.
     */
    public static final String INSTALLER_AUTOSTART_FILE = "installer_autostart.properties";
    /** PFI-86: the key of the autostart choice in {@link #INSTALLER_AUTOSTART_FILE} */
    static final String INSTALLER_AUTOSTART = "autostart";
    /** PFI-86: the installation (time of its autostart file) whose autostart choice this user already got */
    static final String PREF_INSTALLER_AUTOSTART_DONE = "installer.autostart.done";
    /** PFI-86: the user switched the startup item off */
    static final String PREF_STARTUP_SWITCHED_OFF = "startup.switched.off";

    private static WinUtils instance;
    private static boolean error = false;

    /**
     * PFI-86: The autostart choice of an installation.
     *
     * @param enabled   true if the client should start when the user logs on.
     * @param installed when the installer wrote its autostart file; tells installations apart.
     */
    public record InstallerAutostart(boolean enabled, long installed) {
    }

    private WinUtils() {
    }

    /**
     * @return true if this platform supports the winutils helpers.
     */
    public static boolean isSupported() {
        return getInstance() != null;
    }

    /**
     * @return the instance or NULL if not supported on this platform.
     */
    public static synchronized WinUtils getInstance() {
        if (!OSUtil.isWindowsSystem()) {
            return null;
        }
        if (instance == null && !error) {
            if (OSUtil.loadLibrary(WinUtils.class, "desktoputils")) {
                instance = new WinUtils();
                instance.init();
            } else {
                error = true;
            }
        }
        return instance;
    }

    /**
     * Retrieve a path from Windows.
     *
     * @param id
     *            the path-id to retrieve
     * @param defaultPath
     *            if true, returns the default path location instead of the
     *            current
     * @return
     */
    public native String getSystemFolderPath(int id, boolean defaultPath);

    public native void createLink(ShellLink link, String lnkTarget)
        throws IOException;

    private native void init();

    /**
     * Create a 'PowerFolders' link in Links, pointing to the PowerFolder base
     * dir.
     *
     * @param setup
     * @param controller
     * @throws IOException
     */
    public void setPFLinks(boolean setup, Controller controller)
        throws IOException
    {
        String userHome = System.getProperty("user.home");
        Path linksDir = Paths.get(userHome, "Links");
        if (Files.notExists(linksDir)) {
            logWarning("Could not locate the Links directory in " + userHome);
            return;
        }
        Path baseDir = controller.getFolderRepository()
            .getFoldersBasedir();
        Path shortCut = linksDir.resolve(baseDir.getFileName().toString()
            + Constants.LINK_EXTENSION);
        if (setup) {
            ShellLink link = new ShellLink(null, baseDir.getFileName().toString(),
                baseDir.toAbsolutePath().toString(), null);
            createLink(link, shortCut.toAbsolutePath().toString());
        } else {
            try {
                Files.deleteIfExists(shortCut);
            } catch (IOException ioe) {
                LOG.warning("Unable to delete shortcut " + shortCut.toString()
                    + ". " + ioe);
            }
        }
    }

    public static void removePFLinks(String shortcutName) {
        if (!OSUtil.isWindowsSystem()) {
            return;
        }
        Path linksDir = Paths.get(System.getProperty("user.home"), "Links");
        if (Files.notExists(linksDir)) {
            return;
        }
        Path shortCut = linksDir.resolve(shortcutName
            + Constants.LINK_EXTENSION);
        try {
            Files.delete(shortCut);
        } catch (IOException ioe) {
            LOG.warning("Unable to delete shortcut " + shortcutName + ". "
                + ioe);
        }
    }

    public static boolean isPFLinks(String shortcutName) {
        if (!OSUtil.isWindowsSystem()) {
            return false;
        }
        Path linksDir = Paths.get(System.getProperty("user.home"), "Links");
        if (Files.notExists(linksDir)) {
            return false;
        }
        Path shortCut = linksDir.resolve(shortcutName
            + Constants.LINK_EXTENSION);

        return Files.exists(shortCut);
    }

    /**
     * PFI-86: Records the choice in the preference {@link #PREF_STARTUP_SWITCHED_OFF} once the link operation succeeded.
     *
     * @param setup
     *            @code True to set the start up item, @code false to remove it.
     * @param controller
     * @throws UnsupportedOperationException
     *             If requesting the status of a start up item is not supported
     *             on the platform, or the executable ".app" could not be
     *             located.
     * @throws IOException
     *             If setting the start up item did fail.
     */
    public void setPFStartup(boolean setup, Controller controller)
        throws IOException, UnsupportedOperationException
    {
        Path programFiles = getProgramInstallationPath(controller);
        Path pfile = null;
        if (programFiles != null) {
            pfile = programFiles.resolve(controller.getDistribution().getBinaryName() + ".exe");
        }
        if (pfile == null || Files.notExists(pfile)) {
            pfile = Paths.get(controller.getDistribution().getBinaryName()
                + ".exe").toAbsolutePath();
            if (Files.notExists(pfile)) {
                String message = Translation.get(
                    "exception.startup_item.executable_not_found.text", controller
                        .getDistribution().getBinaryName(), pfile.getFileName()
                        .toString());
                logWarning(message);
                throw new UnsupportedOperationException(message);
            }
        }
        logFiner("Found " + pfile.toAbsolutePath());
        String shortCutname = controller.getDistribution().getName() + Constants.LINK_EXTENSION;
        Path pflnk = getStartupFolder().resolve(shortCutname);
        if (setup) {
            ShellLink sl = new ShellLink("--minimized",
                Translation.get("winutils.shortcut.description"),
                pfile.toAbsolutePath().toString(), pfile.getParent().toString());
            logInfo("Creating startup link: " + pflnk.toAbsolutePath());
            createStartupLink(sl, pflnk);
        } else {
            logInfo("Deleting startup link.");
            try {
                Files.deleteIfExists(pflnk);
                // PFC-2164: Fallback. Also delete binary name links
                shortCutname = controller.getDistribution().getBinaryName()
                    + Constants.LINK_EXTENSION;
                pflnk = getStartupFolder().resolve(shortCutname);
                Files.deleteIfExists(pflnk);
            } catch (IOException ioe) {
                logInfo("Could not delete file " + pflnk.toAbsolutePath() + ". " + ioe);
                return;
            }
        }
        // PFI-86: an update never sets the startup item up again once the user switched it off
        controller.getPreferences().putBoolean(PREF_STARTUP_SWITCHED_OFF, !setup);
    }

    /** @return the Startup folder of the current user. Not native, so tests can replace it. */
    Path getStartupFolder() {
        return Paths.get(getSystemFolderPath(CSIDL_STARTUP, false));
    }

    /** Creates the startup link. Not native, so tests can replace it. */
    void createStartupLink(ShellLink link, Path lnk) throws IOException {
        createLink(link, lnk.toAbsolutePath().toString());
    }

    /**
     * PFI-86: Reads the autostart choice of the installation from its {@link #INSTALLER_AUTOSTART_FILE}.
     *
     * @return the choice or null without the file, without a valid choice in it (older installer, MSI) or unreadable.
     */
    static InstallerAutostart readInstallerAutostart(Path autostartFile) {
        if (autostartFile == null || Files.notExists(autostartFile)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(autostartFile)) {
            Properties props = new Properties();
            props.load(in);
            String value = props.getProperty(INSTALLER_AUTOSTART, "").trim();
            if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
                return null;
            }
            long installed = Files.getLastModifiedTime(autostartFile).toMillis();
            return new InstallerAutostart(Boolean.parseBoolean(value), installed);
        } catch (IOException | IllegalArgumentException e) {
            LOG.fine(autostartFile + ": Unable to read the autostart choice. " + e);
            return null;
        }
    }

    /**
     * PFI-86: The installer runs elevated, maybe as another account, so the client sets up the startup item of its own
     * user. Once per installation, only if there is none yet and the user never switched it off. An installation
     * without autostart leaves an existing startup item alone.
     *
     * @return true if the startup item should be set up now.
     */
    static boolean isStartupToSetUp(InstallerAutostart choice, boolean hasStartup, Preferences prefs) {
        if (choice == null || prefs.getLong(PREF_INSTALLER_AUTOSTART_DONE, 0L) == choice.installed()) {
            return false;
        }
        return choice.enabled() && !hasStartup && !prefs.getBoolean(PREF_STARTUP_SWITCHED_OFF, false);
    }

    /**
     * PFI-86: Sets up the startup item of this user as the installation chose in its {@link #INSTALLER_AUTOSTART_FILE}.
     * The file stays, so every Windows user of this computer gets the choice once per installation, and a failed
     * attempt is tried again on the next start.
     */
    public void applyInstallerAutostart(Controller controller) {
        Path installDir = getProgramInstallationPath(controller);
        if (installDir != null) {
            applyInstallerAutostart(readInstallerAutostart(installDir.resolve(INSTALLER_AUTOSTART_FILE)), controller);
        }
    }

    void applyInstallerAutostart(InstallerAutostart choice, Controller controller) {
        if (choice == null) {
            return;
        }
        Preferences prefs = controller.getPreferences();
        if (isStartupToSetUp(choice, hasPFStartup(controller), prefs)) {
            try {
                setPFStartup(true, controller);
            } catch (IOException | UnsupportedOperationException e) {
                // Tried again on the next start
                logWarning("Startup item: Unable to set it up after the installation. " + e);
                return;
            }
        }
        prefs.putLong(PREF_INSTALLER_AUTOSTART_DONE, choice.installed());
    }

    /**
     * @param controller
     * @return @code True if the start up item is set, @code false otherwise.
     */
    public boolean hasPFStartup(Controller controller) {
        String shortCutname = controller.getDistribution().getName() + Constants.LINK_EXTENSION;
        Path pflnk = getStartupFolder().resolve(shortCutname);
        String shortCutname2 = controller.getDistribution().getBinaryName() + Constants.LINK_EXTENSION;
        Path pflnk2 = getStartupFolder().resolve(shortCutname2);
        return Files.exists(pflnk) || Files.exists(pflnk2);
    }

    /**
     * It returns the default location where the PowerFolder installer installs
     * the program.
     *
     * @return the path on a Windows installation or null if unable to resolve.
     */
    public static Path getProgramInstallationPath(Controller controller) {
        String programFiles = System.getenv("PROGRAMFILES");
        if (isBlank(programFiles)) {
            LOG.warning("Unable find installation path. Program files directory not found");
            return null;
        }
        if (controller != null) {
            String distCompany = ConfigurationEntry.DIST_COMPANY.getValue(controller);
            String distBinaryName = ConfigurationEntry.DIST_BINARY_NAME.getValue(controller);
            if (isNotBlank(distCompany) && isNotBlank(distBinaryName)) {
                Path f = Paths.get(programFiles + "/" + distCompany + "/" + distBinaryName);
                if (Files.exists(f)) {
                    return f;
                }
            }
        }

        Path f = Paths.get(programFiles + "/PowerFolder.com/PowerFolder");
        if (Files.exists(f)) {
            return f;
        }

        f = Paths.get(programFiles + " (x86)/PowerFolder.com/PowerFolder");
        if (Files.exists(f)) {
            return f;
        }
        // Try harder
        try {
            f = Paths.get("").toRealPath();
            if (Files.exists(f)) {
                return f;
            }
        } catch (IOException e) {
        }
        LOG.warning("Unable find installation path. Program files directory not found");
        return null;
    }

    /**
     * @return the APPDATA directory for placing application data (Current
     *         user).
     */
    public static String getAppDataCurrentUser() {
        String appDataname = System.getenv("APPDATA");
        if (isBlank(appDataname) && WinUtils.getInstance() != null)
        {
            appDataname = WinUtils.getInstance().getSystemFolderPath(
                WinUtils.CSIDL_APP_DATA, false);
        }
        if (isBlank(appDataname) && OSUtil.isWindowsSystem()) {
            LOG.severe("Unable to find APPDATA (current user) directory");
        }
        return appDataname;
    }

    /**
     * @return the APPDATA directory for placing application data (All users).
     */
    public static String getAppDataAllUsers() {
        // "Normal" way. Get it from Windows DLLs directly
        if (WinUtils.getInstance() != null) {
            return WinUtils.getInstance().getSystemFolderPath(
                WinUtils.CSIDL_COMMON_APP_DATA, false);
        }

        // Windows Vista and Windows 7
        if (StringUtils.isNotBlank(System.getenv("ProgramData"))) {
            // Source:
            // http://en.wikipedia.org/wiki/Environment_variable#Default_Values_on_Microsoft_Windows
            String appDataAllUsers = System.getenv("ProgramData");
            Path dir = Paths.get(appDataAllUsers);
            if (Files.exists(dir)) {
                LOG.fine("Retrieved APPDATA (all users) via ENV(ProgramData): "
                    + appDataAllUsers);
                return appDataAllUsers;
            }
        }

        // Windows XP
        if (StringUtils.isNotBlank(System.getenv("USERPROFILE"))
            && StringUtils.isNotBlank(System.getenv("APPDATA"))
            && StringUtils.isNotBlank(System.getenv("ALLUSERSPROFILE")))
        {
            // Source:
            // http://stackoverflow.com/questions/2517940/windows-application-data-directory
            /*
             * Tested on WinXP 32 bit: APPDATA=C:\Dokumente und
             * Einstellungen\Administrator\Anwendungsdaten
             * USERPROFILE=C:\Dokumente und Einstellungen\Administrator
             * ALLUSERSPROFILE=C:\Dokumente und Einstellungen\All Users
             */
            String userProfile = System.getenv("USERPROFILE");
            String appData = System.getenv("APPDATA");
            String allUsersProfile = System.getenv("ALLUSERSPROFILE");
            String temp = appData.replace(userProfile, "");
            String appDataAllUsers = allUsersProfile + temp;
            Path dir = Paths.get(appDataAllUsers);
            if (Files.exists(dir)) {
                LOG.warning("Retrieved APPDATA (all users) via ENV(USERPROFILE/APPDATA/ALLUSERSPROFILE): "
                    + appDataAllUsers);
                return appDataAllUsers;
            }
        }

        // Fail!
        LOG.severe("Unable to find APPDATA (all users) directory");
        LOG.warning("Dump of environment variables: ");
        for (Entry<String, String> entry : System.getenv().entrySet()) {
            LOG.warning(" " + entry.getKey() + "=" + entry.getValue());
        }
        return null;
    }

    private static final String TASKLIST = "tasklist";
    private static final String KILL = "taskkill /IM ";

    public static boolean isProcessRunging(String serviceName) throws Exception
    {
        Process p = Runtime.getRuntime().exec(TASKLIST);
        BufferedReader reader = new BufferedReader(new InputStreamReader(
            p.getInputStream()));
        String line;
        while ((line = reader.readLine()) != null) {

            System.out.println(line);
            if (line.contains(serviceName)) {
                return true;
            }
        }
        return false;
    }

    public static void killProcess(String serviceName) throws Exception {
        Runtime.getRuntime().exec(KILL + serviceName);
    }

    public static boolean isMSI(Controller controller) {
        return Files.exists(getProgramInstallationPath(controller).resolve(MSI_MARKER_FILE));
    }

    /**
     * Mount given WebDAV url
     *
     * @param serverClient Instance of our {@link ServerClient}
     * @param webDAVURL    WebDAV url to use
     *
     * @return Either Y on success; otherwise N with error messages
     */
    public static String mountWebDAV(ServerClient serverClient, String webDAVURL)
    {
        return mountWebDAV(serverClient, (char) 0, webDAVURL);
    }
    /**
     * Mount given WebDAV url
     *
     * @param serverClient Instance of our {@link ServerClient}
     * @param webDAVURL    WebDAV url to use
     *
     * @return Either Y on success; otherwise N with error messages
     */
    public static String mountWebDAV(ServerClient serverClient,
        char prefDriveChar, String webDAVURL)
    {
        try {
            String password = (serverClient.isTokenLogin() ? serverClient.getWebDAVToken() :
                    serverClient.getPasswordClearText());

            String username;
            Account account = serverClient.getAccount();
            if (account.isValid()) {
                username = account.getUsername();
            } else {
                username = serverClient.getUsername();
            }
            String prefDriveLetter;
            if (prefDriveChar == 0) {
                prefDriveLetter = "*";
            } else {
                prefDriveLetter = prefDriveChar + ":";
            }

            String cmd = "net use " + prefDriveLetter + " \"" + webDAVURL + "\" /User:"
                    + username + " \""
                    + password + "\" /persistent:yes";

            Process process = Runtime.getRuntime().exec(cmd);
            byte[] out = StreamUtils
                    .readIntoByteArray(process.getInputStream());
            String output = new String(out);
            byte[] err = StreamUtils
                    .readIntoByteArray(process.getErrorStream());
            String error = new String(err);
            if (StringUtils.isEmpty(error)) {
                if (!StringUtils.isEmpty(output)) {
                    // Looks like the link succeeded :-)
                    return 'Y' + output;
                }
            } else {
                // Looks like the link failed :-(
                return 'N' + error;
            }
        } catch (Exception e) {
            // Looks like the link failed, badly :-(
            return 'N' + e.getMessage();
        }
        // Huh?
        return null;
    }

    public static boolean isWebDAVAlreadyMapped(ServerClient serverClient, char prefDriveLetter) {
        Path drivePath = Paths.get(prefDriveLetter + ":\\");
        if (Files.notExists(drivePath)) {
            return false;
        }
        for (FolderInfo folderInfo: serverClient.getAccount().getFoldersCharged()) {
            if (Files.notExists(drivePath.resolve(folderInfo.getLocalizedName()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return
     */
    private static String getCurrentUserDesktopPath() {
        try {
            Process process = Runtime.getRuntime().exec(DESKTOP_FOLDER_CMD);
            StreamReader reader = new StreamReader(process.getInputStream());

            reader.start();
            process.waitFor();
            reader.join();
            String result = reader.getResult();
            int p = result.indexOf(REGSTR_TOKEN);

            if (p == -1)
                return null;
            return result.substring(p + REGSTR_TOKEN.length()).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static class StreamReader extends Thread {
        private InputStream is;
        private StringWriter sw;

        StreamReader(InputStream is) {
            this.is = is;
            sw = new StringWriter();
        }

        public void run() {
            try {
                int c;
                while ((c = is.read()) != -1)
                    sw.write(c);
            } catch (IOException e) {
                ;
            }
        }

        String getResult() {
            return sw.toString();
        }
    }

}
