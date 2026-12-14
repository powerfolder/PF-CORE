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
package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.*;
import de.dal33t.powerfolder.clientserver.FolderService;
import de.dal33t.powerfolder.clientserver.RemoteCallException;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.d2d.D2DSocketConnectionHandler;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.disk.problem.AccessDeniedProblem;
import de.dal33t.powerfolder.disk.problem.ProblemListener;
import de.dal33t.powerfolder.event.*;
import de.dal33t.powerfolder.light.*;
import de.dal33t.powerfolder.message.FileListRequest;
import de.dal33t.powerfolder.message.clientserver.AccountDetails;
import de.dal33t.powerfolder.search.LuceneIndexManager;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.task.CreateFolderOnServerTask;
import de.dal33t.powerfolder.task.FolderObtainPermissionTask;
import de.dal33t.powerfolder.transfer.FileRequestor;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.e2ee.CryptomatorSupport;
import de.dal33t.powerfolder.ui.notices.Notice;
import de.dal33t.powerfolder.ui.notices.WarningNotice;
import de.dal33t.powerfolder.ui.util.UIUtil;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.collection.CompositeCollection;
import de.dal33t.powerfolder.util.compare.FolderComparator;
import de.dal33t.powerfolder.util.os.LinuxUtil;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.os.Win32.Spacetree;
import de.dal33t.powerfolder.util.os.Win32.WinUtils;
import de.dal33t.powerfolder.util.os.mac.MacUtils;

import javax.swing.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.nio.file.*;
import java.nio.file.DirectoryStream.Filter;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static de.dal33t.powerfolder.disk.FolderSettings.*;
import static de.dal33t.powerfolder.light.FolderInfoFactory.*;

/**
 * Repository of all known power folders. Local and unjoined.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.75 $
 */
public class FolderRepository extends PFComponent implements Runnable {

    private static final Logger log = Logger.getLogger(FolderRepository.class
            .getName());
    // PFS-1657
    private static final String DIRNAME_SNAPSHOT = ".snapshot";
    // PFS-5652: log searches that exceed this duration, so slow queries can be diagnosed.
    private static final long SLOW_SEARCH_THRESHOLD_MS = 10_000L;
    /** PF-1968: Directories tried to join a folder in, see {@link #joinFolderDir(Path, String, Predicate)}. */
    private static final int MAX_JOIN_DIR_CANDIDATES = 1000;

    /**
     * PFS-5856: How many searches over all folders run at once, across the whole server. The limiter
     * inside the search caps the folder tasks OF ONE search; with one semaphore per search, N searches
     * ran N times that many tasks on the shared IO pool, and a single client could fill it by
     * repeating a search that had already timed out.
     * <p>
     * PFS-5863: how many, and how long a search may take, are read from the configuration
     * ({@code search.concurrentSearches} and its neighbours). They used to be counted off the cores,
     * which is the wrong measure for work that waits on an index far more than it computes: on a
     * two-core server two people could search at a time and the third was refused.
     */
    private static volatile Semaphore globalSearches;

    /**
     * PFS-5863: how many folders are searched side by side, counted over the WHOLE server and not per
     * search. Per search it would multiply: many searches allowed to run at once, each of them free to
     * occupy the IO pool with as many folder tasks, is the thread explosion PFS-5856 was about. Shared,
     * a lone search may use all of it and a busy server still never runs more folder tasks than this.
     */
    private static volatile Semaphore searchedFolders;
    private final Map<FolderInfo, Folder> folders;
    private final Map<FolderInfo, Folder> metaFolders;

    /**
     * Cache for {@link #findExistingFolder(Path, boolean)} without the extra real-path I/O.
     * Optimizes {@link Folder#checkTopAndSubfolderRelation()}: it walks the complete ancestor
     * chain of every folder, so the same parent directories are looked up over and over - each
     * time a full linear scan over all folders. That made startup O(n * depth * n) and burned
     * minutes single-threaded in {@link #checkTopAndSubfolderRelations()} on large servers.
     * Only the pure in-memory comparison is cached, never a result derived from the filesystem,
     * and it is invalidated on every structural change (add / remove / rename). An empty
     * {@link Optional} caches the dominant "no folder at this path" answer, which
     * {@link SimpleCache} cannot hold as null.
     */
    private final SimpleCache<Path, Optional<Folder>> existingFolderCache = new SimpleCache<>(60, TimeUnit.SECONDS);
    /**
     * PFS-5850: the folders being moved right now, by id - see {@link #isMoving(FolderInfo)}. Keyed
     * by id and not by Folder, because a move unmounts the folder and mounts a new instance at the new
     * place: the object changes, the identity does not.
     */
    private final Set<String> movingFolderIds = ConcurrentHashMap.newKeySet();

    // PFC-3543: index of the currently interrupted subfolders. This repository is
    // the authority for structural changes and refreshes it on folder add/remove/
    // rename (and, later PFC-3565, on interruption toggle).
    private final InterruptedSubFolderIndex interruptedSubFolders = new InterruptedSubFolderIndex();
    private Thread myThread;
    private final FileRequestor fileRequestor;
    private Folder currentlyMaintainingFolder;
    private final Set<String> onLoginFolderEntryIds = new HashSet<String>();
    // Flag if the repo is started
    private boolean started;
    // The trigger to start scanning
    private final Object scanTrigger = new Object();
    private boolean triggered;
    private final AtomicInteger suspendNewFolderSearch = new AtomicInteger(0);
    /**
     * PFC-3620: how many callers currently suspend the automatic configuration save, and whether
     * something accumulated while they did. See {@link #setSuspendConfigSave(boolean)}.
     */
    private final AtomicInteger suspendConfigSave = new AtomicInteger(0);
    private final AtomicBoolean configSavePending = new AtomicBoolean(false);

    /**
     * PFC-3639: whether a bulk operation asked for a membership synchronization while it was
     * suspended. See {@link #triggerSynchronizeAllFolderMemberships()}.
     */
    private final AtomicBoolean membershipSyncPending = new AtomicBoolean(false);

    /**
     * PFC-3639: The shortest distance between two folder lists sent because of bulk operations.
     * <p>
     * The first request goes out at once - a join has to reach the peer now, and the handshake
     * expects it there. What follows within the window rides along on one list at the end of it.
     */
    private static final long MEMBERSHIP_SYNC_MIN_INTERVAL_MS = 10000L;

    /** PFC-3639: The synchronization waiting for the window to end, and when the last one ran. */
    private ScheduledFuture<?> membershipSyncFuture;
    private long membershipSyncLastRunAt;
    private Path foldersBasedir;

    /**
     * folder repository listeners
     */
    private final FolderRepositoryListener folderRepositoryListenerSupport;

    /**
     * The disk scanner
     */
    private final FolderScanner folderScanner;

    /**
     * PFC-1962: For locking files
     */
    private final Locking locking;

    /**
     * The current synchronizater of all folder memberships
     */
    private AllFolderMembershipSynchronizer folderMembershipSynchronizer;
    private final Object folderMembershipSynchronizerLock = new Object();

    /**
     * Registered to ALL folders to delegate problem event of any folder to
     * registered listeners.
     * <p>
     * TODO: Value listeners deteriorate the UI refresh speed.
     */
    private final ProblemListener valveProblemListenerSupport;

    private FolderAutoCreateListener folderAutoCreateListener;

    /**
     * A list of folder base directories that have been removed in the past.
     */
    private final Set<Path> ignoredFolderDirectories = new CopyOnWriteArraySet<Path>();

    /**
     * Mutex for the periodical looking for new folders / removing folders not
     * present on the server any more and the spontaneous event of a
     * "disconnected device". Also mutex all folder creation processes.
     *
     * @author krickl@powerfolder.com
     * @see #scanBasedir()
     * @see #handleDeviceDisconnected(Folder)
     */
    /**
     * Guards the base directory scan against the structural changes it would trip over: creating,
     * removing and moving folders. The SCAN takes the write lock, a structural CHANGE takes the read
     * one - the names read the wrong way round on purpose, because what needs to be alone is the scan,
     * not the change.
     * <p>
     * It was one exclusive lock before, so every mount and unmount of a node ran one after another
     * although only the scan ever needed to. A production node was found with 62713 thread-dump samples
     * queued behind it, its database pool starved (7658 c3p0 acquisition failures in a day) and even
     * writing a log line contending. What the lock guarantees has not changed: the scan still never
     * runs beside a change.
     */
    private final ReentrantReadWriteLock basedirScanLock = new ReentrantReadWriteLock();

    /**
     * PFC-3636: The locks that keep two mounts of the SAME folder apart. One lock per folder would be a
     * map that grows with every folder ever mounted and has to be cleaned up under the very race it
     * exists for - these are striped instead, and every folder always finds its own.
     * <p>
     * Sized for the maintenance work that mounts a thousand folders at once. 1024 stripes cost 20 KB,
     * allocated once, and leave some 380 of those thousand mounting without ever meeting another one;
     * the rest waits at some point for a mount it has nothing to do with, which costs a mount, never
     * correctness.
     */
    private final Object[] mountLocks = newMountLocks(1024);

    /**
     * INT-1983: decides whether a folder may have its base at a place - a server allows only its storage roots. Asked
     * before a base is created, mounted or moved to. Unset on a client: there the user puts folders where he wants.
     */
    private volatile BiPredicate<FolderInfo, Path> basePathGuard;

