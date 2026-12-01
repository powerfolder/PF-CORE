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


import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.util.Date;

import de.dal33t.powerfolder.message.RequestDownload;
import de.dal33t.powerfolder.message.RequestDownloadExt;
import de.dal33t.powerfolder.message.StartUpload;
import de.dal33t.powerfolder.message.StartUploadExt;
import de.dal33t.powerfolder.message.StopUpload;
import de.dal33t.powerfolder.message.StopUploadExt;
import de.dal33t.powerfolder.util.ByteSerializer;
import de.dal33t.powerfolder.util.IdGenerator;

public class FileInfoTest {

    @Test
    public void testRenameRelativeFileName() throws Exception {

        // Check root level file name change.
        assertEquals("myFile.txt",
            FileInfo.renameRelativeFileName("oldFile.txt", "myFile.txt"),
            "Simple");

        // Check single-depth change.
        assertEquals("directory/myFile.txt",
            FileInfo.renameRelativeFileName("directory/oldFile.txt",
                "myFile.txt"),
            "Directory");

        // Check multiple directory depth change.
        assertEquals("directory/subdirectory/myFile.txt",
            FileInfo.renameRelativeFileName(
                "directory/subdirectory/oldFile.txt", "myFile.txt"),
            "Subdirectory");

        // Check illegal '/' character in new file name.
        try {
            FileInfo.renameRelativeFileName("directory/oldFile.txt",
                "duff/File.txt");
            fail("Unix separator");
        } catch (IllegalArgumentException e) {
            // Expected
        }
    }

    @Test
    public void testSerialize() throws IOException, ClassNotFoundException {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("Random name of folder " + IdGenerator.makeFolderId());
        MemberInfo mInfo = new MemberInfo("Nickname", IdGenerator.makeId(),
            IdGenerator.makeId());
        AccountInfo aInfo = new AccountInfo("Nickname", IdGenerator.makeId(),
            "Nick name hans");
        FileInfo fInfo = FileInfoFactory.unmarshallExistingFile(foInfo,
            "subdir/Xyz/Filename.xlsx", IdGenerator.makeFileId(), 6300404,
            mInfo, aInfo, new Date(), 4711, "MD5:XYZ", false, "sync,share,xx");

        byte[] buf = ByteSerializer.serializeStatic(fInfo, true);

        FileInfo copy = (FileInfo) ByteSerializer.deserializeStatic(buf, true);

        testAssertEquals(fInfo, copy);

        // Second test in EXT message
        StartUploadExt stu = new StartUploadExt(fInfo);
        buf = ByteSerializer.serializeStatic(stu, true);
        StartUpload suCopy = (StartUpload) ByteSerializer.deserializeStatic(
            buf, true);
        copy = suCopy.getFile();
        testAssertEquals(fInfo, copy);

        // Partial files filled
        fInfo = FileInfoFactory.unmarshallExistingFile(foInfo,
            "subdir/Xyz/Filename2.xlsx", null, 6300404, mInfo, aInfo,
            new Date(), 4711, "MD5:395395840958409584309;@dfslfjskfjdkfj",
            false, null);
        StopUploadExt sou = new StopUploadExt(fInfo);
        buf = ByteSerializer.serializeStatic(sou, true);
        StopUpload soCopy = (StopUpload) ByteSerializer.deserializeStatic(buf,
            true);
        copy = soCopy.getFile();
        testAssertEquals(fInfo, copy);

        fInfo = FileInfoFactory.unmarshallExistingFile(foInfo,
            "subdir/Xyz/Filename2.xlsx", null, 6300404, mInfo, aInfo,
            new Date(), 4711, "MD5:395395840958409584309;@dfslfjskfjdkfj",
            false, null);
        RequestDownload dl = new RequestDownloadExt(fInfo, 0);
        buf = ByteSerializer.serializeStatic(dl, true);
        RequestDownload dlCopy = (RequestDownload) ByteSerializer
            .deserializeStatic(buf, true);
        copy = dlCopy.file;
        testAssertEquals(fInfo, copy);
    }

