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
package de.dal33t.powerfolder;

import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.FolderSettings;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.*;
import de.dal33t.powerfolder.task.CreateFolderOnServerTask;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.wizard.*;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.BrowserLauncher.URLProducer;
import de.dal33t.powerfolder.util.net.NetworkUtil;
import jwf.WizardPanel;

import java.awt.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static de.dal33t.powerfolder.Constants.LOGIN_PARAM_OR_HEADER_TOKEN;
import static de.dal33t.powerfolder.Constants.LOGIN_URI;
import static de.dal33t.powerfolder.light.FolderInfoFactory.newTopFolder;

/**
 * The remote command processor is responsible for binding on a socket and
 * receive and process any remote control commands. e.g. Load invitation file,
 * process powerfolder links or exit powerfolder.
 * <p>
 * Supported links:
 * <p>
 * <code>
 * Folder links:
 * PowerFolder://|folder|<foldername>|<P or S>|<folderid>|<size>|<numFiles>
 * <P or S> P = public, S = secret
 * PowerFolder://|folder|test|S|[test-AAgwZXFLgigj222]|99900000|1000
 *
 * File links:
 * PowerFolder://|file|<foldername>|<P or S>|<folderid>|<fullpath_filename>
 * <P or S> P = public, S = secret
 * PowerFolder://|folder|test|S|[test-AAgwZXFLgigj222]|/test/New_text_docuement.txt
 * </code>
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.10 $
 */
public class RemoteCommandManager extends PFComponent implements Runnable {

    // Parameters according to
    // http://www.powerfolder.com/wiki/Script_configuration
    private static final String FOLDER_SCRIPT_CONFIG_ID = "id";
    private static final String FOLDER_SCRIPT_CONFIG_NAME = "name";
    private static final String FOLDER_SCRIPT_CONFIG_DIR = "dir";
    private static final String FOLDER_SCRIPT_CONFIG_BACKUP_BY_SERVER = "backup_by_server";
    private static final String FOLDER_SCRIPT_CONFIG_SYNC_PROFILE = "syncprofile";
    private static final String FOLDER_SCRIPT_CONFIG_SILENT = "silent";
    private static final String FOLDER_SCRIPT_CONFIG_DL_SCRIPT = "dlscript";

    private static final Logger log = Logger
        .getLogger(RemoteCommandManager.class.getName());

    // The default prefix for all rcon commands
    private static final String REMOTECOMMAND_PREFIX = "PowerFolder_RCON_COMMAND";
    // The default encoding
    private static final String ENCODING = "UTF8";

    // All possible commands
    public static final String QUIT = "QUIT";
    public static final String OPEN = "OPEN;";
    public static final String SHOW_UI = "SHOWUI;";
    public static final String MAKEFOLDER = "MAKEFOLDER;";
    public static final String REMOVEFOLDER = "REMOVEFOLDER;";
    public static final String COPYLINK = "COPYLINK;";
    public static final String RELOAD_CONFIG = "RELOADCONFIG;";

    // Private vars
    private ServerSocket serverSocket;
    private Thread myThread;

    /**
     * Initialization
     *
     * @param controller
     */
    public RemoteCommandManager(Controller controller) {
        super(controller);
    }

    /**
     * Checks if there is a running instance of RemoteCommandManager. Determines
     * this by opening a server socket port on the default remote command port.
     *
     * @return true if port already taken
     */
    public static boolean hasRunningInstance() {
        return hasRunningInstance(Integer
                .valueOf(ConfigurationEntry.NET_PORT_RCON.getDefaultValue()));
    }

    /**
     * Checks if there is a running instance of RemoteComamndManager. Determines
     * this by opening a server socket port.
     *
     * @param port
     *            the port to check
     * @return true if port already taken
     */
    public static boolean hasRunningInstance(int port) {
        ServerSocket testSocket = null;
        try {
            // Only bind to localhost
            testSocket = new ServerSocket(port, 0,
                InetAddress.getByName(NetworkUtil.LOOPBACK_LOCALHOST_IPv4));

            // Server socket can be opened, no instance of PowerFolder running
            log.fine("No running instance found");
            return false;
        } catch (UnknownHostException e) {
        } catch (IOException e) {
        } finally {
            if (testSocket != null) {
                try {
                    testSocket.close();
                } catch (IOException e) {
                    log.log(Level.SEVERE,
                        "Unable to close already running test socket. "
                            + testSocket, e);
                }
            }
        }
        log.warning("Running instance found");
        return true;
    }

