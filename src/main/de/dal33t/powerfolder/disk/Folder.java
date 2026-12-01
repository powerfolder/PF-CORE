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
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.d2d.D2DSocketConnectionHandler;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.disk.dao.FileInfoDAO;
import de.dal33t.powerfolder.disk.dao.FileInfoDAOHashMapImpl;
import de.dal33t.powerfolder.disk.dao.SubFolderFileInfoDAOProxy;
import de.dal33t.powerfolder.disk.problem.*;
import de.dal33t.powerfolder.disk.problem.Problem;
import de.dal33t.powerfolder.event.*;
import de.dal33t.powerfolder.event.api.DeletedFile;
import de.dal33t.powerfolder.light.*;
import de.dal33t.powerfolder.message.*;
import de.dal33t.powerfolder.search.LuceneIndexManager;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.transfer.MetaFolderDataHandler;
import de.dal33t.powerfolder.transfer.TransferPriorities;
import de.dal33t.powerfolder.transfer.TransferPriorities.TransferPriority;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.compare.FileInfoComparator;
import de.dal33t.powerfolder.util.compare.ReverseComparator;
import de.dal33t.powerfolder.util.logging.LoggingManager;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.os.Win32.WinUtils;
import de.dal33t.powerfolder.util.pattern.DefaultExcludes;

import java.io.*;
import java.nio.file.*;
import java.nio.file.DirectoryStream.Filter;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.logging.Level;
import java.util.stream.Stream;

import static de.dal33t.powerfolder.disk.FolderSettings.PREFIX_V4;


/**
 * The main class representing a folder. Scans for new files automatically.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.114 $
 */
public class Folder extends PFComponent {

    private static final String LAST_SYNC_INFO_FILENAME = "Last_sync";
    public static final String METAFOLDER_MEMBERS = "Members";
    public static final String METAFOLDER_LOCKS_DIR = "locks";
    public static final String FOLDER_STATISTIC = "FolderStatistic";

    private static final int FIVE_MINUTES = 60 * 5;
    //private static final int THIRTY_SECONDS = 30;

    /** The base location of the folder. */
    private Path localBase;
    /** INT-1844: {@link #localBase} normalized once for the containment check in {@link #getDiskFile(FileInfo)}. */
    private Path normalizedLocalBase;

    /**
     * #2056: The directory to commit/mirror the whole folder to when in reaches
     * 100% sync.
     */
    private Path commitDir;

    /**
     * TRAC #1422: The DAO to store the FileInfos in.
     */
    private FileInfoDAO dao;

    /**
     * Date of the last directory scan
     */
    private Date lastScan;

    /**
     * Date of the folder last went to 100% synchronized with another member(s).
     */
    private Date lastSyncDate;

    /**
     * The result state of the last scan
     */
    private ScanResult.ResultState lastScanResultState;

    /**
     * The last time the db was cleaned up.
     */
    private Date lastDBMaintenance;

    /**
     * Access lock to the DB/DAO.
     */
    private final Object dbAccessLock = new Object();

    /** files that should(not) be downloaded in auto download */
    private final DiskItemFilter diskItemFilter;

    /**
     * Stores the priorities for downloading of the files in this folder.
     */
    private final TransferPriorities transferPriorities;

    /**
     * TODO THIS IS A HACK. Make it finer. Lock for scan / accessing the actual
     * files
     */
    private final Object scanLock = new Object();

    /** PFC-3661: Directories kept instead of a newer file at their path (relative names), reported once. */
    private final Set<String> directoriesKept = ConcurrentHashMap.newKeySet();

    /**
     * PFC-3663: files whose download broke, and none completed since. FileInfo equality: the name, also ignoring the
     * case where the file system does.
     */
    private final Set<FileInfo> brokenDownloads = ConcurrentHashMap.newKeySet();

    /** All members of this folder. Key == Value. Use Map for concurrency. */
    private final Map<Member, Member> members;

    /**
     * the folder info, contains important information about
     * id/hash/name/filescount
     */
    private FolderInfo currentInfo;

    /**
     * Folders sync profile Always access using getSyncProfile (#76 - preview
     * mode)
     */
    private SyncProfile syncProfile;

    /**
     * The entry id in config file. Usually MD5(random ID, folderID or a
     * meaningful unique name, e.g. Desktop).
     */
    private String configEntryId;

    /**
     * Flag indicating that folder has a set of own know files will be true
     * after first scan ever
     */
    private volatile boolean isDAOpopulated;

    /** Flag indicating */
    private volatile boolean shutdown;

    /**
     * PFC-3536: set while this subfolder is being unshared, from before the restore of its
     * inheritance until it is gone. Everything written about it in between is deleted moments later
     * with it, and one of those writes cost the deletion of OTHER subfolders: the restore has the
     * settings stored, storing them stores the FolderInfo, and for a row this session had already
     * deleted that store becomes an INSERT which collides with the row at commit
     * ("duplicate key value violates unique constraint folderinfo_pkey"). One collision marks the
     * whole transaction rollback-only (PFS-5828), so 26 of 110 dissolved shares kept their database
     * rows and came back at the next mount.
     */
    private volatile boolean beingUnshared;

    /**
     * Indicates, that the scan of the local filesystem was forced
     */
    private boolean scanForced;

    /**
     * Flag indicating that the setting (e.g. folder db) have changed but not
     * been persisted.
     */
    private volatile boolean dirty;

    /**
     * The FileInfos that have problems inlcuding the desciptions of the
     * problems. DISABLED
     */
    // private Map<FileInfo, List<FilenameProblem>> problemFiles;
    /** The statistic for this folder */
    private final FolderStatistic statistic;

    private volatile FileArchiver archiver;

    /**
     * TRAC #711: Automatic change detection by watching the filesystem.
     */
    private FolderWatcher watcher;

    private final FolderListener folderListenerSupport;
    private final FolderMembershipListener folderMembershipListenerSupport;

    /**
     * True if the base dir is inaccessible.
     */
    private boolean deviceDisconnected;

    /**
     * #1538: Script that gets executed after a download has been completed
     * successfully.
     */
    private String downloadScript;

    private final ProblemListener problemListenerSupport;

    private final List<Problem> problems;

    /** True if patterns should be synchronized with others */
    private boolean syncPatterns;

    /**
     * The number of seconds the folder is allowed to be out of sync. If it is
     * longer out of sync it produces an {@link UnsynchronizedFolderProblem}.
     */
    private int syncWarnSeconds;
    private Persister persister;
    private ScheduledFuture<?> persisterFuture;

    /**
     * PF-1930
     */
    private LuceneIndexManager searchIndexManager;

    /**
     * Constructor for folder.
     *
     * @param controller
     * @param fInfo
     * @param folderSettings
     */
    Folder(Controller controller, FolderInfo fInfo,
        FolderSettings folderSettings)
    {
        super(controller);

        Reject.ifNull(folderSettings.getSyncProfile(), "Sync profile is null");

        if (fInfo.isLookupInstance()) {
            currentInfo = FolderInfoFactory.unmarshallExistingFolder(fInfo.id, fInfo.getName(), 0, fInfo.getParent()).intern();
        } else {
            currentInfo = fInfo.intern(true);
        }

        // Create listener support
        folderListenerSupport = ListenerSupportFactory
            .createListenerSupport(FolderListener.class);
        folderMembershipListenerSupport = ListenerSupportFactory
            .createListenerSupport(FolderMembershipListener.class);
        problemListenerSupport = ListenerSupportFactory
            .createListenerSupport(ProblemListener.class);

        // Not until first scan or db load
        isDAOpopulated = false;
        dirty = false;
        problems = new CopyOnWriteArrayList<>();

        Path localBaseDir = folderSettings.getLocalBaseDir();
        // PFS-1994: Start: Encrypted storage.
        boolean isEncrypted = EncryptedFileSystemUtils.isCryptoInstance(localBaseDir)
                || EncryptedFileSystemUtils.endsWithEncryptionSuffix(localBaseDir);

        if (localBaseDir.isAbsolute()) {
            // PFS-2695: Fallback if storage location isn't available:
            if (Files.notExists(localBaseDir) && isEncrypted) {
                logWarning("%s: Could not find base directory %s. Auto creating it", fInfo, localBaseDir.toString());
                try {
                    Files.createDirectories(localBaseDir);
                } catch (IOException ioe) {
                    // Ignore.
                }
            }

            if (isEncrypted && !fInfo.isMetaFolder()) {
                try {
                    boolean createNewEncryptedContainer =
                        EncryptedFileSystemUtils.isInitializationRequired(localBaseDir);

                    if (createNewEncryptedContainer) {
                        logFine("Masterkey file or encrypted files missing/not complete for encrypted folder at " +
                            "storage location " + localBaseDir + ". Decryption not possible! " +
                            "Auto creating new encrypted container!");
                        try {
                            EncryptedFileSystemUtils.getCryptoPath(localBaseDir)
                                .getFileSystem().close();
                        } catch (FileSystemNotFoundException fsne) {
                            // There was no crypto container -> ignore
                        }
                    }

                    localBase = EncryptedFileSystemUtils.getEncryptedFileSystem(getController(), localBaseDir);
                } catch (IOException | RuntimeException e) {
                    throw new IllegalStateException("Could not initialize CryptoFileSystem for folder " + fInfo.getName(), e);
                }
            } else {
                localBase = localBaseDir;
            }
            // PFS-1994: End: Encrypted storage.

        } else {
            localBase = getController().getFolderRepository()
                .getFoldersBasedir()
                .resolve(localBaseDir);

            logFine("Original path: " + localBaseDir
                + ". Chosen relative path: " + localBase);
        }
        normalizedLocalBase = localBase.normalize();

        if (Files.notExists(localBase) && isEncrypted) {
            logWarning("Could NOT find storage location for folder %s with " +
                "localbase %s. Auto creating storage location!", fInfo.getName(), localBase.toString());
            try {
                 Files.createDirectories(localBase);
            } catch (IOException ioe) {
                // Ignore.
            }
        }

        Reject.ifTrue(localBase.equals(getController().getFolderRepository()
            .getFoldersBasedir()),
            "Folder cannot be located at base directory for all folders");

        // PFS-2319 / PFS-2227
        if (!EncryptedFileSystemUtils.isCryptoInstance(localBase) && localBase.getFileName() != null) {
            String filename = localBase.getFileName().toString();
            if (filename.equals(Constants.FOLDER_ENCRYPTED_CONTAINER_ROOT_DIR.substring(1)) ||
                    localBase.toString().equals(Constants.FOLDER_ENCRYPTED_CONTAINER_ROOT_DIR)) {
                logSevere("Could not initialize CryptoFileSystem for folder " + fInfo.getName() +
                        " with physical localBase " + localBaseDir);
                throw new IllegalStateException("localBase of encrypted folder " + fInfo.getName() + " invalid!");
            }
        }

        if (folderSettings.getCommitDir() != null) {
            if (folderSettings.getCommitDir().isAbsolute()) {
                commitDir = folderSettings.getCommitDir();
            } else {
                commitDir = getController().getFolderRepository()
                    .getFoldersBasedir()
                    .resolve(folderSettings.getCommitDir());
            }
        }
        syncProfile = folderSettings.getSyncProfile();
        downloadScript = folderSettings.getDownloadScript();
        syncPatterns = folderSettings.isSyncPatterns();
        syncWarnSeconds = folderSettings.getSyncWarnSeconds();
        configEntryId = folderSettings.getConfigEntryId();

        // Check base dir
        try {
            checkBaseDir(false);
            logFine("Opened " + toString() + " at '"
                + localBase.toAbsolutePath() + '\'');
        } catch (FolderException e) {
            if (currentInfo.isMetaFolder()) {
                logFine(toString() + ": Unable to access base directory "
                        + localBase.toAbsolutePath() + ": " + e);
            } else {
                logWarning(toString() + ": Unable to access base directory "
                    + localBase.toAbsolutePath() + ": " + e);
            }
            deviceDisconnected = true;
        }

        Filter<Path> allExceptSystemDirFilter = pathname -> !isSystemSubDir(pathname);

        if (!deviceDisconnected
            && PathUtils.isEmptyDir(localBase, allExceptSystemDirFilter))
        {
            // Empty folder... no scan required for database
            isDAOpopulated = true;
        }

        transferPriorities = new TransferPriorities();

        diskItemFilter = new DiskItemFilter();

        checkTopAndSubfolderRelation();
        initFileInfoDAO();
        checkIfDeviceDisconnected();

        members = new ConcurrentHashMap<>();

        // Load folder database, ignore patterns and other metadata stuff.
        loadMetadata();

        // PFS-457: Start
        List<String> oldPatterns = diskItemFilter.getPatterns();
        if (StringUtils.isNotBlank(folderSettings.getExcludes())) {
            String separator = folderSettings.getExcludes().contains(",")
                ? ","
                : ";";
            String[] excludes = folderSettings.getExcludes().split(separator);
            for (String pattern : excludes) {
                if (StringUtils.isNotBlank(pattern)) {
                    // Don't use Folder#addPattern(String). We don't want to
                    // persist yet.
                    diskItemFilter.addPattern(pattern);
                }
            }
        }
        // PFS-457: End

        // put myself in membership
        members.put(controller.getMySelf(), controller.getMySelf());

        // Stats
        statistic = new FolderStatistic(this);

        // Check desktop ini in Windows environments
        if (!currentInfo.isMetaFolder()) {
            PathUtils.maintainDesktopIni(getController(), localBase);
        }

        // Force the next time scan.
        recommendScanOnNextMaintenance();

        if (isFine()) {
            if (isDAOpopulated) {
                logFiner("Has own database (" + getName() + ")? "
                    + isDAOpopulated);
            } else {
                logFine("Has own database (" + getName() + ")? "
                    + isDAOpopulated);
            }
        }
        if (isDAOpopulated) {
            // Write filelist
            writeFilelist(getMySelf());
        }

        persister = new Persister();
        persisterFuture = getController().scheduleAndRepeat(
            persister,
            1000L,
            1000L * ConfigurationEntry.FOLDER_DB_PERSIST_TIME
                .getValueInt(getController()));

        initFileArchiver(folderSettings.getVersions());

        watcher = new FolderWatcher(this);
        
        // PFS-457: Make sure the new patterns are broadcasted
        List<String> newPatterns = diskItemFilter.getPatterns();
        if (!newPatterns.equals(oldPatterns)) {
            triggerPersist();
        }

        // PFS-2227:
        Path file = getSystemSubDir().resolve(Folder.FOLDER_STATISTIC);
        if (Files.notExists(file)) {
            statistic.calculate0();
        }

        // Write meta-data
        updateInfo(currentInfo);

        initSearchIndex();
    }

    private void initSearchIndex() {
        if (!ConfigurationEntry.SEARCH_INDEX_ENABLED.getValueBoolean(getController())) {
            return;
        }
        if (currentInfo.isMetaFolder()) {
            return;
        }
        /* PFC-3632: a subfolder that inherits its permissions has no rows of its own - its DAO is a
         * proxy on the top folder - so the top folder's index already covers everything below it. An
         * index of its own would index every file a second time and answer a search twice. It searches
         * the top folder's index instead (searchFiles). Only an interrupted subfolder, which owns its
         * database, owns an index. */
        if (isSubFolder() && currentInfo.inheritsPermissions()) {
            return;
        }
        try {
            searchIndexManager = new LuceneIndexManager(getController(), this);
            boolean rebuild = searchIndexManager.rebuildIndexIfRequired();
            if (!rebuild) {
                // A rebuild opens the index on its own; everything else warms it up for the first search.
                searchIndexManager.warmUp();
            }
            if (isFine()) {
                // PFS-5778: the index is opened on first use, so there is no entry count to report here.
                logFine(this + ": Lucene search index " + (rebuild ? "rebuilding" : "registered"));
            }
        } catch (Throwable t) {
            logWarning(this + ": Unable to initialize Lucene index manager: " + t, t);
        }
    }

    /** PFS-5976: closes the search index, its files stay - {@link #initSearchIndex} opens it again. */
    private void closeSearchIndex() {
        LuceneIndexManager index = searchIndexManager;
        searchIndexManager = null;
        if (index != null) {
            index.shutdown();
        }
    }

    public LuceneIndexManager getSearchIndexManager() {
        return searchIndexManager;
    }

    /**
     * @return true while the search index of this folder is being rebuilt in full. A folder in that
     *         state should not be unmounted: the rebuild would be thrown away AND its meta file
     *         deleted, so the next mount starts the whole thing over.
     */
    public boolean isIndexRebuilding() {
        LuceneIndexManager index = searchIndexManager;
        return index != null && index.isRebuilding();
    }

    /**
     * Searches for files matching the given criteria. Uses the Lucene
     * search index if available; otherwise falls back to the DAO.
     *
     * @param criteria the search criteria
     * @return matching FileInfo objects
     */
    public List<FileInfo> searchFiles(FileInfoCriteria criteria) {
        List<FileInfo> files;
        /* PFC-3632: an inheriting subfolder has no index of its own (initSearchIndex) - the top folder's
         * index holds its rows. Asking that one, scoped to the subfolder's path, keeps the content search
         * working here; the DAO fallback below could only match names and metadata. */
        Folder indexOwner = this;
        LuceneIndexManager index = searchIndexManager;
        if (index == null && isSubFolder() && currentInfo.inheritsPermissions()) {
            Folder topFolder = getTopFolder();
            if (topFolder != null) {
                indexOwner = topFolder;
                index = topFolder.searchIndexManager;
            }
        }
        if (index != null && criteria.hasSearchCriteria() && !index.isRebuilding() && index.isSearchable()) {
            List<FileInfo> indexed = indexOwner == this
                ? index.searchFiles(criteria) : searchIndexOfTopFolder(index, criteria);
            // PFS-5652: the DAO fallback is an O(files) linear scan. Only run it to catch files the index
            // has not processed yet; when nothing is pending the Lucene result is complete for name/metadata
            // search and the scan can be skipped.
            if (index.getPendingCount() == 0) {
                files = new ArrayList<>(indexed);
            } else {
                // Lucene results first (ranked), then DAO results for any files the index missed.
                LinkedHashSet<FileInfo> merged = new LinkedHashSet<>(indexed);
                merged.addAll(getDAO().findFilesFast(criteria));
                files = new ArrayList<>(merged);
            }
        } else {
            files = new ArrayList<>(getDAO().findFilesFast(criteria));
        }
        filterExcludedFromSync(files);
        return files;
    }

    private void filterExcludedFromSync(List<FileInfo> files) {
        files.removeIf(diskItemFilter::isExcluded);
    }

    /**
     * PFC-3632: Searches the top folder's index for the rows of this inheriting subfolder. The criteria
     * are mapped into top-folder coordinates the way {@code SubFolderFileInfoDAOProxy} does it for the
     * DAO, and the hits are mapped back, so the caller sees them as rows of this subfolder.
     */
    private List<FileInfo> searchIndexOfTopFolder(LuceneIndexManager topIndex, FileInfoCriteria criteria) {
        String subFolderPath = currentInfo.getLocation().getRelativeName();
        /* PFS-5851: asked of the top folder's index, the question is about this subfolder's path -
         * on a copy. It used to bend the caller's criteria and put the path back afterwards, and the
         * folders of one search run side by side: two inheriting subfolders would then set and
         * restore the path of the same object, each seeing the other's. */
        FileInfoCriteria inTopFolder = new FileInfoCriteria(criteria);
        inTopFolder.mapToSubFolderPath(subFolderPath);
        List<FileInfo> hits = topIndex.searchFiles(inTopFolder);
        List<FileInfo> mapped = new ArrayList<>(hits.size());
        for (FileInfo hit : hits) {
            if (!hit.isInSubFolder(subFolderPath)) {
                continue;
            }
            FileInfo subHit = FileInfoFactory.mapToSubFolder(hit, currentInfo);
            if (subHit != null) {
                mapped.add(subHit);
            }
        }
        return mapped;
    }

    /**
     * PFC-3632: Drops this folder's own search index - the manager and the directory. Used when a
     * subfolder restores its inheritance: the top folder's index owns its rows again.
     */
    private void dropSearchIndex() {
        LuceneIndexManager index = searchIndexManager;
        searchIndexManager = null;
        if (index != null) {
            index.shutdown(true);
        }
        Path indexDir = getSystemSubDir().resolve("index");
        if (Files.exists(indexDir)) {
            try {
                PathUtils.recursiveDeleteVisitor(indexDir);
            } catch (IOException e) {
                logWarning(this + ": Unable to delete the search index directory " + indexDir + ". " + e);
            }
        }
    }

    public void addProblemListener(ProblemListener l) {
        Reject.ifNull(l, "Listener is null");
        ListenerSupportFactory.addListener(problemListenerSupport, l);
    }

    public void removeProblemListener(ProblemListener l) {
        Reject.ifNull(l, "Listener is null");
        ListenerSupportFactory.removeListener(problemListenerSupport, l);
    }

    /**
     * Add a problem to the list of problems.
     *
     * @param problem
     */
    public void addProblem(Problem problem) {
        if (problems.contains(problem)) {
            return;
        }
        problems.add(problem);
        problemListenerSupport.problemAdded(problem);
        // FIXME: HACK (tm)
        if (!getController().isShuttingDown()) {
            getController().setPaused(getController().isPaused());
        }
        if (isWarning() && !currentInfo.isMetaFolder()) {
            logWarning(this + ": Added " + problem);
        }
    }

    /**
     * PFS-5687: Notifies the problem listeners without storing the problem in the folder's problem list,
     * so it does not show up as visible folder problem.
     *
     * @param problem the problem to notify the listeners about
     */
    public void notifyProblemListenersSilently(Problem problem) {
        problemListenerSupport.problemAdded(problem);
    }

    /**
     * Remove a problem from the list of known problems.
     *
     * @param problem
     */
    public void removeProblem(Problem problem) {
        boolean removed = problems.remove(problem);
        if (removed) {
            problemListenerSupport.problemRemoved(problem);
        } else if (isFine()) {
            logFine("Problem was not removed: " + problem);
        }
    }

    /**
     * Remove all problems from the list of known problems.
     *
     * @deprecated since 14.0
     */
    @Deprecated
    public void removeAllProblems() {
        List<Problem> list = new ArrayList<>(problems);
        problems.clear();
        for (Problem problem : list) {
            problemListenerSupport.problemRemoved(problem);
        }
    }

    /**
     * @return Count problems in folder?
     */
    public int countProblems() {
        return problems.size();
    }

    /**
     * @return unmodifyable list of problems.
     */
    public List<Problem> getProblems() {
        return Collections.unmodifiableList(problems);
    }

    public void setArchiveVersions(int versions) {
        int oldVersions = archiver.getVersionsPerFile();
        if (oldVersions == versions) {
            return;
        }
        archiver.setVersionsPerFile(versions);
        String syncProfKey = PREFIX_V4 + configEntryId
            + FolderSettings.VERSIONS;
        getController().getConfig().put(syncProfKey, String.valueOf(versions));
        getController().saveConfig();
        fireArchiveSettingsChanged();
    }

    /**
     * @return the FileArchiver used
     */
    public FileArchiver getFileArchiver() {
        return archiver;
    }

    /**
     * @return the watcher of this folder.
     */
    public FolderWatcher getFolderWatcher() {
        return watcher;
    }

    /**
     * Commits the scan results into the internal file database. Changes get
     * broadcasted to other members if necessary.
     *
     * @param scanResult
     *            the scanresult to commit.
     */
    private void commitScanResult(ScanResult scanResult)
    {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not commitScanResult: " + scanResult);
            return;
        }

        synchronized (scanLock) {
            synchronized (dbAccessLock) {
                // new files
                if (isFiner()) {
                    logFiner("Adding " + scanResult.getNewFiles().size()
                        + " to directory");
                }

                // New files
                store(getMySelf(), scanResult.newFiles);
                // deleted files
                store(getMySelf(), scanResult.deletedFiles);
                // restored files
                store(getMySelf(), scanResult.restoredFiles);
                // changed files
                store(getMySelf(), scanResult.changedFiles);
            }
        }

        if (isTopFolder() && !scanResult.getDeletedFiles().isEmpty()) {
            unshareDeletedSubFolders(scanResult.getDeletedFiles());
        }

        boolean wasDAOpopulated = isDAOpopulated;
        isDAOpopulated = true;

        if (isInfo() || isFine()) {
            String msg = this + ": Scanned " + scanResult.getTotalFilesCount() + " total, "
                + scanResult.getChangedFiles().size() + " changed, "
                + scanResult.getNewFiles().size() + " new, "
                + scanResult.getRestoredFiles().size() + " restored, "
                + scanResult.getDeletedFiles().size() + " removed, "
                + scanResult.getProblemFiles().size() + " problems";
            if (scanResult.isChangeDetected() && !currentInfo.isMetaFolder()) {
                logInfo(msg);
            } else {
                logFine(msg);
            }
        }

        if (searchIndexManager != null && !currentInfo.isMetaFolder()) { // PF-1930
            searchIndexManager.updateIndex(scanResult);
        }

        // Fire scan result
        fireScanResultCommited(scanResult);

        if (scanResult.isChangeDetected()) {
            // Check for identical files
            findSameFilesOnRemote();
            setDBDirty();
            // broadcast changes on folder
            broadcastFolderChanges(scanResult);

            // PFC-1962: Start
            if (!currentInfo.isMetaFolder()) {
                try {
                    Locking locking = getController().getFolderRepository()
                        .getLocking();
                    for (FileInfo fInfo : scanResult.newFiles) {
                        locking.handlePotentialLockfile(fInfo);
                    }
                    for (FileInfo fInfo : scanResult.deletedFiles) {
                        locking.handlePotentialLockfile(fInfo);
                    }
                    for (FileInfo fInfo : scanResult.restoredFiles) {
                        locking.handlePotentialLockfile(fInfo);
                    }
                    for (FileInfo fInfo : scanResult.changedFiles) {
                        locking.handlePotentialLockfile(fInfo);
                    }
                } catch (RuntimeException e) {
                    logWarning(
                        "Unable to automatically lock/unlock office files in: "
                            + this + ". " + e, e);
                }
            }
            // PFC-1962: End
        }

        if (isFiner()) {
            logFiner("commitScanResult DONE");
        }

