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
package de.dal33t.powerfolder.clientserver;

import com.sun.security.auth.callback.TextCallbackHandler;
import de.dal33t.powerfolder.*;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.event.*;
import de.dal33t.powerfolder.light.*;
import de.dal33t.powerfolder.message.FolderList;
import de.dal33t.powerfolder.message.Identity;
import de.dal33t.powerfolder.message.clientserver.AccountDetails;
import de.dal33t.powerfolder.net.ConnectionException;
import de.dal33t.powerfolder.net.ConnectionHandler;
import de.dal33t.powerfolder.net.ConnectionListener;
import de.dal33t.powerfolder.net.NodeList;
import de.dal33t.powerfolder.security.SecurityException;
import de.dal33t.powerfolder.security.*;
import de.dal33t.powerfolder.util.Base64;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.net.NetworkUtil;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.os.Win32.WinUtils;
import edu.kit.scc.dei.ecplean.ECPAuthenticationException;
import edu.kit.scc.dei.ecplean.ECPAuthenticator;
import edu.kit.scc.dei.ecplean.ECPUnauthorizedException;
import org.apache.http.HttpResponse;
import org.apache.http.client.HttpClient;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.util.EntityUtils;
import org.ietf.jgss.*;

import javax.security.auth.Subject;
import javax.security.auth.login.LoginContext;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivilegedExceptionAction;
import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import static de.dal33t.powerfolder.util.StringUtils.isBlank;
import static de.dal33t.powerfolder.util.StringUtils.isNotBlank;

/**
 * Client to a server.
 * <p>
 * INT-2071: Automatic connect/login paths check {@link #isConnectEnabled()}, an explicit login() does not.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.5 $
 */
public class ServerClient extends PFComponent {
    public static final String SERVER_NODES_URI = "/client_deployment/server.nodes";
    public static final String SERVER_PUBLIC_KEYS_URI = "/client_deployment/server.public_keys";
    /**
     * INT-1991: The classes of the server keys: a list of pairs of node and key. The JDK serializes a public key as
     * KeyRep, which resolves to the RSA key of the JDK; the filter checks the resolved key too (Java 17+).
     */
    static final Set<String> PUBLIC_KEYS_CLASSES = AllowListObjectInputFilter.classes(MemberInfo.SERIAL_CLASSES,
        "java.util.ArrayList", Pair.class.getName(), "java.security.KeyRep", "java.security.KeyRep$Type",
        "java.lang.Enum", "sun.security.rsa.RSAPublicKeyImpl");
    private static final Logger LOG = Logger.getLogger(ServerClient.class.getName());
    public static final String SAML_EXTERNAL_NON_SAML_USERS = "ext";
    private static final String MEMBER_ID_TEMP_PREFIX = "TEMP_IDENTITY_";

    /**
     * If the current thread which processes Member.handleMessage is the server.
     */
    public static final ThreadLocal<Boolean> SERVER_HANDLE_MESSAGE_THREAD = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    /**
     * PFC-2455 / PFC-2745: Config and children of this client.
     */
    private Properties config;
    private Collection<Member> servers = new CopyOnWriteArrayList<Member>();
    private SimpleCache<MemberInfo, Boolean> cachedServerPublicKey = new SimpleCache<>(1, TimeUnit.MINUTES);
    private Map<ServerInfo, ServerClient> childClients = Util
            .createConcurrentHashMap();

    // The last used username and password.
    // Tries to re-login with these if re-connection happens
    private String username;
    private String passwordObf;
    // The token to use for authentication
    private String tokenSecret;

    private String shibUsername;
    private String shibToken;

    private String webdavToken;

    private Member server;
    private final MyThrowableHandler throwableHandler = new MyThrowableHandler();
    private final AtomicBoolean loggingIn = new AtomicBoolean();
    private final AtomicBoolean loginExecuted = new AtomicBoolean(false);
    /**
     * PFC-2589: Don't auto login, if the last login was unsuccessfull
     */
    private final AtomicBoolean lastLoginSuccessful = new AtomicBoolean(true);
    /** PFC-3665: the server refused the last login's credentials - not a connection error */
    private final AtomicBoolean loginRefused = new AtomicBoolean(false);
    /** INT-2071: last seen value of server.connect.enabled */
    private final AtomicBoolean lastSeenConnectEnabled = new AtomicBoolean(true);

    /**
     * ONLY FOR TESTS: If this client should connect to the server where it is
     * assigned to.
     */
    private boolean allowServerChange;

    // Prevent HAMMERING on the cluster.
    private int recentServerSwitches;
    private Date recentServerSwitch;
    /**
     * Update the config with new HOST/ID infos if retrieved from server.
     */
    private boolean updateConfig;

    // PFC-3203: Update folder repo with account on login/refresh
    private boolean updateFolders = true;
    // INT-1931: A child client logs in with the federation token its home server holds. A renewed token differs from
    // that one, and every account refresh would log the child in again.
    private boolean renewLoginToken = true;

    /**
     * #2366: Quick login during handshake supported
     */
    private boolean supportsQuickLogin;

    /**
     * Log that is kept to synchronize calls to login
     */
    private final Object loginLock = new Object();

    /**
     * PFC-2534: remember last IdP and number of login retries to skip after
     * unauthorized login try
     */
    private String lastIdPUsed;
    private int shibbolethUnauthRetriesSkip;

    private AccountDetails accountDetails;

    private SecurityService securityService;
    private AccountService userService;
    private FolderService folderService;
    private PublicKeyService publicKeyService;

    private ServerClientListener listenerSupport;

    /**
     * PF-102: Federated client login server connect timeout:
     */
    private static final long DEFAULT_SERVER_CONNECT_TIMEOUT_MS = 5000;
    // INT-1829: Renew a token at login when it expires within a week ...
    private static final long TOKEN_RENEW_BEFORE_MS = 1000L * 60 * 60 * 24 * 7;
    // ... or lives longer than the server allows today (1 year, issued before the cap)
    private static final long TOKEN_MAX_MS = 1000L * 60 * 60 * 24 * 366;
    // INT-1829: false once an older server handed out a token beyond TOKEN_MAX_MS - do not renew those on every login
    private volatile boolean serverCapsTokens = true;
    // INT-1829: Lifetime of the tokens received in this run - renewed when less than half of it is left, not on every
    // login (server admins: 24 hours). After a restart unknown: the week above applies.
    private final Map<String, Long> receivedTokenLifetimes = new ConcurrentHashMap<>();

    // Construction ***********************************************************

    /**
     * Constructs a server client with the defaults from the config. allows
     * server change.
     *
     * @param controller
     */
    public ServerClient(Controller controller) {
        this(controller, controller.getConfig());
    }

    /**
     * Constructs a server client with the defaults from the config. allows
     * server change.
     *
     * @param controller
     */
    public ServerClient(Controller controller, Properties config) {
        super(controller);
        Reject.ifNull(config, "Config is null");

        this.config = config;
        String name = ConfigurationEntry.SERVER_NAME.getValue(config);
        String host = ConfigurationEntry.SERVER_HOST.getValue(config);
        String nodeId = ConfigurationEntry.SERVER_NODEID.getValue(config);

        if (!ConfigurationEntry.SERVER_NODEID.hasValue(config)) {
            if (ConfigurationEntry.SERVER_HOST.hasValue(config)) {
                // Hostname set, but no node id?
                nodeId = null;
            }
        }

        boolean updateConfig = ConfigurationEntry.SERVER_CONFIG_UPDATE
                .getValueBoolean(config);

        init(controller, config, name, host, nodeId, true, updateConfig);
    }

    public ServerClient(Controller controller, Properties config, String name, String host,
                        String nodeId, boolean allowServerChange, boolean updateConfig) {
        super(controller);
        init(controller, config, name, host, nodeId, allowServerChange, updateConfig);
    }

    /**
     * Constructs a server client with the given config.
     *
     * @param controller
     * @param name
     * @param host
     * @param nodeId
     * @param allowServerChange
     * @param updateConfig
     */
    private void init(Controller controller, Properties config, String name, String host,
                      String nodeId, boolean allowServerChange, boolean updateConfig) {
        this.config = config;
        this.allowServerChange = allowServerChange;
        this.updateConfig = updateConfig;
        this.supportsQuickLogin = true;

        // Custom server
        String theName = StringUtils.isBlank(name) ? Translation
                .get("online_storage.connecting") : name;

        boolean temporaryNode = StringUtils.isBlank(nodeId);
        String theNodeId = temporaryNode ? MEMBER_ID_TEMP_PREFIX + '|'
                + IdGenerator.makeId() : nodeId;
        Member theNode = controller.getNodeManager().getNode(theNodeId);
        if (theNode == null) {
            String networkId = getController().getNodeManager().getNetworkId();
            MemberInfo serverNode = new MemberInfo(theName, theNodeId,
                    networkId);
            if (temporaryNode) {
                // Temporary node. Don't add to nodemanager
                theNode = new Member(getController(), serverNode);
            } else {
                theNode = serverNode.getNode(getController(), true);
            }
        }
        if (isNotBlank(host)) {
            theNode.getInfo().setConnectAddress(
                    Util.parseConnectionString(host));
        }

        if (temporaryNode && isBlank(host)) {
            // PF-1972: Empty server.host and no node ID: no server to connect to
            logFine("No server configured");
        } else {
            if (theNode.getReconnectAddress() == null) {
                logSevere("Got server without reconnect address: " + theNode);
            }
            logInfo("Using server: " + theNode.getNick() + ", ID: " + theNodeId + " @ " + theNode.getReconnectAddress());
        }
        init(theNode, allowServerChange);
    }

    private void init(Member serverNode, boolean serverChange) {
        Reject.ifNull(serverNode, "Server node is null");
        boolean firstCall = listenerSupport == null;
        if (firstCall) {
            listenerSupport = ListenerSupportFactory
                    .createListenerSupport(ServerClientListener.class);
        }
        setNewServerNode(serverNode);
        // Allowed by default
        allowServerChange = serverChange;
        setAnonAccount();

        if (firstCall) {
            getController().getNodeManager().addNodeManagerListener(
                    new MyNodeManagerListener());
            getController().getFolderRepository().addFolderRepositoryListener(
                    new MyFolderRepositoryListener());
        }
    }

    public boolean isKeepLoggedIn() {
        return PreferencesEntry.SERVER_REMEMBER_PASSWORD.getValueBoolean(getController());
    }

    /**
     * INT-2071: server.connect.enabled=false keeps this client offline at runtime: no connect, no automatic login.
     * Logs a change once.
     */
    boolean isConnectEnabled() {
        boolean enabled = ConfigurationEntry.SERVER_CONNECT.getValueBoolean(getController());
        if (lastSeenConnectEnabled.getAndSet(enabled) != enabled) {
            logInfo(getServerString() + ": Connect " + (enabled ? "enabled" : "disabled, no automatic login"));
        }
        return enabled;
    }

    /**
     * INT-2071: Credentials known and server connect enabled - an automatic re-login may run.
     */
    private boolean mayLoginAutomatically() {
        return hasUsername() && hasCredentials() && isConnectEnabled();
    }

    /**
     * Tests only: uses this server node and security service as they are, no connect, no folder update at login.
     */
    void setServerForTests(Member serverNode, SecurityService service) {
        server = serverNode;
        securityService = service;
        updateFolders = false;
    }

    /**
     * INT-2071: This controller runs as server. At start its login comes before the server plugin marks myself.
     */
    private boolean isOnServer() {
        return getMySelf().isServer() || ProUtil.isServerConfig(getController());
    }

    /**
     * INT-2071: With connect disabled a server keeps no login token in its config. Desktop clients keep theirs.
     */
    private void removeStoredTokens() {
        if (!isOnServer() || (!ConfigurationEntry.SERVER_CONNECT_TOKEN.hasValue(config)
                && !ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.hasValue(config))) {
            return;
        }
        ConfigurationEntry.SERVER_CONNECT_TOKEN.removeValue(config);
        ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.removeValue(config);
        logInfo(getServerString()
                + ": Removed stored login token, connect disabled - log in again in the Migration tab to reconnect");
        if (config == getController().getConfig()) {
            getController().saveConfig();
        }
    }

    // Basics *****************************************************************

    public void start() {
        boolean allowLAN2Internet = ConfigurationEntry.SERVER_CONNECT_FROM_LAN_TO_INTERNET
                .getValueBoolean(config);
        if (!allowLAN2Internet && getController().isLanOnly()
                && !server.isOnLAN()) {
            logWarning("Not connecting to server: " + server
                    + ". Reason: Server not on LAN");
        }
        getController().scheduleAndRepeat(new ServerConnectTask(), 3L * 1000L,
                1000L * 20);
        getController().scheduleAndRepeat(new AutoLoginTask(), 10L * 1000L,
                1000L * 60);
        // Wait 10 seconds at start
        getController().scheduleAndRepeat(new HostingServersConnector(),
                10L * 1000L, 1000L * Constants.HOSTING_FOLDERS_REQUEST_INTERVAL);
        // Don't start, not really required?
        // getController().scheduleAndRepeat(new AccountRefresh(), 1000L * 30,
        // 1000L * 30);
    }