    /**
     * Sends a remote command to a running instance of PowerFolder
     *
     * @param command
     *            the command
     * @return true if succeeded, otherwise false
     */
    public static boolean sendCommand(String command) {
        return sendCommand(
                Integer.valueOf(ConfigurationEntry.NET_PORT_RCON.getDefaultValue()),
            command);
    }

    /**
     * Sends a remote command to a running instance of PowerFolder
     *
     * @param port
     *            the port to send this to.
     * @param command
     *            the command
     * @return true if succeeded, otherwise false
     */
    public static boolean sendCommand(int port, String command) {
        try {
            log.log(Level.INFO, "Sending remote command '" + command + '\'');
            Socket socket = new Socket(NetworkUtil.LOOPBACK_LOCALHOST_IPv4, port);
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(
                socket.getOutputStream(), ENCODING));

            writer.println(REMOTECOMMAND_PREFIX + ';' + command);
            writer.flush();
            writer.close();
            socket.close();

            return true;
        } catch (ConnectException e) {
            log.log(Level.WARNING,
                "Unable to connect to running instance to send remote command: "
                    + e.getMessage());
        } catch (IOException e) {
            log.log(Level.SEVERE, "Unable to send remote command", e);
        }
        return false;
    }

    /**
     * Starts the remote command processor
     */
    public void start() {
        Integer port = ConfigurationEntry.NET_PORT_RCON
            .getValueInt(getController());
        try {
            // Only bind to localhost
            serverSocket = new ServerSocket(port, 0,
                InetAddress.getByName(NetworkUtil.LOOPBACK_LOCALHOST_IPv4));

            // Start thread
            myThread = new Thread(this, "Remote command Manager");
            myThread.start();
        } catch (UnknownHostException e) {
            log.warning("Unable to open remote command manager on port " + port
                + ": " + e);
            log.log(Level.FINER, "UnknownHostException", e);
        } catch (IOException e) {
            log.warning("Unable to open remote command manager on port " + port
                + ": " + e);
            log.log(Level.FINER, "IOException", e);
        }
    }

    /**
     * Shuts down the rcon manager
     */
    public void shutdown() {
        if (myThread != null) {
            myThread.interrupt();
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException e) {
                log.log(Level.FINER, "Unable to close rcon socket", e);
            }
        }
    }

    public int getPort() {
        if (serverSocket == null || serverSocket.isClosed()) {
            return -1;
        }
        return serverSocket.getLocalPort();
    }

    public void run() {
        log.fine("Listening for remote commands on port "
            + serverSocket.getLocalPort());
        while (!Thread.currentThread().isInterrupted()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                log.log(Level.FINER, "Rcon socket closed, stopping", e);
                break;
            }

            log.finer("Remote command from " + socket);
            try {
                String address = socket.getInetAddress().getHostAddress();
                if (address.equals("localhost") || address.equals(NetworkUtil.LOOPBACK_LOCALHOST_IPv4))
                {
                    BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), ENCODING));
                    String line = reader.readLine();
                    if (line == null) {
                        logFine("Did not receive valid remote request");
                    } else if (line.startsWith(REMOTECOMMAND_PREFIX)) {
                        processCommand(line.substring(REMOTECOMMAND_PREFIX.length() + 1));
                    } else if (line.startsWith("GET") || line.startsWith("POST")) {
                        processWebRequest(line, socket.getOutputStream());
                    } else {
                        logWarning("Unknown remote command: " + line);
                    }
                }
                // socket.close();
            } catch (Exception e) {
                logWarning("Problems parsing remote command from " + socket
                    + ". " + e);
                logFiner(e);
            } finally {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException e) {
                    }
                }
            }
        }
    }

    private static final String SUCCESS_PARAM = "success=true";

    private void processWebRequest(String line, OutputStream out) throws IOException {
        // Extract the Token from the URL
        logFine("Received request: " + line);
        String token = null;

        if (line.startsWith("GET ") && line.contains(LOGIN_URI + "?" + LOGIN_PARAM_OR_HEADER_TOKEN + "=")) {
            int startIndex = line.indexOf(LOGIN_URI + "?" + LOGIN_PARAM_OR_HEADER_TOKEN + "=")
                    + (LOGIN_URI + "?" + LOGIN_PARAM_OR_HEADER_TOKEN + "=").length();
            int endIndex = line.indexOf(" ", startIndex); // Space after the token

            if (startIndex > (LOGIN_URI + "?" + LOGIN_PARAM_OR_HEADER_TOKEN + "=").length() - 1 && endIndex > startIndex) {
                token = line.substring(startIndex, endIndex);
                logFine("Retrieved and extracted Token from web request: " + token);
            }
        }

        try {
            // Send response
            if (token != null) {
                if (getController().isUIEnabled()) {
                    getController().getUIController().getAgreeToSListener().setAutoOpenBrowser(false);
                }

                if (getController().getOSClient().isKeepLoggedIn()) {
                    ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(getController(), token);
                } else {
                    ConfigurationEntry.SERVER_CONNECT_TOKEN.removeValue(getController());
                }
                getController().saveConfig();

                // TIMEOUT
                // Save token before login
                if (getController().getOSClient().login(token).isValid()) {
                    ConfigurationEntry.SERVER_IDP_LAST_CONNECTED.removeValue(getController());
                    ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.removeValue(getController());
                    getController().saveConfig();

                    String redirectUrl = LOGIN_URI + "?" + SUCCESS_PARAM;
                    if (getController().getOSClient().getAccountDetails().needsToAgreeToS()) {
                        redirectUrl = getController().getOSClient().getLoginURLWithCredentials();
                    }
                    redirectLoginSuccess(out, redirectUrl);
                } else {
                    loginFailed(out);
                }
            } else if (line.startsWith("GET ") && line.contains(LOGIN_URI + "?" + SUCCESS_PARAM)) {
                loginSuccess(out);
            } else {
                loginFailed(out);
            }
        } catch (RuntimeException e) {
            logWarning(e);
            loginFailed(out);
        } finally {
            if (getController().isUIEnabled()) {
                getController().getUIController().getAgreeToSListener().setAutoOpenBrowser(true);
            }
            out.close();
        }

    }

    private static void redirectLoginSuccess(OutputStream out, String redirectUrl) throws IOException {
        String httpResponse = "HTTP/1.1 302 Found\r\n" +
                "Location: " + redirectUrl + "\r\n" +
                "Connection: close\r\n" +
                "\r\n";
        out.write(httpResponse.getBytes(StandardCharsets.UTF_8));
    }

    private void loginSuccess(OutputStream out) throws IOException {
        writeLoginPage(out, "200 OK", Translation.get("login.saml.browser_success"), true);
    }

    private void loginFailed(OutputStream out) throws IOException {
        writeLoginPage(out, "400 Bad Request", Translation.get("login.saml.browser_failed"), false);
    }

    private void writeLoginPage(OutputStream out, String status, String message, boolean success) throws IOException {
        byte[] html = loginPage(message, success).getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + "\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: " + html.length + "\r\n" +
                "Connection: close\r\n" +
                "\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(html);
    }

    /**
     * The browser page after a web login, laid out like the login of the web portal: its stylesheets, wallpaper and
     * logo come from the server, so the page carries the server branding. Without a web URL a plain card remains.
     */
    private String loginPage(String message, boolean success) {
        String webURL = getController().getOSClient().getWebURL();
        String title = escapeHTML(getController().getDistribution().getName());
        StringBuilder html = new StringBuilder("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>");
        html.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"/>");
        html.append("<title>").append(title).append("</title>");
        if (StringUtils.isNotBlank(webURL)) {
            String base = escapeHTML(Util.removeLastSlashFromURI(webURL));
            html.append("<link rel=\"icon\" href=\"").append(base).append("/favicon.ico\"/>");
            String[] styles = {"/css/bootstrap/bootstrap.min.css", "/css/picasso.css", "/branding/web.css"};
            for (String css : styles) {
                html.append("<link rel=\"stylesheet\" href=\"").append(base).append(css).append("\"/>");
            }
        }
        // Fallback without the server stylesheets; the portal styles win where they apply.
        html.append("<style>")
            .append("html,body{height:100%;margin:0}")
            .append("body{font-family:system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;background-color:#f2f4f7}")
            .append(".pf-login-result{text-align:center;padding:0 0 16px}")
            .append(".pf-login-result svg{width:56px;height:56px;margin-bottom:22px}")
            .append(".pf-login-result p{font-size:1.1rem;line-height:1.5;margin:0}")
            .append("#pica_logo_big{min-height:100px}")
            .append("</style></head>");
        html.append("<body class=\"wallpaper\"><main><div class=\"container\"><div class=\"row\">")
            .append("<div class=\"d-none d-sm-block col-sm-2 col-md-3 col-lg-3\"></div>")
            .append("<div class=\"col-12 col-sm-8 col-md-6 col-lg-6 pica-relative\">")
            .append("<div class=\"pica-dialog\"><div><div>");
        if (StringUtils.isNotBlank(webURL)) {
            html.append("<div id=\"pica_logo_big\" class=\"pica-space\"></div>");
        }
        html.append("<div class=\"pf-login-result\">");
        if (success) {
            html.append(statusGlyph("#2e9e48", "M7 12.5l3.2 3.2L17 9"));
        } else {
            html.append(statusGlyph("#d9822b", "M12 7v6.5M12 16.6v.1"));
        }
        html.append("<p>").append(escapeHTML(message)).append("</p></div>");
        html.append("</div></div></div></div></div></div></main></body></html>");
        return html.toString();
    }

    /** A ring with a stroked symbol inside (check mark / exclamation mark), as on the client status. */
    private static String statusGlyph(String color, String path) {
        String stroke = " fill=\"none\" stroke=\"" + color + "\" stroke-linecap=\"round\" stroke-linejoin=\"round\"";
        return "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\"><circle cx=\"12\" cy=\"12\" r=\"11\"" + stroke
            + " stroke-width=\"1.6\"/><path d=\"" + path + "\"" + stroke + " stroke-width=\"1.8\"/></svg>";
    }

    private static String escapeHTML(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * Processes a remote command
     *
     * @param command
     */
    private void processCommand(String command) {
        if (StringUtils.isBlank(command)) {
            log.severe("Received a empty remote command");
            return;
        }
        logFine("Processing remote command: '" + command + '\'');

        if (command.startsWith(MAKEFOLDER) || command.startsWith(COPYLINK)) {
            // Wait for hook up.
            Waiter w = new Waiter(60000);
            while (!w.isTimeout()
                && !getController().getOSClient().isLoggedIn()
                && Feature.OS_CLIENT.isEnabled())
            {
                w.waitABit();
            }
        }

        if (QUIT.equalsIgnoreCase(command)) {
            getController().exit(0);
        }if (RELOAD_CONFIG.equalsIgnoreCase(command)) {
            getController().reloadConfigFile();
        } else if (command.startsWith(OPEN)) {
            // Open files
            String fileStr = command.substring(OPEN.length());

            // Open all files in remote command
            StringTokenizer nizer = new StringTokenizer(fileStr, ";");
            while (nizer.hasMoreTokens()) {
                String token = nizer.nextToken();
                // Must be a file
                Path file = Paths.get(token).toAbsolutePath();
                openFile(file);
            }
        } else if (command.startsWith(SHOW_UI)) {
            // SYNC-87
            if (getController().isUIEnabled()) {
                getController().getUIController().invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        getController().getUIController().getMainFrame()
                            .toFront();
                    }
                });
            }
        } else if (command.startsWith(MAKEFOLDER)) {
            String folderConfig = command.substring(MAKEFOLDER.length());
            if (getController().isUIOpen()) {
                // Popup application
                getController().getUIController().getMainFrame()
                    .getUIComponent().setVisible(true);
                getController().getUIController().getMainFrame()
                    .getUIComponent().setExtendedState(Frame.NORMAL);
            }

            // Old style configuration was simply the Directory, e.g.
            // C:\The_path
            boolean oldStyle = !folderConfig.contains("dir=");
            if (oldStyle) {
                logWarning("Converted old style folder "
                    + "make command for directory " + folderConfig);
                // Convert to new style
                folderConfig = "dir=" + folderConfig;
            }
            // New style configuration
            // dir=%BASE_DIR%\IPAKI\BACKUP;name=IPAKI/BACKUP/%COMPUTERNAME%;syncprofile=true,true,true,true,5,false,12,0,m,Auto-sync;backup_by_server=true

            final String finalFolderConfig = folderConfig;
            getController().schedule(new Runnable() {
                public void run() {
                    makeFolder(finalFolderConfig);
                }
            }, 0);

        } else if (command.startsWith(REMOVEFOLDER)) {
            final String folderConfig = command
                .substring(REMOVEFOLDER.length());
            getController().schedule(new Runnable() {
                public void run() {
                    removeFolder(folderConfig);
                }
            }, 0);
        } else if (command.startsWith(COPYLINK)) {
            final String filename = command.substring(COPYLINK.length());
            getController().schedule(new Runnable() {
                public void run() {
                    copyLink(filename);
                }
            }, 0);
        } else {
            log.warning("Remote command not recognizable '" + command + '\'');
        }
    }

    protected void copyLink(String filename) {
        Path file = Paths.get(filename).toAbsolutePath();
        String absPath = file.toString();
        for (Folder folder : getController().getFolderRepository().getFolders())
        {

            if (absPath.startsWith(folder.getLocalBase().toAbsolutePath()
                .toString()))
            {
                final ServerClient client = getController().getOSClient();
                final FileInfo fInfo = FileInfoFactory.lookupInstance(folder,
                    file);

                if (client.isConnected()) {
                    getController().getIOProvider().startIO(new Runnable() {
                        public void run() {
                            // COOL MODE: Directly get file link without web
                            // browser.
                            String altURL = client.getFolderService(fInfo.getFolderInfo()).getFileLink(fInfo);
                            Util.setClipboardContents(altURL);
                        }
                    });
                }

                BrowserLauncher.open(getController(), new URLProducer() {
                    public String url() {
                        return client.getFileLinkURLWithCredentials(fInfo);
                    }
                });

                return;
            }
        }
        logWarning("Unable to copy file link. File not contained in a shared folder");
        if (getController().isUIEnabled()) {
            getController().getUIController().getMainFrame().toFront();
            DialogFactory.genericDialog(getController(),
                    Translation.get("remote_command_manager.copy_link.error_title"),
                    Translation.get("remote_command_manager.copy_link.error_message", filename),
                    GenericDialogType.ERROR);
        }

    }

    /**
     * Opens a file and processes its content
     *
     * @param file
     */
    private void openFile(Path file) {
        if (Files.notExists(file)) {
            log.warning("File not found " + file.toAbsolutePath().toString());
            return;
        }

        if (file.getFileName().toString().endsWith(".nodes")) {
            // Load nodes file
            MemberInfo[] nodes = loadNodesFile(file);
            // Enqueue new nodes
            if (nodes != null) {
                getController().getNodeManager().queueNewNodes(nodes);
            }
        }
    }

    private void removeFolder(String folderConfig) {
        Map<String, String> config = parseFolderConfig(folderConfig);
        String id = config.get(FOLDER_SCRIPT_CONFIG_ID);
        String name = config.get(FOLDER_SCRIPT_CONFIG_NAME);
        String dirStr = config.get(FOLDER_SCRIPT_CONFIG_DIR);
        Path dir = StringUtils.isBlank(dirStr) ? null : Paths.get(dirStr);
        logFine("Remove folder command received. Config: " + folderConfig);
        if (StringUtils.isBlank(id) && StringUtils.isBlank(name) && dir == null)
        {
            logSevere("Unable to remove folder. Wrong parameters: "
                + folderConfig);
            return;
        }

        for (Folder candidate : getController().getFolderRepository()
            .getFolders())
        {
            if (StringUtils.isNotBlank(id)) {
                if (!candidate.getId().equals(id)) {
                    // ID given, but no match. Skip
                    continue;
                }
            }
            if (StringUtils.isNotBlank(name)) {
                if (!candidate.getName().equalsIgnoreCase(name)) {
                    // name given, but no match. Skip
                    continue;
                }
            }
            if (dir != null) {
                try {
                    if (!candidate.getLocalBase().equals(dir)
                        && !candidate.getLocalBase().toRealPath()
                            .equals(dir.toRealPath()))
                    {
                        // path given, but no match. Skip
                        continue;
                    }
                } catch (Exception e) {
                    logWarning("Unable to check by directory: " + candidate
                        + ". Dir: " + dir + ". " + e, e);
                }
            }

            logInfo("Removing folder: " + candidate + ". Matched by: "
                + folderConfig);
            // Ok this candidate matches! Remove it.
            getController().getFolderRepository().removeFolder(candidate, true);
        }
    }

    private void makeFolder(String folderConfig) {

        Map<String, String> config = parseFolderConfig(folderConfig);

        // Directory
        if (StringUtils.isBlank(config.get(FOLDER_SCRIPT_CONFIG_DIR))) {
            logSevere("Unable to parse make folder command. directory missing. "
                + folderConfig);
            return;
        }
        FolderRepository repository = getController().getFolderRepository();
        Path dir = Paths.get(config.get(FOLDER_SCRIPT_CONFIG_DIR));

        // Name
        String name;
        if (StringUtils.isNotBlank(config.get(FOLDER_SCRIPT_CONFIG_NAME))) {
            name = config.get(FOLDER_SCRIPT_CONFIG_NAME);
        } else {
            name = PathUtils.getSuggestedFolderName(dir);
        }

        dir = PathUtils.removeInvalidFilenameChars(dir);

        if (!getController().getOSClient().isAllowedToCreateFolders()) {
            if (getController().isUIEnabled()) {
                getController().getUIController().getMainFrame().toFront();
                DialogFactory
                    .genericDialog(
                        getController(),
                        Translation
                            .get("remote_command_manager.make_folder.error_title"),
                        Translation.get(
                            "remote_command_manager.make_folder.error_message",
                            name), GenericDialogType.ERROR);
            }
            return;
        }

        // Show user?
        boolean silent = "true".equalsIgnoreCase(config
            .get(FOLDER_SCRIPT_CONFIG_SILENT));

        // PF-1968: No drive if not allowed. Checked before an old folder may be replaced.
        if (repository.isDriveRefused(dir)) {
            logWarning(dir + ": drive, not set up as folder");
            if (!silent && getController().isUIEnabled()) {
                DialogFactory.genericDialog(getController(),
                    Translation.get("remote_command_manager.make_folder.error_title"),
                    Translation.get("dialog.folder.drive_not_allowed", dir.toAbsolutePath().toString()),
                    GenericDialogType.ERROR);
            }
            return;
        }

        // ID
        String id = config.get(FOLDER_SCRIPT_CONFIG_ID);

        if (ConfigurationEntry.FOLDER_CREATE_AVOID_DUPES
            .getValueBoolean(getController()))
        {
            Folder oldFolder = repository.findExistingFolder(dir);
            if (oldFolder != null) {
                oldFolder = repository.findExistingFolder(name);
            }
            if (oldFolder != null) {
                // Re-use old ID to prevent breaking existing setup.
                id = oldFolder.getId();
                logWarning("Deleting folder: " + oldFolder + " at "
                    + oldFolder.getLocalBase() + ". Replacing it new one at "
                    + dir);
                repository.removeFolder(oldFolder, true);
            }
        }

        String syncProfileFieldList = config
            .get(FOLDER_SCRIPT_CONFIG_SYNC_PROFILE);
        SyncProfile syncProfile = syncProfileFieldList != null ? SyncProfile
            .getSyncProfileByFieldList(syncProfileFieldList) : null;
        boolean backupByServer = "true".equals(config
            .get(FOLDER_SCRIPT_CONFIG_BACKUP_BY_SERVER));

        FolderInfo foInfo;
        if (StringUtils.isBlank(id)) {
            foInfo = newTopFolder(name);
        } else {
            foInfo = newTopFolder(id, name);
        }

        String dlScript = config.get(FOLDER_SCRIPT_CONFIG_DL_SCRIPT);

        if (!silent && getController().isUIEnabled()) {
            PFWizard wizard = new PFWizard(getController(),
                Translation.get("wizard.pfwizard.folder_title"));
            wizard.getWizardContext().setAttribute(
                WizardContextAttributes.INITIAL_FOLDER_NAME, name);
            if (syncProfile != null) {
                wizard.getWizardContext()
                    .setAttribute(
                        WizardContextAttributes.SYNC_PROFILE_ATTRIBUTE,
                        syncProfile);
            }
            wizard.getWizardContext().setAttribute(
                WizardContextAttributes.BACKUP_ONLINE_STOARGE,
                backupByServer
                    || StringUtils.isBlank(config
                        .get(FOLDER_SCRIPT_CONFIG_BACKUP_BY_SERVER)));
            wizard.getWizardContext().setAttribute(
                WizardContextAttributes.FOLDERINFO_ATTRIBUTE, foInfo);

            WizardPanel nextPanel = new FolderCreatePanel(getController());
            // Setup success panel of this wizard path
            TextPanelPanel successPanel = new TextPanelPanel(getController(),
                Translation.get("wizard.setup_success"),
                Translation.get("wizard.success_join"));
            wizard.getWizardContext().setAttribute(PFWizard.SUCCESS_PANEL, successPanel);
            ChooseDiskLocationPanel panel = new ChooseDiskLocationPanel(
                getController(), dir.toAbsolutePath().toString(), nextPanel);
            wizard.open(panel);
        } else {
            if (syncProfile == null) {
                syncProfile = SyncProfile.getDefault(getController());
            }
            FolderSettings settings = new FolderSettings(dir, syncProfile,
                dlScript,
                ConfigurationEntry.DEFAULT_ARCHIVE_VERSIONS
                    .getValueInt(getController()), true);
            repository.createFolder(foInfo, settings);
            if (backupByServer) {
                new CreateFolderOnServerTask(foInfo, null)
                    .scheduleTask(getController());
            }
        }
    }

    private Map<String, String> parseFolderConfig(String folderConfig) {
        Map<String, String> config = new HashMap<String, String>();
        StringTokenizer nizer = new StringTokenizer(folderConfig, ";");
        while (nizer.hasMoreTokens()) {
            String keyValuePair = nizer.nextToken();
            int equal = keyValuePair.indexOf('=');
            if (equal <= 0) {
                logSevere("Unable to parse make folder command: '"
                    + folderConfig + '\'');
                continue;
            }
            String key = keyValuePair.substring(0, equal);
            String value = keyValuePair.substring(equal + 1);
            config.put(key, value);
        }
        return config;
    }

    /**
     * Tries to load a list of nodes from a nodes file. Returns null if wasn't
     * able to read the file
     *
     * @param file
     *            The file to load from
     * @return array of MemberInfo, null if failed
     */
    @SuppressWarnings({"unchecked"})
    private static MemberInfo[] loadNodesFile(Path file) {
        try (ObjectInputStream oIn = new ObjectInputStream(Files.newInputStream(file))) {
            // Load nodes
            List<MemberInfo> nodes = (List<MemberInfo>) oIn.readObject();

            log.warning("Loaded " + nodes.size() + " nodes");
            MemberInfo[] nodesArrary = new MemberInfo[nodes.size()];
            nodes.toArray(nodesArrary);

            return nodesArrary;
        } catch (IOException e) {
            log.log(Level.SEVERE, "Unable to load nodes from file '" + file
                + "'.", e);
        } catch (ClassCastException | ClassNotFoundException e) {
            log.log(Level.SEVERE, "Illegal format of nodes file '" + file
                + "'.", e);
        }

        return null;
    }
}
