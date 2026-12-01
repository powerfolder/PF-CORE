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
package de.dal33t.powerfolder.light;

import com.google.protobuf.AbstractMessage;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.d2d.D2DObject;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.Lock;
import de.dal33t.powerfolder.protocol.FileInfoProto;
import de.dal33t.powerfolder.security.SecurityManagerClient;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.os.OSUtil;

import java.io.*;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * File information of a local or remote file. NEVER USE A CONSTRUCTOR OF THIS
 * CLASS. YOU ARE DOING IT WRONG!. Use {@link FileInfoFactory}
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.33 $
 */
public class FileInfo implements Serializable, DiskItem, Cloneable, D2DObject {

    public static final String UNIX_SEPARATOR = "/";
    private static final Logger log = Logger
            .getLogger(FileInfo.class.getName());

    /**
     * #1531: If this system should ignore cases of files in
     * {@link #equals(Object)} and {@link #hashCode()}
     */
    public static final boolean IGNORE_CASE = OSUtil.isWindowsSystem()
            || OSUtil.isMacOS();

    public static final AccountInfo UNKNOWN_FROM_ARCHIVE =
            new AccountInfo("unknown_from_archive", "unknown_from_archive", "Unknown");

    public static final String PROPERTYNAME_FILE_NAME = "fileName";
    public static final String PROPERTYNAME_SIZE = "size";
    public static final String PROPERTYNAME_MODIFIED_BY = "modifiedBy";
    public static final String PROPERTYNAME_LAST_MODIFIED_DATE = "lastModifiedDate";
    public static final String PROPERTYNAME_VERSION = "version";
    public static final String PROPERTYNAME_DELETED = "deleted";
    public static final String PROPERTYNAME_FOLDER_INFO = "folderInfo";

    /**
     * INT-1990/INT-1994: The classes of a file of FileInfos (folder database, archive and download metadata) for
     * {@link LookAheadObjectInputStream#openFile}: the light classes, the account of a server under its class name of
     * earlier versions (read as a plain account) and the given classes.
     */
    public static Set<String> fileClasses(String... classes) {
        String[] all = new String[classes.length + 2];
        all[0] = "de.dal33t.powerfolder.light.";
        all[1] = SecurityManagerClient.LEGACY_NULL_ACCOUNT_CLASS;
        System.arraycopy(classes, 0, all, 2, classes.length);
        return LookAheadObjectInputStream.fileClasses(all);
    }

    /*
     * WARNING: Changing this value causes SIGNIFICANT problems and is virtually never the right
     * move: every serialized instance becomes unreadable (InvalidClassException) - stored folder
     * databases as well as wire messages from nodes still running the old value. Adding fields
     * is a serialization-COMPATIBLE change under the SAME UID; see the detailed note on
     * FolderInfo#serialVersionUID.
     */
    private static final long serialVersionUID = 100L;

    /**
     * Unix-style separated path of the file relative to the folder base dir. So
     * like 'myFile.txt' or 'directory/myFile.txt' or
     * 'directory/subdirectory/myFile.txt'.
     */
    private String fileName;

    // PFC-2352
    private String oid;
    private String hashes;
    private String tags;

    /**
     * The size of the file
     */
    private Long size;

    /**
     * modified info *
     * <p>
     * Actually 'final'. Only non-final because of serialization readObject()
     * MemberInfo.intern();
     */
    private MemberInfo modifiedBy;
    /**
     * PFC-2571
     */
    private AccountInfo modifiedByAccount;
    /**
     * modified in folder on date
     */
    private Date lastModifiedDate;

    /**
     * Version number of this file
     */
    private int version;

    /**
     * the deleted flag
     */
    private boolean deleted;

    /**
     * the folder.
     * <p>
     * Actually 'final'. Only non-final because of serialization readObject()
     * folderInfo.intern();
     */
    private FolderInfo folderInfo;

    // Caching -----------------------------------

    /**
     * The cached hash info.
     */
    private transient int hash;

    /**
     * Contains some cached string.
     */
    private transient Reference<FileInfoStrings> cachedStrings;

    protected FileInfo() {
        // ONLY for backward compatibility to MP3FileInfo

        fileName = null;
        oid = null;
        hashes = null;
        tags = null;
        size = null;
        modifiedBy = null;
        lastModifiedDate = null;
        version = 0;
        deleted = false;
        folderInfo = null;
    }

    protected FileInfo(String relativeName, String oid, Long size,
                       MemberInfo modifiedByDevice, AccountInfo modifiedByAccount, Date lastModifiedDate, int version,
                       String hashes, boolean deleted, String tags, FolderInfo folderInfo) {
        Reject.ifNull(folderInfo, "folder is null!");
        Reject.ifNull(relativeName, "relativeName is null!");
        this.fileName = requireSafeRelativeName(relativeName);
        this.oid = oid;
        this.hashes = hashes;
        this.tags = tags;
        this.size = size;
        this.modifiedBy = modifiedByDevice;
        if (this.modifiedByAccount != UNKNOWN_FROM_ARCHIVE) {
            this.modifiedByAccount = modifiedByAccount;
        }
        this.lastModifiedDate = lastModifiedDate;
        this.version = version;
        this.deleted = deleted;
        this.folderInfo = folderInfo;

        if (Feature.LOG_FILEINFO_MISSING_MODIFIED_BY_ACCOUNT.isEnabled()) {
            if (modifiedByAccount == null
                    && log.isLoggable(Level.WARNING)
                    && !folderInfo.isMetaFolder()
                    && !folderInfo.getName().endsWith(Constants.FOLDER_SERVER_MAINTENANCE)
                    && !relativeName.equalsIgnoreCase(PathUtils.DESKTOP_INI_FILENAME)
                    && !folderInfo.isSubFolder()) {

                log.log(Level.INFO, this.toDetailString() + ": Missing account information", new StackDump());
            }
        }

        validate();
    }

