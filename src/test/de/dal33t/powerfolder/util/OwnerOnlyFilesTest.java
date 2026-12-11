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

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinNT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * INT-2021: A file only for the account this node runs as - on Windows also SYSTEM and the local Administrators.
 */
public class OwnerOnlyFilesTest {

    /** The local Users group */
    private static final String USERS = "S-1-5-32-545";

    @TempDir
    Path dir;

    /** PFS-6135: without the FileStore (systemd's ProcSubset=pid hides /proc/mounts) - and the same answer as it */
    @Test
    public void posixDecidedWithoutFileStore() throws Exception {
        assertEquals(Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class),
            OwnerOnlyFiles.isPosix(dir));
        assertEquals(Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null, OwnerOnlyFiles.isPosix(dir));
    }

    @Test
    public void createdForTheNodeOnly() throws Exception {
        Path file = dir.resolve("key");
        OwnerOnlyFiles.create(file);
        Files.write(file, new byte[]{1, 2, 3});
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file), "Readable and writable by the node");
        assertNull(OwnerOnlyFiles.othersWithAccess(file));

        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (posix != null) {
            assertEquals("rw-------", PosixFilePermissions.toString(posix.readAttributes().permissions()));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        List<String> names = new ArrayList<>();
        for (AclEntry entry : acl.getAcl()) {
            names.add(entry.principal().getName());
        }
        List<String> expected = OwnerOnlyFiles.Windows.permittedNames();
        assertEquals(3, expected.size(), "Process user, SYSTEM, Administrators: " + expected);
        assertTrue(names.containsAll(expected), names.toString());
        assertTrue(names.stream().allMatch(n -> expected.contains(n) || n.equals(safeOwner(acl))), names.toString());
        WinNT.SECURITY_DESCRIPTOR_RELATIVE descriptor = Advapi32Util.getFileSecurityDescriptor(file.toFile(), false);
        assertTrue((descriptor.Control & WinNT.SE_DACL_PROTECTED) != 0, "Never inherited");
    }

    @Test
    public void writtenOverAnExistingFile() throws Exception {
        Path file = dir.resolve("backup");
        Files.write(file, new byte[]{9, 9});
        OwnerOnlyFiles.write(file, new byte[]{1, 2});
        assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(file));
        assertNull(OwnerOnlyFiles.othersWithAccess(file), "Restricted, whatever the file before allowed");
        assertFalse(Files.exists(dir.resolve("backup.tmp")), "No temporary file left");
    }

    @Test
    public void notInAMissingDirectory() {
        assertThrows(java.io.IOException.class, () -> OwnerOnlyFiles.create(dir.resolve("missing/key")));
    }

    @Test
    public void anExistingFileIsNotTouched() throws Exception {
        Path file = dir.resolve("key");
        Files.write(file, new byte[]{7});
        assertThrows(FileAlreadyExistsException.class, () -> OwnerOnlyFiles.create(file));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(file));
    }

    @Test
    public void groupOrOthersOnPosix() throws Exception {
        Path file = Files.createFile(dir.resolve("key"));
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        assumeTrue(posix != null, "POSIX");
        posix.setPermissions(PosixFilePermissions.fromString("rw-------"));
        assertNull(OwnerOnlyFiles.othersWithAccess(file));
        posix.setPermissions(PosixFilePermissions.fromString("rw----r--"));
        assertEquals("rw----r--", OwnerOnlyFiles.othersWithAccess(file));
        posix.setPermissions(PosixFilePermissions.fromString("rw--w----"));
        assertEquals("rw--w----", OwnerOnlyFiles.othersWithAccess(file), "Writable by the group");
    }

    @Test
    public void systemAndAdministratorsAreNoOthers() throws Exception {
        Path file = Files.createFile(dir.resolve("key"));
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        assumeTrue(acl != null && Files.getFileAttributeView(file, PosixFileAttributeView.class) == null, "Windows");
        List<AclEntry> entries = new ArrayList<>(Arrays.asList(entry(acl.getOwner(), AclEntryPermission.READ_DATA),
            entry(principal("S-1-5-18"), AclEntryPermission.READ_DATA),
            entry(principal("S-1-5-32-544"), AclEntryPermission.READ_DATA)));
        acl.setAcl(entries);
        assertNull(OwnerOnlyFiles.othersWithAccess(file), "Owner, SYSTEM and Administrators only");

        entries.add(entry(principal(USERS), AclEntryPermission.READ_ATTRIBUTES));
        acl.setAcl(entries);
        assertNull(OwnerOnlyFiles.othersWithAccess(file), "Attributes only");

        entries.add(entry(principal(USERS), AclEntryPermission.WRITE_DATA));
        acl.setAcl(entries);
        assertEquals(principal(USERS).getName(), OwnerOnlyFiles.othersWithAccess(file), "Writable by others");
    }

    @Test
    public void notOpenedByAnInheritingDirectory() throws Exception {
        Path parent = inheritingUsersRead();
        Path file = parent.resolve("key");
        OwnerOnlyFiles.create(file);
        assertNull(OwnerOnlyFiles.othersWithAccess(file), "Nothing inherited");
        Path written = parent.resolve("backup");
        OwnerOnlyFiles.write(written, new byte[]{1});
        assertNull(OwnerOnlyFiles.othersWithAccess(written), "Nothing inherited");
    }

    /** Windows: a directory that hands read access for Users down to every new file in it */
    private Path inheritingUsersRead() throws Exception {
        Path parent = Files.createDirectory(dir.resolve("inheriting"));
        AclFileAttributeView acl = Files.getFileAttributeView(parent, AclFileAttributeView.class);
        assumeTrue(acl != null && Files.getFileAttributeView(parent, PosixFileAttributeView.class) == null, "Windows");
        List<AclEntry> entries = new ArrayList<>(acl.getAcl());
        entries.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal(USERS))
            .setPermissions(AclEntryPermission.READ_DATA).setFlags(AclEntryFlag.FILE_INHERIT).build());
        acl.setAcl(entries);
        Path plain = Files.createFile(parent.resolve("plain"));
        String inherited = OwnerOnlyFiles.othersWithAccess(plain);
        assertTrue(inherited != null && inherited.contains(principal(USERS).getName()), "A plain file inherits it");
        return parent;
    }

    private static String safeOwner(AclFileAttributeView acl) {
        try {
            return acl.getOwner().getName();
        } catch (Exception e) {
            return "";
        }
    }

    private static UserPrincipal principal(String sid) throws Exception {
        return java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService()
            .lookupPrincipalByName(Advapi32Util.getAccountBySid(sid).fqn);
    }

    private static AclEntry entry(UserPrincipal principal, AclEntryPermission permission) {
        return AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal)
            .setPermissions(EnumSet.of(permission)).build();
    }

    // INT-2031: config files rw------- on POSIX, untouched elsewhere *********

    @Test
    public void createdOwnerOnlyIfPosix() throws Exception {
        Path file = dir.resolve("PowerFolder.writing.config");
        OwnerOnlyFiles.createIfPosix(file);
        if (isPosix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        } else {
            assertFalse(Files.exists(file), "Left to the writer");
        }
    }

    @Test
    public void restrictedIfPosix() throws Exception {
        Path file = Files.write(dir.resolve("PowerFolder.config"), new byte[]{1});
        if (isPosix()) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        }
        OwnerOnlyFiles.restrictIfPosix(file);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(file));
        if (isPosix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
    }

    @Test
    public void recreatedOwnerOnlyIfPosix() throws Exception {
        Path file = Files.write(dir.resolve("PowerFolder.writing.config"), new byte[]{1});
        OwnerOnlyFiles.recreateIfPosix(file);
        if (isPosix()) {
            assertEquals(0, Files.size(file), "Empty");
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        } else {
            assertFalse(Files.exists(file), "Left to the writer");
        }
    }

    @Test
    public void copiedOwnerOnlyIfPosix() throws Exception {
        Path from = Files.write(dir.resolve("PowerFolder.config"), new byte[]{1, 2, 3});
        Path to = Files.write(dir.resolve("PowerFolder.config.copy"), new byte[]{9});
        OwnerOnlyFiles.copyOwnerOnlyIfPosix(from, to);
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(to), "Replaced");
        assertFalse(Files.exists(dir.resolve("PowerFolder.config.copy.tmp")), "No temp file left");
        if (isPosix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(to)));
        }

        Path fresh = dir.resolve("PowerFolder.config.fresh");
        OwnerOnlyFiles.copyOwnerOnlyIfPosix(from, fresh);
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(fresh), "Always copied");
    }

    @Test
    public void failedCopyKeepsTheOldCopy() throws Exception {
        Path to = Files.write(dir.resolve("PowerFolder.config.copy"), new byte[]{9});
        assertThrows(java.io.IOException.class,
            () -> OwnerOnlyFiles.copyOwnerOnlyIfPosix(dir.resolve("missing.config"), to));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(to));
        assertFalse(Files.exists(dir.resolve("PowerFolder.config.copy.tmp")), "No temp file left");
    }

    private boolean isPosix() throws Exception {
        return Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class);
    }
}
