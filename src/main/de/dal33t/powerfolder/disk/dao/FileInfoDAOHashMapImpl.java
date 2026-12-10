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
 */
package de.dal33t.powerfolder.disk.dao;

import de.dal33t.powerfolder.disk.DiskItemFilter;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria.Type;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileHistory;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.StackDump;
import de.dal33t.powerfolder.util.StringUtils;
import de.dal33t.powerfolder.util.Util;
import de.dal33t.powerfolder.util.logging.Loggable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A {@link FileInfoDAO} implementation based on fast, in-memory
 * {@link ConcurrentHashMap}s.
 * 
 * @author sprajc
 */
public class FileInfoDAOHashMapImpl extends Loggable implements FileInfoDAO {
    private final ConcurrentMap<String, Domain> domains = Util.createConcurrentHashMap(4);

    private String selfDomain;
    private DiskItemFilter filter;

    public FileInfoDAOHashMapImpl(String selfDomain, DiskItemFilter filter) {
        super();
        this.selfDomain = selfDomain;
        this.filter = filter;
        if (filter == null) {
            this.filter = new DiskItemFilter();
        }
    }

    public int count(String domain, boolean includeDirs, boolean excludeIgnored) {
        Domain d = getDomain(domain);
        if (excludeIgnored) {
            int c = 0;
            for (FileInfo fInfo : d.files.keySet()) {
                if (filter.isRetained(fInfo) && !fInfo.isDeleted()) {
                    c++;
                }
            }
            if (includeDirs) {
                for (FileInfo dInfo : d.directories.keySet()) {
                    if (filter.isRetained(dInfo) && !dInfo.isDeleted()) {
                        c++;
                    }
                }
            }
            return c;
        } else {
            return d.files.size() + (includeDirs ? d.directories.size() : 0);
        }
    }

    public void delete(String domain, FileInfo info) {
        if (isFiner()) {
            logFiner(info.getFolderInfo() + ": Deleting in " + domain + " " + info.toDetailString());
        }
        if (info.isFile()) {
            getDomain(domain).files.remove(info);
        } else {
            getDomain(domain).directories.remove(info);
        }
    }

    public void deleteDomain(String domain, int newInitialSize) {
        String theDomain = StringUtils.isBlank(domain) ? selfDomain : domain;
        if (isFiner()) {
            logFiner("Deleting domain " + domain + ". newInitialSize=" + newInitialSize);
        }
        if (newInitialSize > 0) {
            // One put replaces the domain - same result as remove + put, without the gap in between.
            domains.put(theDomain, new Domain(newInitialSize));
            if (isFiner()) {
                logFiner("Created new domain (" + theDomain + ") with initial capacity " + newInitialSize);
            }
        } else {
            domains.remove(theDomain);
        }
    }

    public FileInfo find(FileInfo info, String domain) {
        FileInfo res = getDomain(domain).files.get(info);
        if (res != null) {
            return res;
        }
        return getDomain(domain).directories.get(info);
    }

    @Override
    public FileInfo findNewestByOID(String oid, String... domains) {
        Reject.ifBlank(oid, "OID");
        FileInfo newestVersion = null;
        for (String domain : domains) {
            Domain d = getDomain(domain);
            for (FileInfo candidateFile : d.files.values()) {
                if (StringUtils.isBlank(candidateFile.getOID())) {
                    continue;
                }
                if (candidateFile.getOID().equals(oid)) {
                    if (newestVersion == null || candidateFile.isNewerThan(newestVersion)) {
                        newestVersion = candidateFile;
                    }
                }
            }
            for (FileInfo candidateFile : d.directories.values()) {
                if (StringUtils.isBlank(candidateFile.getOID())) {
                    continue;
                }
                if (candidateFile.getOID().equals(oid)) {
                    if (newestVersion == null || candidateFile.isNewerThan(newestVersion)) {
                        newestVersion = candidateFile;
                    }
                }
            }
        }
        return newestVersion;
    }

    @Override
    public FileInfo findNewestByHash(String hash, String... domains) {
        Reject.ifBlank(hash, "Hash");
        FileInfo newestVersion = null;
        for (String domain : domains) {
            Domain d = getDomain(domain);
            for (FileInfo candidateFile : d.files.values()) {
                if (candidateFile.isMatchingHash(hash)) {
                    if (newestVersion == null || candidateFile.isNewerThan(newestVersion)) {
                        newestVersion = candidateFile;
                    }
                }
            }
            for (FileInfo candidateFile : d.directories.values()) {
                if (candidateFile.isMatchingHash(hash)) {
                    if (newestVersion == null || candidateFile.isNewerThan(newestVersion)) {
                        newestVersion = candidateFile;
                    }
                }
            }
        }
        return newestVersion;
    }