    protected FileInfo(FolderInfo folder, String relativeName, Date modificationDate, AccountInfo modifiedByAccount) {
        Reject.ifNull(folder, "folder is null!");
        Reject.ifNull(relativeName, "relativeName is null!");
        this.fileName = requireSafeRelativeName(relativeName);
        this.folderInfo = folder;
        this.lastModifiedDate = modificationDate;
        if (this.modifiedByAccount != UNKNOWN_FROM_ARCHIVE) {
            this.modifiedByAccount = modifiedByAccount;
        }

        oid = null;
        hashes = null;
        tags = null;
        size = null;
        modifiedBy = null;
        version = 0;
        deleted = false;
    }

    /**
     * FileInfo
     * Init from D2D message
     *
     * @param mesg Message to use data from
     * @author Christoph Kappel <kappel@powerfolder.com>
     **/

    public FileInfo(AbstractMessage mesg) {
        initFromD2D(mesg);
    }

    /**
     * Syncs fileinfo with diskfile. If diskfile has other lastmodified date
     * that this. Assume that file has changed on disk and update its modified
     * info.
     *
     * @param folder   the folder to sync with
     * @param diskFile the diskfile of this file, not gets it from controller !
     * @param changingAccount the account which is responsible for the change.
     * @return the new FileInfo if the file was synced or null if the file is in
     * sync
     */
    public FileInfo syncFromDiskIfRequired(Folder folder, Path diskFile, AccountInfo changingAccount) {
        Reject.ifNull(folder, "Folder is null");
        Reject.ifFalse(folder.getInfo().equals(folderInfo), "Folder mismatch");
        if (diskFile == null) {
            throw new NullPointerException("diskFile is null");
        }
        String diskFileName = FileInfoFactory.decodeIllegalChars(diskFile.getFileName().toString());
        boolean nameMatch = fileName.endsWith(diskFileName);

        if (!nameMatch && IGNORE_CASE) {
            // Try harder if ignore case
            nameMatch = diskFileName.equalsIgnoreCase(getFilenameOnly());
        }

        // Check if files match
        if (!nameMatch && !isBaseDirectory()) {
            throw new IllegalArgumentException(
                    "Diskfile does not match fileinfo name '" + getFilenameOnly()
                            + "', details: " + toDetailString() + ", diskfile name '"
                            + diskFile.getFileName().toString() + "', path: "
                            + diskFile);
        }

        // if (!diskFile.exists()) {
        // log.warning("File does not exsists on disk: " + toDetailString());
        // }

        if (!inSyncWithDisk(diskFile)) {
            MemberInfo mySelf = folder.getController().getMySelf().getInfo();
            if (changingAccount == null) {
                changingAccount = folder.getController().getMySelf().getAccountInfo();
            }
            if (Files.exists(diskFile)) {
                // PFC-2352: TODO: Calc new hashes
                String newHashes = null;
                return FileInfoFactory.modifiedFile(this, folder, diskFile, mySelf, changingAccount, newHashes);
            } else {
                return FileInfoFactory.deletedFile(this, mySelf, changingAccount, new Date());
            }
        }

        return null;
    }

    /**
     * @param diskFile the file on disk.
     * @return true if the fileinfo is in sync with the file on disk.
     */
    public boolean inSyncWithDisk(Path diskFile) {
        return inSyncWithDisk0(diskFile, false);
    }

    /**
     * @param diskFile             the file on disk.
     * @param ignoreSizeAndModDate ignore the reported size of the diskfile/dir.
     * @return true if the fileinfo is in sync with the file on disk.
     */
    protected boolean inSyncWithDisk0(Path diskFile,
                                      boolean ignoreSizeAndModDate) {
        Reject.ifNull(diskFile, "Diskfile is null");

        // PFC-2849:
        boolean diskFileDeleted;
        Map<String, Object> attrs;
        try {
            attrs = Files.readAttributes(diskFile,
                    "size,lastModifiedTime,isDirectory");
            diskFileDeleted = false;
        } catch (FileNotFoundException | NoSuchFileException e) {
            diskFileDeleted = true;
            attrs = null;
        } catch (IOException e) {
            diskFileDeleted = Files.notExists(diskFile);
            if (!diskFileDeleted) {
                log.warning("Could not access file attributes of file "
                        + diskFile.toAbsolutePath().toString() + ", "
                        + toDetailString() + ", " + e.toString());
                return false;
            }
            attrs = null;
        }

        boolean existanceSync = diskFileDeleted && deleted || !diskFileDeleted
                && !deleted;

        if (!existanceSync) {
            return false;
        }

        boolean diskIsDirectory;
        long diskLastMod;
        long diskSize;

        if (!diskFileDeleted) {
            try {
                diskSize = (Long) attrs.get("size");
                diskLastMod = ((FileTime) attrs.get("lastModifiedTime"))
                        .toMillis();
                diskIsDirectory = (Boolean) attrs.get("isDirectory");
            } catch (Exception e) {
                log.warning("Could not access file attributes of file "
                        + diskFile.toAbsolutePath().toString() + ", "
                        + toDetailString() + ", " + e.toString());
                return false;
            }

            if (ignoreSizeAndModDate) {
                boolean dirFileSync = isDiretory() && diskIsDirectory;
                return dirFileSync;
            }
            boolean lastModificationSync = DateUtil
                    .equalsFileDateCrossPlattform(diskLastMod,
                            lastModifiedDate.getTime());
            if (!lastModificationSync) {
                return false;
            }

            boolean sizeSync = size == diskSize;
            return sizeSync;
        }
        return true;
        // return existanceSync && lastModificationSync && sizeSync;
    }

