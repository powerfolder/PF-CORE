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
package de.dal33t.powerfolder.transfer;

import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.security.NullAccountFiles;
import de.dal33t.powerfolder.util.LookAheadObjectInputStream;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Range;
import de.dal33t.powerfolder.util.delta.FilePartsRecord;
import de.dal33t.powerfolder.util.delta.FilePartsState;
import de.dal33t.powerfolder.util.delta.FilePartsState.PartState;
import de.dal33t.powerfolder.util.delta.PartInfo;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * INT-1990: The resume state of a download (system directory of the folder) is read with its own classes only, deep
 * enough for the parts tree of a large file.
 */
public class DownloadMetaFileTest {
    private Path dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("int1990");
    }

    @After
    public void tearDown() throws IOException {
        PathUtils.recursiveDelete(dir);
    }

    @Test
    public void resumeStateOfALargeFileIsRead() throws Exception {
        long length = 1L << 40;
        FilePartsState state = new FilePartsState(length);
        // Single bytes at the start split the parts tree about 40 levels deep - deeper than a message may nest.
        state.setPartState(Range.getRangeByLength(0, 1), PartState.AVAILABLE);
        state.setPartState(Range.getRangeByLength(2, 1), PartState.AVAILABLE);
        FilePartsRecord record = new FilePartsRecord(length, new PartInfo[]{new PartInfo(0, 1, new byte[16])}, 1024,
            new byte[16]);
        FileInfo fInfo = FileInfoFactory.lookupInstanceForTest(FolderInfoFactory.newTopFolderForTest("int1990"),
            "large.bin", new Date(5000));
        List<Object> content = new LinkedList<>(List.of(state, record));
        Path file = write(fInfo, content);

        try (ObjectInputStream in = openMeta(file)) {
            assertEquals(fInfo, in.readObject());
            List<?> read = (List<?>) in.readObject();
            FilePartsState readState = (FilePartsState) read.get(0);
            assertEquals(2, readState.countPartStates(readState.getRange(), PartState.AVAILABLE));
            assertEquals(record.getFileLength(), ((FilePartsRecord) read.get(1)).getFileLength());
        }
    }

    /** A download from a server: earlier versions stored its account under the name of an anonymous class. */
    @Test
    public void resumeStateWithTheAccountOfAServerIsRead() throws Exception {
        FileInfo fInfo = FileInfoFactory.unmarshallExistingFile(FolderInfoFactory.newTopFolderForTest("int1990"),
            "a.bin", null, 10L, null, NullAccountFiles.legacyAccount(), new Date(5000), 1, null, false, null);
        Path file = dir.resolve("legacy-meta");
        try (ObjectOutputStream out = NullAccountFiles.legacyStream(Files.newOutputStream(file))) {
            out.writeObject(fInfo);
            out.writeObject(new LinkedList<>());
        }
        try (ObjectInputStream in = openMeta(file)) {
            AccountInfo account = ((FileInfo) in.readObject()).getModifiedByAccount();
            assertSame(AccountInfo.class, account.getClass());
            assertNull(account.getOID());
            assertEquals(List.of(), in.readObject());
        }
    }

    @Test
    public void foreignClassIsRefused() throws Exception {
        Path file = write(new LinkedList<>(List.of(new URL("http://localhost/"))));
        try (ObjectInputStream in = openMeta(file)) {
            Object read = in.readObject();
            fail("Read although refused: " + read);
        } catch (InvalidClassException e) {
            // Expected
        }
    }

    /** Of its package only the account of a server passes, under its class name of earlier versions. */
    @Test
    public void otherSecurityClassIsRefused() throws Exception {
        Path file = write(new LinkedList<>(List.of(FolderPermission.read(FolderInfoFactory.newTopFolderForTest(
            "int1994")))));
        try (ObjectInputStream in = openMeta(file)) {
            Object read = in.readObject();
            fail("Read although refused: " + read);
        } catch (InvalidClassException e) {
            // expected
        }
    }

    private static ObjectInputStream openMeta(Path file) throws IOException {
        return LookAheadObjectInputStream.openFile(file, AbstractDownloadManager.META_MAX_DEPTH,
            AbstractDownloadManager.META_CLASSES);
    }

    private Path write(Object... objects) throws IOException {
        Path file = dir.resolve("meta");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            for (Object object : objects) {
                out.writeObject(object);
            }
        }
        return file;
    }
}