        if (!wasDAOpopulated) {
            getController().getFolderRepository().getFileRequestor().triggerFileRequesting(currentInfo);
        }
    }

    public boolean hasOwnDatabase() {
        return isDAOpopulated;
    }

    public DiskItemFilter getDiskItemFilter() {
        return diskItemFilter;
    }

    /**
     * Convenience method to add a pattern if it does not exist.
     *
     * @param pattern
     */
    public void addPattern(String pattern) {
        diskItemFilter.addPattern(pattern);
        triggerPersist();
    }

    /**
     * Convenience method to remove a pattern.
     *
     * @param pattern
     */
    public void removePattern(String pattern) {
        diskItemFilter.removePattern(pattern);
        triggerPersist();
    }

    /**
     * Retrieves the transferpriorities for file in this folder.
     *
     * @return the associated TransferPriorities object
     */
    public TransferPriorities getTransferPriorities() {
        return transferPriorities;
    }

    public ScanResult.ResultState getLastScanResultState() {
        return lastScanResultState;
    }

    /**
     * Checks if the basedir is valid.<br/>
     * That is:<br />
     * <ul>
     * <li>Does the base directory exist</li>
     * <li>Is it a directory</li>
     * <li>(On OS X and Linux) Is the base directory a subdir of "/Volumes"</li>
     * <li>Is the base directory different from the folders base dir</li>
     * </ul>
     *
     * @param quiet
     *            If {@code true} is passed log a severe message, if the
     *            folder's base dir is not a directory.
     * @throws FolderException
     *             if base dir is not ok
     */
    private void checkBaseDir(boolean quiet) throws FolderException {
        // Basic checks
        if (Files.notExists(localBase)) {
            // TRAC #1249
            if ((OSUtil.isMacOS() || OSUtil.isLinux())
                    && localBase.toAbsolutePath().toString().toLowerCase()
                    .startsWith("/volumes")) {
                throw new FolderException(currentInfo,
                        "Unmounted volume not available at "
                                + localBase.toAbsolutePath());
            }
            // #2329
            throw new FolderException(currentInfo,
                    "Local base dir not available " + localBase.toAbsolutePath());
        } else if (!Files.isDirectory(localBase)) {
            if (!quiet) {
                logSevere("Not able to create folder " + getName()
                    + ", (sub) dir (" + localBase + ") is no dir");
            }
            throw new FolderException(currentInfo, Translation.get(
                "foldercreate.error.unable_to_open",
                localBase.toAbsolutePath().toString()));
        }

        // Complex checks
        FolderRepository repo = getController().getFolderRepository();
        if (repo.getFoldersBasedir().equals(localBase)) {
            throw new FolderException(currentInfo, Translation.get(
                "foldercreate.error.it_is_base_dir",
                localBase.toAbsolutePath().toString()));
        }
    }

    /**
     * Checks this folder's top-/subfolder relationship against its location on disk and reports a mismatch.
     *
     * <ul>
     *   <li>A subfolder found inside no mounted top folder is left unchanged - PFC-3649: its top folder may simply
     *       not be mounted yet.</li>
     *   <li>A folder found inside the tree of another top folder is left unchanged as well - PFC-3640: where a folder
     *       lies is decided by the server, and a version-bumped change made on a client travelled to it and detached
     *       the folder from its data there.</li>
     *   <li>The one exception, unchanged from before PFC-3640: on a server, a folder without its identity on disk
     *       (no {@code .PowerFolder/FolderInfo}) is corrected to a subfolder of the top folder it lies in - on a
     *       server the place of a subfolder is its location.</li>
     * </ul>
     *
     * <p>Safe to call repeatedly. Folders on disconnected devices are ignored.</p>
     */
    void checkTopAndSubfolderRelation() {
        if (isDeviceDisconnected() || currentInfo.isMetaFolder()) {
            return;
        }

        Folder foundTopFolder = null;
        Path path = getLocalBase().getParent();
        while (path != null) {
            Folder candidate = getController().getFolderRepository().findExistingFolder(path, false);
            foundTopFolder = candidate != null ? candidate : foundTopFolder;
            path = path.getParent();
        }

        if (foundTopFolder == null) {
            // PFC-3543, PFC-3649: never promote a subfolder - no mounted folder above is no proof of a relocation, its
            // top folder may just not be mounted yet. Losing the permission barrier of an interrupted one is SEVERE.
            if (isSubFolder() && !currentInfo.inheritsPermissions()) {
                logSevere(this + ": NOT promoting to topfolder - permission inheritance is interrupted."
                    + " No mounted folder found above " + getLocalBase() + ", hierarchy left unchanged");
            } else if (isSubFolder()) {
                logInfo(this + ": NOT promoting to topfolder - no mounted folder found above " + getLocalBase()
                    + ", hierarchy left unchanged");
            }
            return;
        }

        if (foundTopFolder.isSubFolder()) {
            logWarning(
                    foundTopFolder + ": Invalid folder hierarchy detected. "
                            + "Folder is marked as subfolder but no top folder exists in the filesystem path. "
                            + "Path: " + foundTopFolder.getLocalBase()
            );
            return;
        }

        // PFC-3649: own top folder not mounted - it is not another one's subfolder just because it lies in its tree
        if (getTopFolder() == null || getTopFolder().equals(foundTopFolder)) {
            return;
        }

        if (getMySelf().isServer() && FolderInfoFactory.readFrom(getLocalBase()) == null) {
            correctToSubFolderOf(foundTopFolder);
            return;
        }
        // PFC-3640: the server decides where a folder lies - two nested folders on disk are not restructured here
        logWarning(this + ": Lies inside the tree of " + foundTopFolder + " at " + getLocalBase()
            + ", hierarchy left unchanged");
    }

    /** The correction as it was before PFC-3640 - kept for a server folder without its identity on disk only. */
    private void correctToSubFolderOf(Folder foundTopFolder) {
        logWarning(this + ": Correcting to subfolder of top " + foundTopFolder);

        FolderInfo folderInfo = getInfo();
        Path folderBase = getLocalBase();
        Path topFolderBase = foundTopFolder.getLocalBase();

        // Safety: ensure folder is actually inside topfolder
        if (!folderBase.normalize().startsWith(topFolderBase.normalize())) {
            logWarning(this + ": Cannot correct parent. Folder path is not under topfolder base. "
                    + "folder=" + folderBase + ", top=" + topFolderBase);
            return;
        }

        // Compute parent within topfolder:
        Path folderParent = folderBase.getParent(); // parent on filesystem
        Path relativeParent = (folderParent != null)
                ? topFolderBase.relativize(folderParent)
                : null;

        // Convert to relative name string (use forward slashes for API consistency)
        String relativeParentName = "";
        if (relativeParent != null) {
            relativeParentName = relativeParent.toString().replace('\\', '/');
        }

        // Resolve DirectoryInfo of the parent inside the topfolder structure
        DirectoryInfo parentDir = FileInfoFactory.lookupDirectory(
                foundTopFolder.getInfo(),
                relativeParentName
        );

        FolderInfo corrected = FolderInfoFactory.changeParent(folderInfo, parentDir);
        updateInfo(corrected);
    }

    /*
     * Local disk/folder management
     */

    /**
     * Scans a downloaded file, renames tempfile to real name moves possible
     * existing file to file archive.
     *
     * @param fInfo
     * @param tempFile
     * @return true if the download could be completed and the file got scanned.
     *         false if any problem happend.
     */
    public boolean scanDownloadFile(FileInfo fInfo, Path tempFile) {
        return scanDownloadFile(fInfo, tempFile, null);
    }

    /**
     * @param sourceAccount
     *            PFC-3661: the account of the member the file came from. It deletes a directory that the file
     *            replaces. May be null.
     * @see #scanDownloadFile(FileInfo, Path)
     */
    public boolean scanDownloadFile(FileInfo fInfo, Path tempFile, AccountInfo sourceAccount) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanDownloadFile: " + fInfo.toDetailString() + " from " + tempFile);
            return false;
        }
        UserPrincipal fileOwner = null;
        try {
            watcher.addIgnoreFile(fInfo);

            // PFS-981: Start
            if (Feature.NTFS_PRESERVE_FILE_OWNER.isEnabled())
            {
                Path diskFile = fInfo.getDiskFile(getController()
                    .getFolderRepository());
                if (diskFile != null) {
                    try {
                        fileOwner = Files.getOwner(diskFile);
                    } catch (IOException e) {
                        logFine("Unable to retrieve owner from file: "
                            + diskFile, e);
                    }
                }
            }
            // PFS-981: End

            boolean placed = scanDownloadFile0(fInfo, tempFile, sourceAccount);
            if (!placed) {
                // PFC-3663: marked while the watcher still ignores the file - no scan comes before the mark
                downloadBroken(fInfo);
            }
            return placed;
        } catch (SecurityException e) {
            // INT-1844: Name resolves outside of the folder. Drop the download.
            logWarning(e.getMessage() + ". Download not scanned");
            return false;
        } finally {

            // PFS-981: Start
            if (fileOwner != null) {
                Path diskFile = fInfo.getDiskFile(getController()
                    .getFolderRepository());
                if (diskFile != null) {
                    try {
                        Files.setOwner(diskFile, fileOwner);
                    } catch (IOException e) {
                        logFine("Unable to set owner of file: " + diskFile
                            + " to " + fileOwner, e);
                    }
                }
            }
            // PFS-981: End

            watcher.removeIgnoreFile(fInfo);
        }
    }

    /**
     * PFC-3661: Whether the path of this newer file is free for it, or holds a directory that may make room for it.
     * A directory may go only when nothing is lost or taken away without asking: no subfolder share at or below it,
     * and everything in it is known to this folder and not newer than the file. Otherwise the directory stays and the
     * file is not downloaded - instead of a download that never fits in and is requested again and again.
     */
    public boolean isReplaceableByFile(FileInfo fInfo) {
        Path path = fInfo.getDiskFile(getController().getFolderRepository());
        if (path == null || !Files.isDirectory(path)) {
            return true;
        }
        String reason = whyDirectoryStays(fInfo, path);
        if (reason == null) {
            directoriesKept.remove(fInfo.getRelativeName());
            return true;
        }
        if (directoriesKept.add(fInfo.getRelativeName())) {
            logWarning(fInfo.toDetailString() + ": Directory kept, not replaced by the newer file. " + reason);
        }
        return false;
    }

    /**
     * @return why the directory may not make room for the file, null if it may
     */
    private String whyDirectoryStays(FileInfo fInfo, Path directory) {
        Folder top = isSubFolder() && getTopFolder() != null ? getTopFolder() : this;
        DirectoryInfo dirInfo = FileInfoFactory.lookupDirectory(currentInfo, fInfo.getRelativeName());
        FileInfo dirInTop = top == this ? dirInfo : FileInfoFactory.mapToTopFolder(dirInfo);
        for (Map.Entry<DirectoryInfo, Folder> share : getController().getFolderRepository().getSubFolders(top)
            .entrySet())
        {
            if (share.getValue() != top && isAtOrBelow(share.getKey(), dirInTop)) {
                return "A subfolder is shared inside: " + share.getValue();
            }
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Iterator<Path> it = paths.iterator(); it.hasNext();) {
                Path path = it.next();
                if (path.equals(directory)) {
                    continue;
                }
                FileInfo known = getFile(FileInfoFactory.lookupInstance(this, path));
                if (known == null || known.isDeleted()) {
                    return "Not known to this folder: " + path;
                }
                if (known.getModifiedDate().after(fInfo.getModifiedDate())) {
                    return "Newer than the file: " + known.toDetailString();
                }
            }
        } catch (IOException | UncheckedIOException e) {
            return "Unable to read it: " + e;
        }
        return null;
    }

    /**
     * PFC-3661: The newer version of this path is a file, but here it is still a directory. The content of the
     * directory goes the way a deletion takes it (archived, deletion synced), then the empty directory is removed. Its
     * database entry is taken over by the downloaded file.
     *
     * @param deletingAccount
     *            the account of the member the file came from
     * @return true if the path is free for the file
     */
    private boolean replaceDirectoryByFile(FileInfo fInfo, Path directory, AccountInfo deletingAccount) {
        // Checked again: the directory may have changed while the file was downloaded
        if (!isReplaceableByFile(fInfo)) {
            return false;
        }
        DirectoryInfo dirInfo = FileInfoFactory.lookupDirectory(currentInfo, fInfo.getRelativeName());
        // No subfolder share inside (checked above), so nothing to dissolve
        removeFilesLocal(deletingAccount, filesIn(dirInfo), false);
        try {
            // The watcher ignores this path already (same name as fInfo, see scanDownloadFile)
            Files.delete(directory);
        } catch (IOException e) {
            logWarning(fInfo.toDetailString() + ": Directory not replaced by the newer file, content left: " + e);
            return false;
        }
        logFileOperation("DELETED", dirInfo, fInfo);
        return true;
    }

    /**
     * PFC-3663: whether the downloaded file has the size of the version it is for.
     */
    private boolean isCompleteDownload(FileInfo fInfo, Path tempFile) {
        long size;
        try {
            size = Files.size(tempFile);
        } catch (IOException e) {
            logWarning(fInfo.toDetailString() + ": Download not put in place, unable to read " + tempFile + ". " + e);
            return false;
        }
        if (size != fInfo.getSize()) {
            logWarning(fInfo.toDetailString() + ": Download not put in place, it has " + size + " of " + fInfo.getSize()
                + " bytes");
            return false;
        }
        return true;
    }

    /**
     * PFC-3663: a download of this file broke - until one completes, an emptied local file is no new version.
     */
    public void downloadBroken(FileInfo fInfo) {
        brokenDownloads.add(fInfo);
    }

    /**
     * PFC-3663: a file emptied while its download was broken is held back - synced, it would zero the content for all
     * members. The conflict is raised instead, the next completed download puts the content back. Content written
     * locally again, or the file deleted, ends the hold: that change is the user's.
     *
     * @param localFile the version known to this folder
     * @param diskFile  the file on disk
     * @return true if the scan must not sync the file
     */
    public boolean holdsEmptiedFile(FileInfo localFile, Path diskFile) {
        if (brokenDownloads.isEmpty() || !brokenDownloads.contains(localFile)) {
            return false;
        }
        long size;
        try {
            size = Files.exists(diskFile) ? Files.size(diskFile) : -1;
        } catch (IOException e) {
            return false;
        }
        if (size != 0 || localFile.isDeleted() || localFile.isDiretory() || localFile.getSize() <= 0) {
            releaseBrokenDownload(localFile);
            return false;
        }
        FileConflictProblem problem = new FileConflictProblem(localFile);
        if (!problems.contains(problem)) {
            logWarning(localFile.toDetailString() + ": Emptied while its download was broken, not synced");
            addProblem(problem);
        }
        return true;
    }

    private void releaseBrokenDownload(FileInfo fInfo) {
        if (brokenDownloads.remove(fInfo)) {
            removeProblem(new FileConflictProblem(fInfo));
        }
    }

    /**
     * PFC-3663: the new version did not get in place after the old one went to the archive - the old one comes back.
     * Left missing or half written, the next scan synced it to all members as a deletion or a new version.
     */
    private void putBackArchived(FileArchiver arch, FileInfo archived, Path targetFile) {
        if (arch == null || archived == null) {
            return;
        }
        try {
            if (arch.restore(archived, targetFile)) {
                // Its own date: in sync with the database again, no new version
                Files.setLastModifiedTime(targetFile, FileTime.fromMillis(archived.getModifiedDate().getTime()));
                logInfo(archived.toDetailString() + ": Put back from the archive, the download did not get in place");
            } else {
                logWarning(archived.toDetailString() + ": Not in the archive, the download did not get in place");
            }
        } catch (IOException e) {
            logWarning(archived.toDetailString() + ": Unable to put back from the archive. " + e);
        }
    }

    private boolean scanDownloadFile0(FileInfo fInfo, Path tempFile, AccountInfo sourceAccount) {
        // INT-1980: a download never lands in the system directory
        if (namesSystemSubDir(fInfo)) {
            SystemSubDirRefusals.refused(currentInfo, null, null, "download", List.of(fInfo));
            return false;
        }
        // FIXME What happens if the file was locally modified before the
        // download finished? There should be a check here if the current local
        // version differs from the version when the download began. In that
        // case a conflict has to be raised!

        // rename file
        Path targetFile = fInfo.getDiskFile(getController()
            .getFolderRepository());

        if (Files.notExists(targetFile.getParent())) {
            try {
                Files.createDirectories(targetFile.getParent());
            }
            catch (IOException ioe) {
                // Ignore.
            }
        }
        if (!Files.isDirectory(targetFile.getParent())) {
            boolean ok = false;
            // Hack to solve the rarely occurring 0 byte directory files

            try (DirectoryStream<Path> stream = Files.newDirectoryStream(targetFile)) {
                Iterator<Path> dirContent = stream.iterator();

                if (Files.isRegularFile(targetFile.getParent())
                    && !dirContent.hasNext())
                {
                    Files.delete(targetFile.getParent());
                    Files.createDirectories(targetFile.getParent());
                    ok = true;
                }
            } catch (IOException ioe) {
                ok = false;
            }

            if (!ok) {
                logWarning("Unable to scan downloaded file. Parent dir is not a directory: "
                    + targetFile + ". " + fInfo.toDetailString());
                return false;
            }
        }
        synchronized (scanLock) {
            // Prepare last modification date of tempfile.
            try {
                Files.setLastModifiedTime(tempFile,
                    FileTime.fromMillis(fInfo.getModifiedDate().getTime()));
            } catch (IOException ioe) {
                // PFS-1794: Happens (3173x): Tempfile/Download already
                // handled and moved by a different server.
                if (isWarning() && !fInfo.inSyncWithDisk(targetFile)) {
                    logWarning(
                        "Failed to set modified date on tempfile " + tempFile
                            + " to " + fInfo.getModifiedDate() + ": " + ioe);
                } else if (isFine()) {
                    logFine(
                        "Failed to set modified date on tempfile " + tempFile
                            + " to " + fInfo.getModifiedDate() + ": " + ioe);
                }
                return false;
            }
            // PFC-3663: only the complete download replaces the file - a short one (broken while matching and copying)
            // would turn into a new, emptied version on the next scan. The local file stays, the download is retried.
            if (!isCompleteDownload(fInfo, tempFile)) {
                return false;
            }
            if (Files.isDirectory(targetFile) && !replaceDirectoryByFile(fInfo, targetFile, sourceAccount)) {
                return false;
            }

            // PFC-3663: what went to the archive, to put it back when the new version does not get in place
            FileArchiver archivedTo = null;
            FileInfo archived = null;
            if (Files.exists(targetFile)) {
                // if file was a "newer file" the file already exists here
                // Using local var because of possible race condition!!
                FileArchiver arch = archiver;
                if (arch != null) {
                    try {
                        FileInfo oldLocalFileInfo = fInfo.getLocalFileInfo(getController().getFolderRepository());
                        if (oldLocalFileInfo != null) {
                            boolean conflict = false;
                            if (ConfigurationEntry.CONFLICT_DETECTION.getValueBoolean(getController())
                                && !currentInfo.isMetaFolder()) {
                                try {
                                    conflict = doSimpleConflictDetection(fInfo, oldLocalFileInfo, targetFile);
                                } catch (Exception e) {
                                    logSevere("Problem withe conflict detection. " + e);
                                }
                            }
                            // PFC-3663: without versions archive() only deletes the file - the move replaces it,
                            // and a failed move leaves it in place
                            if (arch.getVersionsPerFile() != 0) {
                                arch.archive(oldLocalFileInfo, targetFile, false);
                                archivedTo = arch;
                                archived = oldLocalFileInfo;
                            }
                            if (conflict) {
                                // PFS-5687: after archiving, so the mail can link the overwritten version
                                notifyProblemListenersSilently(new FileConflictProblem(fInfo));
                            }
                        }
                        logFileOperation("UPDATED", oldLocalFileInfo, fInfo);
                    } catch (IOException e) {
                        // Same behavior as below, on failure drop out
                        // TODO Maybe raise folder-problem....
                        // PFS-1794: Does happen 5x
                        if (isWarning() && !fInfo.inSyncWithDisk(targetFile)) {
                            logWarning("Unable to archive old file "
                                + targetFile + ". " + e);
                        } else if (isFine()) {
                            logFine("Unable to archive old file " + targetFile
                                + ". " + e);
                        }
                        return false;
                    }
                }
                // PFS-1794: Don't delete, let move/copy replace target file
                // try {
                // Files.deleteIfExists(targetFile);
                // } catch (IOException ioe) {
                // PFS-1794: DOES NOT HAPPEN
                // logWarning("Unable to scan downloaded file. Was not able to
                // move old file to file archive "
                // + targetFile.toAbsolutePath()
                // + ". "
                // + fInfo.toDetailString());
                // return false;
                // }
            } else {
                logFileOperation("ADDED", null, fInfo);
            }

            if (!ConfigurationEntry.FOLDER_COPY_AFTER_TRANSFER
                .getValueBoolean(getController())) {
                try {
                    // PFS-1794: Replace existing target file atomically.
                    // PFC-3663: atomic first - REPLACE_EXISTING deletes the target before moving on Windows, a failed
                    // move then left the local file missing
                    try {
                        Files.move(tempFile, targetFile, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                    }

                    // Start: PFS-2427: Setting POSIX file permissions after sync if the client runs on a WDNAS device.
                    if (ConfigurationEntry.WDNAS_CLIENT.getValueBoolean(getController())) {

                        //using PosixFilePermission to set file permissions 777
                        Set<PosixFilePermission> perms = new HashSet<>();
                        //add owners permission
                        perms.add(PosixFilePermission.OWNER_READ);
                        perms.add(PosixFilePermission.OWNER_WRITE);
                        perms.add(PosixFilePermission.OWNER_EXECUTE);
                        //add group permissions
                        perms.add(PosixFilePermission.GROUP_READ);
                        perms.add(PosixFilePermission.GROUP_WRITE);
                        perms.add(PosixFilePermission.GROUP_EXECUTE);
                        //add others permissions
                        perms.add(PosixFilePermission.OTHERS_READ);
                        perms.add(PosixFilePermission.OTHERS_WRITE);
                        perms.add(PosixFilePermission.OTHERS_EXECUTE);

                        Files.setPosixFilePermissions(targetFile.getParent(), perms);
                        Files.setPosixFilePermissions(targetFile, perms);

                        logInfo("Successfully set POSIX file permissions on file " + targetFile);
                    }
                    // End: PFS-2427
                } catch (IOException ioe) {
                    // PFS-1794: Does happen 530x
                    logWarning(fInfo + ": Was not able to move tempfile " + tempFile.toAbsolutePath() + " to "
                            + targetFile.toAbsolutePath() + ". " + fInfo.toDetailString() + ". " + ioe);
                    putBackArchived(archivedTo, archived, targetFile);
                    if (PathUtils.isFilenameTooLong(ioe)) {
                        logWarning(fInfo.toDetailString() + ": moving file to local list of ignored " +
                                "files to prevent further download attempts");
                        addPattern(fInfo.getRelativeName());
                        addProblem(new TooLongFilenameProblem(fInfo));
                    }
                    return false;
                }
            } else {
                try {
                    // PFS-1794: Replace existing target file atomically.
                    Files.copy(tempFile, targetFile,
                        StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    // PFS-1794: Does happen 525x
                    logWarning("Unable to store completed download "
                        + targetFile.toAbsolutePath() + ". " + e.getMessage()
                        + ". " + fInfo.toDetailString() + ". " + e);
                    logFiner(e);
                    putBackArchived(archivedTo, archived, targetFile);
                    return false;
                }

                // Set modified date of remote
                try {
                    Files.setLastModifiedTime(targetFile,
                        FileTime.fromMillis(fInfo.getModifiedDate().getTime()));
                } catch (IOException e) {
                    // PFS-1794: DOES NOT happen
                    logWarning("Failed to set modified date on targetfile "
                        + targetFile + " to " + fInfo.getModifiedDate() + ". "
                        + e);
                    return false;
                }

                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    // PFS-1794: DOES NOT happen
                    logWarning(
                        "Unable to remove temp file: " + tempFile + ". " + e);
                }
            }

            synchronized (dbAccessLock) {
                // Update internal database
                store(getMySelf(), correctFolderInfo(fInfo));
                fileChanged(fInfo);
            }
            // PFC-3663: the content is back - the file may change locally again, and its conflict is settled
            releaseBrokenDownload(fInfo);
        }
        return true;
    }

    /**
     * @return true if a conflict was detected. The caller notifies the problem listeners after archiving
     *         the overwritten version (PFS-5687).
     */
    private boolean doSimpleConflictDetection(FileInfo fInfo,
        FileInfo oldLocalFileInfo, Path oldFilePath)
    {
        boolean conflict = oldLocalFileInfo.getVersion() == fInfo.getVersion()
            && fInfo.isNewerThan(oldLocalFileInfo)
            && (oldLocalFileInfo.getVersion() + fInfo.getVersion() != 0);
        conflict |= oldLocalFileInfo.getVersion() <= fInfo.getVersion()
            && DateUtil.isNewerFileDateCrossPlattform(
                oldLocalFileInfo.getModifiedDate(), fInfo.getModifiedDate());

        // PFS-1329
        if (oldLocalFileInfo.getSize() == 0) {
            return false;
        }

        if (conflict) {
            // PFC-2666: Workaround
            if ("eml".equalsIgnoreCase(fInfo.getExtension())) {
                return false;
            }
            logWarning("Conflict detected on file " + fInfo.toDetailString()
                    + ". old: " + oldLocalFileInfo.toDetailString());

            String suffix = "_";
            suffix += oldLocalFileInfo.getVersion();
            suffix += "_";
            suffix += DateFormat.getDateTimeInstance().format(oldLocalFileInfo.getModifiedDate());
            suffix = suffix.replaceAll(" ", "_");
            String fn = fInfo.getFilenameOnly();
            int dot = fn.lastIndexOf('.');
            if (dot >= 0) {
                fn = fn.substring(0, dot) + suffix + fn.substring(dot);
            } else {
                fn += suffix;
            }
            Path conflictCopyPath = oldFilePath.getParent().resolve(PathUtils.removeInvalidFilenameChars(fn));
            try {
                Files.copy(oldFilePath, conflictCopyPath);
                FileInfo conflictCopyInfo = FileInfoFactory.lookupInstance(this, conflictCopyPath);
                scanChangedFile(conflictCopyInfo);
            } catch (IOException e) {
                logWarning("Unable to create copy of conflicting file to " + conflictCopyPath + ". " + e);
            }
        }
        return conflict;
    }

    /**
     * Scans the local directory for new files. Be careful! This method is not
     * Thread safe. In most cases you want to use
     * recommendScanOnNextMaintenance() followed by maintain().
     *
     * @return if the local files where scanned
     */
    public boolean scanLocalFiles() {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanLocalFiles");
            return false;
        }
        /* PFS-5884: only a folder that BORROWS its database leaves the scan to somebody else - the
         * holder, whose scan walks this subtree and stores into the very database this folder reads.
         * A subfolder with a database of its own (interrupted) has to scan itself: the folder around it
         * refuses its subtree, so nobody else ever reached it - neither at maintenance nor on "scan
         * file system", and a directory that existed on disk without a row stayed invisible for good. */
        if (dao instanceof SubFolderFileInfoDAOProxy) {
            FolderInfo holderInfo = daoHolder;
            Folder holder = holderInfo != null ? holderInfo.getFolder(getController()) : null;
            if (holder == null || holder == this) {
                holder = getTopFolder();
            }
            if (holder != null && holder != this) {
                if (isFiner()) {
                    logFiner(this + ": Scan of local filesystem is done by " + holder + ", whose database holds the rows");
                }
                // Count the holder's scan as our own, else autoScanRequired() asks for it again on every maintenance.
                boolean scanned = holder.scanLocalFiles();
                if (scanned) {
                    lastScan = new Date();
                }
                return scanned;
            }
        }
        checkIfDeviceDisconnected();
        ScanResult result;
        FolderScanner scanner = getController().getFolderRepository()
            .getFolderScanner();
        // Acquire the folder wait
        boolean scannerBusy;
        do {
            synchronized (scanLock) {
                result = scanner.scanFolder(this);
            }
            scannerBusy = ScanResult.ResultState.BUSY == result
                .getResultState();
            if (scannerBusy) {
                logFine("Folder scanner is busy, waiting...");
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    logFiner(e);
                    return false;
                }
            }
        } while (scannerBusy);

        if (checkIfDeviceDisconnected()) {
            if (isFiner()) {
                logFiner("Device disconnected while scanning folder: "
                    + localBase);
            }
            return false;
        }

        try {
            if (!shutdown && result.getResultState() == ScanResult.ResultState.SCANNED) {

                // Push any file problems into the Folder's problems.
                Map<FileInfo, List<Problem>> filenameProblems = result
                    .getProblemFiles();
                for (Map.Entry<FileInfo, List<Problem>> fileInfoListEntry : filenameProblems
                    .entrySet())
                {
                    for (Problem problem : fileInfoListEntry.getValue()) {
                        addProblem(problem);
                    }
                }
                commitScanResult(result);
                lastScan = new Date();
                return true;
            }
            // scan aborted, hardware broken, mass local delete?
            return false;
        } finally {
            lastScanResultState = result.getResultState();
            checkLastSyncDate();
        }
    }

    /**
     * @return true if a scan in the background is required of the folder
     */
    private boolean autoScanRequired() {
        if (syncProfile.isManualSync()
                || EncryptedFileSystemUtils.isCryptoInstance(localBase)
                || EncryptedFileSystemUtils.endsWithEncryptionSuffix(localBase)) {
            return false;
        }
        Date wasLastScan = lastScan;
        if (wasLastScan == null) {
            return true;
        }
        if (syncProfile.isInstantSync()) {
            long secondsSinceLastSync = (System.currentTimeMillis() - wasLastScan
                .getTime()) / 1000;

            int items = getKnownItemCount();
            // Dynamically adapt fallback scan time.
            // The less files we have, the faster we scan.
            // 0 files = every minute (MIN)
            // 10.000 files = every minute
            // 50.000 files = every 5 minutes (MAX)
            // 130.000 files = every 5 minutes (MAX)
            // If folder watch is not supported filesystem is scanned every minute
            int frequency = (int) (6L * items / 1000L);
            int setFrequency = syncProfile.getSecondsBetweenScans();
            if (setFrequency < 0) {
                // No scanning supported
                return false;
            }

            // Min
            if (frequency < setFrequency) {
                frequency = setFrequency;
            }

            // Max
            if (watcher.isSupported()) {
                if (!syncProfile.isCustom() && frequency > FIVE_MINUTES) {
                    frequency = FIVE_MINUTES;
                }
            } else {
                // Fallback for not supported watcher
                frequency = setFrequency;
            }

            if (secondsSinceLastSync < frequency) {
                if (isFiner()) {
                    logFiner("Skipping regular scan");
                }
                return false;
            }
        } else if (syncProfile.isDailySync()) {
            if (!shouldDoDailySync()) {
                if (isFiner()) {
                    logFiner("Skipping daily scan");
                }
                return false;
            }
        } else if (syncProfile.isPeriodicSync()) {
            long secondsSinceLastSync = (System.currentTimeMillis() - wasLastScan
                .getTime()) / 1000;
            if (secondsSinceLastSync < syncProfile.getSecondsBetweenScans()) {
                if (isFiner()) {
                    logFiner("Skipping regular scan");
                }
                return false;
            }
        } else {
            logSevere("Do not know what sort of sync to do!!! Folder = "
                + getName() + ", instant = "
                + syncProfile.getConfiguration().isInstantSync() + ", daily = "
                + syncProfile.getConfiguration().isDailySync()
                + ", periodic = "
                + syncProfile.getConfiguration().isDailySync());
        }
        return true;
    }

    /**
     * @return true if a daily scan is required.
     */
    private boolean shouldDoDailySync() {
        Calendar lastScannedCalendar = new GregorianCalendar();
        lastScannedCalendar.setTime(lastScan);
        int lastScannedDay = lastScannedCalendar.get(Calendar.DAY_OF_YEAR);
        if (isFiner()) {
            logFiner("Last scanned " + lastScannedCalendar.getTime());
        }

        Calendar todayCalendar = new GregorianCalendar();
        todayCalendar.setTime(new Date());
        int currentDayOfYear = todayCalendar.get(Calendar.DAY_OF_YEAR);

        if (lastScannedDay == currentDayOfYear
            && lastScannedCalendar.get(Calendar.YEAR) == todayCalendar
                .get(Calendar.YEAR))
        {
            // Scanned today, so skip.
            if (isFiner()) {
                logFiner("Skipping daily scan (already scanned today)");
            }
            return false;
        }

        int requiredSyncHour = syncProfile.getConfiguration().getDailyHour();
        int currentHour = todayCalendar.get(Calendar.HOUR_OF_DAY);
        if (requiredSyncHour > currentHour) {
            // Not correct time, so skip.
            if (isFiner()) {
                logFiner("Skipping daily scan (not correct time) "
                    + requiredSyncHour + " > " + currentHour);
            }
            return false;
        }

        int requiredSyncDay = syncProfile.getConfiguration().getDailyDay();
        int currentDay = todayCalendar.get(Calendar.DAY_OF_WEEK);

        // Check daily synchronization day of week.
        if (requiredSyncDay != SyncProfileConfiguration.DAILY_DAY_EVERY_DAY) {
            if (requiredSyncDay == SyncProfileConfiguration.DAILY_DAY_WEEKDAYS)
            {
                if (currentDay == Calendar.SATURDAY
                    || currentDay == Calendar.SUNDAY)
                {
                    if (isFiner()) {
                        logFiner("Skipping daily scan (not weekday)");
                    }
                    return false;
                }
            } else if (requiredSyncDay == SyncProfileConfiguration.DAILY_DAY_WEEKENDS)
            {
                if (currentDay != Calendar.SATURDAY
                    && currentDay != Calendar.SUNDAY)
                {
                    if (isFiner()) {
                        logFiner("Skipping daily scan (not weekend)");
                    }
                    return false;
                }
            } else {
                if (currentDay != requiredSyncDay) {
                    if (isFiner()) {
                        logFiner("Skipping daily scan (not correct day)");
                    }
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Scans a new, deleted or restored File.
     *
     * @param changer the changing account
     * @param fileInfo
     *            the file to scan
     * @return the new {@link FileInfo} or null if file was not actually changed
     */
    public FileInfo scanChangedFile(AccountInfo changer, FileInfo fileInfo) {
        if (changer != null) {
            fileInfo = FileInfoFactory.changeModifiedAccount(fileInfo, changer);
        }
        return scanChangedFile(fileInfo);
    }

    /**
     * Scans a new, deleted or restored File.
     *
     * @param fileInfo
     *            the file to scan
     * @return the new {@link FileInfo} or null if file was not actually changed
     */
    public FileInfo scanChangedFile(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanChangedFile: " + fileInfo);
            return null;
        }
        FileInfo localFileInfo = scanChangedFile0(fileInfo);
        if (localFileInfo != null) {
            if (isTopFolder() && localFileInfo.isDeleted() && localFileInfo.isDiretory()) {
                unshareDeletedSubFolders(Collections.singletonList(localFileInfo));
            }
            FileInfo existinfFInfo = findSameFile(localFileInfo);
            if (existinfFInfo != null) {
                localFileInfo = existinfFInfo;
            }
            fileChanged(localFileInfo);
        }
        return localFileInfo;
    }

    /**
     * Scans all parent directories of a file. Useful after restoring single
     * files in deleted subdirs.
     *
     * @param fileInfo
     */
    public void scanAllParentDirectories(FileInfo fileInfo) {
        scanAllParentDirectories(null, fileInfo);
    }

    /**
     * Scans all parent directories of a file. Useful after restoring single
     * files in deleted subdirs.
     *
     * @param changer  the account a recreated directory is credited to, {@code null} for none
     * @param fileInfo
     */
    public void scanAllParentDirectories(AccountInfo changer, FileInfo fileInfo) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanAllParentDirectories: " + fileInfo.toDetailString());
            return;
        }
        FileInfo dirInfo = fileInfo.getDirectory();
        dirInfo = getFile(dirInfo);
        if (dirInfo == null || !dirInfo.isDeleted()) {
            // No need.
            return;
        }
        DirectoryInfo baseDir = getBaseDirectoryInfo();
        int i = 0;
        while (!dirInfo.equals(baseDir)) {
            if (isFiner()) {
                logFiner("Scanning parent dir: " + dirInfo);
            }
            scanChangedFile(changer, dirInfo);
            dirInfo = dirInfo.getDirectory();
            if (i++ > 10000) {
                break;
            }
        }
    }

    /**
     * Scans multiple new, deleted or restored File callback for
     * {@link #getFolderWatcher()} only.
     *
     * @param fileInfos
     *            the files to scan. ATTENTION: Does modify the {@link List}
     */
    void scanChangedFiles(final List<FileInfo> fileInfos) {
        Reject.ifNull(fileInfos, "FileInfo collection is null");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanChangedFiles (" + fileInfos.size() + "): " + fileInfos);
            return;
        }
        // The empty-filelist message is logged here once, not by the per-file check below.
        boolean checkRevert = isRevertLocalChanges() && hasCompleteFileListOfAtLeastOneMember(true);
        int i = 0;
        for (Iterator<FileInfo> it = fileInfos.iterator(); it.hasNext();) {
            FileInfo fileInfo = it.next();
            if (shutdown) {
                logFine(getName() + ": Already shutdown: Not scanChangedFiles (" + fileInfos.size() + "): " + fileInfos);
                return;
            }
            FileInfo localFileInfo = scanChangedFile0(fileInfo);
            if (localFileInfo == null) {
                // No change
                it.remove();
            } else if (checkRevert && checkRevertLocalChanges(localFileInfo)) {
                // No change, reverted
                it.remove();
            } else {
                // Allowed to change files
                FileInfo existinfFInfo = findSameFile(localFileInfo);
                if (existinfFInfo != null) {
                    localFileInfo = existinfFInfo;
                }
                fileInfos.set(i, localFileInfo);
                i++;
            }
        }
        if (!fileInfos.isEmpty()) {
            if (isTopFolder()) {
                unshareDeletedSubFolders(fileInfos);
            }

            if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
                searchIndexManager.indexFiles(fileInfos);
            }
            fireFilesChanged(fileInfos);
            setDBDirty();

            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo, fileInfos,
                        diskItemFilter, useExt);
                }
            });
        }
    }

    /**
     * Scans one file and updates the internal db if required.
     * <p>
     *
     * @param fInfo
     *            the file to be scanned
     * @return null, if the file hasn't changed, the new FileInfo otherwise
     */
    private FileInfo scanChangedFile0(FileInfo fInfo) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanChangedFile0: " + fInfo.toDetailString());
            return null;
        }
        if (isFiner()) {
            logFiner("Scanning file: " + fInfo + ", folderId: " + fInfo);
        }
        // INT-1980: nothing in the system directory becomes a file of this folder - restore, upload or a request
        // for it from a member would otherwise make it one, and serve it.
        if (namesSystemSubDir(fInfo)) {
            SystemSubDirRefusals.refused(currentInfo, null, null, "scan", List.of(fInfo));
            return null;
        }
        Path file = getDiskFile(fInfo);

        // PFC-3543: never scan files that live inside an interrupted subfolder.
        // That subtree is owned by its own folder/DAO. The scanner and watcher
        // already exclude it upstream, so reaching this backstop is unexpected;
        // warn (not fine) so it can be identified in the logs.
        if (isInInterruptedSubFolder(file)) {
            logWarning(fInfo + ": Skipped scan - inside interrupted subfolder at " + file);
            return null;
        }

        // ignore our database file
        if (file.getFileName().toString().equals(Constants.DB_FILENAME)
            || file.getFileName().toString().equals(Constants.DB_BACKUP_FILENAME))
        {
            logFiner("Ignoring folder database file: " + file);
            return null;
        }

        // First relink modified by memberinfo to
        // actual instance if available on nodemanager
        long start = System.currentTimeMillis();
        try {
            synchronized (scanLock) {
                synchronized (dbAccessLock) {
                    FileInfo localFile = getFile(fInfo);
                    if (localFile == null) {
                        if (isFiner()) {
                            logFiner("Scan new file: " + fInfo.toDetailString());
                        }
                        // Update last - modified data
                        MemberInfo modByDevice = fInfo.getModifiedBy();
                        if (modByDevice == null) {
                            modByDevice = getMySelf().getInfo();
                        }
                        Member fromDevice = modByDevice.getNode(
                            getController(), false);
                        AccountInfo modByAccount = fInfo.getModifiedByAccount();
                        if (modByAccount == null) {
                            modByAccount = fromDevice != null
                                    ? fromDevice.getAccountInfo()
                                    : null;
                        }
                        if (modByAccount == null) {
                            modByAccount = getMySelf().getAccountInfo();
                        }
                        Date modDate;
                        long size;
                        boolean deleted;

                        if (fInfo.isLookupInstance()) {
                            size = 0;
                            modDate = new Date();
                            deleted = Files.notExists(file);
                        } else {
                            size = fInfo.getSize();
                            modDate = fInfo.getModifiedDate();
                            deleted = fInfo.isDeleted();
                        }

                        if (fromDevice != null) {
                            modByDevice = fromDevice.getInfo();
                        }

                        if (Files.exists(file)) {
                            try {
                                modDate = new Date(Files.getLastModifiedTime(
                                    file).toMillis());
                                size = Files.size(file);
                            } catch (IOException ioe) {
                                logWarning("Could not read file meta data. " + ioe.getMessage());
                                modDate = new Date(0);
                                size = 0;
                            }
                        }

                        // PFC-2352: TODO: Recalc hashes:
                        String oid = fInfo.getOID();
                        String hashes = null;
                        String tags = fInfo.getTags();

                        if (deleted) {
                            fInfo = FileInfoFactory.unmarshallDeletedFile(
                                currentInfo, fInfo.getRelativeName(), oid,
                                modByDevice, modByAccount, modDate, fInfo.getVersion(),
                                hashes, Files.isDirectory(file), tags);
                        } else {
                            fInfo = FileInfoFactory.unmarshallExistingFile(
                                currentInfo, fInfo.getRelativeName(), oid,
                                size, modByDevice, modByAccount, modDate, fInfo.getVersion(),
                                hashes, Files.isDirectory(file), tags);
                        }

                        store(getMySelf(), fInfo);

                        // get folder icon info and set it
                        if (PathUtils.isDesktopIni(file)) {
                            makeFolderIcon(file);
                        }

                        // Fire folder change event
                        // fireEvent(new FolderChanged());

                        if (isFiner()) {
                            logFiner(toString() + ": Local file scanned: "
                                + fInfo.toDetailString());
                        }
                        checkFile(fInfo);
                        if (deleted) {
                            logFileOperation("DELETED", null, fInfo);
                        } else {
                            logFileOperation("ADDED", null, fInfo);
                        }
                        return fInfo;
                    }

                    // PFC-3663: emptied while its download was broken - no new version that zeroes it for all members
                    FileInfo syncFile = holdsEmptiedFile(localFile, file)
                        ? null
                        : localFile.syncFromDiskIfRequired(this, file, fInfo.getModifiedByAccount());
                    if (syncFile != null) {
                        store(getMySelf(), syncFile);
                        if (isFiner()) {
                            logFiner("Scan file changed: " + syncFile.toDetailString());
                        }
                        checkFile(syncFile);
                    } else {
                        if (isFiner()) {
                            logFiner("Scan file unchanged: " + localFile.toDetailString());
                        }
                        checkFile(localFile);
                    }

                    if (syncFile != null) {
                        if (syncFile.isDeleted()) {
                            logFileOperation("DELETED", localFile, syncFile);
                        } else if (syncFile != localFile && localFile.isDeleted() && !syncFile.isDeleted()) {
                            logFileOperation("RESTORED", localFile, syncFile);
                        } else {
                            logFileOperation("CHANGED", localFile, syncFile);
                        }
                    }

                    return syncFile;
                }
            }
        } finally {
            long took = System.currentTimeMillis() - start;
            if (isWarning() && took > 60 * 1000L) {
                logWarning("Scanning file took " + (took / 1000) + "s: "
                    + fInfo.toDetailString());
            }

            try {
                if (!currentInfo.isMetaFolder()) {
                    getController().getFolderRepository().getLocking()
                        .handlePotentialLockfile(fInfo);
                }
            } catch (RuntimeException e) {
                logWarning("Unable to automatically lock/unlock office file: "
                    + fInfo.toDetailString() + ". " + e, e);
            }
        }
    }

    /**
     * Creates/Deletes and scans one directory.
     *
     * @param dirInfo
     *            the dir to be scanned.
     * @param dir
     *            the directory
     */
    public void scanDirectory(FileInfo dirInfo, Path dir) {
        Reject.ifNull(dirInfo, "DirInfo is null");
        Reject.ifTrue(dirInfo.isLookupInstance(), "Scanning lookup instances not implemented");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not scanning directory: " + dirInfo.toDetailString() + " at " + dir);
            return;
        }
        if (isFiner()) {
            logFiner("Scanning dir: " + dirInfo.toDetailString());
        }

        if (!dirInfo.getFolderInfo().equals(currentInfo)) {
            logSevere("Unable to scan directory. not on folder: "
                + dirInfo.toDetailString());
            return;
        }

        if (dir.equals(getSystemSubDir0())) {
            logFine("Ignoring system subdirectory: " + dir);
            return;
        }
        // INT-1980: nor a directory inside it, in any spelling - a member names them, the scanner never does
        if (namesSystemSubDir(dirInfo)) {
            SystemSubDirRefusals.refused(currentInfo, null, null, "scan", List.of(dirInfo));
            return;
        }

        // PFC-3543: never scan directories inside an interrupted subfolder - that
        // subtree is owned by its own folder/DAO. The scanner excludes it upstream,
        // so reaching this backstop is unexpected; warn (not fine) so it can be
        // identified in the logs.
        if (isInInterruptedSubFolder(dir)) {
            logWarning(dirInfo + ": Skipped scan - inside interrupted subfolder at " + dir);
            return;
        }

        Path expected = dirInfo.getDiskFile(getController().getFolderRepository());
        if (!expected.equals(dir)) {
            logWarning("Metadata mismatch: " + dirInfo.toDetailString() + ". Expected at " + expected + ". Got " + dir);
        }

        if (PathUtils.isReplicatedSubdir(dir)) {
            logInfo("Unable to scan directory. Replication found: " + dir);
            return;
        }
        if (isDeviceDisconnected()) {
            // Said out loud: this returns without storing anything, and every other exit above says so.
            logWarning(dirInfo + ": Not scanning directory, the device is disconnected: " + dir);
            return;
        }

        watcher.addIgnoreFile(dirInfo);
        try {
            synchronized (scanLock) {
                if (dirInfo.isDeleted()) {
                    try {
                        Files.deleteIfExists(dir);
                    }
                    catch (IOException ioe) {
                        logSevere("Unable to deleted directory: " + dir + ". "
                            + dirInfo.toDetailString() + ". " + ioe);
                        return;
                    }
                } else {
                    // #2627 / ASR-771-79727
                    if (Files.exists(dir) && Files.isRegularFile(dir)
                        && Files.size(dir) == 0)
                    {
                        Files.delete(dir);
                    }
                    Files.createDirectories(dir);
                    Files.setLastModifiedTime(dir, FileTime.fromMillis(dirInfo
                        .getModifiedDate().getTime()));
                }
            }
        } catch (IOException ioe) {
            logInfo("Could not delete " + dir + ". " + ioe);
        } finally {
            watcher.removeIgnoreFile(dirInfo);
        }

        FileInfo finalDirInfo = correctFolderInfo(dirInfo);
        store(getMySelf(), finalDirInfo);
        setDBDirty();
        if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
            searchIndexManager.indexFiles(Collections.singletonList(finalDirInfo));
        }
        broadcastMessages(useExt -> new Message[] {FolderFilesChanged.create(finalDirInfo, useExt)});
    }

    public FileInfo updateTags(FileInfo fileInfo, String tags) {
        Reject.ifNull(fileInfo, "FileInfo");
        FileInfo existing = getFile(fileInfo);
        if (existing == null) {
            return null;
        }
        FileInfo updated = correctFolderInfo(FileInfoFactory.withTags(existing, tags));
        synchronized (scanLock) {
            store(getMySelf(), updated);
            setDBDirty();
        }
        if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
            searchIndexManager.indexFiles(Collections.singletonList(updated));
        }
        broadcastMessages(useExt -> new Message[] {FolderFilesChanged.create(updated, useExt)});
        return updated;
    }

    /**
     * Checks a single file if there are problems with it
     *
     * @param fileInfo
     */
    private void checkFile(FileInfo fileInfo) {
        List<Problem> problemList = FileProblemHelper.getProblems(
            getController(), fileInfo);
        for (Problem problem : problemList) {
            addProblem(problem);
        }
    }

    /**
     * Corrects the folder info
     *
     * @param theFInfo
     */
    private FileInfo correctFolderInfo(FileInfo theFInfo) {
        // Add to this folder
        FileInfo fInfo = FileInfoFactory.changedFolderInfo(theFInfo,
            currentInfo);
        TransferPriority prio = transferPriorities.getPriority(fInfo);
        transferPriorities.setPriority(fInfo, prio);
        return fInfo;
    }

    /**
     * @param fi
     * @return if this file is known to the internal db
     */
    public boolean isKnown(FileInfo fi) {
        return hasFile(fi);
    }

    /**
     * PFS-5528 / AK-8: Copies a directory of this folder and reproduces the INTERRUPTED subfolders
     * inside it - each one becomes a subfolder of its own at the target, interrupted like its template,
     * so the copy is decoupled from the inheritance of its new parent just as the specification
     * requires. A subfolder that still INHERITS is deliberately not reproduced: its copy is an ordinary
     * directory and inherits from where it now sits (subfolder-sharing spec, section 3).
     * <p>
     * The caller decides whether the content behind a barrier may travel at all - it is readable only
     * for whoever holds that subfolder, and this method does not check permissions. The permissions of
     * the new subfolders are the caller's job as well; here they are created, not granted.
     *
     * @param sourceLocation the directory to copy, in this folder's coordinates - a location, not a
     *                       row: an interrupted subfolder has no row in the folder around it (PFC-3575)
     * @param targetLocation where to copy it to, in the same coordinates, must not exist
     * @return the subfolders created at the target, keyed by the template each of them was copied from;
     *         empty when the source held no interrupted one, {@code null} when the copy itself failed
     */
    public Map<FolderInfo, Folder> copyTree(String sourceLocation, String targetLocation) {
        Reject.ifBlank(sourceLocation, "sourceLocation");
        Reject.ifBlank(targetLocation, "targetLocation");
        Reject.ifTrue(isSubFolder(), this + ": Copying subfolders along is done from the top folder");

        // INT-1978: both ends are places inside this folder, and the copy never lands inside what it copies
        Path sourcePath = resolveLocation(sourceLocation);
        Path destination = resolveLocation(targetLocation);
        if (sourcePath == null || destination == null || destination.startsWith(sourcePath)) {
            logWarning(this + ": Refused to copy " + sourceLocation + " to " + targetLocation
                + " - not a place inside this folder");
            return null;
        }
        if (Files.notExists(sourcePath)) {
            logWarning(this + ": Unable to copy " + sourceLocation + " - not on disk");
            return null;
        }
        // Only the system directories are left out - the content behind a barrier is what the copy is about here.
        Filter<Path> systemDirs = path -> path.getFileName() != null
            && Constants.POWERFOLDER_SYSTEM_SUBDIR.equals(path.getFileName().toString());
        if (linksOutOf(sourcePath, systemDirs)) {
            logWarning(this + ": Refused to copy " + sourceLocation + " - it holds a link that leads out of it");
            return null;
        }
        // The barriers inside the source, deepest last: a nested one is shared after the one above it,
        // or its directory is not a row of anything yet.
        List<FolderInfo> barriers = interruptedSubFoldersIn(sourceLocation);
        try {
            watcher.addIgnoreFile(FileInfoFactory.lookupInstance(this, destination));
            PathUtils.recursiveCopyVisitor(sourcePath, destination, systemDirs);
        } catch (IOException e) {
            logWarning(this + ": Unable to copy " + sourceLocation + " to " + destination + ". " + e);
            return null;
        } finally {
            watcher.removeIgnoreFile(FileInfoFactory.lookupInstance(this, destination));
        }
        /* The copy is on disk but in no database yet. Scanning it in is part of the copy: the rows are
         * what the folder listing, the quota and every later operation work on - and the directories
         * have to be rows of this folder before any of them can be shared below. */
        scanLocalFiles();
        if (barriers.isEmpty()) {
            logInfo(this + ": Copied " + sourceLocation + " to " + targetLocation);
            return Collections.emptyMap();
        }

        Map<FolderInfo, Folder> created = new LinkedHashMap<>();
        for (FolderInfo barrier : barriers) {
            String copiedLocation = targetLocation + barrier.locationPath().substring(sourceLocation.length());
            FileInfo copiedRow = getFile(FileInfoFactory.lookupDirectory(currentInfo, copiedLocation));
            if (!(copiedRow instanceof DirectoryInfo)) {
                logWarning(this + ": Copied " + copiedLocation + " is not a directory of this folder - "
                    + "the copy of " + barrier + " stays an ordinary directory");
                continue;
            }
            Folder copy = share((DirectoryInfo) copiedRow);
            if (copy == null) {
                continue;
            }
            copy.setInheritsPermissions(false);
            created.put(barrier, copy);
            logFine(this + ": " + barrier.locationPath() + " was copied to " + copiedLocation
                + " - the copy carries the interruption as " + copy.getInfo());
        }
        logInfo(this + ": Copied " + sourceLocation + " to " + targetLocation + " - " + created.size()
            + " of " + barriers.size() + " interrupted subfolder(s) reproduced at the copy");
        return created;
    }

    /**
     * INT-1978: Whether {@code location} is spelled the way a folder names its content - relative, '/'-separated,
     * without empty, '.' or '..' parts and outside the system directory, in any case and with the trailing dots and
     * blanks Windows drops, without control characters. Permissions are resolved on exactly this string, so it must
     * not name any other place. Stricter than {@link FileInfo#isSafeRelativeName}, which it builds on.
     */
    public static boolean isPlainLocation(String location) {
        if (StringUtils.isBlank(location) || !FileInfo.isSafeRelativeName(location)) {
            return false;
        }
        // No file name needs one, and a line break would forge lines in the log of a refusal
        if (location.chars().anyMatch(c -> c < 0x20 || c == 0x7F)) {
            return false;
        }
        // On Windows a backslash separates and a colon names a drive or a stream
        if ("\\".equals(FileSystems.getDefault().getSeparator())
            && (location.indexOf('\\') >= 0 || location.indexOf(':') >= 0))
        {
            return false;
        }
        for (String part : location.split("/", -1)) {
            if (withoutTrailingDots(part).isEmpty() || isSystemDirName(part)) {
                return false;
            }
        }
        return true;
    }

    /** INT-1978: {@code .PowerFolder} as the file system may read it - any case, trailing dots and blanks dropped. */
    private static boolean isSystemDirName(String name) {
        return Constants.POWERFOLDER_SYSTEM_SUBDIR.equalsIgnoreCase(withoutTrailingDots(name));
    }

    private static String withoutTrailingDots(String name) {
        int end = name.length();
        while (end > 0 && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) {
            end--;
        }
        return name.substring(0, end);
    }

    /**
     * INT-1978: The place {@code location} names below the local base of this folder, or {@code null} when it names
     * none: not a {@link #isPlainLocation plain location}, the base itself, outside of it, or through a link. Every
     * part that exists already is checked, so a place that does not exist yet is judged by its nearest existing
     * parent.
     */
    public Path resolveLocation(String location) {
        if (!isPlainLocation(location)) {
            return null;
        }
        try {
            Path base = getLocalBase().toAbsolutePath().normalize();
            Path path = base.resolve(location).normalize();
            if (!path.startsWith(base) || path.equals(base)) {
                return null;
            }
            Path existing = null;
            Path current = base;
            for (Path part : base.relativize(path)) {
                current = current.resolve(part);
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    break;
                }
                if (Files.isSymbolicLink(current)) {
                    return null;
                }
                existing = current;
            }
            if (existing != null) {
                /* Junctions are no symbolic links, and on Windows another case or a short name reaches the same
                 * directory - the real path has to be the very place the permissions were resolved for */
                Path realBase = base.toRealPath();
                Path real = existing.toRealPath();
                if (!real.startsWith(realBase)
                    || !realBase.relativize(real).toString().equals(base.relativize(existing).toString()))
                {
                    return null;
                }
            }
            return path;
        } catch (IOException | InvalidPathException e) {
            return null;
        }
    }

    /**
     * INT-1978: Whether {@code dir}, or something below it, leads out of it - a link or junction pointing elsewhere,
     * or a device, pipe or socket. The copy follows links, so what it reaches must be what was checked. What the copy
     * leaves out ({@code skipDirectory}) is not looked at. On Windows every reparse point is "other", deduplicated
     * and tiered files as well - there only where it leads counts.
     */
    private static boolean linksOutOf(Path dir, Filter<Path> skipDirectory) {
        try {
            // The real place of the name, not of what it points to - a link as the copied item itself leads out
            Path absolute = dir.toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            Path realDir = parent != null ? parent.toRealPath().resolve(absolute.getFileName()) : absolute.toRealPath();
            boolean windows = OSUtil.isWindowsSystem();
            boolean[] out = {false};
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                    if (!path.equals(dir) && skipDirectory.accept(path)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return visitFile(path, attrs);
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
                    if (attrs.isOther() && !attrs.isDirectory() && !windows) {
                        out[0] = true;
                    } else if (attrs.isSymbolicLink() || attrs.isOther()) {
                        try {
                            out[0] = !path.toRealPath().startsWith(realDir);
                        } catch (IOException e) {
                            out[0] = true;
                        }
                    }
                    return out[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) {
                    out[0] = true;
                    return FileVisitResult.TERMINATE;
                }
            });
            return out[0];
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * The interrupted subfolders at or below {@code location}, outermost first - the barriers a copy of
     * that directory has to reproduce, and the ones a caller has to be allowed to read.
     */
    public List<FolderInfo> interruptedSubFoldersIn(String location) {
        List<FolderInfo> inside = new ArrayList<>();
        FolderInfo top = currentInfo.isSubFolder() ? currentInfo.getTopFolder() : currentInfo;
        // A blank location is the whole folder - every barrier of the tree lies inside a top folder.
        // It used to match nothing at all, since no location starts with a lone '/'.
        boolean everything = StringUtils.isBlank(location);
        for (FolderInfo barrier : InterruptedSubFolderIndex.barriersOf(top)) {
            String barrierLocation = barrier.locationPath();
            if (barrierLocation != null
                && (everything || barrierLocation.equals(location)
                    || barrierLocation.startsWith(location + '/')))
            {
                inside.add(barrier);
            }
        }
        inside.sort(Comparator.comparingInt(info -> info.locationPath().length()));
        return inside;
    }

    /**
     * PFS-5528: The directories a copy inside this folder must leave behind.
     * <p>
     * Two kinds, and neither is the user's content: the system directory of a folder - copying it
     * produces a second folder database inside a directory that is not a folder - and the subtree of a
     * subfolder whose permission inheritance is interrupted. The latter is a permission boundary: its
     * content is owned by that subfolder and readable only for whoever holds it, so a copy of the
     * directory around it must not carry it along. Copying such a subfolder AS a subfolder is a
     * different operation and goes through {@link #copyWithSubFolders}.
     */
    private Filter<Path> notUserContent() {
        return path -> path.getFileName() != null
            && (Constants.POWERFOLDER_SYSTEM_SUBDIR.equals(path.getFileName().toString())
                || isInInterruptedSubFolder(path));
    }

    public boolean copy(FileInfo sourceFile, Path destinationFilePath) {
        Reject.ifNull(sourceFile, "sourceFile");
        Reject.ifNull(destinationFilePath, "destinationFilePath");
        Reject.ifTrue(Files.exists(destinationFilePath), destinationFilePath + ": already existing");

        Path sourceFilePath = sourceFile.getDiskFile(getController().getFolderRepository());
        if (sourceFilePath == null) {
            logWarning(this + ": Unable to copy " + sourceFile +
                    " to " + destinationFilePath + ". Source folder not mounted: " + sourceFile.getFolderInfo());
            return false;
        }
        FileInfo destinationFile = FileInfoFactory.lookupInstance(this, destinationFilePath);

        Reject.ifFalse(Files.exists(sourceFilePath), sourceFilePath + " does not exist");
        Reject.ifTrue(PathUtils.isSubdirectory(sourceFilePath, destinationFilePath),
                destinationFilePath + " must not be a subdirectory of " + sourceFilePath);
        // INT-1978: the copy follows links - none of them may take it out of what is copied
        Filter<Path> notUserContent = notUserContent();
        if (linksOutOf(sourceFilePath, notUserContent)) {
            logWarning(this + ": Refused to copy " + sourceFile + " - it holds a link that leads out of it");
            return false;
        }

        try {
            watcher.addIgnoreFile(destinationFile);
            PathUtils.recursiveCopyVisitor(sourceFilePath, destinationFilePath, notUserContent);
            return true;
        } catch (IOException e) {
            logWarning(this + ": Unable to copy " + sourceFile +
                    " to " + destinationFilePath + ". " + e);
            return false;
        } finally {
            watcher.removeIgnoreFile(destinationFile);
        }
    }

    /**
     * Removes a file on local folder, diskfile will be removed and file tagged
     * as deleted
     *
     * @param fInfo
     * @return The new deleted FileInfo, null if unchanged.
     */
    private FileInfo removeFileLocal(FileInfo fInfo, AccountInfo deletingAccount) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not removeFileLocal: " + fInfo.toDetailString());
            return null;
        }
        if (isFiner()) {
            logFiner("Remove file local: " + fInfo + ", Folder equal ? "
                + Util.equals(fInfo.getFolderInfo(), currentInfo));
        }
        if (!isKnown(fInfo)) {
            if (isWarning()) {
                logWarning("Tried to remove a unknown file: "
                    + fInfo.toDetailString());
            }
            return null;
        }

        // Abort transfers files
        if (fInfo.isFile()) {
            getController().getTransferManager().breakTransfers(fInfo);
        }

        Path diskFile = getDiskFile(fInfo);
        boolean folderChanged = false;
        synchronized (scanLock) {
            if (diskFile != null && Files.exists(diskFile)) {
                if (!deleteFile(fInfo, diskFile)) {
                    // PFS-2002:
                    if (fInfo.isDiretory() || Files.isDirectory(diskFile)) {
                        try {
                            watcher.addIgnoreFile(fInfo);
                            if (!deleteFileRecursive(fInfo, diskFile)) {
                                // PFC-3536: an interrupted subfolder below it owns content we may not touch.
                                logWarning(diskFile + ": Not deleted, content left behind. " + fInfo.toDetailString());
                            }
                            recommendScanOnNextMaintenance();
                        } catch (IOException e) {
                            logWarning(this +": Unable to delete local directory. " + diskFile.toAbsolutePath() + ". " + fInfo.toDetailString());
                            // Failure.
                            return null;
                        } finally {
                            watcher.removeIgnoreFile(fInfo);
                        }
                    }
                }
            }
            /* PFC-3536: the row is brought in line with the disk even when there was nothing left to
             * delete. A row that outlived its content could not be deleted at all: everything here sat
             * inside the branch above, so a missing directory meant no row was marked deleted, nothing
             * was broadcast, and the API answered "deleted" to attempt after attempt while the entry
             * stayed in the folder view - which is what the test system showed for five directories.
             * syncFromDiskIfRequired knows the case and reports the file as deleted. */
            if (diskFile == null) {
                logWarning(fInfo.toDetailString() + ": Not deleted, this folder has no path for it");
                return null;
            }
            FileInfo localFile = getFile(fInfo);
            if (localFile == null) {
                logFine(fInfo.toDetailString() + ": Not deleted, gone from the database in between");
                return null;
            }
            FileInfo synced = localFile.syncFromDiskIfRequired(this, diskFile, deletingAccount);
            folderChanged = synced != null;
            if (folderChanged) {
                logFileOperation("DELETED", localFile, synced);
                store(getMySelf(), synced);
                if (isKnown(synced) && !getFile(synced).isDeleted()) {
                    /* PFC-3536: the store was refused - by the barrier of an interrupted subfolder, or
                     * by the version guard. Without this line the deletion looked like it had worked
                     * everywhere it is reported, and the row stayed as it was: four directories on the
                     * test system that answered "deleted" to every attempt for an afternoon. */
                    logWarning(synced.toDetailString() + ": Marked as deleted, but the database kept the"
                        + " old row - the deletion did not take");
                }
                return synced;
            }
            logFine(localFile.toDetailString() + ": Nothing to delete, the row already matches the disk");
        }

        return null;
    }

    /**
     * Removes files from the local disk
     *
     * @param fInfos
     */
    public void removeFilesLocal(AccountInfo deletingAccount, FileInfo... fInfos) {
        removeFilesLocal(deletingAccount, Arrays.asList(fInfos));
    }

    /**
     * Removes files from the local disk
     *
     * @param fInfos
     */
    public void removeFilesLocal(FileInfo... fInfos) {
        removeFilesLocal(null, Arrays.asList(fInfos));
    }

    /**
     * Removes files from the local disk
     *
     * @param fInfos
     */
    public void removeFilesLocal(AccountInfo deletingAccount, Collection<FileInfo> fInfos) {
        removeFilesLocal(deletingAccount, fInfos, true);
    }

    /**
     * @param dissolveShares
     *         whether the subfolder shares below the given directories have to be dissolved first
     *         (PFC-3536). True for every caller from the outside; false for the recursive call that
     *         deletes the content of a directory, where the pass over the whole subtree has run
     *         already.
     */
    private void removeFilesLocal(AccountInfo deletingAccount, Collection<FileInfo> fInfos,
        boolean dissolveShares)
    {
        Reject.ifNull(fInfos, "Files null");
        if (fInfos.isEmpty()) {
            return;
        }
        if (dissolveShares) {
            /* PFC-3536: deleting a subfolder's OWN directory arrives here on the subfolder - a path is
             * resolved to the folder that owns it (PFS-5510). It cannot do the job: only the top folder
             * can take a share away, and until it does, the directory holds this folder's .PowerFolder
             * and will not go ("Not deleted, content left behind", 4 directories on the test system).
             * So the whole deletion is handed up, in the top folder's coordinates: it dissolves the
             * share - which hands the rows, the index and the archived versions back - and then deletes
             * an ordinary directory of its own. */
            Folder topFolder = isSubFolder() ? getTopFolder() : null;
            if (topFolder != null && topFolder != this) {
                List<FileInfo> inTopCoordinates = new ArrayList<>(fInfos.size());
                for (FileInfo fInfo : fInfos) {
                    inTopCoordinates.add(FileInfoFactory.mapToTopFolder(fInfo));
                }
                if (containsOwnBaseDirectory(fInfos)) {
                    logFine(this + ": Deleting the directory of this subfolder through " + topFolder);
                    topFolder.removeFilesLocal(deletingAccount, inTopCoordinates);
                    return;
                }
                // PFC-3646: the shares below the deleted directories - only the top folder dissolves them
                topFolder.unshareSubFoldersIn(inTopCoordinates, deletingAccount);
            } else {
                /* Before the scan lock: unsharing removes a folder and notifies the repository, and it has
                 * to be done before anything is read from the database - the content of an interrupted
                 * subfolder only becomes ours again with the restore inside unshare. */
                unshareSubFoldersIn(fInfos, deletingAccount);
                if (isTopFolder()) {
                    fInfos = handOverToOwners(fInfos, deletingAccount);
                    if (fInfos.isEmpty()) {
                        return;
                    }
                }
            }
        }
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not removeFilesLocal (" + fInfos.size() + "): " + fInfos);
            return;
        }
        final List<FileInfo> removedFiles = new ArrayList<>();
        Comparator<FileInfo> comparator = new ReverseComparator<>(
            FileInfoComparator
                .getComparator(FileInfoComparator.BY_RELATIVE_NAME));
        Set<FileInfo> dirs = new TreeSet<>(comparator);
        synchronized (scanLock) {
            for (FileInfo fileInfo : fInfos) {
                if (fileInfo.isDiretory()) {
                    dirs.add(fileInfo);
                    continue;
                }
                FileInfo deletedFileInfo = removeFileLocal(fileInfo, deletingAccount);
                if (deletedFileInfo != null) {
                    removedFiles.add(deletedFileInfo);
                }
            }
            for (FileInfo dirInfo : dirs) {
                logFine("Deleting directory: " + dirInfo);
                removeFilesLocal(deletingAccount, filesIn((DirectoryInfo) dirInfo), false);
                FileInfo deletedDirInfo = removeFileLocal(dirInfo, deletingAccount);
                if (deletedDirInfo != null) {
                    removedFiles.add(deletedDirInfo);
                }
            }
        }

        if (!removedFiles.isEmpty()) {
            if (isTopFolder()) {
                unshareDeletedSubFolders(removedFiles);
            }

             if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
                searchIndexManager.markDeleted(removedFiles);
            }
            fireFilesDeleted(removedFiles);
            setDBDirty();

            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo, removedFiles,
                        diskItemFilter, useExt);
                }
            });
        }
    }

    /**
     * @return what this folder knows directly inside the directory
     */
    private Collection<FileInfo> filesIn(DirectoryInfo dirInfo) {
        FileInfoCriteria c = new FileInfoCriteria();
        c.addMySelf(this);
        c.setPath(dirInfo);
        return dao.findFiles(c);
    }

    /**
     * Used for PFC-2465. Erases every knowledge of file. Deletes physical file
     * and file meta-data. If possible local archive will be used to preserve
     * physical file.
     *
     * @param fInfo
     * @return
     */
    public boolean erase(FileInfo fInfo) {
        Reject.ifNull(fInfo, "fInfo");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not erase: " + fInfo.toDetailString());
            return false;
        }
        Path diskFile = getDiskFile(fInfo);
        // 1) Archive local
        synchronized (scanLock) {
            synchronized (dbAccessLock) {
                if (deleteFile(fInfo, diskFile)) {
                    // 2) Purge DB
                    dao.delete(null, fInfo);
                    logFileOperation("DELETED", fInfo, null);
                    return true;
                } else {
                    logWarning("Unable to erase: " + diskFile + ". " + fInfo);
                    return false;
                }
            }
        }
    }

    public void changeModifiedAccountFor(FileInfo fileInfo) {
        dao.store(null, fileInfo);
        setDBDirty();
    }

    /**
     * PFS-5881: the folder whose database holds this subfolder's rows.
     * <p>
     * A subfolder that inherits its permissions has no database of its own and borrows one. That used
     * to be the top folder unconditionally - but an interrupted subfolder above owns its whole subtree
     * (PFC-3571), and everything reading that subtree goes to the interrupted folder. Writing to the
     * top folder instead put the rows in the one database that may not hand them out, and the readers
     * looked in another that never had them: a new directory answered 201, appeared in no listing, and
     * "already exists" on the next attempt.
     *
     * @return the innermost interrupted subfolder above this one, or the top folder when there is none
     */
    private Folder databaseHolder() {
        FolderInfo interrupted = FolderInfo.findEnclosingInterruptedSubFolder(currentInfo, "");
        if (interrupted != null && !interrupted.equals(currentInfo)) {
            Folder holder = interrupted.getFolder(getController());
            if (holder != null) {
                return holder;
            }
            /* Not an error: subfolders mount side by side, so the holder may simply not be there
               yet. Remembered, so getDAO() can wire the proxy to it once it is - before this, the
               fallback lasted for the life of the mount and every reader of the subtree looked in a
               database that was never written to. */
            daoHolderPending = interrupted;
            logFine(this + ": " + interrupted.getLocalizedName() + " holds this subfolder's rows and is"
                + " not mounted yet - using the top folder until it is");
        }
        return getTopFolder();
    }

    /**
     * The interrupted subfolder that should hold this one's rows but was not mounted when the DAO was
     * built. Null once it has been picked up, and for every folder that never needed one.
     */
    private volatile FolderInfo daoHolderPending;

    private void initFileInfoDAO() {
        if (dao != null) {
            // Stop old DAO
            dao.stop();
        }
        daoHolderPending = null;
        daoHolder = null;
        if (currentInfo.isTopFolder() || !currentInfo.inheritsPermissions()) {
            dao = new FileInfoDAOHashMapImpl(getMySelf().getId(), diskItemFilter);
        } else {
            Folder holder = databaseHolder();
            if (holder != null) {
                FileInfoDAO parentDAO = holder.getDAO();
                logFine(this + ": Using DAO of " + holder + " at " + currentInfo.getLocation());
                dao = new SubFolderFileInfoDAOProxy(parentDAO, currentInfo, holder.getInfo());
                daoHolder = holder.getInfo();
                // Well, it actually does not have an OWN, but
                isDAOpopulated = true;
            } else {
                logWarning(this + ": Using own fallback FileInfo DAO for subfolder. Parent folder not here.");
                dao = new FileInfoDAOHashMapImpl(getMySelf().getId(), diskItemFilter);
            }
        }
    }

    /**
     * PFS-5884: the folder whose database carries this one's rows, while {@link #dao} is a
     * {@link SubFolderFileInfoDAOProxy} onto it. Null for every folder that keeps its own.
     */
    private volatile FolderInfo daoHolder;

    /**
     * PFC-3543: Whether the given path belongs to an interrupted subfolder (its base
     * or anywhere below it). Used by the scanner and watcher to keep an interrupted
     * subfolder's subtree out of this folder's database. Delegates to the cached
     * {@link InterruptedSubFolderIndex}; this folder's own base is excluded.
     *
     * @param path an absolute path (a scanned directory or a watched file)
     * @return {@code true} if {@code path} belongs to an interrupted subfolder
     *         other than this folder itself
     */
    public boolean isInInterruptedSubFolder(Path path) {
        return getController().getFolderRepository().getInterruptedSubFolders().contains(path, getLocalBase());
    }

    /**
     * PFC-3543: FileInfo variant of {@link #isInInterruptedSubFolder(Path)} for the
     * DAO store path. Allocation-free (relative-name comparison, no {@link Path} per
     * file). Delegates to the cached {@link InterruptedSubFolderIndex}.
     *
     * @param fInfo a file of this folder
     * @return {@code true} if {@code fInfo} belongs to an interrupted subfolder
     */
    public boolean isInInterruptedSubFolder(FileInfo fInfo) {
        return getController().getFolderRepository().getInterruptedSubFolders().contains(fInfo, getInfo());
    }

    /**
     * PFC-3641: Erases the FileInfos of this top folder from its database that lie inside an interrupted
     * subfolder - recorded while the barrier was missing on this node. Raw, like the interrupt itself,
     * nothing is propagated: that content, the root directory included (PFC-3575), belongs to the
     * subfolder's own database.
     *
     * @param fileInfos FileInfos of this folder the scan left out because of a barrier
     */
    void eraseFileInfosInInterruptedSubFolders(Collection<FileInfo> fileInfos) {
        List<FileInfo> erased = new ArrayList<>();
        for (FileInfo fInfo : fileInfos) {
            // Asked again: the scan ran in between, and the barrier may be gone by now
            if (!isInInterruptedSubFolder(fInfo)) {
                continue;
            }
            getDAO().delete(null, fInfo);
            erased.add(fInfo);
        }
        if (erased.isEmpty()) {
            return;
        }
        setDBDirty();
        if (searchIndexManager != null) {
            searchIndexManager.purgeFiles(erased);
        }
        logInfo(this + ": Erased " + erased.size() + " FileInfo(s) inside interrupted subfolders"
            + " - recorded while their barrier was missing");
    }

    /** INT-1980: The files without those inside the system directory - a member's file list may name them. */
    private Collection<FileInfo> filterSystemSubDirFiles(Member member, Collection<FileInfo> fileInfos) {
        if (fileInfos == null || fileInfos.isEmpty()) {
            return fileInfos;
        }
        // Allocates only when a file has to be dropped - this runs for every store
        if (fileInfos.stream().noneMatch(Folder::namesSystemSubDir)) {
            return fileInfos;
        }
        List<FileInfo> kept = new ArrayList<>(fileInfos.size());
        List<FileInfo> refused = new ArrayList<>();
        for (FileInfo fInfo : fileInfos) {
            if (namesSystemSubDir(fInfo)) {
                refused.add(fInfo);
            } else {
                kept.add(fInfo);
            }
        }
        SystemSubDirRefusals.refused(currentInfo, member, "storing", refused);
        return kept;
    }

    /**
     * INT-1980: Whether a file names something in the system directory of a folder - the database, archive and
     * permission snapshot of the server, never content. Such a file is not stored, downloaded, served, deleted or
     * scanned: no remote member or user writes or reads the system directory through the sync.
     *
     * @see PathUtils#isInSystemSubDir(String)
     */
    public static boolean namesSystemSubDir(FileInfo fInfo) {
        return fInfo != null && PathUtils.isInSystemSubDir(fInfo.getRelativeName());
    }

    /**
     * PFC-3543: Removes FileInfos that live inside an interrupted subfolder from
     * the given collection. Such files are owned by that subfolder's own DAO and
     * must never enter this folder's DAO - not even via a remote file list from an
     * old / feature-off peer that still reports the subtree as part of this folder.
     * Returns the input unchanged in the common case (no interrupted subfolders),
     * allocating only when files actually have to be dropped.
     * <p>
     * PFC-3536: the deletion of a row this folder ALREADY has passes. The barrier is there so foreign
     * content never ENTERS this database; a row that is in it does not enter it again, and marking it
     * deleted is the one write that takes it out. Rows do stay behind - older than the interruption,
     * left where the subtree moved away - and without this they could not be deleted by anyone: this
     * folder was refused the write, and the subfolder does not own the row. The marker was built and
     * dropped on every attempt, 523 times for four directories on the test system, while the folder
     * view kept offering them and every deletion answered "deleted".
     */
    private Collection<FileInfo> filterInterruptedSubFolderFiles(Collection<FileInfo> fileInfos) {
        if (fileInfos == null || fileInfos.isEmpty()) {
            return fileInfos;
        }
        if (getController().getFolderRepository().getInterruptedSubFolders().isEmpty()) {
            return fileInfos;
        }
        List<FileInfo> kept = null;
        for (FileInfo fInfo : fileInfos) {
            if (isInInterruptedSubFolder(fInfo) && !isDeletionOfKnownFile(fInfo)) {
                if (kept == null) {
                    // First drop: keep everything seen so far, drop this one.
                    kept = new ArrayList<>(fileInfos.size());
                    for (FileInfo seen : fileInfos) {
                        if (seen == fInfo) {
                            break;
                        }
                        kept.add(seen);
                    }
                }
                logFine(fInfo + ": Skipped store - inside interrupted subfolder");
            } else if (kept != null) {
                kept.add(fInfo);
            }
        }
        if (kept != null && isWarning()) {
            /* One line for the call, not one per file: deleting a workspace runs this for every file of
             * every interrupted subfolder in it, and that was thousands of warnings - 9178 in one night
             * on the customer system. The files themselves are at FINE above. */
            logWarning(this + ": Skipped store of " + (fileInfos.size() - kept.size()) + " file(s) of "
                + fileInfos.size() + " - inside interrupted subfolder");
        }
        return kept != null ? kept : fileInfos;
    }

    /**
     * @return whether this is the deletion of a file this folder's database already holds - the one
     *         write that may pass the barrier of an interrupted subfolder, because it removes a row
     *         instead of adding one (PFC-3536)
     */
    private boolean isDeletionOfKnownFile(FileInfo fInfo) {
        return fInfo.isDeleted() && isKnown(fInfo);
    }

    /**
     * PFS-5850: Moves this shared subfolder to another place inside its top folder - another parent
     * directory, another name, or both. Renaming is the same operation with the parent unchanged.
     * <p>
     * A subfolder IS its location: the local base, the barrier the scanner honours, the row prefix of
     * its DAO proxy and the path its archived versions sit under are all derived from
     * {@link FolderInfo#locationPath()}. Moving the directory alone - which is all the web did until
     * now - therefore left the folder naming a place that no longer exists, and the base dir derived
     * on the next mount was an empty directory beside the real data. The identity does not change, so
     * permissions, settings, invitations and links survive by construction.
     * <p>
     * Order matters and is not negotiable: the identity is written BEFORE the directory moves.
     * {@link #updateInfo} writes {@code .PowerFolder/FolderInfo} into the system directory of the
     * folder as it stands now, so the file travels with the data. The other way round - data at the
     * new place, identity naming the old one - is the unrecoverable case: the next mount derives the
     * old base, {@code createFolder} creates that directory empty, and the folder comes up detached
     * from its content while the barrier guards nothing.
     *
     * @param newLocation the new location in TOP-folder coordinates, e.g. {@code projects/2026} - the
     *                    last segment is the folder's new name, which is what makes a rename this same
     *                    call with the leading part unchanged
     * @return the remounted folder - a new instance, the local base is set in the constructor -
     *         or {@code null} when the move was refused; nothing has changed then
     */
    public Folder move(String newLocation) {
        return move(newLocation, null);
    }

    /**
     * PFC-3637: the receiving counterpart of {@link #move(String)}. A move done on a server reaches this node as the
     * moved identity, which is applied verbatim, and the data follows it. The received version is kept - one raised
     * here once more answered the sender with a higher one, and the folder was pushed back and forth.
     * <p>
     * When the new place exists already, the data got there on its own - an inheriting subfolder's fileInfos travel
     * with the top folder, a shared storage moved it along, the folder is mounted there already - and the folder takes
     * over the location there ({@link #takeOverLocation}). An interrupted subfolder whose data is still at its old
     * place, another one than the new, is refused then.
     *
     * @param receivedInfo the moved identity, a subfolder of the same top folder at another location
     * @return the remounted folder, or {@code null} when the move was refused; nothing has changed then
     */
    public Folder moveTo(FolderInfo receivedInfo) {
        Reject.ifNull(receivedInfo, "Received FolderInfo");
        Reject.ifFalse(receivedInfo.equals(currentInfo), this + ": Folder ID mismatch " + receivedInfo);
        if (!isSubFolder() || !receivedInfo.isSubFolder()
            || !currentInfo.getTopFolder().equals(receivedInfo.getTopFolder()))
        {
            logWarning(this + ": Refusing to move to " + receivedInfo.getDisplayPath()
                + " - not inside its top folder");
            return null;
        }
        Folder topFolder = getTopFolder();
        String newLocation = receivedInfo.locationPath();
        Path newBase = topFolder != null && !newLocation.startsWith(currentInfo.locationPath() + '/')
            ? topFolder.resolveLocation(newLocation) : null;
        if (newBase != null && Files.exists(newBase)) {
            boolean mountedThere = newBase.toAbsolutePath().normalize()
                .equals(getLocalBase().toAbsolutePath().normalize());
            if (mountedThere || currentInfo.inheritsPermissions() || Files.notExists(getLocalBase())) {
                return takeOverLocation(topFolder, receivedInfo, newBase);
            }
            logWarning(this + ": Refusing to move onto an existing directory " + newBase + ", its data is still at "
                + getLocalBase());
            return null;
        }
        return move(newLocation, receivedInfo);
    }

    /**
     * PFC-3637: the data of a received move is at the new place already. The identity follows it verbatim, and the
     * folder - and every subfolder below it - is mounted where its location now points.
     */
    private Folder takeOverLocation(Folder topFolder, FolderInfo receivedInfo, Path newBase) {
        String oldLocation = currentInfo.locationPath();
        String newLocation = receivedInfo.locationPath();
        logInfo(this + ": " + newBase + " exists already, taking over the location " + newLocation);
        FolderRepository repository = getController().getFolderRepository();
        synchronized (topFolder.scanLock) {
        synchronized (scanLock) {
            Map<Folder, FolderInfo> nested = movedNested(topFolder, oldLocation, newLocation);
            updateInfo(receivedInfo);
            for (Map.Entry<Folder, FolderInfo> entry : nested.entrySet()) {
                entry.getKey().updateInfo(entry.getValue());
            }
            Folder rebased = repository.rebaseLocalFolder(this, newBase);
            rebaseNested(topFolder, nested.keySet());
            return rebased;
        }
        }
    }

    /** @param receivedInfo the identity to apply verbatim, {@code null} to derive a new version from the location */
    private Folder move(String newLocation, FolderInfo receivedInfo) {
        Reject.ifFalse(isSubFolder(), this + ": Only a subfolder can be moved");
        Reject.ifBlank(newLocation, "Location");

        Folder topFolder = getTopFolder();
        if (topFolder == null) {
            logWarning(this + ": Unable to move without its top folder present");
            return null;
        }
        String oldLocation = currentInfo.locationPath();
        if (newLocation.equals(oldLocation)) {
            return this;
        }
        // A folder cannot land inside itself - changeParent would happily build it, and the base dir
        // derived from the result cannot be resolved any more.
        if (newLocation.startsWith(oldLocation + '/')) {
            logWarning(this + ": Refusing to move into its own subtree: " + newLocation);
            return null;
        }
        // INT-1978: the new place is inside the top folder - not absolute, no '..', no link, not the system directory
        Path newBase = topFolder.resolveLocation(newLocation);
        if (newBase == null) {
            logWarning(this + ": Refusing to move to " + newLocation + " - not a place inside " + topFolder);
            return null;
        }
        if (Files.exists(newBase)) {
            logWarning(this + ": Refusing to move onto an existing directory " + newBase);
            return null;
        }

        /* PFC-3536: the scan lock of the top folder first, then this folder's own - the same order the
         * interruption uses. A scan of the top folder that commits while the directory is in flight
         * sees it as deleted and dissolves the share (unshareDeletedSubFolders), which takes the
         * permissions with it. */
        synchronized (topFolder.scanLock) {
        synchronized (scanLock) {
            FolderInfo before = currentInfo;
            Path oldBase = getLocalBase();
            FolderInfo newInfo = receivedInfo != null ? receivedInfo : atLocation(topFolder, currentInfo, newLocation);

            // The subfolders below travel with this one: their location is stored in TOP-folder
            // coordinates, so re-pointing only this folder leaves every nested one naming a path that
            // is gone. Collected before anything changes, rewritten outermost first.
            Map<Folder, FolderInfo> nested = movedNested(topFolder, oldLocation, newLocation);
            /* From here the data and the registration disagree until the folder is mounted again, and
             * the scan of the top folder must keep its hands off it (unshareSubFoldersIn). Released in the
             * finally below, on every path out. */
            FolderRepository repository = getController().getFolderRepository();
            repository.setMoving(currentInfo, true);
            for (Folder child : nested.keySet()) {
                repository.setMoving(child.getInfo(), true);
            }
            try {
                // Keep what they looked like - the rollback below must name the old place, not re-apply
                // the new one.
                Map<Folder, FolderInfo> nestedBefore = new LinkedHashMap<>();
                for (Folder child : nested.keySet()) {
                    nestedBefore.put(child, child.getInfo());
                }

                // The rows of an inheriting subfolder live in the database of whoever owns its place, under
                // the old path. They are re-addressed here, with their OIDs and versions - a rescan would
                // hand out new ones and every link into the subtree would die with the old rows.
                Collection<FileInfo> movedRows = moveRowsOf(topFolder, oldLocation, newLocation);

                updateInfo(newInfo);
                for (Map.Entry<Folder, FolderInfo> entry : nested.entrySet()) {
                    entry.getKey().updateInfo(entry.getValue());
                }

                // PFS-5976: the open index of a share below holds a file inside - Windows refuses the rename then
                for (Folder child : nested.keySet()) {
                    child.closeSearchIndex();
                }
                Folder moved = repository.moveLocalFolder(this, newBase, true);
                if (moved == null) {
                    logSevere(this + ": Move to " + newBase + " failed, restoring " + oldLocation);
                    rollBackMove(topFolder, before, oldBase, newLocation, nestedBefore, receivedInfo != null);
                    for (Folder child : nested.keySet()) {
                        child.initSearchIndex();
                    }
                    return null;
                }
                // PFS-5926: the nested ones moved with the directory, their base still names the old place
                int failed = rebaseNested(topFolder, nested.keySet());
                String summary = moved + ": Moved from " + oldLocation + " to " + newLocation + " - "
                    + movedRows.size() + " fileInfos re-addressed, " + (nested.size() - failed) + " of "
                    + nested.size() + " nested subfolder(s) rebased";
                if (failed > 0) {
                    logWarning(summary);
                } else {
                    logInfo(summary);
                }
                return moved;
            } finally {
                repository.setMoving(currentInfo, false);
                for (Folder child : nested.keySet()) {
                    repository.setMoving(child.getInfo(), false);
                }
            }
        }
        }
    }

    /**
     * The mounted subfolders below this one, with the {@link FolderInfo} each of them needs at the new
     * place. Their location is rewritten by prefix - the part below this folder does not change.
     */
    private Map<Folder, FolderInfo> movedNested(Folder topFolder, String oldLocation, String newLocation) {
        Map<Folder, FolderInfo> nested = new LinkedHashMap<>();
        for (Folder candidate : getController().getFolderRepository().getFolders(true)) {
            FolderInfo info = candidate.getInfo();
            if (candidate == this || !info.isSubFolder()
                || !topFolder.getInfo().equals(info.getTopFolder()))
            {
                continue;
            }
            String location = info.locationPath();
            if (location == null || !location.startsWith(oldLocation + '/')) {
                continue;
            }
            String moved = newLocation + location.substring(oldLocation.length());
            nested.put(candidate, atLocation(topFolder, info, moved));
        }
        return nested;
    }

    /**
     * Mounts the nested subfolders of a moved one at the place their location names now.
     *
     * @return how many could not be rebased - those are unmounted
     */
    private int rebaseNested(Folder topFolder, Collection<Folder> nested) {
        FolderRepository repository = getController().getFolderRepository();
        int failed = 0;
        for (Folder child : rebaseOrder(nested)) {
            Path childBase = topFolder.getLocalBase().resolve(child.getInfo().locationPath());
            try {
                repository.rebaseLocalFolder(child, childBase);
            } catch (RuntimeException e) {
                // PFS-5976: one that fails must not leave the others behind. Unmounted, it mounts again from
                // its new location, which the caller stores - its barrier guards the new place meanwhile.
                failed++;
                logWarning(child + ": Unable to rebase to " + childBase + ", unmounting it. " + e, e);
                if (repository.getFolder(child.getInfo()) != null) {
                    repository.removeFolder(child, false);
                }
                if (!child.getInfo().inheritsPermissions()) {
                    repository.seedInterruptedSubFolders(Collections.singletonMap(child.getInfo(), childBase));
                }
            }
        }
        return failed;
    }

    /**
     * PFS-5976: the folders with a database of their own first, then the inheriting ones - each in order of depth.
     * An inheriting one reads the fileInfos of the interrupted one above it while it is built, and those must
     * already be at the new place; the same holds for an interrupted one inside another.
     */
    private static List<Folder> rebaseOrder(Collection<Folder> folders) {
        List<Folder> ordered = new ArrayList<>(folders);
        ordered.sort(Comparator.comparing((Folder f) -> f.getInfo().inheritsPermissions())
            .thenComparingInt(f -> f.getInfo().locationDepth()));
        return ordered;
    }

    /**
     * PFC-3637: puts a move back whose directory did not move. A refused move leaves this folder mounted where it was;
     * one that failed on disk has mounted it again already - under the new identity, at the place that names - and
     * that instance is the one put back, at its old base. The fileInfos re-addressed before go back first, while this
     * instance still names the new place.
     */
    private void rollBackMove(Folder topFolder, FolderInfo before, Path oldBase, String newLocation,
        Map<Folder, FolderInfo> nestedBefore, boolean received)
    {
        String oldLocation = before.locationPath();
        moveRowsOf(topFolder, newLocation, oldLocation);
        FolderRepository repository = getController().getFolderRepository();
        Folder mounted = repository.getFolder(before);
        Folder restored = mounted != null ? mounted : this;
        if (received) {
            restored.restoreReceived(before, nestedBefore);
        } else {
            restored.restoreLocation(topFolder, oldLocation, nestedBefore);
        }
        if (mounted == null || mounted.getLocalBase().equals(oldBase) || !Files.isDirectory(oldBase)) {
            return;
        }
        Path stray = mounted.getLocalBase();
        repository.rebaseLocalFolder(mounted, oldBase);
        // The remount created the new place - nothing but its system directory is in it
        try (Stream<Path> entries = Files.list(stray)) {
            if (entries.allMatch(entry -> entry.getFileName().toString().equals(Constants.POWERFOLDER_SYSTEM_SUBDIR))) {
                PathUtils.recursiveDelete(stray);
            }
        } catch (IOException e) {
            logWarning(stray + ": Unable to remove after the failed move. " + e);
        }
    }

    /**
     * Re-addresses the rows of this subfolder's subtree in the database that owns them, keeping their
     * identity: same OID, same content, one version further. An interrupted subfolder owns its rows in
     * its own coordinates - they are location-independent and nothing is done here.
     *
     * @return the rows written at the new location, empty when there was nothing to re-address
     */
    private Collection<FileInfo> moveRowsOf(Folder topFolder, String oldLocation, String newLocation) {
        if (!currentInfo.inheritsPermissions()) {
            return Collections.emptyList();
        }
        Folder owner = ownerOfLocation(topFolder, oldLocation);
        Collection<FileInfo> rows = collectLocalRows(owner, true);
        if (rows.isEmpty()) {
            return rows;
        }
        List<FileInfo> movedRows = new ArrayList<>(rows.size());
        List<FileInfo> removed = new ArrayList<>(rows.size());
        for (FileInfo row : rows) {
            removed.add(row);
            if (row.isDeleted()) {
                // PFS-5976: a deletion is not re-addressed - written as an existing file, it came back to life
                continue;
            }
            String name = newLocation + row.getRelativeName().substring(oldLocation.length());
            movedRows.add(FileInfoFactory.unmarshallExistingFile(topFolder.getInfo(), name, row.getOID(),
                row.getSize(), row.getModifiedBy(), row.getModifiedByAccount(), row.getModifiedDate(),
                row.getVersion() + 1, row.getHashes(), row.isDiretory(), row.getTags()));
        }
        Folder newOwner = ownerOfLocation(topFolder, newLocation);
        newOwner.getDAO().store(null, inCoordinatesOf(newOwner, topFolder, movedRows));
        for (FileInfo row : inCoordinatesOf(owner, topFolder, removed)) {
            owner.getDAO().delete(null, row);
        }
        owner.setDBDirty();
        newOwner.setDBDirty();
        return movedRows;
    }

    /**
     * The folder whose database holds the rows of {@code location} - the top folder, or the innermost
     * interrupted subfolder standing above it (PFS-5767).
     */
    private Folder ownerOfLocation(Folder topFolder, String location) {
        FolderInfo enclosing = FolderInfo.findEnclosingInterruptedSubFolder(topFolder.getInfo(),
            location);
        if (enclosing == null || enclosing.equals(currentInfo)) {
            return topFolder;
        }
        Folder enclosingFolder = getController().getFolderRepository().getFolder(enclosing);
        return enclosingFolder != null ? enclosingFolder : topFolder;
    }

    /** Maps rows given in top-folder coordinates into the coordinates of the folder that stores them. */
    private List<FileInfo> inCoordinatesOf(Folder owner, Folder topFolder, List<FileInfo> topRows) {
        if (owner == topFolder) {
            return topRows;
        }
        List<FileInfo> mapped = new ArrayList<>(topRows.size());
        for (FileInfo row : topRows) {
            mapped.add(FileInfoFactory.mapToSubFolder(row, owner.getInfo()));
        }
        return mapped;
    }

    /**
     * Puts the identity back after a refused move of this node's own. The old location is applied as a NEW version -
     * never the old instance: a lower version is dropped by the DAOs and ignored by peers. A received move is put back
     * by {@link #restoreReceived} instead.
     */
    private void restoreLocation(Folder topFolder, String oldLocation, Map<Folder, FolderInfo> nestedBefore) {
        updateInfo(atLocation(topFolder, currentInfo, oldLocation));
        for (Map.Entry<Folder, FolderInfo> entry : nestedBefore.entrySet()) {
            Folder child = entry.getKey();
            child.updateInfo(atLocation(topFolder, child.getInfo(), entry.getValue().locationPath()));
        }
    }

    /**
     * PFC-3637: puts a received move back that failed - the identities as they were, verbatim. The lower version is
     * intended: one raised here answered the server with a higher one and pushed the folder back, while the version
     * as it was takes the next move the server sends.
     */
    private void restoreReceived(FolderInfo before, Map<Folder, FolderInfo> nestedBefore) {
        logInfo(this + ": Received move failed, back to " + before + " with " + nestedBefore.size()
            + " nested subfolder(s)");
        applyInfo(before);
        for (Map.Entry<Folder, FolderInfo> entry : nestedBefore.entrySet()) {
            entry.getKey().applyInfo(entry.getValue());
        }
    }

    /**
     * The given folder info re-pointed at {@code location}, as a new version. PFS-5976: also for a subfolder that is
     * not mounted and moves in the database alone.
     */
    public static FolderInfo atLocation(Folder topFolder, FolderInfo info, String location) {
        String parentPath = FileInfo.parentOfRelativeName(location);
        DirectoryInfo parent = FileInfoFactory.lookupDirectory(topFolder.getInfo(), parentPath);
        String name = parentPath.isEmpty() ? location : location.substring(parentPath.length() + 1);
        return FolderInfoFactory.move(info, parent, name);
    }

    /**
     * PFC-3543 / PFC-3565: Interrupts or restores the permission inheritance of this
     * subfolder and migrates its FileInfo database accordingly. Must be called on the
     * subfolder itself. The repository is the authority for the index; this method asks it
     * to refresh so the scan/watcher/store guards match the new state before any file moves.
     * <p>
     * On interruption ({@code inherits == false}) the subfolder switches from the shared top
     * DAO to its own {@link FileInfoDAOHashMapImpl}. The subtree's FileInfos are copied from
     * the top folder's database into the subfolder's own database (mapped to the subfolder)
     * and then raw-removed from the top - a removal that does NOT mark them deleted and does
     * NOT propagate a deletion to peers. This keeps the interrupted subtree out of the top
     * folder's data (isolation / security) while preserving every FileInfo version.
     * <p>
     * On restore ({@code inherits == true}) the reverse happens: the subfolder's own FileInfos
     * are mapped back to the top folder, stored in the top database, and the subfolder switches
     * back to the shared top DAO. Only the local (own) domain is migrated here; remote peers
     * re-synchronize their per-member state through the regular folder-list exchange after the
     * protocol renegotiates.
     *
     * @param inherits {@code true} to restore inheritance, {@code false} to interrupt it
     */
    public void setInheritsPermissions(boolean inherits) {
        Reject.ifFalse(isSubFolder(), this + ": inheritsPermissions can only be changed on a subfolder");
        FolderInfo newInfo = FolderInfoFactory.changeInheritsPermissions(currentInfo, inherits);
        if (newInfo == currentInfo) {
            // No change - nothing to migrate.
            return;
        }
        /* PFC-3536: the scan lock of the TOP folder, before this folder's own. A scan runs on the top
         * folder and takes that lock for the whole walk, so this is what makes an interruption and a
         * scan of the same tree mutually exclusive - without it they interleaved: the scan took its
         * set of expected rows before the split, skipped the directory after it, and reported every
         * row that had moved as deleted. The order is top first, then this folder, the same order the
         * dissolving from a scan result already uses (commitScanResult -> unshare). No top folder
         * present means no scan to exclude - lock nothing then, rather than special-case the body.
         * <p>
         * A bulk operation that interrupts thousands of directories does not want to wait for a scan
         * on every one of them: it puts the folder on the manual sync profile for its duration, which
         * is what the migration run does (MigrationEngine#runSite, as the file phase already did). */
        Folder topFolderForScan = getTopFolder();
        Object scanLockOfTopFolder = topFolderForScan != null && topFolderForScan != this
            ? topFolderForScan.scanLock : new Object();
        synchronized (scanLockOfTopFolder) {
        synchronized (scanLock) {
            Folder topFolder = getTopFolder();
            if (topFolder == null) {
                // No top folder present here: the subfolder already uses its own fallback DAO,
                // there is nothing to migrate. Just flip the flag and refresh the index.
                logWarning(this + ": Changing inheritsPermissions to " + inherits
                    + " without top folder present - no database migration");
                updateInfo(newInfo);
                getController().getFolderRepository().refreshInterruptedSubFolders();
                return;
            }

            /* Snapshot the rows to migrate from the CURRENT database, before switching DAOs. Restore
             * reads this subfolder's own database - all its rows are the subtree. Interrupt reads the
             * folder that OWNS my location today: the top folder in the plain case, and the innermost
             * barrier still standing above me when interruptions nest (PFS-5767). Reading the top
             * folder there found nothing, so the content stayed behind that barrier while my own
             * database came up empty - the mirror image of what the restore had to learn. */
            Folder source = topFolder;
            if (!inherits) {
                FolderInfo enclosing = FolderInfo.findEnclosingInterruptedSubFolder(
                    topFolder.getInfo(), currentInfo.locationPath());
                if (enclosing != null && !enclosing.equals(currentInfo)) {
                    Folder enclosingFolder = getController().getFolderRepository().getFolder(enclosing);
                    if (enclosingFolder != null) {
                        source = enclosingFolder;
                    }
                }
            }
            Collection<FileInfo> toMigrate = inherits
                ? collectLocalRows(this, false)
                : collectLocalRows(source, true);

            if (!inherits) {
                /* PFS-5306: last chance to save the tags of the directory this folder occupies - its
                 * row is about to leave the top folder and is not representable in this folder's own
                 * coordinates (blank name), so nothing would carry them. Tagging travels onto the
                 * FolderInfo, where the tags of an interrupted subfolder belong. */
                // PFS-5911: always - the copy the FolderInfo got when shared is stale, the directory led until now
                FileInfo baseDirectory = baseDirectoryIn(toMigrate);
                if (baseDirectory != null) {
                    newInfo = FolderInfoFactory.changeTags(newInfo, baseDirectory.getTags());
                }
            }

            updateInfo(newInfo);
            getController().getFolderRepository().refreshInterruptedSubFolders();
            initFileInfoDAO();
            // PFC-3633: the archiver of the state being left - a restore moves its versions out of it.
            FileArchiver archiverBefore = getFileArchiver();
            initFileArchiver(getFileArchiver().getVersionsPerFile());

            int dirCount = 0;
            for (FileInfo row : toMigrate) {
                if (row.isDiretory()) {
                    dirCount++;
                }
            }
            int fileCount = toMigrate.size() - dirCount;
            if (inherits) {
                /* Restore: hand the rows to the folder that OWNS this location now. That is the top
                 * folder in the plain case - but with nested interruptions (PFS-5767) it is the
                 * innermost barrier still standing above me. Handing everything to the top folder put
                 * the rows behind that barrier, where nobody reads them: a path below it resolves to
                 * the barrier and asks ITS database, so the restored content was invisible although it
                 * sat on disk. My own flag is already flipped above, so the lookup cannot answer with
                 * me. */
                Folder owner = topFolder;
                FolderInfo enclosing = FolderInfo.findEnclosingInterruptedSubFolder(
                    topFolder.getInfo(), currentInfo.locationPath());
                if (enclosing != null && !enclosing.equals(currentInfo)) {
                    Folder enclosingFolder = getController().getFolderRepository().getFolder(enclosing);
                    if (enclosingFolder != null) {
                        owner = enclosingFolder;
                    }
                }
                List<FileInfo> topInfos = new ArrayList<>(toMigrate.size() + 1);
                for (FileInfo subInfo : toMigrate) {
                    topInfos.add(FileInfoFactory.mapToTopFolder(subInfo));
                }
                /* The interruption did not migrate the subfolder's root row - in the subfolder's own
                 * coordinates it is not representable - so nothing maps back to the directory the
                 * subfolder occupied in the top folder. Recreate it from disk, the way a scan would:
                 * without it the parent has no row for that directory until the next scan, and
                 * everything that resolves a directory by its row (unshare, versions, links) fails in
                 * the meantime. */
                topInfos.add(buildBaseDirectoryInfo(topFolder, currentInfo.getVersion(), currentInfo.getTags()));

                List<FileInfo> ownerInfos = topInfos;
                if (owner != topFolder) {
                    // The rows are in top-folder coordinates; the owner keeps its own.
                    ownerInfos = new ArrayList<>(topInfos.size());
                    for (FileInfo topInfo : topInfos) {
                        ownerInfos.add(FileInfoFactory.mapToSubFolder(topInfo, owner.getInfo()));
                    }
                }
                owner.getDAO().store(null, ownerInfos);
                owner.setDBDirty();
                /* PFC-3633: the versions archived while this folder owned its content go with the rows -
                 * the owner's archive is the one its proxy reads from now. */
                archiverBefore.moveVersions("", owner.getFileArchiver(), pathIn(owner));
                /* PFC-3632: the rows are the owner's again, so its index takes them and this folder's own
                 * index has no purpose left. The raw DAO store above does not index. */
                dropSearchIndex();
                if (owner.searchIndexManager != null) {
                    owner.searchIndexManager.indexFiles(ownerInfos);
                }
                logInfo(this + ": Restored permission inheritance, merged its own database back into "
                    + owner + " - migrated " + fileCount + " files and " + dirCount + " directories");
                recalculateStatisticsAfterMigration(owner);
            } else {
                // Interrupt: move rows from the top database into the subfolder's own database,
                // then raw-remove them from the top (no deletion is propagated to peers).
                List<FileInfo> subInfos = new ArrayList<>(toMigrate.size());
                for (FileInfo topInfo : toMigrate) {
                    FileInfo subInfo = FileInfoFactory.mapToSubFolder(topInfo, currentInfo);
                    if (subInfo.isBaseDirectory()) {
                        /* This row IS the subfolder's root. In the subfolder's own coordinates its name
                         * is blank, which no stored row may be (FileInfo.validate) - the mapping can
                         * only produce a size-less lookup instance, and storing that poisons every
                         * later read of it (the JSON layer unboxes getSize()). The base directory needs
                         * no row anyway: it is implied by the folder itself. It still disappears from
                         * the TOP database below, which is the point of PFC-3575. */
                        continue;
                    }
                    subInfos.add(subInfo);
                }
                getDAO().store(null, subInfos);
                for (FileInfo topInfo : toMigrate) {
                    // The rows are in top-folder coordinates; the source keeps its own.
                    source.getDAO().delete(null, source == topFolder ? topInfo
                        : FileInfoFactory.mapToSubFolder(topInfo, source.getInfo()));
                }
                source.setDBDirty();
                setDBDirty();
                /* PFC-3633: the versions archived so far sit in the source's archive under this folder's
                 * path. The own archiver does not look there, so they come along - otherwise the version
                 * history of every file below is empty until the inheritance is restored. */
                source.getFileArchiver().moveVersions(pathIn(source), getFileArchiver(), "");
                /* PFC-3632: this folder owns its rows now, so it gets an index of its own (initSearchIndex
                 * refused one while it inherited) and the source's index lets go of them - the raw DAO
                 * delete above does not touch the index, and both indexes answering would be the very
                 * duplication this is about. */
                if (source.searchIndexManager != null) {
                    List<FileInfo> sourceRows = new ArrayList<>(toMigrate.size());
                    for (FileInfo topInfo : toMigrate) {
                        sourceRows.add(source == topFolder ? topInfo
                            : FileInfoFactory.mapToSubFolder(topInfo, source.getInfo()));
                    }
                    source.searchIndexManager.purgeFiles(sourceRows);
                }
                initSearchIndex();
                logInfo(this + ": Interrupted permission inheritance, split off from " + source
                    + " into its own database - migrated " + fileCount + " files and " + dirCount + " directories");
                recalculateStatisticsAfterMigration(source);
            }
        }
        /* After the rows have moved, not before: the subfolders below borrow the database this folder
           just gained or gave up, and they were wired to the one it had when they were built. */
        rewireInheritingSubFoldersBelow();
        } // scanLockOfTopFolder
    }

    /**
     * PFS-5881: points the subfolders below this one at the database they now borrow.
     * <p>
     * A subfolder that inherits has none of its own and borrows the one of the innermost interrupted
     * folder above it, chosen when it was built. Interrupting or restoring this folder changes who
     * that is for everything below - and nothing looked again, so those subfolders kept writing to the
     * database they were wired to while every reader of their paths asked the new one.
     */
    private void rewireInheritingSubFoldersBelow() {
        String barrier = currentInfo.locationPath();
        FolderInfo top = currentInfo.isSubFolder() ? currentInfo.getTopFolder() : currentInfo;

        if (barrier == null || top == null) {
            return;
        }
        for (Folder candidate : getController().getFolderRepository().getFolders()) {
            FolderInfo info = candidate.getInfo();

            if (candidate == this || !info.isSubFolder() || !info.inheritsPermissions()
                || !top.equals(info.getTopFolder()))
            {
                continue;
            }
            String location = info.locationPath();

            if (location != null && location.startsWith(barrier + '/')) {
                logFine(candidate + ": re-reading which database holds its rows, " + this
                    + " changed its inheritance");
                candidate.initFileInfoDAO();
            }
        }
    }

    /**
     * PFS-5867: The rows changed owner without a scan and without a file event - the raw DAO store and
     * delete above say nothing to anyone, deliberately, so that no deletion travels to the peers. The
     * statistics on both sides of the barrier would keep the numbers of the state before: the folder
     * that gave the rows away still counts their bytes, the one that received them does not count them
     * yet. Everything that reads a folder's size reads those numbers - the folder listing, and the
     * quota the owner is charged, which is summed per folder and would count the same bytes twice.
     * <p>
     * Every folder whose view of the content changed is recalculated: this one, the folder the rows
     * came from or went to, and the inheriting subfolders in between, which see the content through
     * the database that just changed.
     *
     * @param counterpart the folder this one exchanged its rows with
     */
    private void recalculateStatisticsAfterMigration(Folder counterpart) {
        getStatistic().scheduleCalculate();
        if (counterpart != null && counterpart != this) {
            counterpart.getStatistic().scheduleCalculate();
        }
        Folder topFolder = getTopFolder();
        String myLocation = currentInfo.locationPath();
        if (topFolder == null || myLocation == null) {
            return;
        }
        for (Folder other : getController().getFolderRepository().getFolders()) {
            if (other == this || other == counterpart) {
                continue;
            }
            FolderInfo otherInfo = other.getInfo();
            if (!otherInfo.isSubFolder()
                || !topFolder.getInfo().equals(otherInfo.getTopFolder()))
            {
                continue;
            }
            String otherLocation = otherInfo.locationPath();
            if (otherLocation != null && myLocation.startsWith(otherLocation + "/")) {
                other.getStatistic().scheduleCalculate();
            }
        }
    }

    /**
     * PFC-3633: This subfolder's location relative to {@code container} - the top folder, or an
     * enclosing interrupted subfolder when interruptions nest (PFS-5767). That is where its rows and
     * its archived versions live inside the container.
     */
    private String pathIn(Folder container) {
        String location = currentInfo.getLocation().getRelativeName();
        Folder topFolder = getTopFolder();
        if (topFolder == null || container == topFolder) {
            return location;
        }
        String inContainer = FolderInfo.relativeNameIn(container.getInfo(), topFolder.getInfo(), location);
        return inContainer != null ? inContainer : location;
    }

    /**
     * PFS-5306 / PFC-3543: This subfolder's base directory in the coordinates of its TOP folder - the
     * directory it occupies there, built from what the FOLDER knows, since it carried that directory's
     * tags and version while it was one. Needed whenever the folder hands the directory back: a
     * restored inheritance (the interruption migrated the row away) and unsharing (the folder object
     * goes away). The counterpart inside this folder is {@link #getBaseDirectoryInfo()}.
     * <p>
     * The version only ever moves forward. It does not matter whether content or metadata changed -
     * what matters is that the direction is unambiguous, so "which copy is newer" stays decidable
     * ({@link FileInfo#isNewerThan}). A row already present therefore never loses its place either.
     *
     * @param topFolder  the top folder the row belongs into
     * @param minVersion the version this step justifies - the result is at least this, and at least
     *                   the version of a row already present
     * @param tags       the tags of the directory - PFS-5911: from wherever they led until now
     */
    private FileInfo buildBaseDirectoryInfo(Folder topFolder, int minVersion, String tags) {
        DirectoryInfo location = currentInfo.getLocation();
        FileInfo present = topFolder.getFile(
            FileInfoFactory.lookupDirectory(topFolder.getInfo(), location.getRelativeName()));
        Date modified = new Date(0);
        try {
            modified = new Date(Files.getLastModifiedTime(getLocalBase()).toMillis());
        } catch (IOException e) {
            logFine(this + ": Unable to read the modification date of " + getLocalBase()
                + " - writing its directory row with the epoch. " + e);
        }
        return FileInfoFactory.unmarshallExistingFile(topFolder.getInfo(), location.getRelativeName(),
            present != null ? present.getOID() : null, 0L, getMySelf().getInfo(),
            getController().getMySelf().getAccountInfo(), modified,
            Math.max(minVersion, present != null ? present.getVersion() : 0), null, true, tags);
    }

    /**
     * PFS-5306: The directory that IS this subfolder - the one it occupies in the top folder, named by its location.
     *
     * @param topRows the rows about to be migrated out of the top folder, in top coordinates
     * @return the directory, {@code null} when absent
     */
    private FileInfo baseDirectoryIn(Collection<FileInfo> topRows) {
        DirectoryInfo location = currentInfo.getLocation();
        if (location == null) {
            return null;
        }
        for (FileInfo row : topRows) {
            if (row.isDiretory() && location.getRelativeName().equals(row.getRelativeName())) {
                return row;
            }
        }
        return null;
    }

    /**
     * PFC-3543: Collects the local-domain files and directories to migrate on an
     * interrupt / restore of this subfolder.
     *
     * @param source      the database to read from (the top folder's DAO on interrupt, this
     *                    subfolder's own DAO on restore)
     * @param onlySubtree {@code true} to keep only rows below this subfolder's location (top
     *                    DAO case); {@code false} to keep all local rows (own DAO case)
     * @return the FileInfos and DirectoryInfos to migrate
     */
    /**
     * The rows to hand over, read from {@code source}.
     * <p>
     * PFC-3543: the directory node that IS the subfolder root stays in the top folder so the subfolder
     * remains listed/navigable there; only its CONTENTS are isolated. {@code isInsideSubFolder()}
     * excludes that exact root node ({@code isInSubFolder} would match it via startsWith).
     *
     * @param source      the folder whose database is read
     * @param onlySubtree {@code true} for an interruption: only my subtree, in TOP-folder coordinates -
     *                    the source may be a barrier above me and then answers in its own. {@code false}
     *                    for a restore: my own rows, in my own coordinates, all of them
     */
    private Collection<FileInfo> collectLocalRows(Folder source, boolean onlySubtree) {
        // Nothing of the system directory is content a migration may carry - it once took a search index and the
        // database of a meta folder over as files (namesSystemSubDir).
        boolean fromSubFolder = onlySubtree && source.getInfo().isSubFolder();
        List<FileInfo> rows = new ArrayList<>();
        for (FileInfo fInfo : source.getDAO().findAllFiles(null)) {
            FileInfo row = fromSubFolder ? FileInfoFactory.mapToTopFolder(fInfo) : fInfo;
            if ((!onlySubtree || row.isInsideSubFolder(currentInfo)) && !namesSystemSubDir(row)) {
                rows.add(row);
            }
        }
        for (DirectoryInfo dInfo : source.getDAO().findAllDirectories(null)) {
            FileInfo row = fromSubFolder ? FileInfoFactory.mapToTopFolder(dInfo) : dInfo;
            if ((!onlySubtree || row.isInsideSubFolder(currentInfo)) && !namesSystemSubDir(row)) {
                rows.add(row);
            }
        }
        return rows;
    }

    private void initFileArchiver(int versions) {
        if (currentInfo.isTopFolder() || !currentInfo.inheritsPermissions()) {
            archiver = ArchiveMode.FULL_BACKUP.getInstance(this);
        } else {
            Folder topFolder = getTopFolder();
            if (topFolder != null) {
                archiver = new SubFolderFileArchiverProxy(
                    (FileArchiverImpl) topFolder.getFileArchiver(), currentInfo);
                logFine(this + ": Using archiver of topfolder " + topFolder);
            } else {
                logWarning(this + ": Using own fallback archiver for subfolder. Parent folder not here.");
                archiver = ArchiveMode.FULL_BACKUP.getInstance(this);
            }
        }
        archiver.setVersionsPerFile(versions);
    }

    /**
     * INT-1990: The folder database holds FileInfos, MemberInfos, a list and a date - nothing else is read. A FileInfo
     * of a server may hold its account under the class name of earlier versions.
     */
    static final Set<String> DB_CLASSES = FileInfo.fileClasses();

    /**
     * Loads the folder database from disk
     *
     * @param dbFile
     *            the file to load as db file
     * @return true if succeeded
     */
    // @SuppressWarnings("unchecked")
    @SuppressWarnings({"unchecked"})
    private boolean loadFolderDB(Path dbFile) {
        synchronized (scanLock) {
            if (Files.notExists(dbFile)) {
                logFine(this + ": Database file not found: "
                    + dbFile.toAbsolutePath());
                return false;
            }
            try (ObjectInputStream in = LookAheadObjectInputStream.openFile(dbFile, DB_CLASSES)) {
                // load files and scan in

                FileInfo[] files = (FileInfo[]) in.readObject();
                synchronized (dbAccessLock) {
                    for (int i = 0; i < files.length; i++) {
                        FileInfo fInfo = files[i];
                        files[i] = correctFolderInfo(fInfo);
                        if (fInfo != files[i]) {
                            // Instance has changes.
                            setDBDirty();
                        }
                    }
                    // Help with initial capacity info.
                    dao.deleteDomain(null, files.length);
                    dao.store(null, files);
                }

                // Ok has own database
                isDAOpopulated = true;

                // read them always ..
                MemberInfo[] members1 = (MemberInfo[]) in.readObject();
                // Do not load members
                logFiner("Loading " + members1.length + " members");
                for (MemberInfo memberInfo : members1) {
                    Member member = memberInfo.getNode(getController(), true);
                    if (member.isMySelf()) {
                        continue;
                    }
                    boolean serverOfOwnCluster = member.isServer()
                            && !getController().getOSClient().isClusterServer(member)
                            && !getController().getOSClient().isFederatedServer(member);
                    if (member.isConnected() && serverOfOwnCluster) {
                        // PFS-1144: May not actually member anymore in cluster
                        // setup. NEVER Ever join any server into a folder which is
                        // actually connected already.
                        if (!members.containsKey(member)) {
                            logFine("(I) Not joining connected server "
                                + member.getNick() + " into folder "
                                + getName());
                        }
                        continue;
                    }
                    join0(member, !getController().isStarted());
                }

                // Send filelist to connected members
                for (Member member : getConnectedMembers()) {
                    if (member.getPeer() instanceof D2DSocketConnectionHandler) {
                        continue;
                    }
                    if (hasReadPermission(member)) {
                        member.sendMessagesAsynchron(FileList.create(this,
                            supportExternalizable(member)));
                    } else {
                        if (isFine()) {
                            logFine("Creating empty FileList for " +
                                    currentInfo + " to send to " + member +
                                    " while loading folder db.", new StackDump());
                        }
                        member.sendMessagesAsynchron(FileList.createEmpty(
                            currentInfo, supportExternalizable(member)));
                    }
                }

                // Old blacklist explicit items.
                // Now disused, but maintained for backward compatability.
                try {
                    Object object = in.readObject();
                    for (FileInfo info : (Collection<FileInfo>) object) {
                        diskItemFilter.addPattern(info.getRelativeName());
                        if (isFiner()) {
                            logFiner("ignore@" + info.getRelativeName());
                        }
                    }
                } catch (EOFException e) {
                    logFiner("No ignore list");
                } catch (Exception e) {
                    logSevere("read ignore error: " + this + e.getMessage(), e);
                } catch (OutOfMemoryError e) {
                    logWarning("Read ignore error: " + this + " on " + dbFile
                        + ": " + e.getMessage());
                }

                try {
                    Object object = in.readObject();
                    if (object instanceof Date) {
                        lastScan = (Date) object;
                        if (isFiner()) {
                            logFiner("lastScan " + lastScan);
                        }
                    }
                } catch (EOFException e) {
                    // ignore nothing available for ignore
                    logFine("No last scan date");
                } catch (Exception e) {
                    logSevere("read ignore error: " + this + e.getMessage(), e);
                }

                logFine("Loaded folder database (" + files.length
                    + " files) from " + dbFile.toAbsolutePath());
            } catch (Exception e) {
                logWarning(this + ": Unable to read database file: "
                    + dbFile.toAbsolutePath() + ". " + e);
                logFiner(e);
                return false;
            }
        }

        return true;
    }

    /**
     * Loads the metadata information of this folder. Folder database, ignore
     * patterns and last synchronized date.
     */
    private void loadMetadata() {
        loadFolderDB();
        loadLastSyncDate();
        diskItemFilter.loadPatternsFrom(getSystemSubDir0().resolve(
            DiskItemFilter.PATTERNS_FILENAME), false);
    }

    /**
     * Loads the folder db from disk
     */
    private void loadFolderDB() {
        if (getDAO() instanceof SubFolderFileInfoDAOProxy) {
            return;
        }

        if (loadFolderDB(getSystemSubDir0().resolve(Constants.DB_FILENAME))) {
            return;
        }

        if (loadFolderDB(getSystemSubDir0().resolve(
            Constants.DB_BACKUP_FILENAME)))
        {
            return;
        }

        if (isFine()) {
            logFine(this + ": Unable to read folder db, even from backup. Maybe new folder?");
        }
    }

    /**
     * Shuts down the folder
     */
    public void shutdown() {
        if (isFine()) {
            logFine("Shutting down " + this);
        }
        shutdown = true;
         if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
            searchIndexManager.shutdown();
        }
        if (ConfigurationEntry.FOLDER_WATCHER_ENABLED.getValueBoolean(getController())) {
            watcher.remove();
        }
        if (dirty) {
            persist();
        }
        if (diskItemFilter.isDirty() && !checkIfDeviceDisconnected()) {
            diskItemFilter.savePatternsTo(getSystemSubDir().resolve(
                DiskItemFilter.PATTERNS_FILENAME), true);
            savePatternsToMetaFolder();
        }
        getController().removeScheduled(persister);
        getController().removeScheduled(persisterFuture);
        dao.stop();
        removeAllListeners();
        ListenerSupportFactory.removeAllListeners(folderListenerSupport);
        ListenerSupportFactory
            .removeAllListeners(folderMembershipListenerSupport);
        diskItemFilter.removeAllListener();
    }

    /**
     * This is the date that the folder last 100% synced with other members. It
     * may be null if never synchronized externally.
     *
     * @return the last sync date.
     */
    public Date getLastSyncDate() {
        return lastSyncDate;
    }

    /**
     * Stores the current file-database to disk
     */
    private synchronized boolean storeFolderDB() {

        Path dbTempFile = getSystemSubDir().resolve(
            Constants.DB_FILENAME +
                PathUtils.removeInvalidFilenameChars(getController().getMySelf().getId()) + ".writing");

        try {
            Waiter w = new Waiter(5000);
            while (Files.exists(dbTempFile) && !w.isTimeout()) {
                Files.delete(dbTempFile);
                boolean exists = Files.exists(dbTempFile);
                logInfo("Deleted existing DB tmp file " + dbTempFile + " for folder " + this.getName() + "/" +
                    getId() + ". Deleted? " + exists);
                if (exists) {
                    w.waitABit();
                }
            }

            Path dbFileBackup = getSystemSubDir().
                resolve(Constants.DB_BACKUP_FILENAME);
            Files.deleteIfExists(dbFileBackup);

        } catch (IOException ioe) {
            logWarning("Unable to delete DB- file backup/temp file from folder: " + this.getName() + "/" +
                System.identityHashCode(this) + ". Reason: " + ioe);
        }

        Path dbFile = getSystemSubDir().resolve(Constants.DB_FILENAME);

        try {
            FileInfo[] diskItems;
            synchronized (dbAccessLock) {

                Collection<FileInfo> files = dao.findAllFiles(null);
                Collection<DirectoryInfo> dirs = dao.findAllDirectories(null);

                diskItems = new FileInfo[files.size() + dirs.size()];

                int i = 0;
                for (FileInfo fileInfo : files) {
                    diskItems[i] = fileInfo;
                    i++;
                }

                for (DirectoryInfo dirInfo : dirs) {
                    diskItems[i] = dirInfo;
                    i++;
                }
            }

            try {
                Files.createFile(dbTempFile);
            } catch (IOException ioe) {
                logWarning("Failed to create temp database file " + dbTempFile + " for folder: " +
                    this.getName() + "/" + System.identityHashCode(this) + ". Reason: " + ioe);
                return false;
            }

            try (ObjectOutputStream oOut = new ObjectOutputStream(Files.newOutputStream(dbTempFile))) {
                // Store files
                oOut.writeObject(diskItems);
                // Store members
                oOut.writeObject(Convert.asMemberInfos(getMembersAsCollection()
                    .toArray(new Member[0])));
                // Old blacklist. Maintained for backward serialization
                // compatibility. Do not remove.
                oOut.writeObject(new ArrayList<FileInfo>());

                if (lastScan == null) {
                    if (isFiner()) {
                        logFiner("write default time: " + new Date());
                    }
                    oOut.writeObject(new Date());
                } else {
                    if (isFiner()) {
                        logFiner("write lastScan: " + lastScan);
                    }
                    oOut.writeObject(lastScan);
                }
            }

            // Put in the right place:
            boolean copy = true;
            if (Files.exists(dbFile)) {
                try {
                    Files.delete(dbFile);
                    Files.move(dbTempFile, dbFile);
                    copy = false;
                } catch (IOException e) {
                    // Try to copy instead
                    copy = true;
                }
            }
            if (copy) {
                try {
                    PathUtils.copyFile(dbTempFile, dbFile);
                    Files.deleteIfExists(dbTempFile);
                } catch (IOException e) {
                    logWarning("Failed to copy database file: " + dbFile
                        + ", temp file: " + dbTempFile + " for folder " + this.getName() + "/" +
                        System.identityHashCode(this));
                    return false;
                }
            }

            if (isFine()) {
                logFine(this + ": Successfully wrote folder database file ("
                    + diskItems.length + " disk items)");
            }

            return true;
        } catch (IOException e) {
            // TODO: if something failed shoudn't we try to restore the
            // backup (if backup exists and bd file not after this?
            logWarning(this + ": Unable to write database file "
                + dbFile.toAbsolutePath() + " for folder " + this.getName() + "/" + System.identityHashCode(this));
            logFiner(e);
            return false;
        }
    }

    private boolean maintainFolderDBrequired() {
        if (lastDBMaintenance == null) {
            return true;
        }
        return lastDBMaintenance.getTime()
            + ConfigurationEntry.DB_MAINTENANCE_SECONDS
                .getValueInt(getController()) * 1000L < System
            .currentTimeMillis();
    }

    /**
     * Creates a list of fileinfos of deleted files that are old than the
     * configured max age. These files do not get written to the DB. So files
     * deleted long ago do not stay in DB for ever.
     * <p>
     * Also: #2759 Check sync consistency
     *
     * @param removeBefore
     */
    public void maintainFolderDB(long removeBefore) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not maintainFolderDB: " + removeBefore);
            return;
        }
        Date removeBeforeDate = new Date(removeBefore);
        int nFilesBefore = getKnownItemCount();
        if (nFilesBefore == 0) {
            return;
        }
        if (isFiner()) {
            logFiner("Maintaining folder db, known files: " + nFilesBefore
                + ". Expiring deleted files older than " + removeBeforeDate);
        }
        int expired = 0;
        int keepDeleted = 0;
        int total = 0;
        List<FileInfo> brokenExisting = new LinkedList<>();
        for (FileInfo file : dao.findAllFiles(null)) {
            total++;
            if (!file.isDeleted()) {
                // #2759 Check sync consistency
                for (Member member : members.keySet()) {
                    FileInfo remoteFile = member.getFile(file);
                    if (remoteFile == null
                        || remoteFile.getVersion() != file.getVersion())
                    {
                        continue;
                    }
                    // Same version
                    if (remoteFile.isVersionDateAndSizeIdentical(file)) {
                        // File is ok
                        continue;
                    }
                    boolean sameDate = remoteFile.getModifiedDate().equals(
                        file.getModifiedDate());
                    boolean remoteOlder = !sameDate
                        && remoteFile.getModifiedDate().before(
                            file.getModifiedDate());
                    boolean remoteSmaller = remoteFile.getSize() < file
                        .getSize();
                    if (remoteOlder || (sameDate && remoteSmaller)) {
                        // Our version is "better" newer or bigger.
                        // Increase version to force re-sync
                        if (!brokenExisting.contains(file)) {
                            brokenExisting.add(file);
                            if (isInfo() && !currentInfo.isMetaFolder()) {
                                logInfo("Fixing file entry. Local: "
                                    + file.toDetailString() + ".\n@"
                                    + member.getNick() + ": "
                                    + remoteFile.toDetailString());
                            }
                        }
                    }
                }
                continue;
            }
            if (file.getModifiedDate().before(removeBeforeDate)) {
                // Don't remove. We have archived files - below a directory, or of the file itself.
                if (file.isDiretory() ? archiver.hasArchivedFilesBelow(file.getRelativeName())
                    : archiver.hasArchivedFileInfo(file))
                {
                    continue;
                }
                expired++;
                // Remove
                dao.delete(null, file);
                for (Member member : members.values()) {
                    dao.delete(member.getId(), file);
                }
                if (isFiner()) {
                    logFiner("FileInfo expired: " + file.toDetailString());
                }
            } else {
                keepDeleted++;
            }
        }
        if (!brokenExisting.isEmpty()) {
            for (int i = 0; i < brokenExisting.size(); i++) {
                FileInfo fileInfo = brokenExisting.get(i);
                FileInfo newFileInfo = FileInfoFactory.unmarshallExistingFile(
                    currentInfo, fileInfo.getRelativeName(), fileInfo.getOID(),
                    fileInfo.getSize(), fileInfo.getModifiedBy(),
                    fileInfo.getModifiedByAccount(),
                    fileInfo.getModifiedDate(), fileInfo.getVersion() + 1,
                    fileInfo.getHashes(), fileInfo.isDiretory(),
                    fileInfo.getTags());
                brokenExisting.set(i, newFileInfo);
            }
            store(getMySelf(), brokenExisting);
            filesChanged(brokenExisting);
        }

        if (expired > 0 || brokenExisting.size() > 0) {
            setDBDirty();
            logFine("Maintained folder db, " + nFilesBefore + " known files, "
                + expired + " expired FileInfos, " + brokenExisting.size()
                + " fixed entries. Expiring deleted files older than "
                + removeBeforeDate);
            statistic.scheduleCalculate();
        } else if (isFiner()) {
            logFiner("Maintained folder db, " + nFilesBefore + " known files, "
                + expired
                + " expired FileInfos. Expiring deleted files older than "
                + removeBeforeDate);
        }
        lastDBMaintenance = new Date();

        long max = Runtime.getRuntime().maxMemory() / 4181;
        if (total > max && total - keepDeleted * 2 < 0) {
            Problem fdp = new FolderDatabaseProblem(currentInfo);
            if (!getProblems().contains(fdp)) {
                addProblem(new FolderDatabaseProblem(currentInfo));
            }
        }

        // Also maintain meta folder
        if (!currentInfo.isMetaFolder()) {
            Folder mFolder = getController().getFolderRepository()
                    .getMetaFolder(currentInfo);
            if (mFolder != null && mFolder != this) {
                mFolder.maintainFolderDB(removeBefore);
            }
        }
    }

    /**
     * Nightly combined archive maintenance: recovers lost FileInfo entries,
     * enforces version limits, and deletes old archive files — all in a
     * single walk of the archive directory tree.
     *
     * @param cleanupDate delete archive files older than this date,
     *                    or null to skip age-based cleanup
     */
    public void nightlyArchiveMaintenance(Date cleanupDate) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not nightlyArchiveMaintenance");
            return;
        }
        List<FileInfo> lostFileInfos = archiver.maintainAndCleanup(
            cleanupDate, dao, currentInfo, getMySelf().getAccountInfo());

        if (!lostFileInfos.isEmpty()) {
            synchronized (dbAccessLock) {
                dao.store(null, lostFileInfos);
                setDBDirty();
            }
            for (FileInfo fi : lostFileInfos) {
                logFileOperation("RECOVERED", null, fi);
            }
            logWarning("Recovered " + lostFileInfos.size() + " lost FileInfo entries from archive");
        }
    }

    /**
     * #2311: Revert local changes.
     *
     * @return
     */
    private boolean isRevertLocalChanges() {
        if (syncProfile.equals(SyncProfile.BACKUP_TARGET)) {
            return true;
        }
        // PFC-3550 / PFS-4787: Reverting is destructive. While not connected
        // and fully logged in the security manager answers with defaults,
        // which must never cause a revert.
        ServerClient client = getController().getOSClient();
        if (!client.isConnected() || !client.isLoggedIn()) {
            return false;
        }
        boolean mySelfReadOnly = hasReadPermission(getMySelf())
            && !hasWritePermission(getMySelf());
        if (!mySelfReadOnly) {
            return false;
        }
        // PFC-3550 / PFS-4787: Cached answers may predate login completion.
        // Re-check with fresh permissions before allowing a revert.
        getController().getSecurityManager().clearPermissionCache(getMySelf());
        return hasReadPermission(getMySelf())
            && !hasWritePermission(getMySelf())
            && client.isConnected() && client.isLoggedIn();
    }

    private void checkRevertLocalChanges() {
        if (!isRevertLocalChanges()) {
            // PFC-3107:
            for (Problem p: getProblems()) {
                if (p instanceof FolderReadOnlyProblem) {
                    removeProblem(p);
                }
            }
            return;
        }
        if (isFine()) {
            logFine("Checking revert on my files");
        }
        // Asked once for the whole run: the per-file check repeats the question for every known file and
        // used to log "Empty filelist from ..." once per file - 13,500 lines for a 36,000-file folder (SP-7173).
        if (!hasCompleteFileListOfAtLeastOneMember(true)) {
            return;
        }
        boolean reverted = false;
        for (FileInfo fileInfo : dao.findAllFiles(null)) {
            reverted |= checkRevertLocalChanges(fileInfo);
        }
        if (reverted) {
            getController().getFolderRepository().getFileRequestor()
                .triggerFileRequesting(currentInfo);
            syncRemoteDeletedFiles(false);
        }
    }

    private boolean checkRevertLocalChanges(FileInfo fileInfo) {
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not checkRevertLocalChanges: " + fileInfo.toDetailString());
            return false;
        }

        // Workaround for race condition during setup and default excludes have not yet been added:
        if (diskItemFilter.getPatterns().isEmpty() || diskItemFilter.isExcluded(fileInfo)) {
            // Is excluded from sync. Don't delete. Might be meta-data.
            return false;
        }

        // Only proceed if remote files can be found:
        if (!hasCompleteFileListOfAtLeastOneMember()) {
            return false;
        }

        // Only proceed if file is out of sync:
        FileInfo newestVersion = fileInfo.getNewestVersion(this);
        if (newestVersion != null && !fileInfo.isNewerThan(newestVersion)) {
            // Ok in sync - return:
            return false;
        }

        // PFC-3107: Check again
        if (!hasCompleteFileListOfAtLeastOneMember()) {
            return false;
        }

        Path file = fileInfo.getDiskFile(getController().getFolderRepository());
        if (file == null) {
            // Local file not found.
            return false;
        }

        if (isWarning() && !currentInfo.isMetaFolder()) {
            logWarning("Reverting local change: "
                + fileInfo.toDetailString()
                + ". File not found on remote side. Newest version: " + newestVersion);
        }

        try {
            getFolderWatcher().addIgnoreFile(fileInfo);

            synchronized (scanLock) {
                if (Files.exists(file)) {
                    // move current version to archive and delete file.
                    archiver.archive(fileInfo, file, false);
                    Files.deleteIfExists(file);
                }

                if (!currentInfo.isMetaFolder()) {
                    addProblem(new FolderReadOnlyProblem(this,
                        archiver.getArchivedFile(fileInfo)));
                }

                dao.delete(null, fileInfo);
            }
            return true;
        } catch (IOException e) {
            logWarning("Unable to revert changes on file " + file
                + ". Cannot overwrite local change. " + e);
            return false;
        } finally {
            getFolderWatcher().removeIgnoreFile(fileInfo);
        }
    }

    private boolean hasCompleteFileListOfAtLeastOneMember() {
        return hasCompleteFileListOfAtLeastOneMember(false);
    }

    /**
     * @param logEmptyFileLists whether a member that sent a complete but empty file list is logged. Only the
     *                          callers that ask once per run pass true; the per-file checks stay silent.
     */
    private boolean hasCompleteFileListOfAtLeastOneMember(boolean logEmptyFileLists) {
        boolean remoteFilesFound = false;

        for (Member member : getConnectedMembers()) {
            if (!hasWritePermission(member)) {
                continue;
            }
            if (member.hasCompleteFileListFor(currentInfo)) {
                if (getDAO().count(member.getId(), false, false) == 0 && getKnownItemCount() > 0) {
                    if (!logEmptyFileLists) {
                        continue;
                    }
                    boolean otherServer = false;
                    for (Member other : getConnectedMembers()) {
                        if (other.isServer() && !other.equals(member)) {
                            otherServer = true;
                            break;
                        }
                    }
                    if (otherServer) {
                        logFine(this + ": Empty filelist from " + member + ". Known local items " + getKnownItemCount());
                    } else {
                        logInfo(this + ": Empty filelist from " + member + ". Known local items " + getKnownItemCount());
                    }
                    continue;
                }
                remoteFilesFound = true;
                break;
            }
        }
        return remoteFilesFound;
    }

    /**
     * Set the needed folder/file attributes on windows systems, if we have a
     * desktop.ini
     *
     * PFS-1361
     * @deprecated since 14.0
     */
    @Deprecated
    private Path createTimestampedCopy(Path file) throws IOException {
        DateFormat dateFormat = new SimpleDateFormat();
        String targetFilename = PathUtils.removeInvalidFilenameChars(dateFormat
            .format(new Date()).replace(":", "_"));
        targetFilename += " ";
        targetFilename += file.getFileName().toString();
        Path target = file.getParent().resolve(targetFilename);
        addPattern("*" + targetFilename);
        Files.copy(file, target);
        return target;
    }

    /**
     * Set the needed folder/file attributes on windows systems, if we have a
     * desktop.ini
     * 
     * @param desktopIni
     */
    private void makeFolderIcon(Path desktopIni) {
        if (desktopIni == null) {
            throw new NullPointerException("File (desktop.ini) is null");
        }
        if (!OSUtil.isWindowsSystem()) {
            logFiner("Not a windows system, ignoring folder icon. "
                + desktopIni.toAbsolutePath());
            return;
        }

        logFiner("Setting icon of "
            + desktopIni.getParent().toAbsolutePath());

        PathUtils.setAttributesOnWindows(desktopIni, true, true);
    }

    /**
     * Deletes the desktop shortcut of the folder if set in prefs.
     */
    public void removeDesktopShortcut() {
        String shortCutName = getName();
        if (getController().isVerbose()) {
            shortCutName = '[' + getMySelf().getNick() + "] "
                + shortCutName;
        }

        // Remove shortcuts to folder
        Util.removeDesktopShortcut(shortCutName);
    }

    /**
     * @return the script to be executed after a successful download or null if
     *         none set.
     */
    public String getDownloadScript() {
        return downloadScript;
    }

    /**
     * @param downloadScript
     *            the new
     */
    public void setDownloadScript(String downloadScript) {
        if (Util.equals(this.downloadScript, downloadScript)) {
            // Not changed
            return;
        }
        this.downloadScript = downloadScript;
        String confKey = PREFIX_V4 + configEntryId
            + FolderSettings.DOWNLOAD_SCRIPT;
        String confVal = downloadScript != null ? downloadScript : "";
        getController().getConfig().put(confKey, confVal);
        logInfo("Download script set to '" + confVal + '\'');
        getController().saveConfig();
    }

    /**
     * Gets the sync profile.
     *
     * @return the syncprofile of this folder
     */
    public SyncProfile getSyncProfile() {
        return syncProfile;
    }

    /**
     * Sets the synchronisation profile for this folder and persists it.
     * <p>
     * PFC-3620: persisting means rewriting the whole configuration for this one property, so a caller
     * that switches the profile of MANY folders - or that only wants the profile changed temporarily -
     * suspends the save around its work: see
     * {@link FolderRepository#setSuspendConfigSave(boolean)}. The {@code saveConfig} flag this method
     * used to carry said the same thing, but only for one call at a time.
     *
     * @param aSyncProfile
     */
    public void setSyncProfile(SyncProfile aSyncProfile) {
        Reject.ifNull(aSyncProfile, "Unable to set null sync profile");
        if (syncProfile.equals(aSyncProfile)) {
            // Skip.
            return;
        }
        logFine("Setting " + aSyncProfile.getName());
        syncProfile = aSyncProfile;

        if (!currentInfo.isMetaFolder()) {
            // Only persist if the folder is still registered in the config. Otherwise a concurrent
            // remove/unmount (e.g. dynamic folder mounting in HA clusters) already dropped all
            // f.<entryId>.* keys and writing here would leave an orphaned syncprofile-only entry.
            if (getController().getConfig().containsKey(PREFIX_V4 + configEntryId + FolderSettings.ID)) {
                String syncProfKey = PREFIX_V4 + configEntryId + FolderSettings.SYNC_PROFILE;
                getController().getConfig().put(syncProfKey, syncProfile.getFieldList());
                getController().getFolderRepository().saveConfig();
            } else {
                logFine(this + ": Not persisting sync profile, folder no longer in config");
            }
        }

        if (!syncProfile.isAutodownload()) {
            // Possibly changed from autodownload to manual, we need to abort
            // all automatic download
            getController().getTransferManager().abortAllAutodownloads(this);
        }
        if (syncProfile.isAutodownload()) {
            // Trigger request files
            getController().getFolderRepository().getFileRequestor()
                .triggerFileRequesting(currentInfo);
        }

        if (syncProfile.isSyncDeletion()) {
            triggerSyncRemoteDeletedFiles(members.keySet(), false);
        }
        watcher.reconfigure(syncProfile);
        recommendScanOnNextMaintenance();
        fireSyncProfileChanged();
        propagateSyncProfileToSubFolders();
    }

    /**
     * PFS-5889: the subfolders of a tree follow its top folder. A subfolder is given the top folder's
     * profile when it is shared and kept it from then on - so the thousands of subfolders the migration
     * created while it had the workspace on the manual profile stayed manual for good, and nothing ever
     * scanned them again: 9450 of them on the customer's cluster, next to top folders that all scan.
     * Whatever changes the top folder's profile - the migration restoring it, the storage setting in the
     * administration - now reaches the subfolders mounted here as well. The stores collapse into one.
     */
    private void propagateSyncProfileToSubFolders() {
        if (!isTopFolder() || currentInfo.isMetaFolder()) {
            return;
        }
        FolderRepository repository = getController().getFolderRepository();
        List<Folder> behind = new ArrayList<>();
        for (Folder candidate : repository.getFolders()) {
            FolderInfo info = candidate.getInfo();
            if (info.isSubFolder() && currentInfo.equals(info.getTopFolder())
                && !syncProfile.equals(candidate.getSyncProfile()))
            {
                behind.add(candidate);
            }
        }
        if (behind.isEmpty()) {
            return;
        }
        logInfo(this + ": " + behind.size() + " subfolder(s) follow to " + syncProfile.getName());
        repository.setSuspendConfigSave(true);
        try {
            for (Folder subFolder : behind) {
                subFolder.setSyncProfile(syncProfile);
            }
        } finally {
            repository.setSuspendConfigSave(false);
        }
    }

    /**
     * Recommends the scan of the local filesystem on the next maintenace run.
     * Useful when files are detected that have been changed.
     * <p>
     * ATTENTION: Does not force a scan if continuous auto-detection is disabled
     * or scheduled sync is setup.
     */
    public void recommendScanOnNextMaintenance() {
        recommendScanOnNextMaintenance(false);
    }

    /**
     * Recommends the scan of the local filesystem on the next maintenace run.
     * Useful when files are detected that have been changed.
     * <p>
     * ATTENTION: Does not force a scan if continuous auto-detection is disabled
     * or scheduled sync is setup unless manual. 'force' should only be true if
     * the user actually requests a scan from the local UI, like clicks the scan
     * button.
     *
     * @param force
     *            user actually requested scan, override scanAllowedNow
     */
    public void recommendScanOnNextMaintenance(boolean force) {
        if (scanAllowedNow() || force) {
            if (isFiner()) {
                logFiner("recommendScanOnNextMaintenance");
            }
            scanForced = true;
            lastScan = null;
        }
    }

    /**
     * @return true if auto scanning files on-the-fly is allowed now. Handle
     *         with care. Check if device is actually connected when scanning.
     */
    public boolean scanAllowedNow() {
        return (!syncProfile.isManualSync() && !syncProfile.isDailySync() && !getController()
            .isPaused()) || currentInfo.isMetaFolder();
    }

    /**
     * Runs the maintenance on this folder. This means the folder gets synced
     * with remotesides.
     */
    void maintain() {
        if (isFiner()) {
            logFiner("Maintaining '" + getName() + "' (forced? " + scanForced
                + ')');
        }
        // local files

        boolean forcedNow = scanForced;
        scanForced = false;
        if (forcedNow || autoScanRequired()) {
            if (scanLocalFiles()) {
                checkRevertLocalChanges();
            }
        }
        if (maintainFolderDBrequired()) {
            long removeBefore = System.currentTimeMillis()
                - 1000L
                * ConfigurationEntry.MAX_FILEINFO_DELETED_AGE_SECONDS
                    .getValueInt(getController());
            maintainFolderDB(removeBefore);
        }
    }

    /**
     * @return true if this folder requires the maintenance to be run.
     */
    public boolean isMaintenanceRequired() {
        return scanForced || autoScanRequired() || maintainFolderDBrequired();
    }

    /*
     * Member managing methods
     */

    /**
     * Join a Member from its MemberInfo
     *
     * @param memberInfo
     */
    private boolean join0(MemberInfo memberInfo) {
        if (memberInfo.isInvalid(getController())) {
            return false;
        }
        Member member = memberInfo.getNode(getController(), true);
        if (member.isMySelf()) {
            return false;
        }
        Date deadLine = new Date(System.currentTimeMillis()
            - Constants.NODE_TIME_TO_REMOVE_MEMBER);
        boolean offline2Long = memberInfo.getLastConnectTime() == null
            || memberInfo.getLastConnectTime().before(deadLine);
        if (offline2Long) {
            logFine(member + " was offline too long. "
                + "Hiding in memberslist: " + member + " last seen online: "
                + memberInfo.getLastConnectTime());
            return false;
        }
        // Ok let him join
        return join(member);
    }

    /**
     * Joins a member to the folder,
     *
     * @param member
     * @return true if actually joined the folder.
     */
    public boolean join(Member member) {
        if (!member.isServer()) {
            boolean memberRead = hasReadPermission(member);
            boolean mySelfRead = hasReadPermission(getMySelf());
            if (!memberRead || !mySelfRead) {
                if (memberRead) {
                    if (isFine()) {
                        String msg = getName() + ": Not joining " + member + " / "
                            + member.getAccountInfo()
                            + ". Myself got no read permission";
                        if (getController().isStarted()
                            && member.isCompletelyConnected()
                            && getController().getOSClient().isConnected()
                            && getController().getOSClient().isLoggedIn())
                        {
                            logWarning(msg);
                        } else {
                            logFine(msg);
                        }
                    }
                } else {
                    if (isFine()) {
                        String msg = getName() + ": Not joining " + member + " / "
                            + member.getAccountInfo() + " no read permission";
                        if (getController().isStarted()
                            && member.isCompletelyConnected()
                            && getController().getOSClient().isConnected())
                        {
                            logWarning(msg);
                        } else {
                            logFine(msg);
                        }
                    }
                }
                if (member.isCompletelyConnected()) {
                    if (isFine()) {
                        logFine("Creating empty FileList for " +
                                currentInfo + " to send to " + member +
                                " while joining folder. MemberRead " + memberRead
                                + " mySelfRead " + mySelfRead, new StackDump());
                    }
                    // NEVER send file lists without request via D2D protocol
                    if (!(member.getPeer() instanceof D2DSocketConnectionHandler)) {
                        member.sendMessagesAsynchron(FileList.createEmpty(currentInfo, supportExternalizable(member)));
                    }
                }
                return false;
            }
        }
        join0(member, false);
        return true;
    }

    /**
     * Joins a member to the folder.
     *
     * @param member
     */
    private boolean join0(Member member, boolean init) {
        Reject.ifNull(member, "Member is null, unable to join");
        // member will be joined, here on local
        boolean wasMember = members.put(member, member) != null;
        if (!wasMember && isInfo() && !init && !currentInfo.isMetaFolder()) {
            Level l = member.isConnected() ? Level.INFO : Level.FINE;
            if (isLog(l)) {
                logIt(l, this + ": Member " + member.getNick()
                        + " joined (connected? " + member.isConnected() + ")", null);
            }
        }
        if (!init) {
            // NEVER send file lists without request via D2D protocol
            if (!wasMember && member.isCompletelyConnected() && !(member.getPeer() instanceof D2DSocketConnectionHandler)) {
                // FIX for #924
                waitForScan();

                Message[] filelistMsgs;
                if (isDAOpopulated) {
                    filelistMsgs = FileList.create(this,
                        supportExternalizable(member));
                } else {
                    filelistMsgs = new Message[1];
                    if (isFine()) {
                        logFine("Creating empty FileList for " +
                                currentInfo + " to send to " + member +
                                " while joining folder. No folder db.", new StackDump());
                    }
                    filelistMsgs[0] = FileList.createEmpty(getInfo(),
                        supportExternalizable(member));
                }
                member.sendMessagesAsynchron(filelistMsgs);
            }
            if (!wasMember) {
                // Fire event if this member is new
                fireMemberJoined(member);
                updateMetaFolderMembers();
                // Persist new members list
                setDBDirty();
            }
        }
        return !wasMember;
    }

    /**
     * Merge members with metafolder Members file and write back if there was a
     * change. Also join any new members found in the file.
     */
    public void updateMetaFolderMembers() {
        // Only do this for parent folders.
        if (currentInfo.isMetaFolder()) {
            return;
        }
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not updateMetaFolderMembers");
            return;
        }
        FolderRepository folderRepository = getController()
            .getFolderRepository();
        Folder metaFolder = folderRepository
            .getMetaFolder(currentInfo);
        if (metaFolder == null) {
            // May happen at startup
            logFine("Could not yet find metaFolder for " + currentInfo);
            return;
        }
        if (metaFolder.deviceDisconnected) {
            logFine("Not writing members. Meta folder disconnected.");
            return;
        }
        if (!hasWritePermission(getMySelf())) {
            logFine("Not writing members. No permission.");
            return;
        }
        synchronized (metaFolder.scanLock) {
            // Update in the meta directory.
            Path file = metaFolder.localBase.resolve(METAFOLDER_MEMBERS);
            FileInfo fileInfo = FileInfoFactory.lookupInstance(metaFolder, file);
            // Read in.
            Map<String, MemberInfo> membersMap = readMetaFolderMembers(fileInfo);
            Map<String, MemberInfo> originalMap = new HashMap<>(membersMap);
            // Update members with any new ones from this file.
            for (MemberInfo memberInfo : membersMap.values()) {
                Member memberCanidate = memberInfo.getNode(getController(), true);
                if (members.containsKey(memberCanidate)) {
                    continue;
                }
                if (!memberInfo.isOnSameNetwork(getController())) {
                    continue;
                }
                boolean serverOfOwnCluster = memberCanidate.isServer()
                        && !getController().getOSClient().isClusterServer(memberCanidate)
                        && !getController().getOSClient().isFederatedServer(memberCanidate);
                if (memberCanidate.isConnected() && serverOfOwnCluster) {
                    // PFS-1144: May not actually member anymore in cluster setup.
                    // NEVER Ever join any server into a folder which is actually
                    // connected already.
                    logFine("(U) Not joining connected server "
                            + memberCanidate.getNick() + " into folder " + getName());
                    continue;
                }
                if (join0(memberInfo)) {
                    logInfo("Discovered new " + memberInfo);
                }
            }
            // Update members map with my members.
            for (Member member : members.keySet()) {
                membersMap.put(member.getId(), member.getInfo());
            }
            // See if there has been a change to the members map.
            boolean changed = false;
            if (originalMap.size() == membersMap.size()) {
                for (String s : membersMap.keySet()) {
                    if (!originalMap.containsKey(s)) {
                        changed = true;
                        break;
                    }
                }
            } else {
                changed = true;
            }
            if (changed && !checkIfDeviceDisconnected()) {
                // Write back and scan.
                writewMetaFolderMembers(membersMap, fileInfo);
                metaFolder.scanChangedFile(fileInfo);
            }
        }
    }

    /**
     * Read the metafolder Members file from disk. It is a Map<String,
     * MemberInfo>.
     *
     * @param fileInfo
     * @return
     */
    @SuppressWarnings({"unchecked"})
    private Map<String, MemberInfo> readMetaFolderMembers(FileInfo fileInfo) {
        if (isFine()) {
            logFine("Loading metafolder members from " + fileInfo + '.');
        }
        Map<String, MemberInfo> membersMap = new TreeMap<>();
        Path f = fileInfo.getDiskFile(getController().getFolderRepository());
        if (f == null || Files.notExists(f)) {
            return membersMap;
        }
        // INT-1980/INT-1990: The members file is synced between all members of the folder - only known classes
        try (ObjectInputStream ois = LookAheadObjectInputStream.openFile(f, DB_CLASSES)) {
            membersMap.putAll((Map<String, MemberInfo>) ois.readObject());
        } catch (InvalidClassException e) {
            logWarning(f + ": Ignoring members file, unable to read. " + e);
        } catch (IOException | ClassNotFoundException e) {
            logFine("Unable to read members file " + fileInfo + ". Ignoring. " + e);
        } catch (RuntimeException e) {
            logWarning("Exception while read members file " + fileInfo + ". Ignoring. " + e);
        }
        if (isFine()) {
            logFine("Loaded " + membersMap.size() + " metafolder members.");
        }
        return membersMap;
    }

    /**
     * Write the metafolder Members file with all known members.
     *
     * @param membersMap
     * @param fileInfo
     */
    private void writewMetaFolderMembers(Map<String, MemberInfo> membersMap,
        FileInfo fileInfo)
    {
        if (isFine()) {
            logFine("Saving " + membersMap.size() + " metafolder member(s) to "
                + fileInfo + '.');
        }
        if (isFiner()) {
            for (MemberInfo memberInfo : membersMap.values()) {
                logFiner("Saved " + memberInfo.getNick());
            }
        }

        Path p = fileInfo.getDiskFile(getController().getFolderRepository());
        if (p == null) {
            // Shutdown
            return;
        }
        try (ObjectOutputStream oos = new ObjectOutputStream(new BufferedOutputStream(Files.newOutputStream(p)))) {
            oos.writeObject(membersMap);
        } catch (IOException e) {
            logWarning(getName() + ": Unable to write Members meta info to " +
                    fileInfo.getDiskFile(getController().getFolderRepository()) + ". " + e);
        } catch (RuntimeException e) {
            logWarning(getName() + ": Unable to write Members meta info to " +
                    fileInfo.getDiskFile(getController().getFolderRepository()) + ". " + e, e);
        }
    }

    public boolean waitForScan() {
        if (!isScanning()) {
            // folder OK!
            return true;
        }
        if (isFine()) {
            logFine("Waiting to complete scan of " + getName());            
        }
        ScanResult.ResultState resultState = lastScanResultState;
        while (isScanning() && resultState == lastScanResultState) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                return false;
            }
        }
        logFine("Scan completed. Continue with connect.");
        return true;
    }

    /**
     * Removes a member from this folder
     *
     * @param member
     */
    public void remove(Member member) {
        if (members.remove(member) == null) {
            // Skip if not member
            return;
        }
        logFine(this + " left by " + member);

        // remove files of this member in our datastructure
        dao.deleteDomain(member.getId(), -1);

        // Fire event
        fireMemberLeft(member);
        // updateMetaFolderMembers();
        // TODO: Trigger file requestor. Other folders may have files to
        // download.
    }

    /**
     * Delete a FileInfo that has been deleted. This is used to remove a deleted
     * file entry so that it can be restored from the first Member that has the
     * file available in the future.
     *
     * @param fileInfo
     */
    public void removeDeletedFileInfo(FileInfo fileInfo) {
        Reject.ifFalse(fileInfo.isDeleted(),
            "Should only be removing deleted infos.");
        dao.delete(null, fileInfo);
        setDBDirty();
    }

    /**
     * @return true if this folder has beend start. false if shut down
     */
    public boolean isStarted() {
        return !shutdown;
    }

    public boolean isTopFolder() {
        return currentInfo.isTopFolder();
    }

    public boolean isSubFolder() {
        return currentInfo.isSubFolder();
    }

    /**
     * PFC-3637: whether this subfolder is mounted where its location points inside its top folder mounted here - only
     * then a received move has data to carry along.
     */
    public boolean isMountedAtItsLocation() {
        Folder topFolder = isSubFolder() ? getTopFolder() : null;
        if (topFolder == null) {
            return false;
        }
        Path expected = topFolder.getLocalBase().resolve(currentInfo.locationPath());
        return expected.toAbsolutePath().normalize().equals(getLocalBase().toAbsolutePath().normalize());
    }

    public Folder getTopFolder() {
        if (!isSubFolder()) {
            return this;
        }
        return currentInfo.getTopFolder().getFolder(getController());
    }

    /**
     * In sync = Folders is 100% synced and all syncing actions (
     * {@link #isTransferring()}) have stopped.
     *
     * @return true if this folder is 100% in sync
     */
    public boolean isInSync() {
        if (isTransferring()) {
            return false;
        }
        return statistic.getHarmonizedSyncPercentage() >= 100.0d;
    }

    /**
     * Checks if the folder is in Sync, called by FolderRepository
     *
     * @return if this folder is transferring files
     */
    public boolean isTransferring() {
        return isDownloading() || isUploading();
    }

    /**
     * @return true if the folder get currently scanned
     */
    public boolean isScanning() {
        return getController().getFolderRepository().getFolderScanner()
            .getCurrentScanningFolder() == this;
    }

    /**
     * Checks if the folder is in Downloading, called by FolderRepository
     *
     * @return if this folder downloading
     */
    public boolean isDownloading() {
        return getController().getTransferManager()
            .countNumberOfDownloads(this) > 0;
    }

    /**
     * Checks if the folder is in Uploading, called by FolderRepository
     *
     * @return if this folder uploading
     */
    public boolean isUploading() {
        return getController().getTransferManager().countUploadsOn(this) > 0;
    }

    /**
     * Triggers the deletion sync in background.
     * <p>
     *
     * @param collection
     *            selected members to sync deletions with
     * @param force
     */
    public void triggerSyncRemoteDeletedFiles(
        final Collection<Member> collection, final boolean force)
    {
        getController().getIOProvider().startIO(new Runnable() {
            @Override
            public void run() {
                syncRemoteDeletedFiles(collection, force);
            }
        });
    }

    /**
     * Synchronizes the deleted files with local folder
     *
     * @param force
     *            true if the sync is forced with ALL connected members of the
     *            folder. otherwise it checks the modifier.
     */
    public void syncRemoteDeletedFiles(boolean force) {
        syncRemoteDeletedFiles(members.keySet(), force);
    }

    /**
     * Synchronizes the deleted files with local folder
     *
     * @param collection
     *            the members to sync the deletions with.
     * @param force
     *            true if the sync is forced with ALL connected members of the
     *            folder. otherwise it checks the modifier.
     */
    public void syncRemoteDeletedFiles(Collection<Member> collection,
        boolean force)
    {
        if (collection.isEmpty()) {
            // Skip.
            return;
        }
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not syncRemoteDeletedFiles (" + collection.size() + "): " + collection);
            return;
        }
        if (isFine()) {
            logFine("Deleting files, which are deleted by trusted nodes. con-members: "
                + Arrays.asList(getConnectedMembers()));
        }

        final List<FileInfo> removedFiles = new ArrayList<>();
        for (Member member : collection) {
            if (!member.isCompletelyConnected()) {
                // disconnected go to next member
                continue;
            }
            if (!hasWritePermission(member)) {
                if (isFine()) {
                    logFine("Not syncing deletions. " + member + " / "
                        + member.getAccountInfo() + " no write permission");
                }
                continue;
            }

            Collection<FileInfo> fileList = getFilesAsCollection(member);
            if (fileList != null) {
                if (isFiner()) {
                    logFiner("RemoteFileDeletion sync. Member '"
                        + member.getNick() + "' has " + fileList.size()
                        + " possible files");
                }

                int n = 0;
                for (FileInfo remoteFile : fileList) {
                    handleFileDeletion(remoteFile, force, member, removedFiles,
                        0);
                    
                    // PFC-2695: Prevent long running threads
                    n++;
                    if (n % 100 == 0 && !member.isCompletelyConnected()) {
                        logFine("Device " + member.getNick()
                            + " disconnected while syncing deletions.");
                        break;
                    }
                    // PFS-2227
                    if (shutdown) {
                        logFine(getName() + ": Already shutdown: Not syncRemoteDeletedFiles (" + collection.size() + "): " + remoteFile.toDetailString());
                        return;
                    }
                }
            }

            Collection<DirectoryInfo> dirList = getDirectoriesAsCollection(member);
            if (dirList != null) {
                if (isFiner()) {
                    logFiner("RemoteDirDeletion sync. Member '"
                        + member.getNick() + "' has " + dirList.size()
                        + " possible files");
                }
                List<FileInfo> list = new ArrayList<>(dirList);
                list.sort(new ReverseComparator<>(FileInfoComparator
                    .getComparator(FileInfoComparator.BY_RELATIVE_NAME)));
                int n = 0;
                synchronized (scanLock) {
                    for (FileInfo remoteDir : list) {
                        handleFileDeletion(remoteDir, force, member,
                            removedFiles, 0);

                        // PFC-2695: Prevent long running threads
                        n++;
                        if (n % 100 == 0 && !member.isCompletelyConnected()) {
                            logFine("Device " + member.getNick()
                                + " disconnected while syncing deletions.");
                            break;
                        }
                    }
                }
            }
        }

        // Broadcast folder change if changes happend
        if (!removedFiles.isEmpty()) {
            if (isTopFolder()) {
                unshareDeletedSubFolders(removedFiles);
            }

             if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
                searchIndexManager.markDeleted(removedFiles);
            }
            fireFilesDeleted(removedFiles);
            setDBDirty();

            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo, removedFiles,
                        diskItemFilter, useExt);
                }
            });
        }
    }

    private void handleFileDeletion(FileInfo remoteFile, boolean force,
                                    Member member, List<FileInfo> removedFiles, int nTried) {
        try {
            if (!remoteFile.isDeleted()) {
                // Not interesting...
                return;
            }
            if (shutdown) {
                logFine(getName() + ": Already shutdown: Not handleFileDeletion: " + remoteFile.toDetailString() + " received from " + member);
                return;
            }
            boolean syncFromMemberAllowed = syncProfile.isSyncDeletion() || force;
            if (!syncFromMemberAllowed) {
                // Not allowed to sync
                return;
            }

            FileInfo localFile = getFile(remoteFile);
            if (localFile != null && !remoteFile.isNewerThan(localFile)) {
                // Remote file is not newer = we are up to date.
                return;
            }

            // Ignored? Skip!
            if (diskItemFilter.isExcluded(remoteFile)) {
                return;
            }
            // INT-1980: no member deletes anything in the system directory
            if (namesSystemSubDir(remoteFile)) {
                SystemSubDirRefusals.refused(currentInfo, member, "deletion", List.of(remoteFile));
                return;
            }

            // Add to local file to database if was deleted on remote
            if (localFile == null) {
                long removeBefore = System.currentTimeMillis()
                        - 1000L
                        * ConfigurationEntry.MAX_FILEINFO_DELETED_AGE_SECONDS
                        .getValueInt(getController());
                if (remoteFile.getModifiedDate().getTime() > removeBefore) {
                    if (isFine()) {
                        logFine("Taking over deletion file info: "
                                + remoteFile.toDetailString());
                    }
                    // Take over info
                    remoteFile = correctFolderInfo(remoteFile);
                    store(getMySelf(), remoteFile);
                    localFile = getFile(remoteFile);
                    // File has been marked as removed at our side
                    removedFiles.add(localFile);
                }
                return;
            }
            if (localFile.isDeleted()) {
                if (remoteFile.isNewerThan(localFile)) {
                    if (isFine()) {
                        logFine("Taking over new deletion file info: "
                                + remoteFile.toDetailString());
                    }
                    // Take over modification infos
                    remoteFile = correctFolderInfo(remoteFile);
                    store(getMySelf(), remoteFile);
                    localFile = getFile(remoteFile);
                    removedFiles.add(localFile);
                }
                return;
            }

            // Local file NOT deleted / still existing. So do a local delete
            Path localCopy = localFile.getDiskFile(getController()
                    .getFolderRepository());
            if (!localFile.inSyncWithDisk(localCopy)) {
                if (isFine()) {
                    logFine("Not deleting file from member " + member
                            + ", local file not in sync with disk: "
                            + localFile.toDetailString() + " at "
                            + localCopy.toAbsolutePath());
                }

                // PFC-2692: Check if storage is still connected.
                if (isDeviceDisconnected() || checkIfDeviceDisconnected()) {
                    return;
                }
                if (scanAllowedNow()
                        && (localFile = scanChangedFile(localFile)) != null
                        && nTried < 10) {
                    // PFC-2706 / PFC-2705
                    if (remoteFile.getFolderInfo().isMetaFolder()
                            && localFile.inSyncWithDisk(localCopy)) {
                        MetaFolderDataHandler mfdh = new MetaFolderDataHandler(
                                getController());
                        mfdh.handleMetaFolderFileInfo(remoteFile);
                    }

                    // Scan an trigger a sync of deletions later (again).
                    handleFileDeletion(remoteFile, force, member, removedFiles,
                            ++nTried);
                }
                return;
            }

            // Abort transfers on file.
            if (remoteFile.isFile()) {
                getController().getTransferManager().breakTransfers(remoteFile);
            }

            if (Files.exists(localCopy)) {
                synchronized (scanLock) {
                    if (localFile.isDiretory()) {
                        /* PFC-3536: the shares AT OR BELOW the deleted directory, not only a share that
                         * is this directory. A deletion arriving from another client ends in the same
                         * dead end otherwise: Files.delete below fails on the subfolder still sitting
                         * inside, the PFS-1821 fallback only deletes what this folder's database knows -
                         * never the content of an interrupted subfolder - and the directory stays, round
                         * after round.
                         *
                         * The member's account is its session, and that is what decides - the way
                         * syncRemoteDeletedFiles gates the whole sync on hasWritePermission(member) of
                         * THIS folder, only asked of the subfolder, which answers to its own
                         * permissions. Not getModifiedByAccount, which the fallback below uses to
                         * attribute the deletion: that is metadata the peer sent along and authorizes
                         * nothing. */
                        unshareSubFoldersIn(Collections.singletonList(localFile), member.getAccountInfo());
                        if (isFine()) {
                            logFine("Deleting directory from remote: "
                                    + localFile.toDetailString());
                        }
                        logFileOperation("DELETED", localFile, remoteFile);
                        watcher.addIgnoreFile(localFile);

                        try {
                            Files.delete(localCopy);
                        } catch (IOException ioe) {
                            // PFS-1821
                            FileInfoCriteria c = new FileInfoCriteria();
                            c.addMySelf(this);
                            c.setPath((DirectoryInfo) localFile);
                            Collection<FileInfo> filesInDir = getDAO()
                                    .findFiles(c);
                            for (FileInfo fileInfo : filesInDir) {
                                if (!fileInfo.isDeleted()) {
                                    // PFS-2147: PFC-3479
                                    AccountInfo deletingAccount = remoteFile.getModifiedByAccount();
                                    if (deletingAccount == null) {
                                        deletingAccount = member.getAccountInfo();
                                    }
                                    removeFileLocal(fileInfo, deletingAccount);
                                    if (isInfo()) {
                                        logInfo("Deleted file in deleted directory: " + fileInfo.toDetailString()
                                                + ". Directory: " + fileInfo.toDetailString() + ". Message: " + ioe);
                                    }
                                }
                            }
                            // #1977
                            try (DirectoryStream<Path> remaining = Files.newDirectoryStream(localCopy)) {
                                for (Path path : remaining) {
                                    String name = path.toString().toLowerCase();
                                    if (name.endsWith("thumbs.db")
                                            || name.endsWith(".ds_store")
                                            || name.endsWith("desktop.ini")
                                            || name.startsWith(
                                            Constants.MS_OFFICE_FILENAME_PREFIX)
                                            || name.startsWith(
                                            Constants.LIBRE_OFFICE_FILENAME_PREFIX)) {
                                        Files.delete(path);
                                    }
                                }
                            } catch (IOException e) {
                                logFine(
                                        "Unable to delete files in deleted directory "
                                                + localCopy + ": " + e.getMessage());
                                return;
                            }

                            try {
                                Files.delete(localCopy);
                            } catch (IOException ioe2) {
                                if (isWarning()) {
                                    int count = 0;
                                    StringBuilder sb = new StringBuilder();
                                    sb.append("[");
                                    try (DirectoryStream<Path> remaining = Files.newDirectoryStream(localCopy)) {
                                        for (Path path : remaining) {
                                            sb.append(path.toString());
                                            sb.append(", ");
                                            count++;
                                        }
                                    } catch (IOException e) {
                                        logInfo(e.getMessage());
                                    }
                                    sb.append("]");

                                    String contentStr = count > 0
                                            ? sb.toString()
                                            : "(unable to access)";
                                    logFine("Unable to delete directory locally: "
                                            + localCopy
                                            + ". Info: "
                                            + localFile.toDetailString()
                                            + ". contents: " + contentStr);
                                }
                                // Skip. Dir was not actually deleted /
                                // could not sync
                                return;
                            }
                        } finally {
                            watcher.removeIgnoreFile(localFile);
                        }

                    } else if (localFile.isFile()) {

                        if (!deleteFile(localFile, localCopy, remoteFile)) {
                            logWarning("Unable to delete local file "
                                    + localCopy.toAbsolutePath() + ". "
                                    + localFile.toDetailString());
                            if (nTried < 10) {
                                // Re-try again, at least 10 times.
                                handleFileDeletion(remoteFile, force, member,
                                        removedFiles, ++nTried);
                            }
                            return;
                        } else {
                            if (remoteFile.getFolderInfo().isMetaFolder()) {
                                MetaFolderDataHandler mfdh = new MetaFolderDataHandler(
                                        getController());
                                mfdh.handleMetaFolderFileInfo(remoteFile);
                            }
                        }
                    } else {
                        logSevere("Unable to apply remote deletion: "
                                + localFile.toDetailString());
                    }
                }
            }

            // File has been removed
            // Changed localFile -> remoteFile
            removedFiles.add(remoteFile);
            store(getMySelf(), remoteFile);
            logFileOperation("DELETED", localFile, remoteFile);
        } catch (IllegalStateException e) {
            logWarning(remoteFile.toDetailString() + ": Unable to locally delete deleted file. " + e);
        } catch (RuntimeException e) {
            logWarning(remoteFile.toDetailString() + ": Unable to locally delete deleted file. " + e, e);
        }
    }

    void logFileOperation(String operation, FileInfo oldFileInfo, FileInfo newFileInfo) {
        String msg = "Item\t";
        msg += operation;
        msg += "\t";

        if (newFileInfo != null) {
            msg += "now:\t";
            msg += newFileInfo.toDetailString();
            msg += "\t";
        }

        if (oldFileInfo != null) {
            msg += "was:\t";
            msg += oldFileInfo.toDetailString();
        }

        /* The maintenance folder is the server talking to itself, and it is loud: creating a support
         * package copies the recorded thread dumps into it, so one package wrote 9 988 of these lines
         * into the very log it was collecting - 10 190 of the 92 545 item lines of that day. The item
         * log of a real folder is what reconstructs where a file went and stays at INFO. */
        if (currentInfo.isMetaFolder()
            || Constants.FOLDER_SERVER_MAINTENANCE.equals(currentInfo.getName()))
        {
            logFine(msg);
        } else {
            logInfo(msg);
        }
    }

    /**
     * Broadcasts a message through the folder
     *
     * @param message
     */
    public void broadcastMessages(Message... message) {
        for (Member member : getMembersAsCollection()) {
            if (shutdown) {
                // PFS-2227: Never broadcast messages after shutdown
                logFine(getName() + ": Already shutdown: Not broadcastMessages: " + message);
                return;
            }
            // Connected?
            if (member.isCompletelyConnected()) {
                // sending all nodes my knows nodes
                member.sendMessagesAsynchron(message);
            }
        }
    }

    /**
     * Broadcasts a message through the folder.
     * <p>
     * Caches the built messages.
     *
     * @param msgProvider
     */
    public void broadcastMessages(MessageProducer msgProvider) {
        Message[] msgs = null;
        Message[] msgsExt = null;
        for (Member member : getMembersAsCollection()) {
            if (shutdown) {
                // PFS-2227: Never broadcast messages after shutdown
                logFine(getName() + ": Already shutdown: Not broadcastMessages: " + msgProvider);
                return;
            }
            // Connected?
            if (member.isCompletelyConnected()) {
                if (supportExternalizable(member)) {
                    if (msgsExt == null) {
                        msgsExt = msgProvider.getMessages(true);
                    }
                    if (msgsExt != null && msgsExt.length > 0) {
                        member.sendMessagesAsynchron(msgsExt);
                    }
                } else {
                    if (msgs == null) {
                        msgs = msgProvider.getMessages(false);
                    }
                    if (msgs != null && msgs.length > 0) {
                        member.sendMessagesAsynchron(msgs);
                    }
                }
            }
        }
    }

    /**
     * Updated sync patterns have been downloaded to the metaFolder. Update the
     * sync patterns in this (parent) folder.
     *
     * @param fileInfo
     *            fileInfo of the new sync patterns
     */

    public void handleMetaFolderSyncPatterns(FileInfo fileInfo) {
        if (!syncPatterns) {
            logFine("Not syncing patterns: " + getName());
            return;
        }

        Folder metaFolder = getController().getFolderRepository()
            .getMetaFolder(currentInfo);
        if (metaFolder == null) {
            logWarning("Could not find metaFolder for " + currentInfo);
            return;
        }

        Path syncPatternsFile = metaFolder.getDiskFile(fileInfo);
        logFine("Reading syncPatterns " + syncPatternsFile);
        diskItemFilter.loadPatternsFrom(syncPatternsFile, true);
        // Trigger resync
        getController().getTransferManager().checkActiveTranfersForExcludes();
        getController().getFolderRepository().getFileRequestor()
            .triggerFileRequesting(currentInfo);
    }

    public DirectoryInfo getBaseDirectoryInfo() {
        return FileInfoFactory.createBaseDirectoryInfo(currentInfo);
    }

    /**
     * Broadcasts the remote command to scan the folder.
     */
    public void broadcastScanCommand() {
        if (isFiner()) {
            logFiner("Broadcasting remote scan command");
        }
        Message commando = new ScanCommand(currentInfo);
        broadcastMessages(commando);
    }

    /**
     * Broadcasts the remote command to requests files of the folder.
     */
    public void broadcastFileRequestCommand() {
        if (isFiner()) {
            logFiner("Broadcasting remote file request command");
        }
        Message commando = new FileRequestCommand(currentInfo);
        broadcastMessages(commando);
    }

    private void broadcastFolderChanges(final ScanResult scanResult) {
        if (getCompletelyConnectedMembersCount() == 0) {
            return;
        }

        if (!scanResult.getNewFiles().isEmpty()) {
            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo,
                        scanResult.getNewFiles(), diskItemFilter, useExt);
                }
            });
        }
        if (!scanResult.getChangedFiles().isEmpty()) {
            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo,
                        scanResult.getChangedFiles(), diskItemFilter, useExt);
                }
            });
        }
        if (!scanResult.getDeletedFiles().isEmpty()) {
            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo,
                        scanResult.getDeletedFiles(), diskItemFilter, useExt);
                }
            });
        }
        if (!scanResult.getRestoredFiles().isEmpty()) {
            broadcastMessages(new MessageProducer() {
                @Override
                public Message[] getMessages(boolean useExt) {
                    return FolderFilesChanged.create(currentInfo,
                        scanResult.getRestoredFiles(), diskItemFilter, useExt);
                }
            });
        }
        if (isFine()) {
            logFine("Broadcasted folder changes for: " + scanResult);
        }
    }

    /**
     * Callback method from member. Called when a new filelist was send
     *
     * @param from
     * @param newList
     */
    public void fileListChanged(Member from, FileList newList) {
        Reject.ifTrue(from.isMySelf(), "Not allowed to process FileList for myself");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not fileListChanged: " + newList + " received from " + from);
            return;
        }

        // Correct FolderInfo in case it differs.
        if (newList.files != null) {
            for (int i = 0; i < newList.files.length; i++) {
                FileInfo fInfo = newList.files[i];
                newList.files[i] = FileInfoFactory.changedFolderInfo(fInfo,
                    currentInfo);
            }
        }

        // Update DAO
        if (newList.isNull()) {
            // Delete files in domain and do nothing

            if (dao.hasDomainWithFiles(from.getId()) && !hasWritePermission(getController().getMySelf())) {
                logWarning("Received empty FileList for " + this + " from " + from + " but there is information about files already. Not deleting previous information!");
                return;
            }

            dao.deleteDomain(from.getId(), -1);
            return;
        }
        // Store but also deleted/clear domain before.
        int expectedItems = newList.nFollowingDeltas * newList.files.length;
        store(from, expectedItems, newList.files);

        // Try to find same files
        findSameFiles(from, Arrays.asList(newList.files));

        if (syncProfile.isAutodownload() && from.isCompletelyConnected()) {
            // Trigger file requestor
            if (isFiner()) {
                logFiner("Triggering file requestor because of new remote file list from "
                    + from);
            }
            getController().getFolderRepository().getFileRequestor()
                .triggerFileRequesting(newList.folder);
        }

        // Handle remote deleted files
        if (syncProfile.isSyncDeletion() && from.isCompletelyConnected()) {
            syncRemoteDeletedFiles(Collections.singleton(from), false);
        }

        // PFC-3240: Passive mode. Detect and adjust changes if sent by remote/server and appeared in basedir
        if (!getMySelf().isServer() && syncProfile.isManualSync()) {
            for (int i = 0; i < newList.files.length; i++) {
                FileInfo remoteFileInfo = newList.files[i];
                FileInfo localFileInfo = getFile(remoteFileInfo);
                Path fPath = getDiskFile(remoteFileInfo);
                if (localFileInfo != null &&
                        (remoteFileInfo.isVersionDateAndSizeIdentical(localFileInfo)
                                || localFileInfo.isNewerThan(remoteFileInfo))) {
                    continue;
                }
                if (remoteFileInfo.inSyncWithDisk(fPath)) {
                    logInfo("Sync match by metadata: " + remoteFileInfo.toDetailString() + " @ " + fPath);
                    store(getMySelf(), remoteFileInfo);
                }
            }
        }

        // Logging
        writeFilelist(from);

        fireRemoteContentsChanged(from, newList);
    }

    /**
     * Callback method from member. Called when a filelist delta received
     *
     * @param from
     * @param changes
     */
    public void fileListChanged(Member from, FolderFilesChanged changes) {
        Reject.ifTrue(from.isMySelf(), "Not allowed to process FolderFilesChanged for myself");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not fileListChanged: " + changes + " received from " + from);
            return;
        }

        // Correct FolderInfo in case it differs.
        if (changes.getFiles() != null) {
            for (int i = 0; i < changes.getFiles().length; i++) {
                FileInfo fInfo = changes.getFiles()[i];
                changes.getFiles()[i] = FileInfoFactory.changedFolderInfo(
                    fInfo, currentInfo);
            }
        }
        if (changes.getRemoved() != null) {
            for (int i = 0; i < changes.getRemoved().length; i++) {
                FileInfo fInfo = changes.getRemoved()[i];
                changes.getRemoved()[i] = FileInfoFactory.changedFolderInfo(
                    fInfo, currentInfo);
            }
        }

        // Try to find same files
        if (changes.getFiles() != null) {
            store(from, changes.getFiles());
            findSameFiles(from, Arrays.asList(changes.getFiles()));
        }
        if (changes.getRemoved() != null) {
            store(from, changes.getRemoved());
            findSameFiles(from, Arrays.asList(changes.getRemoved()));
        }

        // Avoid hammering of sync remote deletion
        boolean singleExistingFileMsg = changes.getFiles() != null
            && changes.getFiles().length == 1
            && !changes.getFiles()[0].isDeleted();

        if (syncProfile.isAutodownload()) {
            // Check if we need to trigger the filerequestor
            boolean triggerFileRequestor = from.isCompletelyConnected();
            if (triggerFileRequestor && singleExistingFileMsg) {
                // This was caused by a completed download
                // TODO Maybe check this also on bigger lists!
                FileInfo localfileInfo = getFile(changes.getFiles()[0]);
                FileInfo remoteFileInfo = changes.getFiles()[0];
                if (localfileInfo != null
                    && !remoteFileInfo.isNewerThan(localfileInfo)
                    && !remoteFileInfo.isDeleted())
                {
                    // We have this or a newer version of the file. = Dont'
                    // trigger filerequestor.
                    triggerFileRequestor = false;
                }
            }

            if (triggerFileRequestor) {
                if (isFiner()) {
                    logFiner("Triggering file requestor because of remote file list change "
                        + changes + " from " + from);
                }
                getController().getFolderRepository().getFileRequestor()
                    .triggerFileRequesting(changes.folder);
            } else if (isFiner()) {
                logFiner("Not triggering filerequestor, no new files in remote filelist"
                    + changes + " from " + from);
            }
        }

        // Handle remote deleted files
        if (!singleExistingFileMsg && syncProfile.isSyncDeletion()
            && from.isCompletelyConnected())
        {
            syncRemoteDeletedFiles(Collections.singleton(from), false);
        }

        // PFC-3240: Passive mode. Detect and adjust changes if sent by remote/server and appeared in basedir
        if (!getMySelf().isServer() && syncProfile.isManualSync()) {
            for (int i = 0; i < changes.getFiles().length; i++) {
                FileInfo remoteFileInfo = changes.getFiles()[i];
                FileInfo localFileInfo = getFile(remoteFileInfo);
                Path fPath = getDiskFile(remoteFileInfo);
                if (localFileInfo != null &&
                        (remoteFileInfo.isVersionDateAndSizeIdentical(localFileInfo)
                                || localFileInfo.isNewerThan(remoteFileInfo))) {
                    continue;
                }
                if (remoteFileInfo.inSyncWithDisk(fPath)) {
                    logInfo("Sync match by metadata: " + remoteFileInfo.toDetailString() + " @ " + fPath);
                    store(getMySelf(), remoteFileInfo);
                }
            }
        }

        // Fire event
        fireRemoteContentsChanged(from, changes);
    }

    private void store(Member member, FileInfo... fileInfos) {
        store(member, -1, fileInfos);
    }

    private void store(Member member, int newDomainSize, FileInfo... fileInfos)
    {
        store(member, newDomainSize, Arrays.asList(fileInfos));
    }

    private void store(Member member, Collection<FileInfo> fileInfos) {
        store(member, -1, fileInfos);
    }

    private void store(Member member, int newDomainSize,
        Collection<FileInfo> fileInfos)
    {
        // PFC-3543: keep interrupted-subfolder files out of this folder's DAO,
        // regardless of which (local or remote) domain they would be stored under.
        fileInfos = filterInterruptedSubFolderFiles(fileInfos);
        fileInfos = filterSystemSubDirFiles(member, fileInfos);
        synchronized (dbAccessLock) {
            String domainID = member.isMySelf() ? null : member.getId();
            if (newDomainSize > 0) {
                dao.deleteDomain(domainID, newDomainSize);
            }
            dao.store(domainID, fileInfos);
        }
    }

    /**
     * Tries to find same files in the list of remotefiles. This methods takes
     * over the file information from remote under following circumstances:
     * <p>
     * 1. When the last modified date and size matches our file. (=good guess
     * that this is the same file)
     * <p>
     * 2. Our file has version 0 (=Scanned by initial scan)
     * <p>
     * 3. The remote file version is > 0 and is not deleted
     * <p>
     * This if files moved from node to node without PowerFolder. e.g. just copy
     * over windows share. Helps to identifiy same files and prevents unessesary
     * downloads.
     *
     * @param remoteFileInfos
     */
    private boolean findSameFiles(Member member,
        Collection<FileInfo> remoteFileInfos)
    {
        Reject.ifNull(remoteFileInfos, "Remote file info list is null");
        if (isFiner()) {
            logFiner("Triing to find same files in remote list with "
                + remoteFileInfos.size() + " files from " + member);
        }

        Boolean hasWrite = null;
        List<FileInfo> found = new LinkedList<>();
        for (FileInfo remoteFileInfo : remoteFileInfos) {
            FileInfo localFileInfo = getFile(remoteFileInfo);
            if (localFileInfo == null) {
                continue;
            }

            if (remoteFileInfo.isLookupInstance()) {
                logWarning("findSameFiles: Skipping remote lookup instance from "
                    + member.getNick() + " (" + member.getId() + "): "
                    + remoteFileInfo.toDetailString());
                continue;
            }
            if (localFileInfo.isLookupInstance()) {
                logWarning("findSameFiles: Skipping local lookup instance for "
                    + remoteFileInfo.toDetailString() + ", local: "
                    + localFileInfo.toDetailString());
                continue;
            }

            if (localFileInfo.isDeleted() != remoteFileInfo.isDeleted()) {
                continue;
            }

            boolean fileSizeSame = localFileInfo.getSize() == remoteFileInfo
                .getSize();
            boolean dateSame = DateUtil.equalsFileDateCrossPlattform(
                localFileInfo.getModifiedDate(),
                remoteFileInfo.getModifiedDate());
            boolean fileCaseSame = localFileInfo.getRelativeName().equals(
                remoteFileInfo.getRelativeName());

            if (localFileInfo.getVersion() < remoteFileInfo.getVersion()
                && remoteFileInfo.getVersion() > 0)
            {
                // boolean localFileNewer = Util.isNewerFileDateCrossPlattform(
                // localFileInfo.getModifiedDate(), remoteFileInfo
                // .getModifiedDate());
                if (fileSizeSame && dateSame) {
                    if (hasWrite == null) {
                        hasWrite = hasWritePermission(member);
                    }
                    if (!hasWrite) {
                        if (isFine()) {
                            logFine("Not searching same files. " + member
                                + " / " + member.getAccountInfo()
                                + " no write permission");
                        }
                        return false;
                    }

                    if (isFine()) {
                        logFine("Found identical file remotely: local "
                            + localFileInfo.toDetailString() + " remote: "
                            + remoteFileInfo.toDetailString()
                            + ". Taking over modification infos");
                    }
                    found.add(remoteFileInfo);
                }
            } else if (!fileCaseSame && dateSame && fileSizeSame) {
                if (remoteFileInfo.getVersion() >= localFileInfo.getVersion()
                    && localFileInfo.getRelativeName()
                        .compareTo(remoteFileInfo.getRelativeName()) <= 0)
                {
                    if (hasWrite == null) {
                        hasWrite = hasWritePermission(member);
                    }
                    if (!hasWrite) {
                        if (isInfo()) {
                            logInfo("Not searching same files. " + member
                                + " / " + member.getAccountInfo()
                                + " no write permission");
                        }
                        return false;
                    }

                    // Skip this fileinfo. Compare by name is performed
                    // to ensure that the FileInfo with the greatest
                    // lexographic index is taken. This is a
                    // deterministic rule to keep file db repos in sync
                    // among peers.

                    if (isFine()) {
                        logFine("Found identical file remotely with different name-case: local "
                            + localFileInfo.toDetailString()
                            + " remote: "
                            + remoteFileInfo.toDetailString()
                            + ". Taking over all infos");
                    }

                    remoteFileInfo = correctFolderInfo(remoteFileInfo);
                    found.add(remoteFileInfo);
                }
            }
        }

        if (!found.isEmpty()) {
            store(getMySelf(), found);
            filesChanged(found);
            return true;
        }
        return false;
    }

    /**
     * Tries to find same files in the list of remotefiles of all members. This
     * methods takes over the file information from remote under following
     * circumstances: See #findSameFiles(FileInfo[])
     *
     * @see #findSameFiles(Member, Collection<FileInfo>)
     */
    private void findSameFilesOnRemote() {
        for (Member member : getConnectedMembers()) {
            Collection<FileInfo> lastFileList = getFilesAsCollection(member);
            if (lastFileList != null) {
                findSameFiles(member, lastFileList);
            }
        }
    }

    /**
     * @param fInfo
     * @return the remotely found better fileinfo. null if not found.
     */
    private FileInfo findSameFile(FileInfo fInfo) {
        for (Member member : getConnectedMembers()) {
            FileInfo remoteFInfo = member.getFile(fInfo);
            if (remoteFInfo != null) {
                if (findSameFiles(member, Collections.singleton(remoteFInfo))) {
                    return fInfo.getLocalFileInfo(getController()
                        .getFolderRepository());
                }
            }
        }
        return null;
    }

    /**
     * TRAC #2072
     *
     * @param member
     * @return if this member supports the {@link Externalizable} versions of
     *         {@link FileList} and {@link FolderFilesChanged}
     */
    public boolean supportExternalizable(Member member) {
        return member.getProtocolVersion() >= Identity.PROTOCOL_VERSION_110;
    }

    /**
     * Sets the DB to a dirty state. e.g. through a change. gets stored on next
     * persisting run.
     */
    private void setDBDirty() {
        /* PFS-5884: a subfolder that borrows another folder's database has to mark THAT one. Marking
         * itself left the holder unaware that it had anything new, and only a dirty folder is ever
         * written - so the row lived in memory until the tree was unmounted and was then gone. */
        FolderInfo holderInfo = daoHolder;
        if (holderInfo != null) {
            Folder holder = holderInfo.getFolder(getController());
            if (holder != null && holder != this) {
                holder.setDBDirty();
                return;
            }
        }
        dirty = true;
    }

    /**
     * Triggers the persisting.
     */
    private void triggerPersist() {
        getController().schedule(persister, 1000L);
    }

    /**
     * Persists settings to disk.
     */
    private void persist() {
        /* PFS-5884: a subfolder that borrows another folder's database has none of its own to write.
         * loadFolderDB() skips it for that reason, and writing anyway produced a file nobody reads -
         * with nothing in it, since the rows live in the holder's database. */
        if (dao instanceof SubFolderFileInfoDAOProxy) {
            dirty = false;
            return;
        }
        if (checkIfDeviceDisconnected()) {
            if (!currentInfo.isMetaFolder()) {
                logWarning("Unable to persist database. Storage/Device disconnected: "
                    + localBase);
            }
            return;
        }
        logFiner("Persisting settings");

        if ((isDAOpopulated || getKnownItemCount() > 0)
            && Files.notExists(getSystemSubDir0()))
        {
            logWarning("Not storing folder database. Local system directory does not exists: "
                + getLocalBase());
            return;
        }

        int tries = 1;
        boolean success = storeFolderDB();
        while (!success && tries < 10) {
            try {
                // Wait a bit and try again.
                Thread.sleep(144L * tries);
            } catch (InterruptedException e) {
                break;
            }
            tries += 1;
            success = storeFolderDB();
        }
        if (tries > 1) {
            if (success) {
                logFine("Was able to write folder database, but only after "
                    + tries + " trys.");
            } else {
                logWarning("Was NOT able to write folder database, even after "
                    + tries + " trys.");
            }
        }

        // Write filelist
        if (LoggingManager.isLogToFile()
            && Feature.DEBUG_WRITE_FILELIST_CSV.isEnabled())
        {
            // And members' filelists.
            for (Member member : members.keySet()) {
                writeFilelist(member);
            }
        }
        dirty = false;
    }

    private void writeFilelist(Member member) {
        if (!LoggingManager.isLogToFile()
            || Feature.DEBUG_WRITE_FILELIST_CSV.isDisabled())
        {
            return;
        }
        // Write filelist to disk
        Debug.writeFileListCSV(getName(), member.getNick(),
            dao.findAllFiles(member.getId()), "FileList of folder " + getName()
                + ", member " + member + ':');
    }

    /*
     * Simple getters/exposing methods
     */

    /**
     * @return the local base directory
     */
    public Path getLocalBase() {
        return localBase;
    }

    public Path getPhysicalDir() {
        if (EncryptedFileSystemUtils.isCryptoInstance(localBase)) {
            return EncryptedFileSystemUtils.getPhysicalStorageLocation(localBase);
        } else {
            return localBase;
        }
    }

    /**
     * @return the dir to commit/mirror the whole folder contents to after
     *         folder has been fully updated. null if no commit should be
     *         performed
     */
    public Path getCommitDir() {
        return commitDir;
    }

    /**
     * @return the commit dir or the local base if commit dir is null.
     */
    public Path getCommitOrLocalDir() {
        if (commitDir != null) {
            return commitDir;
        }
        return localBase;
    }

    /**
     * @param commitDir
     *            the dir to commit/mirror the whole folder contents to after
     *            folder has been fully updated. null if no commit should be
     *            performed
     */
    public void setCommitDir(Path commitDir) {
        this.commitDir = commitDir;
        String confKey = PREFIX_V4 + configEntryId
            + FolderSettings.COMMIT_DIR;
        String confVal = commitDir != null ? commitDir.toAbsolutePath()
            .toString() : "";
        getController().getConfig().put(confKey, confVal);
        logInfo("Commit dir set to '" + confVal + '\'');
        getController().saveConfig();
    }

    /**
     * @return the system subdir in the local base folder. subdir gets created
     *         if not exists
     */
    public Path getSystemSubDir() {
        Path systemSubDir = getSystemSubDir0();
        if (Files.notExists(systemSubDir)) {
            if (!checkIfDeviceDisconnected()) {
                try {
                    Files.createDirectories(systemSubDir);
                    PathUtils.setAttributesOnWindows(systemSubDir, true, true);
                } catch (IOException e) {
                    logWarning(e.getMessage());
                }
            } else if (!deviceDisconnected) {
                logWarning(toString() + ": Not creating system subdir, storage/device unavailable: " + systemSubDir);
            } else if (isFine()) {
                logFine(toString() + ": Not creating system subdir, storage/device unavailable: " + systemSubDir);
            }
        }
        return systemSubDir;
    }

    /**
     * @return the system subdir if it exists, else {@code null} - never creates it. For writers in the background: a
     *         missing one is being deleted with the folder's directory, and bringing it back fails that deletion.
     */
    Path getExistingSystemSubDir() {
        Path systemSubDir = getSystemSubDir0();
        return Files.isDirectory(systemSubDir) ? systemSubDir : null;
    }

    private Path getSystemSubDir0() {
        if (localBase.toString().contains(Constants.FOLDER_WEBDAV_SUFFIX)) {
            return Controller.getMiscFilesLocation().resolve(Constants.SYSTEM_SUBDIR)
                .resolve(PathUtils.removeInvalidFilenameChars(getId()))
                .resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR);
        } else {
            return localBase.resolve(Constants.POWERFOLDER_SYSTEM_SUBDIR);
        }
    }

    /**
     * Is this directory the system subdirectory?
     *
     * @param aDir
     * @return
     */
    /**
  * @return whether this subfolder is on its way out through {@link #unshare} - anything stored about
  *         it now is deleted with it, and storing it can take other work down with it (PFC-3536)
  */
    public boolean isBeingUnshared() {
        return beingUnshared;
    }

    public boolean isSystemSubDir(Path aDir) {
        return Files.isDirectory(aDir)
            && getSystemSubDir0().equals(aDir);
    }

    /**
     * @return true if this folder is disconnected/not available at the moment.
     */
    public boolean isDeviceDisconnected() {
        return deviceDisconnected;
    }

    /**
     * Actually checks if the device is disconnected or available. Also sets the
     * property "deviceDisconnected".
     *
     * @return true if the device is disconnected. false if everything is ok.
     */
    public boolean checkIfDeviceDisconnected() {
        // Check that we still have a good local base.
        try {
            checkBaseDir(true);
        } catch (FolderException e) {
            if (isFine()) {
                if (currentInfo.isMetaFolder()) {
                    logFiner("invalid local base: " + getLocalBase() + " " + e);
                } else {
                    logFine("invalid local base: " + getLocalBase() + " " + e);
                }
            }
            return setDeviceDisconnected(true);
        }

        // #1249
        if (getKnownItemCount() > 0 && (OSUtil.isMacOS() || OSUtil.isLinux())) {
            if (!PathUtils.isWebDAVFolder(localBase))
            {
                boolean inaccessible = Files.notExists(localBase)
                    || PathUtils.getNumberOfSiblings(localBase) == 0;
                if (inaccessible) {
                    logWarning("Local base empty on linux file system, but has known files. "
                        + localBase);
                    return setDeviceDisconnected(true);
                }
            }
        }

        // Is OK!
        return setDeviceDisconnected(false);
    }

    private boolean setDeviceDisconnected(boolean disconnected) {
        boolean wasDeviceDisconnected = deviceDisconnected;
        deviceDisconnected = disconnected;

        boolean addProblem = disconnected;
        for (Problem problem : problems) {
            if (problem instanceof DeviceDisconnectedProblem) {
                if (deviceDisconnected) {
                    addProblem = false;
                } else {
                    logFine("Device reconnected");
                    removeProblem(problem);
                }
            }
        }
        if (addProblem) {
            if (currentInfo.isMetaFolder()) {
                logFine(toString() + " disconnected storage/device "
                    + getLocalBase() + ". Reconnecting...");
            } else {
                logWarning(toString() + " disconnected storage/device "
                    + getLocalBase() + ". Reconnecting...");
            }
            if (!getController().getFolderRepository()
                .handleDeviceDisconnected(this))
            {
                // Otherwise raise problem.
                addProblem(new DeviceDisconnectedProblem(currentInfo));
            }
        }

        if (wasDeviceDisconnected && !deviceDisconnected) {
            if (!currentInfo.isMetaFolder()) {
                logInfo(toString() + " storage/device reconnected " + localBase);
            }
            // Try to load db from connected device now.
            loadMetadata();

            if (Files.notExists(getSystemSubDir())) {
                try {
                    Files.createDirectories(getSystemSubDir());
                } catch (IOException e) {
                    logInfo(e.getMessage());
                }
            }

            // Re-attach folder watcher
            watcher.reconfigure(syncProfile);

            // Pull new files
            getController().getFolderRepository().getFileRequestor()
                .triggerFileRequesting(currentInfo);

            if (!currentInfo.isMetaFolder()) {
                Folder metaFolder = getController().getFolderRepository()
                    .getMetaFolder(currentInfo);
                if (metaFolder != null) {
                    metaFolder.checkIfDeviceDisconnected();
                }
            }

            // TODO Correctly init Archive
        }

        return deviceDisconnected;
    }

    public String getName() {
        return currentInfo.getName();
    }
    
    public String getLocalizedName() {
        return currentInfo.getLocalizedName();
    }

    public String getConfigEntryId() {
        return configEntryId;
    }

    public int getKnownItemCount() {
        // All! Also excluded items
        return dao.count(null, true, false);
    }

    /**
     * WARNING: Contents may change after getting the collection.
     *
     * @return a unmodifiable collection referecing the internal file database
     *         hashmap (keySet).
     */
    public Collection<FileInfo> getKnownFiles() {
        return dao.findAllFiles(null);
    }

    /**
     * WARNING: Contents may change after getting the collection.
     *
     * @return a unmodifiable collection referecing the internal directory
     *         database hashmap (keySet).
     */
    public Collection<DirectoryInfo> getKnownDirectories() {
        return dao.findAllDirectories(null);
    }

    /**
     * Deletes a directory with everything below it, marking every file on the way as deleted. Used as
     * the fallback of {@link #removeFileLocal} when the plain delete found the directory not empty
     * (PFS-2002).
     * <p>
     * PFC-3536: an interrupted subfolder below {@code file} is owned by its own folder and is left
     * untouched - the directory then stays as well, and the caller reports it. Deleting through this
     * folder dissolves such a share beforehand ({@link #unshareSubFoldersIn}), so this is the safety
     * net for a subfolder that could not be dissolved, not the normal case.
     *
     * @return {@code true} if {@code file} is gone; {@code false} if content had to be left behind -
     *         then the directory itself stays as well, and the caller must not report it as deleted
     */
    /** PFC-3646: a .PowerFolder, not this folder's own, in a directory no mounted folder sits on. */
    private boolean isLeftoverSystemSubDir(Path dir) {
        return Constants.POWERFOLDER_SYSTEM_SUBDIR.equals(dir.getFileName().toString()) && !isSystemSubDir(dir)
            && getController().getFolderRepository().findExistingFolder(dir.getParent(), false) == null;
    }

    private boolean deleteFileRecursive(FileInfo newFileInfo, Path file) throws IOException {
        if (newFileInfo.isDiretory() || Files.isDirectory(file)) {
            boolean emptied = true;
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(file, path -> Files.isDirectory(path))) {
                for (Path path : stream) {
                    /* A folder's own .PowerFolder is not content: the database in use, the search index
                     * and the archive live in there. It goes with the folder, not with a deletion, and
                     * the scanner skips it for the same reason (FolderScanner, isSystemSubDir). Left in,
                     * the deletion tried to archive and delete the running database. */
                    if (isSystemSubDir(path) || !PathUtils.isScannable(path, this)) {
                        // PFC-3646: unless no mounted folder owns it - a share dissolved after its directory moved
                        if (isLeftoverSystemSubDir(path)) {
                            logInfo(path + ": Deleting the .PowerFolder of a folder no longer mounted here");
                            PathUtils.recursiveDelete(path);
                        }
                        continue;
                    }
                    /* PFC-3543: never touch an interrupted subfolder - that subtree is owned by its own
                     * folder/DAO, so this directory cannot be emptied from here. Only the file loop
                     * below used to stop at the barrier, so the deletion descended into the subtree
                     * with lookup instances of this folder. */
                    if (isInInterruptedSubFolder(path)) {
                        logFine(path + ": Not deleted, owned by an interrupted subfolder");
                        emptied = false;
                        continue;
                    }
                    FileInfo lookupInstance = FileInfoFactory.lookupInstance(this, path);
                    FileInfo storedInfo = getFile(lookupInstance);
                    if (storedInfo == null) {
                        storedInfo = lookupInstance;
                    }
                    /* Every subdirectory, not just the first: returning from inside the loop left the
                     * rest of the tree, the direct files and this directory itself on disk, nothing was
                     * marked as deleted and nothing broadcast - so the peers synced the content back. */
                    if (!deleteFileRecursive(storedInfo, path)) {
                        emptied = false;
                    }
                }
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(file, path -> Files.isRegularFile(path))) {
                for (Path path : stream) {
                    if (!PathUtils.isScannable(path, this)) {
                        continue;
                    }
                    // PFC-3543: the files of an interrupted subfolder are not ours either.
                    if (isInInterruptedSubFolder(path)) {
                        logFine(path + ": Not deleted, owned by an interrupted subfolder");
                        emptied = false;
                        continue;
                    }
                    FileInfo lookupInstance = FileInfoFactory.lookupInstance(this, path);
                    FileInfo storedInfo = getFile(lookupInstance);
                    if (storedInfo == null) {
                        if (isFine()) {
                            logFine(this + ": Deleting unknown file: " + lookupInstance);
                        }
                        // Scan new files.
                        storedInfo = FileInfoFactory.newFile(this, path, null, getMySelf().getInfo(),
                                getController().getMySelf().getAccountInfo(), null, Files.isDirectory(path),
                                null);
                        getDAO().store(null, storedInfo);
                    } else {
                        if (isFine()) {
                            logFine(this + ": Known file found: " + lookupInstance);
                        }
                    }
                    logFileOperation("DELETED", storedInfo, storedInfo);
                    if (!deleteFile(storedInfo, path)) {
                        emptied = false;
                    }
                }
            }
            if (!emptied) {
                return false;
            }
        }
        logFileOperation("DELETED", newFileInfo, newFileInfo);
        return deleteFile(newFileInfo, file);
    }

    private boolean deleteFile(FileInfo newFileInfo, Path file) {
        return deleteFile(newFileInfo, file, null);
    }

    /**
     * Common file delete method. Either deletes the file or moves it to the
     * recycle bin.
     *
     * @param newFileInfo
     * @param file
     */
    private boolean deleteFile(FileInfo newFileInfo, Path file, FileInfo removeFileInfo) {
        Reject.ifNull(newFileInfo, "FileInfo is null");
        if (shutdown) {
            logFine(getName() + ": Already shutdown: Not deleteFile: " + newFileInfo.toDetailString() + " at " + file);
            return false;
        }

        FileInfo fileInfo = getFile(newFileInfo);

        boolean success = false;
        try {
            watcher.addIgnoreFile(newFileInfo);
            synchronized (scanLock) {
                if (fileInfo != null && fileInfo.isFile() && Files.exists(file))
                {
                    if (currentInfo.isMetaFolder() && fileInfo.getRelativeName()
                            .startsWith(METAFOLDER_LOCKS_DIR)) {
                        MetaFolderDataHandler mfdh = new MetaFolderDataHandler(
                                getController());
                        mfdh.handleRemoteLockOverwrite(removeFileInfo, file);
                    }
                    try {
                        archiver.archive(fileInfo, file, false);
                    } catch (IOException e) {
                        logWarning("Unable to move file to archive: " + file
                            + ". " + e, e);
                    }
                }
                try {
                    Files.deleteIfExists(file);
                    success = true;
                } catch (IOException ioe) {
                    // PFC-2706: Improved handling of exception.
                    if (ioe instanceof DirectoryNotEmptyException) {
                        // Let upper code retry to clean this up...
                        logFine(this + ": Directory not empty while deleting dir " + file + ". " + ioe);
                    } else if (isFine()) {
                        logFine("IOException while deleting file " + file + ". " + ioe);
                    }
                    if (checkIfDeviceDisconnected()) {
                        logWarning("Storage disconnected: Unable to delete file " + file + ". " + ioe);
                        return false;
                    } else if (Files.exists(file)) {
                        logFine("Unable to delete file " + file + ". " + ioe);
                        return false;
                    }
                }
            }
            return true;
        } finally {
            watcher.removeIgnoreFile(newFileInfo);
            // PFS-1766:
            if (success && ConfigurationEntry.EVENT_API_URL_DELETED_FILE.hasNonBlankValue(getController())) {
                new DeletedFile(getController()).of(newFileInfo).happened(true);
            }
        }
    }

    /**
     * Gets all the incoming files. That means files that exist on the remote
     * side with a higher version.
     *
     * @return the list of files that are incoming/newer available on remote
     *         side as unmodifiable collection.
     */
    public Collection<FileInfo> getIncomingFiles() {
        return getIncomingFiles(true, -1);
    }

    /**
     * Gets all the incoming files. That means files that exist on the remote
     * side with a higher version.
     *
     * @param includeDeleted
     *            true if also deleted files should be considered.
     * @return the list of files that are incoming/newer available on remote
     *         side as unmodifiable collection.
     */
    public Collection<FileInfo> getIncomingFiles(boolean includeDeleted) {
        return getIncomingFiles(includeDeleted, -1);
    }

    /**
     * Gets all the incoming files. That means files that exist on the remote
     * side with a higher version.
     *
     * @param includeDeleted
     *            true if also deleted files should be considered.
     * @param maxPerMember
     *            the aproximately maximum number of incoming files (not
     *            directories) to be included per member. This prevents the
     *            resulting Collection from abnormal growth.
     * @return the list of files that are incoming/newer available on remote
     *         side as unmodifiable collection.
     */
    public Collection<FileInfo> getIncomingFiles(boolean includeDeleted,
        int maxPerMember)
    {
        // build a temp list
        SortedMap<FileInfo, FileInfo> incomingFiles = new TreeMap<>(
            new FileInfoComparator(FileInfoComparator.BY_RELATIVE_NAME));
        // add0 expeced files
        Map<Member, Integer> incomingCount = maxPerMember > 0
            ? new HashMap<>(getMembersCount())
            : null;
        boolean revert = isRevertLocalChanges();
        for (Member member : getMembersAsCollection()) {
            if (!member.isCompletelyConnected()) {
                // disconnected or myself (=skip)
                continue;
            }
            if (!member.hasCompleteFileListFor(currentInfo)) {
                if (isFiner()) {
                    logFiner("Skipping " + member + " no complete filelist from him");
                }
                continue;
            }
            if (!hasWritePermission(member)) {
                if (isFine()) {
                    logFine("Not downloading files. " + member + " / "
                        + member.getAccountInfo() + " no write permission");
                }
                continue;
            }

            Collection<FileInfo> memberFiles = getFilesAsCollection(member);
            if (incomingCount != null) {
                incomingCount.put(member, 0);
            }
            if (memberFiles != null) {
                for (FileInfo remoteFile : memberFiles) {
                    if (incomingCount != null
                        && incomingCount.get(member) > maxPerMember)
                    {
                        continue;
                    }
                    if (remoteFile.isDeleted() && !includeDeleted) {
                        continue;
                    }

                    // Check if remote file is newer
                    FileInfo localFile = getFile(remoteFile);
                    if (revert && localFile != null) {
                        FileInfo newestFileInfo = remoteFile.getNewestVersion(this);
                        if (localFile.isNewerThan(newestFileInfo)) {
                            // Ignore/Rever local files
                            if (!newestFileInfo.getFolderInfo().isMetaFolder()) {
                                logWarning("Local change detected, but has no write permission: "
                                        + localFile.toDetailString());
                            }
                            localFile = null;
                        }
                    }
                    FileInfo alreadyIncoming = incomingFiles.get(remoteFile);
                    boolean notLocal = localFile == null;
                    boolean newerThanLocal = localFile != null
                        && remoteFile.isNewerThan(localFile);
                    // Check if this remote file is newer than one we may
                    // already have.
                    boolean newestRemote = alreadyIncoming == null
                        || remoteFile.isNewerThan(alreadyIncoming);
                    if (notLocal && remoteFile.isDeleted()) {
                        // A remote deleted file is not incoming!
                        // TODO Maby download deleted files from archive of
                        // remote?
                        // and put it directly into own recycle bin.
                        continue;
                    }
                    if (notLocal || newerThanLocal && newestRemote) {
                        // Okay this one is expected
                        if (!diskItemFilter.isExcluded(remoteFile)) {
                            incomingFiles.put(remoteFile, remoteFile);
                            if (incomingCount != null) {
                                Integer i = incomingCount.get(member);
                                incomingCount.put(member, ++i);
                            }
                        }
                    }
                }
            }
            Collection<DirectoryInfo> memberDirs = dao
                .findAllDirectories(member.getId());
            if (memberDirs != null) {
                for (DirectoryInfo remoteDir : memberDirs) {
                    if (remoteDir.isDeleted() && !includeDeleted) {
                        continue;
                    }

                    // Check if remote file is newer
                    FileInfo localFile = getFile(remoteDir);
                    FileInfo alreadyIncoming = incomingFiles.get(remoteDir);
                    boolean notLocal = localFile == null;
                    boolean newerThanLocal = localFile != null
                        && remoteDir.isNewerThan(localFile);
                    // Check if this remote file is newer than one we may
                    // already have.
                    boolean newestRemote = alreadyIncoming == null
                        || remoteDir.isNewerThan(alreadyIncoming);
                    if (notLocal && remoteDir.isDeleted()) {
                        // A remote deleted file is not incoming!
                        // TODO Maby download deleted files from archive of
                        // remote?
                        // and put it directly into own recycle bin.
                        continue;
                    }
                    if (notLocal || newerThanLocal && newestRemote) {
                        // Okay this one is expected
                        if (!diskItemFilter.isExcluded(remoteDir)) {
                            incomingFiles.put(remoteDir, remoteDir);
                        }
                    }
                }
            }
        }

        if (incomingFiles.isEmpty()) {
            logFiner("No Incoming files");
        } else {
            if (isFiner()) {
                logFiner(getName() + ":" + (incomingCount != null ? "" : "Aprox. ") + incomingFiles.size() + " incoming files");
            }
        }

        return Collections.unmodifiableCollection(incomingFiles.keySet());
    }

    /**
     * Visits all remote {@link FileInfo}s and {@link DirectoryInfo}s, that
     * <p>
     * 1) Do not exist locally or
     * <p>
     * 2) Are newer than the local version.
     *
     * @param vistor
     *            the {@link Visitor} to pass the incoming files to.
     */
    public void visitIncomingFiles(Visitor<FileInfo> vistor) {
        // add0 expeced files
        for (Member member : getMembersAsCollection()) {
            if (!member.isCompletelyConnected()) {
                // disconnected or myself (=skip)
                continue;
            }
            if (!member.hasCompleteFileListFor(currentInfo)) {
                if (isFiner()) {
                    logFiner("Skipping " + member + " no complete filelist from him");
                }
                continue;
            }
            if (!hasWritePermission(member)) {
                if (isFine()) {
                    logFine("Not downloading files. " + member + " / "
                        + member.getAccountInfo() + " no write permission");
                }
                continue;
            }

            Collection<FileInfo> memberFiles = getFilesAsCollection(member);
            if (memberFiles != null) {
                for (FileInfo fileInfo : memberFiles) {
                    if (!visitFileIfNewer(fileInfo, vistor)) {
                        // Stop visiting.
                        return;
                    }
                }
            }
            Collection<DirectoryInfo> memberDirs = dao
                .findAllDirectories(member.getId());
            if (memberDirs != null) {
                for (FileInfo fileInfo : memberDirs) {
                    if (!visitFileIfNewer(fileInfo, vistor)) {
                        // Stop visiting.
                        return;
                    }
                }
            }
        }
    }

    private boolean visitFileIfNewer(FileInfo fileInfo, Visitor<FileInfo> vistor)
    {
        // Check if remote file is newer
        FileInfo localFile = getFile(fileInfo);
        boolean notLocal = localFile == null;
        boolean remoteNewerThanLocal = localFile != null
            && fileInfo.isNewerThan(localFile);
        if (notLocal && fileInfo.isDeleted()) {
            return true;
        }
        if (notLocal || remoteNewerThanLocal) {
            // Okay this one is expected
            if (!diskItemFilter.isExcluded(fileInfo)) {
                try {
                    return vistor.visit(fileInfo);
                } catch (Exception e) {
                    logSevere("Error while visiting incoming files. " + e, e);
                }
            }
        }
        return true;
    }

    /**
     * @param member
     * @return the list of files from a member as unmodifiable collection
     */
    public Collection<FileInfo> getFilesAsCollection(Member member) {
        if (member == null) {
            throw new NullPointerException("Member is null");
        }
        return dao.findAllFiles(member.getId());
    }

    /**
     * @param member
     * @return the list of directories from a member as unmodifiable collection
     */
    public Collection<DirectoryInfo> getDirectoriesAsCollection(Member member) {
        if (member == null) {
            throw new NullPointerException("Member is null");
        }
        return dao.findAllDirectories(member.getId());
    }

    /**
     * Visits all {@link Member}s of this folder
     *
     * @param visitor
     */
    public void visitMembers(Visitor<Member> visitor) {
        for (Member member : members.keySet()) {
            if (!visitor.visit(member)) {
                return;
            }
        }
    }

    /**
     * Visits all fully connected {@link Member}s of this folder.
     *
     * @param visitor
     */
    public void visitMembersConnected(Visitor<Member> visitor) {
        for (Member member : members.keySet()) {
            if (!member.isCompletelyConnected()) {
                continue;
            }
            if (!visitor.visit(member)) {
                return;
            }
        }
    }

    /**
     * This list also includes myself!
     *
     * @return all members in a collection. The collection is a unmodifiable
     *         referece to the internal member storage. May change after has
     *         been returned!
     */
    public Collection<Member> getMembersAsCollection() {
        return Collections.unmodifiableCollection(members.values());
    }

    /**
     * @return the number of members
     */
    public int getMembersCount() {
        return members.size();
    }

    /**
     * @return the number of connected members EXCLUDING myself.
     */
    public int getConnectedMembersCount() {
        int nConnected = 0;
        for (Member member : members.values()) {
            if (member.isConnected()) {
                nConnected++;
            }
        }
        return nConnected;
    }

    /**
     * @return the number of connected and handshaked members EXCLUDING myself.
     */
    public int getCompletelyConnectedMembersCount() {
        int nConnected = 0;
        for (Member member : members.values()) {
            if (member.isCompletelyConnected()) {
                nConnected++;
            }
        }
        return nConnected;
    }

    /**
     * @return the connected and handshaked members EXCLUDING myself.
     */
    public Member[] getConnectedMembers() {
        List<Member> connected = new ArrayList<>(members.size());
        for (Member member : getMembersAsCollection()) {
            if (member.isCompletelyConnected()) {
                if (member.isMySelf()) {
                    continue;
                }
                connected.add(member);
            }
        }
        return connected.toArray(new Member[0]);
    }

    /**
     * @param member
     * @return true if that member is on this folder
     */
    public boolean hasMember(Member member) {
        if (members == null) { // FIX a rare NPE at startup
            return false;
        }
        if (member == null) {
            return false;
        }
        return members.keySet().contains(member);
    }

    /**
     * @param fInfo
     * @return if folder has this file
     */
    public boolean hasFile(FileInfo fInfo) {
        return getFile(fInfo) != null;
    }

    /**
     * @param fInfo the file to look up in the local database
     * @return the local FileInfo instance from the DAO, or the base directory info if fInfo is the base directory,
     *         or {@code null} if not found
     */
    public FileInfo getFile(FileInfo fInfo) {
        Reject.ifNull(fInfo, "FileInfo is null");
        FileInfo localInfo = dao.find(fInfo, null);
        if (localInfo != null) {
            return localInfo;
        }
        if (fInfo.isBaseDirectory()) {
            return getBaseDirectoryInfo();
        }
        return null;
    }

    /**
     * @param fInfo the file info to resolve to a disk path
     * @return the local {@link Path} for the given FileInfo. Never returns {@code null}.
     *         The file may not exist on disk — caller must check before use.
     * @throws SecurityException if the name resolves outside of the folder (INT-1844)
     */
    public Path getDiskFile(FileInfo fInfo) {
        Reject.ifFalse(fInfo.getFolderInfo().equals(currentInfo), "FolderInfo mismatch");
        Path diskFile = localBase.resolve(FileInfoFactory.encodeIllegalChars(fInfo.getRelativeName()));
        // INT-1844: Never resolve outside the folder, whatever name a peer or client announced. Callers log.
        if (!diskFile.normalize().startsWith(normalizedLocalBase)) {
            throw new SecurityException(fInfo.toDetailString() + ": Resolves outside of folder to " + diskFile);
        }
        return diskFile;
    }

    /**
     * INT-1979: A restore writes only into this folder: below its base - also where a link on the way points - never
     * into its system directory and never through a link at the target itself.
     *
     * @param target the file a restore is about to write
     * @throws SecurityException if the target leaves this folder
     */
    public void checkRestoreTarget(Path target) {
        Reject.ifNull(target, "Target");
        // Inside the vault: its paths have no links that leave it
        String refusal = PathUtils.reasonOutside(normalizedLocalBase, target,
            !EncryptedFileSystemUtils.isCryptoInstance(localBase));
        if (refusal != null) {
            throw new SecurityException(target + ": Restore target " + refusal + " - folder " + this);
        }
    }

    /**
     * INT-1979: A restore reads only a version of a file this folder's database knows, at most at the version the
     * database holds - never one only found under its name in the archive.
     *
     * @param versionInfo the archived version a restore is about to read
     * @throws SecurityException if the database of this folder does not know that version
     */
    public void checkRestoreSource(FileInfo versionInfo) {
        Reject.ifNull(versionInfo, "Version");
        FileInfo known = getFile(versionInfo);
        if (known == null || versionInfo.getVersion() > known.getVersion()) {
            throw new SecurityException(versionInfo.toDetailString() + ": Version unknown to folder " + this
                + (known != null ? ", known up to version " + known.getVersion() : ""));
        }
    }

    /**
     * @param diskFile the file on disk to look up
     * @return the local FileInfo from the DAO if found, otherwise a lookup instance (never {@code null})
     */
    public FileInfo getFileInfo(Path diskFile) {
        FileInfo lookupFileInfo = FileInfoFactory.lookupInstance(this, diskFile);
        FileInfo localFileInfo = getFile(lookupFileInfo);
        return localFileInfo != null ? localFileInfo : lookupFileInfo;
    }

    /**
     * @param relativePath the relative path within this folder
     * @return the local FileInfo from the DAO if found, otherwise a lookup instance (never {@code null})
     */
    public FileInfo getFileInfo(String relativePath) {
        FileInfo lookupFileInfo = FileInfoFactory.lookupInstance(currentInfo, relativePath);
        FileInfo localFileInfo = getFile(lookupFileInfo);
        return localFileInfo != null ? localFileInfo : lookupFileInfo;
    }

    /**
     * @return true if members are there, were files can be downloaded from.
     *         Remote nodes have to have free upload capacity.
     */
    public boolean hasUploadCapacity() {
        for (Member member : members.values()) {
            if (getController().getTransferManager().hasUploadCapacity(member))
            {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the globally unique folder ID, generate once at folder creation
     */
    public String getId() {
        return currentInfo.id;
    }

    /**
     * @return Date of the last file change for this folder.
     */
    public Date getLastFileChangeDate() {
        return statistic.getLastFileChangeDate();
    }

    /**
     * @return the date of the last maintenance.
     */
    public Date getLastDBMaintenanceDate() {
        return lastDBMaintenance;
    }

    /**
     * @return the info object of this folder
     */
    public FolderInfo getInfo() {
        return currentInfo;
    }

    void updateInfo(FolderInfo folderInfo) {
        Reject.ifNull(folderInfo, "folderInfo");
        if (currentInfo != null && folderInfo.getVersion() < currentInfo.getVersion()) {
            logWarning("New FolderInfo has lower version. current: " + currentInfo + ". new: " + folderInfo, new StackDump());
        }
        applyInfo(folderInfo);
    }

    /** Sets and persists the identity - {@link #updateInfo} with the version check. */
    private void applyInfo(FolderInfo folderInfo) {
        Reject.ifNull(folderInfo, "folderInfo");
        Reject.ifFalse(folderInfo.equals(currentInfo), "mismatch");
        if (currentInfo != null) {
            Reject.ifFalse(currentInfo.getId().equals(folderInfo.getId()), "Unable to update meta data. Folder ID mismatch");
        }
        if (!folderInfo.isMetaFolder()) {
            if (currentInfo.getVersion() != folderInfo.getVersion()) {
                logInfo(this + ": updateInfo to " + folderInfo);
            } else {
                logFine(this + ": updateInfo to " + folderInfo);
            }
        }
        this.currentInfo = folderInfo.intern(true);
        FolderInfo onDisk = FolderInfoFactory.readFrom(this);
        // Losing parent or name means this folder loads as a top folder on the next start - only a server takes the
        // parent from where it lies then (checkTopAndSubfolderRelation). A lost version alone is minor.
        boolean structural = onDisk == null
                || !Util.equals(onDisk.getParent(), currentInfo.getParent())
                || !onDisk.getName().equals(currentInfo.getName());
        if (structural
                || !onDisk.equals(currentInfo)
                || onDisk.getVersion() < currentInfo.getVersion()) {
            if (!FolderInfoFactory.writeFolderInfo(this)) {
                if (structural) {
                    logWarning(this + ": Unable to persist FolderInfo to " + getSystemSubDir0()
                        + ". Parent/name change is lost on restart"
                        + (deviceDisconnected ? " - storage/device disconnected" : ""));
                } else if (isFine()) {
                    logFine(this + ": Unable to persist FolderInfo to " + getSystemSubDir0());
                }
            }
        }
    }

    /**
     * @return the statistic for this folder
     */
    public FolderStatistic getStatistic() {
        return statistic;
    }

    /**
     * @return the {@link FileInfoDAO}. TRAC #1422
     */
    public FileInfoDAO getDAO() {
        /* PFS-5881: the holder may have arrived since. Subfolders mount side by side, so an inheriting
           one is regularly built before the interrupted folder whose database it borrows, and it then
           borrowed the top folder's instead - for good, because nothing looked again. One reference
           read per access while that is pending, nothing at all once it is settled. */
        FolderInfo pending = daoHolderPending;

        if (pending != null && getController().getFolderRepository().getFolder(pending) != null) {
            synchronized (this) {
                if (daoHolderPending != null) {
                    logInfo(this + ": " + pending.getLocalizedName() + " is mounted now - its database"
                        + " takes over the rows of this subfolder");
                    initFileInfoDAO();
                }
            }
        }
        return dao;
    }

    /**
     * @return an Invitation to this folder. Includes a intelligent opposite
     *         sync profile.
     */
    public Invitation createInvitation(FolderPermission fp) {
        Invitation inv = new Invitation(fp);
        inv.setSuggestedSyncProfile(syncProfile);
        if (syncProfile.equals(SyncProfile.BACKUP_SOURCE)) {
            inv.setSuggestedSyncProfile(SyncProfile.BACKUP_TARGET);
        } else if (syncProfile.equals(SyncProfile.BACKUP_TARGET)) {
            inv.setSuggestedSyncProfile(SyncProfile.BACKUP_SOURCE);
        } else if (syncProfile.equals(SyncProfile.HOST_FILES)) {
            inv.setSuggestedSyncProfile(SyncProfile.AUTOMATIC_DOWNLOAD);
        }
        inv.setSuggestedLocalBase(getController(), localBase);
        String username = getController().getOSClient().getUsername();
        if (StringUtils.isNotBlank(username)) {
            inv.setSender(username);
        }
        return inv;
    }

    /**
     * Ensures that default ignore patterns are set.
     */
    public void addDefaultExcludes() {
        Path pFile = getSystemSubDir().resolve(
            DiskItemFilter.PATTERNS_FILENAME);
        boolean init = Files.notExists(pFile);
        boolean wasDirty = diskItemFilter.isDirty();

        for (DefaultExcludes pattern : DefaultExcludes.values()) {
            addPattern(pattern.getPattern());
        }

        if (WinUtils.getAppDataCurrentUser() != null
            && localBase.equals(Paths.get(WinUtils.getAppDataCurrentUser())))
        {
            addPattern("PowerFolder/logs/*");
        }
        // PFC-2866
        if (UserDirectories.getDesktopDirectory() != null && localBase
            .equals(UserDirectories.getDesktopDirectory().getDirectory()))
        {
            addPattern("Boxcryptor/*");
        }
        // #2083
        if (UserDirectories.getDocumentsReported() != null
            && localBase.equals(Paths.get(UserDirectories
                .getDocumentsReported())))
        {
            logFine("My documents @ " + UserDirectories.getDocumentsReported());
            logFine("Folder @ " + localBase.toAbsolutePath());

            logWarning("Adding transition ignore patterns for My documents folder");

            // Ignore My Pictures, My Music, My Videos, PowerFolders (basedir)
            Path baseDir = getController().getFolderRepository()
                .getFoldersBasedir();
            addPattern(baseDir.getFileName().toString() + '*');

            if (UserDirectories.getDocumentsReported() != null) {
                int i = UserDirectories.getDocumentsReported().length();
                if (UserDirectories.getMusicReported() != null
                    && UserDirectories.getMusicReported().startsWith(
                        UserDirectories.getDocumentsReported()))
                {
                    addPattern(UserDirectories.getMusicReported().substring(
                        i + 1) + '*');
                }
                if (UserDirectories.getPicturesReported() != null
                    && UserDirectories.getPicturesReported().startsWith(
                        UserDirectories.getDocumentsReported()))
                {
                    addPattern(UserDirectories.getPicturesReported().substring(
                        i + 1) + '*');
                }
                if (UserDirectories.getVideosReported() != null
                    && UserDirectories.getVideosReported().startsWith(
                        UserDirectories.getDocumentsReported()))
                {
                    addPattern(UserDirectories.getVideosReported().substring(
                        i + 1) + '*');
                }
            }
        }

        if (init) {
            diskItemFilter.savePatternsTo(pFile, false);
            if (!wasDirty) {
                // Pure defaults have 0
                try {
                    Files.setLastModifiedTime(pFile, FileTime.fromMillis(0));
                } catch (IOException e) {
                    logWarning(e.getMessage());
                }
            } else {
                // PFS-457
                savePatternsToMetaFolder();
            }
        }
    }

    /**
     * Watch for harmonized sync is 100%. If so, set a new lastSync date.
     */
    private void checkLastSyncDate() {
        double percentage = statistic.getHarmonizedSyncPercentage();
        boolean newInSync = Double.compare(percentage, 100.0d) == 0;
        if (newInSync) {
            lastSyncDate = new Date();
            storeLastSyncDate();
        }
        if (isFiner()) {
            logFiner("Harmonized percentage: " + percentage + ". In sync? "
                + newInSync + ". last sync date: " + lastSyncDate
                    + " . connected: " + getCompletelyConnectedMembersCount());
        }
    }

    private void storeLastSyncDate() {
        if (shutdown) {
            return;
        }
        Path lastSyncFile = getSystemSubDir0().resolve(LAST_SYNC_INFO_FILENAME);
        if (Files.notExists(getSystemSubDir0())) {
            return;
        }
        try {
            if (Files.notExists(lastSyncFile)) {
                Files.createFile(lastSyncFile);
            }
        } catch (IOException e) {
            // Ignore.
        }
        try {
            Files.setLastModifiedTime(lastSyncFile,
                FileTime.fromMillis(lastSyncDate.getTime()));
        } catch (Exception e) {
            logWarning("Unable to update last synced date to " + lastSyncFile + " " + e);
        }
    }

    private void loadLastSyncDate() {
        Path lastSyncFile = getSystemSubDir0().resolve(
            LAST_SYNC_INFO_FILENAME);
        if (Files.exists(lastSyncFile)) {
            try {
                lastSyncDate = new Date(Files.getLastModifiedTime(lastSyncFile)
                    .toMillis());
            } catch (IOException e) {
                logWarning(e.getMessage());
            }
        } else {
            lastSyncDate = null;
        }
    }

    // Security methods *******************************************************

    // PFS-638 / PFC-3550: Caching moved to AbstractSecurityManager.

    public boolean hasReadPermission(Member member) {
        return getController().getSecurityManager().hasReadPermission(member, currentInfo);
    }

    public boolean hasWritePermission(Member member) {
        return getController().getSecurityManager().hasWritePermission(member, currentInfo);
    }

    public boolean hasAdminPermission(Member member) {
        return getController().getSecurityManager().hasAdminPermission(member, currentInfo);
    }

    public boolean hasOwnerPermission(Member member) {
        return getController().getSecurityManager().hasOwnerPermission(member, currentInfo);
    }

    // General stuff **********************************************************

    @Override
    public String toString() {
        return currentInfo.toString();
    }

    // *************** Event support
    public void addMembershipListener(FolderMembershipListener listener) {
        ListenerSupportFactory.addListener(folderMembershipListenerSupport,
            listener);
    }

    public void removeMembershipListener(FolderMembershipListener listener) {
        ListenerSupportFactory.removeListener(folderMembershipListenerSupport,
            listener);
    }

    public void addFolderListener(FolderListener listener) {
        ListenerSupportFactory.addListener(folderListenerSupport, listener);
    }

    public void removeFolderListener(FolderListener listener) {
        ListenerSupportFactory.removeListener(folderListenerSupport, listener);
    }

    private void fireMemberJoined(Member member) {
        FolderMembershipEvent folderMembershipEvent = new FolderMembershipEvent(
            this, member);
        folderMembershipListenerSupport.memberJoined(folderMembershipEvent);
    }

    private void fireMemberLeft(Member member) {
        FolderMembershipEvent folderMembershipEvent = new FolderMembershipEvent(
            this, member);
        folderMembershipListenerSupport.memberLeft(folderMembershipEvent);
    }

    private void fileChanged(FileInfo... fileInfos) {
        filesChanged(Arrays.asList(fileInfos));
    }

    private void filesChanged(final List<FileInfo> fileInfos) {
        Reject.ifNull(fileInfos, "FileInfo is null");

        // Resolve to the local database instances. A file that is not in this folder's database -
        // e.g. one inside an interrupted subfolder, which is managed by that subfolder's own
        // database (PFC-3543) - resolves to null here; skip it so it is never handed to the search
        // index (a null element NPEs in LuceneIndexManager) or broadcast. The owning subfolder
        // indexes and broadcasts it itself.
        List<FileInfo> localInfos = new ArrayList<>(fileInfos.size());
        for (FileInfo fileInfo : fileInfos) {
            FileInfo localInfo = getFile(fileInfo);
            if (localInfo != null) {
                localInfos.add(localInfo);
            }
        }
        if (localInfos.isEmpty()) {
            return;
        }

        if (searchIndexManager != null && !currentInfo.isMetaFolder()) {
            searchIndexManager.indexFiles(localInfos);
        }
        fireFilesChanged(localInfos);
        setDBDirty();

        broadcastMessages(useExt -> FolderFilesChanged.create(getInfo(), localInfos,
                diskItemFilter, useExt));
    }

    private void fireFilesChanged(List<FileInfo> fileInfos) {
        if (isFiner()) {
            logFiner("fireFileChanged: " + this);
        }
        FolderEvent folderEvent = new FolderEvent(this, fileInfos, true);
        folderListenerSupport.fileChanged(folderEvent);
    }

    private void fireFilesDeleted(Collection<FileInfo> fileInfos) {
        if (isFiner()) {
            logFiner("fireFilesDeleted: " + this);
        }
        FolderEvent folderEvent = new FolderEvent(this, fileInfos);
        folderListenerSupport.filesDeleted(folderEvent);
    }

    private void fireRemoteContentsChanged(Member from, FileList list) {
        if (isFiner()) {
            logFiner("fireRemoteContentsChanged: " + this);
        }
        FolderEvent folderEvent = new FolderEvent(this, list, from);
        folderListenerSupport.remoteContentsChanged(folderEvent);
    }

    private void fireRemoteContentsChanged(Member from, FolderFilesChanged list)
    {
        if (isFiner()) {
            logFiner("fireRemoteContentsChanged: " + this);
        }
        FolderEvent folderEvent = new FolderEvent(this, list, from);
        folderListenerSupport.remoteContentsChanged(folderEvent);
    }

    private void fireSyncProfileChanged() {
        FolderEvent folderEvent = new FolderEvent(this, syncProfile);
        folderListenerSupport.syncProfileChanged(folderEvent);
    }

    private void fireArchiveSettingsChanged() {
        FolderEvent folderEvent = new FolderEvent(this);
        folderListenerSupport.archiveSettingsChanged(folderEvent);
    }

    void fireArchivePurged() {
        FolderEvent folderEvent = new FolderEvent(this);
        folderListenerSupport.archivePurged(folderEvent);
    }

    private void fireScanResultCommited(ScanResult scanResult) {
        if (isFiner()) {
            logFiner("fireScanResultCommited: " + this);
        }
        FolderEvent folderEvent = new FolderEvent(this, scanResult);
        folderListenerSupport.scanResultCommitted(folderEvent);
    }

    /** package protected because fired by FolderStatistics */
    void notifyStatisticsCalculated() {
        checkLastSyncDate();
        checkSync();

        FolderEvent folderEvent = new FolderEvent(this);
        folderListenerSupport.statisticsCalculated(folderEvent);
    }

    /**
     * Call when a folder is being removed to clear any references.
     */
    public void clearAllProblemListeners() {
        ListenerSupportFactory.removeAllListeners(problemListenerSupport);
    }

    /**
     * This creates / removes a warning if the folder has not been synchronized
     * in a long time.
     */
    public void checkSync() {
        if (!ConfigurationEntry.FOLDER_SYNC_USE
            .getValueBoolean(getController()))
        {
            removeUnsyncedProblem();
            return;
        }
        // Calculate the date that folders should be synced by.
        int warnSeconds = syncWarnSeconds;
        if (warnSeconds == 0) {
            warnSeconds = ConfigurationEntry.FOLDER_SYNC_WARN_SECONDS
                .getValueInt(getController());
        }
        if (warnSeconds <= 0) {
            removeUnsyncedProblem();
            return;
        }
        Calendar cal = new GregorianCalendar();
        cal.add(Calendar.SECOND, -warnSeconds);
        Date warningDate = cal.getTime();

        // If others are in sync, do not warn because I can sync up with them.
        boolean othersInSync = false;
        Member me = getMySelf();
        for (Member member : members.values()) {
            double memberSync = statistic.getSyncPercentage(member);
            if (!member.equals(me) && Double.compare(memberSync, 100.0) == 0) {
                othersInSync = true;
                break;
            }
        }

        Date myLastSyncDate = lastSyncDate;
        if (myLastSyncDate != null && myLastSyncDate.before(warningDate)) {
            if (!(othersInSync && isTransferring())) {
                // Only need one of these.
                UnsynchronizedFolderProblem ufp = null;
                for (Problem problem : problems) {
                    if (problem instanceof UnsynchronizedFolderProblem) {
                        ufp = (UnsynchronizedFolderProblem) problem;
                        break;
                    }
                }
                if (ufp == null
                    && PreferencesEntry.EXPERT_MODE
                        .getValueBoolean(getController()))
                {
                    if (new Date().before(lastSyncDate)) {
                        logWarning("Last sync date in future: " + lastSyncDate);
                    }
                    Problem problem = new UnsynchronizedFolderProblem(
                        currentInfo, myLastSyncDate);
                    addProblem(problem);
                }
            }
        } else {
            removeUnsyncedProblem();
        }
    }

    private void removeUnsyncedProblem() {
        if (problems.isEmpty()) {
            return;
        }
        // Perhaps now need to remove it?
        UnsynchronizedFolderProblem ufp = null;
        for (Problem problem : problems) {
            if (problem instanceof UnsynchronizedFolderProblem) {
                ufp = (UnsynchronizedFolderProblem) problem;
                break;
            }
        }
        if (ufp != null) {
            removeProblem(ufp);
        }
    }

    public boolean isSyncPatterns() {
        return syncPatterns;
    }

    public void setSyncPatterns(boolean syncPatterns) {
        this.syncPatterns = syncPatterns;
        String syncProfKey = PREFIX_V4 + configEntryId
            + FolderSettings.SYNC_PATTERNS;
        getController().getConfig().put(syncProfKey,
            String.valueOf(syncPatterns));
        getController().saveConfig();
    }

    public int getSyncWarnSeconds() {
        return syncWarnSeconds;
    }

    /**
     * @param syncWarnSeconds
     *            The number of seconds after the folder will raise a
     *            {@link UnsynchronizedFolderProblem} if not 100% sync. 0 or
     *            lower means use default.
     */
    public void setSyncWarnSeconds(int syncWarnSeconds) {
        if (syncWarnSeconds == this.syncWarnSeconds) {
            return;
        }
        this.syncWarnSeconds = syncWarnSeconds;
        if (syncWarnSeconds != 0) {
            getController().getConfig().setProperty(
                PREFIX_V4 + configEntryId
                    + FolderSettings.SYNC_WARN_SECONDS,
                String.valueOf(syncWarnSeconds));
        } else {
            getController().getConfig().remove(
                PREFIX_V4 + configEntryId
                    + FolderSettings.SYNC_WARN_SECONDS);
        }
        getController().saveConfig();
        checkSync();
    }

    /**
     * Save patterns to metaFolder for transfer to other computers.
     */
    private void savePatternsToMetaFolder() {
        // Should the patterns be synchronized?
        if (!syncPatterns) {
            return;
        }
        if (currentInfo.isMetaFolder()) {
            return;
        }
        // Only do this for parent folders.
        FolderRepository folderRepository = getController()
            .getFolderRepository();
        Folder metaFolder = folderRepository
            .getMetaFolder(currentInfo);
        if (metaFolder == null) {
            logWarning("Could not find metaFolder for " + currentInfo);
            return;
        }
        if (metaFolder.deviceDisconnected) {
            logFiner("Not writing synced ignored patterns. Meta folder disconnected");
            return;
        }
        // Write the patterns in the meta directory.
        Path file = metaFolder.localBase.resolve(
            DiskItemFilter.PATTERNS_FILENAME);
        FileInfo fInfo = FileInfoFactory.lookupInstance(metaFolder, file);
        diskItemFilter.savePatternsTo(file, false);
        if (isFine()) {
            logFine("Saving ignore patterns to Meta folder: " + file);
        }
        metaFolder.scanChangedFile(fInfo);
    }

    /**
     * PF-1790: Shares a subdirectory as a subfolder.
     * <p>
     * PFC-3620: A caller sharing thousands of subdirectories - a migration, for example - should
     * suspend the configuration save around the bulk run via
     * {@link FolderRepository#setSuspendConfigSave(boolean)}, so the configuration is written once
     * at the end instead of once per subfolder.
     */
    public Folder share(DirectoryInfo subDirInfo) {
        Reject.ifNull(subDirInfo, "Subdirectory");
        Reject.ifFalse(subDirInfo.getFolderInfo().equals(currentInfo), "Folder mismatch");
        Reject.ifTrue(isSubFolder(), "Folder is Subfolder. Sharing subfolder only allowed from top level folder");
        // INT-1980: a subfolder there would make the system directory a folder of its own, open to its members
        Reject.ifTrue(namesSystemSubDir(subDirInfo), "Subdirectory inside the system directory");

        Folder subFolder = getController().getFolderRepository().findSubFolder(subDirInfo);
        if (subFolder != null) {
            return subFolder;
        }

        Path subDirPath = subDirInfo.getDiskFile(getController().getFolderRepository());
        FolderInfo subFolderInfo = FolderInfoFactory.newFolder(subDirInfo);
        FolderSettings folderSettings = new FolderSettings(subDirPath, getSyncProfile(), getFileArchiver().getVersionsPerFile());
        subFolder = getController().getFolderRepository().createFolder(subFolderInfo, folderSettings);
        subFolder.addDefaultExcludes();

        // From top folder:
        // Excludes
        // Archive

        logInfo(this + ": Split/Shared subdirectory " + subDirInfo + ". New subfolder: " + subFolder);

        return subFolder;
    }

    /**
     * Removes a subfolder share. The subfolder is deregistered and its
     * files remain in the top-level folder's DAO.
     *
     * @param subDirInfo the directory that identifies the subfolder to unshare
     */
    public void unshare(DirectoryInfo subDirInfo) {
        Reject.ifNull(subDirInfo, "Subdirectory");
        Reject.ifTrue(isSubFolder(), "Unshare only allowed from top level folder");

        Folder subFolder = getController().getFolderRepository().findSubFolder(subDirInfo);
        if (subFolder == null) {
            logWarning(this + ": Cannot unshare - no subfolder found for " + subDirInfo);
            return;
        }

        // The caller says why at INFO - see unshareSubFoldersIn and UnshareAction.
        logFine(this + ": Unsharing subfolder " + subFolder);
        // Nothing about this folder is worth writing any more - see Folder#beingUnshared.
        subFolder.beingUnshared = true;

        /* PFC-3543: an interrupted subfolder owns its content database. Restore the inheritance first,
         * so its rows move back into this folder while the folder still exists - otherwise everything
         * it knew about its files is dropped with it, and only a rescan brings them back, without their
         * versions, tags and modifiers. */
        if (!subFolder.getInfo().inheritsPermissions()) {
            subFolder.setInheritsPermissions(true);
        }

        /* The folder carried the directory's tags and version while it WAS that directory - hand them
         * back, advanced by this step, so the directory continues where the folder left off instead of
         * falling back to whatever its old row said (PFS-5306). */
        // PFC-3646: into the folder that owns the place - inside an interrupted subfolder that is not this one
        Folder owner = ownerOfPlace(subFolder.getInfo().locationPath());
        // PFS-5911: the directory's own tags - the restore above handed back those of an interrupted folder
        FileInfo place = FileInfoFactory.lookupDirectory(getInfo(), subFolder.getInfo().locationPath());
        if (owner != this) {
            place = FileInfoFactory.mapToSubFolder(place, owner.getInfo());
        }
        FileInfo directory = owner.getFile(place);
        FileInfo baseDirectory = subFolder.buildBaseDirectoryInfo(this, subFolder.getInfo().getVersion() + 1,
            directory != null ? directory.getTags() : null);
        if (owner != this) {
            baseDirectory = FileInfoFactory.mapToSubFolder(baseDirectory, owner.getInfo());
        }
        synchronized (owner.dbAccessLock) {
            owner.getDAO().store(null, baseDirectory);
        }
        owner.setDBDirty();

        /* PFC-3536: the subfolder's own .PowerFolder directory goes with it - index, meta folder and the
         * database it owned while interrupted are stale copies now that the directory is the top folder's
         * again, and the restore above moved its archived versions back into the top folder's archive
         * (PFC-3633). The content itself is untouched, it never lived in there. */
        getController().getFolderRepository().removeFolder(subFolder, true);
        /* PFC-3536: removeFolder also runs for a plain unmount, so nobody listening to it may throw the
         * subfolder's rows away. This is the one place that knows the share itself is over - without
         * the signal the server kept the FolderInfo, and the next share of the same directory created a
         * second one beside it. */
        getController().getFolderRepository().fireSubFolderUnshared(subFolder);
    }

    /**
     * PFC-3536: Dissolves every subfolder share that lies inside one of the given directories, before
     * they are deleted.
     * <p>
     * A subfolder inside a deleted directory used to survive the deletion, and an interrupted one made
     * the deletion impossible: its content is owned by its own folder and database, which the top
     * folder must not touch, so the directory could never become empty and never be reported as
     * deleted - the peers synchronized the content back and the customer saw it reappear.
     * {@link #unshare} is what resolves that: it restores an interrupted subfolder first, so its rows,
     * its search index and its archived versions come back into this folder, and takes the share and
     * its database rows away afterwards. What is left is an ordinary directory of this folder, and the
     * deletion below can simply delete it.
     * <p>
     * The share is gone afterwards - each one is logged - and write access to the subfolder is what
     * it takes: the same access deleting its content takes, nothing more. Demanding folder admin, as
     * the unshare API does for a share dissolved on its own, would refuse the deletion to the very
     * member who may delete every single file in it. An interrupted subfolder is no different, its own
     * permission structure does not outlive the directory it lives in. What the check does catch is
     * the interruption that ends in read access, or in none: that subfolder keeps its share, the
     * directory holding it stays with it, and everything else on the way is deleted all the same. The
     * deletion of a TOP folder is not this path at all - it runs through the service, with its own
     * check.
     *
     * @param deletingAccount
     *         the account the deletion is asked for, or {@code null} for an internal deletion - a scan
     *         found the directories gone already, and a dangling share is all that is left to clean
     *         up. For a deletion synced from another client this is the member's account, which is its
     *         session: never the {@code modifiedByAccount} of the file, which is metadata the peer
     *         sent along, names whoever last touched the file, and authorizes nothing.
     */
    private void unshareSubFoldersIn(Collection<FileInfo> fInfos, AccountInfo deletingAccount) {
        if (!isTopFolder() || currentInfo.isMetaFolder()) {
            return;
        }
        Map<DirectoryInfo, Folder> subFolders = getController().getFolderRepository().getSubFolders(this);
        if (subFolders.size() <= 1) {
            // getSubFolders always contains this folder itself, so this means: no subfolder at all.
            return;
        }
        // Innermost first - subfolders nest, and a share is dissolved from the inside out.
        List<DirectoryInfo> locations = new ArrayList<>(subFolders.keySet());
        locations.sort(new ReverseComparator<>(FileInfoComparator.getComparator(FileInfoComparator.BY_RELATIVE_NAME)));
        for (DirectoryInfo location : locations) {
            Folder subFolder = subFolders.get(location);
            if (subFolder == this || !subFolder.isSubFolder()) {
                continue;
            }
            /* PFS-5850: its directory is gone from the old place because it is being moved, not because
             * anybody deleted it. Dissolving the share here would take its permissions with it. */
            if (getController().getFolderRepository().isMoving(subFolder.getInfo())) {
                logInfo(subFolder + ": Share kept - it is being moved, not deleted");
                continue;
            }
            for (FileInfo fInfo : fInfos) {
                if (!fInfo.isDiretory() || !isAtOrBelow(location, fInfo)) {
                    continue;
                }
                if (deletingAccount != null && !getController().getSecurityManager().hasPermission(
                    deletingAccount, FolderPermission.readWrite(subFolder.getInfo())))
                {
                    logWarning(subFolder + ": Share not dissolved, no write permission on it. The"
                        + " directory holding it stays as well: " + fInfo);
                    break;
                }
                /* One line per share, and a workspace has hundreds - INFO, not a warning: it is what
                 * was asked for. Being refused IS a problem and stays a warning, above. */
                logInfo(subFolder + ": Share dissolved, the directory holding it is deleted: " + fInfo
                    + ". Its permissions are gone with it");
                unshare(location);
                break;
            }
        }
    }

    /**
     * PFC-3646: the folder that owns the place {@code relativeName} of this top folder - the innermost interrupted
     * subfolder around it, otherwise this one.
     */
    private Folder ownerOfPlace(String relativeName) {
        String parent = FileInfo.parentOfRelativeName(relativeName);
        FolderInfo enclosing = parent.isEmpty() ? null
            : FolderInfo.findEnclosingInterruptedSubFolder(currentInfo, parent);
        Folder owner = enclosing != null ? getController().getFolderRepository().getFolder(enclosing) : null;
        return owner != null ? owner : this;
    }

    /**
     * PFC-3646: An entry of this top folder that lies inside an interrupted subfolder belongs to that subfolder -
     * this folder may not touch it there. A share dissolved just before is one. Only what this folder does not know
     * itself is handed over; a row it still holds there is its own to delete.
     *
     * @return the entries this folder deletes itself
     */
    private Collection<FileInfo> handOverToOwners(Collection<FileInfo> fInfos, AccountInfo deletingAccount) {
        List<FileInfo> own = new ArrayList<>(fInfos.size());
        Map<Folder, List<FileInfo>> handedOver = new LinkedHashMap<>(0);
        for (FileInfo fInfo : fInfos) {
            Folder owner = ownerOfPlace(fInfo.getRelativeName());
            if (owner == this || getFile(fInfo) != null) {
                own.add(fInfo);
                continue;
            }
            handedOver.computeIfAbsent(owner, o -> new ArrayList<>())
                .add(FileInfoFactory.mapToSubFolder(fInfo, owner.getInfo()));
        }
        for (Map.Entry<Folder, List<FileInfo>> entry : handedOver.entrySet()) {
            logFine(this + ": Deleting " + entry.getValue() + " through " + entry.getKey());
            entry.getKey().removeFilesLocal(deletingAccount, entry.getValue(), false);
        }
        return own;
    }

    /** @return whether one of the given files is the base directory of this folder */
    private boolean containsOwnBaseDirectory(Collection<FileInfo> fInfos) {
        for (FileInfo fInfo : fInfos) {
            if (fInfo.isDiretory() && fInfo.getRelativeName().length() == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return whether {@code location} is {@code dirInfo} itself or lies below it
     */
    private static boolean isAtOrBelow(DirectoryInfo location, FileInfo dirInfo) {
        String name = location.getRelativeName();
        String dirName = dirInfo.getRelativeName();

        if (dirName.length() == 0) {
            // The base directory of the folder holds everything.
            return true;
        }
        return name.equals(dirName) || name.startsWith(dirName + '/');
    }

    /**
     * The directories are gone already - a scan found them deleted, or a peer reported them so. Nobody
     * is asking for permission at this point, the deletion has happened; what is left is the share of
     * every subfolder at or below them, which has nothing to hold on to any more.
     * <p>
     * PFC-3536: only for a directory that is REALLY gone from disk. A scan of the top folder cannot
     * tell "deleted" from "belongs to a subfolder now": the moment a directory becomes an interrupted
     * subfolder its content lives in that subfolder's own database, the top folder's scanner finds
     * nothing of its own there and reports the directory as deleted, while it stands on disk
     * untouched. Taken for a deletion, that dissolved the share the migration had created seconds
     * earlier - 42 of them in six seconds on one workspace, every one of them announced as
     * "Share dissolved" and immediately followed by the same directory being shared again. The
     * directory on disk is the one thing the two cases do not have in common.
     */
    void unshareDeletedSubFolders(Collection<FileInfo> deletedFiles) {
        List<FileInfo> deletedDirs = null;
        int keptDirs = 0;
        for (FileInfo deleted : deletedFiles) {
            if (!deleted.isDeleted() || !deleted.isDiretory()) {
                continue;
            }
            Path dir = getDiskFile(deleted);
            if (dir != null && Files.exists(dir)) {
                keptDirs++;
                continue;
            }
            if (deletedDirs == null) {
                deletedDirs = new ArrayList<>();
            }
            deletedDirs.add(deleted);
        }
        if (keptDirs > 0) {
            logFine(this + ": Kept the share below " + keptDirs + " directory(s) reported as deleted -"
                + " they are still on disk, so they were split off, not deleted");
        }
        if (deletedDirs != null) {
            unshareSubFoldersIn(deletedDirs, null);
        }
    }

    // Inner classes **********************************************************

    /**
     * Persister task, persists settings from time to time.
     */
    private class Persister extends TimerTask {
        @Override
        public synchronized void run() {
            if (shutdown) {
                return;
            }
            if (dirty) {
                persist();
            }
            if (diskItemFilter.isDirty() && !checkIfDeviceDisconnected()) {
                diskItemFilter.savePatternsTo(getSystemSubDir().resolve(
                    DiskItemFilter.PATTERNS_FILENAME), true);
                if (!shutdown) {
                    savePatternsToMetaFolder();
                }
            }
        }

        @Override
        public String toString() {
            return "FolderPersister for '" + Folder.this;
        }

    }
}