    public Collection<FileInfo> findAllFiles(String domain) {
        return Collections.unmodifiableCollection(getDomain(domain).files.values());
    }

    public Collection<DirectoryInfo> findAllDirectories(String domain) {
        return Collections.unmodifiableCollection(getDomain(domain).directories.values());
    }

    private FileInfo findNewestVersion(FileInfo info,
        Collection<String> domainStrings)
    {
        FileInfo newestVersion = null;
        for (String domain : domainStrings) {
            Domain d = getDomain(domain);

            // Get remote file
            FileInfo candidateFile = d.files.get(info);
            if (candidateFile == null) {
                candidateFile = d.directories.get(info);
            }

            if (candidateFile == null) {
                continue;
            }
            if (!candidateFile.isValid()) {
                continue;
            }
            // Check if remote file in newer
            if (newestVersion == null
                || candidateFile.isNewerThan(newestVersion))
            {
                // log.finer("Newer version found at " + member);
                newestVersion = candidateFile;
            }
        }
        return newestVersion;
    }

    public void stop() {
        if (isFiner()) {
            logFiner("Stopping. Clearing domains");
        }
        domains.clear();
    }

    public void store(String domain, FileInfo... infos) {
        store(domain, Arrays.asList(infos));
    }

    public void store(String domain, Collection<FileInfo> infos) {
        Domain d = getDomain(domain);

        for (FileInfo fileInfo : infos) {
            if (fileInfo.isLookupInstance()) {
                /* PFC-3543: A lookup instance is a PROBE, not a row: it carries no size, and every
                 * later read of it breaks (the JSON layer unboxes getSize(), so one such row takes
                 * down the whole folder listing). The folder's own base directory can only ever be
                 * one - a blank relative name is illegal for a real row (FileInfo.validate) - and it
                 * is not content anyway: it is implied by the folder itself. The subfolder migration
                 * produced exactly these rows when an inheritance interruption was interrupted and
                 * restored again; rejecting them here keeps every writer honest. */
                logWarning(fileInfo.toDetailString() + ": Refused to store a lookup instance",
                    new StackDump());
                continue;
            }
            if (fileInfo.isFile()) {
                if (isFiner()) {
                    logFiner("Storing file: " + fileInfo.toDetailString());
                }
                d.files.put(fileInfo, fileInfo);
                // Make sure not dir is left with name name.
                d.directories.remove(fileInfo);
            } else {
                if (isFiner()) {
                    logFiner("Storing directory: " + fileInfo.toDetailString());
                }
                d.directories.put((DirectoryInfo) fileInfo, (DirectoryInfo) fileInfo);
                // Make sure not file is left with name name.
                d.files.remove(fileInfo);
            }
        }
    }

    public Collection<FileInfo> findFiles(FileInfoCriteria criteria) {
        Reject.ifTrue(criteria.getDomains().isEmpty(), "No domains/members selected in criteria");
        String path = criteria.getPath();
        if (path == null) {
            path = "";
        }
        if (path.equals("/")) {
            path = "";
        }
        if (path.length() > 0 && !path.endsWith("/")) {
            path += "/";
        }
        boolean recursive = criteria.isRecursive();
        // getKeyWords() allocates an unmodifiable wrapper per call - fetch it once for the whole scan.
        Set<String> keyWords = criteria.getKeyWords();
        Collection<FileInfo> items = new HashSet<FileInfo>();
        for (String domainStr : criteria.getDomains()) {
            Domain domain = getDomain(domainStr);
            if (domain == null) {
                continue;
            }
            if (criteria.getType() == Type.DIRECTORIES_ONLY || criteria.getType() == Type.FILES_AND_DIRECTORIES) {
                for (DirectoryInfo dInfo : domain.directories.values()) {
                    if (criteria.getMaxResults() > 0 && items.size() >= criteria.getMaxResults()) {
                        return items;
                    }

                    if (isInSubDir(dInfo, path, recursive) && !Util.equalsRelativeName(dInfo.getRelativeName(), path)) {
                        if (!items.contains(dInfo) && matches(dInfo, keyWords)) {
                            if (!dInfo.isDeleted() || criteria.includeDeleted()) {
                                items.add(dInfo);
                            }
                        }
                    }
                }
            }

            if (criteria.getType() == Type.FILES_ONLY || criteria.getType() == Type.FILES_AND_DIRECTORIES) {
                for (FileInfo fInfo : domain.files.values()) {
                    if (criteria.getMaxResults() > 0 && items.size() >= criteria.getMaxResults()) {
                        return items;
                    }

                    if (isInSubDir(fInfo, path, recursive)) {
                        if (!items.contains(fInfo) && matches(fInfo, keyWords)) {
                            if (!fInfo.isDeleted() || criteria.includeDeleted()) {
                                items.add(fInfo);
                            }
                        }
                    }
                }
            }
        }
        return items;
    }