    /**
     * @return the name , relative to the folder base.
     */
    @Override
    public String getRelativeName() {
        return fileName;
    }

    /**
     * @return The filename (including the path from the base of the folder)
     * converted to lowercase
     */
    @Override
    public String getLowerCaseFilenameOnly() {
        FileInfoStrings strings = getStringsCache();
        if (strings.getLowerCaseName() == null) {
            strings.setLowerCaseName(fileName.toLowerCase());
        }
        return strings.getLowerCaseName();
    }

    private FileInfoStrings getStringsCache() {
        FileInfoStrings stringsRef = cachedStrings != null ? cachedStrings
                .get() : null;
        if (stringsRef == null) {
            // Cache miss. create new entry
            stringsRef = new FileInfoStrings();
            cachedStrings = new WeakReference<FileInfoStrings>(stringsRef);
        }
        return stringsRef;
    }

    /**
     * @return everything after the last point (.) in the fileName in upper case
     */
    @Override
    public String getExtension() {
        String tmpFileName = getFilenameOnly();
        int index = tmpFileName.lastIndexOf('.');
        if (index == -1) {
            return "";
        }
        return tmpFileName.substring(index + 1).toUpperCase();
    }

    /**
     * Gets the filename only, without the directory structure
     *
     * @return the filename only of this file.
     */
    @Override
    public String getFilenameOnly() {
        FileInfoStrings strings = getStringsCache();
        if (strings.getFileNameOnly() == null) {
            strings.setFileNameOnly(getFilenameOnly0());
        }
        return strings.getFileNameOnly();
    }

    private String getFilenameOnly0() {
        int index = fileName.lastIndexOf('/');
        if (index > -1) {
            return fileName.substring(index + 1);
        } else {
            return fileName;
        }
    }

    public String getOID() {
        return oid;
    }

    public String getHashes() {
        return hashes;
    }

    public String getTags() {
        return tags;
    }

    /**
     * @return the tags parsed into single values (never null, empty when untagged). PFS-5306
     */
    public List<String> getTagsList() {
        return TagUtil.parse(tags);
    }

    /**
     * @return if this file was deleted.
     */
    public boolean isDeleted() {
        return deleted;
    }

    /**
     * @param repo
     * @return if this file is expected.
     */
    public boolean isExpected(FolderRepository repo) {
        if (deleted) {
            return false;
        }
        Folder folder = repo.getFolder(folderInfo);
        if (folder == null) {
            return false;
        }
        return !folder.isKnown(this);
    }

    /**
     * @param controller
     * @return if this file is currently downloading
     */
    public boolean isDownloading(Controller controller) {
        return controller.getTransferManager().isDownloadingActive(this);
    }

    /**
     * @param controller
     * @return if this file is currently uploading
     */
    public boolean isUploading(Controller controller) {
        return controller.getTransferManager().isUploading(this);
    }

    /**
     * @param controller
     * @return if the diskfile exists
     */
    public boolean diskFileExists(Controller controller) {
        Path diskFile = getDiskFile(controller.getFolderRepository());
        return diskFile != null && Files.exists(diskFile);
    }

    /**
     * @return the size of the file.
     */
    @Override
    public long getSize() {
        return size;
    }

    /**
     * @return the device this file was lasted changed on.
     */
    @Override
    public MemberInfo getModifiedBy() {
        return modifiedBy;
    }

    /**
     * @return the account info this file was lasted changed on.
     */
    public AccountInfo getModifiedByAccount() {
        return modifiedByAccount;
    }

    /**
     * PFS-5902: The placeholder of a version recovered from the archive names no actual account.
     *
     * @return the account this file was last changed by, {@code null} if not known.
     */
    public AccountInfo getModifiedByKnownAccount() {
        return UNKNOWN_FROM_ARCHIVE.equals(modifiedByAccount) ? null : modifiedByAccount;
    }

    /**
     * @return the modification date.
     */
    @Override
    public Date getModifiedDate() {
        return lastModifiedDate;
    }

    /**
     * @return the version of the file.
     */
    public int getVersion() {
        return version;
    }

