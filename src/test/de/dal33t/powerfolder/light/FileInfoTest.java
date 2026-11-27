/*
 * Copyright 2004 - 2013 Christian Sprajc. All rights reserved.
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
 * $Id: FileInfoTest.java 20159 2012-11-24 19:44:04Z sprajc $
 */
package de.dal33t.powerfolder.light;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.util.Date;

import junit.framework.TestCase;
import de.dal33t.powerfolder.message.RequestDownload;
import de.dal33t.powerfolder.message.RequestDownloadExt;
import de.dal33t.powerfolder.message.StartUpload;
import de.dal33t.powerfolder.message.StartUploadExt;
import de.dal33t.powerfolder.message.StopUpload;
import de.dal33t.powerfolder.message.StopUploadExt;
import de.dal33t.powerfolder.util.ByteSerializer;
import de.dal33t.powerfolder.util.IdGenerator;

public class FileInfoTest extends TestCase {

    public void testRenameRelativeFileName() throws Exception {

        // Check root level file name change.
        assertEquals("Simple", "myFile.txt",
            FileInfo.renameRelativeFileName("oldFile.txt", "myFile.txt"));

        // Check single-depth change.
        assertEquals("Directory", "directory/myFile.txt",
            FileInfo.renameRelativeFileName("directory/oldFile.txt",
                "myFile.txt"));

        // Check multiple directory depth change.
        assertEquals("Subdirectory", "directory/subdirectory/myFile.txt",
            FileInfo.renameRelativeFileName(
                "directory/subdirectory/oldFile.txt", "myFile.txt"));

        // Check illegal '/' character in new file name.
        try {
            FileInfo.renameRelativeFileName("directory/oldFile.txt",
                "duff/File.txt");
            fail("Unix separator");
        } catch (IllegalArgumentException e) {
            // Expected
        }
    }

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
     * INT-1844: A relative name must never resolve outside of its folder. Only whole ".." segments are bad.
     */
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

        assertTrue("The base directory", FileInfo.isSafeRelativeName(""));
        assertTrue(FileInfo.isSafeRelativeName("a..b"));
        assertTrue(FileInfo.isSafeRelativeName("..hidden"));
        assertTrue(FileInfo.isSafeRelativeName("dir/..hidden/x..y"));
        assertTrue(FileInfo.isSafeRelativeName("x.."));
        assertTrue(FileInfo.isSafeRelativeName("..."));
        assertTrue("A backslash is a legal name char on Linux", FileInfo.isSafeRelativeName("a\\b.txt"));
        assertTrue(FileInfo.isSafeRelativeName("dir/C:x"));
        assertTrue(FileInfo.isSafeRelativeName("Report: 2026.txt"));
    }

    /**
     * INT-1989: A drive-relative name ("C:x") resolves on drive C: under Windows - refused there only. Elsewhere it is
     * a legal name (macOS stores a Finder "/" as ":"), and the file list or folder database carrying it stays readable.
     */
    public void testDriveRelativeNameRefusedOnWindowsOnly() throws Exception {
        assertFalse(FileInfo.isSafeRelativeName("C:x", true));
        assertFalse(FileInfo.isSafeRelativeName("c:a/b", true));
        assertTrue(FileInfo.isSafeRelativeName("dir/C:x", true));
        assertTrue(FileInfo.isSafeRelativeName("Report: 2026.txt", true));
        assertTrue(FileInfo.isSafeRelativeName("C:x", false));
        assertTrue(FileInfo.isSafeRelativeName("a:notes.txt", false));
        assertFalse("Drive-absolute stays refused everywhere", FileInfo.isSafeRelativeName("C:/x", false));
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
            try {
                ByteSerializer.deserializeStatic(plain, true);
                fail("Drive-relative name read on Windows");
            } catch (InvalidObjectException expected) {
                // refused
            }
            try {
                FileInfoFactory.lookupInstance(foInfo, "C:x");
                fail("Drive-relative name created on Windows");
            } catch (IllegalArgumentException expected) {
                // refused
            }
        } else {
            assertEquals("a:notes.txt", ((FileInfo) ByteSerializer.deserializeStatic(plain, true)).getRelativeName());
            assertEquals("C:x", FileInfoFactory.lookupInstance(foInfo, "C:x").getRelativeName());
        }
    }

    public void testEscapingNameIsRejectedOnConstruction() {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("INT-1844 " + IdGenerator.makeFolderId());
        for (String name : new String[]{"../x", "a/../../x", "/abs", "C:/x", "a/.."}) {
            try {
                FileInfoFactory.lookupInstance(foInfo, name);
                fail("lookupInstance accepted " + name);
            } catch (IllegalArgumentException e) {
                // Expected
            }
            try {
                FileInfoFactory.unmarshallExistingFile(foInfo, name, null, 1, null, null, new Date(), 1, null, false,
                    null);
                fail("unmarshallExistingFile accepted " + name);
            } catch (IllegalArgumentException e) {
                // Expected
            }
        }
        assertEquals("a..b", FileInfoFactory.lookupInstance(foInfo, "a..b").getRelativeName());
        assertEquals("..hidden", FileInfoFactory.lookupInstance(foInfo, "..hidden").getRelativeName());
    }

    /**
     * INT-1844: A peer may announce any name - deserialization (plain and externalized) must refuse it.
     */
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
            try {
                ByteSerializer.deserializeStatic(plain, true);
                fail("Plain deserialization accepted " + name);
            } catch (InvalidObjectException e) {
                // Expected
            }

            byte[] ext = ByteSerializer.serializeStatic(new RequestDownloadExt(fInfo, 0), true);
            try {
                ByteSerializer.deserializeStatic(ext, true);
                fail("Externalized deserialization accepted " + name);
            } catch (InvalidObjectException e) {
                // Expected
            }
        }
    }

    /**
     * INT-1844: A D2D peer may announce any name - the proto constructor must refuse it as well.
     */
    public void testEscapingNameIsRejectedFromD2D() {
        for (String name : new String[]{"../x", "a/../../x", "/abs", "C:/x"}) {
            de.dal33t.powerfolder.protocol.FileInfoProto.FileInfo proto =
                de.dal33t.powerfolder.protocol.FileInfoProto.FileInfo.newBuilder().setFileName(name).build();
            try {
                new FileInfo(proto);
                fail("D2D accepted " + name);
            } catch (IllegalArgumentException e) {
                // Expected
            }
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
}
