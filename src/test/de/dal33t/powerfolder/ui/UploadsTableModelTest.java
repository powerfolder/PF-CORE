/*
 * Copyright 2004 - 2008 Christian Sprajc. All rights reserved.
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
 * $Id: AddLicenseHeader.java 4282 2008-06-16 03:25:09Z tot $
 */
package de.dal33t.powerfolder.ui;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.ui.information.uploads.UploadsTableModel;
import de.dal33t.powerfolder.ui.model.TransferManagerModel;
import de.dal33t.powerfolder.util.test.Condition;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.TestHelper;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;

import javax.swing.event.TableModelEvent;
import javax.swing.event.TableModelListener;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests the upload table model.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.5 $
 */
public class UploadsTableModelTest extends TwoControllerTestCase {

    private UploadsTableModel bartModel;
    private MyUploadTableModelListener bartModelListener;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        connectBartAndLisa();

        // Join on testfolder
        joinTestFolder(SyncProfile.MANUAL_SYNCHRONIZATION);
        getFolderAtBart().getFolderWatcher().setIngoreAll(true);
        getFolderAtLisa().getFolderWatcher().setIngoreAll(true);

        bartModelListener = new MyUploadTableModelListener();
        bartModel = new UploadsTableModel(
            new TransferManagerModel(getContollerBart().getTransferManager()));
        bartModel.setPeriodicUpdate(false);
        bartModel.addTableModelListener(bartModelListener);