    public boolean isLookupInstance() {
        return size == null;
    }

    @Override
    public boolean isDiretory() {
        return false;
    }

    @Override
    public boolean isFile() {
        return true;
    }

    public boolean isBaseDirectory() {
        return StringUtils.isBlank(fileName);
    }

    /**
     * @return a lookup instance of the subdirectory this {@link FileInfo} is
     * located in.
     */
    public DirectoryInfo getDirectory() {
        int i = fileName.lastIndexOf('/');
        if (i < 0) {
            return FileInfoFactory.createBaseDirectoryInfo(folderInfo);
        }
        String dirName = fileName.substring(0, i);
        return FileInfoFactory.lookupDirectory(folderInfo, dirName);
    }

    // PFC-1962: Deligating methods.

    public boolean lock(Controller controller) {
        return controller.getFolderRepository().getLocking().lock(this);
    }

    public boolean lock(Controller controller, AccountInfo by) {
        return controller.getFolderRepository().getLocking().lock(this, by);
    }

    public boolean unlock(Controller controller) {
        return controller.getFolderRepository().getLocking().unlock(this);
    }

    /** PFS-5842: removes the lock and records {@code by} as the one who removed it. */
    public boolean unlock(Controller controller, AccountInfo by) {
        return controller.getFolderRepository().getLocking().unlock(this, by);
    }

    public boolean isLocked(Controller controller) {
        return controller.getFolderRepository().getLocking().isLocked(this);
    }

    /**
     * @param controller
     * @return The lock for this FileInfo or {@code null} if there is no lock OR the lock file could not be read
     */
    public Lock getLock(Controller controller) {
        return controller.getFolderRepository().getLocking().getLock(this);
    }

    // PFC-1962: End

    /**
     * @param ofInfo the other fileinfo.
     * @return if this file is newer than the other one. By file version, or
     * file modification date if version of both =0
     */
    public boolean isNewerThan(FileInfo ofInfo) {
        return isNewerThan(ofInfo, false);
    }

    protected boolean isNewerThan(FileInfo ofInfo, boolean ignoreLastModified) {
        if (ofInfo == null) {
            throw new NullPointerException("Other file is null");
        }
        if (version == ofInfo.version) {
            if (ignoreLastModified) {
                return false;
            }
            return DateUtil.isNewerFileDateCrossPlattform(lastModifiedDate,
                    ofInfo.lastModifiedDate);

            // Same: Then size
        }
        return version > ofInfo.version;
    }

    /**
     * Also considers myself.
     *
     * @param repo the folder repository
     * @return if there is a newer version available of this file
     */
    public boolean isNewerAvailable(FolderRepository repo) {
        FileInfo newestFileInfo = getNewestVersion(repo);
        return newestFileInfo != null && newestFileInfo.isNewerThan(this);
    }

    /**
     * Also considers myself
     *
     * @param repo
     * @return the newest available version of this file
     */
    public FileInfo getNewestVersion(FolderRepository repo) {
        Reject.ifNull(repo, "FolderRepository");
        Folder folder = getFolder(repo);
        if (folder == null) {
            if (log.isLoggable(Level.FINER)) {
                log.finer("Unable to determine newest version. Folder not joined "
                        + folderInfo);
            }
            return null;
        }
        return getNewestVersion(folder);
    }

    /**
     * Also considers myself
     *
     * @param folder the folder of this FileInfo
     * @return the newest available version of this file
     */
    public FileInfo getNewestVersion(Folder folder) {
        Reject.ifFalse(folderInfo.equals(folder.getInfo()), "Folder mismatch");

        FileInfo newestVersion = null;
        for (Member member : folder.getMembersAsCollection()) {
            FileInfo remoteFile = member.getFile(this);
            if (remoteFile == null) {
                continue;
            }
            if (!remoteFile.isValid()) {
                continue;
            }
            // Check if remote file in newer
            if (newestVersion == null || remoteFile.isNewerThan(newestVersion)) {
                // HACK(tm)
                if (!ServerClient.SERVER_HANDLE_MESSAGE_THREAD.get()
                        && !folder.hasWritePermission(member)) {
                    continue;
                }
                newestVersion = remoteFile;
            }
        }
        return newestVersion;
    }

    /**
     * @param repo
     * @return the newest available version of this file, excludes deleted
     * remote files
     */
    public FileInfo getNewestNotDeletedVersion(FolderRepository repo) {
        if (repo == null) {
            throw new NullPointerException("FolderRepo is null");
        }
        Folder folder = getFolder(repo);
        if (folder == null) {
            log.warning("Unable to determine newest version. Folder not joined "
                    + folderInfo);
            return null;
        }
        FileInfo newestVersion = null;
        for (Member member : folder.getMembersAsCollection()) {
            if (member.isCompletelyConnected() || member.isMySelf()) {
                // Get remote file
                FileInfo remoteFile = member.getFile(this);
                if (remoteFile == null || remoteFile.deleted) {
                    continue;
                }
                // Check if remote file is newer
                if (newestVersion == null
                        || remoteFile.isNewerThan(newestVersion)) {
                    // HACK(tm)
                    if (!ServerClient.SERVER_HANDLE_MESSAGE_THREAD.get()
                            && !folder.hasWritePermission(member)) {
                        continue;
                    }
                    // log.finer("Newer version found at " + member);
                    newestVersion = remoteFile;
                }
            }
        }
        return newestVersion;
    }

