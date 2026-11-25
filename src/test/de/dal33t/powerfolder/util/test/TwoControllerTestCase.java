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
package de.dal33t.powerfolder.util.test;


import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.PowerFolder;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderSettings;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.net.ConnectionException;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.util.Format;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.logging.Loggable;
import de.dal33t.powerfolder.util.logging.LoggingManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Date;
import java.util.logging.Level;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;

/**
 * Provides basic testcase-setup with two controllers. Bart and Lisa
 * <p>
 * After <code>#setUp()</code> is invoked it is ensured, that both controllers
 * are running. There are several utility methods to bring the test into a usual
 * state. To connect both controllers just call
 * <code>{@link #connectBartAndLisa()}</code> in <code>{@link #setUp()}</code>.
 * After both controllers are connected, Lisa runs in normal node, Bart as
 * supernode.
 * <p>
 * It is possible to access both controllers and do manipulating/testing stuff
 * on them.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.2 $
 */
public abstract class TwoControllerTestCase {
    // For the optional test folder.
    public static final Path TESTFOLDER_BASEDIR_BART = TestHelper.getTestDir()
            .resolve("ControllerBart/PowerFolders/bart/testFolder").toAbsolutePath();
    public static final Path TESTFOLDER_BASEDIR_LISA = TestHelper.getTestDir()
            .resolve("ControllerLisa/PowerFolders/lisa/testFolder").toAbsolutePath();

    protected Controller controllerBart;
    protected Controller controllerLisa;

    // The optional test folder
    private FolderInfo testFolder;

    protected Account lisasAccount;