    /**
     * PFS-5700: sharing "Team" must not hand out anything of the sibling "Team2". Both live in the same
     * top folder, and the shared subfolder reads the top folder's rows through a filter on this method -
     * a bare prefix comparison made the neighbour's files content of the share.
     */
    @Test
    public void testNamePrefixNeighbourIsNotInTheSharedSubFolder() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Top", "PFS-5700");
        FolderInfo team = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "Team"));

        FileInfo own = FileInfoFactory.lookupInstance(top, "Team/report.txt");
        FileInfo neighbour = FileInfoFactory.lookupInstance(top, "Team2/geheim.txt");
        FileInfo neighbourFile = FileInfoFactory.lookupInstance(top, "Team2");
        FileInfo root = FileInfoFactory.lookupDirectory(top, "Team");

        assertTrue(own.isInSubFolder("Team"), "The share's own file belongs to it");
        assertTrue(root.isInSubFolder("Team"), "The share's root node belongs to it");
        assertFalse(neighbour.isInSubFolder("Team"), "A file below the name-prefix neighbour is not content of the share");
        assertFalse(neighbourFile.isInSubFolder("Team"), "A file whose name starts with the share's name is not content of it");

        assertTrue(own.isInSubFolder(team), "The share's own file belongs to it");
        assertFalse(neighbour.isInSubFolder(team), "A file below the name-prefix neighbour is not content of the share");

        // The mapping into subfolder coordinates must refuse it rather than produce a "/geheim.txt" row.
        try {
            FileInfoFactory.mapToSubFolder(neighbour, team);
            fail("Mapping a neighbour's file into the share must be refused");
        } catch (IllegalArgumentException e) {
            // Expected
        }
    }

    /**
     * PFS-5850: the counterpart of {@link FileInfo#getFilenameOnly()} - everything before the last
     * separator, blank at the top level of a folder. Relative names are always separated by {@code /},
     * whatever the platform, so this is string arithmetic and not path arithmetic.
     */
    @Test
    public void testParentOfRelativeName() {
        assertEquals("directory/subdirectory",
            FileInfo.parentOfRelativeName("directory/subdirectory/myFile.txt"));
        assertEquals("directory", FileInfo.parentOfRelativeName("directory/myFile.txt"));
        assertEquals("", FileInfo.parentOfRelativeName("myFile.txt"), "At the top level there is no parent");
        assertEquals("", FileInfo.parentOfRelativeName(""));
        assertEquals("directory", FileInfo.parentOfRelativeName("directory/"), "A trailing separator leaves the whole name as the parent");
    }

    /**
     * INT-1844: A relative name must never resolve outside of its folder. Only whole ".." segments are bad.
     */
    @Test
    public void testSafeRelativeName() {
        assertFalse(FileInfo.isSafeRelativeName(null));
        assertFalse(FileInfo.isSafeRelativeName(".."));
        assertFalse(FileInfo.isSafeRelativeName("../x"));
        assertFalse(FileInfo.isSafeRelativeName("a/../../x"));
        assertFalse(FileInfo.isSafeRelativeName("a/.."));
        assertFalse(FileInfo.isSafeRelativeName("/abs"));
        assertFalse(FileInfo.isSafeRelativeName("/etc/x"));
        assertFalse(FileInfo.isSafeRelativeName("C:/x"));
        assertFalse(FileInfo.isSafeRelativeName("c:\\x"));
        assertFalse(FileInfo.isSafeRelativeName("C:"));
        assertFalse(FileInfo.isSafeRelativeName("\\x"));
        assertFalse(FileInfo.isSafeRelativeName("\\\\server\\share\\x"));
        assertFalse(FileInfo.isSafeRelativeName("..\\x"));
        assertFalse(FileInfo.isSafeRelativeName("a\\..\\..\\x"));
        assertFalse(FileInfo.isSafeRelativeName("a/b" + (char) 0 + "c"));

        assertTrue(FileInfo.isSafeRelativeName(""), "The base directory");
        assertTrue(FileInfo.isSafeRelativeName("a..b"));
        assertTrue(FileInfo.isSafeRelativeName("..hidden"));
        assertTrue(FileInfo.isSafeRelativeName("dir/..hidden/x..y"));
        assertTrue(FileInfo.isSafeRelativeName("x.."));
        assertTrue(FileInfo.isSafeRelativeName("..."));
        assertTrue(FileInfo.isSafeRelativeName("a\\b.txt"), "A backslash is a legal name char on Linux");
        assertTrue(FileInfo.isSafeRelativeName("dir/C:x"));
        assertTrue(FileInfo.isSafeRelativeName("Report: 2026.txt"));
    }

    /**
     * INT-1989: A drive-relative name ("C:x") resolves on drive C: under Windows - refused there only. Elsewhere it is
     * a legal name (macOS stores a Finder "/" as ":"), and the file list or folder database carrying it stays readable.
     */
    @Test
    public void testDriveRelativeNameRefusedOnWindowsOnly() throws Exception {
        assertFalse(FileInfo.isSafeRelativeName("C:x", true));
        assertFalse(FileInfo.isSafeRelativeName("c:a/b", true));
        assertTrue(FileInfo.isSafeRelativeName("dir/C:x", true));
        assertTrue(FileInfo.isSafeRelativeName("Report: 2026.txt", true));
        assertTrue(FileInfo.isSafeRelativeName("C:x", false));
        assertTrue(FileInfo.isSafeRelativeName("a:notes.txt", false));
        assertFalse(FileInfo.isSafeRelativeName("C:/x", false), "Drive-absolute stays refused everywhere");
        assertFalse(FileInfo.isSafeRelativeName("C:", false));
        boolean windows = de.dal33t.powerfolder.util.os.OSUtil.isWindowsSystem();
        assertEquals(!windows, FileInfo.isSafeRelativeName("a:notes.txt"));

        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("INT-1989 " + IdGenerator.makeFolderId());
        MemberInfo mInfo = new MemberInfo("Nickname", IdGenerator.makeId(), IdGenerator.makeId());
        FileInfo fInfo = FileInfoFactory.unmarshallExistingFile(foInfo, "subdir/Filename.txt",
            IdGenerator.makeFileId(), 4711, mInfo, null, new Date(), 1, null, false, null);
        java.lang.reflect.Field field = FileInfo.class.getDeclaredField("fileName");
        field.setAccessible(true);
        field.set(fInfo, "a:notes.txt");
        byte[] plain = ByteSerializer.serializeStatic(fInfo, true);
        if (windows) {
            assertThrows(InvalidObjectException.class, () -> ByteSerializer.deserializeStatic(plain, true));
            assertThrows(IllegalArgumentException.class, () -> FileInfoFactory.lookupInstance(foInfo, "C:x"));
        } else {
            assertEquals("a:notes.txt", ((FileInfo) ByteSerializer.deserializeStatic(plain, true)).getRelativeName());
            assertEquals("C:x", FileInfoFactory.lookupInstance(foInfo, "C:x").getRelativeName());
        }
    }

    @Test
    public void testEscapingNameIsRejectedOnConstruction() {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("INT-1844 " + IdGenerator.makeFolderId());
        for (String name : new String[]{"../x", "a/../../x", "/abs", "C:/x", "a/.."}) {
            assertThrows(IllegalArgumentException.class, () -> FileInfoFactory.lookupInstance(foInfo, name), name);
            assertThrows(IllegalArgumentException.class, () -> FileInfoFactory.unmarshallExistingFile(foInfo, name,
                null, 1, null, null, new Date(), 1, null, false, null), name);
        }
        assertEquals("a..b", FileInfoFactory.lookupInstance(foInfo, "a..b").getRelativeName());
        assertEquals("..hidden", FileInfoFactory.lookupInstance(foInfo, "..hidden").getRelativeName());
    }

    /**
     * INT-1844: A peer may announce any name - deserialization (plain and externalized) must refuse it.
     */
    @Test
    public void testEscapingNameIsRejectedOnDeserialization() throws Exception {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("INT-1844 " + IdGenerator.makeFolderId());
        MemberInfo mInfo = new MemberInfo("Nickname", IdGenerator.makeId(), IdGenerator.makeId());
        for (String name : new String[]{"../../x", "//etc/x", "C:/x", "a/..\\..\\x"}) {
            FileInfo fInfo = FileInfoFactory.unmarshallExistingFile(foInfo, "subdir/Filename.txt",
                IdGenerator.makeFileId(), 4711, mInfo, null, new Date(), 1, null, false, null);
            java.lang.reflect.Field field = FileInfo.class.getDeclaredField("fileName");
            field.setAccessible(true);
            field.set(fInfo, name);

            byte[] plain = ByteSerializer.serializeStatic(fInfo, true);
            assertThrows(InvalidObjectException.class, () -> ByteSerializer.deserializeStatic(plain, true), name);

            byte[] ext = ByteSerializer.serializeStatic(new RequestDownloadExt(fInfo, 0), true);
            assertThrows(InvalidObjectException.class, () -> ByteSerializer.deserializeStatic(ext, true), name);
        }
    }

    /**
     * INT-1844: A D2D peer may announce any name - the proto constructor must refuse it as well.
     */
    @Test
    public void testEscapingNameIsRejectedFromD2D() {
        for (String name : new String[]{"../x", "a/../../x", "/abs", "C:/x"}) {
            de.dal33t.powerfolder.protocol.FileInfoProto.FileInfo proto =
                de.dal33t.powerfolder.protocol.FileInfoProto.FileInfo.newBuilder().setFileName(name).build();
            assertThrows(IllegalArgumentException.class, () -> new FileInfo(proto), name);
        }
    }

    private void testAssertEquals(FileInfo fInfo, FileInfo copy) {
        // Test
        assertEquals(fInfo, copy);
        assertEquals(fInfo.getFolderInfo(), copy.getFolderInfo());
        assertEquals(fInfo.getRelativeName(), copy.getRelativeName());
        assertEquals(fInfo.getFilenameOnly(), copy.getFilenameOnly());
        assertEquals(fInfo.getExtension(), copy.getExtension());
        assertEquals(fInfo.getSize(), copy.getSize());
        assertEquals(fInfo.getModifiedBy(), copy.getModifiedBy());
        assertEquals(fInfo.getModifiedDate(), copy.getModifiedDate());
        assertEquals(fInfo.getVersion(), copy.getVersion());

        assertEquals(fInfo.getOID(), copy.getOID());
        assertEquals(fInfo.getHashes(), copy.getHashes());
        assertEquals(fInfo.getTags(), copy.getTags());
    }

    /** PFS-5902: The placeholder of a version recovered from the archive is no known account. */
    @Test
    public void testModifiedByKnownAccount() {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("Known account " + IdGenerator.makeFolderId());
        MemberInfo device = new MemberInfo("Nickname", IdGenerator.makeId(), null);
        AccountInfo alice = new AccountInfo(IdGenerator.makeId(), "alice", "Alice");

        assertEquals(alice, file(foInfo, device, alice).getModifiedByKnownAccount());
        assertNull(file(foInfo, device, null).getModifiedByKnownAccount());
        FileInfo restored = file(foInfo, device, FileInfo.UNKNOWN_FROM_ARCHIVE);
        assertEquals(FileInfo.UNKNOWN_FROM_ARCHIVE, restored.getModifiedByAccount(), "Sanity");
        assertNull(restored.getModifiedByKnownAccount());
    }

    private static FileInfo file(FolderInfo foInfo, MemberInfo device, AccountInfo account) {
        return FileInfoFactory.unmarshallExistingFile(foInfo, "file.txt", null, 1L, device, account, new Date(), 1,
            null, false, null);
    }
}