    /**
     * Resolves a file from local disk by folder repository, File MAY NOT Exist!
     * Returns null if folder was not found
     *
     * @param repo
     * @return the file.
     */
    public Path getDiskFile(FolderRepository repo) {
        Reject.ifNull(repo, "Repo is null");

        Folder folder = getFolder(repo);
        if (folder == null) {
            return null;
        }
        return folder.getDiskFile(this);
    }

    /**
     * Resolves a file from local disk by folder, File MAY NOT Exist!
     *
     * @param folder
     * @return the file.
     */
    public Path getDiskFile(Folder folder) {
        Reject.ifNull(folder, "folder is null");
        return folder.getDiskFile(this);
    }

    /**
     * Resolves a FileInfo from local folder db by folder repository, File MAY
     * NOT Exist! Returns null if folder was not found
     *
     * @param repo
     * @return the FileInfo which is is in my own DB/knownfiles.
     */
    public FileInfo getLocalFileInfo(FolderRepository repo) {
        Reject.ifNull(repo, "Repo is null");
        Folder folder = getFolder(repo);
        if (folder == null) {
            return null;
        }
        FileInfo localInfo = folder.getFile(this);
        if (localInfo != null) {
            return localInfo;
        }
        // PFC-3543/PFC-3575: a location inside an interrupted subfolder has its row in the
        // subfolder's OWN database - the addressed folder cannot know it. Resolve through the
        // subfolder, so every caller (the JSON "local" flag, downloads, ...) finds the file where
        // it actually lives. No-op while the feature is off: there are no barriers then.
        FolderInfo interrupted = FolderInfo.findEnclosingInterruptedSubFolder(folderInfo, getRelativeName());
        if (interrupted == null) {
            return null;
        }
        Folder subFolder = repo.getFolder(interrupted);
        String subRelativeName = FolderInfo.relativeNameIn(interrupted, folderInfo, getRelativeName());
        if (subFolder == null || subRelativeName == null) {
            return null;
        }
        return subFolder.getFile(FileInfoFactory.lookupInstance(interrupted, subRelativeName, isDiretory()));
    }

    /**
     * @return the folderinfo this file belongs to.
     */
    @Override
    public FolderInfo getFolderInfo() {
        return folderInfo;
    }

    /**
     * @param repo the folder repository.
     * @return the folder for this file.
     */
    public Folder getFolder(FolderRepository repo) {
        if (repo == null) {
            throw new NullPointerException("Repository is null");
        }
        return repo.getFolder(folderInfo);
    }

    /*
     * General
     */

    /**
     * @param otherFile
     * @return true if the file name, version and date is equal.
     */
    public boolean isVersionDateAndSizeIdentical(FileInfo otherFile) {
        if (otherFile == null) {
            return false;
        }
        if (version != otherFile.version) {
            // This is quick do it first
            return false;
        }
        if (!Util.equals(size, otherFile.size)) {
            return false;
        }
        if (!equals(otherFile)) {
            // not equals, return
            return false;
        }
        return lastModifiedDate == null || otherFile.lastModifiedDate == null
                || lastModifiedDate.equals(otherFile.lastModifiedDate);
    }

    /**
     * PFC-2352.
     *
     * @param hash
     * @return true if the hash matches any of the file hashes.
     */
    public boolean isMatchingHash(String hash) {
        Reject.ifBlank(hash, "Hash");
        if (StringUtils.isBlank(hashes)) {
            return false;
        }
        return hashes.contains(hash);
    }

    public boolean isInSubFolder(FolderInfo subFolderInfo) {
        Reject.ifNull(subFolderInfo, "SubFolderInfo");
        Reject.ifFalse(subFolderInfo.isSubFolder(), "Must be subfolder");

        if (folderInfo.equals(subFolderInfo)) {
            return true;
        }

        String filePath = this.getRelativeName();
        String subPath = "";
        if (!subFolderInfo.getParent().getRelativeName().isEmpty()) {
            subPath += subFolderInfo.getParent().getRelativeName() + '/';
        }
        subPath += subFolderInfo.getName();
        return isAtOrBelow(filePath, subPath);
    }

    /**
     * PFC-3543: Whether this item belongs to the given subfolder - its root node included. Used by the
     * interrupt data isolation: everything this matches is owned by the subfolder's own database and
     * must stay out of the top folder's.
     * <p>
     * PFC-3575: the root node used to be EXCLUDED here, so it stayed behind in the top folder to keep
     * the subfolder listed and resolvable. That was the pragmatic first step and it cost more than it
     * bought: the row is indistinguishable from real content, so the scanner kept re-discovering it
     * while the DAO guard kept rejecting the store (a permanent warning loop), readers could not tell
     * which database owns the location, and its visibility had to be handled as a DENY list - filter it
     * out wherever someone remembers to. The subfolder is now surfaced by
     * {@code FolderView}, which SYNTHESIZES the entry for callers who may see it (an allow list), and
     * resolved through the repository's subfolders instead of through this row.
     */
    public boolean isInsideSubFolder(FolderInfo subFolderInfo) {
        Reject.ifNull(subFolderInfo, "SubFolderInfo");
        Reject.ifFalse(subFolderInfo.isSubFolder(), "Must be subfolder");

        String subPath = "";
        if (!subFolderInfo.getParent().getRelativeName().isEmpty()) {
            subPath += subFolderInfo.getParent().getRelativeName() + '/';
        }
        subPath += subFolderInfo.getName();
        String filePath = this.getRelativeName();
        return filePath != null
            && (filePath.equals(subPath) || filePath.startsWith(subPath + '/'));
    }