    @BeforeEach
    protected void setUp() throws Exception {
        SyncProfile.META_FOLDER_SYNC = SyncProfile.BACKUP_TARGET_NO_CHANGE_DETECT;
        System.setProperty("user.home", Paths.get("build/test/home")
            .toAbsolutePath().toString());
        Loggable.setLogNickPrefix(true);
        LoggingManager.setConsoleLogging(Level.WARNING);

        if ((getContollerBart() != null && getContollerBart().isStarted())
            || (getContollerLisa() != null && getContollerLisa().isStarted()))
        {
            // Ensure shutdown of controller. Maybe tearDown was not called
            // because of previous failing test.
            stopControllers();
        }
        // Also for cleaning up failed tests, where tearDown has not been run.
        TestHelper.shutdownStartedController();

        // Default exception logger
        Thread
            .setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler()
            {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    System.err.println("Exception in " + t + ": "
                        + e.toString());
                    e.printStackTrace();
                }
            });

        Feature.setupForTests();

        // Cleanup
        TestHelper.cleanTestDir();
        PathUtils.recursiveDelete(Controller.getMiscFilesLocation().resolve(
            "build"));
        cleanPreferences(Preferences.userNodeForPackage(PowerFolder.class)
            .node("build/test/ControllerBart/PowerFolder"));
        cleanPreferences(Preferences.userNodeForPackage(PowerFolder.class)
            .node("build/test/ControllerLisa/PowerFolder"));

        Files.createDirectories(Paths.get("build/test/ControllerBart"));
        Files.createDirectories(Paths.get("build/test/ControllerLisa"));

        // Copy fresh configs (with free ephemeral ports, see copyConfigWithFreePort)
        TestHelper.copyConfigWithFreePort(
            Paths.get("src/test-resources/ControllerBart.config"),
            Paths.get("build/test/ControllerBart/PowerFolder.config"));
        TestHelper.copyConfigWithFreePort(
            Paths.get("src/test-resources/ControllerLisa.config"),
            Paths.get("build/test/ControllerLisa/PowerFolder.config"));

        // Start controllers
        //System.out.println("-------------- Starting Controllers ----------------");
        startControllerBart();
        startControllerLisa();

        ConfigurationEntry.SERVER_FEDERATION_ENABLED.setValue(getContollerBart(), false);
        ConfigurationEntry.SERVER_FEDERATION_ENABLED.setValue(getContollerLisa(), false);

        TestHelper.waitMilliSeconds(250);

        //System.out.println("-------------- Controllers started -----------------");
        LoggingManager.setConsoleLogging(Level.WARNING);
    }

    @AfterEach
    protected void tearDown() throws Exception {
        LoggingManager.setConsoleLogging(Level.OFF);
        //System.out.println("-------------- tearDown -----------------");
        stopControllers();
    }

    // For subtest ************************************************************

    protected Controller getContollerBart() {
        return controllerBart;
    }

    protected Controller getContollerLisa() {
        return controllerLisa;
    }

    // Helpers ****************************************************************

    /**
     * Allows overriding controller creation
     */
    protected Controller createControllerLisa() {
        return Controller.createController();
    }

    /**
     * Allows overriding controller creation
     */
    protected Controller createControllerBart() {
        return Controller.createController();
    }

    protected void startControllerBart() {
        controllerBart = createControllerBart();
        controllerBart.startConfig("build/test/ControllerBart/PowerFolder");
        TestHelper.addStartedController(controllerBart);
        waitForStart(controllerBart);
        assertNotNull(controllerBart.getConnectionListener());
    }

    protected void startControllerLisa() {
        controllerLisa = createControllerLisa();
        controllerLisa.startConfig("build/test/ControllerLisa/PowerFolder");
        TestHelper.addStartedController(controllerLisa);
        waitForStart(controllerLisa);
        assertNotNull(
            controllerLisa.getConnectionListener(),"Connection listener of lisa is null");
    }

    /**
     * Makes lisa and bart friends. Sweet! ;)
     */
    protected void makeFriends() {
        Member lisaAtBart = controllerBart.getNodeManager().getNode(
            controllerLisa.getMySelf().getId());
        if (lisaAtBart == null) {
            lisaAtBart = controllerBart.getNodeManager().addNode(
                controllerLisa.getMySelf().getInfo());
        }
        lisaAtBart.setFriend(true, null);

        Member bartAtLisa = controllerLisa.getNodeManager().getNode(
            controllerBart.getMySelf().getId());
        if (bartAtLisa == null) {
            bartAtLisa = controllerBart.getNodeManager().addNode(
                controllerBart.getMySelf().getInfo());
        }
        bartAtLisa.setFriend(true, null);
    }

    /**
     * @see #joinTestFolder(SyncProfile)
     * @return the test folder @ bart. or null if not setup.
     */
    protected Folder getFolderAtBart() {
        return testFolder.getFolder(getContollerBart());
    }

    /**
     * @see #joinTestFolder(SyncProfile)
     * @return the test folder @ lisa. or null if not setup.
     */
    protected Folder getFolderAtLisa() {
        return testFolder.getFolder(getContollerLisa());
    }

    /**
     * Joins both controllers into a testfolder. get these testfolders with
     * <code>getTestFolderBart()</code> and <code>getTestFolderLisa()</code>
     *
     * @see #getFolderAtBart()
     * @see #getFolderAtLisa()
     */
    protected void joinTestFolder(SyncProfile syncprofile) {
        testFolder = FolderInfoFactory.newTopFolderForTest("testFolder");
        joinFolder(testFolder, TESTFOLDER_BASEDIR_BART,
            TESTFOLDER_BASEDIR_LISA, syncprofile);
        getFolderAtBart().getFolderWatcher().setIngoreAll(true);
        getFolderAtLisa().getFolderWatcher().setIngoreAll(true);
    }

    /**
     * Deletes the test folder (physically) on lisa an bart
     */
    protected void deleteTestFolderContents() {
        try {
            PathUtils.recursiveDelete(TESTFOLDER_BASEDIR_BART);
            PathUtils.recursiveDelete(TESTFOLDER_BASEDIR_LISA);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Waits for the controller to startup
     *
     * @param controller
     */
    protected static void waitForStart(final Controller controller) {
        TestHelper.waitForCondition(30, new Condition() {
            @Override
            public boolean reached() {
                return controller.isStarted();
            }
        });
    }

    public void waitForDownloadsCompleted(final int bartsCompletedDownloads, final int lisaCompletedDownloads) {
        TestHelper.waitForCondition(30, new ConditionWithMessage() {
            public boolean reached() {
                return getContollerBart().getTransferManager().countCompletedDownloads() == bartsCompletedDownloads &&
                        getContollerLisa().getTransferManager().countCompletedDownloads() == lisaCompletedDownloads;
            }

            public String message() {
                return "bart expected completed downloads=" + bartsCompletedDownloads + " but got="
                        + getContollerBart().getTransferManager().getCompletedDownloadsCollection()
                        + ", Active downloads="
                        + getContollerBart().getTransferManager().getActiveDownloads()+
                        "; lisas expected completed downloads=" + lisaCompletedDownloads + " but got="
                        + getContollerLisa().getTransferManager().getCompletedDownloadsCollection()
                        + ", Active downloads="
                        + getContollerLisa().getTransferManager().getActiveDownloads();
            }
        });
    }

    /**
     * Try to connect controllers.
     *
     * @return true if the lisa and bart are connected.
     */
    protected boolean tryToConnectBartAndLisa() {
        return connect(controllerLisa, controllerBart);
    }

    /**
     * Connects both controllers.
     */
    protected void connectBartAndLisa() {
        connectBartAndLisa(false);
    }

    /**
     * Connects both controllers and optionally logs in lisa at bart.
     */
    protected void connectBartAndLisa(boolean loginLisa) {
        boolean reqLogin = Feature.P2P_REQUIRES_LOGIN_AT_SERVER.isEnabled();
        if (loginLisa) {
            Feature.P2P_REQUIRES_LOGIN_AT_SERVER.disable();
        }
        if (!connect(controllerLisa, controllerBart)) {
            fail("Unable to connect Bart and Lisa");
        }

        assertTrue( controllerLisa
            .getNodeManager().getConnectedNodes().iterator().next().isOnLAN(),"Bart is not detected as local @ lisa");
        assertTrue( controllerBart
            .getNodeManager().getConnectedNodes().iterator().next().isOnLAN(),"Lisa is not detected as local @ bart");

        if (loginLisa) {
            Member bartAtLisa = controllerBart.getMySelf().getInfo()
                .getNode(controllerLisa, true);
            ServerClient client = getContollerLisa().getOSClient();
            if (!client.getServer().equals(bartAtLisa)) {
                client.setServer(bartAtLisa, true);
            }

            if (lisasAccount == null) {
                // The node connection is complete here, but bart's server-side account service can
                // still be initialising, so the register RPC sometimes returns null - the cause of
                // the sporadic "Unable to register lisa's user account at bart" in setUp. Retry
                // briefly. register must not be called blindly in a loop: it returns null for an
                // existing login, so if a timed-out attempt already created the account, recover it
                // via login instead of registering a second time.
                for (int attempt = 1; lisasAccount == null && attempt <= 50; attempt++) {
                    if (client.isConnected()) {
                        Account registered = client.getAccountService().register("lisa", "password", false, null, false);
                        if (registered != null && registered.isValid()) {
                            lisasAccount = registered;
                            break;
                        }
                        Account loggedIn = client.login("lisa", "password".toCharArray());
                        if (loggedIn != null && loggedIn.isValid()) {
                            lisasAccount = loggedIn;
                            break;
                        }
                    }
                    TestHelper.waitMilliSeconds(200);
                }
                if (lisasAccount == null || !lisasAccount.isValid()) {
                    fail("Unable to register lisa's user account at bart");
                }
                lisasAccount.setActivationDate(new Date());
            }
            if (!client.getAccount().equals(lisasAccount)) {
                client.login("lisa", "password".toCharArray());
            }
        }

        if (loginLisa) {
            if (reqLogin) {
                Feature.P2P_REQUIRES_LOGIN_AT_SERVER.enable();
            } else {
                Feature.P2P_REQUIRES_LOGIN_AT_SERVER.disable();
            }
        }

        // Bart should NOT be supernode. Not necessary on LAN
        // assertTrue(controllerBart.getMySelf().isSupernode());
    }

    /**
     * Disconnectes Lisa and Bart.
     */
    protected void disconnectBartAndLisa() {
        final Member lisaAtBart = getContollerBart().getNodeManager().getNode(
            getContollerLisa().getMySelf().getId());
        lisaAtBart.shutdown();
        final Member bartAtLisa = getContollerLisa().getNodeManager().getNode(
            getContollerBart().getMySelf().getId());
        bartAtLisa.shutdown();
        TestHelper.waitForCondition(10, new Condition() {
            @Override
            public boolean reached() {
                return !bartAtLisa.isConnected() && !lisaAtBart.isConnected();
            }
        });
        //System.out.println("Both Controllers disconnected");
    }

    private void stopControllers() throws InterruptedException {
        if (controllerBart.isStarted()) {
            controllerBart.shutdown();
            TestHelper.removeStartedController(controllerBart);
        }
        if (controllerLisa.isStarted()) {
            controllerLisa.shutdown();
            TestHelper.removeStartedController(controllerLisa);
        }

        int i = 0;
        while (controllerBart.isShuttingDown()) {
            i++;
            if (i > 1000) {
                System.out.println("Shutdown of Bart failed");
                break;
            }
            Thread.sleep(100);
        }
        i = 0;
        while (controllerLisa.isShuttingDown()) {
            i++;
            if (i > 1000) {
                System.out.println("Shutdown of Lisa failed");
                break;
            }
            Thread.sleep(100);
        }
        assertFalse(controllerBart.isStarted());
        assertFalse(controllerLisa.isStarted());
    }

    /**
     * Connects and waits for connection of both controllers
     *
     * @param cont1
     * @param cont2
     * @throws InterruptedException
     * @throws ConnectionException
     */
    public static boolean connect(final Controller cont1,
        final Controller cont2)
    {
        Reject.ifTrue(!cont1.isStarted(), "Controller1 not started yet: " + cont1);
        Reject.ifTrue(!cont2.isStarted(), "Controller2 not started yet: " + cont2);

        // Connect
        //System.out.print("Connecting " + cont1.getMySelf().getNick() + " and " + cont2.getMySelf().getNick());

        // PFS-5561: on loaded CI runners a single connect attempt with a 10s handshake wait was
        // flaky (intermittent "Unable to connect Bart and Lisa"). Retry the connect a few times
        // and wait longer for the handshake. A healthy run still returns within ~1s on the first
        // attempt, because waitForCondition returns as soon as both nodes are completely connected.
        Condition connectedCondition = new Condition() {
            @Override
            public boolean reached() {
                Member member2atCon1 = cont1.getNodeManager().getNode(
                    cont2.getMySelf().getId());
                Member member1atCon2 = cont2.getNodeManager().getNode(
                    cont1.getMySelf().getId());
                boolean connected = member2atCon1 != null
                    && member1atCon2 != null
                    && member2atCon1.isCompletelyConnected()
                    && member1atCon2.isCompletelyConnected();
                boolean nodeManagersOK = cont1.getNodeManager()
                    .getConnectedNodes().contains(member2atCon1)
                    && cont2.getNodeManager().getConnectedNodes()
                        .contains(member1atCon2);
                return connected && nodeManagersOK;
            }
        };
        Exception e = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                cont1.connect(cont2.getConnectionListener().getAddress());
            } catch (Exception ex) {
                e = ex;
            }
            try {
                TestHelper.waitForCondition(30, connectedCondition);
                return true;
            } catch (RuntimeException re) {
                // Handshake not completed within the wait; retry unless this was the last attempt.
            }
        }
        System.err.println("Connecting " + cont1.getMySelf().getNick() + " and "
            + cont2.getMySelf().getNick() + " ... FAILED after 3 attempts: " + e);
        return false;
    }

    /**
     * Let both controller join the specified folder.
     * <p>
     * After the method is invoked, it is ensured that folders on both
     * controllers have two members. Otherwise the test will fail.
     * <p>
     * Sets the transfer mode to {@link SyncProfile#HOST_FILES}
     *
     * @param foInfo
     *            the folder to join
     * @param bartFolderDir
     *            the local base dir for folder at bart
     * @param lisaFolderDir
     *            the local base dir for folder at lisa
     */
    protected void joinFolder(FolderInfo foInfo, Path bartFolderDir,
        Path lisaFolderDir)
    {
        joinFolder(foInfo, bartFolderDir, lisaFolderDir, SyncProfile.HOST_FILES);
    }

    /**
     * Let both controller join the specified folder.
     * <p>
     * After the method is invoked, it is ensured that folders on both
     * controllers have two members. Otherwise the test will fail.
     *
     * @param baseDir1
     *            the local base dir for the first controller
     * @param baseDir2
     *            the local base dir for the second controller
     * @param profile
     *            the profile to use
     */
    protected void joinTestFolder(Path baseDir1, Path baseDir2,
        SyncProfile profile)
    {
        testFolder = FolderInfoFactory.newTopFolderForTest("testFolder");
        joinFolder(testFolder, baseDir1, baseDir2, profile);
    }

    /**
     * Let the controller join the specified folder.
     * <p>
     * After the method is invoked, it is ensured that the controller joined the
     * folder.
     *
     * @param foInfo  the folder to join
     * @param baseDir the local base dir for the controller
     * @param profile the profile to use
     */
    protected static Folder joinFolder(FolderInfo foInfo, Path baseDir,
                                       Controller controller, SyncProfile profile) {
        FolderSettings folderSettings = new FolderSettings(baseDir, profile, 5);
        return controller.getFolderRepository().createFolder(foInfo,
                folderSettings);
    }

    /**
     * INT-1827: A server never hands out a folder it already hosts. When Lisa is logged in at Bart, she claims the
     * folder before Bart hosts it - as a desktop client does before the server hosts its new folder.
     */
    private void claimFolderAtBart(FolderInfo foInfo) {
        ServerClient client = getContollerLisa().getOSClient();
        if (!client.isLoggedIn() || client.getServer().isMySelf()
            || getContollerBart().getFolderRepository().hasJoinedFolder(foInfo)) {
            return;
        }
        Member bartAtLisa = getContollerBart().getMySelf().getInfo().getNode(getContollerLisa(), false);
        if (client.getServer().equals(bartAtLisa)) {
            client.getSecurityService().obtainFolderPermission(foInfo);
        }
    }

    /**
     * Let both controller join the specified folder.
     * <p>
     * After the method is invoked, it is ensured that folders on both
     * controllers have two members. Otherwise the test will fail.
     *
     * @param foInfo
     *            the folder to join
     * @param baseDir1
     *            the local base dir for the first controller
     * @param baseDir2
     *            the local base dir for the second controller
     * @param profile
     *            the profile to use
     */
    protected void joinFolder(FolderInfo foInfo, Path baseDir1, Path baseDir2,
        SyncProfile profile)
    {
        final Folder folder1;
        final Folder meta1;
        final Folder folder2;
        final Folder meta2;
        claimFolderAtBart(foInfo);
        FolderSettings folderSettings1 = new FolderSettings(baseDir1, profile,
            5);
        folder1 = getContollerBart().getFolderRepository().createFolder(foInfo,
            folderSettings1);
        meta1 = getContollerBart().getFolderRepository()
            .getMetaFolder(folder1.getInfo());

        FolderSettings folderSettings2 = new FolderSettings(baseDir2, profile,
            5);
        folder2 = getContollerLisa().getFolderRepository().createFolder(foInfo,
            folderSettings2);
        if (folder1.isDeviceDisconnected() || folder2.isDeviceDisconnected()) {
            fail("Unable to join both controller to " + foInfo);
        }

        meta2 = getContollerLisa().getFolderRepository()
            .getMetaFolder(folder2.getInfo());

        try {
            // Give them time to join
            TestHelper.waitForCondition(120, new Condition() {
                @Override
                public boolean reached() {
                    return folder1.getMembersCount() >= 2
                        && folder2.getMembersCount() >= 2
                        && (meta1 == null || meta1.getMembersCount() >= 2)
                        && (meta2 == null || meta2.getMembersCount() >= 2);
                }
            });
        } catch (Exception e) {
            throw new IllegalStateException("Bart: "
                + folder1.getMembersCount() + ", Lisa: "
                + folder2.getMembersCount() + ". Folder: " + foInfo + " id: "
                + foInfo.id);
        }
    }

    /**
     * Scans a folder and waits for the scan to complete.
     */
    protected synchronized void scanFolder(Folder folder) {
        TestHelper.scanFolder(folder);
    }

    /**
     * Tests if the diskfile matches the fileinfo. Checks name, lenght/size,
     * modification date and the deletion status.
     *
     * @param diskFile
     *            the diskfile to compare
     * @param fInfo
     *            the fileinfo
     * @param controller
     *            the controller to use.
     */
    protected void assertFileMatch(Path diskFile, FileInfo fInfo,
        Controller controller) throws IOException
    {
        boolean nameMatch = diskFile.toString().endsWith(
            fInfo.getFilenameOnly());
        boolean sizeMatch = false;
        long size = 0L;
        try {
            size = Files.size(diskFile);
        } catch (IOException ioe) {
            // Ignore
        } finally {
            sizeMatch = fInfo.isDeleted() || size == fInfo.getSize();
        }
        boolean fileObjectEquals = diskFile.equals(fInfo.getDiskFile(controller
            .getFolderRepository()));
        boolean deleteStatusMatch = Files.exists(diskFile) == !fInfo
            .isDeleted();
        boolean lastModifiedMatch = false;
        long lastModified = 0L;
        try {
            lastModified = Files.getLastModifiedTime(diskFile).toMillis();
        } catch (IOException ioe) {
            // Ignore
        } finally {
            lastModifiedMatch = lastModified == fInfo.getModifiedDate()
                .getTime();
        }

        // Skip last modification test when diskfile is deleted.
        boolean matches = !Files.isDirectory(diskFile) && nameMatch
            && sizeMatch && (Files.notExists(diskFile) || lastModifiedMatch)
            && deleteStatusMatch && fileObjectEquals;

        assertTrue( matches,
            "FileInfo does not match physical file. \nFileInfo:\n "
                + fInfo.toDetailString() + "\nFile:\n "
                + diskFile.getFileName().toString() + ", size: "
                + Format.formatBytes(size) + ", lastModified: "
                + new Date(lastModified) + " (" + lastModified + ")"
                + "\n\nWhat matches?:\nName: " + nameMatch + "\nSize: "
                + sizeMatch + "\nlastModifiedMatch: " + lastModifiedMatch
                + "\ndeleteStatus: " + deleteStatusMatch
                + "\nFileObjectEquals: " + fileObjectEquals);
    }

    private void cleanPreferences(Preferences p) {
        try {
            String[] childs = p.childrenNames();
            for (String child : childs) {
                cleanPreferences(p.node(child));
            }
            String[] keys = p.keys();
            for (String key : keys) {
                p.remove(key);
            }
        } catch (BackingStoreException e) {
            throw new RuntimeException(
                "Unable to cleanup the preferencs: " + e, e);
        }

    }
}
