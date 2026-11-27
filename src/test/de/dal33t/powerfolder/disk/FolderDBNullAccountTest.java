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
package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.security.NullAccountFiles;
import de.dal33t.powerfolder.security.SecurityManagerClient;
import de.dal33t.powerfolder.util.ByteSerializer;
import de.dal33t.powerfolder.util.LookAheadObjectInputStream;
import de.dal33t.powerfolder.util.PathUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The account of a server - the anonymous NULL_ACCOUNT of SecurityManagerClient - in the folder database, the
 * archive metadata and messages: stored by an earlier version under the name of its class it is read again, stored now
 * it is a plain account. Nothing else of its package passes.
 */
public class FolderDBNullAccountTest {
    // The folder database classes of 28.3.101 / 29.0.64
    private static final Set<String> LIGHT = LookAheadObjectInputStream.fileClasses("de.dal33t.powerfolder.light.");

    private Path dir;
    private FolderInfo foInfo;
    private MemberInfo server;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("nullaccount");
        foInfo = FolderInfoFactory.newTopFolderForTest("nullaccount");
        server = new MemberInfo("server", "server", null);
    }

    @AfterEach
    public void tearDown() throws IOException {
        PathUtils.recursiveDelete(dir);
    }

    @Test
    public void databaseOfAnEarlierVersionIsRead() throws Exception {
        Path db = writeLegacy(new FileInfo[]{file("a.txt", NullAccountFiles.legacyAccount()),
            file("b.txt", NullAccountFiles.legacyAccount())}, new MemberInfo[]{server});
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(db, Folder.DB_CLASSES)) {
            FileInfo[] files = (FileInfo[]) in.readObject();
            assertEquals(2, files.length);
            assertPlainAccount(files[0].getModifiedByAccount());
            assertPlainAccount(files[1].getModifiedByAccount());
            assertEquals(server, ((MemberInfo[]) in.readObject())[0]);
        }
        // The bug: refused by the classes of 28.3.101, the folder lost its database
        assertRefused(db, LIGHT);
    }

    @Test
    public void archiveMetadataOfAnEarlierVersionIsRead() throws Exception {
        Path meta = writeLegacy(file("a.txt", NullAccountFiles.legacyAccount()));
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(meta, FileArchiverImpl.META_CLASSES)) {
            assertPlainAccount(((FileInfo) in.readObject()).getModifiedByAccount());
        }
    }

    @Test
    public void archiverReadsMetadataOfAnEarlierVersion() throws Exception {
        Path archive = Files.createDirectories(dir.resolve("archive"));
        Path source = Files.writeString(dir.resolve("a.txt"), "a");
        FileInfo fInfo = file("a.txt", NullAccountFiles.nullAccount());
        FileArchiverImpl archiver = new FileArchiverImpl(archive, server);
        archiver.archive(fInfo, source, true);
        Path meta;
        try (Stream<Path> files = Files.list(archive)) {
            meta = files.filter(f -> f.getFileName().toString().endsWith(".meta")).findFirst().orElseThrow();
        }
        try (ObjectOutputStream out = NullAccountFiles.legacyStream(Files.newOutputStream(meta))) {
            out.writeObject(file("a.txt", NullAccountFiles.legacyAccount()));
        }
        List<FileInfo> versions = archiver.getArchivedFilesInfos(fInfo);
        assertEquals(1, versions.size());
        // A refused metadata file falls back to UNKNOWN_FROM_ARCHIVE, which has an oid
        assertPlainAccount(versions.get(0).getModifiedByAccount());
    }

    /** INT-1994: Accounts without oid equal each other - the server's must not turn into one a member named. */
    @Test
    public void accountOfAServerIsNotTakenForANamedAccount() throws Exception {
        Path db = writeLegacy(new FileInfo[]{file("a.txt", new AccountInfo(null, "member")),
            file("b.txt", NullAccountFiles.legacyAccount())}, new MemberInfo[]{server});
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(db, Folder.DB_CLASSES)) {
            FileInfo[] files = (FileInfo[]) in.readObject();
            assertEquals("member", files[0].getModifiedByAccount().getUsername());
            assertPlainAccount(files[1].getModifiedByAccount());
        }
    }

    @Test
    public void messageCarriesTheAccountOfAServerAsPlainAccount() throws Exception {
        byte[] message = ByteSerializer.serializeStatic(new FileInfo[]{file("a.txt", NullAccountFiles.nullAccount())},
            false);
        assertFalse(new String(message, StandardCharsets.ISO_8859_1).contains("SecurityManagerClient"));
        assertPlainAccount(((FileInfo[]) ByteSerializer.deserializeStatic(message, false))[0].getModifiedByAccount());
    }

    @Test
    public void messageOfAnEarlierVersionIsRead() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = NullAccountFiles.legacyStream(bytes)) {
            out.writeObject(new FileInfo[]{file("a.txt", NullAccountFiles.legacyAccount())});
        }
        FileInfo[] files = (FileInfo[]) ByteSerializer.deserializeStatic(bytes.toByteArray(), false);
        assertPlainAccount(files[0].getModifiedByAccount());
    }

    @Test
    public void accountOfAServerIsStoredAsPlainAccount() throws Exception {
        Path db = write(new FileInfo[]{file("a.txt", NullAccountFiles.nullAccount())}, new MemberInfo[]{server});
        String content = new String(Files.readAllBytes(db), StandardCharsets.ISO_8859_1);
        assertFalse(content.contains("SecurityManagerClient"), "No anonymous class in the database");
        // Also readable by the classes of 28.3.101
        try (ObjectInputStream in = LookAheadObjectInputStream.openFile(db, LIGHT)) {
            assertPlainAccount(((FileInfo[]) in.readObject())[0].getModifiedByAccount());
        }
    }

    @Test
    public void accountOfAServerKeepsTheNameOfEarlierVersions() {
        Class<?> nullAccountClass = NullAccountFiles.nullAccount().getClass();
        assertEquals(SecurityManagerClient.LEGACY_NULL_ACCOUNT_CLASS, nullAccountClass.getName());
        assertSame(AccountInfo.class, nullAccountClass.getSuperclass());
        // What NullAccountFiles writes as legacy class descriptor
        ObjectStreamClass desc = ObjectStreamClass.lookup(nullAccountClass);
        assertEquals(1L, desc.getSerialVersionUID());
        assertEquals(0, desc.getFields().length);
    }

    @Test
    public void otherClassesAreStillRefused() throws Exception {
        FileInfo[] files = {file("a.txt", NullAccountFiles.legacyAccount())};
        // Allowed by the protocol whitelist, not by the database
        assertRefused(writeLegacy(files, FolderPermission.read(foInfo)), Folder.DB_CLASSES);
        assertRefused(writeLegacy(files, new URL("http://localhost/")), Folder.DB_CLASSES);
        assertRefused(writeLegacy(new URL("http://localhost/")), FileArchiverImpl.META_CLASSES);
    }

    private FileInfo file(String name, AccountInfo account) {
        return FileInfoFactory.unmarshallExistingFile(foInfo, name, null, 10L, server, account, new Date(5000), 1, null,
            false, null);
    }

    private static void assertPlainAccount(AccountInfo account) {
        assertNotNull(account);
        assertSame(AccountInfo.class, account.getClass());
        assertNull(account.getOID());
        assertNull(account.getUsername());
    }

    private static void assertRefused(Path file, Set<String> classes) {
        assertThrows(InvalidClassException.class, () -> {
            try (ObjectInputStream in = LookAheadObjectInputStream.openFile(file, classes)) {
                while (true) {
                    in.readObject();
                }
            }
        });
    }

    private Path writeLegacy(Object... objects) throws IOException {
        Path file = Files.createTempFile(dir, "legacy", ".db");
        try (ObjectOutputStream out = NullAccountFiles.legacyStream(Files.newOutputStream(file))) {
            for (Object object : objects) {
                out.writeObject(object);
            }
        }
        return file;
    }

    private Path write(Object... objects) throws IOException {
        Path file = Files.createTempFile(dir, "db", ".db");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            for (Object object : objects) {
                out.writeObject(object);
            }
        }
        return file;
    }
}