    private static Object[] newMountLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }
    private ScheduledFuture<?> scanBaseDirFuture;

    /**
     * Constructor
     *
     * @param controller
     */
    public FolderRepository(Controller controller) {
        super(controller);

        triggered = false;
        // Rest
        folders = new ConcurrentHashMap<>();
        metaFolders = new ConcurrentHashMap<>();
        fileRequestor = new FileRequestor(controller);
        started = false;
        loadIgnoredFolders();

        folderScanner = new FolderScanner(getController());
        locking = new Locking(getController());

        // Create listener support
        folderRepositoryListenerSupport = ListenerSupportFactory
                .createListenerSupport(FolderRepositoryListener.class);
        valveProblemListenerSupport = ListenerSupportFactory
                .createListenerSupport(ProblemListener.class);
        folderAutoCreateListener = ListenerSupportFactory
                .createListenerSupport(FolderAutoCreateListener.class);
    }

    private void loadIgnoredFolders() {
        String list = ConfigurationEntry.AUTO_SETUP_FOLDERS_IGNORED
                .getValue(getController());
        String[] parts = list.split("\\$");
        for (String s : parts) {
            try {
                Path p = Paths.get(s);
                if (!EncryptedFileSystemUtils.endsWithEncryptionSuffix(p)) {
                    ignoredFolderDirectories.add(p);
                }
            } catch (Exception e) {
                logFine("Unable to check removed dir: " + s + ". " + e);
            }
        }
    }

    public void addProblemListenerToAllFolders(ProblemListener listener) {
        ListenerSupportFactory.addListener(valveProblemListenerSupport,
                listener);
    }

    public void removeProblemListenerFromAllFolders(ProblemListener listener) {
        ListenerSupportFactory.removeListener(valveProblemListenerSupport,
                listener);
    }

    public void addFolderAutoCreateListener(FolderAutoCreateListener listener) {
        ListenerSupportFactory.addListener(folderAutoCreateListener, listener);
    }

    public void removeFolderAutoCreateListener(FolderAutoCreateListener listener) {
        ListenerSupportFactory.removeListener(folderAutoCreateListener,
                listener);
    }

    /**
     * @return The folder scanner that performs the scanning of files on disk
     */
    public FolderScanner getFolderScanner() {
        return folderScanner;
    }

    public Locking getLocking() {
        return locking;
    }

    public void setSuspendFireEvents(boolean suspended) {
        ListenerSupportFactory.setSuspended(folderRepositoryListenerSupport,
                suspended);
        logFine("setSuspendFireEvents: " + suspended);
    }

    /**
     * Load folders from disk. Find all possible folder names, then find config
     * for each folder name.
     */
    public void init() {
        initFoldersBasedir();

        fixPFS3334();
        processV4Format();
        checkTopAndSubfolderRelations();

        // Maintain link
        if (getController().isFirstStart()) {
            createShortcuts();
        }

        if (Spacetree.isSupported(getController())) {
            try {
                Spacetree st = Spacetree.create(getController());
                if (st != null) {
                    st.install();
                }
            } catch (Exception e) {
                logWarning("Unable to setup space tree icon integration into Windows-Explorer. " + e.getMessage(), e);
            }
        }

        tidyOldLinks();
    }

    public void createShortcuts() {
        if (PreferencesEntry.CREATE_BASEDIR_DESKTOP_SHORTCUT
                .getValueBoolean(getController())) {
            Path base = getController().getFolderRepository()
                    .getFoldersBasedir();
            Path path = base.getFileName();
            if (path == null) {
                path = base.getRoot();
            }
            String shortcutName = path.toString();
            if (!Util.isDesktopShortcut(shortcutName)) {
                Util.createDesktopShortcut(shortcutName, getController()
                        .getFolderRepository().getFoldersBasedir());
            }

        }
        if (PreferencesEntry.CREATE_FAVORITES_SHORTCUT
                .getValueBoolean(getController())) {
            try {
                if (WinUtils.isSupported()) {
                    WinUtils.getInstance().setPFLinks(true, getController());
                } else if (MacUtils.isSupported()) {
                    MacUtils.getInstance().setPFPlaces(true, getController());
                }
            } catch (IOException e) {
                logSevere(e);
            }
        }
    }

    public void updateShortcuts(String oldShortcutName) {
        if (PreferencesEntry.CREATE_BASEDIR_DESKTOP_SHORTCUT
                .getValueBoolean(getController())) {
            if (Util.isDesktopShortcut(oldShortcutName)) {
                Util.removeDesktopShortcut(oldShortcutName);
                Path base = getController().getFolderRepository()
                        .getFoldersBasedir();
                Path path = base.getFileName();
                if (path == null) {
                    path = base.getRoot();
                }
                String shortcutName = path.toString();
                Util.createDesktopShortcut(shortcutName, getController()
                        .getFolderRepository().getFoldersBasedir());
            }
        }
        if (PreferencesEntry.CREATE_FAVORITES_SHORTCUT
                .getValueBoolean(getController())) {
            try {
                if (WinUtils.isSupported()
                        && WinUtils.isPFLinks(oldShortcutName)) {
                    WinUtils.removePFLinks(oldShortcutName);
                    WinUtils.getInstance().setPFLinks(true, getController());
                } else if (MacUtils.isSupported()) {
                    MacUtils.getInstance().setPFPlaces(true, getController());
                }
            } catch (IOException e) {
                logSevere(e);
            }
        }
    }

    /**
     * Make sure there are no old links to deleted folders. These should be
     * maintained when folders are removed. This is just a legacy check.
     */
    private void tidyOldLinks() {
        Path baseDir = getFoldersBasedir();

        if (Files.exists(baseDir)) {
            try (DirectoryStream<Path> links = Files.newDirectoryStream(
                    baseDir, "*" + Constants.LINK_EXTENSION)) {
                for (Path link : links) {
                    boolean haveFolder = false;

                    for (Folder folder : getFolders()) {
                        if ((folder.getName() + Constants.LINK_EXTENSION)
                                .equals(link.getFileName().toString())) {
                            haveFolder = true;
                            break;
                        }
                    }

                    if (!haveFolder) {
                        boolean deleted = Files.deleteIfExists(link);
                        logInfo("Removed old link " + link.getFileName() + "? "
                                + deleted);
                    }
                }
            } catch (IOException ioe) {
                // TODO:
                logWarning(ioe.getMessage() + ". " + ioe);
            }
        }
    }

    private boolean initFoldersBasedir() {
        String baseDir;
        String cmdBaseDir = getController().getCommandLine() != null
                ? getController().getCommandLine().getOptionValue("b")
                : null;
        if (StringUtils.isNotBlank(cmdBaseDir)) {
            baseDir = cmdBaseDir;
        } else {
            baseDir = ConfigurationEntry.FOLDER_BASEDIR.getValue(getController());
            // Read folder base path from registry if possible
            boolean overwriteBaseDir = PreferencesEntry.FOLDER_BASE_PATH_OVERWRITE.getValueBoolean(getController());
            if (overwriteBaseDir && !PreferencesEntry.FOLDER_BASE_PATH.getValueString(getController()).isEmpty()) {
                baseDir = PreferencesEntry.FOLDER_BASE_PATH.getValueString(getController());
                // Set folder base path in config
                ConfigurationEntry.FOLDER_BASEDIR.setValue(getController(), baseDir);
                // Disable registry entry
                PreferencesEntry.FOLDER_BASE_PATH_OVERWRITE.setValue(getController(), false);
            }
        }

        // PFC-2544: Start
        try {
            if (StringUtils.isNotBlank(baseDir)) {
                // Fallback: Take system username. OS Client is not initialized
                // when this method is called.
                String username = System.getProperty("user.name");
                if (StringUtils.isNotBlank(getController().getOSClient()
                        .getUsername())) {
                    username = getController().getOSClient().getUsername();
                }
                if (baseDir.contains("%username%")) {
                    baseDir = baseDir.replace("%username%", username);
                    logWarning("New basedir: " + baseDir);
                }
                if (baseDir.contains("$username")) {
                    baseDir = baseDir.replace("$username", username);
                    logWarning("New basedir: " + baseDir);
                }
            }
        } catch (Exception e) {
            logWarning("Unable to resolve 'username' placeholder in basepath: "
                    + baseDir + ". " + e);
        }
        // PFC-2544: End

        // PF-898: Network shares not allowed
        Path dir = Paths.get(baseDir);

        if (!ConfigurationEntry.FOLDER_CREATE_ALLOW_NETWORK.getValueBoolean(getController()) &&
                Files.exists(dir)) {
            try {
                // Fall back to default if is network drive:
                if (PathUtils.isNetworkPath(dir)) {
                    foldersBasedir = Paths.get(ConfigurationEntry.FOLDER_BASEDIR.getDefaultValue());

                    String message = Translation.get("dialog.folder.network_paths_not_allowed") + foldersBasedir;
                    Object[] options = {"OK"};

                    JOptionPane.showOptionDialog(null,
                            message, Translation.get("dialog.folder.title.network_paths_not_allowed"),
                            JOptionPane.PLAIN_MESSAGE,
                            JOptionPane.WARNING_MESSAGE,
                            null,
                            options,
                            options[0]);

                    PreferencesEntry.FOLDER_BASE_PATH.setValue(getController(), foldersBasedir.toString());
                    ConfigurationEntry.FOLDER_BASEDIR.setValue(getController(), foldersBasedir.toString());
                    getController().saveConfig();

                    logWarning("Network shares not allowed as base path: " + baseDir + ", switching to default: " + foldersBasedir);
                    return true;
                }
            } catch (IOException e) {
                logWarning("Failed to resolve symlink at " + dir);
                throw new IllegalStateException("Failed to resolve symlink at " + dir);
            }
        }

        if (foldersBasedir == null || !foldersBasedir.equals(baseDir)) {
            foldersBasedir = Paths.get(baseDir).toAbsolutePath();
        }

        if (Files.notExists(foldersBasedir)) {
            try {
                Files.createDirectories(foldersBasedir);
                logInfo("Created base path for folders: " + foldersBasedir);
            } catch (FileAlreadyExistsException faee) {
                // ignore
            } catch (Exception e) {
                // TODO: take a closer look at the different Exceptions that
                // can be caught.
                logWarning("Unable to create base path for folders: "
                        + foldersBasedir + ". " + e.getMessage());
            }
        }
        boolean ok = Files.exists(foldersBasedir)
                && Files.isReadable(foldersBasedir)
                && Files.isDirectory(foldersBasedir);

        // Use default as fallback
        if (!ok && ConfigurationEntry.FOLDER_BASEDIR_FALLBACK_TO_DEFAULT
                .getValueBoolean(getController())) {
            foldersBasedir = Paths.get(ConfigurationEntry.FOLDER_BASEDIR
                    .getDefaultValue());
            if (Files.notExists(foldersBasedir)) {
                try {
                    Files.createDirectories(foldersBasedir);
                    logInfo("Created base path for folders: " + foldersBasedir);
                } catch (FileAlreadyExistsException faee) {
                    // ignore
                } catch (Exception e) {
                    // TODO: take a closer look at the different Exceptions that
                    // can be caught.
                    logWarning("Unable to create base path for folders: "
                            + foldersBasedir + ". " + e.getMessage());
                }
            }
        }

        ok = Files.exists(foldersBasedir) && Files.isReadable(foldersBasedir)
                && Files.isDirectory(foldersBasedir);

        if (ok) {
            logFine("Using base path for folders: " + foldersBasedir);
            if (OSUtil.isMacOS()) {
                try {
                    Set<PosixFilePermission> perms = new HashSet<PosixFilePermission>(3);
                    perms.add(PosixFilePermission.OWNER_EXECUTE);
                    perms.add(PosixFilePermission.OWNER_READ);
                    perms.add(PosixFilePermission.OWNER_WRITE);
                    Files.setPosixFilePermissions(foldersBasedir, perms);
                } catch (IOException e) {
                    logInfo("Could not set permissions to base path for folders: "
                            + foldersBasedir + ". " + e);
                }
            }
            PathUtils.maintainDesktopIni(getController(), foldersBasedir);
            // PFC-2538
            try {
                if (ConfigurationEntry.COPY_GETTING_STARTED_GUIDE
                        .getValueBoolean(getController())) {
                    Path gsFile = foldersBasedir
                            .resolve(Constants.GETTING_STARTED_GUIDE_FILENAME);
                    if (Files.notExists(gsFile)) {
                        Util.copyResourceTo(
                                Constants.GETTING_STARTED_GUIDE_FILENAME, null,
                                gsFile, false, true);
                    }
                }
            } catch (Exception e) {
                logWarning("Unable to copy getting started guide. " + e);
            }
        } else {
            logWarning("Unable to access base path for folders: "
                    + foldersBasedir);
        }
        // Save folder base path to registry
        PreferencesEntry.FOLDER_BASE_PATH.setValue(getController(), baseDir);
        ConfigurationEntry.FOLDER_BASEDIR.setValue(getController(), baseDir);
        getController().saveConfig();

        return ok;
    }

    private void fixPFS3334() {
        String tm = ConfigurationEntry.DEFAULT_TRANSFER_MODE.getValue(getController());
        // folder.scan.continuous
        // folder.scan.24.hours
        if (StringUtils.isNotBlank(tm) && !tm.equals("folder.scan.continuous") && !tm.equals("folder.scan.24.hours")) {
            return;
        }

        // Reset to default
        logInfo("PFS-3334: Fixing default transfer mode");

        final Properties config = getController().getConfig();
        ConfigurationEntry.DEFAULT_TRANSFER_MODE.setValue(config,
                ConfigurationEntry.DEFAULT_TRANSFER_MODE.getDefaultValue());

        // Find all folder entries.
        Set<String> entryIds = FolderSettings.loadEntryIds(config);

        for (final String folderEntryId : entryIds) {
            FolderSettings folderSettings = FolderSettings.load(
                    getController(), folderEntryId);
            // false,false,false,false,0,false,12,0,m,Manual Sync,false
            if (folderSettings.getSyncProfile().equals(SyncProfile.MANUAL_SYNCHRONIZATION)) {
                String folderName = FolderSettings.loadFolderName(
                        getController().getConfig(), folderEntryId);
                logWarning("PFS-3334: Fixed transfer mode for folder " + folderName + ". EntryID: " + folderEntryId);
                config.setProperty(PREFIX_V4 + folderEntryId + SYNC_PROFILE,
                        ConfigurationEntry.DEFAULT_TRANSFER_MODE.getValue(config));
            }
        }
        logWarning("PFS-3334: Fixed default transfer mode. All back to normal.");
        getController().saveConfig();
    }

    private void processV4Format() {

        final Properties config = getController().getConfig();

        // ---------------------------------------------------------------------
        // Phase 1: Discovery – FolderInfos & Settings laden und klassifizieren
        // ---------------------------------------------------------------------

        Set<String> entryIds = FolderSettings.loadEntryIds(config);

        Map<FolderInfo, FolderSettings> topLevelFolders = new LinkedHashMap<>();
        Map<FolderInfo, FolderSettings> subFolders = new LinkedHashMap<>();

        for (String folderEntryId : entryIds) {
            try {
                String folderId = config.getProperty(PREFIX_V4 + folderEntryId + ID);
                if (StringUtils.isBlank(folderId)) {
                    logFine("Folder id blank. Removed illegal folder config entry: " + folderEntryId);
                    removeConfigEntries(folderEntryId);
                    continue;
                }

                String folderName = FolderSettings.loadFolderName(config, folderEntryId);
                if (StringUtils.isBlank(folderName)) {
                    logWarning("Foldername not found. Removed illegal folder config entry: "
                            + folderName + '/' + folderEntryId);
                    removeConfigEntries(folderEntryId);
                    continue;
                }

                // Load later if folder id should be taken from account
                if (folderId.contains(FolderSettings.FOLDER_ID_FROM_ACCOUNT)) {
                    logFine("Folder load scheduled after first login: " + folderName + '/' + folderEntryId);
                    onLoginFolderEntryIds.add(folderEntryId);
                    continue;
                }

                FolderSettings folderSettings = FolderSettings.load(getController(), folderEntryId);
                if (folderSettings == null) {
                    logWarning("Unable to load folder settings. Removed folder config entry: "
                            + folderName + '/' + folderEntryId);
                    removeConfigEntries(folderEntryId);
                    continue;
                }

                FolderInfo foInfo = FolderInfoFactory.readFrom(folderSettings.getLocalBaseDir());
                if (foInfo == null) {
                    // Parent unknown. The entry is filed under the top folders below - PFC-3640: a server takes the
                    // parent from the storage location (Folder#checkTopAndSubfolderRelation), a client from its server.
                    if (isFine()) {
                        logFine(folderName + '/' + folderEntryId + ": No FolderInfo meta-data file below "
                            + folderSettings.getLocalBaseDir() + ", parent unknown");
                    }
                    foInfo = lookupInstance(folderId, folderName);
                } else if (!foInfo.getId().equals(folderId)) {
                    String folderIdFromFile = foInfo.getId();
                    foInfo = unmarshallExistingFolder(
                            folderId,
                            folderName,
                            foInfo.getVersion(),
                            foInfo.getParent());
                    logInfo(foInfo + ": Adjusted ID, found in 'FolderInfo' meta-data file: "
                            + folderIdFromFile + ". Set from config to " + foInfo.getId());
                }

                // Fix for PFS-2319: Repair broken encrypted folders
                if (folderSettings.getLocalBaseDirString().equals(Constants.FOLDER_ENCRYPTED_CONTAINER_ROOT_DIR)) {

                    String recoveredName = folderName + Constants.FOLDER_ENCRYPTION_SUFFIX;
                    Path recoveredBaseDir = getFoldersBasedir().resolve("RECOVERED").resolve(recoveredName);
                    Path temporaryBasePath = PathUtils.createEmptyDirectory(recoveredBaseDir);
                    folderSettings = folderSettings.changeBaseDir(temporaryBasePath);

                    logWarning("Repaired broken encrypted Folder " + recoveredName + "/" + foInfo.getId()
                            + ". New storage path: " + temporaryBasePath);
                }

                if (foInfo.isSubFolder()) {
                    subFolders.put(foInfo, folderSettings);
                } else {
                    topLevelFolders.put(foInfo, folderSettings);
                }

            } catch (Exception e) {
                logWarning("Problem loading folder config entry " + folderEntryId, e);
            }
        }

        // ---------------------------------------------------------------------
        // Phase 2: Execution – begrenzte Parallelität (2 × CPU)
        // ---------------------------------------------------------------------

        // PFC-3543: top folders are created (and scanned) BEFORE their subfolders exist. Seed the
        // interrupted-subfolder index from the configuration so no top folder scan descends into an
        // interrupted subtree during that window. inheritsPermissions() reports "inherits" while the
        // feature is disabled, so nothing is seeded then.
        boolean seeded = false;
        for (Map.Entry<FolderInfo, FolderSettings> e : subFolders.entrySet()) {
            if (e.getKey().inheritsPermissions()) {
                continue;
            }
            interruptedSubFolders.seed(e.getKey(), e.getValue().getLocalBaseDir());
            seeded = true;
        }
        if (seeded) {
            refreshInterruptedSubFolders();
        }

        int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);

        ExecutorService executor = Executors.newFixedThreadPool(
                threads,
                r -> {
                    Thread t = new Thread(r, "Folder-loader");
                    t.setDaemon(true);
                    return t;
                }
        );

        /* PFC-3620: restoring the folders of the configuration has nothing to persist, and the
         * suspension says so instead of relying on the startup order. It happens to be a no-op today
         * - start() runs before the controller marks itself started and saveConfig() returns early
         * until then - but that order must not be what protects a server with 8,500 folders from
         * 8,500 configuration rewrites. */
        setSuspendConfigSave(true);
        try {
            // -------------------------------------------------------------
            // Phase 2.1: Top-Level-Folder erstellen
            // -------------------------------------------------------------

            List<Future<?>> topLevelTasks = new ArrayList<>();

            for (Map.Entry<FolderInfo, FolderSettings> e : topLevelFolders.entrySet()) {
                FolderInfo foInfo = e.getKey();
                FolderSettings folderSettings = e.getValue();

                topLevelTasks.add(
                        executor.submit(() -> {
                            if (hasJoinedFolder(foInfo)) {
                                return;
                            }
                            try {
                                if (ConfigurationEntry.FOLDER_CREATE_ON_STARTUP.getValueBoolean(getController())
                                        && Files.notExists(folderSettings.getLocalBaseDir())) {
                                    Files.createDirectories(folderSettings.getLocalBaseDir());
                                }

                                createFolder(foInfo, folderSettings, true);
                            } catch (Exception ex) {
                                logWarning("Problem creating top-level folder " + foInfo, ex);
                            }
                        })
                );
            }

            // Explizite Barriere: Alle Top-Level-Folder müssen abgeschlossen sein
            for (Future<?> f : topLevelTasks) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    logWarning("Top-level folder creation failed", e);
                }
            }

            // -------------------------------------------------------------
            // Phase 2.2: Subfolder erstellen
            // -------------------------------------------------------------

            /* PFS-5881: the ones that hold a database first. A subfolder that inherits has none of
               its own and borrows the one of the interrupted folder above it, which it looks for while
               it is being built - created side by side, it regularly found nothing and took the top
               folder's instead, where every reader of that subtree then searched in vain. Each folder
               refreshes the barrier index as it registers (createFolder0), so the second pass finds
               what the first one created. */
            Map<FolderInfo, FolderSettings> holders = new LinkedHashMap<>();
            Map<FolderInfo, FolderSettings> dependents = new LinkedHashMap<>();

            for (Map.Entry<FolderInfo, FolderSettings> e : subFolders.entrySet()) {
                (e.getKey().inheritsPermissions() ? dependents : holders).put(e.getKey(), e.getValue());
            }

            for (Map<FolderInfo, FolderSettings> pass : List.of(holders, dependents)) {
                List<Future<?>> subFolderTasks = new ArrayList<>();

                for (Map.Entry<FolderInfo, FolderSettings> e : pass.entrySet()) {
                    FolderInfo foInfo = e.getKey();
                    FolderSettings folderSettings = e.getValue();

                    subFolderTasks.add(
                            executor.submit(() -> {
                                try {
                                    if (hasJoinedFolder(foInfo)) {
                                        return;
                                    }
                                    Folder topFolder = foInfo.getTopFolder().getFolder(getController());
                                    if (topFolder == null) {
                                        logWarning(foInfo + ": top folder missing, skipping subfolder creation.");
                                        return;
                                    }

                                    createFolder(foInfo, folderSettings, true);
                                } catch (Exception ex) {
                                    logWarning("Problem creating subfolder " + foInfo, ex);
                                }
                            })
                    );
                }

                for (Future<?> f : subFolderTasks) {
                    try {
                        f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        logWarning("Subfolder creation failed", e);
                    }
                }
            }

        } finally {
            executor.shutdown();
            setSuspendConfigSave(false);
            // PFC-3543: all subfolders from the configuration exist now (or failed and were
            // logged) - end the startup bridge, the mounted-folder refresh is the authority again.
            interruptedSubFolders.clearSeeds();
            refreshInterruptedSubFolders();
        }
    }

    /**
     * Starts the folder repo maintenance thread
     */
    public void start() {
        if (!ConfigurationEntry.FOLDER_REPOSITORY_ENABLED
                .getValueBoolean(getController())) {
            logWarning("Not starting FolderRepository. disabled by config");
            return;
        }

        folderScanner.start();

        // Now start thread
        myThread = new Thread(this, getClass().getName());
        // set to min priority
        myThread.setPriority(Thread.MIN_PRIORITY);
        myThread.start();

        // Start file requestor
        fileRequestor.start();

        // Defer 2 minutes, so it is not 'in-your-face' at start up.
        // Also run this every minute.
        getController().scheduleAndRepeat(new CheckSyncTask(),
                1000L * Constants.FOLDER_UNSYNCED_CHECK_DELAY,
                Constants.MILLIS_PER_MINUTE);

        // ============
        // Monitor the default directory for possible new folders.
        // ============

        scanBaseDirFuture = getController().getThreadPool()
                .scheduleWithFixedDelay(() -> {
                    scanBasedir();
                }, 10L, 10L, TimeUnit.SECONDS);

        locking.start();

        // PFS-3618 / PFS-1956
        boolean is0byteRecoveryRun = getController().getPreferences()
                .getBoolean("is0byteRecoveryRun", false);
        if (!is0byteRecoveryRun && ConfigurationEntry.RECOVER_0BYTE_FILES
                .getValueBoolean(getController())
                && !getController().getMySelf().isServer())
        {
            getController().getIOProvider().startIO(() -> {
                try {
                    restoreZeroByteFiles();
                    getController().getPreferences()
                            .putBoolean("is0byteRecoveryRun", true);
                } catch (RuntimeException re) {
                    logSevere("An error occured while trying to recover zero byte files: " + re, re);
                }
            });
        }

        started = true;
    }

    /**
     * Restore files that are zero bytes big and changed by the server.
     * This was an issue with a previous version of the clustering protocol.
     * PFS-1956
     */
    private void restoreZeroByteFiles() {
        logFine("Start recovering 0-byte files.");
        for (Folder folder : getFolders()) {
            FileArchiver fa = folder.getFileArchiver();

            for (FileInfo file : folder.getKnownFiles()) {
                logFine("Checking for " + file);

                // Only if there is a version in the history and the last modifier is a server
                if (file.getModifiedBy().getNode(getController(), true).isServer()
                        && file.getModifiedByAccount() == null && fa.hasArchivedFileInfo(file))
                {
                    Path fileOnDisk = file.getDiskFile(this);
                    if (Files.notExists(fileOnDisk)) {
                        continue;
                    }
                    try {
                        // Check the file size to be 0 bytes
                        if (Files.size(fileOnDisk) == 0) {
                            logFine(
                                    file + " has archived file and was lastly changed by a server "
                                            + file.getModifiedBy()
                                            + " and has a size of 0 bytes");
                            List<FileInfo> history = fa.getSortedArchivedFilesInfos(file);
                            if (history.isEmpty()) {
                                logFine("No history of file " + file);
                                continue;
                            }
                            FileInfo toRestore = history.get(history.size() - 1);

                            // Now, only restore when the version of the file in
                            // the history is lesser than the version of the
                            // file itself.
                            if (toRestore.getVersion() < file.getVersion()) {
                                logInfo(
                                        "Restoring " + file + " to previous version "
                                                + toRestore.getVersion());
                                fa.restore(toRestore, fileOnDisk);
                            } else {
                                logFine("Not restoring " + file
                                        + " with version " + file.getVersion()
                                        + " to " + toRestore.getVersion());
                            }
                        }
                    } catch (IOException e) {
                        logWarning(
                                "Could not check file size while trying to restore last version of "
                                        + file, e);
                    }
                }
            }
        }
    }

    /**
     * Shuts down folder repo
     */
    public void shutdown() {
        if (scanBaseDirFuture != null) {
            // Stop any further scan
            getController().removeScheduled(scanBaseDirFuture);
            // Wait for a running task to finish
            // PFC-2798 -> commented may block when #createFolder is saving the
            // configuration
//            addAndRemoveFolderLock.lock();
//            addAndRemoveFolderLock.unlock();
        }

        synchronized (folderMembershipSynchronizerLock) {
            if (folderMembershipSynchronizer != null) {
                folderMembershipSynchronizer.canceled.set(true);
            }
        }
        folderScanner.shutdown();

        if (myThread != null) {
            myThread.interrupt();
        }
        synchronized (scanTrigger) {
            scanTrigger.notifyAll();
        }

        // Stop file requestor
        fileRequestor.shutdown();

        shutdownIndexes();

        // shutdown all folders
        for (Folder metaFolder : metaFolders.values()) {
            metaFolder.shutdown();
        }
        for (Folder folder : folders.values()) {
            folder.shutdown();
        }
        // make sure that on restart of folder the folders are freshly read
        folders.clear();
        metaFolders.clear();
        // PFC-3543: no folders left, so no interrupted subfolders left either.
        interruptedSubFolders.unregister();

        locking.shutdown();

        try {
            if (Spacetree.isSupported(getController())) {
                Spacetree.uninstall();
            }
        } catch (Exception e) {
            logWarning("Unable to uninstall Spacetree Windows-Explorer integration. " + e.getMessage(), e);
        }

        logFine("Stopped");
    }

    /**
     * @return the default basedir for all folders. basedir is just suggested
     */
    public String getFoldersBasedirString() {
        return getFoldersBasedir() != null ? getFoldersBasedir()
                .toAbsolutePath().toString() : null;
    }

    /**
     * @return the default basedir for all folders. basedir is just suggested
     */
    public Path getFoldersBasedir() {
        if (foldersBasedir == null) {
            initFoldersBasedir();
        }

        return foldersBasedir;
    }

    /**
     * Sets the new base path
     *
     * @param path
     */
    public void setFoldersBasedir(String path) {
        if (path == null) {
            ConfigurationEntry.FOLDER_BASEDIR.removeValue(getController());
            return;
        }
        String oldEntryConfig = ConfigurationEntry.FOLDER_BASEDIR.getValue(getController());
        String oldEntryPrefs = PreferencesEntry.FOLDER_BASE_PATH.getValueString(getController());
        ConfigurationEntry.FOLDER_BASEDIR.setValue(getController(), path);
        PreferencesEntry.FOLDER_BASE_PATH.setValue(getController(), path);
        if (!initFoldersBasedir()) {
            // PF-898: Reset
            ConfigurationEntry.FOLDER_BASEDIR.setValue(getController(), oldEntryConfig);
            PreferencesEntry.FOLDER_BASE_PATH.setValue(getController(), oldEntryPrefs);
        }
    }

    /**
     * @return the file requestor
     */
    public FileRequestor getFileRequestor() {
        return fileRequestor;
    }

    /**
     * @param info
     * @return if folder is in repo
     */
    public boolean hasJoinedFolder(FolderInfo info) {
        if (!info.isMetaFolder()) {
            return folders.containsKey(info);
        }
        for (Folder folder : metaFolders.values()) {
            if (folder.getInfo().equals(info)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param folderId
     * @return the folder by folder id, or null if folder is not found
     */
    public Folder getFolder(String folderId) {
        return getFolder(lookupInstance(folderId));
    }

    /**
     * @param info
     * @return the folder by info, or null if folder is not found
     */
    public Folder getFolder(FolderInfo info) {
        if (!info.isMetaFolder()) {
            return folders.get(info);
        }
        // #1548: Speed this up.
        for (Folder metaFolder : metaFolders.values()) {
            if (metaFolder.getInfo().equals(info)) {
                return metaFolder;
            }
        }
        return null;
    }

    public List<FileInfo> searchFiles(Collection<Folder> folders,
                                      FileInfoCriteria criteria) {
        return searchFiles(folders, criteria, null);
    }

    /**
     * PFS-6163: {@link #searchFiles(Collection, FileInfoCriteria)}, telling how many folders it left out.
     *
     * @param leftOut counts the folders not searched: all of them without a free permit, the ones past the time budget
     *                otherwise. May be null.
     */
    public List<FileInfo> searchFiles(Collection<Folder> folders, FileInfoCriteria criteria, AtomicInteger leftOut) {
        Reject.ifNull(folders, "Folders");
        Reject.ifNull(criteria, "Criteria");

        Semaphore searches = globalSearches(getController());
        /* A third of the time a search may take: waiting longer than that for a turn leaves too little
         * of the budget to answer with anything worth reading. */
        long queueWaitMS = 1000L * ConfigurationEntry.SEARCH_TIMEOUT_SECONDS.getValueInt(getController()) / 3;
        // PFS-5856: one permit per search, counted over the whole server - see globalSearches.
        try {
            if (!searches.tryAcquire(queueWaitMS, TimeUnit.MILLISECONDS)) {
                logWarning("File search refused: none of the " + searches.availablePermits()
                    + " permits free within " + queueWaitMS + "ms, " + searches.getQueueLength()
                    + " waiting. keywords=" + criteria.getKeyWords());
                addLeftOut(leftOut, folders.size());
                return Collections.emptyList();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            addLeftOut(leftOut, folders.size());
            return Collections.emptyList();
        }
        try {
            return searchFilesWithinBudget(folders, criteria, leftOut);
        } finally {
            searches.release();
        }
    }

    /** How many permits the two limiters were built with, so a changed configuration rebuilds them. */
    private static volatile int builtFor;

    /** The server-wide limit on searches, rebuilt when the configuration says another number. */
    private static Semaphore globalSearches(Controller controller) {
        rebuildLimitsIfChanged(controller);
        return globalSearches;
    }

    /** How much searching may run at once, never less than two of anything. */
    private static int concurrency(Controller controller) {
        return Math.max(2, ConfigurationEntry.SEARCH_CONCURRENCY.getValueInt(controller));
    }

    /** The server-wide limit on folder searches, rebuilt when the configuration says another number. */
    private static Semaphore searchedFolders(Controller controller) {
        rebuildLimitsIfChanged(controller);
        return searchedFolders;
    }

    /**
     * PFS-5863: both limiters carry the number they were built with, and a configuration that says
     * another one builds them anew - built once, search.concurrency only ever took effect on a restart,
     * which is no way to tune a running server. Permits held by a search under way go back into the
     * semaphore they came from, which is then nobody's: the old limit lets go of the last searches under
     * it while the new one starts empty.
     */
    private static void rebuildLimitsIfChanged(Controller controller) {
        int permits = concurrency(controller);
        if (globalSearches != null && searchedFolders != null && builtFor == permits) {
            return;
        }
        synchronized (FolderRepository.class) {
            if (globalSearches == null || searchedFolders == null || builtFor != permits) {
                globalSearches = new Semaphore(permits);
                searchedFolders = new Semaphore(permits);
                builtFor = permits;
            }
        }
    }

    private static void addLeftOut(AtomicInteger leftOut, int folders) {
        if (leftOut != null) {
            leftOut.addAndGet(folders);
        }
    }

    /** The search itself, with its permit held - see {@link #searchFiles}. */
    private List<FileInfo> searchFilesWithinBudget(Collection<Folder> folders,
                                                   FileInfoCriteria criteria, AtomicInteger leftOut) {
        /* Cap the number of folder searches running at once so the searches never flood the shared IO
         * pool. Each task holds a permit until it finished. PFS-5863: a folder search waits on its index
         * far more than it computes, so the count is a configured one and no longer a multiple of the
         * cores - searching a workspace of 572 subfolders four at a time took 14 seconds. */
        Semaphore limiter = searchedFolders(getController());

        long started = System.currentTimeMillis();
        long deadline = started
            + 1000L * ConfigurationEntry.SEARCH_TIMEOUT_SECONDS.getValueInt(getController());
        int skipped = 0;

        /* PFS-5851: the domain of every folder searched goes into criteria of ours, so the ones the
         * caller passed are left alone - a cluster search hands that very object to the other nodes
         * while this one runs. One copy does: the domain added is always this node, and nothing
         * else writes into them any more (see Folder.searchIndexOfTopFolder). */
        FileInfoCriteria searched = new FileInfoCriteria(criteria);

        List<FileInfo> results = new ArrayList<>();
        List<Future<List<FileInfo>>> futures = new ArrayList<>(folders.size());
        for (Folder folder : folders) {
            if (folder == null) {
                continue;
            }
            searched.addMySelf(folder);
            // PFS-5856: past the budget nothing more is started - see SEARCH_BUDGET_MS.
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                skipped++;
                continue;
            }
            try {
                if (!limiter.tryAcquire(left, TimeUnit.MILLISECONDS)) {
                    skipped++;
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            FutureTask<List<FileInfo>> task = new FutureTask<>(() -> {
                try {
                    return folder.searchFiles(searched);
                } catch (RuntimeException e) {
                    logWarning("Unable to search folder " + folder + ": " + e, e);
                    return Collections.<FileInfo>emptyList();
                } finally {
                    limiter.release();
                }
            });
            if (getController().getIOProvider().startIO(task) != null) {
                futures.add(task);
            } else {
                // Not submitted (e.g. during shutdown) -> the task never runs, so release the permit here.
                limiter.release();
            }
        }

        int answered = 0;
        for (int i = 0; i < futures.size(); i++) {
            try {
                long left = Math.max(0, deadline - System.currentTimeMillis());
                results.addAll(futures.get(i).get(left, TimeUnit.MILLISECONDS));
                answered++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                skipped += futures.size() - i;
                break;
            } catch (TimeoutException e) {
                /* PFS-5856: the budget is spent. Everything still outstanding is cancelled - a task
                 * that has not started never will - and the caller gets what was found so far,
                 * instead of a request thread waiting for an answer nobody is listening to. */
                for (int rest = i; rest < futures.size(); rest++) {
                    futures.get(rest).cancel(true);
                }
                skipped += futures.size() - i;
                break;
            } catch (ExecutionException e) {
                logWarning("Unable to search folder: " + e.getCause(), e);
            }
        }
        addLeftOut(leftOut, skipped);
        if (skipped > 0) {
            logWarning("File search gave up after " + (System.currentTimeMillis() - started) + "ms: "
                + answered + " of " + folders.size() + " folder(s) answered, " + skipped
                + " left out. keywords=" + criteria.getKeyWords());
        }

        long took = System.currentTimeMillis() - started;
        if (took > SLOW_SEARCH_THRESHOLD_MS) {
            logWarning("Slow file search: took " + took + "ms, keywords=" + criteria.getKeyWords()
                + ", folders=" + folders.size() + ", hits=" + results.size() + ", path=" + criteria.getPath()
                + ", type=" + criteria.getType() + ", recursive=" + criteria.isRecursive());
        }
        return results;
    }

    /**
     * All real-folders WITHOUT Meta-folders (#1548) and WITHOUT unmounted
     * {@link Folder Folders}. Returns the indirect reference to the internal
     * {@link ConcurrentMap}. Contents may change after get.
     *
     * @return the folders as unmodifiable collection
     */
    public Collection<Folder> getFolders() {
        return getFolders(false);
    }

    /**
     * All real-folders WITH or WITHOUT Meta-folders (#1548). Returns the
     * indirect reference to the internal {@link ConcurrentMap}. Contents may
     * changed after get.
     *
     * @param includeMetaFolders
     * @return the folders as unmodifiable collection
     */
    public Collection<Folder> getFolders(boolean includeMetaFolders) {
        if (!includeMetaFolders) {
            return Collections.unmodifiableCollection(folders.values());
        }
        CompositeCollection<Folder> composite = new CompositeCollection<Folder>();
        composite.addComposited(folders.values(), metaFolders.values());
        return Collections.unmodifiableCollection(composite);
    }

    /**
     * PFC-3543: The index of the currently interrupted subfolders. Used by
     * {@link Folder} on the scan/watcher/DAO hot path to keep the subtree of an
     * interrupted subfolder out of this folder's database.
     *
     * @return the interrupted subfolder index (never {@code null})
     */
    InterruptedSubFolderIndex getInterruptedSubFolders() {
        return interruptedSubFolders;
    }

    /**
     * PFC-3543: Recomputes the interrupted-subfolder index from the current folders.
     * The repository is the authority for structural changes; it is called on the rare
     * events that can change the set - a folder is mounted, removed or renamed, or a
     * subfolder's inheritance interruption is toggled ({@link Folder#setInheritsPermissions}).
     */
    void refreshInterruptedSubFolders() {
        interruptedSubFolders.refresh(folders.values());
    }

    /**
     * PFC-3543: Forgets a subfolder that is GONE for good - deleted, not merely unmounted
     * <p>
     * A seed is retired when its folder mounts, and that is its only way out: everything else stays
     * a barrier, because "not mounted yet" is precisely what a seed says. A deleted subfolder never
     * mounts again, so its barrier outlives it and keeps a path reserved for a folder that no
     * longer exists - the top folder is then refused every write below it
     * ("Skipped scan - inside interrupted subfolder") and nothing owns the path instead.
     * <p>
     * Not in {@link #removeFolder}: that is the plain unmount as well, and there the barrier has to
     * survive for the next mount. Only the caller that DELETES a folder may say this.
     *
     * @param subFolder the subfolder that no longer exists
     */
    public void forgetInterruptedSubFolder(FolderInfo subFolder) {
        if (interruptedSubFolders.dropSeed(subFolder)) {
            refreshInterruptedSubFolders();
        }
    }

    /**
     * PFC-3543: Seeds the interrupted-subfolder index with a subfolder KNOWN to be interrupted whose
     * {@link Folder} object is not mounted yet - the server knows them from its database before any
     * mount, the client from its configuration. The top folder's (asynchronous) scan must ignore the
     * subtree already in the window before the subfolder mounts; the seed is dropped automatically
     * once it does. Additive and idempotent.
     *
     * PFS-5814: Takes the whole workspace at once. A refresh walks all folders of the repository and
     * rebuilds the barrier snapshot of the process, so it must not happen per subfolder - and not at
     * all when every seed is already there, which is what a mount of an already known workspace finds.
     *
     * @param subFolders the interrupted subfolders with their local bases, derived as top folder base
     *                   plus location
     */
    public void seedInterruptedSubFolders(Map<FolderInfo, Path> subFolders) {
        Reject.ifNull(subFolders, "SubFolders");
        if (subFolders.isEmpty()) {
            return;
        }
        long version = interruptedSubFolders.seedAll(subFolders);
        if (version > 0) {
            interruptedSubFolders.publishSeeds(version, folders.values());
        }
    }

    /**
     * @return the number of folders. Does NOT include the meta-folders (#1548).
     */
    public int getFoldersCount() {
        return getFoldersCount(false);
    }

    /**
     * @param includeMetaFolders
     * @return the number of folders
     */
    public int getFoldersCount(boolean includeMetaFolders) {
        return folders.size() + (includeMetaFolders ? metaFolders.size() : 0);
    }

    /**
     * Returns all subfolders belonging to the specified top-level folder.
     *
     * <p>
     * A <em>top-level folder</em> represents a logical root, while <em>subfolders</em>
     * are folders that are explicitly marked as subfolders and associated with the
     * given top-level folder.
     * </p>
     *
     * <h3>Folder Structure Example</h3>
     *
     * <pre>{@code
     * /projects                    (top folder)
     * ├── alpha                    (subfolder)
     * ├── beta                     (subfolder)
     * │   ├── docs                 (subfolder)
     * │   └── tmp                  (directory, NOT a subfolder)
     * └── internal                 (directory, NOT a subfolder)
     * }</pre>
     *
     * <p>
     * In this example:
     * <ul>
     *   <li>{@code alpha}, {@code beta}, and {@code beta/docs} are marked as subfolders</li>
     *   <li>{@code beta/tmp} and {@code internal} exist in the directory tree but are
     *       <strong>not</strong> marked as subfolders and are therefore ignored</li>
     * </ul>
     * </p>
     *
     * <h3>Resulting Map for {@code topFolder = /projects}</h3>
     *
     * <pre>{@code
     * {
     *   "alpha"      -> Folder(alpha),
     *   "beta"       -> Folder(beta),
     *   "beta/docs"  -> Folder(beta/docs)
     * }
     * }</pre>
     *
     * <p>
     * The map is sorted by the relative folder name.
     * Directories that are not explicitly marked as subfolders are excluded,
     * even if they are located beneath the top-level folder in the hierarchy.
     * </p>
     *
     * PFC-3543: A SUBFOLDER may be passed as well, and then its own subfolders are returned - keyed by
     * their location relative to IT. Subfolders nest (an interrupted one below an interrupted one), and
     * their stored location is always in top-folder coordinates, so the children of a subfolder are the
     * subfolders of the same top folder whose location lies inside its own. Reading a nested subfolder
     * used to be impossible for that reason: whoever resolved a path landed on the subfolder and could
     * not ask it for its children, which made everything below the second level invisible.
     *
     * @param folder
     *         the folder whose subfolders should be returned - a top folder or a subfolder;
     *         must not be {@code null}
     * @return
     *         a sorted {@link Map} mapping {@link DirectoryInfo} instances - in the coordinates of
     *         {@code folder} - to their corresponding {@link Folder} objects;
     *         empty if no matching subfolders exist
     */
    public Map<DirectoryInfo, Folder> getSubFolders(Folder folder) {
        Reject.ifNull(folder, "Folder");

        Map<DirectoryInfo, Folder> subFolders = new TreeMap<>(Comparator.comparing(FileInfo::getRelativeName));
        subFolders.put(folder.getBaseDirectoryInfo(), folder);

        FolderInfo topFolderInfo = folder.isTopFolder() ? folder.getInfo() : folder.getInfo().getTopFolder();
        String ownLocation = folder.isTopFolder() ? "" : folder.getInfo().getLocation().getRelativeName() + "/";
        for (Folder candidate: folders.values()) {
            if (!candidate.isSubFolder() || !topFolderInfo.equals(candidate.getInfo().getTopFolder())) {
                continue;
            }
            DirectoryInfo location = candidate.getInfo().getLocation();
            if (folder.isTopFolder()) {
                subFolders.put(location, candidate);
                continue;
            }
            // Only what lies below the addressed subfolder, expressed relative to it.
            if (!location.getRelativeName().startsWith(ownLocation)) {
                continue;
            }
            subFolders.put((DirectoryInfo) FileInfoFactory.mapToSubFolder(location, folder.getInfo()),
                candidate);
        }
        return subFolders;
    }

    public int getFolderProblemsCount() {
        int i = 0;
        for (Folder folder : getFolders()) {
            i += folder.getProblems().size();
        }
        return i;
    }

    /**
     * @return an unmodifiable, but thread safe collection of all joined real
     * folders, does NOT include meta-folders (#1548)
     */
    public Collection<FolderInfo> getJoinedFolderInfos() {
        return Collections.unmodifiableCollection(folders.keySet());
    }

    /**
     * Finds an folder on the give target directory.
     *
     * @param targetDir
     * @return the folder with the targetDir as local base or null if not found
     */
    public Folder findExistingFolder(Path targetDir) {
        return findExistingFolder(targetDir, true);
    }

    /**
     * Finds an folder on the give target directory.
     *
     * @param targetDir
     * @param toRealPath if paths should be checked against their "real" paths. Costs
     *                   extra I/O
     * @return
     */
    public Folder findExistingFolder(Path targetDir, boolean toRealPath) {
        if (!targetDir.isAbsolute()) {
            targetDir = foldersBasedir.resolve(targetDir);
            logInfo("Original path: " + targetDir + ". Choosen relative path: " + targetDir);
        }

        if (!toRealPath) {
            Optional<Folder> cached = existingFolderCache.getValidEntry(targetDir);
            // null means cache miss, an empty Optional means the cached answer is "no folder here"
            if (cached != null) {
                return cached.orElse(null);
            }
        }

        Path targetRealPath = null;
        if (toRealPath) {
            try {
                targetRealPath = targetDir.toRealPath();
            } catch (IOException e) {
                logFine(targetDir + ": Unable to access. " + e);
            }
        }
        Folder found = null;
        for (Folder folder : getFolders()) {
            if (folder.getLocalBase().equals(targetDir)) {
                found = folder;
                break;
            }
            if (targetRealPath != null) {
                try {
                    if (folder.getCommitOrLocalDir().toRealPath().equals(targetRealPath)) {
                        found = folder;
                        break;
                    }
                } catch (IOException e) {
                    logFine(folder.getLocalBase() + ": Unable to access. " + e);
                }
            }
        }
        if (!toRealPath) {
            existingFolderCache.put(targetDir, Optional.ofNullable(found));
        }
        return found;
    }

    /**
     * Finds an folder with the give folder name. Search is non-case sensitive!
     *
     * @param folderName
     * @return the folder with the given name or null if not found
     */
    public Folder findExistingFolder(String folderName) {
        for (Folder folder : getController().getFolderRepository().getFolders()) {
            if (folder.getName().equalsIgnoreCase(folderName)) {
                return folder;
            }
        }
        return null;
    }

    /**
     * Find the folder that contains the file sprecified by {@code pathName}.
     *
     * @param path
     * @return The folder containing the file
     */
    public Folder findContainingFolder(Path path) {
        for (Folder folder : folders.values()) {
            if (path.startsWith(folder.getLocalBase().toAbsolutePath())) {
                return folder;
            }
        }
        return null;
    }

    /**
     * PFS-5850: Whether this folder is being moved at this moment.
     * <p>
     * A move unmounts the folder, moves its directory and mounts it again at the new place. In that
     * window the folder's data and its registration disagree on purpose, and the scan of the folder
     * above would "repair" exactly that: it sees the old directory gone and dissolves the share. It
     * asks here first and leaves the move alone.
     *
     * @param folderInfo the folder to ask about, may be {@code null}
     * @return {@code true} while a move of that folder is in flight
     */
    public boolean isMoving(FolderInfo folderInfo) {
        return folderInfo != null && movingFolderIds.contains(folderInfo.getId());
    }

    /** Marks a folder as being moved, or lets it go again. Both halves belong in a try/finally. */
    void setMoving(FolderInfo folderInfo, boolean moving) {
        if (folderInfo == null) {
            return;
        }
        if (moving) {
            movingFolderIds.add(folderInfo.getId());
        } else {
            movingFolderIds.remove(folderInfo.getId());
        }
    }

    public Folder findSubFolder(DirectoryInfo directoryInfo) {

        directoryInfo = FileInfoFactory.mapToTopFolder(directoryInfo);

        for (Folder folder : getController().getFolderRepository().getFolders()) {
            if (folder.isTopFolder()) {
                continue;
            }
            if (folder.getInfo().getLocation().equals(directoryInfo)) {
                return folder;
            }
        }

        return null;
    }

    /**
     * PFS-5510: The nearest MOUNTED shared subfolder that encloses the addressed location
     * ({@code folder} + {@code relativeName}) - so a directory/file deeper inside a shared subfolder
     * resolves to that subfolder, not just an exact subfolder root. Accepts a top folder or a
     * subfolder as input. Thin adapter over
     * {@link FolderInfo#findEnclosingSubFolder(java.util.Collection, FolderInfo, String)} with the
     * mounted subfolders as candidates. Returns {@code null} if no mounted shared subfolder encloses
     * the location.
     *
     * @param folder       the addressed folder (top folder or shared subfolder)
     * @param relativeName the addressed directory/file path relative to {@code folder}, may be blank
     * @return the enclosing mounted subfolder, or {@code null}
     */
    public Folder findEnclosingSubFolder(FolderInfo folder, String relativeName) {
        if (folder == null || relativeName == null) {
            return null;
        }
        /* Ground truth is the mounted Folder's CURRENT info (the map keys may be stale versions, FolderInfo
         * .equals compares only the id), so the candidates come from Folder.getInfo(). Only the subfolders of
         * the addressed workspace can enclose the path, and this runs per request: filtering while walking
         * keeps a system without shared subfolders - the normal one - at zero allocations, instead of building
         * a list of every mounted folder first. */
        FolderInfo top = folder.isSubFolder() ? folder.getTopFolder() : folder;
        List<FolderInfo> candidates = null;
        for (Folder candidate : folders.values()) {
            FolderInfo candidateInfo = candidate.getInfo();
            if (!candidateInfo.isSubFolder() || !top.equals(candidateInfo.getTopFolder())) {
                continue;
            }
            if (candidates == null) {
                candidates = new ArrayList<>();
            }
            candidates.add(candidateInfo);
        }
        if (candidates == null) {
            return null;
        }
        FolderInfo enclosing = FolderInfo.findEnclosingSubFolder(candidates, folder, relativeName);
        return enclosing != null ? getFolder(enclosing) : null;
    }

    /**
     * PF-1790/PFC-3543: A subfolder's base dir IS its location inside the top folder - fully
     * derivable, never subject to name patterns or "Name (2)" sidesteps. A divergent settings path
     * (e.g. a previously uniquified twin, persisted by an earlier defect) detaches the folder from
     * its data: content reads come from the wrong directory, and the top folder scans the real
     * directory forever because the path-based interrupted-subfolder guard compares the configured
     * base. Correcting it here also heals such persisted damage on the next mount.
     * <p>
     * PFS-5976: the one exception is a base that holds the data and identity of the subfolder while its location
     * holds none - there the location follows the data first ({@link #locationOfData}, servers only).
     *
     * @return the settings with the corrected base dir, or the given settings when nothing diverges
     *         (top folders, unmounted top folder)
     */
    private FolderSettings correctSubFolderBaseDir(FolderInfo folderInfo,
                                                   FolderSettings folderSettings) {
        if (!folderInfo.isSubFolder()) {
            return folderSettings;
        }
        Folder topFolder = getFolder(folderInfo.getTopFolder());
        if (topFolder == null) {
            return folderSettings;
        }
        Path expectedBase = topFolder.getLocalBase()
                .resolve(folderInfo.getLocation().getRelativeName());
        if (expectedBase.equals(folderSettings.getLocalBaseDir())) {
            return folderSettings;
        }
        logWarning(folderInfo + ": Correcting subfolder base dir from "
                + folderSettings.getLocalBaseDir() + " to " + expectedBase);
        return folderSettings.changeBaseDir(expectedBase);
    }

    /**
     * PFS-5976: a subfolder whose configured base holds its data and identity while its location names a place
     * without data - a rename that failed halfway - takes the place of its data as its location. Deriving the base
     * from the location detached it from its data instead, and the barrier of an interrupted one guarded nothing.
     * Servers only: a client follows the location of its server, which alone stores the moved one.
     *
     * @return the location of its data in top-folder coordinates, {@code null} if it stays where it is
     */
    private String locationOfData(FolderInfo folderInfo, FolderSettings folderSettings) {
        Path configured = folderSettings.getLocalBaseDir();
        Folder topFolder = folderInfo.isSubFolder() ? getFolder(folderInfo.getTopFolder()) : null;
        if (topFolder == null || configured == null || folderInfo.getLocation() == null
            || !getMySelf().isServer())
        {
            return null;
        }
        Path topBase = topFolder.getLocalBase().toAbsolutePath().normalize();
        Path base = configured.toAbsolutePath().normalize();
        Path derived = topBase.resolve(folderInfo.getLocation().getRelativeName());
        if (base.equals(derived) || base.equals(topBase) || !base.startsWith(topBase)
            || !keepsBase(folderInfo, base, derived))
        {
            return null;
        }
        return topBase.relativize(base).toString().replace(base.getFileSystem().getSeparator(), "/");
    }

    /**
     * PFS-5976: whether a subfolder belongs at its configured base instead of the one derived from its location - the
     * configured one holds data and the identity of this very folder, the derived one neither data nor archived
     * versions.
     */
    public static boolean keepsBase(FolderInfo folderInfo, Path configured, Path derived) {
        if (configured == null || !Files.isDirectory(configured) || !PathUtils.hasFiles(configured)) {
            return false;
        }
        FolderInfo onDisk = FolderInfoFactory.readFrom(configured);
        return onDisk != null && onDisk.getId().equals(folderInfo.getId())
            && (derived == null || !Files.isDirectory(derived) || !holdsDataOrVersions(derived));
    }

    /**
     * PFS-5976: files, or archived versions of deleted ones - an emptied folder still has those (default archive
     * directory). Unreadable counts as holding some: nothing moves on a guess.
     */
    private static boolean holdsDataOrVersions(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            return paths.anyMatch(path -> Files.isRegularFile(path) && dataOrVersion(dir.relativize(path)));
        } catch (IOException | UncheckedIOException e) {
            return true;
        }
    }

    /** Outside a system directory, or in its archive. */
    private static boolean dataOrVersion(Path relative) {
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            if (Constants.POWERFOLDER_SYSTEM_SUBDIR.equals(relative.getName(i).toString())) {
                return ConfigurationEntry.ARCHIVE_DIRECTORY_NAME.getDefaultValue()
                    .equals(relative.getName(i + 1).toString());
            }
        }
        return true;
    }

    /**
     * Creates a folder from a folder info object and sets the sync profile.
     * <p>
     * Also stores a invitation file for the folder in the local directory if
     * wanted.
     *
     * @param folderInfo     the folder info object
     * @param folderSettings the settings for the folder
     * @return the freshly created folder
     */
    public Folder createFolder(FolderInfo folderInfo, FolderSettings folderSettings) {
        // INT-1983: before any directory is created. A subfolder's base is settled in mountFolder and checked there
        if (!folderInfo.isSubFolder()) {
            requireAllowedBase(folderInfo, folderSettings.getLocalBaseDir());
        }
        try {
            if (folderInfo.isSubFolder()) {
                // PF-1790/PFC-3543: a subfolder's base IS its location inside the top folder, and the
                // directory usually exists WITH content - that content is the subfolder's own.
                // Sidestepping to a "Name (2)" twin would detach the folder from its data and let the
                // top folder scan the real directory forever. mountFolder settles the base - PFS-5976: once, where
                // the data may move the location as well - and creates the directory there.
            } else if (ConfigurationEntry.FOLDER_CREATE_USE_EXISTING
                    .getValueBoolean(getController())) {
                Files.createDirectories(folderSettings.getLocalBaseDir());
            } else if (Files.notExists(folderSettings.getLocalBaseDir()) ||
                    !PathUtils.isEmptyDir(folderSettings.getLocalBaseDir())) {
                Path baseDir = folderSettings.getLocalBaseDir().getParent();
                String rawName = folderSettings.getLocalBaseDir().getFileName()
                        .toString();
                Path newBaseDir = PathUtils.createEmptyDirectory(baseDir, rawName);
                if (!newBaseDir.equals(baseDir)) {
                    folderSettings = folderSettings.changeBaseDir(newBaseDir);
                }
            }
        } catch (IOException ioe) {
            logWarning("Unable to create Folder: " + folderInfo.getName() + " @ " +
                    folderSettings.getLocalBaseDir() + " : " + ioe.getMessage());
        }
        Folder folder = createFolder(folderInfo, folderSettings, true);

        // Obtain permission. Don't do this on startup (createFolder0)
        if (getController().getOSClient().isLoggedIn()
                && !getController().getOSClient().getAccount()
                .hasPermission(FolderPermission.read(folderInfo))) {
            getController().getTaskManager().scheduleTask(
                    new FolderObtainPermissionTask(getController().getOSClient()
                            .getAccountInfo(), folder.getInfo()));
        }

        return folder;
    }

    /**
     * Creates a folder from a folder info object and sets the sync profile.
     * <p>
     * Also stores an invitation file for the folder in the local directory if
     * wanted.
     *
     * @param folderInfo     the folder info object
     * @param folderSettings the settings for the folder
     * @param fireEvent      if the methd should fire
     * @return the freshly created folder
     */
    public Folder createFolder(FolderInfo folderInfo,
                                FolderSettings folderSettings, boolean fireEvent) {
        Reject.ifNull(folderInfo, "FolderInfo is null");
        /* PFC-3636: mounting the same folder twice at the same time ends here, before anything is
         * built. The check for a folder that is already mounted and the map entry that answers it sit
         * at opposite ends of mountFolder, so two threads used to build a Folder each on the same
         * directory - and the second one could not open its search index, because the first one holds
         * .PowerFolder/index/write.lock in this very JVM. The folder that lost the map was never
         * closed, so it held that lock until the process ended. */
        synchronized (mountLockFor(folderInfo)) {
            return mountFolder(folderInfo, folderSettings, fireEvent);
        }
    }

    /**
     * INT-1983: installs the check every new, mounted or moved-to folder base has to pass - see {@link #basePathGuard}.
     *
     * @param basePathGuard answers whether the folder may have its base at the path, {@code null} allows every place
     */
    public void setBasePathGuard(BiPredicate<FolderInfo, Path> basePathGuard) {
        this.basePathGuard = basePathGuard;
    }

    /**
     * INT-1983: whether the {@link #basePathGuard} allows the folder its base at {@code baseDir}. Ask before anything
     * irreversible happens; the guard logs a refusal with who asked.
     */
    public boolean allowsBase(FolderInfo folderInfo, Path baseDir) {
        BiPredicate<FolderInfo, Path> guard = basePathGuard;
        return guard == null || baseDir == null || guard.test(folderInfo, baseDir);
    }

    /** INT-1983: refuses a base the {@link #basePathGuard} does not allow - the caller only learns "not allowed". */
    private void requireAllowedBase(FolderInfo folderInfo, Path baseDir) {
        if (!allowsBase(folderInfo, baseDir)) {
            throw new de.dal33t.powerfolder.security.SecurityException("Folder base path not allowed");
        }
    }

    /** The lock that mounts of {@code folderInfo} share. Mounts of other folders rarely meet it. */
    private Object mountLockFor(FolderInfo folderInfo) {
        // Spread the hash the way ConcurrentHashMap does: the low bits alone pick the stripe, and a
        // folder id is not required to vary in them.
        int hash = folderInfo.getId().hashCode();
        hash ^= hash >>> 16;
        return mountLocks[hash & (mountLocks.length - 1)];
    }

    private Folder mountFolder(FolderInfo folderInfo,
                                FolderSettings folderSettings, boolean fireEvent) {
        Reject.ifNull(folderInfo, "FolderInfo is null");
        Reject.ifNull(folderSettings, "FolderSettings is null");

        // PF-1790/PFC-3543: the common path of ALL folder creations corrects a subfolder's base dir,
        // so a divergent persisted path (e.g. a previously uniquified "Name (2)" twin) heals on the
        // next mount no matter which caller mounts it.
        String oldLocationPath = null;
        String location = locationOfData(folderInfo, folderSettings);
        if (location != null) {
            oldLocationPath = folderInfo.locationPath();
            logWarning(folderInfo + ": Moving location from " + oldLocationPath + " to " + location
                + " - its data is there");
            folderInfo = Folder.atLocation(getFolder(folderInfo.getTopFolder()), folderInfo, location);
        }
        folderSettings = correctSubFolderBaseDir(folderInfo, folderSettings);
        // INT-1983: the common path of all mounts - the base as it is finally used, before anything is created there
        requireAllowedBase(folderInfo, folderSettings.getLocalBaseDir());
        if (folderInfo.isSubFolder()) {
            try {
                Files.createDirectories(folderSettings.getLocalBaseDir());
            } catch (IOException e) {
                logWarning(folderInfo + ": Unable to create " + folderSettings.getLocalBaseDir() + ". " + e);
            }
        }

        if (hasJoinedFolder(folderInfo)) {
            Folder existingFolder = folders.get(folderInfo);
            if (!existingFolder.getLocalBase().equals(folderSettings.getLocalBaseDir())) {
                logWarning("Tried to create new folder " + folderInfo.getName() + " @ " +
                        folderSettings.getLocalBaseDirString() + ", but already existing @ " +
                        existingFolder.getLocalBase());
            }
            return existingFolder;
        }

        for (Folder folder : folders.values()) {
            if (folder.getCommitOrLocalDir().equals(
                    folderSettings.getLocalBaseDir())) {
                logInfo("Tried to create duplicate folder "
                        + folder.getName() + ". at "
                        + folder.getCommitOrLocalDir()
                        + ". Existing folder ID: " + folder.getId()
                        + ". Requested folder ID: " + folderInfo.getId() + ". " + folderSettings.getLocalBaseDir());
                throw new IllegalStateException(
                        "Tried to create duplicate folder " + folder.getName()
                                + ". at " + folder.getCommitOrLocalDir()
                                + ". Existing folder ID: " + folder.getId()
                                + ". Requested folder ID: " + folderInfo.getId() + ". " + folderSettings.getLocalBaseDir());
            }
        }

        // PFC-2226: Option to restrict new folder creation to the default
        // storage path.
        // Note, this is a last check. User should never get here because of
        // other checks.
        // INT-1983: not on a server - there the base path guard keeps folders anywhere below the folders base dir
        boolean server = basePathGuard != null || ProUtil.isServerConfig(getController());
        if (!server && ConfigurationEntry.FOLDER_CREATE_IN_BASEDIR_ONLY.getValueBoolean(getController())) {
            Path localBaseDirParent = folderSettings.getLocalBaseDir()
                    .getParent();
            if (localBaseDirParent != null) {
                boolean inBaseDir = localBaseDirParent
                        .equals(getFoldersBasedir());
                if (!inBaseDir) {
                    logWarning("Not allowed to create " + folderInfo
                            + " at " + folderSettings.getLocalBaseDir()
                            + ". Must be in base directory: " + getFoldersBasedir());
                    throw new IllegalStateException("Not allowed to create "
                            + folderInfo + " at "
                            + folderSettings.getLocalBaseDir()
                            + ". Must be in base directory: " + getFoldersBasedir());
                }
            }
        }

        // PFC-2572
        Path localBaseDir = folderSettings.getLocalBaseDir();

        if (!ConfigurationEntry.FOLDER_CREATE_ALLOW_NETWORK
                .getValueBoolean(getController()) && Files.exists(localBaseDir)) {

            try {
                if (Files.isSymbolicLink(localBaseDir)) {
                    localBaseDir = localBaseDir.toRealPath();
                }
            } catch (IOException e) {
                logWarning("Failed to resolve symlink at "
                        + localBaseDir + " for "
                        + folderInfo);
                throw new IllegalStateException("Failed to resolve symlink at "
                        + localBaseDir + " for "
                        + folderInfo);
            }

            try {
                if (PathUtils.isNetworkPath(localBaseDir)) {
                    saveConfig();
                    logWarning("Not allowed to create " + folderInfo
                            + " at " + folderSettings.getLocalBaseDir()
                            + ". Network shares not allowed");
                    throw new IllegalStateException("Not allowed to create "
                            + folderInfo + " at "
                            + folderSettings.getLocalBaseDir()
                            + ". Network shares not allowed");
                }
            } catch (IOException e) {
                logWarning("Failed to resolve symlink at " + localBaseDir);
                throw new IllegalStateException("Failed to resolve symlink at "
                        + localBaseDir + " for "
                        + folderInfo);
            }
        }

        //PFS-1918: Start: Folder WebDAV support. Mount this folder as WebDAV resource.
        if (folderSettings.getLocalBaseDirString().
                toLowerCase().startsWith(Constants.FOLDER_WEBDAV_HTTP_PREFIX) && OSUtil.isLinux()) {

            // This is inevitable because the WebDAV URL is initially a path object and path does
            // not support '//' notations.
            String webDAVURL = folderSettings.getLocalBaseDirString();
            if (webDAVURL.contains(Constants.FOLDER_WEBDAV_HTTP_PREFIX) && !webDAVURL.contains("://")) {
                webDAVURL = webDAVURL.replace(":/", "://");
            }

            // Create physical mount location.
            Path folderDirectory = this.getFoldersBasedir();
            String folderName = PathUtils.removeInvalidFilenameChars(folderInfo.getLocalizedName()
                    + Constants.FOLDER_WEBDAV_SUFFIX);
            Path folderBaseDir = folderDirectory.resolve("webdav").resolve(folderName);

            try {
                // Mount it.
                String mountMessage = LinuxUtil.mountWebDAV(webDAVURL, folderBaseDir);
                if (mountMessage.startsWith("N")) {
                    logSevere("Failed to mount " +
                            folderInfo + " as WebDAV resource. Error message: " + mountMessage);
                }
                folderSettings = folderSettings.changeBaseDir(folderBaseDir);
            } catch (MalformedURLException e) {
                logSevere("Failed to mount " +
                        folderInfo + " as WebDAV resource @ " + e, e);
            }
        } else if (folderSettings.getLocalBaseDir().toString().contains(Constants.FOLDER_WEBDAV_SUFFIX) && !OSUtil.isLinux()) {
            logSevere("WebDAV folder mounting is only supported with Linux as operating system.");
            throw new IllegalStateException("WebDAV folder mounting is only supported with Linux as operating system.");
        }
        //PFS-1918: End: Folder WebDAV support. Mount this folder as WebDAV resource.

        Folder folder = new Folder(getController(), folderInfo, folderSettings);
        folder.addProblemListener(valveProblemListenerSupport);

        // Now create metaFolder and map to the same FolderInfo key.
        FolderInfo metaFolderInfo = folder.getInfo().getMetaFolderInfo();
        Path systemSubdir = folder.getSystemSubDir();
        FolderSettings metaFolderSettings = new FolderSettings(systemSubdir
                .resolve(Constants.METAFOLDER_SUBDIR),
                SyncProfile.META_FOLDER_SYNC, 0);
        boolean deviceDisconnected = folder.checkIfDeviceDisconnected();
        if (!deviceDisconnected) {
            try {
                if (Files.notExists(metaFolderSettings.getLocalBaseDir())) {
                    Files.createDirectory(metaFolderSettings.getLocalBaseDir());
                }
            } catch (IOException ioe) {
                logInfo("Unable to create metafolder directory: "
                        + metaFolderSettings.getLocalBaseDir() + "."
                        + ioe.toString());
            }
        }
        Folder metaFolder = new Folder(getController(), metaFolderInfo,
                metaFolderSettings);
        if (!deviceDisconnected) {
            try {
                if (Files.notExists(metaFolder.getSystemSubDir())) {
                    Files.createDirectory(metaFolder.getSystemSubDir());
                }
            } catch (IOException e) {
                // Ignore.
            }
        }

        // Set datamodel
        if (metaFolders.containsKey(folderInfo)) {
            logWarning("Meta " + folderInfo + " already in meta folders list");
        }
        metaFolders.put(folderInfo, metaFolder);
        if (folders.containsKey(folderInfo)) {
            logWarning(folderInfo + " already in folders list");
        }
        folders.put(folder.getInfo(), folder);
        // Only the new folder's own local base can change its answer, so the load phase keeps its cache.
        existingFolderCache.invalidate(folder.getLocalBase());
        // PFC-3543: a newly mounted folder may be an interrupted subfolder.
        refreshInterruptedSubFolders();
        saveFolderConfig(folderInfo, folderSettings);

        if (!metaFolder.hasOwnDatabase()) {
            // Scan once. To get it working.
            metaFolder.setSyncProfile(SyncProfile.MANUAL_SYNCHRONIZATION);
            metaFolder.recommendScanOnNextMaintenance(true);
        }
        logFine("Created metaFolder " + metaFolderInfo.getName()
                + ", local copy at '" + metaFolderSettings.getLocalBaseDir() + '\'');

        // Synchronize folder memberships
        triggerSynchronizeAllFolderMemberships();

        // A folder that never had ignore patterns gets the defaults, else e.g. the desktop.ini of its folder icon
        // counts as unsynced while the server ignores it (folder stuck below 100 %).
        if (Files.notExists(folder.getSystemSubDir().resolve(DiskItemFilter.PATTERNS_FILENAME))) {
            folder.addDefaultExcludes();
        }

        // Calc stats
        folder.getStatistic().scheduleCalculate();

        // Trigger scan
        getController().getFolderRepository().triggerMaintenance();

        // Trigger file requestor
        if (folder.hasOwnDatabase()) {
            fileRequestor.triggerFileRequesting(folder.getInfo());
        }

        // Fire event
        if (fireEvent) {
            fireFolderCreated(folder, oldLocationPath);
        }

        if (isFine()) {
            String message = "Setup folder " + folderInfo + " at " + folder.getLocalBase();
            logFine(message);
        }

        removeFromIgnoredFolders(folder);

        return folder;
    }

    /**
     * Saves settings and info details to the config.
     *
     * @param folderInfo
     * @param folderSettings
     */
    public void saveFolderConfig(FolderInfo folderInfo,
                                 FolderSettings folderSettings) {
        // store folder in config
        Properties config = getController().getConfig();

        folderSettings.set(folderInfo, config);

        saveConfig();
    }

    /**
     * Removes a folder from active folders, will be added as non-local folder
     *
     * @param folder
     * @param deleteSystemSubDir
     */
    public void removeFolder(Folder folder, boolean deleteSystemSubDir) {
        removeFolder(folder, deleteSystemSubDir, true);
    }

    /**
     * Removes a folder from active folders, will be added as non-local folder
     *
     * @param folder
     * @param deleteSystemSubDir
     * @param fireEvent
     */
    public void removeFolder(Folder folder, boolean deleteSystemSubDir,
                             boolean fireEvent) {
        Reject.ifNull(folder, "Folder is null");

        boolean isWebDAV = PathUtils.isWebDAVFolder(folder.getLocalBase());

        /* The read lock lets removals of DIFFERENT folders run side by side; the monitor of the folder
         * itself keeps two removals of the SAME one apart, which the single exclusive lock used to do
         * on the way. Nothing else in the code base locks on a Folder, so this cannot deadlock. */
        basedirScanLock.readLock().lock();
        try {
            synchronized (folder) {

                // Remove link if it exists.
                removeLink(folder);

                // Remove the desktop shortcut
                folder.removeDesktopShortcut();

                // Detach any problem listeners.
                folder.clearAllProblemListeners();

                // Remove desktop ini if it exists. PFS-6085: not on a server keeping the data - the folder stays
                // managed there (unmount, other cluster node), and a mount would write it again as a new version.
                if (OSUtil.isWindowsSystem() && (deleteSystemSubDir || !getMySelf().isServer())) {
                    PathUtils.deleteDesktopIni(folder.getLocalBase());
                }

                // remove folder from config
                removeConfigEntries(folder.getConfigEntryId());

                // Save config - a bulk removal (see setSuspendConfigSave) saves it once at the end.
                saveConfig();

                // Shutdown meta folder as well
                Folder metaFolder = getMetaFolder(folder.getInfo());
                if (metaFolder != null) {
                    metaFolders.remove(metaFolder.getInfo());
                    metaFolders.remove(folder.getInfo());

                    // Break transfers
                    getController().getTransferManager().breakTransfers(
                            metaFolder.getInfo());

                    metaFolder.shutdown();
                }

                /* PFC-3636: the search index closes BEFORE the folder leaves the map, not only in
                 * folder.shutdown() further down. A mount of the same folder waits for this removal
                 * only while it holds the same mount lock, and a removal started elsewhere holds none
                 * - so the index has to be gone by the time the folder is, or the mount that follows
                 * cannot open its own ("Lock held by this virtual machine" on write.lock). The second
                 * call in folder.shutdown() returns at the shutdownStarted gate. */
                LuceneIndexManager index = folder.getSearchIndexManager();
                if (index != null && !folder.getInfo().isMetaFolder()) {
                    index.shutdown();
                }

                // Remove internal
                folders.remove(folder.getInfo());
                existingFolderCache.invalidate(folder.getLocalBase());
                /* PFC-3641: a tree unmounts its subfolders first, and the top folder scanned on in between -
                 * without the barriers, into their subtrees. The barrier stays while the top folder is
                 * mounted and goes with it. */
                FolderInfo foInfo = folder.getInfo();
                if (foInfo.isSubFolder()) {
                    if (!deleteSystemSubDir && !foInfo.inheritsPermissions() && folder.getLocalBase() != null
                        && folders.containsKey(foInfo.getTopFolder()))
                    {
                        interruptedSubFolders.seed(foInfo, folder.getLocalBase());
                    }
                } else {
                    interruptedSubFolders.dropSeedsOf(foInfo);
                }
                // PFC-3543: keep the interrupted-subfolder index in sync.
                refreshInterruptedSubFolders();
                folder.removeProblemListener(valveProblemListenerSupport);

                // Break transfers
                getController().getTransferManager().breakTransfers(
                        folder.getInfo());

                folder.shutdown();

                // synchronize memberships
                triggerSynchronizeAllFolderMemberships();

                // Abort scanning
                boolean folderCurrentlyScannng = folder.equals(folderScanner
                        .getCurrentScanningFolder());
                if (folderCurrentlyScannng) {
                    folderScanner.abortScan();
                }

                // Delete the .PowerFolder dir and contents
                if (deleteSystemSubDir) {
                    // Sleep a couple of seconds for things to settle,
                    // before removing dirs, to avoid conflicts.
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                    }

                    try {
                        PathUtils.recursiveDeleteVisitor(folder.getSystemSubDir());
                    } catch (NoSuchFileException e) {
                        // PFC-3536: gone with the directory that held it - nothing left to delete.
                        logFine(folder + ": System directory already gone: " + folder.getSystemSubDir());
                    } catch (IOException e) {
                        logWarning("Failed to delete: " + folder.getSystemSubDir() + ". " + e);
                    }

                    if (!isWebDAV) {
                        // Remove the folder if totally empty.
                        Path localBase = folder.getLocalBase();
                        try {
                            if (EncryptedFileSystemUtils.isCryptoInstance(localBase)
                                    && PathUtils.isEmptyDir(localBase)) {
                                PathUtils.recursiveDeleteVisitor(
                                        EncryptedFileSystemUtils.getPhysicalStorageLocation(localBase));
                            } else {
                                Files.delete(localBase);
                            }
                        } catch (DirectoryNotEmptyException | NoSuchFileException e) {
                            // this can happen, and is just fine
                        } catch (IOException ioe) {
                            logSevere("Failed to delete local base: "
                                    + localBase.toAbsolutePath() + ": "
                                    + ioe);
                        }
                    }
                }

            }
        } finally {
            basedirScanLock.readLock().unlock();
        }

        if (fireEvent) {
            // Fire event
            fireFolderRemoved(folder);
        }

        // Trigger sync on other folders.
        fileRequestor.triggerFileRequesting();

        if (isFine()) {
            logFine(folder + " removed");
        }

        // If the removed folder was an encrypted folder close the filesystem:
        if (deleteSystemSubDir && !isWebDAV
                && EncryptedFileSystemUtils.isCryptoInstance(folder.getLocalBase())) {
            try {
                folder.getLocalBase().getFileSystem().close();
            } catch (IOException | FileSystemNotFoundException ex) {
                logWarning("Failed to close FileSystem for encrypted folder " + folder);
            }
        }
    }

    /**
     * Remove the link to the folder if it exists.
     *
     * @param folder
     */
    private void removeLink(Folder folder) {
        FolderRepository repository = getController().getFolderRepository();
        Path baseDir = repository.getFoldersBasedir();
        if (Files.exists(baseDir)) {
            try {
                Path shortcutFile = baseDir.resolve(folder.getName()
                        + Constants.LINK_EXTENSION);
                boolean deleted = Files.deleteIfExists(shortcutFile);
                logFine("Removed link " + shortcutFile.getFileName() + "? "
                        + deleted);
            } catch (Exception e) {
                logWarning(e.getMessage());
            }
        }
    }

    public void addToIgnoredFolders(Folder folder) {
        Path path = folder.getLocalBase();
        if (ignoredFolderDirectories.add(path)) {
            StringBuilder sb = new StringBuilder();
            Iterator<Path> iterator = ignoredFolderDirectories.iterator();
            while (iterator.hasNext()) {
                String s = iterator.next().toAbsolutePath().toString();
                sb.append(s);
                if (iterator.hasNext()) {
                    sb.append('$');
                }
            }
            ConfigurationEntry.AUTO_SETUP_FOLDERS_IGNORED.setValue(getController(),
                    sb.toString());
        }
    }

    private void removeFromIgnoredFolders(Folder folder) {
        if (ignoredFolderDirectories.remove(folder.getLocalBase())) {
            StringBuilder sb = new StringBuilder();
            Iterator<Path> iterator = ignoredFolderDirectories.iterator();
            while (iterator.hasNext()) {
                String s = iterator.next().toAbsolutePath().toString();
                sb.append(s);
                if (iterator.hasNext()) {
                    sb.append('$');
                }
            }
            ConfigurationEntry.AUTO_SETUP_FOLDERS_IGNORED.setValue(getController(),
                    sb.toString());
        }
    }

    /**
     * Removes a member from all Folders.
     *
     * @param member
     */
    public void removeFromAllFolders(Member member) {
        if (isFiner()) {
            logFiner("Removing node from all folders: " + member);
        }
        for (Folder folder : getFolders(true)) {
            folder.remove(member);
        }
        if (isFiner()) {
            logFiner("Node removed from all folders: " + member);
        }
    }

    /**
     * Triggers the synchronization of all known members with our folders. The
     * work is done in background thread. Former synchronization processed the
     * canceled.
     * <p>
     * PFC-3639: A bulk mount calls this once per folder - createFolder0 and removeFolder both do -
     * and every run sends the COMPLETE folder list to every connected node. One workspace of 2487
     * subfolders therefore queued 2487 messages against {@link Constants#MAX_MESSAGES_IN_SEND_QUEUE}
     * of 2000, and the node was disconnected at the 2001st: "Too many messages in send queue: 2001".
     * The reconnect mounted the tree again, so the cluster never settled.
     * <p>
     * The cancel below cannot prevent that: it is only checked between nodes, and with three nodes a
     * run is through before the next trigger arrives. So the bulk callers' suspension is used instead
     * - the same one that already keeps the configuration from being written per folder (PFC-3620) -
     * and the memberships go out once per completed loop.
     */
    public void triggerSynchronizeAllFolderMemberships() {
        if (!started) {
            logFiner("Not synchronizing Foldermemberships, repo not started, yet");
        }
        if (suspendConfigSave.get() > 0) {
            membershipSyncPending.set(true);
            return;
        }
        // A single change outside a bulk operation goes out at once, the way it always did: the
        // debounce is for the release of a bulk run, where the requests arrive in their hundreds.
        startFolderMembershipSynchronizer();
    }

    /**
     * PFC-3639: Lets a burst of requests become one folder list.
     * <p>
     * Riding in the bulk callers' suspension took the count from one per folder down to one per
     * completed loop, but a heavy mount wave completes many loops: mountFolder, mountTree and
     * mountParallel each hold the suspension, and eight mount workers run at once. Measured on a
     * cluster: a wave of about 6300 folders sent 200 folder lists in two minutes, together almost
     * two million entries, because every release started one.
     * <p>
     * So the first release of a quiet period is served at once - that is the join, and the peer has
     * to hear of it now - and everything arriving in the next
     * {@link #MEMBERSHIP_SYNC_MIN_INTERVAL_MS} is answered by one list at the end of that window.
     * A wave is then measured in a handful of lists, not in hundreds, and a single tree still sends
     * exactly one.
     */
    private void scheduleFolderMembershipSynchronizer() {
        long now = System.currentTimeMillis();
        synchronized (folderMembershipSynchronizerLock) {
            if (membershipSyncFuture != null && !membershipSyncFuture.isDone()) {
                // One is already waiting for this window to end - this request rides along.
                return;
            }
            long earliest = membershipSyncLastRunAt + MEMBERSHIP_SYNC_MIN_INTERVAL_MS;
            if (now >= earliest) {
                membershipSyncLastRunAt = now;
                membershipSyncPending.set(false);
                startFolderMembershipSynchronizer();
                return;
            }
            membershipSyncFuture = getController().schedule(() -> {
                synchronized (folderMembershipSynchronizerLock) {
                    membershipSyncLastRunAt = System.currentTimeMillis();
                }
                membershipSyncPending.set(false);
                startFolderMembershipSynchronizer();
            }, earliest - now);
        }
    }

    private void startFolderMembershipSynchronizer() {
        synchronized (folderMembershipSynchronizerLock) {
            if (folderMembershipSynchronizer != null) {
                // Cancel the syncer
                folderMembershipSynchronizer.canceled.set(true);
            }
            folderMembershipSynchronizer = new AllFolderMembershipSynchronizer();
            getController().getIOProvider().startIO(
                    folderMembershipSynchronizer);
        }
    }

    /**
     * Broadcasts a remote scan commando on all folders.
     */
    public void broadcastScanCommandOnAllFolders() {
        if (log.isLoggable(Level.FINE)) {
            logFine("Sending remote scan commando");
        }
        for (Folder folder : getFolders(true)) {
            folder.broadcastScanCommand();
        }
    }

    /**
     * @return the folder that currently gets maintainted or null if not
     * maintaining any folder.
     */
    public Folder getCurrentlyMaintainingFolder() {
        return currentlyMaintainingFolder;
    }

    /**
     * Triggers the maintenance on all folders. may or may not scan the folders
     * - depending on settings.
     */
    public void triggerMaintenance() {
        if (isFiner()) {
            logFiner("Scan triggerd");
        }
        triggered = true;
        synchronized (scanTrigger) {
            scanTrigger.notifyAll();
        }
    }

    /**
     * Mainenance thread for the folders
     */
    public void run() {
        // Wait to build up ui
        Waiter w = new Waiter(30L * 1000);
        while (!w.isTimeout()) {
            if (getController().isUIEnabled() && getController().isUIOpen()) {
                break;
            }
            if (getController().isStarted()) {
                break;
            }
            try {
                w.waitABit();
            } catch (Exception e) {
                return;
            }
        }

        List<Folder> scanningFolders = new ArrayList<Folder>();
        Controller controller = getController();

        while (!myThread.isInterrupted() && myThread.isAlive()) {
            // Only scan if not in paused mode
            if (!controller.isPaused()) {
                scanningFolders.clear();
                for (Folder folder : folders.values()) {
                    if (folder.isMaintenanceRequired()) {
                        scanningFolders.add(folder);
                    }
                }
                for (Folder metaFolder : metaFolders.values()) {
                    if (metaFolder.isMaintenanceRequired()) {
                        scanningFolders.add(metaFolder);
                    }
                }
                scanningFolders.sort(FolderComparator.INSTANCE);
                if (isFiner()) {
                    logFiner("Maintaining " + scanningFolders.size()
                            + " folders...");
                }
                for (Folder folder : scanningFolders) {
                    currentlyMaintainingFolder = folder;
                    // Fire event
                    fireMaintanceStarted(currentlyMaintainingFolder);
                    try {
                        currentlyMaintainingFolder.maintain();
                    } catch (RuntimeException e) {
                        // PFS-2000:
                        logWarning("Unable to maintain folder "
                                + currentlyMaintainingFolder.getName() + "/"
                                + currentlyMaintainingFolder.getId() + ": " + e, e);
                    }
                    Folder maintainedFolder = currentlyMaintainingFolder;
                    currentlyMaintainingFolder = null;
                    // Fire event
                    fireMaintenanceFinished(maintainedFolder);

                    if (controller.isPaused() || myThread.isInterrupted()) {
                        break;
                    }

                    // Wait a bit to give other waiting sync processes time...
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        break;
                    }
                }

                if (isFiner()) {
                    logFiner("Maintained " + scanningFolders.size()
                            + " folder(s)");
                }
            }

            if (!triggered) {
                try {
                    // use waiter, will quit faster
                    synchronized (scanTrigger) {
                        // one seconds wait
                        scanTrigger.wait(1000L);
                    }
                } catch (InterruptedException e) {
                    logFiner(e);
                    break;
                }
            }
            triggered = false;
        }
    }

    /*
     * General
     */

    @Override
    public String toString() {
        return "Folders of " + getController().getMySelf().getNick();
    }

    /**
     * PFC-3620: Suspends the automatic configuration save of this repository.
     * <p>
     * ATTENTION: This is a stack based system like {@link #setSuspendNewFolderSearch(boolean)} - suspend
     * ONCE and release in a finally block. While suspended, {@link #createFolder}, {@link #removeFolder}
     * and {@link #saveFolderConfig} only change the properties in memory; EVERY release writes the
     * configuration once, if anything accumulated.
     * <p>
     * Why it exists: writing the configuration rewrites and re-sorts BOTH files completely (see
     * {@link Controller#saveConfig()}), and {@link FolderSettings#removeEntries} walks the whole
     * property map. Doing that per folder made bulk work quadratic - deleting a migrated workspace with
     * 1,629 subfolders ran for hours, the thread dump sitting in removeEntries under every single
     * removal. Callers used to pass a {@code saveConfig} flag through four methods for this; the
     * knowledge of "this is a bulk run" belongs to the caller doing the bulk, not to every signature in
     * between.
     * <p>
     * Why a counter and not a boolean: the workspaces of a migration run in parallel
     * ({@code MigrationEngine}), so two paths can be in a bulk run at the same time. With a boolean the
     * release of one would lift the suspension of the other. A forgotten release cannot lose the
     * configuration for good - every direct {@link Controller#saveConfig()} caller still writes.
     * <p>
     * Why every release writes and not only the one that brings the counter to zero: the counter is
     * global, the bulk runs are not. With 15 workspaces migrating at once it does not reach zero for
     * hours, so the pending save was deferred for the whole run and everything created in between
     * existed in memory only - a restart left 225 migrated workspaces out of the configuration and
     * therefore unmounted, while the database held them complete. Every caller suspends around a LOOP
     * and never per folder, so one write per completed loop is the granularity this was built for.
     *
     * @param suspend {@code true} to suspend, {@code false} to release
     */
    public void setSuspendConfigSave(boolean suspend) {
        if (suspend) {
            suspendConfigSave.incrementAndGet();
            return;
        }
        if (suspendConfigSave.decrementAndGet() < 0) {
            // More releases than suspensions - a caller released twice. Do not let the counter drift
            // negative, or the next bulk run writes per folder again.
            suspendConfigSave.set(0);
            logWarning("setSuspendConfigSave(false) without a matching suspend", new StackDump());
        }
        if (configSavePending.getAndSet(false)) {
            logFine("Saving the configuration once for the completed bulk operation");
            getController().saveConfig();
        }
        /* PFC-3639: and the folder list once, for the same reason and with the same granularity -
         * per completed loop instead of per mounted folder. Started directly, not through the
         * trigger: while another bulk run still holds the suspension the trigger would only set the
         * flag again, and the peers would not hear of the tree for as long as that run lasts. */
        if (membershipSyncPending.get()) {
            logFine("Synchronizing the folder memberships once for the completed bulk operation");
            scheduleFolderMembershipSynchronizer();
        }
    }

    /**
     * PFC-3620: Saves the configuration, unless a bulk operation suspended it - then the last release
     * saves it. Used wherever a folder change has to be persisted.
     * <p>
     * The startup restore holds the suspension of its own accord, so it does not depend on
     * {@link Controller#saveConfig()} returning early while the controller is not started yet.
     * <p>
     * Package-visible: {@link Folder#setSyncProfile(SyncProfile)} persists a single folder property
     * and has to go through the same suspension - a handler switching the profile of every folder used
     * to rewrite the whole configuration per folder.
     */
    void saveConfig() {
        if (suspendConfigSave.get() > 0) {
            configSavePending.set(true);
            return;
        }
        getController().saveConfig();
    }

    /**
     * ATTENTION: This is a stack based system. When suspending the search do it
     * only ONCE and make sure you release the lock in a finally block Can be
     * set by the UI when we are creating folders so that lookForNewFolders does
     * not jump in while the user is setting up a new folder in a Wizard or
     * something. Don't forget to set this back to false when finished.
     *
     * @param activity
     */
    public void setSuspendNewFolderSearch(boolean activity) {
        if (activity) {
            suspendNewFolderSearch.incrementAndGet();
        } else {
            suspendNewFolderSearch.decrementAndGet();
        }
        logFine("setSuspendNewFolderSearch to " + activity + " now: "
                + suspendNewFolderSearch.get());
    }

    /**
     * First, scan the base dir for new folders. Second, scan the base dir for
     * folders that can be removed.<br />
     * <br />
     * This method is synchronized with
     * {@link #handleDeviceDisconnected(Folder)}.
     *
     * @return true if executed, false if skipped, e.g. pause
     */
    public boolean scanBasedir() {
        if (suspendNewFolderSearch.get() > 0) {
            return false;
        }
        // sync with #handleDeviceDisconnectd(Folder)
        // The scan is the one that has to be alone - see basedirScanLock.
        basedirScanLock.writeLock().lock();
        boolean ok = false;
        try {
            if (ConfigurationEntry.LOOK_FOR_FOLDER_CANDIDATES
                    .getValueBoolean(getController())) {
                ok = lookForNewFolders();
            }
            if (ConfigurationEntry.LOOK_FOR_FOLDERS_TO_BE_REMOVED
                    .getValueBoolean(getController())) {
                ok = lookForFoldersToBeRemoved() && ok;
            }
        } finally {
            basedirScanLock.writeLock().unlock();
        }
        return ok;
    }

    /**
     * Scan the PowerFolder base directory for new directories that might be new
     * folders.
     *
     * @return true if successfully checked for new folders. false is skipped/failed
     */
    private boolean lookForNewFolders() {
        if (!getMySelf().isServer()) {
            if (!getController().getOSClient().isLoggedIn()) {
                if (isFine()) {
                    logFine("Skipping searching for new folders... (not logged in)");
                }
                return false;
            }
            if (!getController().getOSClient().isAllowedToCreateFolders()) {
                if (isFine()) {
                    logFine("Skipping searching for new folders (no permission)...");
                }
                return false;
            }
            Account a = getController().getOSClient().getAccount();
            if (!a.hasOwnStorage()) {
                if (isFine()) {
                    logFine("Account "
                            + a.getUsername()
                            + " does not have storage, not checking for new folders.");
                }
                if (getController().isUIEnabled()) {
                    WarningNotice notice = new WarningNotice(
                            Translation.get("warning_notice.title"),
                            Translation
                                    .get("warning_notice.no_folder_create_summary"),
                            Translation
                                    .get("warning_notice.no_folder_create_message"));
                    getController().getUIController().getApplicationModel()
                            .getNoticesModel().handleNotice(notice);
                }
                return false;
            }
        }
        if (getController().isPaused()) {
            logFine("Skipping searching for new folders (paused)...");
            return false;
        }

        if (isFine()) {
            logFine("Searching for new folders...");
        }
        // TODO BOTTLENECK: Takes much CPU -> Implement via jnotify
        Path baseDir = getFoldersBasedir();
        if (Files.notExists(baseDir) || !Files.isReadable(baseDir)) {
            return false;
        }

        // Get all directories
        Filter<Path> filter = entry -> {
            String name = entry.getFileName().toString();
            if (name.equals(Constants.POWERFOLDER_SYSTEM_SUBDIR)) {
                return false;
            }
            if (name.equals(ConfigurationEntry.FOLDER_BASEDIR_DELETED_DIR.getValue(getController()))
                    || name.equals(ConfigurationEntry.FOLDER_BASEDIR_DELETED_DIR.getDefaultValue())) {
                return false;
            }
            if (name.equals(Constants.LEGACY_BACKUP_REMOVE)) {
                return false;
            }
            // PFS-2319: Remove after major version 14.
            if (name.equals("RECOVERED")) {
                return false;
            }
            if (name.equalsIgnoreCase(DIRNAME_SNAPSHOT)) {
                return false;
            }
            if (!Files.isDirectory(entry)) {
                return false;
            }
            // PF-1968: e.g. an unlocked Cryptomator vault mounted there - plaintext. Regardless of the config entry.
            if (isDrive(entry)) {
                logFine(entry + ": mounted volume in base dir, not set up as folder");
                return false;
            }

            if (name.contains(Constants.FOLDER_ENCRYPTION_SUFFIX)) {
                return false;
            }

            /* PFC-1905: Ignore folders with webdav suffix */
            if (name.endsWith(Constants.FOLDER_WEBDAV_SUFFIX)) {
                return false;
            }

            /* Start: PFS-2293: WDNAS system directories. These directories may not be transferred or synced! */
            if (ConfigurationEntry.AUTO_SETUP_FOLDERS_IGNORED.getValue(getController()).contains(name)) {
                return false;
            }
            /* End: PFS-2293 */

            return !isIgnoredFolderDirectory(entry);
        };

        try (DirectoryStream<Path> directories = Files.newDirectoryStream(
                baseDir, filter)) {
            for (Path dir : directories) {
                boolean known = false;
                for (Folder folder : getFolders()) {
                    if (!getMySelf().isServer()) {
                        if (folder.getName().equals(dir.getFileName().toString())) {
                            known = true;
                            break;
                        }
                    }
                    Path localBase = folder.getPhysicalDir();

                    // PFS-2871: Functionality to setup directories behind symlinks as folders.
                    if (Files.isSymbolicLink(localBase)) {
                        localBase = localBase.toRealPath();
                    }

                    if (Files.isSymbolicLink(dir)) {
                        dir = dir.toRealPath();
                    }

                    if (localBase.equals(localBase.getFileSystem().getPath(dir.toString()))
                            || localBase.toAbsolutePath().startsWith(localBase.getFileSystem().getPath(dir.toAbsolutePath().toString()))
                            || localBase.toAbsolutePath().startsWith(dir.toAbsolutePath())
                            || localBase.equals(dir)) {
                        known = true;
                        break;
                    }

                }
                if (!known) {
                    handleNewFolder(dir);
                }
            }
        } catch (IOException ioe) {
            logWarning("Could not access base dir while looking for new folders @ " + baseDir.toString() + ". " + ioe.toString());
            return false;
        }

        if (!getMySelf().isServer() && getController().isUIEnabled()) {
            filter = entry -> {
                if (Files.isDirectory(entry)) {
                    return false;
                }
                if (PathUtils.isDesktopIni(entry)) {
                    return false;
                }
                if (entry.getFileName().toString().toLowerCase()
                        .endsWith(".lnk")) {
                    return false;
                }
                if (entry
                        .getFileName()
                        .toString()
                        .equalsIgnoreCase(
                                Constants.GETTING_STARTED_GUIDE_FILENAME)) {
                    return false;
                }
                try {
                    if (Files.isHidden(entry)) {
                        return false;
                    }
                } catch (IOException e) {
                    logFine("Could not find out if '"
                            + entry.toAbsolutePath().toString()
                            + "' is hidden. " + e);
                    return false;
                }
                return true;
            };

            // Clear all FileInBasePathWarnings before generating new ones
            getController().getUIController().getApplicationModel().getNoticesModel().clearAllFileInBasePathWarnings();
            // Search for files in base path
            try (DirectoryStream<Path> files = Files.newDirectoryStream(
                    baseDir, filter)) {
                for (Path file : files) {
                    WarningNotice notice = new FileInBasePathWarning(Translation
                            .get("notice.file_in_base_path.title"), Translation
                            .get("notice.file_in_base_path.message"), Translation
                            .get("notice.file_in_base_path.summary", file.getFileName().toString(), getController().getDistribution().getName(), file.toString()));

                    getController().getUIController().getApplicationModel()
                            .getNoticesModel().handleNotice(notice);
                }
            } catch (IOException ioe) {
                logWarning(ioe);
            }
        }
        return true;
    }

    /**
     * Check for the whole path, and for the file name only.
     *
     * @param entry The path to check
     * @return {@code True} if the path or file name is in the removed
     * folders list, {@code false} otherwise.
     */
    private boolean isIgnoredFolderDirectory(Path entry) {
        boolean ignored = ignoredFolderDirectories
                .contains(entry);
        boolean isRenamedFolder = checkSystemSubdirForFolder(entry) != null && isFolderRenamed(entry);

        // return early, don't iterate the whole list again.
        if (ignored) {
            if (isRenamedFolder) {
                ignoredFolderDirectories.remove(entry);
                return false;
            }
            return true;
        }

        if (entry.getFileName() == null) {
            return false;
        }

        for (Path ignoredPath : ignoredFolderDirectories) {
            if (ignoredPath.getFileName() == null) {
                continue;
            }
            if (ignoredPath.getFileName().equals(entry.getFileName())
                    || isOtherE2EEFolderDirName(entry.getFileName().toString(), ignoredPath.getFileName().toString())) {
                ignored = true;
            }
        }
        return ignored;
    }

    /**
     * PF-1968: An end-to-end encrypted folder lies in {@code <name>} or, set up before, in {@code <name>.e2ee}. A left
     * one must not be set up again in the other directory.
     *
     * @param dirName        the name of a directory.
     * @param ignoredDirName the name of an ignored directory.
     * @return true if one is {@code <name>.e2ee} and the other its local directory {@code <name>}.
     */
    static boolean isOtherE2EEFolderDirName(String dirName, String ignoredDirName) {
        return (CryptomatorSupport.isE2EEFolderName(ignoredDirName)
                && CryptomatorSupport.isExactLocalDirName(dirName, ignoredDirName))
                || (CryptomatorSupport.isE2EEFolderName(dirName)
                && CryptomatorSupport.isExactLocalDirName(ignoredDirName, dirName));
    }

    /**
     * Check the file name of the {@code entry} to be different from the Folder
     * name of the FolderStatisticInfo in the meta data of the folder.
     *
     * @param entry A path that might be a location of a folder.
     * @return {@code True} if the name of {@code entry} is different from the
     * one in the statistics, {@code false} otherwise.
     */
    private boolean isFolderRenamed(Path entry) {
        Path meta = entry.resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR).resolve(
                Folder.FOLDER_STATISTIC);
        FolderStatisticInfo info = FolderStatisticInfo.load(meta);

        if (info == null) {
            return false;
        }

        if (entry.getFileName() == null) {
            return false;
        }

        String fileName = entry.getFileName().toString();
        String folderName = info.getFolder().getLocalizedName();

        // PF-1968: <name> is no rename of the encrypted folder <name>.e2ee
        return !CryptomatorSupport.isLocalDirName(fileName, folderName);
    }

    /**
     * The name of a folder set up on a new directory in the base dir: the directory name.
     */
    private String newFolderName(Path dir) {
        String name = dir.getFileName().toString();
        // PF-1968: A new directory in the base dir that is a Cryptomator vault is set up as end-to-end encrypted
        // folder <name>.e2ee - decision pending whether such a directory is set up as encrypted folder automatically.
        if (ConfigurationEntry.E2EE_CRYPTOMATOR_ENABLED.getValueBoolean(getController())
                && CryptomatorSupport.hasVault(dir)) {
            return CryptomatorSupport.withSuffix(name);
        }
        return name;
    }

    /**
     * PF-1968: The directory in the base dir to join a folder in, see {@link #joinFolderDir(String, Predicate)}.
     *
     * @param dirName the folder name free of characters invalid in file names, with the owner in brackets for a
     *                folder of another account.
     * @return the directory to join the folder in.
     */
    public Path joinFolderDir(String dirName) {
        return joinFolderDir(dirName, dir -> false);
    }

    /**
     * PF-1968: The directory in the base dir to join a folder in - never the directory of another folder.
     *
     * @param dirName   the folder name free of characters invalid in file names, with the owner in brackets for a
     *                  folder of another account.
     * @param alsoTaken true for a directory taken otherwise, e.g. by another folder about to be joined.
     * @return the directory to join the folder in.
     */
    public Path joinFolderDir(String dirName, Predicate<Path> alsoTaken) {
        return joinFolderDir(getFoldersBasedir(), dirName,
                dir -> findExistingFolder(dir, false) != null || alsoTaken.test(dir));
    }

    /**
     * PF-1968: The directory to join a folder in: {@code <name>}, if taken {@code <name> (2)}, {@code <name> (3)} ...
     * An end-to-end encrypted folder {@code <name>.e2ee} goes to its local directory like on the device that created
     * it (see {@link CryptomatorSupport#localDir(Path, String, int)}) if usable (see
     * {@link CryptomatorSupport#isUsableFolderDir(Path)}); an existing usable {@code <name>.e2ee} of the old layout is
     * kept.
     *
     * @param baseDir the PowerFolder base dir.
     * @param dirName the folder name free of characters invalid in file names, with the owner in brackets for a
     *                folder of another account.
     * @param taken   true for the directory of another folder.
     * @return the directory to join the folder in.
     */
    static Path joinFolderDir(Path baseDir, String dirName, Predicate<Path> taken) {
        boolean e2ee = CryptomatorSupport.isE2EEFolderName(dirName);
        Path legacyDir = baseDir.resolve(dirName);
        if (e2ee && Files.isDirectory(legacyDir) && !taken.test(legacyDir)
                && CryptomatorSupport.isUsableFolderDir(legacyDir)) {
            return legacyDir;
        }
        for (int n = 1; n <= MAX_JOIN_DIR_CANDIDATES; n++) {
            Path dir = e2ee ? CryptomatorSupport.localDir(baseDir, dirName, n)
                    : baseDir.resolve(n == 1 ? dirName : dirName + " (" + n + ")");
            if (!taken.test(dir) && (!e2ee || CryptomatorSupport.isUsableFolderDir(dir))) {
                return dir;
            }
        }
        return e2ee ? CryptomatorSupport.localDir(baseDir, dirName, 1) : baseDir.resolve(dirName);
    }

    // Found a new directory in the folder base. Create a new folder.
    // Only doing this if logged in.
    private void handleNewFolder(Path file) {
        if (getController().isShuttingDown() || !getController().isStarted()) {
            return;
        }
        FolderInfo foInfo = null;
        boolean renamedOnServer = false;
        boolean stillPresent = false;
        boolean createdNew = false;
        ServerClient client = getController().getOSClient();

        if (client.isConnected() && client.isLoggedIn()) {
            foInfo = checkSystemSubdirForFolder(file);
            stillPresent = folderStillExists(foInfo);

            if (foInfo != null) {
                try {
                    Folder existingFolder = foInfo.getFolder(getController());
                    if (existingFolder != null && existingFolder.checkIfDeviceDisconnected()) {
                        removeFolder(existingFolder, false, true);
                    }
                    FolderInfo renamedFI = tryRenaming(client, file, foInfo, stillPresent);
                    if (renamedFI != null && renamedFI.equals(foInfo)
                            && !renamedFI.getName().equals(foInfo.getName())) {
                        foInfo = renamedFI;
                        renamedOnServer = true;
                    }
                } catch (FolderRenameException fre) {
                    logInfo("Could not rename Folder on server " + fre);
                    logFine(fre);
                }
            } else {
                // PF-898: Match foldername with existing folders
                String folderName = file.getFileName().toString();
                for (FolderInfo existingFolderInfo : client.getAccount().getFolders()) {
                    String existingName = existingFolderInfo.getLocalizedName();
                    // PF-1968: <name> is the encrypted folder <name>.e2ee only if it holds its vault, never plain files
                    boolean isVaultOfE2EEFolder = CryptomatorSupport.isE2EEFolderDir(file, existingName);
                    if (!isVaultOfE2EEFolder && !PathUtils.isSameName(existingName, folderName)) {
                        continue;
                    }
                    boolean receivedFolder = folderName.contains("(") && folderName.endsWith(")");
                    boolean owner = client.getAccount().hasOwnerPermission(existingFolderInfo);
                    if (receivedFolder && !owner) {
                        logInfo("Found existing folder ID " + existingFolderInfo.getId() + " for received folder " + folderName);
                        foInfo = existingFolderInfo;
                    } else if (!receivedFolder && owner) {
                        logInfo("Found existing folder ID " + existingFolderInfo.getId() + " for own folder " + folderName);
                        foInfo = existingFolderInfo;
                    }
                }
            }
        } else if (getMySelf().isServer()) {
            foInfo = checkSystemSubdirForFolder(file);
            stillPresent = folderStillExists(foInfo);
        }

        logInfo("handleNewFolder.p1 of " + file);
        if (foInfo != null) {
            logInfo(" Folder name: " + foInfo.getLocalizedName());
            logInfo(" Folder ID: " + foInfo.getId());
            logInfo(" Folder Version: " + foInfo.getVersion());
        }
        logInfo(" renamedOnServer: " + renamedOnServer);
        logInfo(" stillPresent: " + stillPresent);

        if (foInfo == null) {
            foInfo = newTopFolder(newFolderName(file));
            createdNew = true;
        } else {
            if (!getController().getSecurityManager().hasPermission(
                    getMySelf().getInfo(), FolderPermission.read(foInfo))) {
                cleanupMetaInformation(file);
                foInfo = newTopFolder(newFolderName(file));
                createdNew = true;
            }
        }
        logInfo(" createdNew: " + createdNew);

        FolderSettings fs = new FolderSettings(file,
                SyncProfile.getDefault(getController()),
                ConfigurationEntry.DEFAULT_ARCHIVE_VERSIONS
                        .getValueInt(getController()));

        // 1) Create at cloud service
        boolean scheduleCreateOnServer = false;
        if (client.isBackupByDefault() && !client.joinedByServer(foInfo)) {
            // Make sure it is backed up by the server.
            try {
                // Do it synchronous. Otherwise we might get race conditions.
                getController().getOSClient().getFolderService().createFolder(foInfo, null);
                if (client.getAccount().hasAdminPermission(foInfo)) {
                    getController().getOSClient().getFolderService(foInfo).setArchiveMode(foInfo, fs.getVersions());
                }
            } catch (Exception e) {
                scheduleCreateOnServer = true;
            }
        }

        // 2) Sync locally
        Folder folder = createFolder(foInfo, fs, true);
        folder.addDefaultExcludes();

        if (scheduleCreateOnServer) {
            logFine("Scheduling setup of folder: " + foInfo.getName());
            CreateFolderOnServerTask task = new CreateFolderOnServerTask(foInfo,
                    null);
            task.setArchiveVersions(fs.getVersions());
            getController().getTaskManager().scheduleTask(task);
        }

        logInfo("Auto-setup " + (createdNew ? "new" : "existing") + " folder: "
                + folder.getName() + "/" + folder.getId() + " @ "
                + folder.getLocalBase());

        if (!renamedOnServer && createdNew) {
            folderAutoCreateListener
                    .folderAutoCreated(new FolderAutoCreateEvent(foInfo));
        }

        logInfo("handleNewFolder.p2 of " + file);
        logInfo(" Folder name: " + foInfo.getLocalizedName());
        logInfo(" Folder ID: " + foInfo.getId());
        logInfo(" Folder Version: " + foInfo.getVersion());
        logInfo(" renamedOnServer: " + renamedOnServer);
        logInfo(" stillPresent: " + stillPresent);
        logInfo(" createdNew: " + createdNew);

    }

    /**
     * Remove information about other members of a folder at {@code basedir}.
     * <ol>
     * <li>(meta)Members</li>
     * <li>(meta)Locks</li>
     * <li>(systemSubdir)FolderStatistic</li>
     * <li>(systemSubdir).PowerFolder.db(.bak)</li>
     * </ol>
     *
     * @param basedir
     */
    private void cleanupMetaInformation(Path basedir) {
        Reject.ifNull(basedir, "Base dir is null");
        try {
            Path systemSubdir = basedir
                    .resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR);
            Path metaSubfolder = systemSubdir
                    .resolve(Constants.METAFOLDER_SUBDIR);

            // remove members
            Files.deleteIfExists(
                    metaSubfolder.resolve(Folder.METAFOLDER_MEMBERS));
            // remove folder statistic
            Files.deleteIfExists(systemSubdir.resolve(Folder.FOLDER_STATISTIC));
            // remove database
            Files.deleteIfExists(systemSubdir.resolve(Constants.DB_FILENAME));
            Files.deleteIfExists(
                    systemSubdir.resolve(Constants.DB_BACKUP_FILENAME));
            // remove locks
            PathUtils.recursiveDelete(
                    metaSubfolder.resolve(Folder.METAFOLDER_LOCKS_DIR));
        } catch (IOException e) {
            logInfo("Could not delete members list and/or lock files in case of possible hijack. " + e);
        }
    }

    /**
     * PFS-2438 / PFC-3136
     *
     * @param foInfo  the new or old folder info
     * @param newName the new name to rename to.
     * @return the new internalized FolderInfo with the new name.
     */
    public FolderInfo renameFolder(FolderInfo foInfo, String newName) {
        Reject.ifNull(foInfo, "folder info is null");
        Reject.ifBlank(newName, "New name is blank");

        if (foInfo.getName().equals(newName)) {
            return foInfo;
        }
        FolderInfo newFolderInfo = FolderInfoFactory.rename(foInfo, newName);
        renameFolder(newFolderInfo, false, null);
        return newFolderInfo;
    }

    /**
     * PFC-3136
     *
     * @param newFolderInfo  the new folder info
     * @param moveData if to move the data on disk
     * @param ownerDisplayName the display name of the owner of the folder to use as directory suffix
     * @return true if the data was moved, false if on same directory
     */
    public boolean renameFolder(FolderInfo newFolderInfo, boolean moveData, String ownerDisplayName) {
        Reject.ifNull(newFolderInfo, "folder info is null");

        newFolderInfo.intern(true);

        Folder folder = folders.get(newFolderInfo);
        if (folder == null) {
            return false;
        }
        folder.updateInfo(newFolderInfo);
        folders.remove(newFolderInfo);
        folders.put(newFolderInfo, folder);
        // A rename may relocate the folder, so drop everything rather than guessing the old path.
        existingFolderCache.invalidateAll();
        // PFC-3543: local base / interruption state may have changed on rename.
        refreshInterruptedSubFolders();
        Folder metaFolder = getMetaFolder(newFolderInfo);
        if (metaFolder != null) {
            metaFolder.updateInfo(newFolderInfo.getMetaFolderInfo());
            metaFolders.remove(newFolderInfo);
            metaFolders.put(newFolderInfo, metaFolder);
        }

        // Only move if path is different
        // PF-1968: An encrypted folder <name>.e2ee lies in <name> - or still in <name>.e2ee, set up before
        String localDirName = folder.getLocalBase().getFileName().toString();
        moveData &= !CryptomatorSupport.isLocalDirName(localDirName, newFolderInfo.getLocalizedName());
        if (moveData) {
            String dirName = PathUtils.removeInvalidFilenameChars(
                CryptomatorSupport.localDirName(newFolderInfo.getLocalizedName()));
            if (StringUtils.isNotBlank(ownerDisplayName)) {
                dirName += " (";
                dirName += PathUtils.removeInvalidFilenameChars(ownerDisplayName);
                dirName += ")";
            }
            Path newDirectory = folder.getLocalBase().getParent().resolve(dirName);
            folder = moveLocalFolder(folder, newDirectory, true);
            if (folder == null) {
                logWarning(newFolderInfo + ": Failed to move to new directory " + newDirectory);
                return false;
            }
        } else {
            for (Member member: folder.getConnectedMembers()) {
                member.synchronizeFolderMemberships(null, true);
            }
        }

        logFine(newFolderInfo + ": Rename done");
        return true;
    }

    /**
     * First check, if there is a Folder with the name equal to the {@code file}
     * 's name. Only if {@code fi} is not {@code null}, there is no known Folder
     * with the same name, the new and old name are not equal and
     * {@code stillPresent} is false, the Folder is renamed locally and on the
     * remote server.
     *
     * @param client       The client to check for the currently logged in users folders.
     * @param file         The file that is to be handled as a new folder
     * @param foInfo       A Folder that might be the one found at {@code file}
     * @param stillPresent Is the Folder {@code fi} still present?
     * @return A FolderInfo containing renamed information, an already known
     * Folder at {@code file} or {@code null} if it is a new Folder.
     * @throws FolderRenameException If the server was not able to rename the folder or any other
     *                               exception occured during the renameing process
     */
    private FolderInfo tryRenaming(ServerClient client, Path file,
                                   FolderInfo foInfo, boolean stillPresent) throws FolderRenameException {
        Folder folder = foInfo.getFolder(getController());
        FolderInfo knownFolderWithSameName = null;

        String dirName = file.getFileName().toString();
        for (FolderInfo folderInfo : client.getAccountFolders()) {
            // PF-1968: also an encrypted folder <name>.e2ee in <name>; exact - "<name> (2)" is another folder
            if (CryptomatorSupport.isExactLocalDirName(dirName, folderInfo.getLocalizedName())) {
                knownFolderWithSameName = folderInfo;
                break;
            }
        }

        if (foInfo == null) {
            return knownFolderWithSameName;
        }

        String oldName = foInfo.getName();
        // PF-1968: A renamed directory never drops the marker of an encrypted folder
        boolean sameName = CryptomatorSupport.isLocalDirName(dirName, oldName);
        String newName = CryptomatorSupport.isE2EEFolderName(oldName)
                ? CryptomatorSupport.withSuffix(dirName) : dirName;

        logInfo("tryRenaming");
        logInfo(" file: " + file);
        logInfo(" name: " + foInfo.getName());
        logInfo(" ID: " + foInfo.getId());
        logInfo(" knownFolderWithSameName: " + knownFolderWithSameName);
        logInfo(" stillPresent: " + stillPresent);

        if (knownFolderWithSameName == null && !sameName && !stillPresent) {
            /*
             * Change the name locally before the server is called. The
             * server will notify all clients to update their folder names.
             * Renaming the folder first prevents that the client which
             * renamed the folder changes it via the server's update.
             */
            logInfo("Renaming " + foInfo + " to '" + newName + "'");

            if (folder != null && folder.checkIfDeviceDisconnected()) {
                removeFolder(folder, false, true);
                ignoredFolderDirectories.remove(folder.getLocalBase());
            }

            FolderService foServ = client.getFolderService(foInfo);
            try {
                boolean isFolderAdmin = getController().getSecurityManager().hasPermission(
                        getMySelf().getInfo(), FolderPermission.admin(foInfo));
                if (isFolderAdmin && foServ.renameFolder(foInfo, newName)) {
                    foInfo = FolderInfoFactory.rename(foInfo, newName);
                } else {
                    logWarning("Could not rename the Folder " + oldName
                            + " on the server to " + foInfo.getName());
                    final String copyNewName = newName;
                    final String copyOldName = oldName;

                    if (getController().isUIEnabled() && getController().getUIController().isStarted()) {
                        // FIXME: Use Notifications instead of in-your-face dialog:
                        UIUtil.invokeLaterInEDT(() -> DialogFactory.genericDialog(
                                getController(),
                                Translation
                                        .get("notice.rename_folder_failed.title"),
                                Translation
                                        .get(
                                                "notice.rename_folder_failed.summary",
                                                CryptomatorSupport.displayName(copyNewName),
                                                CryptomatorSupport.displayName(copyOldName)),
                                GenericDialogType.WARN));
                    }
                    throw new FolderRenameException(file, foInfo);
                }
            } catch (de.dal33t.powerfolder.security.SecurityException e) {
                logWarning(e.getMessage());
                throw new FolderRenameException(file, foInfo, e);
            } catch (RuntimeException e) {
                logSevere("Unable to rename folder: " + oldName + ": " + e, e);
                throw new FolderRenameException(file, foInfo, e);
            }
        }

        return foInfo;
    }

    private void checkTopAndSubfolderRelations() {
        for (Folder folder: getFolders()) {
            folder.checkTopAndSubfolderRelation();
        }
    }

    /**
     * Check if the Folder referenced by {@code fi} is still known, the base
     * directory exists and it contains the folder statistic subdirectory.
     *
     * @param fi
     * @return {@code True} if the folder is known to PowerFolder, its base
     * directory exists and the statistic subdirectory exists and is connected to storage.
     * {@code False} otherwise.
     */
    private boolean folderStillExists(FolderInfo fi) {
        if (fi == null) {
            return false;
        }

        Folder fo = fi.getFolder(getController());
        if (fo == null) {
            return false;
        }

        Path base = fo.getLocalBase();

        if (Files.notExists(base)) {
            return false;
        }

        Path systemSubDir = fo.getSystemSubDir().resolve(
                Folder.FOLDER_STATISTIC);

        if (Files.notExists(systemSubDir)) {
            return false;
        }

        if (fo.checkIfDeviceDisconnected()) {
            return false;
        }

        return true;
    }

    /**
     * Checks for the meta directory in the {@code file} to determine if this
     * file points to a directory, that is already a {@link Folder}.<br />
     * <br />
     * This method takes a look at the {@link FolderStatisticInfo} stored in the
     * meta direcoty of the Folder to get the {@link FolderInfo}.
     *
     * @param file
     * @return The {@link FolderInfo} of the Folder the file points to, or
     * {@code null}, if the file does not point to a Folder.
     */
    private FolderInfo checkSystemSubdirForFolder(Path file) {
        FolderInfo folderInfo = FolderInfoFactory.readFrom(file);
        if (folderInfo != null) {
            return folderInfo;
        }

        Path meta = file.resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR).resolve(
                Folder.FOLDER_STATISTIC);
        FolderStatisticInfo info = FolderStatisticInfo.load(meta);

        if (info == null) {
            return null;
        }

        return info.getFolder();
    }

    /**
     * Scan the PowerFolder base directory for directories that should be
     * deleted.
     *
     * @return true if executed. false if not executed, e.g. not logged in, paused, etcs
     */
    private boolean lookForFoldersToBeRemoved() {
        if (!getMySelf().isServer()) {
            if (!getController().getOSClient().isLoggedIn()) {
                if (isFine()) {
                    logFine("Skipping searching for folders to be removed...");
                }
                return false;
            }
            if (!ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
                    .getValueBoolean(getController())) {
                if (isFine()) {
                    logFine("Skipping searching for folders to be deleted (no strict security)...");
                }
                return false;
            }
        }
        if (isFine()) {
            logFine("Searching for folders to be removed...");
        }
        // TODO BOTTLENECK: Takes much CPU -> Implement via jnotify
        Path baseDir = getFoldersBasedir();
        if (Files.notExists(baseDir) || !Files.isReadable(baseDir)) {
            return false;
        }
        final Set<String> ignoredFoldersLC = new HashSet<>();
        Account a = getController().getOSClient().getAccount();
        for (FolderInfo foInfo : a.getFolders()) {
            ignoredFoldersLC
                    .add(foInfo.getLocalizedName().toLowerCase().trim());
        }

        // Get all directories
        Filter<Path> filter = entry -> {
            String name = entry.getFileName().toString();
            if (name.equals(Constants.POWERFOLDER_SYSTEM_SUBDIR)) {
                return false;
            }
            if (name.equals(ConfigurationEntry.FOLDER_BASEDIR_DELETED_DIR.getValue(getController()))
                    || name.equals(ConfigurationEntry.FOLDER_BASEDIR_DELETED_DIR.getDefaultValue())) {
                return false;
            }
            if (name.equals(Constants.LEGACY_BACKUP_REMOVE)) {
                return false;
            }
            if (name.equalsIgnoreCase(DIRNAME_SNAPSHOT)) {
                return false;
            }
            if (ignoredFoldersLC.contains(name.toLowerCase())) {
                return false;
            }
            if (!Files.isDirectory(entry)) {
                return false;
            }
            if (isDrive(entry)) {
                logFine(entry + ": mounted volume in base dir, not removed");
                return false;
            }
            return true;
        };

        try (DirectoryStream<Path> directories = Files.newDirectoryStream(
                baseDir, filter)) {
            for (Path dir : directories) {
                boolean known = false;
                for (Folder folder : getFolders()) {
                    Path localBase = folder.getLocalBase();
                    if (localBase.equals(dir)
                            || localBase.toAbsolutePath().startsWith(
                            dir.toAbsolutePath())) {
                        known = true;
                        break;
                    }
                }
                if (known) {
                    // Is know/a shared folder. don't delete
                    continue;
                }

                // If directory is not mapped to a folder, delete it
                String deletedBaseDir = ConfigurationEntry.FOLDER_BASEDIR_DELETED_DIR
                        .getValue(getController());
                if (StringUtils.isNotBlank(deletedBaseDir)) {
                    Path deletedTargetDir = PathUtils.createEmptyDirectory(
                            getFoldersBasedir().resolve(deletedBaseDir), dir
                                    .getFileName().toString());
                    PathUtils.recursiveMove(dir, deletedTargetDir);
                } else {
                    PathUtils.recursiveDelete(dir);
                }
            }
        } catch (IOException ioe) {
            logWarning(ioe.getMessage());
            return false;
        }
        return true;
    }

    /**
     * PF-1968: Is the directory a drive: the root of a file system (e.g. {@code X:\}) or the mount point of another
     * volume (its file store differs from the one of its parent directory), e.g. an unlocked Cryptomator vault? A
     * symbolic link is no drive (PFS-2871), neither is a directory whose file store is unknown (e.g. not existing).
     *
     * @param dir the directory.
     * @return true if the directory is a drive.
     */
    public static boolean isDrive(Path dir) {
        if (dir == null) {
            return false;
        }
        Path path = dir.toAbsolutePath();
        if (path.equals(path.getRoot())) {
            return true;
        }
        Path parent = path.getParent();
        if (parent == null || Files.isSymbolicLink(path)) {
            return false;
        }
        FileStore store = fileStoreOf(path);
        FileStore parentStore = fileStoreOf(parent);
        return store != null && parentStore != null && !store.equals(parentStore);
    }

    /**
     * PF-1968: Drives must not be set up or shared as folder if {@link ConfigurationEntry#FOLDER_CREATE_DRIVE_ALLOWED}
     * is false. Existing folders still mount.
     *
     * @param dir the local directory of a new or shared folder.
     * @return true if the directory is a drive and drives are not allowed.
     */
    public boolean isDriveRefused(Path dir) {
        return !ConfigurationEntry.FOLDER_CREATE_DRIVE_ALLOWED.getValueBoolean(getController()) && isDrive(dir);
    }

    private static FileStore fileStoreOf(Path dir) {
        try {
            return Files.getFileStore(dir);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * In sync = all folders are 100% synced and all syncing actions have
     * stopped.
     *
     * @return true if all folders are 100% in sync
     */
    public boolean isInSync() {
        for (Folder folder : getFolders()) {
            if (!folder.isInSync()) {
                if (isWarning()) {
                    logWarning(folder + " not in sync yet");
                }
                return false;
            }
        }
        return true;
    }

    /**
     * Gets a metaFolder for a FolderInfo. NOTE: the folderInfo is the content
     * Folder's FolderInfo, NOT the FolderInfo of the metaFolder. BUT the
     * metaFolders Map key holds the content FolderInfo
     *
     * @param contentFolderInfo contents Folder's FolderInfo
     * @return the meta folder.
     */
    public Folder getMetaFolder(FolderInfo contentFolderInfo) {
        return metaFolders.get(contentFolderInfo);
    }

    /**
     * @param metaFolderInfo
     * @return the content folder for a metaFolder's info.
     */
    public Folder getContentFolder(FolderInfo metaFolderInfo) {
        if (!metaFolderInfo.isMetaFolder()) {
            return null;
        }
        return getFolder(metaFolderInfo.lookupContentFolderInfo());
    }

    // Callbacks from ServerClient on login ***********************************

    private ReentrantLock accountSyncLock = new ReentrantLock();

    public void updateFolders(AccountDetails ad) {
        Reject.ifNull(ad, "AccountDetails");
        Account a = ad.getAccount();
        if (getMySelf().isServer()) {
            return;
        }
        if (!a.isValid()) {
            return;
        }
        if (!accountSyncLock.tryLock()) {

            // Skip if currently setting up folders.
            // Especially not to remove recently created local folders.
            // Usecase: Client Backup / Personal folders.
            logFine("Skip syncing folder setup with account permissions("
                    + a.getFolders() + "): " + a.getUsername());
            return;
        }
        try {
            basedirScanLock.readLock().lock();
            if (isFine()) {
                logFine("Syncing folder setup with account permissions("
                        + a.getFolders().size() + "): " + a.getUsername());
            }
            Collection<FolderInfo> created = createLocalFolders(ad);
            if (ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
                    .getValueBoolean(getController())) {
                if (!created.isEmpty()) {
                    // Let things (Account update) settle down / See above.
                    // Usecase: Client Backup / Personal folders.
                    try {
                        Thread.sleep(5000L);
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                }

                if (ProUtil.isServerConfig(getController())) {
                    logSevere("Found server config running with client installation. "
                            + "Won't delete local folders.");
                    return;
                }
                removeLocalFolders(a, created);
            } else {
                // PFC-2486
                for (Folder folder : getFolders()) {
                    if (!a.hasReadPermissions(folder.getInfo())) {
                        AccessDeniedProblem problem = new AccessDeniedProblem(
                                folder.getInfo());
                        folder.removeProblem(problem);
                        folder.addProblem(problem);
                    } else if (folder.countProblems() > 0) {
                        AccessDeniedProblem problem = new AccessDeniedProblem(
                                folder.getInfo());
                        folder.removeProblem(problem);
                    }
                }
            }
        } finally {
            basedirScanLock.readLock().unlock();
            accountSyncLock.unlock();
        }
    }

    public Folder moveLocalFolder(Folder folder, Path targetPath) {
        return moveLocalFolder(folder, targetPath, false);
    }

    /**
     * PFS-5926: mounts a folder anew at the place its data already is - nothing on disk moves. A subfolder nested in
     * a moved one travelled with the parent directory while its base kept naming the old place.
     *
     * @return the folder mounted at {@code newBase}, or the folder as it is when there is nothing to rebase
     */
    public Folder rebaseLocalFolder(Folder folder, Path newBase) {
        if (folder.getLocalBase().equals(newBase) || !Files.isDirectory(newBase)) {
            return folder;
        }
        // INT-1983: before the folder is unmounted from its current place
        requireAllowedBase(folder.getInfo(), newBase);
        basedirScanLock.readLock().lock();
        try {
            FolderSettings fs = FolderSettings.load(getController(), folder.getConfigEntryId()).changeBaseDir(newBase);
            List<String> patterns = folder.getDiskItemFilter().getPatterns();
            removeFolder(folder, false, false);
            Folder rebased;
            try {
                rebased = createFolder(folder.getInfo().intern(), fs, false);
            } catch (RuntimeException e) {
                // PFS-5976: configured at the new place - the next mount finds it there, also a static one
                saveFolderConfig(folder.getInfo(), fs);
                throw e;
            }
            for (String pattern : patterns) {
                rebased.addPattern(pattern);
            }
            fireFolderMoved(rebased, folder);
            return rebased;
        } finally {
            basedirScanLock.readLock().unlock();
        }
    }

    public Folder moveLocalFolder(Folder folder, Path targetPath, boolean atomic) {

        boolean sourceEncrypted = EncryptedFileSystemUtils.isCryptoInstance(folder.getLocalBase());
        boolean targetEncrypted = targetPath.getFileName().toString().endsWith(Constants.FOLDER_ENCRYPTION_SUFFIX);

        /*
         * Allowed moving constellations:
         * 1. encrypted Folder -> encrypted Folder
         * 2. unencrypted Folder -> unencrypted Folder
         * 3. unencrypted Folder -> encrypted Folder
         */

        if (folder.getLocalBase().equals(targetPath)) {
            logInfo("Source and target path of folder are same. doing nothing: "
                    + folder.getLocalBase() + " and " + targetPath);
            return null;
        }
        if (sourceEncrypted && !targetEncrypted) {
            logWarning("Not allowed to move encrypted folder to unencrypted target directory. From: "
                    + folder.getLocalBase() + " to " + targetPath);
            return null;
        }

        targetPath = PathUtils.removeInvalidFilenameChars(targetPath);
        // INT-1983: before any data moves. Refused like a busy target - nothing happens, the caller rolls back
        if (!allowsBase(folder.getInfo(), targetPath)) {
            return null;
        }

        if (Files.exists(targetPath) && !PathUtils.isEmptyDir(targetPath)) {
            Path localBase = folder.getPhysicalDir();
            logWarning(folder + ": Not moving to new directory "
                    + targetPath.toString()
                    + ". The new directory is not empty. "
                    + "Keeping the old directory " + localBase);
            return null;
        }

        boolean moved = false;
        long start = System.currentTimeMillis();
        try {
            basedirScanLock.readLock().lock();

            Path sourceDirectory = folder.getPhysicalDir().toRealPath();

            if (sourceDirectory.equals(targetPath)) {
                logFine("Not required to move folder from/to " + targetPath);
                return folder;
            }
            FolderSettings fs = FolderSettings.load(getController(),
                    folder.getConfigEntryId());

            boolean deleteOriginalDirectory = false;

            // Remember patterns if content not moving.
            List<String> patterns = folder.getDiskItemFilter().getPatterns();

            // Remove the old folder from the repository.
            removeFolder(folder, false, false);

            // Move it.
            try {
                if (Files.exists(targetPath) && PathUtils.isEmptyDir(targetPath)) {
                    // Delete empty target target path. Might have been created through resolveTargetDirectory
                    PathUtils.recursiveDelete(targetPath);
                }

                if (atomic) {
                    moveDirectory(sourceDirectory, targetPath);
                } else {
                    PathUtils.recursiveMoveCopyFallbackVisitor(sourceDirectory, targetPath);
                }

                fs = fs.changeBaseDir(targetPath);
                moved = true;
            } catch (IOException e) {
                if (atomic) {
                    logWarning(folder + ": Unable to move to " + targetPath + ". " + e);
                } else {
                    // Use fallback copy + delete
                    if (Files.exists(targetPath) && PathUtils.isEmptyDir(targetPath)) {
                        // Delete empty target target path. Might have been created through resolveTargetDirectory
                        try {
                            PathUtils.recursiveDelete(targetPath);
                        } catch (IOException ex) {
                            logWarning("Unable to cleanup empty target path while moving folder " + folder.getName() + " to " + targetPath + ": " + e);
                        }
                    }
                    if (Files.notExists(targetPath)) {
                        try {
                            PathUtils.recursiveCopyVisitor(sourceDirectory, targetPath);
                            fs = fs.changeBaseDir(targetPath);
                            moved = true;
                            deleteOriginalDirectory = true;
                        } catch (IOException ex) {
                            logWarning("Unable to move/copy folder " + folder.getName() + " to " + targetPath + ". @" + ex + " and " + e);
                            deleteOriginalDirectory = false;
                        }
                    }

                    try {
                        Long[] sizes = PathUtils.calculateDirectorySizeAndCount(targetPath);
                        long targetSizeBytes = 0;
                        long targetNFiles = 0;
                        if (sizes.length >= 2) {
                            targetSizeBytes = sizes[0];
                            targetNFiles = sizes[1];
                        }
                        sizes = PathUtils.calculateDirectorySizeAndCount(sourceDirectory);
                        long sourceSizeBytes = 0;
                        long sourceNFiles = 0;
                        if (sizes.length >= 2) {
                            sourceSizeBytes = sizes[0];
                            sourceNFiles = sizes[1];
                        }
                        if (targetNFiles > sourceNFiles && targetSizeBytes > sourceSizeBytes) {
                            if (sourceNFiles > 0 || sourceSizeBytes > 0) {
                                logSevere("Possible incomplete folder move from " + sourceDirectory + " to " + targetPath +
                                        ". Files in source: " + sourceNFiles + " (" + Format.formatBytesShort(sourceSizeBytes) + "), " +
                                        "target: " + targetNFiles + " (" + Format.formatBytesShort(targetSizeBytes) + "). " +
                                        "Using target path: " + targetPath);
                            }
                            fs = fs.changeBaseDir(targetPath);
                            moved = true;
                        }
                    } catch (RuntimeException rte) {
                        logSevere("Possible incomplete folder move: Error on folder " + folder.getName() + " from " + sourceDirectory + " to " + targetPath + ": " + rte, rte);
                    }
                }
            }

            // Create the new Folder in the repository.
            Folder oldFolder = folder;
            folder = createFolder(folder.getInfo().intern(), fs, false);
            PathUtils.setAttributesOnWindows(folder.getLocalBase(), null, true);
            PathUtils.setAttributesOnWindows(folder.getSystemSubDir(), true, true);

            if (moved) {
                fireFolderMoved(folder, oldFolder);
            }

            // Restore patterns
            for (String pattern : patterns) {
                folder.addPattern(pattern);
            }

            if (moved) {
                long took = System.currentTimeMillis() - start;
                logInfo(folder + ": Successfully moved folder from " + sourceDirectory + " to " + targetPath + ". Took " + took + "ms.");
            } else {
                logInfo(folder + ": Not moved folder from " + sourceDirectory + " to " + targetPath + ". Using old directory");
            }

            // If the folder just has been copied, delete the old directory
            if (deleteOriginalDirectory) {
                try {
                    if (Files.exists(sourceDirectory)) {
                        PathUtils.recursiveDeleteVisitor(sourceDirectory);
                    }
                } catch (IOException e) {
                    logWarning("Failed to delete source directory " + sourceDirectory
                            + " after moving folder " + folder.getName() + " to " + targetPath, e);
                }
            }

        } catch (IOException e) {
            logWarning(folder + ": Unable to move to " + targetPath + ". " + e, e);
            logFine(e);
            return null;
        } finally {
            basedirScanLock.readLock().unlock();
        }

        return moved ? folder : null;
    }

    /**
     * Windows refuses to rename a directory while anything below it is open, and a virus scanner or indexer opens
     * freshly written files for a moment - so a refused rename is tried again for up to three seconds.
     */
    private static void moveDirectory(Path source, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(source, target);
                return;
            } catch (AccessDeniedException e) {
                if (attempt >= 30) {
                    throw e;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void removeLocalFolders(Account a, Collection<FolderInfo> skip) {
        if (!a.isValid()) {
            return;
        }
        for (Folder folder : getFolders()) {
            if (skip.contains(folder.getInfo())) {
                continue;
            }
            if (!a.hasReadPermissions(folder.getInfo())) {
                logWarning("Removing local " + folder + ' ' + a
                        + " does not have read permission. Wiping out data.");
                removeFolder(folder, true);
                final Path localBase = folder.getLocalBase();
                getController().getIOProvider().startIO(new Runnable() {
                    public void run() {
                        try {
                            Thread.sleep(2000L);
                            PathUtils.recursiveDelete(localBase);
                        } catch (Exception e) {
                            logWarning("Unable to delete directory: "
                                    + localBase);
                        }
                    }
                });
            }
        }
    }

    synchronized Collection<FolderInfo> createLocalFolders(AccountDetails ad) {
        Account a = ad.getAccount();
        if (!a.isValid()) {
            return Collections.emptyList();
        }
        Map<FolderInfo, FolderSettings> folderInfos = new HashMap<>();
        for (Iterator<String> it = onLoginFolderEntryIds.iterator(); it
                .hasNext(); ) {
            String folderEntryId = it.next();
            FolderSettings settings = FolderSettings.load(getController(),
                    folderEntryId);
            String folderName = FolderSettings.loadFolderName(getController()
                    .getConfig(), folderEntryId);
            if (settings == null) {
                String folderDirStr = getController().getConfig().getProperty(
                        PREFIX_V4 + folderEntryId
                                + FolderSettings.DIR);
                logWarning("Not setting up folder " + folderName + " / "
                        + folderEntryId + " local base dir not found: "
                        + folderDirStr);
                continue;
            }
            FolderInfo foInfo = null;
            for (FolderInfo candidate : a.getFolders()) {
                if (candidate.getName().equals(folderName)) {
                    logInfo("Folder found on account " + a.getUsername()
                            + ". Loading it: " + candidate);
                    foInfo = candidate;
                    break;
                }
            }
            // Actually create the directory
            try {
                basedirScanLock.readLock().lock();
                try {
                    Files.createDirectories(settings.getLocalBaseDir());
                } catch (IOException ioe) {
                    if (isFine()) {
                        logFine(ioe.getMessage());
                    }
                }

                if (foInfo == null) {
                    // Spawn/Create a new one.
                    foInfo = backupFolderOfAccount(folderName, a.createInfo());
                    logInfo("Folder not found on account " + a.getUsername()
                            + ". Created new: " + foInfo);
                }

                // Make sure it is backed up by the server.
                boolean scheduleCreateOnServer = false;
                try {
                    // Do it synchronous. Otherwise we might get race conditions.
                    getController().getOSClient().getFolderService().createFolder(foInfo, null);
                    if (settings != null && ad.getAccount().hasAdminPermission(foInfo)) {
                        getController().getOSClient().getFolderService(foInfo)
                                .setArchiveMode(foInfo, settings.getVersions());
                    }
                } catch (Exception e) {
                    scheduleCreateOnServer = true;
                }

                Folder folder = createFolder(foInfo, settings, true);
                folder.addDefaultExcludes();

                if (scheduleCreateOnServer) {
                    logFine("Scheduling setup of folder: " + foInfo.getName());
                    CreateFolderOnServerTask task = new CreateFolderOnServerTask(foInfo,
                            null);
                    task.setArchiveVersions(settings.getVersions());
                    getController().getTaskManager().scheduleTask(task);
                }

                // Remove from pending entries.
                it.remove();
                folderInfos.put(foInfo, settings);
            } catch (Exception e) {
                logWarning("Unable to create folder " + folderName + " at "
                        + settings.getLocalBaseDir() + ". " + e);
            } finally {
                basedirScanLock.readLock().unlock();
            }
        }
        // If a UI client is running and AUTO_SETUP_ACCOUNT_FOLDERS is enabled, check if there is enough disk space for all folders.
        // If there is not enough disk space, disable AUTO_SETUP_ACCOUNT_FOLDERS and send a notification
        if (getController().isUIEnabled() && ConfigurationEntry.AUTO_SETUP_ACCOUNT_FOLDERS.getValueBoolean(getController()) && !sufficientDiskSpaceAvailable(ad)) {
            ConfigurationEntry.AUTO_SETUP_ACCOUNT_FOLDERS.setValue(getController(), false);
            getController().saveConfig();
            Notice notice = new WarningNotice(Translation.get("disc_space_warning.title"), Translation.get("disc_space_warning.summary"), Translation.get("disc_space_warning.summary"));
            getController().getUIController().getApplicationModel().getNoticesModel().handleNotice(notice);
        }
        if (ConfigurationEntry.AUTO_SETUP_ACCOUNT_FOLDERS
                .getValueBoolean(getController())) {
            // PFC-3669: top folders first - a subfolder is set up inside its top folder only once that is there
            for (FolderInfo folderInfo : autoSetupOrder(a.getFolders())) {
                if (hasJoinedFolder(folderInfo)) {
                    continue;
                }
                if (folderInfo.getName().equals(Constants.MAIL_ATTACHMENT_FOLDER)) {
                    continue;
                }

                String folderName = PathUtils.removeInvalidFilenameChars(folderInfo.getLocalizedName());

                SyncProfile profile = SyncProfile.getDefault(getController());
                // PFC-3669: a subfolder of a top folder mounted here goes to its place in it - the top folder passed
                // the checks below already
                Path suggestedLocalBase = autoSetupBase(folderInfo);
                if (suggestedLocalBase == null && folderInfo.isSubFolder()
                    && getFolder(folderInfo.getTopFolder()) != null)
                {
                    logWarning(folderInfo + ": Not set up, " + folderInfo.locationPath() + " is no place inside "
                        + folderInfo.getTopFolder());
                    continue;
                }
                if (suggestedLocalBase == null) {
                    UserDirectory userDir = null;

                    // PFS-2412:
                    if (!a.hasOwnerPermission(folderInfo)) {
                        try {
                            String ownerDisplayname = getController().getOSClient()
                                    .getFolderService(folderInfo).getOwnerDisplayname(folderInfo);
                            if (StringUtils.isNotBlank(ownerDisplayname)) {
                                folderName += " (";
                                folderName += PathUtils.removeInvalidFilenameChars(ownerDisplayname);
                                folderName += ")";
                            }
                        } catch (RemoteCallException e) {
                            log.warning("Unable to retrieve owner name of " + folderInfo.getName() + ". " + e);
                            continue;
                        }
                    } else {
                        // Allow to sync user directories only for folders user is owner of.
                        userDir = UserDirectories.getUserDirectories(getController()).get(folderName);
                    }

                    if (userDir != null) {
                        if (isIgnoredFolderDirectory(userDir.getDirectory())) {
                            continue;
                        }
                        suggestedLocalBase = userDir.getDirectory();
                    } else {
                        // Moderate strategy. Use existing folders.
                        // PF-1968: <name> for an encrypted folder <name>.e2ee; never the directory of another folder
                        suggestedLocalBase = joinFolderDir(folderName);
                        if (Files.exists(suggestedLocalBase)) {
                            logInfo("Using existing directory "
                                    + suggestedLocalBase + " for " + folderInfo);
                        }
                    }

                    // PF-898
                    if (!ConfigurationEntry.FOLDER_CREATE_ALLOW_NETWORK.getValueBoolean(getController()) &&
                            Files.exists(suggestedLocalBase)) {

                        try {
                            if (Files.isSymbolicLink(suggestedLocalBase)) {
                                suggestedLocalBase = suggestedLocalBase.toRealPath();
                            }
                        } catch (IOException e) {
                            logWarning("Failed to resolve symlink at "
                                    + suggestedLocalBase + " for folder "
                                    + folderInfo.getName());
                            throw new IllegalStateException("Failed to resolve symlink at "
                                    + suggestedLocalBase + " for folder "
                                    + folderInfo.getName());
                        }

                        try {
                            if (PathUtils.isNetworkPath(suggestedLocalBase)) {
                                logWarning("No auto setup up on network drive for folder " + folderInfo.getName() + "/"
                                        + folderInfo.getId() + " @ " + suggestedLocalBase);
                                continue;
                            }
                        } catch (IOException e) {
                            logWarning("Failed to resolve symlink at " + suggestedLocalBase);
                            throw new IllegalStateException("Failed to resolve symlink at "
                                    + suggestedLocalBase + " for folder "
                                    + folderInfo.getName());
                        }
                    }

                    if (isIgnoredFolderDirectory(suggestedLocalBase)) {
                        continue;
                    }
                }

                logInfo("Auto setting up folder " + folderInfo.getName() + "/"
                        + folderInfo.getId() + " @ " + suggestedLocalBase);

                // Correct local path if in UserDirectories.
                FolderSettings settings = new FolderSettings(
                        suggestedLocalBase, profile,
                        ConfigurationEntry.DEFAULT_ARCHIVE_VERSIONS
                                .getValueInt(getController()));

                try {
                    // Actually create the directory
                    basedirScanLock.readLock().lock();
                    Files.createDirectories(settings.getLocalBaseDir());

                    Folder folder = createFolder(folderInfo, settings, true);
                    folder.addDefaultExcludes();
                    folderInfos.put(folderInfo, settings);
                } catch (IOException ioe) {
                    if (isFine()) {
                        logFine(ioe.getMessage());
                    }
                } catch (Exception e) {
                    logWarning("Unable to create folder "
                            + folderInfo.getName() + " at "
                            + settings.getLocalBaseDir() + ". " + e);
                } finally {
                    basedirScanLock.readLock().unlock();
                }
            }
        }

        return folderInfos.keySet();
    }

    /**
     * PFC-3669: a subfolder of a top folder mounted here is set up at its location in it - the mount puts it there
     * anyway. The directory made at a place in the base directory was left behind empty, and once the subfolder was
     * renamed it was set up as a new top folder of the old name.
     *
     * <p>
     * The location comes from the server: it is resolved like every other one (INT-1978), a place that is not inside
     * the top folder keeps the suggestion.
     *
     * @return the place inside the top folder, {@code null} for a top folder, a subfolder whose top folder is not
     *         mounted here, or a location that is no place inside it
     */
    Path autoSetupBase(FolderInfo folderInfo) {
        Folder topFolder = folderInfo.isSubFolder() ? getFolder(folderInfo.getTopFolder()) : null;
        return topFolder != null ? topFolder.resolveLocation(folderInfo.locationPath()) : null;
    }

    /** PFC-3669: top folders first, then the subfolders, outermost first. */
    static List<FolderInfo> autoSetupOrder(Collection<FolderInfo> folderInfos) {
        List<FolderInfo> ordered = new ArrayList<>(folderInfos);
        ordered.sort(Comparator.comparingInt(FolderInfo::locationDepth));
        return ordered;
    }

    // Event support **********************************************************

    private void fireFolderCreated(Folder folder, String oldLocationPath) {
        folderRepositoryListenerSupport
                .folderCreated(new FolderRepositoryEvent(this, folder, oldLocationPath));
    }

    private void fireFolderRemoved(Folder folder) {
        folderRepositoryListenerSupport
                .folderRemoved(new FolderRepositoryEvent(this, folder));
    }

    /**
     * PFC-3536: Called by {@link Folder#unshare} once the subfolder is out of the repository. Package
     * visible on purpose: only the unshare may say so, a plain unmount goes through the same
     * {@link #removeFolder} and must not.
     */
    void fireSubFolderUnshared(Folder subFolder) {
        folderRepositoryListenerSupport.subFolderUnshared(new FolderRepositoryEvent(this, subFolder));
    }

    private void fireFolderMoved(Folder newFolder, Folder oldFolder) {
        folderRepositoryListenerSupport
                .folderMoved(new FolderRepositoryEvent(this, newFolder, oldFolder));
    }

    private void fireMaintanceStarted(Folder folder) {
        folderRepositoryListenerSupport
                .maintenanceStarted(new FolderRepositoryEvent(this, folder));
    }

    private void fireMaintenanceFinished(Folder folder) {
        folderRepositoryListenerSupport
                .maintenanceFinished(new FolderRepositoryEvent(this, folder));
    }

    private void fireCleanupStarted() {
        folderRepositoryListenerSupport
                .cleanupStarted(new FolderRepositoryEvent(this));
    }

    private void fireCleanupFinished() {
        folderRepositoryListenerSupport
                .cleanupFinished(new FolderRepositoryEvent(this));
    }

    public void addFolderRepositoryListener(FolderRepositoryListener listener) {
        ListenerSupportFactory.addListener(folderRepositoryListenerSupport,
                listener);
    }

    public void removeFolderRepositoryListener(FolderRepositoryListener listener) {
        ListenerSupportFactory.removeListener(folderRepositoryListenerSupport,
                listener);
    }

    private void removeConfigEntries(String folderEntryId) {
        Properties config = getController().getConfig();
        FolderSettings.removeEntries(config, folderEntryId);
    }

    public void nightlyMaintenance() {
        nightlyMaintenance(false);
    }

    /**
     * @param force If {@code true} ignore the
     *              {@link ConfigurationEntry#DEFAULT_ARCHIVE_CLEANUP_DAYS} else
     *              take that setting into account.
     */
    public void nightlyMaintenance(boolean force) {
        boolean cleanupArchive = true;
        int period = ConfigurationEntry.DEFAULT_ARCHIVE_CLEANUP_DAYS.getValueInt(getController());
        if (!force && (period == Integer.MAX_VALUE || period <= 0)) {
            cleanupArchive = false;
        }
        try {
            fireCleanupStarted();
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.DATE, -period);
            Date cleanupDate = cal.getTime();
            Collection<Folder> folders = getFolders(true);
            logInfo("Nightly maintenance started for " + folders.size() + " folders");
            long start = System.currentTimeMillis();
            for (Folder folder : folders) {
                folder.nightlyArchiveMaintenance(cleanupArchive ? cleanupDate : null);
                getController().getTransferManager().cleanIncompletedDownloadFiles(folder);
            }
            long took = System.currentTimeMillis() - start;
            logInfo("Nightly maintenance done for " + folders.size() + " folders in " + (took / 1000) + "s");
        } finally {
            fireCleanupFinished();
        }
    }

    /**
     * Do we already have a folder that has this file as its base?
     *
     * @param
     */
    public boolean doesFolderAlreadyExist(Path path) {
        if (!Files.isDirectory(path)) {
            return false;
        }
        for (Folder folder : folders.values()) {
            if (path.equals(folder.getBaseDirectoryInfo().getDiskFile(this))) {
                return true;
            }
        }
        return false;
    }

    public boolean areAllFoldersInSync() {
        for (Folder folder : folders.values()) {
            if (Double.compare(folder.getStatistic()
                    .getHarmonizedSyncPercentage(), 100.0d) < 0) {
                return false;
            }
        }
        return true;
    }

    private class CheckSyncTask implements Runnable {
        private boolean recalculateStatisticZeroFilesDone = false;

        public void run() {
            boolean syncMemberShips = false;
            for (Folder folder : getController().getFolderRepository().getFolders()) {

                // PFS-1800: Start
                if (!recalculateStatisticZeroFilesDone
                        && folder.getStatistic().getTotalFilesCount() == 0) {
                    folder.getStatistic().scheduleCalculate();
                }
                // PFS-1800: End
                folder.checkSync();

                if (folder.getStatistic().getHarmonizedSyncPercentage() == 100.0d) {
                    continue;
                }
                if (getController().getOSClient().isConnected()
                        && !getController().getOSClient().joinedByCloud(folder)) {
                    if (isFine()) {
                        logFine("Re-sync memberships with server: "
                                + getController().getOSClient().getServerString()
                                + " / " + folder);
                    }
                    syncMemberShips = true;
                }
                if (folder.getCompletelyConnectedMembersCount() == 0) {
                    continue;
                }
                if (folder.getKnownItemCount() == 0) {
                    continue;
                }
                if (!folder.hasReadPermission(getController().getMySelf())) {
                    continue;
                }

                // PFS-1144: Fallback: Re-schedule calculations
                folder.getStatistic().scheduleCalculate();

                // Rationale: We might have not received file list from a server
                // PFC-2368
                for (Member member : folder.getConnectedMembers()) {
                    if (!member.isCompletelyConnected()) {
                        // Skin if not fully connected
                        continue;
                    }
                    Date lastConnectTime = member.getLastConnectTime();
                    if (lastConnectTime == null) {
                        continue;
                    }
                    long connectAgo = System.currentTimeMillis()
                            - lastConnectTime.getTime();
                    if (!member.hasCompleteFileListFor(folder.getInfo())
                            && connectAgo < 1000L * 60) {
                        // Might still be transferring those filelists within
                        // the first minute.
                        continue;
                    }
                    int nMemberItems = folder.getDAO().count(member.getId(),
                            true, false);
                    if (nMemberItems > 0) {
                        continue;
                    }
                    if (member.getPeer() instanceof D2DSocketConnectionHandler) {
                        // D2D does not exchange full file lists from the beginning, but only on request
                        continue;
                    }
                    // OK: Handle it. There is a connected member on an unsyced
                    // folder, which has send ZERO files.
                    if (isFine()) {
                        logFine("Re-requesting file list for "
                                + folder.getName() + " from " + member.getNick());
                    }
                    member.sendMessageAsynchron(new FileListRequest(folder
                            .getInfo()));
                }
            }
            recalculateStatisticZeroFilesDone = true;
            if (syncMemberShips) {
                for (Member node : getController().getNodeManager()
                        .getNodesAsCollection()) {
                    if (node.isServer() && node.isCompletelyConnected()) {
                        node.synchronizeFolderMemberships();
                    }
                }
            }
        }
    }

    private class AllFolderMembershipSynchronizer implements Runnable {
        private AtomicBoolean canceled = new AtomicBoolean(false);

        public void run() {
            ProfilingEntry pe = Profiling.start(getClass(), "synchronizeAllFolderMemberships");
            try {
                if (canceled.get()) {
                    logFine("Not synchronizing Foldermemberships, "
                            + "operation already canceled yet");
                    return;
                }

                if (isFiner()) {
                    logFiner("All Nodes: Synchronize Foldermemberships");
                }
                Collection<Member> connectedNodes = getController()
                        .getNodeManager().getConnectedNodes();
                for (Member node : connectedNodes) {
                    node.synchronizeFolderMemberships(canceled, false);
                    if (canceled.get()) {
                        logFiner("Foldermemberships synchroniziation cancelled");
                        return;
                    }
                }

            } finally {
                Profiling.end(pe);
                // Termination, remove synchronizer
                synchronized (folderMembershipSynchronizerLock) {
                    // Got already new syner started in the meanwhile? if yes,
                    // don't set to null
                    if (folderMembershipSynchronizer == this) {
                        folderMembershipSynchronizer = null;
                    }
                }
            }
        }
    }

    /**
     * Set the {@link Folder} {@code folder} to be disconnected from storage.
     * That is remove it locally from the {@link FolderRepository}.<br />
     * <br />
     * This method is synchronized with {@link FolderRepository#scanBasedir()}.
     *
     * @param folder The {@link Folder} to be reomved from the
     *               {@link FolderRepository}.
     * @return {@code True} if the folder was removed locally, {@code false}
     * otherwise.
     */
    boolean handleDeviceDisconnected(final Folder folder) {
        Reject.ifNull(folder, "Folder");

        if (folder.getInfo().isMetaFolder()) {
            return false;
        }

        if (!ConfigurationEntry.FOLDER_REMOVE_IN_BASEDIR_WHEN_DISAPPEARED
                .getValueBoolean(getController())) {
            return false;
        }

        Path bd = getFoldersBasedir().toAbsolutePath();
        boolean inBaseDir = false;
        if (bd != null) {
            inBaseDir = folder.getPhysicalDir().toAbsolutePath().startsWith(bd);
        }

        if (!inBaseDir) {
            return false;
        }

        // Schedule for removal
        getController().schedule(() -> {

            if (hasJoinedFolder(folder.getInfo())) {

                // Handle possible renames
                scanBasedir();
                Folder currentFolder = getFolder(folder.getInfo());
                if (currentFolder != null
                        && !currentFolder.checkIfDeviceDisconnected()) {
                    return;
                }

                logFine("Removing " + folder.toString());
                removeFolder(folder, false);
                scanBasedir();
            }
        }, 5000L);

        return true;
    }


    /**
     * Checks if there is enough space on the disk to store all folders of an account
     *
     * @param accountDetails The account details to check vs.
     * @return True if there is enough space on the disk to store all folders
     */
    public boolean sufficientDiskSpaceAvailable(AccountDetails accountDetails) {
        try {
            long dataSize = accountDetails.getSpaceUsed();
            long freeDiskSpace = Files.getFileStore(getFoldersBasedir()).getUsableSpace();
            return dataSize < freeDiskSpace;
        } catch (IOException e) {
            logSevere("Cannot get file store: " + e);
            return true;
        }
    }


    /** Signals a folder's search index to stop working, if it has one. Never waits. */
    private static void requestIndexStop(Folder folder) {
        LuceneIndexManager index = folder.getSearchIndexManager();
        if (index != null) {
            index.requestStop();
        }
    }

    /**
     * Stops and closes every search index, before the folders are closed one by one
     * <p>
     * Telling them to stop comes first, all of them, without waiting for any. A single index
     * shutdown waits up to a second for its worker, and a server holds thousands of folders - done
     * strictly in sequence that outlived the patience of the stop script, which killed the process
     * mid-shutdown four times in one night. Signalled up front, the workers drain side by side and
     * each wait below finds its worker already gone.
     * <p>
     * The closing then runs side by side as well. Closing one index is a commit and a file handle,
     * a few milliseconds, and that is fine until a migration leaves thousands of interrupted
     * subfolders behind, each of them a folder with an index of its own. the test system carries 7 425 of
     * them, and closing them in sequence took 63 of the 70 seconds its shutdown lasted. Nothing
     * here waits on anything else, so the only reason it was slow is that it was serial.
     * <p>
     * Nothing is discarded: the folders stay, so their indexes are committed and closed properly
     * underneath - all but the ones whose queue did not drain, which the next start rebuilds from
     * scratch anyway. {@link Folder#shutdown()} still asks its index to shut down afterwards; that
     * second call returns at the {@code shutdownStarted} gate without doing anything, so the order
     * of the rest of the shutdown is untouched. Meta folders are signalled but not closed here -
     * Folder.shutdown skips their index as well.
     */
    private void shutdownIndexes() {
        for (Folder metaFolder : metaFolders.values()) {
            requestIndexStop(metaFolder);
        }

        for (Folder folder : folders.values()) {
            requestIndexStop(folder);
        }

        List<Folder> indexed = new ArrayList<>(folders.size());

        for (Folder folder : folders.values()) {
            if (folder.getSearchIndexManager() != null && !folder.getInfo().isMetaFolder()) {
                indexed.add(folder);
            }
        }

        if (indexed.size() < 2) {
            return;
        }

        int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);

        ExecutorService executor = Executors.newFixedThreadPool(
                threads,
                r -> {
                    Thread t = new Thread(r, "Index-shutdown");
                    t.setDaemon(true);
                    return t;
                }
        );

        long started = System.currentTimeMillis();

        try {
            List<Future<?>> tasks = new ArrayList<>(indexed.size());

            for (Folder folder : indexed) {
                tasks.add(
                        executor.submit(() -> {
                            try {
                                LuceneIndexManager index = folder.getSearchIndexManager();

                                if (index != null) {
                                    index.shutdown();
                                }
                            } catch (Exception ex) {
                                logWarning("Problem closing the search index of "
                                        + folder.getInfo(), ex);
                            }
                        })
                );
            }

            // Explicit barrier: no folder is closed while its index is still being written.
            for (Future<?> f : tasks) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    logWarning("Search index shutdown failed", e);
                }
            }
        } finally {
            executor.shutdown();
        }

        logInfo("Closed " + indexed.size() + " search index(es) in "
                + (System.currentTimeMillis() - started) + " ms");
    }
}
