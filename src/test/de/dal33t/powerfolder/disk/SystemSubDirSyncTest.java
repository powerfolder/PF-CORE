/*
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

import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.light.DirectoryInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.message.FolderFilesChanged;
import de.dal33t.powerfolder.message.RequestDownload;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;

import java.io.ObjectOutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * INT-1980: The sync never reads or writes the system directory of a folder - whatever a member's file list, deletion
 * or download request names - and the meta folder keeps syncing.
 */
public class SystemSubDirSyncTest extends TwoControllerTestCase {

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        connectBartAndLisa();
        joinTestFolder(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
    }

    public void testAFileListNamingTheSystemDirectoryIsNotStored() {
        Folder folder = getFolderAtBart();
        Member lisa = lisaAtBart();
        FileInfo archive = remoteFile(".PowerFolder/archive/x.txt", false);
        FileInfo nested = remoteFile("sub/.powerfolder/FolderInfo", false);
        FileInfo directory = remoteFile("%2EPowerFolder", true);
        FileInfo content = remoteFile("Konzept.PowerFolder.docx", false);
        for (FileInfo fInfo : new FileInfo[]{archive, nested, directory, content}) {
            folder.fileListChanged(lisa, FolderFilesChanged.create(fInfo, false));
        }

        assertNull("Not stored: a file of the archive", folder.getDAO().find(archive, lisa.getId()));
        assertNull("Not stored: inside a subdirectory's system dir", folder.getDAO().find(nested, lisa.getId()));
        assertNull("Not stored: the system dir, encoded", folder.getDAO().find(directory, lisa.getId()));
        assertNotNull("Stored: content that only carries the name", folder.getDAO().find(content, lisa.getId()));
        TestHelper.waitMilliSeconds(500);
        assertFalse("No directory created", Files.exists(folder.getLocalBase().resolve("sub/.powerfolder")));
    }

    public void testARemoteDeletionInsideTheSystemDirectoryIsIgnored() throws Exception {
        Folder folder = getFolderAtBart();
        Member lisa = lisaAtBart();
        Path diskFile = folder.getLocalBase().resolve(".PowerFolder/probe/y.txt");
        Files.createDirectories(diskFile.getParent());
        Files.write(diskFile, new byte[]{1, 2, 3});
        // A record from before the refusal, the member's deletion as newer version of it
        folder.getDAO().store(null, FileInfoFactory.unmarshallExistingFile(folder.getInfo(), ".PowerFolder/probe/y.txt",
            null, 3, getContollerBart().getMySelf().getInfo(), null, new Date(0), 0, null, false, null));
        folder.getDAO().store(lisa.getId(), FileInfoFactory.unmarshallDeletedFile(folder.getInfo(),
            ".PowerFolder/probe/y.txt", null, lisa.getInfo(), null, new Date(), 1, null, false, null));

        folder.syncRemoteDeletedFiles(true);

        assertTrue("A member deletes nothing in the system directory", Files.exists(diskFile));
    }

    public void testARequestForAFileOfTheSystemDirectoryIsNotServed() throws Exception {
        Folder folder = getFolderAtBart();
        String name = ".PowerFolder/lp" + folder.getId() + ".json";
        Path diskFile = folder.getLocalBase().resolve(name);
        Files.write(diskFile, "{}".getBytes("UTF-8"));
        FileInfo requested = remoteFile(name, false);

        assertNull("No upload of the upload form data",
            getContollerBart().getTransferManager().queueUpload(lisaAtBart(), new RequestDownload(requested)));
        assertNull("Nor a record of it from an instant scan", folder.getDAO().find(requested, null));
        assertNull("A scan of it is refused, too", folder.scanChangedFile(requested));
    }

    public void testNoSubfolderIsSharedInsideTheSystemDirectory() {
        Folder folder = getFolderAtBart();
        DirectoryInfo archive = (DirectoryInfo) remoteFile(".PowerFolder/archive", true);
        try {
            folder.share(archive);
            fail("No subfolder inside the system directory");
        } catch (IllegalArgumentException expected) {
            // Refused
        }
    }

    public void testTheMembersFileReadsMembersOnly() throws Exception {
        Folder folder = getFolderAtBart();
        Folder metaFolder = getContollerBart().getFolderRepository().getMetaFolder(folder.getInfo());
        assertNotNull("Sanity: the meta folder is there", metaFolder);
        Path file = metaFolder.getLocalBase().resolve(Folder.METAFOLDER_MEMBERS);
        FileInfo membersFile = FileInfoFactory.lookupInstance(metaFolder, file);
        assertFalse("The meta folder's own names are no system dir names", Folder.namesSystemSubDir(membersFile));

        Map<String, Object> members = new HashMap<>();
        MemberInfo lisa = getContollerLisa().getMySelf().getInfo();
        members.put(lisa.getId(), lisa);
        writeObject(file, members);
        assertEquals("The members a member wrote are read", 1, readMembers(folder, membersFile).size());

        members.put("other", new SimpleDateFormat());
        writeObject(file, members);
        assertTrue("A class beyond the allow list is not read", readMembers(folder, membersFile).isEmpty());
    }

    private Member lisaAtBart() {
        return getContollerBart().getNodeManager().getNode(getContollerLisa().getMySelf().getInfo());
    }

    private FileInfo remoteFile(String name, boolean directory) {
        return FileInfoFactory.unmarshallExistingFile(getFolderAtBart().getInfo(), name, null, directory ? 0 : 10,
            getContollerLisa().getMySelf().getInfo(), null, new Date(), 1, null, directory, null);
    }

    private static void writeObject(Path file, Object object) throws Exception {
        Files.createDirectories(file.getParent());
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            out.writeObject(object);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MemberInfo> readMembers(Folder folder, FileInfo membersFile) throws Exception {
        Method read = Folder.class.getDeclaredMethod("readMetaFolderMembers", FileInfo.class);
        read.setAccessible(true);
        return (Map<String, MemberInfo>) read.invoke(folder, membersFile);
    }
}