    public Collection<FileInfo> findFilesFast(FileInfoCriteria criteria) {
        Reject.ifTrue(criteria.getDomains().isEmpty(), "No domains/members selected in criteria");
        String relativePath = criteria.getPath();
        if (relativePath == null || relativePath.equals("/")) {
            relativePath = "";
        }
        if (relativePath.length() > 0 && !relativePath.endsWith("/")) {
            relativePath += "/";
        }
        Collection<FileInfo> fileInfos = new HashSet<>();
        for (String domainString : criteria.getDomains()) {
            Domain domain = getDomain(domainString);
            if (domain == null) {
                continue;
            }
            if (criteria.getMaxResults() > 0 && fileInfos.size() >= criteria.getMaxResults()) {
                break;
            }
            if (criteria.getType() == Type.DIRECTORIES_ONLY || criteria.getType() == Type.FILES_AND_DIRECTORIES) {
                for (DirectoryInfo directoryInfo : domain.directories.values()) {
                    if (criteria.getMaxResults() > 0 && fileInfos.size() >= criteria.getMaxResults()) {
                        break;
                    }
                    boolean visible = !directoryInfo.isDeleted() || criteria.includeDeleted();
                    boolean below = isInSubDir(directoryInfo, relativePath, criteria.isRecursive())
                            && !Util.equalsRelativeName(directoryInfo.getRelativeName(), relativePath);
                    if (visible && below && !fileInfos.contains(directoryInfo)
                            && criteria.matches(directoryInfo))
                    {
                        fileInfos.add(directoryInfo);
                    }
                }
            }
            if (criteria.getType() == Type.FILES_ONLY || criteria.getType() == Type.FILES_AND_DIRECTORIES) {
                for (FileInfo fileInfo : domain.files.values()) {
                    if (criteria.getMaxResults() > 0 && fileInfos.size() >= criteria.getMaxResults()) {
                        break;
                    }
                    boolean visible = !fileInfo.isDeleted() || criteria.includeDeleted();
                    boolean below = isInSubDir(fileInfo, relativePath, criteria.isRecursive());
                    if (visible && below && !fileInfos.contains(fileInfo) && criteria.matches(fileInfo)) {
                        fileInfos.add(fileInfo);
                    }
                }
            }
        }
        return fileInfos;
    }

    public FileHistory getFileHistory(FileInfo fileInfo) {
        // TODO Auto-generated method stub
        return null;
    }

    public boolean hasDomainWithFiles(String domain) {
        String theDomain = StringUtils.isBlank(domain) ? selfDomain : domain;

        Domain d = domains.get(theDomain);
        if (d == null) {
            return false;
        }
        return !(d.files.isEmpty() && d.directories.isEmpty());
    }

    // Internals **************************************************************

    private Domain getDomain(String domain) {
        String theDomain = StringUtils.isBlank(domain) ? selfDomain : domain;
        // Lock-free fast path: the domain nearly always exists, and every find() lands here.
        Domain d = domains.get(theDomain);
        if (d != null) {
            return d;
        }
        return domains.computeIfAbsent(theDomain, key -> {
            if (isFiner()) {
                logFiner("Domain '" + key + "' created");
            }
            return new Domain(500);
        });
    }

    /*
     * TODO: Performance optimization
     */
    private boolean matches(FileInfo fInfo, Set<String> keyWords) {
        // The same places a keyword may sit in as on the findFilesFast path - the name, its path and its
        // tags (FileInfoCriteria#matchesKeyWords).
        return FileInfoCriteria.matchesKeyWords(fInfo, keyWords);
    }

    private boolean isInSubDir(FileInfo fInfo, String path, boolean recursive) {
        // The path arrives normalized from the callers: empty, or ending in a slash - which is what makes
        // this comparison segment-exact. Do not "harden" it without checking them (PFS-5700).
        if (!fInfo.getRelativeName().startsWith(path)) {
            return false;
        }
        if (recursive) {
            return true;
        }
        int offset = path.length() + 1;
        int i = fInfo.getRelativeName().indexOf('/', offset);
        // No other subdirectory at end.
        return i < 0;
    }

    private static class Domain {

        private final ConcurrentMap<FileInfo, FileInfo> files;
        private final ConcurrentMap<DirectoryInfo, DirectoryInfo> directories = Util.createConcurrentHashMap(4);

        public Domain(int suggestedSize) {
            super();
            files = Util.createConcurrentHashMap(suggestedSize);
        }

        public String toString() {
            return "Domain: " + files.size() + " files, " + directories.size()
                + " dirs";
        }
    }
}
