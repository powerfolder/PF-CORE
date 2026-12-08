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
package de.dal33t.powerfolder.folder;

import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.transfer.FileRequestor;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PFC-3673: Files announced by a member before it joined the folder are downloaded right after the join, not only
 * by the periodic file requestor run.
 */
public class FileRequestOnJoinTest extends TwoControllerTestCase {

    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        connectBartAndLisa();
        joinTestFolder(SyncProfile.AUTOMATIC_DOWNLOAD);
    }

    @Test
    public void testDownloadStartsWhenMemberJoinsAfterFileList() {
        final Folder folderBart = getFolderAtBart();
        final Folder folderLisa = getFolderAtLisa();
        final Member lisa = lisaAtBart();
        assertTrue(lisa.isCompletelyConnected(), "Lisa not connected at Bart");

        // Lisa is no member at Bart yet, like right after accepting an invitation
        folderBart.remove(lisa);
        assertFalse(folderBart.hasMember(lisa), "Lisa still member at Bart");

        Path lisaFile = TestHelper.createRandomFile(folderLisa.getLocalBase());
        scanFolder(folderLisa);
        TestHelper.waitForCondition(20, new ConditionWithMessage() {
            @Override
            public String message() {
                return "Bart did not receive the file list of Lisa: " + folderBart.getFilesAsCollection(lisa);
            }

            @Override
            public boolean reached() {
                Collection<FileInfo> files = folderBart.getFilesAsCollection(lisa);
                return files != null && files.size() == 1;
            }
        });
        // The file requestor ran on the file list, but without a member nothing is requested
        TestHelper.waitMilliSeconds(1000);
        assertEquals(0, folderBart.getKnownItemCount(), "Bart downloaded before Lisa joined");

        assertTrue(folderBart.join(lisa), "Lisa did not join at Bart");

        // Far below the periodic file requestor interval (file.requestor.interval.seconds=300)
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            @Override
            public String message() {
                return "Bart did not download after Lisa joined. Known files: " + folderBart.getKnownItemCount();
            }

            @Override
            public boolean reached() {
                return folderBart.getKnownItemCount() == 1
                    && Files.exists(folderBart.getLocalBase().resolve(lisaFile.getFileName()));
            }
        });
    }

    @Test
    public void testNoDownloadOnJoinWithoutAutodownload() {
        final Folder folderBart = getFolderAtBart();
        final Folder folderLisa = getFolderAtLisa();
        final Member lisa = lisaAtBart();
        folderBart.setSyncProfile(SyncProfile.MANUAL_SYNCHRONIZATION);
        folderBart.remove(lisa);

        TestHelper.createRandomFile(folderLisa.getLocalBase());
        scanFolder(folderLisa);
        TestHelper.waitForCondition(20, new ConditionWithMessage() {
            @Override
            public String message() {
                return "Bart did not receive the file list of Lisa: " + folderBart.getFilesAsCollection(lisa);
            }

            @Override
            public boolean reached() {
                Collection<FileInfo> files = folderBart.getFilesAsCollection(lisa);
                return files != null && files.size() == 1;
            }
        });

        assertTrue(folderBart.join(lisa), "Lisa did not join at Bart");
        TestHelper.waitMilliSeconds(3000);
        assertEquals(0, folderBart.getKnownItemCount(), "Bart downloaded without autodownload");
    }

    @Test
    public void testFolderCreationWithStoredMemberLogsNoUnjoinedWarning() {
        Folder folderBart = getFolderAtBart();
        Member lisa = lisaAtBart();
        assertTrue(folderBart.hasMember(lisa), "Lisa no member at Bart");
        FolderInfo foInfo = folderBart.getInfo();
        Path baseDir = folderBart.getLocalBase();
        // Keeps the folder database with Lisa as stored member
        getContollerBart().getFolderRepository().removeFolder(folderBart, false);
        assertNull(getContollerBart().getFolderRepository().getFolder(foInfo), "Folder still registered at Bart");

        List<String> warnings = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue() && r.getMessage() != null
                    && r.getMessage().contains("Not joined, not requesting files"))
                {
                    warnings.add(r.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(FileRequestor.class.getName());
        logger.addHandler(handler);
        try {
            Folder recreated = joinFolder(foInfo, baseDir, getContollerBart(), SyncProfile.AUTOMATIC_DOWNLOAD);
            assertTrue(recreated.hasMember(lisa), "Stored member Lisa not joined while loading the folder");
            assertTrue(warnings.isEmpty(), "Requested files on a folder not yet registered: " + warnings);
        } finally {
            logger.removeHandler(handler);
        }
    }

    private Member lisaAtBart() {
        return getContollerBart().getNodeManager().getNode(getContollerLisa().getMySelf().getInfo());
    }
}
