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

import de.dal33t.powerfolder.disk.dao.FileInfoDAO;
import de.dal33t.powerfolder.disk.problem.FileProblemHelper;
import de.dal33t.powerfolder.light.*;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.util.LookAheadObjectInputStream;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.SimpleCache;
import de.dal33t.powerfolder.util.StreamUtils;
import de.dal33t.powerfolder.util.Util;
import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A file archiver that tries to move a file to an archive first, and falls back
 * to copying otherwise, or if forced to. Archives are stored in an archives
 * directory, with suffix '_K_nnn', where 'nnn' is the version number.
 * So 'data/info.txt' archive version 6 would be 'archive/data/info.txt_K_6'.
 * <p>
 * Nightly maintenance via {@link #maintainAndCleanup} enforces version limits,
 * removes old archives, and recovers lost DAO entries in a single walk.
 *
 * @author dante
 */
public class FileArchiverImpl implements FileArchiver {

    private static final Logger log = Logger.getLogger(FileArchiverImpl.class.getName());
    private static final VersionComparator VERSION_COMPARATOR = new VersionComparator();
    private static final Pattern BASE_NAME_PATTERN = Pattern.compile("(.*)_K_\\d+(.*)");
    // PFC-3542: the part before the last dot of a path the old getArchiveTarget put the marker into
    private static final Pattern MISPLACED_MARKER = Pattern.compile("(.*)_K_(\\d{1,9})");
    private static final String SIZE_INFO_FILE = "Size";
    private static final String META_SUFFIX = ".meta";
    private static final String META_WRITING_SUFFIX = META_SUFFIX + ".writing";
    // INT-1990: The archive metadata in the system directory of the folder holds the FileInfo of the version.
    static final Set<String> META_CLASSES = FileInfo.fileClasses();

    private final Path archiveDirectory;
    private volatile int versionsPerFile;
    private MemberInfo mySelf;

    /* PFS-5529: what the archive holds, remembered per directory - the names (with extension) that have a
     * version, and whether anything lies below - read in one pass on first use. Every write of this archiver
     * forgets it, and so does age: a change made to the archive directory from outside is seen within
     * INDEX_LIFETIME_MS. A recycle-bin listing asks about every file of a directory; with this it costs one
     * listing of the archive, not one per file. */
    private static final long INDEX_LIFETIME_MS = 30_000L;
    private final SimpleCache<String, Set<String>> namesByDirectory =
        new SimpleCache<>(INDEX_LIFETIME_MS, TimeUnit.MILLISECONDS);
    private final SimpleCache<String, Boolean> anythingBelow =
        new SimpleCache<>(INDEX_LIFETIME_MS, TimeUnit.MILLISECONDS);

    /* PFC-3679: the size of this archive, null while unknown. Archiving changes it in memory only, flush() writes it -
     * a rewrite of the Size file per version blocked the folder on slow storage. Both guarded by sizeLock.
     * Lock order: this -> sizeFileLock -> sizeLock. */
    private final Object sizeLock = new Object();
    private Long size;
    private boolean sizeDirty;
    // Serializes the writes of the Size file, so an older figure never overwrites a newer one
    private final Object sizeFileLock = new Object();
    // PFC-3679: (directory, name) of archived files that may have versions over the limit - dropped by flush()
    private final Set<Map.Entry<Path, String>> toTrim = ConcurrentHashMap.newKeySet();

    /**
     * Constructs a new FileArchiver which stores backups in the given
     * directory.
     *
     * @param archiveDirectory
     * @param mySelf           myself
     */
    public FileArchiverImpl(Path archiveDirectory, MemberInfo mySelf) {
        Reject.notNull(archiveDirectory, "archiveDirectory");
        Reject.ifNull(mySelf, "Myself");
        this.archiveDirectory = archiveDirectory;
        // Default: Store unlimited # of files
        versionsPerFile = -1;
        this.mySelf = mySelf;
        this.size = loadSize();
    }

    private Long loadSize() {
        Path sizeFile = archiveDirectory.resolve(SIZE_INFO_FILE);
        if (Files.notExists(sizeFile)) {
            return null;
        }
        try (InputStream fin = Files.newInputStream(sizeFile)) {
            byte[] buf = StreamUtils.readIntoByteArray(fin);
            return Long.valueOf(new String(buf));
        } catch (Exception e) {
            log.fine("Unable to read size of archive to " + sizeFile + ". " + e);
            return null;
        }
    }

    @Override
    public void archive(FileInfo fileInfo, Path source, boolean forceKeepSource)
            throws IOException {
        forget();
        Reject.notNull(fileInfo, "fileInfo");
        Reject.notNull(source, "source");

        if (versionsPerFile == 0) {
            // Optimization for zero-archive
            if (!forceKeepSource) {
                if (!Files.deleteIfExists(source)) {
                    log.warning("Unable to remove old file " + source);
                }
                return;
            }
        }

        Path target = getArchiveTarget(fileInfo);

        if (Files.exists(target)) {
            // PFS-1794: Happens 2136x
            if (log.isLoggable(Level.FINE)) {
                log.fine("File " + fileInfo.toDetailString()
                        + " seems to be archived already, doing nothing.");
            }
            return;
        }

        try {
            if (Files.notExists(target.getParent())) {
                Files.createDirectories(target.getParent());
            }
        } catch (IOException faee) {
            // Ignore.
        }

        if (Files.exists(target.getParent())) {
            // Reset cache
            // size = null;
            boolean tryCopy = forceKeepSource;
            if (!tryCopy) {
                try {
                    // // PFS-1794: Replace existing target file atomically.
                    Files.move(source, target,
                            StandardCopyOption.REPLACE_EXISTING);
                    addSizeOf(target);
                } catch (IOException ioe) {
                    if (ioe.getMessage().toLowerCase().contains("too long") || FileProblemHelper.isTooLong(target.getFileName().toString())) {
                        log.warning("Failed to archive " + source + ": " + ioe.getMessage());
                        return;
                    }
                    log.warning("Failed to rename " + source
                            + ", falling back to copying: " + ioe);
                    tryCopy = true;
                }
            }
            if (tryCopy) {
                long lastModified = Files.getLastModifiedTime(source)
                        .toMillis();
                PathUtils.copyFile(source, target);
                // Preserve last modification date.
                Files.setLastModifiedTime(target,
                        FileTime.fromMillis(lastModified));
                addSizeOf(target);
            }

            if (log.isLoggable(Level.FINE)) {
                log.fine("Archived " + fileInfo.toDetailString() + " from "
                        + source + " to " + target);
            }

            writeMeta(target, fileInfo);

            // PFC-3679: versions over the limit are listed and deleted by flush(), outside the scan lock of the folder
            if (versionsPerFile >= 0) {
                toTrim.add(new AbstractMap.SimpleImmutableEntry<>(target.getParent(), fileInfo.getFilenameOnly()));
            }
        } else {
            throw new IOException("Failed to create directory: "
                    + target.getParent());
        }
    }

    Path getArchiveDir() {
        return archiveDirectory;
    }

    /**
     * Both sides are archive directories on the same file system, so every version is a rename. A version
     * present on both sides is the same version - archive names carry the version number - so the one
     * already in place stays and the other is dropped. The Size files are not versions: both are deleted,
     * which makes {@link #getSize()} count again on either side. Directories emptied by the move are removed.
     */
    @Override
    public void moveVersions(String fromPath, FileArchiver target, String toPath) {
        Reject.ifNull(target, "target");
        forget();
        final Path from = versionsDirectory(fromPath);
        final Path to = target.versionsDirectory(toPath);
        if (!Files.isDirectory(from) || from.equals(to)) {
            return;
        }
        final int[] moved = {0};
        try {
            Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (SIZE_INFO_FILE.equals(file.getFileName().toString())) {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }
                    Path versionTarget = to.resolve(from.relativize(file).toString());
                    if (Files.exists(versionTarget)) {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }
                    Files.createDirectories(versionTarget.getParent());
                    Files.move(file, versionTarget);
                    moved[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    if (!dir.equals(archiveDirectory)) {
                        try {
                            Files.deleteIfExists(dir);
                        } catch (DirectoryNotEmptyException e) {
                            log.warning("Archive directory not empty after the move: " + dir);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.log(Level.WARNING, "Unable to move archived versions from " + from + " to " + to + ". " + e, e);
        }
        forgetSize();
        // The target is the archive of the folder carrying the tree - a subfolder proxy has no Size file of its own
        if (target instanceof FileArchiverImpl) {
            FileArchiverImpl targetArchive = (FileArchiverImpl) target;
            targetArchive.forget();
            targetArchive.forgetSize();
        }
        if (moved[0] > 0) {
            log.info("Moved " + moved[0] + " archived versions from " + from + " to " + to);
        }
    }

    @Override
    public Path versionsDirectory(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return archiveDirectory;
        }
        return archiveDirectory.resolve(FileInfoFactory.encodeIllegalChars(relativePath));
    }

    @Override
    public boolean hasArchivedFilesBelow(String relativeDirectory) {
        String directory = relativeDirectory == null ? "" : relativeDirectory;
        Boolean remembered = anythingBelow.getValidEntry(directory);
        if (remembered == null) {
            remembered = readAnythingBelow(directory);
            anythingBelow.put(directory, remembered);
        }
        return remembered;
    }

    /** The names (with extension) with a version in the relative directory, read once and remembered. */
    private Set<String> namesIn(String directory) {
        Set<String> remembered = namesByDirectory.getValidEntry(directory);
        if (remembered == null) {
            remembered = readNames(directory);
            namesByDirectory.put(directory, remembered);
        }
        return remembered;
    }

    /**
     * Every write to this archive: what was remembered about its directories no longer holds. Package-private for
     * {@link SubFolderFileArchiverProxy}, which deletes in this archive's directory on its own.
     */
    void forget() {
        namesByDirectory.invalidateAll();
        anythingBelow.invalidateAll();
    }

    private Set<String> readNames(String relativeDirectory) {
        Path directory;
        try {
            directory = versionsDirectory(relativeDirectory);
        } catch (InvalidPathException e) {
            log.warning("Unable to resolve versions below: " + relativeDirectory + ". " + e);
            return Collections.emptySet();
        }
        if (!Files.isDirectory(directory)) {
            return Collections.emptySet();
        }
        Set<String> names = FileInfo.IGNORE_CASE ? new TreeSet<>(String.CASE_INSENSITIVE_ORDER) : new HashSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String versionName = versionNameOf(file);
                if (versionName != null) {
                    names.add(versionName);
                }
            }
        } catch (IOException ioe) {
            log.warning(ioe.toString());
        }
        return names;
    }

    private boolean readAnythingBelow(String relativeDirectory) {
        Path directory;
        try {
            directory = versionsDirectory(relativeDirectory);
        } catch (InvalidPathException e) {
            log.warning("Unable to resolve versions below: " + relativeDirectory + ". " + e);
            return false;
        }
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            return files.anyMatch(file -> versionNameOf(file) != null);
        } catch (IOException | UncheckedIOException e) {
            log.warning(directory + ": unable to look for versions below. " + e);
            return false;
        }
    }

    /** The name (with extension) the version file belongs to, or {@code null} for anything that is not a version. */
    private static String versionNameOf(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(META_SUFFIX) || name.endsWith(META_WRITING_SUFFIX) || SIZE_INFO_FILE.equals(name)
            || Files.isDirectory(file))
        {
            return null;
        }
        Matcher m = BASE_NAME_PATTERN.matcher(FileInfoFactory.decodeIllegalChars(name));
        return m.matches() ? m.group(1) + m.group(2) : null;
    }

    /** The size is unknown from now on, {@link #getSize()} counts again - after a count running now. */
    private synchronized void forgetSize() {
        setSizeAndSave(null);
    }

    private void checkArchivedFile(Collection<Path> versions) {
        assert versions != null;
        if (versionsPerFile < 0) {
            // Unlimited. Don't check
            return;
        }

        if (versions.size() <= versionsPerFile) {
            return;
        }

        Path[] versionArray = versions.toArray(new Path[0]);
        Arrays.sort(versionArray, VERSION_COMPARATOR);
        int toDelete = versionArray.length - versionsPerFile;
        for (int i = 0; i < toDelete; i++) {
            Path f = versionArray[i];
            /* PFC-3663: an old version that cannot be deleted (locked, read-only) stays - throwing here aborted the
             * archiving of a completed download after the live file was gone. The newest versions are never touched,
             * the one just archived is what a failed download is put back from. */
            try {
                // PFC-3679: no stat while the size is unknown anyway
                long len = isSizeKnown() ? Files.size(f) : 0L;
                Files.delete(f);
                deleteMetaIfExists(f);
                addToSize(-len);
                if (log.isLoggable(Level.FINE)) {
                    log.fine("checkArchivedFile: Deleted archived file " + f);
                }
            } catch (NoSuchFileException e) {
                // Deleted meanwhile, e.g. by the nightly maintenance
            } catch (IOException ioe) {
                log.warning(f + ": Old version not deleted. " + ioe);
            }
        }
    }

    /**
     * Visitor for {@link #walkArchive}. Called once per unique base file name
     * in each directory with all its {@code _K_N} version paths.
     */
    interface ArchiveVisitor {
        /**
         * @param baseName the original file base name (without {@code _K_N})
         * @param dir      the directory containing the versions
         * @param versions all version paths for this base name
         * @return true if processing succeeded (used to track overall success)
         */
        boolean visit(String baseName, Path dir, Collection<Path> versions);
    }

    /**
     * Recursively walks the archive directory, groups files by base name
     * per directory, and calls the visitor for each group.
     * Empty subdirectories are deleted after visiting if
     * {@code deleteEmptyDirs} is true.
     *
     * @return true if all visitor calls and directory operations succeeded
     */
    private boolean walkArchive(Path dir, ArchiveVisitor visitor, boolean deleteEmptyDirs, List<Path> unversioned) {
        if (dir == null || Files.notExists(dir) || !Files.isDirectory(dir)) {
            return true;
        }

        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                entries.add(p);
            }
        } catch (IOException ioe) {
            log.warning(ioe.toString());
            return false;
        }

        boolean allSuccessful = true;
        Map<String, Collection<Path>> fileMap = new LinkedHashMap<>();

        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if ((name.equals(SIZE_INFO_FILE) && dir.equals(archiveDirectory)) || isMetaFileName(name)) {
                continue;
            }
            if (Files.isDirectory(entry)) {
                boolean subSuccess = walkArchive(entry, visitor, deleteEmptyDirs, unversioned);
                if (deleteEmptyDirs && subSuccess) {
                    try {
                        Files.delete(entry);
                    } catch (DirectoryNotEmptyException dnee) {
                        // Expected: directory still holds archive versions within retention
                        log.finer(dnee.toString());
                    } catch (IOException ioe) {
                        log.warning(ioe.toString());
                    }
                }
                allSuccessful &= subSuccess;
            } else {
                String baseName;
                try {
                    baseName = getBaseName(entry);
                } catch (RuntimeException e) {
                    // Aged out by the caller; one warning per file flooded the log every night
                    log.fine(entry + ": No version marker: " + e);
                    unversioned.add(entry);
                    continue;
                }
                fileMap.computeIfAbsent(baseName, k -> new LinkedList<>()).add(entry);
            }
        }

        for (Map.Entry<String, Collection<Path>> e : fileMap.entrySet()) {
            allSuccessful &= visitor.visit(e.getKey(), dir, e.getValue());
        }

        return allSuccessful;
    }

    private static String getBaseName(Path file) {
        Matcher m = BASE_NAME_PATTERN.matcher(file.getFileName().toString());
        if (m.matches()) {
            if (m.groupCount() == 1) {
                // Ends with _K_n, so return the first group.
                return m.group(1);
            }
            if (m.groupCount() == 2) {
                // Contained _K_n, so return the first group + second group.
                return m.group(1) + m.group(2);
            }
        }
        throw new IllegalArgumentException("File not in archive: " + file);
    }

    private Path getArchiveTarget(FileInfo fileInfo) {
        return getArchiveTarget(fileInfo.getRelativeName(), fileInfo.getVersion());
    }

    private Path getArchiveTarget(String relativeName, int version) {
        // Split something like 'file.txt' into 'file' and '.txt', so we can
        // insert the '_K_nnn' stuff.
        /* The dot has to belong to the FILE, not to a directory on the way: a file without an
         * extension below a directory whose name carries a dot ('2. Facharbeitsgruppe/Liste') put
         * the version into the directory name instead ('2_K_0. Facharbeitsgruppe/Liste'). Every
         * version then got a directory of its own, and since the archived file carried no _K_n,
         * getBaseName rejected it: the versions were not listed, not restorable, and the nightly
         * maintenance skipped them for good - they were never purged. */
        String[] parts = new String[2];
        int pos = relativeName.lastIndexOf('.');
        if (pos > relativeName.lastIndexOf('/')) {
            parts[0] = relativeName.substring(0, pos);
            parts[1] = relativeName.substring(pos); // Includes the '.';
        } else {
            parts[0] = relativeName;
            parts[1] = "";
        }
        return archiveDirectory.resolve(FileInfoFactory
                .encodeIllegalChars(parts[0])
                + "_K_"
                + version
                + FileInfoFactory.encodeIllegalChars(parts[1]));
    }

    /**
     * Convert a file name and version into archive file name, something like
     * /bob/file.txt_K_4 . This is the old way of doing it, kept for
     * compatibility.
     *
     * @param fileInfo
     * @return
     */
    private Path getOldArchiveTarget(FileInfo fileInfo) {
        return archiveDirectory.resolve(FileInfoFactory
                .encodeIllegalChars(fileInfo.getRelativeName()) + "_K_"
                + fileInfo.getVersion());
    }

    private String getFileInfoName(Path fileInArchive) {
        return buildFileName(archiveDirectory, fileInArchive);
    }

    private static String buildFileName(Path baseDirectory, Path file) {
        String fn = FileInfoFactory.decodeIllegalChars(file.getFileName()
                .toString());
        int i = fn.lastIndexOf("_K_");
        int ext = fn.lastIndexOf(".");
        if (i >= 0 && ext >= 0) {
            fn = fn.substring(0, i) + fn.substring(ext);
        } else if (i >= 0 && ext < 0) {
            fn = fn.substring(0, i);
        }
        Path parent = file.getParent();

        while (!baseDirectory.equals(parent)) {
            if (parent == null) {
                throw new IllegalArgumentException(
                        "Local file seems not to be in a subdir of the local powerfolder copy");
            }
            fn = FileInfoFactory.decodeIllegalChars(parent.getFileName()
                    .toString()) + '/' + fn;
            parent = parent.getParent();
        }
        return fn;
    }

    /**
     * Parse the file name for the last "_K_" and extract the following version
     * number. Like 'file_K_45.txt' returns 45.
     *
     * @param file file to parse name.
     * @return the version.
     */
    private static int getVersionNumber(Path file) {
        String fileName = file.getFileName().toString();
        String lastPart = fileName.substring(fileName.lastIndexOf("_K_") + 3);
        if (lastPart.contains(".")) {
            // Strip the extension.
            lastPart = lastPart.substring(0, lastPart.lastIndexOf("."));
        }
        return Integer.parseInt(lastPart);
    }

    private static List<Path> getArchivedFiles(Path directory,
                                               final String baseName) {
        List<Path> ret = new ArrayList<>();

        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if (belongsTo(FileInfoFactory.decodeIllegalChars(file.getFileName().toString()), baseName)) {
                    ret.add(file);
                }
            }
        } catch (NoSuchFileException | NotDirectoryException e) {
            // No versions in this directory
        } catch (IOException ioe) {
            log.warning(ioe.toString());
        }

        return ret;
    }

    /**
     * Use the {@link FileArchiverImpl#BASE_NAME_PATTERN} to match the name and
     * extension of the {@code baseName} to match the file's name and extension
     * of {@code name}.
     *
     * @param name     Name of a file in the history
     * @param baseName Name of the actual file in the folder
     * @return {@code True} if {@code name} has the same filename and extension
     * as {@code baseName}
     */
    private static boolean belongsTo(String name, String baseName) {
        Matcher m = BASE_NAME_PATTERN.matcher(name);
        if (m.matches()) {
            return Util.equalsRelativeName(m.group(1) + m.group(2), baseName);
        }
        return false;
    }

    /**
     * Search the history for an archived file of {@code fileInfo}
     *
     * @param fileInfo The file to check for in the history.
     * @return {@code True} if there is a file in the history, {@code false}
     * otherwise.
     */
    /**
     * PFS-5529: by exact name and extension - the prefix match before it let report.txt borrow the versions of
     * report-final.txt, so a purged file kept coming back to the recycle bin.
     */
    @Override
    public boolean hasArchivedFileInfo(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        String relativeName = fileInfo.getRelativeName();
        int slash = relativeName.lastIndexOf('/');
        String directory = slash < 0 ? "" : relativeName.substring(0, slash);
        return namesIn(directory).contains(fileInfo.getFilenameOnly());
    }

    /**
     * Inspect the file in the file history (in meta folder). Files in the
     * history are named like this:
     * <code>&lt;filename&gt;_K_&lt;number&gt;.&lt;extension&gt;</code>.<br />
     * Take those into account that are in the same relative directory and start
     * with the same <code>filename</code>.<br />
     * <br />
     * <b>Attention:</b> The returned list may not be orderd!
     *
     * @param fileInfo Get all files in the history that are older versions of
     *                 {@code fileInfo}.
     * @return A list of all older versions of the passed file in the history.
     */
    @Override
    public List<FileInfo> getArchivedFilesInfos(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        // PFC-3679: a missing archive subdirectory lists empty, no stat before
        Path target = getArchiveTarget(fileInfo);
        List<Path> archivedFiles = getArchivedFiles(target.getParent(), fileInfo.getFilenameOnly());
        if (archivedFiles == null || archivedFiles.size() == 0) {
            return Collections.emptyList();
        }
        List<FileInfo> list = new ArrayList<>();
        FolderInfo foInfo = fileInfo.getFolderInfo();
        for (Path file : archivedFiles) {
            try {
                FileInfo archiveFile = readMeta(file);
                if (archiveFile == null) {
                    int version = getVersionNumber(file);
                    Date modDate = new Date(Files.getLastModifiedTime(file)
                            .toMillis());
                    String name = getFileInfoName(file);
                    archiveFile = FileInfoFactory.archivedFile(foInfo,
                            name, null, Files.size(file), mySelf,
                            FileInfo.UNKNOWN_FROM_ARCHIVE, modDate, version,
                            null, null);
                }
                list.add(archiveFile);
            } catch (IOException ioe) {
                log.warning(ioe.toString());
            }
        }
        // Read-only, so others don't trash this.
        return Collections.unmodifiableList(list);
    }

    /**
     * Calls {@link #getArchivedFilesInfos(FileInfo)} and sorts the returned
     * list according to the version number.
     *
     * @param fileInfo
     *            The file to get the archived versions of.
     * @return A alpha-numerically ascending sorted list of all versions of
     *         {@code fileInfo} in the history.
     */
    @Override
    public List<FileInfo> getSortedArchivedFilesInfos(FileInfo fileInfo) {
        List<FileInfo> versions = new ArrayList<>(getArchivedFilesInfos(fileInfo));
        versions.sort(Comparator.comparingInt(FileInfo::getVersion));
        return versions;
    }


    /**
     * @param fileInfo The file to get the archived version of.
     * @return The path to the file in the history.
     */
    @Override
    public Path getArchivedFile(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        Path subdirectory;
        try {
            subdirectory = archiveDirectory
                    .resolve(FileInfoFactory
                            .encodeIllegalChars(fileInfo.getRelativeName()))
                    .getParent();
        } catch (InvalidPathException e) {
            // PFS-2000:
            log.warning("Unable to resolve versions for file: "
                    + fileInfo.toDetailString() + ". " + e);
            return null;
        }
        if (Files.notExists(subdirectory)) {
            return null;
        }
        return getArchiveTarget(fileInfo);
    }

    /**
     * Comparator for comparing file versions.
     */
    private static class VersionComparator implements Comparator<Path> {
        public int compare(Path o1, Path o2) {
            return getVersionNumber(o1) - getVersionNumber(o2);
        }
    }

    /**
     * Restore a file version.
     *
     * @param versionInfo the FileInfo of the archived file.
     * @param target
     */
    @Override
    public boolean restore(FileInfo versionInfo, Path target)
            throws IOException {
        if (!FileInfo.isSafeRelativeName(versionInfo.getRelativeName())) {
            log.warning(versionInfo.toDetailString() + ": Not restored, name leaves the archive");
            return false;
        }
        Path archiveFile = getArchiveTarget(versionInfo);
        if (Files.notExists(archiveFile)) {
            // Try with the old format, adding _K_nnn to end of file name, after
            // extension.
            archiveFile = getOldArchiveTarget(versionInfo);
        }
        if (Files.exists(archiveFile) && !isArchivedFile(archiveFile)) {
            log.warning(versionInfo.toDetailString() + ": Not restored, " + archiveFile
                + " is no file of the archive");
            return false;
        }
        if (Files.exists(archiveFile)) {
            log.fine("Restoring " + versionInfo.getRelativeName() + " to "
                    + target.toAbsolutePath());
            if (target.getParent() != null
                    && Files.notExists(target.getParent())) {
                Files.createDirectories(target.getParent());
            }

            // Files.copy(archiveFile, target,
            // StandardCopyOption.REPLACE_EXISTING);
            PathUtils.copyFile(archiveFile, target);
            // FileUtils.copyFile(archiveFile, target);
            // #2256: New modification date. Otherwise conflict detection
            // triggers
            // target.setLastModified(versionInfo.getModifiedDate().getTime());
            return true;
        } else {
            return false;
        }
    }

    /**
     * INT-1979: A version is a plain file below the archive directory - no link, also none on the way to it, that
     * leads to a file elsewhere.
     */
    private boolean isArchivedFile(Path archiveFile) {
        if (!Files.isRegularFile(archiveFile, LinkOption.NOFOLLOW_LINKS)
            || !archiveFile.normalize().startsWith(archiveDirectory.normalize()))
        {
            return false;
        }
        try {
            return archiveFile.toRealPath().startsWith(archiveDirectory.toRealPath());
        } catch (IOException e) {
            log.warning(archiveFile + ": Not resolvable in the archive. " + e);
            return false;
        }
    }

    /**
     * Restore a file version, archiving the current file first to preserve it.
     *
     * @param versionInfo the FileInfo of the archived version to restore.
     * @param currentFile the FileInfo of the current file (may be null if no current file exists).
     * @param target the target path to restore to.
     * @return true if restore succeeded, false if archived version not found.
     */
    @Override
    public boolean restore(FileInfo versionInfo, FileInfo currentFile, Path target)
            throws IOException {
        // Temporarily suspend version limit to prevent deletion of versions
        int originalLimit = this.versionsPerFile;
        this.versionsPerFile = -1;
        try {
            // Archive current file before overwriting
            if (currentFile != null && !currentFile.isDeleted() && Files.exists(target)) {
                archive(currentFile, target, true);
            }
            return restore(versionInfo, target);
        } finally {
            this.versionsPerFile = originalLimit;
            Path archiveTarget = getArchiveTarget(versionInfo);
            if (Files.exists(archiveTarget.getParent())) {
                List<Path> list = getArchivedFiles(archiveTarget.getParent(),
                        versionInfo.getFilenameOnly());
                checkArchivedFile(list);
            }
        }
    }

    @Override
    public int getVersionsPerFile() {
        return versionsPerFile;
    }

    @Override
    public void setVersionsPerFile(int versionsPerFile) {
        this.versionsPerFile = versionsPerFile;
    }

    @Override
    public synchronized long getSize() {
        Long thisSize = currentSize();
        /* PFC-3633: a missing Size file - deleted from outside, or not written yet (new archive directory, failed
         * write): counting again is always right. */
        if (thisSize != null && Files.notExists(archiveDirectory.resolve(SIZE_INFO_FILE))) {
            thisSize = null;
        }
        if (thisSize == null) {
            long s = calculateUserPayloadSize(archiveDirectory);
            setSizeAndSave(s);
            thisSize = s;
        }
        return thisSize;
    }

    /**
     * PFC-3679: Deletes the versions over the limit of the files archived since the last flush, then writes the size
     * changed since the last write. Versions moved in or out reset the figure directly ({@link #moveVersions}).
     */
    @Override
    public void flush() {
        trimVersions();
        synchronized (sizeFileLock) {
            Long toWrite;
            synchronized (sizeLock) {
                if (!sizeDirty) {
                    return;
                }
                sizeDirty = false;
                toWrite = size;
            }
            if (toWrite != null && !writeSizeFile(toWrite)) {
                synchronized (sizeLock) {
                    sizeDirty = true;
                }
            }
        }
    }

    /** PFC-3679: The version limit for the files archived since the last flush - kept while versions are unlimited. */
    private void trimVersions() {
        if (toTrim.isEmpty() || versionsPerFile < 0) {
            return;
        }
        for (Iterator<Map.Entry<Path, String>> it = toTrim.iterator(); it.hasNext(); ) {
            Map.Entry<Path, String> archived = it.next();
            it.remove();
            checkArchivedFile(getArchivedFiles(archived.getKey(), archived.getValue()));
        }
        forget();
    }

    private Long currentSize() {
        synchronized (sizeLock) {
            return size;
        }
    }

    private boolean isSizeKnown() {
        return currentSize() != null;
    }

    /** Changes a known size in memory, {@link #flush()} writes it. An unknown size stays unknown. */
    private void addToSize(long delta) {
        if (delta == 0) {
            return;
        }
        synchronized (sizeLock) {
            if (size != null) {
                size += delta;
                sizeDirty = true;
            }
        }
    }

    private void addSizeOf(Path version) {
        if (!isSizeKnown()) {
            return;
        }
        try {
            addToSize(Files.size(version));
        } catch (IOException e) {
            // Gone already: nothing to count
            log.fine(version + ": Size not read. " + e);
        }
    }

    /** Sets the size and writes it right away - for the rare changes outside archiving. */
    private void setSizeAndSave(Long newSize) {
        synchronized (sizeFileLock) {
            synchronized (sizeLock) {
                size = newSize;
                sizeDirty = false;
            }
            writeSizeFile(newSize);
        }
    }

    private static long calculateUserPayloadSize(Path dir) {
        if (Files.notExists(dir)) {
            return 0L;
        }
        long[] total = {0L};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString();
                    if (!name.equals(SIZE_INFO_FILE) && !isMetaFileName(name)) {
                        total[0] += attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ioe) {
            log.warning("Unable to calculate archive size of "
                    + dir + ": " + ioe);
        }
        return total[0];
    }

    /**
     * Purge the whole folder
     * @param folder
     * @param account
     * @throws IOException
     */
    @Override
    public void purge(Folder folder, Account account) throws IOException {
        Reject.ifFalse(folder.getFileArchiver() == this, "Folder archive mismatch");
        forget();

        Long sizeBefore = currentSize();
        long freedSpace = sizeBefore != null ? sizeBefore : 0L;
        purge0(archiveDirectory);
        setSizeAndSave(0L);

        folder.fireArchivePurged();

        String logMessage = "Successfully cleared versioning of folder " + folder.getName() + " by " + account;
        if (freedSpace > 0) {
            logMessage += " (Removed " + FileUtils.byteCountToDisplaySize(freedSpace) + ")";
        }
        log.info(logMessage);
    }

    /**
     * purge a specific file or directory
     * @param fileInfo
     * @param folder
     * @param account
     * @throws IOException
     */
    @Override
    public void purge(FileInfo fileInfo, Folder folder, Account account) throws IOException {
        Reject.ifFalse(folder.getFileArchiver() == this, "Folder archive mismatch");
        forget();

        long freedSpace = 0;
        boolean purgedSubdirs = false;
        if (fileInfo.isDiretory()) {
            Path dir = archiveDirectory.resolve(fileInfo.getRelativeName());
            purge0(dir);
            purgedSubdirs = true;
        } else {
            for (FileInfo archivedFileInfo : getArchivedFilesInfos(fileInfo)) {
                Path archivedFile = getArchivedFile(archivedFileInfo);
                freedSpace += Files.size(archivedFile);
                purge0(archivedFile);
                deleteMetaIfExists(archivedFile);
            }
        }
        if (purgedSubdirs) {
            forgetSize();
        } else {
            addToSize(-freedSpace);
            flush();
        }

        folder.fireArchivePurged();
        String logMessage =
            "Successfully cleared versioning of " + (fileInfo.isDiretory() ? "Directory" : "File") + fileInfo.getRelativeName() + " by " + account;
        logMessage = purgedSubdirs ? logMessage : logMessage + " (Removed "
            + FileUtils.byteCountToDisplaySize(freedSpace) + ")";
        log.info(logMessage);

        if (purgedSubdirs) {
            folder.getController().getIOProvider().startIO(this::getSize);
        }
    }

    private void purge0(Path path) throws IOException {
        PathUtils.recursiveDelete(path);
    }

    private static boolean isMetaFileName(String name) {
        return name.endsWith(META_SUFFIX) || name.endsWith(META_WRITING_SUFFIX);
    }

    private static Path metaPathFor(Path archivedFile) {
        Path parent = archivedFile.getParent();
        String name = archivedFile.getFileName().toString();
        return parent.resolve(name + META_SUFFIX);
    }

    private static Path metaWritingPathFor(Path archivedFile) {
        Path parent = archivedFile.getParent();
        String name = archivedFile.getFileName().toString();
        return parent.resolve(name + META_WRITING_SUFFIX);
    }

    private void writeMeta(Path archivedFile, FileInfo fileInfo) {
        Path metaFile = metaPathFor(archivedFile);
        Path tempFile = metaWritingPathFor(archivedFile);
        try {
            try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(tempFile))) {
                out.writeObject(fileInfo);
            }
            try {
                Files.move(tempFile, metaFile,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ame) {
                Files.move(tempFile, metaFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warning("Unable to save archive metadata to " + metaFile + ": " + e);
            try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
        }
    }

    private FileInfo readMeta(Path archivedFile) {
        Path metaFile = metaPathFor(archivedFile);
        // INT-1979/INT-1880/INT-1990: The archive lies in the folder - its metadata is read as a FileInfo only
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(metaFile, META_CLASSES)) {
            Object value = in.readObject();
            if (value instanceof FileInfo) {
                return (FileInfo) value;
            }
            log.warning("Archive metadata at " + metaFile
                    + " is not a FileInfo, ignoring: " + value);
        } catch (NoSuchFileException e) {
            // PFC-3679: no metadata, without a stat of its own before every read
            return null;
        } catch (IOException | ClassNotFoundException e) {
            log.warning("Unable to read archive metadata at " + metaFile + ": " + e);
        }
        return null;
    }

    void deleteMetaIfExists(Path archivedFile) {
        try {
            Files.deleteIfExists(metaPathFor(archivedFile));
            Files.deleteIfExists(metaWritingPathFor(archivedFile));
        } catch (IOException e) {
            log.warning("Unable to delete archive metadata next to "
                    + archivedFile + ": " + e);
        }
    }

    /**
     * Writes the size, or deletes the Size file for an unknown one. PFC-3679: a new file moved over the old one - a
     * crash leaves either the old or the new figure, never a broken one.
     *
     * @return false if the size could not be written
     */
    private boolean writeSizeFile(Long value) {
        Path sizeFile = archiveDirectory.resolve(SIZE_INFO_FILE);
        if (value == null) {
            try {
                Files.deleteIfExists(sizeFile);
            } catch (IOException e) {
                log.warning(sizeFile + ": Unable to delete. " + e);
            }
            return true;
        }
        // Archiving a version creates the directory - the size alone must not bring back one deleted with its folder.
        // The figure stays in memory, the next archived version writes it.
        if (Files.notExists(archiveDirectory)) {
            return true;
        }
        // Ends like the meta files: ignored when counting and walking the archive
        Path tempFile = archiveDirectory.resolve(SIZE_INFO_FILE + META_WRITING_SUFFIX);
        try {
            // A hidden leftover of a crash is not overwritable on Windows
            Files.deleteIfExists(tempFile);
            Files.write(tempFile, String.valueOf(value).getBytes(StandardCharsets.US_ASCII));
            PathUtils.setAttributesOnWindows(tempFile, true, true);
            try {
                Files.move(tempFile, sizeFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, sizeFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            log.fine(sizeFile + ": Unable to store size of archive. " + e);
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
                // Overwritten by the next write
            }
            return false;
        }
    }

    /**
     * Combined nightly maintenance: recover lost DAO entries, enforce version
     * limits, and delete old archives — all in a single walk of the archive
     * directory tree.
     *
     * @param cleanupDate delete archive files older than this date,
     *                    or null to skip age-based cleanup
     * @param dao         the FileInfo DAO to check for existing entries
     * @param folderInfo  the folder these archives belong to
     * @param myAccount   the account info of this device
     * @return deleted FileInfo entries for archived files missing from the DAO,
     *         ready to be stored
     */
    @Override
    public synchronized List<FileInfo> maintainAndCleanup(
        Date cleanupDate, FileInfoDAO dao, FolderInfo folderInfo, AccountInfo myAccount)
    {
        forget();
        List<FileInfo> lostFileInfos = new ArrayList<>();
        if (Files.notExists(archiveDirectory)) {
            setSizeAndSave(0L);
            return lostFileInfos;
        }
        
        long[] calculatedSize = {0L};
        List<Path> unversioned = new ArrayList<>();
        Set<FileInfo> recovered = new HashSet<>();
        ArchiveVisitor maintain = (baseName, dir, versions) -> {
            recoverLostFileInfo(versions, dao, folderInfo, myAccount, lostFileInfos, recovered);
            enforceVersionLimits(versions);
            cleanupOldVersions(versions, cleanupDate);

            // Sum up surviving files
            for (Path version : versions) {
                if (Files.exists(version)) {
                    try {
                        calculatedSize[0] += Files.size(version);
                    } catch (IOException e) {
                        log.warning("Could not read size of " + version + ": " + e);
                    }
                }
            }
            return true;
        };
        walkArchive(archiveDirectory, maintain, true, unversioned);

        // PFC-3542: moved versions are maintained as their own group in this run; the version limit sees the whole
        // name from the next night on
        Map<Path, Collection<Path>> relocated = relocateMisplacedVersions(unversioned);
        for (Collection<Path> versions : relocated.values()) {
            Path version = versions.iterator().next();
            maintain.visit(getBaseName(version), version.getParent(), versions);
        }
        if (!relocated.isEmpty()) {
            forget();
            int count = relocated.values().stream().mapToInt(Collection::size).sum();
            log.info(folderInfo.getName() + ": Relocated " + count + " misplaced archive versions");
        }
        // Files without _K_n not relocated above (no misplaced marker, or the target existed) age out like versions
        cleanupOldVersions(unversioned, cleanupDate);

        setSizeAndSave(calculatedSize[0]);

        return lostFileInfos;
    }

    /**
     * PFC-3542: Before PFC-3638 a file without extension below a dotted directory got its _K_n before the last dot of
     * the whole path, in the directory name ('2_K_0. Gruppe/Liste'). Moves every such version of the unversioned files
     * found by {@link #walkArchive} to where {@link #getArchiveTarget} puts it now ('2. Gruppe/Liste_K_0'). An existing
     * target is never overwritten. Moved files are removed from {@code unversioned}.
     *
     * @return the moved versions, grouped by their path without _K_n
     */
    private Map<Path, Collection<Path>> relocateMisplacedVersions(List<Path> unversioned) {
        Map<Path, Collection<Path>> relocated = new LinkedHashMap<>();
        for (Iterator<Path> it = unversioned.iterator(); it.hasNext(); ) {
            Path file = it.next();
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path target = misplacedTarget(file);
            if (target == null) {
                continue;
            }
            if (Files.exists(target)) {
                log.fine(file + ": Not relocated, " + target + " exists");
                continue;
            }
            try {
                Files.createDirectories(target.getParent());
                Files.move(file, target);
            } catch (IOException | InvalidPathException e) {
                log.warning(file + ": Not relocated to " + target + ". " + e);
                continue;
            }
            log.fine(file + ": Relocated to " + target);
            it.remove();
            relocated.computeIfAbsent(target.resolveSibling(getBaseName(target)), k -> new ArrayList<>()).add(target);
            if (Files.exists(metaPathFor(file))) {
                if (Files.exists(metaPathFor(target)) && readMeta(target) == null) {
                    log.fine(file + ": Relocated, meta not moved, " + metaPathFor(target) + " is no metadata");
                } else {
                    try {
                        // Describes the version just moved: replaces a leftover, so the old directory empties
                        Files.move(metaPathFor(file), metaPathFor(target), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        log.warning(file + ": Relocated, meta not moved. " + e);
                    }
                }
            }
            deleteEmptyDirectories(file.getParent());
        }
        return relocated;
    }

    /**
     * Where {@link #getArchiveTarget} puts a version the old code misplaced, else {@code null}. Exactly the old shape:
     * the file (unversioned, so without a marker of its own) has no dot in its name, and _K_n sits right before the
     * last dot of the path, inside a directory name. A directory that legitimately reads 'a_K_1.x' does not match:
     * below it a file with an extension has the last dot, and a version without extension carries its own _K_n.
     */
    private Path misplacedTarget(Path file) {
        try {
            // Not the own buildFileName: that one cuts the name at any '_K_', also one without digits
            String path = FileInfoFactory.buildFileName(archiveDirectory, file);
            int dot = path.lastIndexOf('.');
            if (dot < 0 || dot > path.lastIndexOf('/')) {
                return null;
            }
            Matcher m = MISPLACED_MARKER.matcher(path.substring(0, dot));
            if (!m.matches()) {
                return null;
            }
            return getArchiveTarget(m.group(1) + path.substring(dot), Integer.parseInt(m.group(2)));
        } catch (IllegalArgumentException e) {
            log.fine(file + ": Not checked for a misplaced version. " + e);
            return null;
        }
    }

    private void deleteEmptyDirectories(Path dir) {
        for (Path d = dir; d != null && d.startsWith(archiveDirectory) && !d.equals(archiveDirectory);
             d = d.getParent())
        {
            try {
                Files.delete(d);
            } catch (IOException e) {
                // Not empty: still holds other versions
                return;
            }
        }
    }

    private void recoverLostFileInfo(Collection<Path> versions, FileInfoDAO dao,
        FolderInfo folderInfo, AccountInfo myAccount, List<FileInfo> lostFileInfos, Set<FileInfo> recovered)
    {
        try {
            String relativeName = buildFileName(archiveDirectory, versions.iterator().next());
            FileInfo lookup = FileInfoFactory.lookupInstance(folderInfo, relativeName);
            // A relocated version may join a name the walk already recovered
            if (recovered.contains(lookup) || dao.find(lookup, null) != null) {
                return;
            }
            Path newestPath = findNewestVersionPath(versions);
            if (newestPath == null) {
                return;
            }
            int version = getVersionNumber(newestPath);
            Date modDate = new Date(Files.getLastModifiedTime(newestPath).toMillis());
            FileInfo entry = readMeta(newestPath);
            if (entry == null) {
                entry = FileInfoFactory.archivedFile(folderInfo, relativeName,
                        null, Files.size(newestPath), mySelf,
                        FileInfo.UNKNOWN_FROM_ARCHIVE, modDate, version,
                        null, null);
            }
            lostFileInfos.add(FileInfoFactory.deletedFile(entry, mySelf, myAccount, modDate));
            recovered.add(lookup);
        } catch (IllegalArgumentException | IOException e) {
            log.warning("Skipping unrecognized archive file: " + e);
        }
    }

    private void enforceVersionLimits(Collection<Path> versions) {
        checkArchivedFile(versions);
    }

    private void cleanupOldVersions(Collection<Path> versions, Date cleanupDate) {
        if (cleanupDate == null) {
            return;
        }
        for (Path version : versions) {
            if (Files.notExists(version)) {
                continue;
            }
            try {
                Date age = new Date(Files.getLastModifiedTime(version).toMillis());
                if (age.before(cleanupDate)) {
                    if (log.isLoggable(Level.FINE)) {
                        log.fine("Deleting old archive file " + version + " (" + age + ')');
                    }
                    Files.delete(version);
                    deleteMetaIfExists(version);
                }
            } catch (SecurityException e) {
                log.severe("Could not delete archive file " + version + ". " + e);
            } catch (IOException e) {
                log.warning("Could not read/delete " + version + ". " + e);
            }
        }
    }

    private static Path findNewestVersionPath(Collection<Path> versionPaths) {
        Path newest = null;
        int highestVersion = -1;
        for (Path file : versionPaths) {
            int version = getVersionNumber(file);
            if (version > highestVersion) {
                highestVersion = version;
                newest = file;
            }
        }
        return newest;
    }
}