    /**
     * Answers if the node is a temporary node info for a server. It does not
     * contains a valid id, but a hostname/port.
     *
     * @param node
     * @return true if the node is a temporary node info.
     */
    public static boolean isTempServerNode(Member node) {
        return node.getId().startsWith(MEMBER_ID_TEMP_PREFIX);
    }

    /**
     * Answers if the node is a temporary node info for a server. It does not
     * contains a valid id, but a hostname/port.
     *
     * @param node
     * @return true if the node is a temporary node info.
     */
    public static boolean isTempServerNode(MemberInfo node) {
        return node.id.startsWith(MEMBER_ID_TEMP_PREFIX);
    }

    /**
     * @return true if the set server is part of the public PowerFolder cloud
     * (my.powerfolder.com). false if custom own inhouse server host is
     * set or not set at all (non inhouse server).
     */
    public boolean isPowerFolderCloud() {
        return isPowerFolderCloud(getController());
    }

    /**
     * @return true if the set server is part of the public PowerFolder cloud
     * (my.powerfolder.com). false if custom own inhouse server host is
     * set or not set at all (non inhouse server).
     */
    public static boolean isPowerFolderCloud(Controller contoller) {
        String nodeId = ConfigurationEntry.SERVER_NODEID.getValue(contoller);
        String host = ConfigurationEntry.SERVER_HOST.getValue(contoller);
        return isNotBlank(nodeId)
                && nodeId.toUpperCase().contains("WEBSERVICE")
                && isNotBlank(host)
                && host.toLowerCase().contains("powerfolder.com");
    }

    /**
     * @return the server to connect to.
     */
    public Member getServer() {
        return server;
    }

    /**
     * @param conHan
     * @return true if the node is the primary login server for the current
     * account. account.
     */
    public boolean isPrimaryServer(ConnectionHandler conHan) {
        if (conHan.getIdentity() != null
                && server.getInfo().equals(conHan.getIdentity().getMemberInfo())) {
            return true;
        }
        if (isTempServerNode(server)) {
            // PF-1972: No reconnect address without server.host
            if (server.getReconnectAddress() != null && server.getReconnectAddress().equals(conHan.getRemoteAddress())) {
                return true;
            }
            // Try check by hostname / port
            InetSocketAddress nodeSockAddr = conHan.getRemoteAddress();
            InetSocketAddress serverSockAddr = server.getReconnectAddress();
            if (nodeSockAddr == null || serverSockAddr == null) {
                return false;
            }
            InetAddress nodeAddr = nodeSockAddr.getAddress();
            InetAddress serverAddr = serverSockAddr.getAddress();
            if (nodeAddr == null || serverAddr == null) {
                return false;
            }
            String nodeHost = NetworkUtil.getHostAddressNoResolve(nodeAddr);
            String serverHost = NetworkUtil.getHostAddressNoResolve(serverAddr);
            int nodePort = nodeSockAddr.getPort();
            int serverPort = serverSockAddr.getPort();
            return nodeHost.equalsIgnoreCase(serverHost)
                    && nodePort == serverPort;
        }
        return false;
    }

    /**
     * @param node
     * @return true if the node is the primary login server for the current
     * account. account.
     */
    public boolean isPrimaryServer(Member node) {
        if (server.equals(node)) {
            return true;
        }
        if (isTempServerNode(server)) {
            if (server.getReconnectAddress() != null &&
                    server.getReconnectAddress().equals(node.getReconnectAddress())) {
                return true;
            }
            // Try check by hostname / port
            InetSocketAddress nodeSockAddr = node.getReconnectAddress();
            InetSocketAddress serverSockAddr = server.getReconnectAddress();
            if (nodeSockAddr == null || serverSockAddr == null) {
                return false;
            }
            InetAddress nodeAddr = nodeSockAddr.getAddress();
            InetAddress serverAddr = serverSockAddr.getAddress();
            if (nodeAddr == null || serverAddr == null) {
                return false;
            }
            String nodeHost = NetworkUtil.getHostAddressNoResolve(nodeAddr);
            String serverHost = NetworkUtil.getHostAddressNoResolve(serverAddr);
            int nodePort = nodeSockAddr.getPort();
            int serverPort = serverSockAddr.getPort();
            return nodeHost.equalsIgnoreCase(serverHost)
                    && nodePort == serverPort;
        }
        return false;
    }

    /**
     * @param node
     * @return true if the node is a part of this service cloud.
     */
    public boolean isClusterServer(Member node) {
        return isPrimaryServer(node) || servers.contains(node);
    }

    /**
     * If this node is a server of a federated service.
     *
     * @param node
     * @return true if the node is part of a remote federated service cloud.
     */
    public boolean isFederatedServer(Member node) {
        if (isClusterServer(node)) {
            return false;
        }
        for (ServerClient fedClient : childClients.values()) {
            if (fedClient.isClusterServer(node)) {
                return true;
            }
        }
        return false;
    }

    public ServerClient getChildClient(Member fedServerNode) {
        if (isClusterServer(fedServerNode)) {
            logWarning("Is not federated node: " + fedServerNode);
            return null;
        }
        for (ServerClient fedClient : childClients.values()) {
            if (fedClient.isClusterServer(fedServerNode)) {
                return fedClient;
            }

        }
        return null;
    }

    public Map<ServerInfo, ServerClient> getChildClients() {
        return Collections.unmodifiableMap(childClients);
    }

    /**
     * @return all KNOWN servers of the cluster
     */
    public Collection<Member> getServersInCluster() {
        return Collections.unmodifiableCollection(servers);
    }

    /**
     * Sets/Changes the server.
     *
     * @param serverNode
     * @param allowServerChange
     */
    public void setServer(Member serverNode, boolean allowServerChange) {
        Reject.ifNull(serverNode, "Server node is null");
        setNewServerNode(serverNode);
        this.allowServerChange = allowServerChange;
        if (hasUsername() && hasCredentials()) {
            login0(username, passwordObf, tokenSecret);
        } else {
            loginWithLastKnown();
        }
        if (!isConnected()) {
            server.markForImmediateConnect();
        }
    }

    /**
     * @return if the server is connected
     */
    public boolean isConnected() {
        return server.isMySelf() || server.isConnected();
    }

    /**
     * @return the URL of the web access to the server (cluster).
     */
    public String getWebURL() {
        String webURL = Util
                .removeLastSlashFromURI(ConfigurationEntry.SERVER_WEB_URL
                        .getValue(config));
        if (!StringUtils.isBlank(webURL)) {
            return webURL;
        }
        if (accountDetails != null
                && accountDetails.getAccount() != null
                && accountDetails.getAccount().getServer() != null
                && !StringUtils.isBlank(accountDetails.getAccount().getServer()
                .getWebUrl())) {
            return accountDetails.getAccount().getServer().getWebUrl();
        }
        // No web url.
        return null;
    }

    public String getWebURL(String uri, boolean withCredentials) {
        if (!hasWebURL()) {
            return null;
        }
        String webURL = getWebURL();
        if (StringUtils.isBlank(uri)) {
            uri = "";
        }
        if (uri.startsWith("/")) {
            uri = uri.substring(1);
        }
        if (!withCredentials) {
            return webURL + '/' + uri;
        }
        String fullURL = getLoginURLWithCredentials();
        if (fullURL.contains("?")) {
            fullURL += "&";
        } else {
            fullURL += "?";
        }
        fullURL += Constants.LOGIN_PARAM_ORIGINAL_URI + "=" + URLEncoder.encode(uri, StandardCharsets.UTF_8);
        return fullURL;
    }