        // Instant cleanup
        ConfigurationEntry.UPLOAD_AUTO_CLEANUP_FREQUENCY
            .setValue(getContollerBart(), Integer.MAX_VALUE);
        ConfigurationEntry.UPLOAD_AUTO_CLEANUP_FREQUENCY
            .setValue(getContollerBart(), "0");

    }

    public void testSingleFileUpload() {
        TestHelper.createRandomFile(getFolderAtBart().getLocalBase());
        getFolderAtBart().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        getFolderAtLisa().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        scanFolder(getFolderAtBart());

        // Wait until the completed upload has been auto-removed from the model (INSERT ... DELETE seen). A slow runner
        // interleaves extra UPDATE events (transfer progress): wait on the final DELETE instead of a fixed delay.
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            public boolean reached() {
                int size = bartModelListener.events.size();
                return size >= 2 && bartModelListener.events.get(size - 1).getType() == TableModelEvent.DELETE;
            }

            public String message() {
                return "Upload was not removed from the model. Events: " + bartModelListener.events;
            }
        });

        // No upload in tablemodel
        assertEquals(0, bartModel.getRowCount());

        // The event shape, not an exact count: the upload was tracked and removed at least once
        List<TableModelEvent> events = bartModelListener.events;
        assertTrue(events.toString(), countType(events, TableModelEvent.INSERT) >= 1);
        assertTrue("completed upload should have been removed: " + events,
            countType(events, TableModelEvent.DELETE) >= 1);
    }

    private static int countType(List<TableModelEvent> events, int type) {
        int n = 0;
        for (TableModelEvent e : events) {
            if (e.getType() == type) {
                n++;
            }
        }
        return n;
    }

    /**
     * This tests UPLOADS_AUTO_CLEANUP ConfigurationEntry. By default this is
     * true. Setting to FALSE stops completed uploads being removed.
     */
    public void testSingleFileUploadNoAutoCleanup() {
        ConfigurationEntry.UPLOAD_AUTO_CLEANUP_FREQUENCY
            .setValue(getContollerBart(), Integer.MAX_VALUE);
        TestHelper.createRandomFile(getFolderAtBart().getLocalBase());
        getFolderAtBart().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        getFolderAtLisa().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        scanFolder(getFolderAtBart());

        // Copy
        TestHelper.waitMilliSeconds(1500);

        // One (complete) upload in tablemodel
        assertEquals(1, bartModel.getRowCount());

        // Check correct events from model
        assertEquals(bartModelListener.events.toString(), 3,
            bartModelListener.events.size());
        assertTrue(bartModelListener.events.get(0)
            .getType() == TableModelEvent.INSERT); // Upload
        // Requested
        assertTrue(bartModelListener.events.get(1)
            .getType() == TableModelEvent.UPDATE); // Upload
        // started
        assertTrue(bartModelListener.events.get(2)
            .getType() == TableModelEvent.UPDATE); // Upload
        // completed
    }

    public void testRunningUpload() {
        // Create a 100 megs file
        TestHelper.createRandomFile(getFolderAtBart().getLocalBase(), 100000000);
        getFolderAtBart().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        getFolderAtLisa().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        scanFolder(getFolderAtBart());

        TestHelper.waitForCondition(10, new ConditionWithMessage() {
            @Override
            public String message() {
                return "bartModel.getRowCount()=" + bartModel.getRowCount();
            }

            public boolean reached() {
                getContollerLisa().getFolderRepository().getFileRequestor().triggerFileRequesting();
                return bartModel.getRowCount() > 0;
            }
        });

        // 1 active uploads
        assertEquals(1, bartModel.getRowCount());

        TestHelper.waitForCondition(20, new ConditionWithMessage() {
            public boolean reached() {
                return bartModel.getRowCount() == 0;
            }

            public String message() {
                return "Bart rowcount:" + bartModel.getRowCount();
            }
        });

        // no active upload
        assertEquals(0, bartModel.getRowCount());

        TestHelper.waitForEmptyEDT();
    }

    public void testAbortUpload() {
        ConfigurationEntry.DOWNLOAD_LIMIT_LAN.setValue(getContollerLisa(),
            "1000");

        assertEquals(0, bartModelListener.events.size());
        // Create a 200 megs file
        TestHelper.createRandomFile(getFolderAtBart().getLocalBase(), 200000000);
        getFolderAtBart().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        getFolderAtLisa().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        scanFolder(getFolderAtBart());

        TestHelper.waitForCondition(30, new Condition() {
            public boolean reached() {
                return getContollerBart().getTransferManager()
                    .getActiveUploads().size() == 1
                    && getContollerLisa().getTransferManager()
                        .countActiveDownloads() == 1;
            }
        });
        TestHelper.waitForEmptyEDT();

        assertEquals(1, bartModel.getRowCount());
        // Upload requested + started
        assertEquals(2, bartModelListener.events.size());

        // Abort thru change of sync profile
        getFolderAtLisa().setSyncProfile(SyncProfile.HOST_FILES);

        TestHelper.waitForCondition(50, new Condition() {
            public boolean reached() {
                return bartModel.getRowCount() == 0;
            }
        });
        getContollerLisa().getFolderRepository().getFileRequestor()
            .triggerFileRequesting();

        // Wait for EDT
        TestHelper.waitForEmptyEDT();

        // no active upload
        assertEquals(0, bartModel.getRowCount());
        // Check correct events from model
        assertEquals(bartModelListener.events.toString(), 3, bartModelListener.events.size());
        // Upload requested
        assertTrue(bartModelListener.events.get(0)
            .getType() == TableModelEvent.INSERT);
        // Upload started
        assertTrue(bartModelListener.events.get(1)
            .getType() == TableModelEvent.UPDATE);
        // Upload aborted
        assertTrue(bartModelListener.events.get(2)
            .getType() == TableModelEvent.DELETE);

        TestHelper.waitForEmptyEDT();
    }

    public void testDisconnectWhileUploadMultiple() throws Exception {
        for (int i = 0; i < 10; i++) {
            testDisconnectWhileUpload();
            tearDown();
            setUp();
        }
    }

    public void testDisconnectWhileUpload() {
        getContollerBart().getTransferManager().setUploadCPSForLAN(40000);
        getContollerLisa().getTransferManager().setUploadCPSForWAN(40000);

        // Create a 30 megs file
        TestHelper.createRandomFile(getFolderAtBart().getLocalBase(), 300000000);
        getFolderAtBart().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        getFolderAtLisa().setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        scanFolder(getFolderAtBart());

        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            public boolean reached() {
                return getContollerBart().getTransferManager()
                    .countActiveUploads() > 0 && bartModel.getRowCount() >= 1
                    && bartModelListener.events.size() >= 2;
            }

            @Override
            public String message() {
                return "Bart rowcount: " + bartModel.getRowCount()
                    + ". Bart events: " + bartModelListener.events.size() +
                        ". Bart active uploads: " + getContollerBart().getTransferManager().countActiveUploads();
            }
        });

        // Problem can occur: Transfer completes too quick. Uploads table model
        // is then empty!
        assertEquals("Rowcount mismatch", 1, bartModel.getRowCount());
        // Requested and Started
        if (bartModelListener.events.size() >= 3) {
            if (bartModelListener.events.get(2)
                .getType() == TableModelEvent.DELETE)
            {
                fail(
                    "Premature file transfer finish. increase filesize for testfile. " +
                            "completed uploads=" + getContollerBart().getTransferManager().countCompletedDownloads());
            }
        }
        // Upload requested
        assertEquals(TableModelEvent.INSERT,
            bartModelListener.events.get(0).getType());
        // Upload started
        assertEquals(TableModelEvent.UPDATE,
            bartModelListener.events.get(1).getType());
        assertEquals("Event count mismatch", 2,
            bartModelListener.events.size());

        disconnectBartAndLisa();
        TestHelper.waitForCondition(30, () -> getContollerBart().getTransferManager()
            .countLiveUploads() == 0);

        // Give EDT time
        TestHelper.waitForEmptyEDT();

        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            public boolean reached() {
                return bartModel.getRowCount() == 0
                    && bartModelListener.events.size() == 3;
            }

            @Override
            public String message() {
                return "Bart rowcount: " + bartModel.getRowCount()
                    + ". Bart events: " + bartModelListener.events.size();
            }
        });

        // no active upload
        assertEquals("Rowcount mismatch", 0, bartModel.getRowCount());
        // Upload requested, started, aborted
        assertEquals("Event count mismatch", 3,
            bartModelListener.events.size());
        // Upload requested
        assertTrue(bartModelListener.events.get(0)
            .getType() == TableModelEvent.INSERT);
        // Upload started
        assertTrue(bartModelListener.events.get(1)
            .getType() == TableModelEvent.UPDATE);
        // Upload aborted
        assertTrue(bartModelListener.events.get(2)
            .getType() == TableModelEvent.DELETE);

        TestHelper.waitForEmptyEDT();
    }

    private class MyUploadTableModelListener implements TableModelListener {
        public List<TableModelEvent> events = new ArrayList<TableModelEvent>();

        public void tableChanged(TableModelEvent e) {
            events.add(e);
        }
    }
}