    public boolean isInSubFolder(String subFolderPath) {
        Reject.ifNull(subFolderPath, "subFolderPath");

        if (subFolderPath == null || subFolderPath.isBlank()) {
            return true;
        }
        return isAtOrBelow(getRelativeName(), subFolderPath);
    }

    /**
     * PFS-5700: whether a path IS the given location or sits below it, comparing whole segments. A bare
     * {@code startsWith} let the sibling "Team2" pass as content of the shared "Team" - the neighbour's
     * rows were then mapped into the subfolder, with a name nobody there may see.
     */
    private static boolean isAtOrBelow(String path, String location) {
        if (path == null) {
            return false;
        }
        int length = location.length();
        if (!path.startsWith(location)) {
            return false;
        }
        return path.length() == length || path.charAt(length) == '/';
    }

    @Override
    public int hashCode() {
        if (hash == 0) {
            // Cache the hashcode
            hash = hashCode0();
        }
        return hash;
    }

    private int hashCode0() {
        int hash = IGNORE_CASE ? fileName.toLowerCase().hashCode() : fileName
                .hashCode();
        hash += folderInfo.hashCode();
        return hash;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other instanceof FileInfo) {
            FileInfo otherInfo = (FileInfo) other;
            boolean caseMatch = Util.equalsRelativeName(fileName,
                    otherInfo.fileName);
            return caseMatch && Util.equals(folderInfo, otherInfo.folderInfo);
        }