    public URI getClientWebSocketURI(String serverID) {
        if (!hasWebURL()) {
            return null;
        }
        String webUrl = getWebURL();
        if (webUrl == null) {
            return null;
        }
        String websocketBaseUrl =  webUrl.replace("http://", "ws://").replace("https://", "wss://");
        try {
            String webSocketURI = Util.removeLastSlashFromURI(websocketBaseUrl) + Constants.WEBSOCKET_CLIENT_URI;
            if (isNotBlank(webSocketURI)) {
                webSocketURI += "/" + serverID;
            }
            return new URI(webSocketURI);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * @return true if the connected server offers a web interface.
     */
    public boolean hasWebURL() {
        return getWebURL() != null;
    }

    /**
     * #2488
     *
     * @return true if web DAV is available at the server.
     */
    public boolean supportsWebDAV() {
        if (!hasWebURL()) {
            return false;
        }
        return (OSUtil.isWindowsSystem() || OSUtil.isLinux())
                && ConfigurationEntry.WEB_DAV_ENABLED
                .getValueBoolean(config);
    }

    /**
     * #2488
     *
     * @return true if web login as regular user is allowed at the server.
     */
    public boolean supportsWebLogin() {
        if (!hasWebURL()) {
            return false;
        }
        if (ConfigurationEntry.WEB_LOGIN_ALLOWED
                .getValueBoolean(config)) {
            return true;
        }
        if (accountDetails == null) {
            return false;
        }
        return accountDetails.getAccount().hasPermission(
                AdminPermission.INSTANCE);
    }

    /**
     * Convenience method for getting login URL with preset username and
     * password if possible
     *
     * @return the login URL
     */
    public String getLoginURLWithCredentials() {
        if (!hasWebURL()) {
            return null;
        }
        if (!isLoggedIn()) {
            return getWebURL();
        }
        try {
            String otp = getSecurityService().requestOTP();
            if (isFine()) {
                logFine(accountDetails.getAccount().getUsername() + ": OTP retrieved");
            }
            if (LoginUtil.isOTPValid(otp)) {
                return LoginUtil.decorateURL(
                        getWebURL(Constants.LOGIN_URI, false), null, otp);
            }
        } catch (Exception e) {
            // Not supported. Maybe old server version. Ignore
            logFine("Unable to generate OTP. " + e);
        }
        return getWebURL();
    }

    /**
     * @param foInfo
     * @return the direct URL to the folder
     */
    public String getMembersURL(FolderInfo foInfo) {
        if (!hasWebURL()) {
            return null;
        }
        return getWebURL("/members/" + Base64.encode4URL(foInfo.id), false);
    }

    /**
     * @param foInfo
     * @return the direct URL to the folder
     */
    public String getFolderURL(FolderInfo foInfo) {
        if (!hasWebURL()) {
            return null;
        }
        return getWebURL("/files/" + Base64.encode4URL(foInfo.id), false);
    }

    /**
     * @param foInfo
     * @return the direct URL to the folder including login if necessary
     */
    public String getFolderURLWithCredentials(FolderInfo foInfo) {
        if (!supportsWebLogin()) {
            return null;
        }
        String folderURI = getFolderURL(foInfo);
        folderURI = folderURI.replace(getWebURL(), "");
        String loginURL = getLoginURLWithCredentials();
        if (loginURL.contains("?")) {
            loginURL += "&";
        } else {
            loginURL += "?";
        }
        loginURL += Constants.LOGIN_PARAM_ORIGINAL_URI;
        loginURL += "=";
        loginURL += folderURI;
        return loginURL;
    }

    /**
     * #2675: Shell integration.
     *
     * @param fInfo
     * @return
     */
    public String getFileLinkURL(FileInfo fInfo) {
        Reject.ifNull(fInfo, "fileinfo");
        if (!hasWebURL()) {
            return null;
        }
        return getWebURL(
                Constants.GET_LINK_URI + '/'
                        + Base64.encode4URL(fInfo.getFolderInfo().getId()) + '/'
                        + Util.encodeForURL(fInfo.getRelativeName()), true);
    }

    /**
     * PFC-3015
     *
     * @param fInfo
     * @return the direct URL to the folder including login if necessary
     */
    public String getFileLinkURLWithCredentials(FileInfo fInfo) {
        if (!supportsWebLogin()) {
            return null;
        }
        String linkURI = getFileLinkURL(fInfo);
        linkURI = linkURI.replace(getWebURL(), "");
        String loginURL = getLoginURLWithCredentials();
        if (loginURL.contains("?")) {
            loginURL += "&";
        } else {
            loginURL += "?";
        }
        loginURL += Constants.LOGIN_PARAM_ORIGINAL_URI;
        loginURL += "=";
        loginURL += linkURI;
        return loginURL;
    }

    /**
     * Generate a URL that directs to a web colaboration tool.
     *
     * @param fInfo The file to open
     * @return The URL
     */
    public String getOpenURL(FileInfo fInfo) {
        Reject.ifNull(fInfo, "fileInfo");
        if (!hasWebURL()) {
            return null;
        }
        return getWebURL(
                Constants.OPEN_URI + '/'
                        + Base64.encode4URL(fInfo.getFolderInfo().getId()) + '/'
                        + Util.encodeForURL(fInfo.getRelativeName()), true);
    }

    /**
     * @return if password recovery is supported
     */
    public boolean supportsRecoverPassword() {
        return isNotBlank(getRecoverPasswordURL());
    }

    /**
     * Convenience method for getting login URL with preset username if possible
     *
     * @return the registration URL for this server.
     */
    public String getRecoverPasswordURL() {
        if (!hasWebURL()) {
            return null;
        }
        if (!ConfigurationEntry.SERVER_RECOVER_PASSWORD_ENABLED
                .getValueBoolean(config)) {
            return null;
        }
        String url = getWebURL(Constants.LOGIN_URI, false);
        if (isNotBlank(username)) {
            url = LoginUtil.decorateURL(url, username, (char[]) null);
        }
        return url;
    }

    /**
     * @return true if client supports register on registerURL.
     */
    public boolean supportsWebRegistration() {
        return ConfigurationEntry.SERVER_REGISTER_ENABLED
                .getValueBoolean(config);
    }

    /**
     * Convenience method for getting register URL
     *
     * @return the registration URL for this server.
     */
    public String getRegisterURL() {
        if (!supportsWebRegistration()) {
            return null;
        }
        if (!hasWebURL()) {
            return null;
        }
        return getWebURL(Constants.REGISTER_URI, false);
    }

    /**
     * Convenience method for getting register URL
     *
     * @return the registration URL for this server.
     */
    public String getRegisterURLReferral() {
        String url = getRegisterURL();
        if (StringUtils.isBlank(url)) {
            return getWebURL();
        }
        if (!isLoggedIn()) {
            return url;
        }
        try {
            if (url.contains("?")) {
                url += "&";
            } else {
                url += "?";
            }
            return url + "ref="
                    + URLEncoder.encode(getAccount().getOID(), "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return null;
        }
    }

    /**
     * Convenience method for getting activation URL
     *
     * @return the activation URL for this server.
     */
    public String getActivationURL() {
        // Always: my.powerfolder.com
        return ConfigurationEntry.SERVER_WEB_URL.getDefaultValue() + Constants.ACTIVATE_URI;
    }

    /**
     * Convenience method to get the URL to an avatar
     *
     * @return the avatar URL.
     */
    public String getAvatarURL(AccountInfo aInfo, boolean thumbnail) {
        if (!hasWebURL()) {
            return null;
        }
        StringBuilder url = new StringBuilder();
        // The server (ThumbnailServlet) treats everything after "/avatars/" as the
        // account OID (findByID). A "user/" path segment would make the OID
        // "user/<oid>" -> no match -> 403, so the avatar never loads. Match the
        // server and the Android client: /avatars/<oid>.
        url.append("/avatars/");
        url.append(aInfo.getOID());
        if (thumbnail) {
            url.append("?thumbnail=true");
        }
        return getWebURL(url.toString(), false);
    }

    public String getToSURL() {
        return getWebURL("tos", true);
    }

    public String getToSFileURL() {
        return getWebURL("client_deployment/tos.html", false);
    }

    public String getToSVersionFileURL() {
        return getWebURL("client_deployment/tos_version.txt", false);
    }

    /**
     * @return if all new folders should be backed up by the server/cloud.
     */
    public boolean isBackupByDefault() {
        return ConfigurationEntry.SERVER_SYNC_MANDATORY.getValueBoolean(getController()) ||
                PreferencesEntry.USE_ONLINE_STORAGE.getValueBoolean(getController())
                || getController().isBackupOnly()
                || !PreferencesEntry.EXPERT_MODE.getValueBoolean(getController());
    }

    // Login ******************************************************************

    /**
     * @return true if we know last login data. uses default account setting as
     * fallback
     */
    public boolean isLastLoginKnown() {
        return ConfigurationEntry.SERVER_CONNECT_USERNAME
                .hasValue(config);
    }

    /**
     * Tries to logs in with the last know username/password combination for
     * this server.uses default account setting as fallback
     *
     * @return the identity with this username or <code>InvalidAccount</code> if
     * login failed.
     */
    public Account loginWithLastKnown() {
        if (!isConnectEnabled()) {
            removeStoredTokens();
            return accountDetails.getAccount();
        }
        String un = null;
        char[] pw = null;
        String token = null;

        if (ConfigurationEntry.SERVER_CONNECT_USERNAME
                .hasValue(config)) {
            un = ConfigurationEntry.SERVER_CONNECT_USERNAME
                    .getValue(config);
            pw = LoginUtil
                    .deobfuscate(ConfigurationEntry.SERVER_CONNECT_PASSWORD
                            .getValue(config));

            if (pw == null) {
                String pws = ConfigurationEntry.SERVER_CONNECT_PASSWORD_CLEAR
                        .getValue(config);
                if (isNotBlank(pws)) {
                    pw = Util.toCharArray(pws);
                }
            }
        }

        if (ConfigurationEntry.SERVER_CONNECT_TOKEN.hasValue(config)) {
            token = ConfigurationEntry.SERVER_CONNECT_TOKEN
                    .getValue(config);
            if (Token.isExpired(token)) {
                // Don't use expired token
                token = null;
            }
        }

        if (ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.hasValue(config)) {
            webdavToken = ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV
                    .getValue(config);
            if (Token.isExpired(webdavToken)) {
                webdavToken = null;
            }
        }

        if (isNotBlank(getController().getCLIUsername())) {
            un = getController().getCLIUsername();
        }
        if (isNotBlank(getController().getCLIPassword())) {
            pw = Util.toCharArray(getController().getCLIPassword());
        }

        if (ConfigurationEntry.SERVER_CONNECT_NO_PASSWORD_ALLOWED
                .getValueBoolean(config)) {
            if (StringUtils.isBlank(un)) {
                un = System.getProperty("user.name");
            }
            if (pw == null || pw.length == 0) {
                pw = Util.toCharArray(ProUtil.rtrvePwssd(getController(), un));
            }
        }

        String systemUserName = System.getProperty("user.name");
        // PFC-2533: Don't use it for CFN
        // if (StringUtils.isBlank(un)
        // && LoginUtil.isValidUsername(getController(), systemUserName))
        // {
        // un = systemUserName;
        // }

        if (StringUtils.isBlank(un)
                && (pw == null || pw.length == 0)
                && ConfigurationEntry.KERBEROS_SSO_ENABLED
                .getValueBoolean(config)) {
            un = systemUserName;
        }

        if (StringUtils.isBlank(un)) {
            logFine("Not logging in. Username blank");
        } else {
            logFine("Logging into server " + getServerString() + ". Username: " + un);
            return login0(un, LoginUtil.obfuscate(pw), token);
        }
        // Failed!
        return null;
    }

    /**
     * Log out of online storage.
     */
    public void logout() {

        username = null;
        passwordObf = null;
        tokenSecret = null;
        webdavToken = null;

        securityService.logout();

        saveLastKnowLogin(null, null);

        ConfigurationEntry.SERVER_IDP_LAST_CONNECTED.removeValue(getController());
        ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.removeValue(getController());

        setAnonAccount();
        fireLogin(accountDetails);
    }

    /**
     * Logs into the server and saves the identity as my login.
     * <p>
     * If the server is not connected and invalid account is returned and the
     * login data saved for auto-login on reconnect.
     *
     * @param theUsername
     * @param thePassword
     * @return the identity with this username or <code>InvalidAccount</code> if
     * login failed. NEVER returns <code>null</code>
     */
    public Account login(String theUsername, char[] thePassword) {
        ConfigurationEntry.SERVER_CONNECT_TOKEN.removeValue(config);
        return login0(theUsername, LoginUtil.obfuscate(thePassword), null);
    }

    public Account login(String authToken) {
        return login0(null, null, authToken);
    }

    public Account login(String theUsername, String authToken) {
        return login0(theUsername, null, authToken);
    }

    /**
     * Logs into the server and saves the identity as my login.
     * <p>
     * If the server is not connected and invalid account is returned and the
     * login data saved for auto-login on reconnect.
     *
     * @param theUsername
     * @param thePasswordObj the obfuscated password
     * @param theToken       the token to use for login
     * @return the identity with this username or <code>InvalidAccount</code> if
     * login failed. NEVER returns <code>null</code>
     */
    private Account login0(String theUsername, String thePasswordObj,
                           String theToken) {

        if (isNotBlank(theUsername)) {
            Level l = isConnected() ? Level.INFO : Level.FINE;
            logIt(l, "Logging in with: " + theUsername + (theToken != null ?
                    (". token: " + theToken.length()) : "") + " to " + getServerString(), null);
        } else {
            logFine("Login without username");
        }

        synchronized (loginLock) {

            loggingIn.set(true);
            loginRefused.set(false);

            String prevUsername = username;
            String prevPasswordObf = passwordObf;

            try {
                username = theUsername;
                passwordObf = thePasswordObj;
                tokenSecret = theToken;

                if (!server.isConnected() || !hasCredentials()) {
                    setAnonAccount();
                    fireLogin(accountDetails);
                    return accountDetails.getAccount();
                }

                // Start: PF-102: Federated client login.
                if (isFederatedLogin() && !federatedLoginSuccess()) {
                    setAnonAccount();
                    fireLogin(accountDetails, false);
                    return accountDetails.getAccount();
                }
                // End: PF-102: Federated client login.

                saveLastKnowLogin(username, null);

                boolean loginOk = false;
                char[] pw = LoginUtil.deobfuscate(passwordObf);

                try {
                    if (isKerberosLogin()) {
                        byte[] serviceTicket = prepareKerberosLogin();
                        loginOk = securityService.login(username, serviceTicket);
                    } else if (isTokenLogin()) {
                        loginOk = securityService.login(tokenSecret);
                    } else if (isShibbolethLogin()) {
                        // PFC-2534: Start
                        try {
                            String currentIdP = ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.getValue(config);
                            boolean idpEqual = StringUtils.isEqual(lastIdPUsed, currentIdP);
                            boolean pwEqual = StringUtils.isEqual(prevPasswordObf, passwordObf);
                            boolean unEqual = StringUtils.isEqual(prevUsername, username);
                            if (shibbolethUnauthRetriesSkip != 0 && unEqual && pwEqual && idpEqual) {
                                shibbolethUnauthRetriesSkip--;
                                if (isFine()) {
                                    logFine("Skipping login another " + shibbolethUnauthRetriesSkip + " times");
                                }
                                setAnonAccount();
                                return accountDetails.getAccount();
                            }

                            lastIdPUsed = currentIdP;
                            shibbolethUnauthRetriesSkip = 0;
                        } catch (RuntimeException e) {
                            logWarning("An error occured skipping shibboleth login: " + e);
                        }
                        // PFC-2534: End

                        boolean externalUser = prepareShibbolethLogin(username, pw,
                                (prevUsername != null && !prevUsername.equals(username))
                                        || (prevPasswordObf != null && !prevPasswordObf.equals(passwordObf)));
                        if (externalUser) {
                            loginOk = securityService.login(username, pw);
                        } else if (shibUsername != null && shibToken != null) {
                            loginOk = securityService.login(shibUsername, Util.toCharArray(shibToken));
                        } else {
                            logWarning("Neither Shibboleth nor external login possible!");
                        }
                    } else {
                        loginOk = securityService.login(username, pw);
                    }

                    lastLoginSuccessful.set(loginOk);

                    loginExecuted.set(true);
                } catch (RemoteCallException e) {
                    if (e.getCause() instanceof NoSuchMethodException) {
                        // Old server version (Pre 1.5.0 or older)
                        // Try it the old fashioned way
                        logSevere("Client incompatible with server: Server version too old");
                    }
                    // Rethrow
                    throw e;
                } finally {
                    LoginUtil.clear(pw);
                }

                if (!loginOk) {
                    logWarning("Login to " + server + " (" + theUsername + ") failed!");
                    loginRefused.set(true);
                    setAnonAccount();
                    fireLogin(accountDetails, false);
                    return accountDetails.getAccount();
                }
                AccountDetails newAccountDetails = securityService.getAccountDetails();
                logInfo("Login to " + server.getReconnectAddress() + " (" + theUsername + ") result: "
                        + newAccountDetails);
                if (newAccountDetails != null) {
                    accountDetails = newAccountDetails;
                    if (updateConfig) {
                        boolean configChanged;
                        if (accountDetails.getAccount().getServer() != null) {
                            configChanged = setServerWebURLInConfig(accountDetails
                                    .getAccount().getServer().getWebUrl());
                            configChanged = setServerHTTPTunnelURLInConfig(accountDetails
                                    .getAccount().getServer().getHTTPTunnelUrl())
                                    || configChanged;
                        } else {
                            configChanged = setServerWebURLInConfig(null);
                            configChanged = setServerHTTPTunnelURLInConfig(null)
                                    || configChanged;
                        }
                        if (configChanged) {
                            getController().saveConfig();
                        }
                    }
                    // PFC-2548
                    if (isKeepLoggedIn()) {
                        boolean renew = renewLoginToken && isTokenDueForRenewal(tokenSecret);
                        if (StringUtils.isBlank(tokenSecret) || renew) {
                            String newTokenSecret = requestAndSaveToken();
                            if (isNotBlank(newTokenSecret) && !Token.isExpired(newTokenSecret)) {
                                tokenReceived(tokenSecret, newTokenSecret);
                                tokenSecret = newTokenSecret;
                                passwordObf = null;
                                ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(config, tokenSecret);
                            } else if (StringUtils.isBlank(tokenSecret)) {
                                ConfigurationEntry.SERVER_CONNECT_TOKEN.removeValue(config);
                            }
                        }
                        if (StringUtils.isBlank(username)) {
                            username = accountDetails.getAccount().getUsername();
                        }
                        saveLastKnowLogin(username, passwordObf);
                    } else {
                        saveLastKnowLogin(username, null);
                    }

                    if (isTokenDueForRenewal(getWebDAVToken())) {
                        String newWebDAVToken = requestWebDAVToken();
                        if (isNotBlank(newWebDAVToken) && !Token.isExpired(newWebDAVToken)) {
                            tokenReceived(getWebDAVToken(), newWebDAVToken);
                            webdavToken = newWebDAVToken;
                            ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.setValue(config, webdavToken);
                        } else if (Token.isExpired(getWebDAVToken())) {
                            webdavToken = null;
                            ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.removeValue(config);
                        }
                    }

                    // Fire login success
                    loggingIn.set(false);
                    fireLogin(accountDetails);

                    getController().getIOProvider().startIO(() -> {
                        // Also switches server
                        updateLocalSettings(accountDetails);

                        if (PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
                            String webDAVURL = getWebURL(Constants.WEBDAV_URI, false);
                            char letterChar = getController().getDistribution().getBinaryName().charAt(0);
                            if (!WinUtils.isWebDAVAlreadyMapped(this, letterChar)) {
                                WinUtils.mountWebDAV(this, letterChar, webDAVURL);
                            }
                        }
                    });
                } else {
                    setAnonAccount();
                    fireLogin(accountDetails, false);
                }
                return accountDetails.getAccount();
            } catch (Exception e) {
                if (!(e instanceof IdPMissingException)) {
                    logWarning("Unable to login: " + e);
                    if (e instanceof RuntimeException) {
                        logWarning(e);
                    }
                }
                if (isShibbolethLogin()) {
                    // PFC-2534: Start
//                    username = prevUsername;
//                    passwordObf = prevPasswordObf;
                    // PFC-2534: End
                    saveLastKnowLogin(username, passwordObf);
                }
                lastLoginSuccessful.set(false);
                setAnonAccount();
                fireLogin(accountDetails, false);
                return accountDetails.getAccount();
            } finally {
                loggingIn.set(false);
            }
        }
    }

    /**
     * INT-1829: The server caps token lifetimes (server admins: 24 hours) and caps tokens from before on use. A token
     * close to its end or from before the cap is replaced at login, so a client keeps working without a password.
     */
    private boolean isTokenDueForRenewal(String token) {
        Long lifetime = token != null ? receivedTokenLifetimes.get(token) : null;
        long renewBefore = lifetime != null ? Math.min(TOKEN_RENEW_BEFORE_MS, lifetime / 2) : TOKEN_RENEW_BEFORE_MS;
        return Token.isDueForRenewal(token, renewBefore, serverCapsTokens ? TOKEN_MAX_MS : Long.MAX_VALUE);
    }

    private void tokenReceived(String oldToken, String newToken) {
        long lifetime = Token.getValidTo(newToken) - System.currentTimeMillis();
        if (lifetime > TOKEN_MAX_MS) {
            serverCapsTokens = false;
        }
        if (oldToken != null) {
            receivedTokenLifetimes.remove(oldToken);
        }
        receivedTokenLifetimes.put(newToken, lifetime);
    }

    /**
     * @return the token or null if not possible/supported
     */
    private String requestAndSaveToken() {
        try {
            String tokenSecret = securityService.requestToken();
            if (isNotBlank(tokenSecret)) {
                logInfo("Received token for client");
                return tokenSecret;
            } else {
                logWarning("Token generation disabled by server");
            }
        } catch (RemoteCallException e) {
            if (e.getCause() instanceof NoSuchMethodException) {
                logWarning("Token generation not supported by server");
            } else {
                logWarning("Unable to retrieve token for this device: " + e);
            }
        } catch (Exception e) {
            logWarning("Unable to retrieve token for this device: " + e);
        }
        return null;
    }

    /**
     * @return the WebDAV token or null if not possible/supported
     */
    private String requestWebDAVToken() {
        try {
            String tokenSecret = securityService.requestWebDAVToken();
            if (isNotBlank(tokenSecret)) {
                logInfo("Received WebDAV token for client");
                return tokenSecret;
            } else {
                logWarning("WebDAV token generation disabled by server");
            }
        } catch (RemoteCallException e) {
            if (e.getCause() instanceof NoSuchMethodException) {
                logWarning("WebDAV token generation not supported by server");
            } else if (e.getCause() instanceof ConnectionException) {
                logFine("Disconnected while retrieving WebDAV token for this device: " + e);
            } else {
                logWarning("Unable to retrieve WebDAV token for this device: " + e);
            }
        } catch (Exception e) {
            logWarning("Unable to retrieve WebDAV token for this device: " + e);
        }
        return null;
    }

    private boolean hasUsername() {
        return isNotBlank(username);
    }

    /**
     * @return true if this server client contains sufficient credential
     * information to justify an login attempt.
     */
    private boolean hasCredentials() {
        return isNotBlank(passwordObf) || isTokenLogin()
                || isKerberosLogin();
    }

    public boolean isTokenLogin() {
        return isNotBlank(tokenSecret)
                && StringUtils.isBlank(passwordObf);
    }

    private boolean isKerberosLogin() {
        return ConfigurationEntry.KERBEROS_SSO_ENABLED
                .getValueBoolean(config)
                && StringUtils.isBlank(passwordObf) && !isTokenLogin();
    }

    private boolean isShibbolethLogin() {
        return ConfigurationEntry.SERVER_IDP_DISCO_FEED_URL
                .hasNonBlankValue(config);
    }

    private byte[] prepareKerberosLogin() {
        try {
            Path outputFile = Controller.getTempFilesLocation().resolve(
                    "login.conf");

            if (Files.notExists(outputFile)) {
                InputStream configFile = Thread.currentThread()
                        .getContextClassLoader()
                        .getResourceAsStream("kerberos/login.conf");
                PathUtils.copyFromStreamToFile(configFile, outputFile);
            }

            System.setProperty("java.security.auth.login.config", outputFile
                    .toAbsolutePath().toString());

            System
                    .setProperty("java.security.krb5.realm",
                            ConfigurationEntry.KERBEROS_SSO_REALM
                                    .getValue(config));
            String kdc = ConfigurationEntry.KERBEROS_SSO_KDC
                    .getValue(config);
            System.setProperty("java.security.krb5.kdc", kdc);

            LoginContext lc = new LoginContext("SignedOnUserLoginContext",
                    new TextCallbackHandler());
            lc.login();
            Subject clientSubject = lc.getSubject();

            username = clientSubject.getPrincipals().iterator().next()
                    .getName();
            return Subject.doAs(clientSubject, new ServiceTicketGenerator());
        } catch (Exception e) {
            logWarning("Unable to login: " + e);
            return null;
        } finally {
            loggingIn.set(false);
        }
    }

    public boolean isAllowedToRemoveFolders() {
        return !ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
                .getValueBoolean(config)
                || getAccount().hasPermission(FolderRemovePermission.INSTANCE);
    }

    public boolean isAllowedToCreateFolders() {
        if (getAccount().getOSSubscription().getStorageSize() <= 0) {
            return false;
        }
        if (ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
                .getValueBoolean(config)
                && !getAccount().hasPermission(FolderCreatePermission.INSTANCE)) {
            return false;
        }
        if (accountDetails != null) {
            return !accountDetails.needsToAgreeToS();
        }
        return true;
    }

    /**
     * Prepare login information for shibboleth environment.
     *
     * @param username
     * @param thePassword
     * @param userChanged
     * @return True if the user should login as external user, false if
     * shibboleth is used.
     */
    private boolean prepareShibbolethLogin(String username, char[] thePassword, boolean userChanged) {
        String idpURLString = getAndReloadLastConnectedECP();

        if (StringUtils.isBlank(idpURLString)) {
            shibUsername = null;
            shibToken = null;
            throw new IdPMissingException();
        } else if (userChanged) {
            shibUsername = null;
            shibToken = null;
        } else if (SAML_EXTERNAL_NON_SAML_USERS.equals(idpURLString)) {
            return true;
        }

        boolean tokenIsValid = false;
        try {
            tokenIsValid = shibToken != null
                    && shibToken.contains(":")
                    && System.currentTimeMillis() <= Long.valueOf(shibToken
                    .substring(shibToken.indexOf(':') + 1, shibToken.length()));
        } catch (Exception e) {
            logFine("Unusable Shibboleth Token: " + shibToken);
            shibUsername = null;
            shibToken = null;
        }
        if (StringUtils.isBlank(shibUsername) || StringUtils.isBlank(shibToken)
                || !tokenIsValid) {
            String spURL = getWebURL(Constants.LOGIN_SHIBBOLETH_CLIENT_URI
                    + '/' + getController().getMySelf().getId(), false);
            URI spURI;
            try {
                spURI = new URI(spURL);
            } catch (URISyntaxException e) {
                shibUsername = null;
                shibToken = null;
                // Should not happen
                throw new RuntimeException(
                        "Unable to resolve service provider URL: " + spURL + ". "
                                + e);
            }

            URI idpURI;
            try {
                idpURI = new URI(idpURLString);
            } catch (Exception e) {
                shibUsername = null;
                shibToken = null;
                // Should not happen
                throw new RuntimeException(
                        "Unable to resolve identity provider URL: "
                                + ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP
                                .getValue(config) + ". " + e);
            }

            HttpClientBuilder builder = Util
                    .createHttpClientBuilder(getController());
            String proxyUsername = ConfigurationEntry.HTTP_PROXY_USERNAME
                    .getValue(getController());
            String proxyPassword = Util.toString(
                    LoginUtil.deobfuscate(ConfigurationEntry.HTTP_PROXY_PASSWORD
                            .getValue(getController())));
            ECPAuthenticator auth = new ECPAuthenticator(builder, username,
                    new String(thePassword), idpURI, spURI, proxyUsername,
                    proxyPassword);
            String[] result;
            try {
                result = auth.authenticate();
                shibUsername = result[0];
                shibToken = result[1];
            } catch (ECPUnauthorizedException e) {
                shibbolethUnauthRetriesSkip = ConfigurationEntry.SERVER_LOGIN_SKIP_RETRY
                        .getValueInt(config);
                shibUsername = null;
                shibToken = null;
                throw new SecurityException(e);
            } catch (ECPAuthenticationException e) {
                shibUsername = null;
                shibToken = null;
                throw new SecurityException(e);
            } catch (RuntimeException e) {
                shibUsername = null;
                shibToken = null;
                logWarning(e.getMessage() + ": Fallback to external login.", e);
            }
        }

        return false;
    }

    private String getAndReloadLastConnectedECP() {
        String ecpURL = ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.getValue(config);
        String entityID = ConfigurationEntry.SERVER_IDP_LAST_CONNECTED.getValue(config);
        String externalNames = ConfigurationEntry.SERVER_IDP_EXTERNAL_NAMES.getValue(config);

        if (StringUtils.isBlank(entityID)) {
            // No entity ID given, using existing one.
            return ecpURL;
        } else if (SAML_EXTERNAL_NON_SAML_USERS.equals(entityID)
                || (isNotBlank(externalNames) && externalNames.contains(entityID)))
        {
            return ecpURL;
        }
        try {
            String idpLookupURL = ConfigurationEntry.SERVER_WEB_URL
                    .getValue(getController())
                    + "/api/idpd?entityID="
                    + URLEncoder.encode(entityID, Convert.UTF8.toString());

            HttpGet getBindingURL = new HttpGet(idpLookupURL);
            // PFC-2669:
            HttpClientBuilder builder = Util
                    .createHttpClientBuilder(getController());
            HttpClient client = builder.build();

            HttpResponse httpResponse = client.execute(getBindingURL);
            ecpURL = EntityUtils.toString(httpResponse.getEntity());
            if (!Util.equals(ecpURL, ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.getValue(config))) {
                ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.setValue(config, ecpURL);
                getController().saveConfig();
            }
        } catch (IOException e1) {
            logWarning("Could not retrieve new ECP URL for entity ID " + entityID + ". " + e1);
        }
        return ecpURL;
    }

    private void findAlternativeServer() {
        if (!allowServerChange) {
            return;
        }
        if (getMySelf().isServer()) {
            // Don't
            return;
        }
        if (getController().isShuttingDown() || !getController().isStarted()) {
            return;
        }
        if (isFine()) {
            logFine("findAlternativeServer: " + servers);
        }
        List<Member> serversCopy = new ArrayList<>(servers);
        Collections.shuffle(serversCopy);
        for (Member server : serversCopy) {
            boolean wasConnected = server.isConnected();
            if (!wasConnected) {
                server.markForImmediateConnect();
            }
            Waiter w = new Waiter(500);
            while (w.isTimeout() && !server.isConnected()) {
                w.waitABit();
            }
            if (server.isConnected()) {
                if (!server.equals(this.server)) {
                    logInfo("Switching to new server: " + server);
                    try {
                        setServer(server, allowServerChange);
                        // PFC-2676: announce the new primary server. Also when it was already connected: its
                        // handshake ran while it was not the primary, so nobody announced it - no status update,
                        // no login wizard (first start against a cluster whose configured server is not reachable).
                        primaryServerConnected(server);
                        break;
                    } catch (Exception e) {
                        logWarning("Unable to switch server to "
                                + server.getNick() + ". Searching for new..." + e);
                    }
                }
            }
        }
    }

    /**
     * Load a new configuration from URL configURL
     *
     * @param configURL
     */
    public void loadConfigURL(String configURL) {
        Reject.ifBlank(configURL, "configURL");
        try {
            // load the configuration from the url ...
            Properties props = ConfigurationLoader
                    .loadPreConfiguration(configURL.trim());

            ConfigurationLoader.merge(props, getController());
            String networkID = (String) props.get(ConfigurationEntry.NETWORK_ID
                    .getConfigKey());
            String name = (String) props.get(ConfigurationEntry.SERVER_NAME
                    .getConfigKey());
            String host = (String) props.get(ConfigurationEntry.SERVER_HOST
                    .getConfigKey());
            String nodeId = (String) props.get(ConfigurationEntry.SERVER_NODEID
                    .getConfigKey());
            String tunnelURL = (String) props
                    .get(ConfigurationEntry.SERVER_HTTP_TUNNEL_RPC_URL
                            .getConfigKey());
            String webURL = (String) props
                    .get(ConfigurationEntry.SERVER_WEB_URL.getConfigKey());

            logInfo("Loaded " + props.size() + " config entries from " + configURL + " network ID: " + networkID);
            if (StringUtils.isBlank(host)) {
                throw new IOException("Hostname not found");
            }

            String oldNetworkID = getController().getMySelf().getInfo().networkId;
            if (isNotBlank(networkID)) {
                getController().getMySelf().getInfo().networkId = networkID;
            } else {
                getController().getMySelf().getInfo().networkId = ConfigurationEntry.NETWORK_ID
                        .getDefaultValue();
            }

            // PF-102: In federation the networkID must always be set to 'ANY':
            String newNetworkID;
            if (isFederatedLogin()) {
                newNetworkID = Constants.NETWORK_ID_ANY;
            } else {
                newNetworkID = getController().getMySelf().getInfo().networkId;
            }

            boolean networkIDChanged = !Util.equals(oldNetworkID, newNetworkID);
            if (networkIDChanged) {
                getController().getNodeManager().shutdown();
            }

            init(getController(), config, name, host, nodeId, allowServerChange,
                    updateConfig);

            // Store in config
            setServerWebURLInConfig(webURL);
            setServerHTTPTunnelURLInConfig(tunnelURL);
            setServerInConfig(getServer().getInfo());

            ConfigurationEntry.NETWORK_ID.setValue(config, newNetworkID);
            ConfigurationEntry.CONFIG_URL.setValue(config, configURL);

            getController().saveConfig();
            loadServerNodes();

            if (networkIDChanged) {
                getController().getNodeManager().start();
            }

            connectHostingServers(true);

        } catch (Exception e) {
            logWarning("Could not load connection infos from " + configURL
                    + ": " + e.getMessage());
        }
    }

    /**
     * Load all known (cluster) server nodes and their public keys.
     */
    public void loadServerNodes() {
        if (!ConfigurationEntry.SERVER_LOAD_NODES.getValueBoolean(getController())) {
            return;
        }
        String serverNodesURL = getWebURL(SERVER_NODES_URI, false);
        String serverPublicKeysURL = getWebURL(SERVER_PUBLIC_KEYS_URI, false);
        NodeList list = null;
        if (isNotBlank(serverNodesURL)) {
            try {
                list = loadNodesFrom(new URL(serverNodesURL));
            } catch (MalformedURLException e) {
                logWarning(e.toString());
            }
        }
        // INT-1991: Keys only for the servers of the node list just loaded from the same server
        if (isNotBlank(serverPublicKeysURL) && list != null) {
            // Check cache:
            boolean useCache = true;
            for (MemberInfo snInfo : list.getServersSet()) {
                Boolean hasKey = cachedServerPublicKey.getValidEntry(snInfo);
                useCache &= hasKey != null && hasKey;
                if (snInfo.getConnectAddress() == null) {
                    logWarning("Server has empty hostname: " + snInfo);
                }
            }
            if (!useCache) {
                try {
                    loadPublicKeysFrom(new URL(serverPublicKeysURL), list.getServersSet());
                } catch (Exception e) {
                    logWarning(e.toString(), e);
                }
            }
        }
    }

    /**
     * Loads members from url and adds them. Also removes unsets all servers,
     * except primary server.
     *
     * @param url
     */
    private NodeList loadNodesFrom(URL url) {
        try {
            NodeList nodeList = new NodeList();
            nodeList.load(url);

            logFine("I know " + nodeList.getServersSet().size()
                    + " servers from cluster @ " + url + " : "
                    + nodeList.getServersSet());

            if (processNodeList(nodeList)) {
                return nodeList;
            }
        } catch (IOException e) {
            logWarning("Unable to load servers from url '" + url + "'. "
                    + e.getMessage());
            logFiner("IOException", e);
        } catch (ClassCastException e) {
            logWarning("Illegal format of servers url '" + url);
            logFiner("ClassCastException", e);
        } catch (ClassNotFoundException e) {
            logWarning("Illegal format of servers files '" + url);
            logFiner("ClassNotFoundException", e);
        }
        return null;
    }

    private boolean processNodeList(NodeList nodeList) {
        getController().getNodeManager().queueNewNodes(nodeList.getNodeList().toArray(
                new MemberInfo[0]));

        for (MemberInfo friend : nodeList.getFriendsSet()) {
            Member node = friend.getNode(getController(), true);
            node.setFriend(true, null);
        }

        Collection<Member> newServers = new CopyOnWriteArrayList<>();
        for (MemberInfo server : nodeList.getServersSet()) {
            Member node = server.getNode(getController(), true);
            node.updateInfo(server, true);
            node.setServer(true);
            newServers.add(node);
            if (isInfo() && !servers.contains(node)) {
                logFine("Added server: " + node);
            }
        }
        for (Member server : servers) {
            if (!newServers.contains(server) && !isPrimaryServer(server)) {
                server.setServer(false);
                logFine("Removed server: " + server);
            }
        }
        servers = newServers;

        return !nodeList.isEmpty();
    }


    /**
     * Load the public keys of the servers from {@code url} and add them to the local key store.
     * <p>
     * INT-1991: Only over HTTPS with a validated certificate, only for the given servers, never replaces a known key
     * and never a key of a server of another service. Without, a server key is only taken on a connection to the
     * server, if the identity management accepts it.
     *
     * @param url
     * @param servers
     *            the servers of the node list just loaded from the same server
     * @return if the keys of all received servers are known now
     */
    boolean loadPublicKeysFrom(URL url, Set<MemberInfo> servers) {
        if (!"https".equalsIgnoreCase(url.getProtocol())
            || ConfigurationEntry.SECURITY_SSL_TRUST_ANY.getValueBoolean(getController()))
        {
            logFine(url + ": Not loading server keys without a validated HTTPS connection");
            return false;
        }
        Map<MemberInfo, PublicKey> newKeys;
        try (ObjectInputStream in = AllowListObjectInputFilter.open(url.openStream(), url.toString(),
            AllowListObjectInputFilter.MAX_BYTES, PUBLIC_KEYS_CLASSES))
        {
            newKeys = newServerKeys(in.readObject(), servers, this::getKnownServerKey, url.toString());
        } catch (FileNotFoundException e) {
            logInfo("Unable to load public keys from " + url.toString()
                    + ". Server does not support sending public keys.");
            return false;
        } catch (IOException | ClassCastException | ClassNotFoundException e) {
            logWarning(
                    "Unable to load public keys from " + url.toString() + ". " + e);
            return false;
        }

        boolean success = true;
        for (Map.Entry<MemberInfo, PublicKey> newKey : newKeys.entrySet()) {
            MemberInfo nodeInfo = newKey.getKey();
            if (isServerOfOtherService(nodeInfo)) {
                logWarning(nodeInfo + ": Refused public key from " + url + ", a server of another service");
                success = false;
            } else if (ProUtil.addNodeToKeyStore(getController(), nodeInfo, newKey.getValue())) {
                cachedServerPublicKey.put(nodeInfo, Boolean.TRUE);
            } else {
                cachedServerPublicKey.put(nodeInfo, Boolean.FALSE);
                success = false;
            }
        }
        return success;
    }

    /**
     * INT-1991: The new keys of {@code servers} in a key list received from {@code source}. A key for another node is
     * refused, a known key is kept.
     *
     * @param pkList
     *            the received list of pairs of node and key
     * @param knownKeys
     *            the known key of a node, or null
     * @throws ClassCastException
     *             if the list holds anything else than pairs of node and key, no key is taken then
     */
    static Map<MemberInfo, PublicKey> newServerKeys(Object pkList, Set<MemberInfo> servers,
        Function<MemberInfo, PublicKey> knownKeys, String source)
    {
        List<?> keys = (List<?>) pkList;
        for (Object element : keys) {
            Pair<?, ?> key = (Pair<?, ?>) element;
            if (!(key.getFirst() instanceof MemberInfo) || !(key.getSecond() instanceof PublicKey)) {
                throw new ClassCastException("No server key: " + key);
            }
        }
        if (LOG.isLoggable(Level.FINE)) {
            LOG.fine("Received " + keys.size() + " server keys from cluster @ " + source);
        }
        Map<MemberInfo, PublicKey> newKeys = new HashMap<>();
        for (Object element : keys) {
            Pair<?, ?> key = (Pair<?, ?>) element;
            MemberInfo nodeInfo = (MemberInfo) key.getFirst();
            PublicKey publicKey = (PublicKey) key.getSecond();
            if (!servers.contains(nodeInfo)) {
                LOG.warning(nodeInfo + ": Refused public key from " + source + ", not a server of its node list");
                continue;
            }
            PublicKey knownKey = knownKeys.apply(nodeInfo);
            if (knownKey == null) {
                newKeys.put(nodeInfo, publicKey);
            } else if (!knownKey.equals(publicKey)) {
                LOG.warning(nodeInfo + ": Kept known public key, " + source + " sent a different one");
            }
        }
        return newKeys;
    }

    private PublicKey getKnownServerKey(MemberInfo nodeInfo) {
        PublicKey knownKey = ProUtil.getPublicKey(getController(), nodeInfo);
        if (knownKey != null) {
            cachedServerPublicKey.put(nodeInfo, Boolean.TRUE);
        }
        return knownKey;
    }

    /**
     * INT-1991: If the node is a server of the primary service or of another federated service than this one.
     */
    private boolean isServerOfOtherService(MemberInfo nodeInfo) {
        ServerClient primary = getController().getOSClient();
        Member node = nodeInfo.getNode(getController(), false);
        if (primary == null || primary == this || node == null) {
            return false;
        }
        if (primary.isClusterServer(node)) {
            return true;
        }
        for (ServerClient child : primary.getChildClients().values()) {
            if (child != this && child.isClusterServer(node)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Are we currently logging in?
     *
     * @return
     */
    public boolean isLoggingIn() {
        return loggingIn.get();
    }

    /**
     * PFC-3665: whether the server refused the credentials of the last login (token or password), as opposed to a
     * connection error. The credentials stay saved: a server-side hiccup (database, LDAP) also arrives as refusal.
     */
    public boolean isLoginRefused() {
        return loginRefused.get();
    }

    /**
     * Blocks until the current login attempt has finished.
     */
    public void waitForLoginComplete() {
        synchronized (loginLock) {
        }
    }

    /**
     * @return true if the last attempt to login to the online storage was ok.
     * false if not or no login tried yet.
     */
    public boolean isLoggedIn() {
        return getAccount() != null && getAccount().isValid();
    }

    /**
     * @return true if once a login call to the server was successfully executed.
     */
    public boolean isLoginExecuted() {
        return loginExecuted.get();
    }

    /**
     * @return the username that is set for login.
     */
    public String getUsername() {
        return username;
    }

    /**
     * @return true if the currently set password is empty.
     */
    public boolean isPasswordEmpty() {
        return StringUtils.isBlank(passwordObf);
    }

    /**
     * @return true if the password is empty and Single Sign-on via Kerberos is
     * disabled.
     */
    public boolean isPasswordRequired() {
        return !hasCredentials();
    }

    /**
     * ATTENTION: Make sure the returned char array is purged/cleared as soon as
     * possible with {@link LoginUtil#clear(char[])}
     *
     * @return the password that is set for login.
     */
    public char[] getPassword() {
        return LoginUtil.deobfuscate(passwordObf);
    }

    /**
     * Get WebDAV token
     *
     * @return Token secret
     */
    public String getWebDAVToken() {
        return webdavToken;
    }

    public String getDeviceToken() {
        return tokenSecret;
    }

    /**
     * PFC-3643: loads the avatar image of an account. Authenticates with the WebDAV token from the login only; without
     * one the load is skipped. Must be called off the EDT.
     *
     * @return the image, or {@code null} without a WebDAV token, without a web URL or on any non-200 response.
     */
    public BufferedImage loadAvatar(AccountInfo aInfo) throws IOException {
        String url = aInfo != null ? getAvatarURL(aInfo, true) : null;
        String authorization = getAvatarAuthorization();
        if (url == null || authorization == null) {
            return null;
        }
        HttpURLConnection con = openAvatarConnection(url, "GET", 10_000, authorization);
        try {
            int code = con.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                logFine(aInfo + ": Avatar not loaded, HTTP " + code);
                return null;
            }
            try (InputStream in = con.getInputStream()) {
                return javax.imageio.ImageIO.read(in);
            }
        } finally {
            con.disconnect();
        }
    }

    /**
     * The {@code Authorization} header for the avatar endpoint: the WebDAV token from the login as {@code Bearer}.
     * The device token is bound to this node and only valid on the P2P connection - over HTTP the server answers 403.
     * Never mints a token, never sends the password.
     *
     * @return the header value, or {@code null} without a valid WebDAV token.
     */
    private String getAvatarAuthorization() {
        String token = webdavToken;
        return StringUtils.isNotBlank(token) && !Token.isExpired(token) ? "Bearer " + token : null;
    }

    /** Redirects are not followed: HttpURLConnection would re-send the Authorization header to the redirect host. */
    private static HttpURLConnection openAvatarConnection(String url, String method, int readTimeout,
        String authorization) throws IOException
    {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setRequestMethod(method);
        con.setInstanceFollowRedirects(false);
        con.setConnectTimeout(10_000);
        con.setReadTimeout(readTimeout);
        con.setRequestProperty("Authorization", authorization);
        return con;
    }

    /**
     * ATTENTION: This password must not be used for long. It cannot be
     * purged/cleared from memory.
     *
     * @return the password used in CLEAR TEXT.
     */
    public String getPasswordClearText() {
        if (isTokenLogin()) {
            logWarning(
                    "Token based authentication doesn't allow clear text passwords",
                    new StackDump());
        }
        char[] pw = LoginUtil.deobfuscate(passwordObf);
        String txt = Util.toString(pw);
        LoginUtil.clear(pw);
        return txt;
    }

    /**
     * @return the {@link AccountInfo} for the logged in account. or null if not
     * logged in.
     */
    public AccountInfo getAccountInfo() {
        Account a = getAccount();
        return a != null && a.isValid() ? a.createInfo() : null;
    }

    /**
     * @return the user/account of the last login.
     */
    public Account getAccount() {
        return accountDetails != null ? accountDetails.getAccount() : null;
    }

    public AccountDetails getAccountDetails() {
        return accountDetails;
    }

    /**
     * Re-loads the account details from server. Should be done if it's likely
     * that currently logged in account has changed.
     *
     * @return the new account details
     */
    public void refreshAccountDetails(boolean refreshChildClients) {
        try {
            refreshAccountDetails();
        } catch (RemoteCallException e) {
            logWarning("Unable to refresh account details from " + getServerString() + ". " + e);
            logFiner(e);
        }
        if (refreshChildClients) {
            for (ServerClient childClient : childClients.values()) {
                try {
                    if (childClient.isConnected()) {
                        childClient.refreshAccountDetails(false);
                    }
                } catch (RemoteCallException e) {
                    logWarning("Unable to refresh account details from " + getServerString() + ". " + e);
                    logFiner(e);
                }
            }
        }
    }

    /**
     * Re-loads the account details from server. Should be done if it's likely
     * that currently logged in account has changed.
     *
     * @return the new account details
     */
    public AccountDetails refreshAccountDetails() {
        AccountDetails newDetails = securityService.getAccountDetails();
        if (newDetails != null) {
            accountDetails = newDetails;
            fireAccountUpdates(accountDetails);
            updateLocalSettings(accountDetails);
        } else {
            setAnonAccount();
            fireLogin(accountDetails, false);
        }
        if (isFine()) {
            logFine("Refreshed " + accountDetails);
        }
        return accountDetails;
    }

    private void updateLocalSettings(AccountDetails ad) {
        Account a = ad.getAccount();
        updateServer(a);
        updateFriendsList(a);
        if (updateFolders) {
            getController().getFolderRepository().updateFolders(ad);
        }
        scheduleConnectHostingServers();

        // PFC-2455 / PFC-2745: Spawn additional Clients
        if (!a.getTokens().isEmpty() && !getMySelf().isServer()) {
            getController().getNodeManager().setNetworkId(Constants.NETWORK_ID_ANY);
        }
        updateChildClients(a);
    }

    private volatile boolean spawnRetrying = false;

    private void updateChildClients(Account a) {
        synchronized (childClients) {
            Map<ServerInfo, ServerClient> ununsed = new HashMap<>(childClients);
            for (ServerInfo fedService : a.getTokens().keySet()) {
                String token = a.getToken(fedService);
                if (Token.isExpired(token)) {
                    continue;
                }
                if (childClients.containsKey(fedService)) {
                    ServerClient client = childClients.get(fedService);
                    ununsed.remove(fedService);
                    if (!token.equals(client.getDeviceToken())) {
                        logInfo("Using new token for " + fedService);
                        ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(client.config, token);
                        client.login(token);
                    }
                    continue;
                }
                if (isFine()) {
                    logFine("Starting connect to " + fedService);
                }
                ServerClient client = createNewFedClient(fedService, token);
                if (client == null) {
                    if (!spawnRetrying) {
                        spawnRetrying = true;
                        getController().schedule(() -> {
                            if (!getAccount().equals(a)) {
                                return;
                            }
                            logInfo("Retry connection to federated services");
                            spawnRetrying = false;
                            updateChildClients(a);
                        }, 1000L * Constants.HOSTING_FOLDERS_REQUEST_INTERVAL);
                    }
                    // Error
                    return;
                }
                client.loadServerNodes();
                client.start();
                childClients.put(fedService, client);
                ununsed.remove(fedService);
                fireChildClientSpawned(client);
                client.loginWithLastKnown();
            }
            for (ServerInfo unusedService: ununsed.keySet()) {
                ServerClient client = ununsed.get(unusedService);
                if (isInfo()) {
                    logInfo("Logging out from " + client.getServer());
                }
                try {
                    client.logout();
                } catch (RuntimeException e) {
                    logWarning("Unable to logout from " + client.getServer() + ". " + e);
                }
                childClients.remove(unusedService);
            }
        }
    }

    private ServerClient createNewFedClient(ServerInfo serviceInfo, String token) {
        Reject.ifNull(serviceInfo, "Service is null");
        Reject.ifBlank(token, "Token missing");
        String defaultConfigURL = serviceInfo.getURL(ConfigurationLoader.DEFAULT_PROPERTIES_URI);
        try {
            Properties config = ConfigurationLoader
                    .loadPreConfiguration(defaultConfigURL);
            if (isNotBlank(getUsername())) {
                ConfigurationEntry.SERVER_CONNECT_USERNAME.setValue(config, getUsername());
            }
            ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(config, token);
            ConfigurationEntry.SERVER_FEDERATED_LOGIN.setValue(config, false);
            ServerClient client = new ServerClient(getController(), config);
            client.updateFolders = false;
            client.renewLoginToken = false;
            return client;
        } catch (IOException e) {
            logWarning("Unable to connect to " + serviceInfo + ". " + e);
            return null;
        }
    }

    private void updateServer(Account a) {
        // Possible switch to new server
        final ServerInfo targetServer = a.getServer();
        if (targetServer == null || !allowServerChange || targetServer.isFederatedService()) {
            return;
        }
        // Not hosted on the server we just have logged into.
        boolean changeServer = !server.getInfo().equals(targetServer.getNode());
        if (!changeServer) {
            return;
        }
        final Member targetServerNode = targetServer.getNode().getNode(
                getController(), true);
        boolean checked = currentlyHammeringServers()
                || !targetServerNode.isConnected();
        if (!checked) {
            logInfo("Switching from " + server.getNick() + " to "
                    + targetServerNode.getNick());
            changeToServer(targetServer);
        } else {
            if (currentlyHammeringServers()) {
                logInfo("Switching from " + server.getNick() + " to "
                        + targetServerNode.getNick() + " in " + HAMMER_DELAY / 1000
                        + "s");
            } else {
                logInfo("Switching from " + server.getNick() + " to "
                        + targetServerNode.getNick() + " after connect");
                targetServerNode.markForImmediateConnect();
            }

            Waiter w = new Waiter(HAMMER_DELAY);
            while (!w.isTimeout()) {
                try {
                    w.waitABit();
                } catch (Exception e) {
                    return; // Interrupted
                }
                if (!currentlyHammeringServers()
                        && targetServerNode.isConnected()) {
                    break;
                }
            }
        }

        if (checked) {
            getController().getIOProvider().startIO(new Runnable() {
                @Override
                public void run() {
                    if (!targetServerNode.isConnected()) {
                        if (!isConnected()) {
                            logWarning("Unable to connect to server: "
                                    + targetServerNode.getNick()
                                    + ". Searching for alternatives...");
                            findAlternativeServer();
                        }
                    } else {
                        boolean changeServer = !server.getInfo().equals(
                                targetServer.getNode());
                        if (changeServer) {
                            changeToServer(targetServer);
                        }
                    }
                }
            });
        }
    }

    private void updateFriendsList(Account a) {
        for (MemberInfo nodeInfo : a.getDevices()) {
            Member node = nodeInfo.getNode(getController(), true);
            if (!node.isFriend()) {
                node.setFriend(true, null);
            }
        }
    }

    // Services ***************************************************************

    public <T> T getService(Class<T> serviceInterface) {
        return RemoteServiceStubFactory.createRemoteStub(getController(),
                serviceInterface, server, throwableHandler);
    }

    public SecurityService getSecurityService() {
        return securityService;
    }

    public SecurityService getSecurityService(FolderInfo folderInfo) {
        Member serverNode = findConnectedServerFor(folderInfo);
        if (serverNode == null) {
            // Fallback:
            return securityService;
        }
        return RemoteServiceStubFactory.createRemoteStub(getController(), SecurityService.class, serverNode, throwableHandler);
    }

    public AccountService getAccountService() {
        return userService;
    }

    public FolderService getFolderService() {
        return folderService;
    }

    public FolderService getFolderService(FolderInfo folderInfo) {
        Member serverNode = findConnectedServerFor(folderInfo);
        if (serverNode == null) {
            if (isFine()) {
                logFine(folderInfo + ": getFolderService: no connected server found");
            }
            // Fallback:
            return folderService;
        }
        if (isFine()) {
            logFine(folderInfo + ": getFolderService: connected to " + serverNode);
        }
        return RemoteServiceStubFactory.createRemoteStub(getController(), FolderService.class, serverNode, throwableHandler);
    }

    private Member findConnectedServerFor(FolderInfo folderInfo) {
        for (Member serverNode : getController().getNodeManager().getNodesAsCollection()) {
            if (!serverNode.isServer() || !serverNode.isCompletelyConnected()) {
                continue;
            }
            Folder folder = folderInfo.getFolder(getController());
            boolean serverOnFolder = folder != null && folder.hasMember(serverNode);
            if (serverOnFolder || serverNode.hasCompleteFileListFor(folderInfo)) {
                return serverNode;
            }
            if (serverNode.getLastFolderList() != null && serverNode.getLastFolderList().contains(folderInfo)) {
                return serverNode;
            }
        }
        return null;
    }

    // Conviniece *************************************************************

    /**
     * @return the joined folders by the Server.
     */
    public List<Folder> getJoinedCloudFolders() {
        List<Folder> mirroredFolders = new ArrayList<Folder>();
        for (Folder folder : getController().getFolderRepository().getFolders()) {
            if (joinedByCloud(folder)) {
                mirroredFolders.add(folder);
            }
        }
        return mirroredFolders;
    }

    /**
     * @return a list of folder infos that are available on this account. These
     * folder may or may not be backed up by the Online Storage/Server.
     */
    public Collection<FolderInfo> getAccountFolders() {
        return getAccount().getFolders();
    }

    /**
     * @param folder the folder to check.
     * @return true if the cloud has joined the folder.
     */
    public boolean joinedByCloud(Folder folder) {
        // Only servers of this cloud count, connected or not, plus federated ones (PFC-3203). A server from a
        // copied folder database (another cloud) must not keep the folder from being backed up here.
        if (folder.hasMember(server)) {
            return true;
        }
        for (Member member : servers) {
            if (folder.hasMember(member)) {
                return true;
            }
        }
        for (Member member : folder.getMembersAsCollection()) {
            if (isClusterServer(member) || isFederatedServer(member)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param foInfo the folder to check.
     * @return true if any server has joined the folder.
     */
    public boolean joinedByServer(FolderInfo foInfo) {
        Folder folder = foInfo.getFolder(getController());
        if (folder != null) {
            return joinedByCloud(folder);
        }
        for (Member server0 : servers) {
            FolderList fList = server0.getLastFolderList();
            ConnectionHandler conHan = server0.getPeer();
            if (conHan != null && fList != null) {
                if (server0.getPeer().getMember().getProtocolVersion() < Identity.PROTOCOL_VERSION_112) {
                    if (fList.contains(foInfo, conHan.getMyMagicId())) {
                        return true;
                    }
                } else {
                    if (fList.contains(foInfo)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void scheduleConnectHostingServers() {
        boolean currentlyHammering = currentlyHammeringServers();
        if (currentlyHammering) {
            logWarning("Detected hammering of server/cluster. Throttling reconnect speed. Next try in "
                    + HAMMER_DELAY / 1000 + "s");
        }
        getController().schedule(new HostingServersConnector(),
                currentlyHammering ? HAMMER_DELAY : 1000L);
    }

    /**
     * Tries to connect hosting servers of our locally joined folders. Call this
     * when it is expected, that any of the locally joined folders is hosted on
     * another server. This method does NOT block, it instead schedules a
     * background task to retrieve and connect those servers.
     */
    private void connectHostingServers(boolean background) {
        if (!(isConnected() || isLoggingIn() || isLoggedIn())) {
            findAlternativeServer();
            return;
        }
        if (isFiner()) {
            logFiner("Connecting to cluster servers");
        }
        if (background) {
            getController().getIOProvider().startIO(() -> {
                retrieveAndConnectoClusterServers();
            });
        } else {
            retrieveAndConnectoClusterServers();
        }
    }

    private void retrieveAndConnectoClusterServers() {
        try {
            if (!isConnected()) {
                loadServerNodes();
                return;
            }

            if (!isLoggedIn()) {
                return;
            }

            Collection<FolderInfo> infos = getController().getFolderRepository().getJoinedFolderInfos();
            FolderInfo[] folders = infos.toArray(new FolderInfo[0]);
            Collection<MemberInfo> hostingServers;
            if (infos.size() < 1000) {
                hostingServers = getFolderService().getHostingServers(folders);
            } else {
                // TODO: Remove after major distribution of Version 17.5
                hostingServers = new ArrayList<>();
                for (Member serverNodeInfo : getServersInCluster()) {
                    hostingServers.add(serverNodeInfo.getInfo());
                }
            }

            if (isFine()) {
                logFine("Got " + hostingServers.size() + " servers for our "
                        + folders.length + " folders: " + hostingServers);
            }
            for (MemberInfo hostingServerInfo : hostingServers) {
                Member hostingServer = hostingServerInfo.getNode(getController(), false);
                if (hostingServer == null) {
                    // NEW server
                    loadServerNodes();
                    hostingServer = hostingServerInfo.getNode(getController(), false);
                    if (hostingServer == null) {
                        logWarning("Unable to retrieve new server certificate for " + hostingServerInfo);
                        hostingServer = hostingServerInfo.getNode(getController(), true);
                    }
                }
                hostingServer.updateInfo(hostingServerInfo);
                hostingServer.setServer(true);
                // Named by our server: part of this cloud, also before the node list arrived
                if (!servers.contains(hostingServer)) {
                    servers.add(hostingServer);
                }

                if (hostingServer.isConnected() || hostingServer.isConnecting()
                        || hostingServer.equals(server)) {
                    // Already connected / reconnecting
                    continue;
                }
                // Connect now
                hostingServer.markForImmediateConnect();
            }
        } catch (Exception e) {
            logWarning("Unable to retrieve servers of cluster." + e);
        }
    }

    /**
     * Saves the infos of the server into the config properties. Does not save
     * the config file.
     *
     * @param newServer
     */
    public void setServerInConfig(MemberInfo newServer) {
        Reject.ifNull(newServer, "Server is null");

        ConfigurationEntry.SERVER_NAME
                .setValue(config, newServer.nick);
        // This probably causes a reverse lookup of the IP.
        String serverHost = newServer.getConnectAddress().getHostName();
        if (newServer.getConnectAddress().getPort() != ConnectionListener.DEFAULT_PORT) {
            serverHost += ':';
            serverHost += newServer.getConnectAddress().getPort();
        }
        ConfigurationEntry.SERVER_HOST.setValue(config, serverHost);
        if (isTempServerNode(newServer)) {
            ConfigurationEntry.SERVER_NODEID.removeValue(config);
        } else {
            ConfigurationEntry.SERVER_NODEID.setValue(config,
                    newServer.id);
        }
    }

    public boolean setServerWebURLInConfig(String newWebUrl) {
        String oldWebUrl = ConfigurationEntry.SERVER_WEB_URL
                .getValue(config);
        if (Util.equals(oldWebUrl, newWebUrl)) {
            return false;
        }
        // Currently not supported from config
        if (StringUtils.isBlank(newWebUrl)) {
            ConfigurationEntry.SERVER_WEB_URL.removeValue(config);
        } else {
            ConfigurationEntry.SERVER_WEB_URL.setValue(config,
                    newWebUrl);
        }
        return true;
    }

    public String getHTTPTunnelURL() {
        return ConfigurationEntry.SERVER_HTTP_TUNNEL_RPC_URL.getValue(config);
    }

    private boolean setServerHTTPTunnelURLInConfig(String newTunnelURL) {
        logFine("New tunnel URL: " + newTunnelURL);
        String oldUrl = ConfigurationEntry.SERVER_HTTP_TUNNEL_RPC_URL
                .getValue(config);
        if (Util.equals(oldUrl, newTunnelURL)) {
            return false;
        }
        // #2158: Don't override if we are a sever itself.
        if (getMySelf().isServer()) {
            return false;
        }
        // Currently not supported from config
        if (StringUtils.isBlank(newTunnelURL)) {
            ConfigurationEntry.SERVER_HTTP_TUNNEL_RPC_URL
                    .removeValue(config);
        } else {
            ConfigurationEntry.SERVER_HTTP_TUNNEL_RPC_URL.setValue(
                    config, newTunnelURL);
        }
        return true;
    }

    // Event handling ********************************************************

    public void addListener(ServerClientListener listener) {
        ListenerSupportFactory.addListener(listenerSupport, listener);
    }

    public void addWeakListener(ServerClientListener listener) {
        ListenerSupportFactory.addListener(listenerSupport, listener, true);
    }

    public void removeListener(ServerClientListener listener) {
        ListenerSupportFactory.removeListener(listenerSupport, listener);
    }

    // Internal ***************************************************************

    private void setNewServerNode(Member newServerNode) {
        // Hammering detection
        if (server != null && newServerNode != null) {
            boolean changed = !server.equals(newServerNode);
            if (changed) {
                if (recentServerSwitch != null
                        && (System.currentTimeMillis() - recentServerSwitch
                        .getTime()) > HAMMER_TIME) {
                    // Reset counter if last switch was "long" ago.
                    recentServerSwitches = 0;
                }
                recentServerSwitch = new Date();
                recentServerSwitches++;
            }
        }
        boolean init = server == null;
        server = newServerNode;
        server.setServer(true);
        if (init) {
            logFine("New primary server: " + server.getNick());
        } else {
            logInfo("New primary server: " + server.getNick());
        }


        // Why?
        // // Put on friendslist
        // if (!isTempServerNode(server)) {
        // if (!server.isFriend()) {
        // server.setFriend(true, null);
        // }
        // }
        // Re-initalize the service stubs on new server node.
        initializeServiceStubs();
    }

    private static final long HAMMER_TIME = 10000L;
    private static final int HAMMER_HITS = 20;
    private static final long HAMMER_DELAY = 30000L;

    private boolean currentlyHammeringServers() {
        return recentServerSwitch != null
                && (System.currentTimeMillis() - recentServerSwitch.getTime()) <= HAMMER_TIME
                && recentServerSwitches >= HAMMER_HITS;
    }

    private void initializeServiceStubs() {
        securityService = getService(SecurityService.class);
        userService = getService(AccountService.class);
        folderService = getService(FolderService.class);
        publicKeyService = getService(PublicKeyService.class);
    }

    private void setAnonAccount() {
        accountDetails = new AccountDetails(new AnonymousAccount(), 0, 0, null);
    }

    private void saveLastKnowLogin(String username, String passwordObf) {
        if (isNotBlank(username)) {
            ConfigurationEntry.SERVER_CONNECT_USERNAME.setValue(config, username);
        } else {
            ConfigurationEntry.SERVER_CONNECT_USERNAME.removeValue(config);
        }

        if (isKeepLoggedIn() && isNotBlank(passwordObf)) {
            ConfigurationEntry.SERVER_CONNECT_PASSWORD.setValue(config, passwordObf);
        } else {
            ConfigurationEntry.SERVER_CONNECT_PASSWORD.removeValue(config);
        }

        // Store if we are main client.
        if (config == getController().getConfig()) {
            getController().saveConfig();
        }
    }

    private void changeToServer(ServerInfo newServerInfo) {

        logFine("Changing server to " + newServerInfo.getNode());

        // Add key of new server to keystore.
        if (ProUtil.isRunningProVersion()
                && ProUtil.getPublicKey(getController(), newServerInfo.getNode()) == null) {
            try {
                PublicKey serverKey = publicKeyService
                        .getPublicKey(newServerInfo.getNode());
                if (serverKey != null) {
                    logFine("Retrieved new key for server "
                            + newServerInfo.getNode() + ". " + serverKey);
                    ProUtil.addNodeToKeyStore(getController(),
                            newServerInfo.getNode(), serverKey);
                }
            } catch (RuntimeException e) {
                logWarning("Not changing server. Unable to retrieve new server key for "
                        + newServerInfo.getName() + ". " + e);
                return;
            }
        }

        // Get new server node from local p2p nodemanager database
        Member newServerNode = newServerInfo.getNode().getNode(getController(),
                true);

        // Remind new server for next connect.
        if (updateConfig) {
            if (newServerInfo.getNode().getConnectAddress() != null) {
                setServerInConfig(newServerInfo.getNode());
            } else {
                // Fallback, use node INFO from P2P database.
                setServerInConfig(newServerNode.getInfo());
            }
            setServerWebURLInConfig(newServerInfo.getWebUrl());
            setServerHTTPTunnelURLInConfig(newServerInfo.getHTTPTunnelUrl());
            getController().saveConfig();
        }

        // Now actually switch to new server.
        setNewServerNode(newServerNode);

        // Attempt to login. At least remind login for real connect.
        if (!isConnected()) {
            // Mark new server for connect
            server.markForImmediateConnect();
            Waiter w = new Waiter(1000);
            while (!w.isTimeout() && !isConnected()) {
                w.waitABit();
            }
            if (isConnected() && isFine()) {
                logFine("Connect success to " + server.getNick());
            }
        }
        login0(username, passwordObf, tokenSecret);
    }

    private void fireLogin(AccountDetails details) {
        fireLogin(details, true);
    }

    private void fireLogin(AccountDetails details, boolean loginSuccess) {
        listenerSupport
                .login(new ServerClientEvent(this, details, loginSuccess));
    }

    private void fireAccountUpdates(AccountDetails details) {
        listenerSupport.accountUpdated(new ServerClientEvent(this, details));
    }

    private void fireChildClientSpawned(ServerClient childClient) {
        listenerSupport.childClientSpawned(new ServerClientEvent(childClient));
    }

    // General ****************************************************************

    public boolean showServerInfo() {
        if (getController().getDistribution().isBrandedClient()) {
            return false;
        }
        boolean pfCom = isPowerFolderCloud();
        boolean prompt = ConfigurationEntry.CONFIG_PROMPT_SERVER_IF_PF_COM
                .getValueBoolean(config);
        return prompt || !pfCom;
    }

    /**
     * @return the string representing the server address
     */
    public String getServerString() {
        String addrStr;
        if (server != null) {
            if (server.isMySelf()) {
                addrStr = "myself";
            } else {
                InetSocketAddress addr = server.getReconnectAddress();
                if (addr != null) {
                    if (addr.getAddress() != null) {
                        addrStr = NetworkUtil.getHostAddressNoResolve(addr
                                .getAddress());
                    } else {
                        addrStr = addr.getHostName();
                    }
                } else {
                    addrStr = "";
                }

                if (addr != null
                        && addr.getPort() != ConnectionListener.DEFAULT_PORT) {
                    addrStr += ":" + addr.getPort();
                }
            }
        } else {
            addrStr = "";
        }
        if (hasWebURL()) {
            return getWebURL();
        } else if (isNotBlank(addrStr)) {
            return "pf://" + addrStr;
        } else {
            return "n/a";
        }

    }

    @Override
    public String toString() {
        return "ServerClient "
                + (username != null ? username : "?")
                + "@"
                + (server != null ? server.getNick() + "("
                + server.getReconnectAddress() + ")" : "n/a");
    }

    // Inner classes **********************************************************

    public void primaryServerConnected(Member newNode) {
        ConnectionHandler conHan = newNode.getPeer();
        Identity id = conHan != null ? conHan.getIdentity() : null;
        supportsQuickLogin = id != null && id.isSupportsQuickLogin();
        if (supportsQuickLogin) {
            if (isFiner()) {
                logFiner("Quick login at server supported");
            }
            primaryServerConnected0(newNode);
        } else {
            logFine("Quick login at server NOT supported. Using regular login");
        }
    }

    private void primaryServerConnected0(Member newNode) {
        // Our server member instance is a temporary one. Lets get real.
        if (isTempServerNode(server)) {
            // Got connect to server! Take his ID and name.
            Member oldServer = server;
            setNewServerNode(newNode);
            // Remove old temporary server entry without ID.
            getController().getNodeManager().removeNode(oldServer);
            if (updateConfig) {
                setServerInConfig(server.getInfo());
                getController().saveConfig();
            }
            logInfo("Got connect to server: " + server + " nodeid: "
                    + server.getId());
        }

        listenerSupport.serverConnected(new ServerClientEvent(this, newNode));

        if (mayLoginAutomatically()) {
            try {
                login0(username, passwordObf, tokenSecret);
                scheduleConnectHostingServers();
            } catch (Exception ex) {
                logWarning("Unable to login. " + ex);
                logFine(ex);
            }
        }

        // #2425
        if (ConfigurationEntry.SYNC_AND_EXIT.getValueBoolean(getController())) {
            // Check after 60 seconds. Then every 10 secs
            getController().performFullSync();
            getController().exitAfterSync(60);
        }
    }

    /**
     * PF-102: AccountDiscovery (federation login) must be performed if the target server supports federation.
     *
     * @return true if a target server supports federation.
     */
    private boolean isFederatedLogin() throws RemoteCallException {
        return ConfigurationEntry.SERVER_FEDERATION_ENABLED.getValueBoolean(config)
                && ConfigurationEntry.SERVER_FEDERATED_LOGIN.getValueBoolean(config);
    }

    /**
     * PF-102: Starts the AccountDiscovery for the given username on this client. If a hosting server for the username
     * could be found, the default config of this server will be loaded.
     *
     * @return true if the hosting service for the username/account could be found.
     */
    private boolean federatedLoginSuccess() {

        String ecpURL = ConfigurationEntry.SERVER_IDP_LAST_CONNECTED_ECP.getValue(getController());
        if (isNotBlank(ecpURL) && !SAML_EXTERNAL_NON_SAML_USERS.equals(ecpURL)) {
            return true;
        }

        // 1. Get the service URL of the hosting server of the username:
        String serviceWebUrl;
        try {
            ServerInfo sInfo = securityService.getHostingService(username);
            if (sInfo == null) {
                return false;
            }
            serviceWebUrl = sInfo.getWebUrl();
        } catch (RemoteCallException ex) {
            logWarning(server + " Problem while retrieving target service in federation: " + ex);
            return false;
        }

        String currentWebUrl = ConfigurationEntry.SERVER_WEB_URL.getValue(getController());

        // Already got the hosting server:
        if (isNotBlank(serviceWebUrl) && serviceWebUrl.equals(currentWebUrl)) {
            return true;
        }

        // 2. If the the service URL of the hosting server of the username differs from the current server URL of
        // this client -> load the default config of the discovered service:
        if (isNotBlank(serviceWebUrl) && !serviceWebUrl.equals(currentWebUrl)) {

            logInfo("Federated login: Starting AccountDiscovery ...");
            loadConfigURL(serviceWebUrl);

            // Destroy all child clients:
            synchronized (childClients) {
                if (!childClients.isEmpty()) {
                    for (ServerClient childClient : childClients.values()) {
                        childClient.logout();
                    }
                }
            }

            // Mark the federation service for connect
            server.markForImmediateConnect();

            Waiter w = new Waiter(DEFAULT_SERVER_CONNECT_TIMEOUT_MS);
            while (!w.isTimeout() && !isConnected()) {
                w.waitABit();
            }

            ConfigurationEntry.SERVER_WEB_URL.setValue(getController(), serviceWebUrl);
            getController().saveConfig();

            if (isConnected()) {
                logInfo("Successfully connected to federation service "
                        + serviceWebUrl + " / " + server.getNick());
            }

            return true;

        } else {
            logWarning("Federated login failed! " +
                    "Can't find hosting service for account " + username);
            return false;
        }
    }

    /**
     * This listener violates the rule "Listener/Event usage". Reason: Even when
     * a ServerClient is a true core-component there might be multiple
     * ClientServer objects that dynamically change.
     * <p>
     * http://dev.powerfolder.com/projects/powerfolder/wiki/GeneralDevelopRules
     */
    private class MyNodeManagerListener extends NodeManagerAdapter {
        @Override
        public void settingsChanged(NodeManagerEvent e) {
            // Transition Member.setServer(true)
            if (isClusterServer(e.getNode())) {
                logInfo("Discovered new server of cluster(" + servers.size()
                        + "): " + e.getNode().getNick() + " @ "
                        + e.getNode().getReconnectAddress());
            }
            listenerSupport.nodeServerStatusChanged(new ServerClientEvent(
                    ServerClient.this, e.getNode()));
        }

        @Override
        public void nodeConnected(NodeManagerEvent e) {
            if (isClusterServer(e.getNode()) && !isConnected()) {
                findAlternativeServer();
            }
            // #2366: Checked from via serverConnected(Member)
            if (ServerClient.this == getController().getOSClient()
                    && supportsQuickLogin) {
                return;
            }
            // For JUnit tests only;
            if (isPrimaryServer(e.getNode())) {
                primaryServerConnected0(e.getNode());
            }
        }

        @Override
        public void nodeDisconnected(NodeManagerEvent e) {
            if (isPrimaryServer(e.getNode())) {
                findAlternativeServer();
                // Invalidate account.
                setAnonAccount();
                listenerSupport.serverDisconnected(new ServerClientEvent(
                        ServerClient.this, e.getNode()));
            }
        }

        @Override
        public boolean fireInEventDispatchThread() {
            return false;
        }
    }

    private class MyFolderRepositoryListener extends FolderRepositoryAdapter {
        @Override
        public boolean fireInEventDispatchThread() {
            return false;
        }

        @Override
        public void folderCreated(FolderRepositoryEvent e) {
            if (!getController().isStarted()) {
                return;
            }
            if (!isConnectEnabled()) {
                return;
            }
            connectHostingServers(true);
        }

        @Override
        public void folderMoved(FolderRepositoryEvent e) {
            folderCreated(e);
        }
    }

    class ServerConnectTask extends TimerTask {
        @Override
        public void run() {
            if (isConnected() || !isConnectEnabled()) {
                return;
            }
            if (server.isMySelf()) {
                // Don't connect to myself
                return;
            }
            boolean allowLAN2Internet = ConfigurationEntry.SERVER_CONNECT_FROM_LAN_TO_INTERNET
                    .getValueBoolean(config);
            if (!allowLAN2Internet && getController().isLanOnly()
                    && !server.isOnLAN()) {
                logFiner("NOT connecting to server: " + server
                        + ". Reason: Server not on LAN");
                return;
            }
            if (!getController().getNodeManager().isStarted()
                    || !getController().getReconnectManager().isStarted()) {
                return;
            }
            if (server.isConnecting() || server.isConnected()) {
                return;
            }
            // Try to connect
            server.markForImmediateConnect();

            if (server.isUnableToConnect()) {
                // Try to connect to any known server
                findAlternativeServer();
            }
        }
    }

    class AutoLoginTask extends TimerTask {
        @Override
        public void run() {
            if (!isConnected()) {
                return;
            }
            if (isLoggingIn()) {
                return;
            }
            if (!lastLoginSuccessful.get()) {
                return;
            }
            try {
                if (mayLoginAutomatically()) {
                    // PFC-2368: Verify login by server too.
                    if (isLoggedIn() && securityService.isLoggedIn()) {
                        return;
                    }
                    logInfo("Auto-Login: Logging in " + username);
                    login0(username, passwordObf, tokenSecret);
                }
            } catch (RemoteCallException e) {
                logWarning("Unable to automatically login at: " + username
                        + " @ " + getServerString() + ". " + e);
            }
        }
    }

    /**
     * Task to retrieve hosting Online Storage servers which host my files.
     */
    private class HostingServersConnector extends TimerTask {
        @Override
        public void run() {
            if (!isConnectEnabled()) {
                return;
            }
            connectHostingServers(false);
        }
    }

    private class MyThrowableHandler implements ThrowableHandler {
        private int loginProblems;

        @Override
        public void handle(Throwable t) {
            if (t instanceof NotLoggedInException) {
                autoLogin(t);
            } else if (t instanceof SecurityException) {
                if (t.getMessage() != null
                        && t.getMessage().toLowerCase().contains("not logged")) {
                    autoLogin(t);
                }
            }
        }

        private void autoLogin(Throwable t) {
            if (!mayLoginAutomatically() || !isConnected()) {
                return;
            }
            loginProblems++;
            if (loginProblems > 20) {
                logFine("Got "
                        + loginProblems
                        + " login problems. "
                        + "Not longer auto-logging in to prevent hammering server.");
                return;
            }
            logInfo("Auto-login for " + username
                    + " required to " + getServer() + ". Caused by " + t);
            try {
                login0(username, passwordObf, tokenSecret);
            } catch (Exception e) {
                logWarning("Unable to login with " + username + " at "
                        + getServerString() + ". " + e);
            }
        }
    }

    private class ServiceTicketGenerator implements
            PrivilegedExceptionAction<byte[]> {
        @Override
        public byte[] run() {
            try {
                Oid kerberos5Oid = new Oid("1.2.840.113554.1.2.2");
                GSSManager gssManager = GSSManager.getInstance();
                GSSName clientName = gssManager.createName(username,
                        GSSName.NT_USER_NAME);
                GSSName serviceName = gssManager.createName(
                        ConfigurationEntry.KERBEROS_SSO_SERVICE_NAME
                                .getValue(config)
                                + "@"
                                + ConfigurationEntry.KERBEROS_SSO_REALM
                                .getValue(config), null);

                GSSCredential clientCredentials = gssManager.createCredential(
                        clientName, 8 * 60 * 60, kerberos5Oid,
                        GSSCredential.INITIATE_ONLY);

                GSSContext gssContext = gssManager.createContext(serviceName,
                        kerberos5Oid, clientCredentials, GSSContext.DEFAULT_LIFETIME);

                byte[] serviceTicket = gssContext.initSecContext(new byte[0], 0, 0);
                gssContext.dispose();
                return serviceTicket;
            } catch (Exception e) {
                logWarning(e);
                return null;
            }
        }
    }
}
