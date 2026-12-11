/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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
package de.dal33t.powerfolder.util;

import com.sun.jna.platform.win32.AccCtrl;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Win32Exception;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.PointerByReference;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * INT-2021: Files only the account this node runs as may read and change, like its private key. On Windows also
 * SYSTEM and the local Administrators, who may read any file anyway.
 */
public final class OwnerOnlyFiles {
    private static final Logger LOG = Logger.getLogger(OwnerOnlyFiles.class.getName());

    /** SYSTEM and the local Administrators */
    private static final String[] ALWAYS_PERMITTED_SIDS = {"S-1-5-18", "S-1-5-32-544"};

    /** What opens a file to others: reading or changing it, its permissions or its owner */
    private static final Set<AclEntryPermission> OPENING = EnumSet.of(AclEntryPermission.READ_DATA,
        AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA, AclEntryPermission.WRITE_ACL,
        AclEntryPermission.WRITE_OWNER);
    private static final Set<PosixFilePermission> POSIX_OPENING = EnumSet.of(PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE);
    private static final Set<PosixFilePermission> POSIX_OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    /** Resolved once: the account this node runs as, SYSTEM and the local Administrators */
    private static volatile List<String> permittedNames;

    private OwnerOnlyFiles() {
    }

    /**
     * Creates the empty file in an existing directory. POSIX rw-------; with an ACL only the account this node runs as,
     * SYSTEM and the local Administrators, set when the file is created and never inherited. Where the file system
     * cannot create it that way, it is restricted after creating, best effort: a failure is logged at WARNING.
     *
     * @throws IOException
     *             if the file cannot be created, also if it exists already or its directory does not.
     */
    public static void create(Path file) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        if (isPosix(dir)) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(POSIX_OWNER_ONLY));
            return;
        }
        // Not Unix: the FileStore needs no /proc/mounts and knows whether the volume has ACLs (FAT has none)
        if (!Files.getFileStore(dir).supportsFileAttributeView(AclFileAttributeView.class)) {
            Files.createFile(file);
            LOG.warning(file + ": Not restricted to the account this node runs as, the file system has no permissions");
            return;
        }
        List<AclEntry> entries = permittedEntries(file);
        if (entries.isEmpty()) {
            Files.createFile(file);
            restrictToOwner(file);
        } else {
            // With its ACL from the start: no handle opened in between keeps access
            Files.createFile(file, new AclAttribute(entries));
        }
        try {
            Windows.protectDacl(file);
        } catch (RuntimeException | LinkageError e) {
            LOG.warning(file + ": Permissions may be inherited from " + dir + " later. " + e);
        }
    }

    /**
     * INT-2031: Creates the empty file rw------- where its file system has POSIX permissions. Elsewhere, e.g. on
     * Windows, nothing: the writer creates it as before, with the permissions of its directory.
     *
     * @throws IOException
     *             if the file cannot be created, also if it exists already or its directory does not.
     */
    public static void createIfPosix(Path file) throws IOException {
        if (isPosix(file.toAbsolutePath().getParent())) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(POSIX_OWNER_ONLY));
        }
    }

    /**
     * INT-2031: Replaces the file by an empty one, rw------- where its file system has POSIX permissions. Best effort:
     * on failure, logged at WARNING, the writer creates the file as before.
     */
    public static void recreateIfPosix(Path file) {
        try {
            Files.deleteIfExists(file);
            createIfPosix(file);
        } catch (IOException e) {
            LOG.warning(file + ": Not restricted to the account this node runs as. " + e);
        }
    }

    /**
     * INT-2031: Restricts the existing file to rw------- where its file system has POSIX permissions, elsewhere
     * nothing. Best effort: a failure is logged at WARNING.
     */
    public static void restrictIfPosix(Path file) {
        try {
            if (!isPosix(file)) {
                return;
            }
            PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
            if (!posix.readAttributes().permissions().equals(POSIX_OWNER_ONLY)) {
                posix.setPermissions(POSIX_OWNER_ONLY);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warning(file + ": Not restricted to the account this node runs as. " + e);
        }
    }

    /**
     * PFS-6135: decided by the file system, not by its FileStore: on Linux that reads /proc/mounts, which systemd's
     * ProcSubset=pid hides ("Mount point not found"). Every Unix file store has POSIX permissions.
     *
     * @return true if files at {@code path} have POSIX permissions
     */
    static boolean isPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * INT-2031: Always copies; owner-only where POSIX: the copy is rw------- from the start where its file system has
     * POSIX permissions, elsewhere it gets the permissions of its directory. Written next to the target, then moved
     * over it, so an existing copy stays until the new one is complete.
     *
     * @throws IOException
     *             if not copied.
     */
    public static void copyOwnerOnlyIfPosix(Path from, Path to) throws IOException {
        Path temp = to.resolveSibling(to.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        try {
            createIfPosix(temp);
            try (OutputStream out = Files.newOutputStream(temp)) {
                Files.copy(from, out);
            }
            try {
                Files.move(temp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, to, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Writes the file for the account this node runs as only, replacing it: written to a new restricted file next to
     * it, then moved over it. Fails, leaving the file as it was, if the new file is open to others after all.
     *
     * @throws IOException
     *             if not written.
     */
    public static void write(Path file, byte[] content) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        create(temp);
        try {
            String others = othersWithAccess(temp);
            if (others != null) {
                throw new IOException(temp + ": Not restricted to the account this node runs as, open to " + others);
            }
            Files.write(temp, content);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * @return who else may read or change the file: POSIX group/others; with an ACL every principal but the owner,
     *         the account this node runs as, SYSTEM and the local Administrators. Null if nobody else, and also if
     *         not known: the file is missing or unreadable, or the file system has neither POSIX permissions nor an
     *         ACL.
     */
    public static String othersWithAccess(Path file) {
        try {
            PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
            if (posix != null) {
                Set<PosixFilePermission> permissions = posix.readAttributes().permissions();
                boolean open = !Collections.disjoint(permissions, POSIX_OPENING);
                return open ? PosixFilePermissions.toString(permissions) : null;
            }
            AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
            if (acl == null) {
                return null;
            }
            Set<String> permitted = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            permitted.add(acl.getOwner().getName());
            permitted.addAll(permittedNames());
            Set<String> others = new TreeSet<>();
            for (AclEntry entry : acl.getAcl()) {
                String name = entry.principal().getName();
                if (entry.type() == AclEntryType.ALLOW && !permitted.contains(name)
                    && !Collections.disjoint(entry.permissions(), OPENING))
                {
                    others.add(name);
                }
            }
            return others.isEmpty() ? null : String.join(", ", others);
        } catch (IOException e) {
            LOG.warning(file + ": Permissions not known. " + e);
            return null;
        }
    }

    /**
     * @return ACL entries with all permissions for the account this node runs as, SYSTEM and the local Administrators,
     *         empty if the account is not known.
     */
    private static List<AclEntry> permittedEntries(Path file) {
        List<AclEntry> entries = new ArrayList<>();
        try {
            UserPrincipalLookupService lookup = file.getFileSystem().getUserPrincipalLookupService();
            for (String name : permittedNames()) {
                entries.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(lookup.lookupPrincipalByName(name))
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
            }
        } catch (IOException | RuntimeException e) {
            LOG.warning(file + ": Account this node runs as not known. " + e);
            entries.clear();
        }
        return entries;
    }

    /** Fallback: the owner of the created file only */
    private static void restrictToOwner(Path file) {
        try {
            AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
            acl.setAcl(Collections.singletonList(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                .setPrincipal(acl.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        } catch (IOException | RuntimeException e) {
            LOG.warning(file + ": Not restricted to the account this node runs as. " + e);
        }
    }

    /**
     * @return the account this node runs as, SYSTEM and the local Administrators as an ACL names them, empty if not
     *         known (not on Windows).
     */
    private static List<String> permittedNames() {
        List<String> names = permittedNames;
        if (names == null) {
            try {
                names = Collections.unmodifiableList(Windows.permittedNames());
            } catch (LinkageError e) {
                names = Collections.emptyList();
            }
            permittedNames = names;
        }
        return names;
    }

    /** The initial ACL of a new file, "acl:acl" */
    private static final class AclAttribute implements FileAttribute<List<AclEntry>> {
        private final List<AclEntry> entries;

        AclAttribute(List<AclEntry> entries) {
            this.entries = entries;
        }

        @Override
        public String name() {
            return "acl:acl";
        }

        @Override
        public List<AclEntry> value() {
            return entries;
        }
    }

    /**
     * JNA only here, used on Windows only.
     */
    static final class Windows {
        private Windows() {
        }

        /**
         * @return the account this node runs as, SYSTEM and the local Administrators as the ACL names them
         *         (localized), empty if not on Windows.
         */
        static List<String> permittedNames() {
            List<String> names = new ArrayList<>(3);
            try {
                names.add(processUser());
                for (String sid : ALWAYS_PERMITTED_SIDS) {
                    names.add(Advapi32Util.getAccountBySid(sid).fqn);
                }
            } catch (RuntimeException | LinkageError e) {
                // Not on Windows
            }
            return names;
        }

        private static String processUser() {
            WinNT.HANDLEByReference token = new WinNT.HANDLEByReference();
            if (!Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
                throw new Win32Exception(Kernel32.INSTANCE.GetLastError());
            }
            try {
                return Advapi32Util.getTokenAccount(token.getValue()).fqn;
            } finally {
                Kernel32.INSTANCE.CloseHandle(token.getValue());
            }
        }

        /**
         * The DACL of the file stays as it is: never inherited from the directory later (SE_DACL_PROTECTED).
         */
        static void protectDacl(Path file) {
            String path = file.toAbsolutePath().toString();
            PointerByReference dacl = new PointerByReference();
            PointerByReference descriptor = new PointerByReference();
            int result = Advapi32.INSTANCE.GetNamedSecurityInfo(path, AccCtrl.SE_OBJECT_TYPE.SE_FILE_OBJECT,
                WinNT.DACL_SECURITY_INFORMATION, null, null, dacl, null, descriptor);
            if (result != 0) {
                throw new Win32Exception(result);
            }
            try {
                result = Advapi32.INSTANCE.SetNamedSecurityInfo(path, AccCtrl.SE_OBJECT_TYPE.SE_FILE_OBJECT,
                    WinNT.DACL_SECURITY_INFORMATION | WinNT.PROTECTED_DACL_SECURITY_INFORMATION, null, null,
                    dacl.getValue(), null);
                if (result != 0) {
                    throw new Win32Exception(result);
                }
            } finally {
                Kernel32.INSTANCE.LocalFree(descriptor.getValue());
            }
        }
    }
}