        return false;
    }

    @Override
    public String toString() {
        return '[' + folderInfo.getName() + '/' + folderInfo.getId() + '/' + folderInfo.getVersion() + "]:" + (deleted ? "(del) /" : "/")
                + fileName;
    }

    /**
     * appends to buffer
     *
     * @param str the stringbuilder to add the detail info to.
     */
    private void toDetailString(StringBuilder str) {
        str.append(this);
        str.append(", size: ");
        str.append(size);
        str.append(" bytes, version: ");
        str.append(version);
        if (isDeleted()) {
            str.append(", deleted: ");
        } else {
            str.append(", modified: ");
        }
        str.append(lastModifiedDate);
        str.append(" (");
        if (lastModifiedDate != null) {
            str.append(lastModifiedDate.getTime());
        } else {
            str.append("-n/a-");
        }
        str.append(") by ");
        if (modifiedByAccount != null) {
            str.append(modifiedByAccount.getUsername());
        } else {
            str.append("(unknown)");
        }
        if (modifiedBy != null) {
            str.append(" on ");
            str.append(modifiedBy.nick);
        }
    }

    public String toDetailString() {
        StringBuilder str = new StringBuilder();
        toDetailString(str);
        return str.toString();
    }

    /**
     * @return true if this instance is valid. false if is broken,e.g. Negative
     * Time
     */
    public boolean isValid() {
        try {
            validate();
            return true;
        } catch (Exception e) {
            log.log(Level.WARNING, "Invalid: " + toDetailString() + ". " + e);
            return false;
        }
    }

    /**
     * Validates the state of the FileInfo. This should actually not be public -
     * checks should be made while constructing this class (by
     * constructor/deserialization).
     *
     * @throws IllegalArgumentException if the state is corrupt
     */
    private void validate() {
        Reject.ifNull(lastModifiedDate, "Modification date is null");
        if (lastModifiedDate.getTime() < 0) {
            throw new IllegalStateException("Modification date is invalid: "
                    + lastModifiedDate + ": " + toDetailString());
        }
        Reject.ifTrue(StringUtils.isEmpty(fileName), "Filename is empty");
        char lastChar = fileName.charAt(fileName.length() - 1);
        if (lastChar == '/' || lastChar == '\\') {
            throw new IllegalStateException("Filename ends with slash: "
                    + fileName + ": " + toDetailString());
        }

        //Reject.ifNull(size, "Size is null");
        //Reject.ifFalse(size < 0, "Negative file size");
        Reject.ifNull(folderInfo, "FolderInfo is null");
    }

    /**
     * PFS-3537 Temporary change
     * @param by
     */
    public void increaseVersion(int by) {
        version += by;
    }

    // Serialization optimization *********************************************

    private void readObject(ObjectInputStream in) throws IOException,
            ClassNotFoundException {
        in.defaultReadObject();

        // #2037: Removed internalization
        // fileName = fileName.intern();

        // Oh! Default value. Better recalculate hashcode cache
        // if (hash == 0) {
        // hash = hashCode0();
        // }

        folderInfo = folderInfo != null ? folderInfo.internFromPeer() : null;
        modifiedBy = modifiedBy != null ? modifiedBy.intern() : null;
        // PFC-2571
        modifiedByAccount = modifiedByAccount != null ? modifiedByAccount.intern() : null;

        // PFC-3428
        fileName = fileName;
        // #2159: Remove / in front and end of filename
        if (fileName.endsWith("/")) {
            fileName = fileName.substring(0, fileName.length() - 1);
        }
        if (fileName.startsWith("/")) {
            fileName = fileName.substring(1);
        }
        // INT-1844
        checkSafeRelativeName(fileName);

        // validate();
    }

    /**
     * INT-1844: A relative name must stay inside its folder: no ".." segment, no absolute or drive name, no NUL.
     * A backslash stays a legal name char (Linux), but separates ".." segments because Windows splits there.
     *
     * @param relativeName the relative name, "/" separated. "" is the base directory.
     * @return true if the name resolves inside the folder.
     */
    public static boolean isSafeRelativeName(String relativeName) {
        return isSafeRelativeName(relativeName, OSUtil.isWindowsSystem());
    }

    /**
     * INT-1989: On Windows also no drive-relative name ("C:x"): {@code Path#resolve} takes it to drive C:, not into
     * the folder. Elsewhere such a name is legal (Linux, macOS stores a Finder "/" as ":") and stays accepted - a
     * refused name drops the whole file list or folder database it comes with.
     *
     * @param windows whether names resolve on a Windows file system here
     */
    static boolean isSafeRelativeName(String relativeName, boolean windows) {
        if (relativeName == null) {
            return false;
        }
        int len = relativeName.length();
        if (len == 0) {
            return true;
        }
        char first = relativeName.charAt(0);
        if (first == '/' || first == '\\') {
            return false;
        }
        // INT-1989: on Windows also drive-relative ("C:x")
        if (len >= 2 && relativeName.charAt(1) == ':' && (first >= 'A' && first <= 'Z' || first >= 'a' && first <= 'z')
                && (windows || len == 2 || relativeName.charAt(2) == '/' || relativeName.charAt(2) == '\\')) {
            return false;
        }
        int segmentStart = 0;
        for (int i = 0; i <= len; i++) {
            char c = i < len ? relativeName.charAt(i) : '/';
            if (c == 0) {
                return false;
            }
            if (c == '/' || c == '\\') {
                if (i - segmentStart == 2 && relativeName.charAt(segmentStart) == '.'
                        && relativeName.charAt(segmentStart + 1) == '.') {
                    return false;
                }
                segmentStart = i + 1;
            }
        }
        return true;
    }

    /**
     * INT-1844: For constructors and D2D. The message is built ONLY on failure - this runs for every FileInfo and
     * DirectoryInfo the product creates (PFC-3543).
     */
    private static String requireSafeRelativeName(String relativeName) {
        if (!isSafeRelativeName(relativeName)) {
            throw new IllegalArgumentException("relativeName escapes the folder: " + relativeName);
        }
        return relativeName;
    }

    private static void checkSafeRelativeName(String relativeName) throws InvalidObjectException {
        if (!isSafeRelativeName(relativeName)) {
            throw new InvalidObjectException("relativeName escapes the folder: " + relativeName);
        }
    }

    private static final long extVersion100UID = 100L;
    private static final long extVersionCurrentUID = 101L;

    void readExternal(ObjectInput in) throws IOException,
            ClassNotFoundException {
        long extUID = in.readLong();
        if (extUID != extVersion100UID && extUID != extVersionCurrentUID) {
            throw new InvalidClassException(getClass().getName(),
                    "Unable to read. extVersionUID(steam): " + extUID
                            + ", supported: " + extVersion100UID + ", "
                            + extVersionCurrentUID);
        }
        fileName = in.readUTF();
        // INT-1844
        checkSafeRelativeName(fileName);
        size = in.readLong();
        if (size == -1) {
            if (isFile()) {
                // PF-1790 / Lookup instance of parent
                size = null;
            } else {
                // PFC-3547 / DirectoryInfo with illegal size -1. Correct to 0.
                size = 0L;
            }
        }
        if (in.readBoolean()) {
            modifiedBy = MemberInfo.readExt(in);
            modifiedBy = modifiedBy != null ? modifiedBy.intern() : null;
        } else {
            modifiedBy = null;
        }
        lastModifiedDate = ExternalizableUtil.readDate(in);
        version = in.readInt();
        deleted = in.readBoolean();
        folderInfo = ExternalizableUtil.readFolderInfo(in);
        folderInfo = folderInfo != null ? folderInfo.internFromPeer() : null;

        if (extUID == extVersion100UID) {
            return;
        }
        // PFC-2352: Start
        if (in.readBoolean()) {
            oid = in.readUTF();
        } else {
            oid = null;
        }
        if (in.readBoolean()) {
            hashes = in.readUTF();
        } else {
            hashes = null;
        }
        if (in.readBoolean()) {
            tags = in.readUTF();
        } else {
            tags = null;
        }
        // PFC-2352: End
        // PFC-2571: Start
        if (in.readBoolean()) {
            modifiedByAccount = AccountInfo.readExt(in);
            modifiedByAccount = modifiedByAccount != null ? modifiedByAccount
                    .intern() : null;
        }
        // PFC-2571: End
    }

    public void writeExternal(ObjectOutput out) throws IOException {
        long extUID;
        if (oid == null && hashes == null && tags == null && modifiedByAccount == null) {
            extUID = extVersion100UID;
        } else {
            extUID = extVersionCurrentUID;
        }
        out.writeInt(isFile() ? 0 : 1);
        out.writeLong(extUID);
        out.writeUTF(fileName);
        // PF-1790 / Lookup instance of parent
        out.writeLong(Objects.requireNonNullElse(size, (long) -1));
        out.writeBoolean(modifiedBy != null);
        if (modifiedBy != null) {
            modifiedBy.writeExternal(out);
        }
        ExternalizableUtil.writeDate(out, lastModifiedDate);
        out.writeInt(version);
        out.writeBoolean(deleted);
        ExternalizableUtil.writeFolderInfo(out, folderInfo, false);

        if (extUID == extVersion100UID) {
            return;
        }

        // PFC-2352: Start
        if (oid != null) {
            out.writeBoolean(true);
            out.writeUTF(oid);
        } else {
            out.writeBoolean(false);
        }
        if (hashes != null) {
            out.writeBoolean(true);
            out.writeUTF(hashes);
        } else {
            out.writeBoolean(false);
        }
        if (tags != null) {
            out.writeBoolean(true);
            out.writeUTF(tags);
        } else {
            out.writeBoolean(false);
        }
        // PFC-2352: End
        // PFC-2571: Start
        if (modifiedByAccount != null) {
            out.writeBoolean(true);
            modifiedByAccount.writeExternal(out);
        } else {
            out.writeBoolean(false);
        }
        // PFC-2571: End
    }

    /**
     * Utility method for changing the fileName part of a relative file path.
     * Example renameRelativeFileName('directory/subdirectory/myFile.txt',
     * 'newFile.txt') ==> 'directory/subdirectory/newFile.txt' NOTE: This is
     * static, so does not affect a FileInfo.
     *
     * @param relativeName
     * @param newFileName
     * @return
     */
    /**
     * The directory a relative name sits in, blank when it sits at the top level of its folder.
     * <p>
     * Example: {@code parentOfRelativeName("directory/subdirectory/myFile.txt")} ==>
     * {@code "directory/subdirectory"}. The counterpart of {@link #getFilenameOnly()}, which answers
     * the other half. NOTE: this is static, so it does not affect a FileInfo.
     *
     * @param relativeName a name relative to a folder, separated by {@code /}
     * @return the part before the last separator, blank when there is none
     */
    public static String parentOfRelativeName(String relativeName) {
        int cut = relativeName.lastIndexOf('/');
        return cut < 0 ? "" : relativeName.substring(0, cut);
    }

    public static String renameRelativeFileName(String relativeName,
                                                String newFileName) {
        if (newFileName.contains(UNIX_SEPARATOR)) {
            throw new IllegalArgumentException("newFileName must not contain "
                    + UNIX_SEPARATOR + ": " + relativeName);
        }
        if (relativeName.contains(UNIX_SEPARATOR)) {
            String directoryPart = relativeName.substring(0,
                    relativeName.lastIndexOf(UNIX_SEPARATOR));
            return directoryPart + UNIX_SEPARATOR + newFileName;
        } else {
            // No path - just use the relative filename.
            return newFileName;
        }
    }

    /**
     * initFromD2DMessage
     * Init from D2D message
     *
     * @param mesg Message to use data from
     * @author Christoph Kappel <kappel@powerfolder.com>
     **/
    @Override
    public void
    initFromD2D(AbstractMessage mesg) {
        if (mesg instanceof FileInfoProto.FileInfo) {
            FileInfoProto.FileInfo fileInfo = (FileInfoProto.FileInfo) mesg;
            this.deleted = fileInfo.getDeleted();
            this.fileName = requireSafeRelativeName(fileInfo.getFileName());
            // Todo: Hacky
            this.folderInfo = FolderInfoFactory.lookupInstance(fileInfo.getFolderId());
            this.lastModifiedDate = new Date(fileInfo.getLastModifiedDate());
            // Todo: Hacky
            this.modifiedBy = new MemberInfo("", fileInfo.getModifiedByNodeId(), "");
            this.version = (int) fileInfo.getVersion();
            this.size = fileInfo.getSize();
            validate();
        }
    }

    /**
     * toD2D
     * Convert to D2D message
     *
     * @return Converted D2D message
     * @author Christoph Kappel <kappel@powerfolder.com>
     **/
    @Override
    public AbstractMessage
    toD2D() {
        FileInfoProto.FileInfo.Builder builder = FileInfoProto.FileInfo.newBuilder();
        builder.setClazzName(this.getClass().getSimpleName());
        builder.setDeleted(this.deleted);
        if (this.fileName != null) builder.setFileName(this.fileName);
        if (this.folderInfo != null) builder.setFolderId(this.folderInfo.getId());
        if (this.lastModifiedDate != null) builder.setLastModifiedDate(this.lastModifiedDate.getTime());
        if (this.modifiedBy != null) builder.setModifiedByNodeId(modifiedBy.getId());
        builder.setVersion(this.version);
        if (this.size != null) builder.setSize(this.size);
        return builder.build();
    }
}
