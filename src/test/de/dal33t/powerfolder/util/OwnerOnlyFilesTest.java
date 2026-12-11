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
import junit.framework.TestCase;

import java.io.IOException;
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

/**
 * INT-2021: A file only for the account this node runs as - on Windows also SYSTEM and the local Administrators.
 */
public class OwnerOnlyFilesTest extends TestCase {

    /** The local Users group */
    private static final String USERS = "S-1-5-32-545";

    private Path dir;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        dir = Files.createTempDirectory("int2021");
    }

    @Override
    protected void tearDown() throws Exception {
        PathUtils.recursiveDelete(dir);
        super.tearDown();
    }

    /** PFS-6135: without the FileStore (systemd's ProcSubset=pid hides /proc/mounts) - and the same answer as it */
    public void testPosixDecidedWithoutFileStore() throws Exception {
        assertEquals(Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class),
            OwnerOnlyFiles.isPosix(dir));
        assertEquals(Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null, OwnerOnlyFiles.isPosix(dir));
    }

    public void testCreatedForTheNodeOnly() throws Exception {
        Path file = dir.resolve("key");
        OwnerOnlyFiles.create(file);
        Files.write(file, new byte[]{1, 2, 3});
        assertTrue("Readable and writable by the node", Arrays.equals(new byte[]{1, 2, 3}, Files.readAllBytes(file)));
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
        assertEquals("Process user, SYSTEM, Administrators: " + expected, 3, expected.size());
        assertTrue(names.toString(), names.containsAll(expected));
        String owner = safeOwner(acl);
        assertTrue(names.toString(), names.stream().allMatch(n -> expected.contains(n) || n.equals(owner)));
        WinNT.SECURITY_DESCRIPTOR_RELATIVE descriptor = Advapi32Util.getFileSecurityDescriptor(file.toFile(), false);
        assertTrue("Never inherited", (descriptor.Control & WinNT.SE_DACL_PROTECTED) != 0);
    }

    public void testWrittenOverAnExistingFile() throws Exception {
        Path file = dir.resolve("backup");
        Files.write(file, new byte[]{9, 9});
        OwnerOnlyFiles.write(file, new byte[]{1, 2});
        assertTrue(Arrays.equals(new byte[]{1, 2}, Files.readAllBytes(file)));
        assertNull("Restricted, whatever the file before allowed", OwnerOnlyFiles.othersWithAccess(file));
        assertFalse("No temporary file left", Files.exists(dir.resolve("backup.tmp")));
    }

    public void testNotInAMissingDirectory() {
        try {
            OwnerOnlyFiles.create(dir.resolve("missing/key"));
            fail("Created in a missing directory");
        } catch (IOException e) {
            // Expected
        }
    }

    public void testAnExistingFileIsNotTouched() throws Exception {
        Path file = dir.resolve("key");
        Files.write(file, new byte[]{7});
        try {
            OwnerOnlyFiles.create(file);
            fail("An existing file was taken over");
        } catch (FileAlreadyExistsException e) {
            // Expected
        }
        assertTrue(Arrays.equals(new byte[]{7}, Files.readAllBytes(file)));
    }

    public void testGroupOrOthersOnPosix() throws Exception {
        Path file = Files.createFile(dir.resolve("key"));
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (posix == null) {
            // POSIX only
            return;
        }
        posix.setPermissions(PosixFilePermissions.fromString("rw-------"));
        assertNull(OwnerOnlyFiles.othersWithAccess(file));
        posix.setPermissions(PosixFilePermissions.fromString("rw----r--"));
        assertEquals("rw----r--", OwnerOnlyFiles.othersWithAccess(file));
        posix.setPermissions(PosixFilePermissions.fromString("rw--w----"));
        assertEquals("Writable by the group", "rw--w----", OwnerOnlyFiles.othersWithAccess(file));
    }

    public void testSystemAndAdministratorsAreNoOthers() throws Exception {
        Path file = Files.createFile(dir.resolve("key"));
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (acl == null || Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            // Windows only
            return;
        }
        List<AclEntry> entries = new ArrayList<>(Arrays.asList(entry(acl.getOwner(), AclEntryPermission.READ_DATA),
            entry(principal("S-1-5-18"), AclEntryPermission.READ_DATA),
            entry(principal("S-1-5-32-544"), AclEntryPermission.READ_DATA)));
        acl.setAcl(entries);
        assertNull("Owner, SYSTEM and Administrators only", OwnerOnlyFiles.othersWithAccess(file));

        entries.add(entry(principal(USERS), AclEntryPermission.READ_ATTRIBUTES));
        acl.setAcl(entries);
        assertNull("Attributes only", OwnerOnlyFiles.othersWithAccess(file));

        entries.add(entry(principal(USERS), AclEntryPermission.WRITE_DATA));
        acl.setAcl(entries);
        assertEquals("Writable by others", principal(USERS).getName(), OwnerOnlyFiles.othersWithAccess(file));
    }

    public void testNotOpenedByAnInheritingDirectory() throws Exception {
        Path parent = inheritingUsersRead();
        if (parent == null) {
            // Windows only
            return;
        }
        Path file = parent.resolve("key");
        OwnerOnlyFiles.create(file);
        assertNull("Nothing inherited", OwnerOnlyFiles.othersWithAccess(file));
        Path written = parent.resolve("backup");
        OwnerOnlyFiles.write(written, new byte[]{1});
        assertNull("Nothing inherited", OwnerOnlyFiles.othersWithAccess(written));
    }

    /** Windows: a directory that hands read access for Users down to every new file in it. Null elsewhere. */
    private Path inheritingUsersRead() throws Exception {
        Path parent = Files.createDirectory(dir.resolve("inheriting"));
        AclFileAttributeView acl = Files.getFileAttributeView(parent, AclFileAttributeView.class);
        if (acl == null || Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null) {
            return null;
        }
        List<AclEntry> entries = new ArrayList<>(acl.getAcl());
        entries.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal(USERS))
            .setPermissions(AclEntryPermission.READ_DATA).setFlags(AclEntryFlag.FILE_INHERIT).build());
        acl.setAcl(entries);
        Path plain = Files.createFile(parent.resolve("plain"));
        String inherited = OwnerOnlyFiles.othersWithAccess(plain);
        assertTrue("A plain file inherits it", inherited != null && inherited.contains(principal(USERS).getName()));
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
}
