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
package de.dal33t.powerfolder;


import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.awt.event.ActionEvent;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.security.AdminPermission;
import de.dal33t.powerfolder.ui.action.BaseAction;
import de.dal33t.powerfolder.util.Debug;
import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.WrappedScheduledThreadPoolExecutor;
import de.dal33t.powerfolder.util.test.ConditionWithMessage;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;
import static org.junit.jupiter.api.Assertions.*;

public final class ControllerTest extends ControllerTestCase {
    private volatile boolean run;

    @Test
    public void testActionMemoryLeak() {
        BaseAction action;
        ConfigurationEntry.SECURITY_PERMISSIONS_STRICT.setValue(
            getController(), true);
        for (int i = 0; i < 200; i++) {
            action = new MyAction(getController());
            action.allowWith(AdminPermission.INSTANCE);
        }

        // System.gc();
        // TestHelper.waitMilliSeconds(10000);
        getController().getOSClient().login("xxx", "dd".toCharArray());
        // TestHelper.waitMilliSeconds(60000);
        //
        // ------------------
        // Test with Profiler comes here:
        // No BoundPermission objects should exists here after forcing
        // GC ---------------
    }

    @SuppressWarnings("serial")
    private static final class MyAction extends BaseAction {

        protected MyAction(Controller controller) {
            super("Name", null, controller);
        }

        public void actionPerformed(ActionEvent e) {

        }

    }

    @Test
    public void testRestart() {
        getController().shutdown();
        Debug.dumpThreadStacks();
    }

    @Test
    public void testExitInJUnitModeKeepsTheFirstFailure() {
        assertTrue(Feature.EXIT_ON_SHUTDOWN.isDisabled(), "exit() would end the test JVM");
        Controller controller = Controller.createController();
        controller.exit(0);
        assertNull(controller.getExitCause());

        controller.exit(1);
        controller.exit(2, new IllegalStateException("later"));
        assertEquals("exit(1)", controller.getExitCause().getMessage());
        assertNull(controller.getExitCause().getCause());

        Controller other = Controller.createController();
        IOException cause = new IOException("port in use");
        other.exit(2, cause);
        assertEquals("exit(2): " + cause, other.getExitCause().getMessage());
        assertSame(cause, other.getExitCause().getCause());
    }

    @Test
    public void testDistrubution() {
        assertEquals("PowerFolder.jar", getController().getJARName());
        assertEquals("PowerFolder.l4j.ini", getController().getL4JININame());
    }

    @Test
    public void testThreadPool() throws InterruptedException,
        ExecutionException
    {
        getController().getThreadPool().schedule(new Runnable() {
            public void run() {
                throw new NullPointerException("Intentionally broken code for test throwing exception");
            }
        }, 0, TimeUnit.MILLISECONDS);

        getController().getThreadPool().scheduleWithFixedDelay(new Runnable() {
            public void run() {
                throw new NullPointerException("Intentionally broken code for test throwing exception");
            }
        }, 0, 1, TimeUnit.MILLISECONDS);

        run = false;
        ScheduledFuture<?> f = getController().getThreadPool().schedule(
            new Runnable() {
                public void run() {
                    run = true;
                }
            }, 100, TimeUnit.MILLISECONDS);
        f.get();
        assertTrue( f.isDone(),"Future is not done yet");
        TestHelper.waitForCondition(5, new ConditionWithMessage() {
            @Override
            public boolean reached() {
                return run;
            }
            
            @Override
            public String message() {
                return "Not run yet!";
            }
        });
        assertTrue( run,"Not run yet");
    }

    /**
     * PFS-2232 / PFC-2941
     * 
     * @throws InterruptedException
     * @throws ExecutionException
     */
    @Test
    public void testAvoidPeaks()
        throws InterruptedException, ExecutionException
    {
        ConfigurationEntry.FOLDER_WATCHER_ENABLED.setValue(getController(), false);
        int nFolders = 500;
        final AtomicInteger maxThreads = new AtomicInteger(0);
        getController().scheduleAndRepeat(() -> { 
            int tCount = ((ScheduledThreadPoolExecutor) getController()
                .getThreadPool()).getActiveCount();
            if (tCount > maxThreads.get()) {
                maxThreads.set(tCount);
            }
        }, 1);

        for (int i = 0; i < nFolders; i++) {
            //FolderInfo foInfo = new FolderInfo("Test-Folder-" + i, IdGenerator.makeFolderId());
            FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("Test-Folder" + i);
            joinFolder(foInfo,
                getController().getFolderRepository().getFoldersBasedir()
                    .resolve(foInfo.getName()),
                SyncProfile.AUTOMATIC_SYNCHRONIZATION);
        }
        
        TestHelper.waitMilliSeconds(1000);

        for (Folder folder : getController().getFolderRepository()
            .getFolders(true))
        {
            folder.getStatistic().scheduleCalculate();
        }
        TestHelper.waitMilliSeconds(1000);
        for (Folder folder : getController().getFolderRepository()
            .getFolders(true))
        {
            folder.getStatistic().scheduleCalculate();
        }
        TestHelper.waitMilliSeconds(1000);
        for (Folder folder : getController().getFolderRepository()
            .getFolders(true))
        {
            folder.getStatistic().scheduleCalculate();
        }
        
        TestHelper.waitMilliSeconds(1000);
        assertTrue(
            maxThreads
                .get() < WrappedScheduledThreadPoolExecutor.WARN_NUMBER_WORKERS,"Saw a too big peak in threads in pool: " + maxThreads.get());
    }
    /**
     * PFS-2232 / PFC-2941
     * 
     * @throws InterruptedException
     * @throws ExecutionException
     */
    @Test
    public void testScheduledTasks()
        throws InterruptedException, ExecutionException
    {
        final AtomicBoolean interrupted = new AtomicBoolean();
        // 1) Schedule tasks and wait for execution
        int nTasks = Constants.CONTROLLER_MIN_THREADS_IN_THREADPOOL * 10;
        final AtomicInteger maxThreads = new AtomicInteger(0);
        int waitMS = 1000;
        for (int i = 0; i < nTasks; i++) {
            getController().getThreadPool().scheduleWithFixedDelay(() -> {
                try {
                    int tCount = ((ScheduledThreadPoolExecutor) getController()
                        .getThreadPool()).getActiveCount();
                    if (tCount > maxThreads.get()) {
                        maxThreads.set(tCount);
                    }
                    TestHelper.waitMilliSeconds(waitMS);
                } catch (RuntimeException e) {
                    interrupted.set(true);
                }
            } , 1, 1, TimeUnit.MILLISECONDS);
            TestHelper.waitMilliSeconds(1);
        }
        TestHelper.waitMilliSeconds(5000);
        assertTrue(
            maxThreads.get() < nTasks * 5,"Saw a too big peak in threads in pool: " + maxThreads.get());
    }

    /**
     * PFS-2232 / PFC-2941
     * @throws InterruptedException
     * @throws ExecutionException
     */
    @Test
    public void testManyThreadPoolTasks()
        throws InterruptedException, ExecutionException
    {
        final AtomicBoolean interrupted = new AtomicBoolean();
        // 1) Schedule tasks and wait for execution
        int nTasks = Constants.CONTROLLER_MIN_THREADS_IN_THREADPOOL * 100;
        final AtomicInteger maxThreads = new AtomicInteger(0);
        int waitMS = 1000;
        for (int i = 0; i < nTasks; i++) {
            getController().getThreadPool().schedule(() -> {
                int tCount = ((ScheduledThreadPoolExecutor) getController()
                    .getThreadPool()).getActiveCount();
                if (tCount > maxThreads.get()) {
                    maxThreads.set(tCount);
                }
                try {
                    TestHelper.waitMilliSeconds(waitMS);
                } catch (RuntimeException e) {
                    e.printStackTrace();
                    interrupted.set(true);
                }
            } , 1, TimeUnit.MILLISECONDS);
            TestHelper.waitMilliSeconds(1);
        }
        TestHelper.waitMilliSeconds(500);
        assertTrue(
            maxThreads.get() < nTasks * 2,"Saw a too big peak in threads in pool: " + maxThreads.get());
        
        // 2) Terminate
        getController().getThreadPool().shutdown();
        getController().getThreadPool().awaitTermination(waitMS * 2,
            TimeUnit.MILLISECONDS);
        List<Runnable> remainingTasks = getController().getThreadPool()
            .shutdownNow();
        TestHelper.waitMilliSeconds(1000);

        // 3) Check empty threadpool
        // Two tasks may remain:
        // LimitedConnectivityChecker
        // Controller#performHousekeeping
        assertTrue(
            remainingTasks.size() <= 5,
            "Too many tasks remaining. Got " + remainingTasks.size()
                + " tasks remaining: " + remainingTasks);
        assertFalse( interrupted.get(),
            "Tasks were not completed, but cancelled. Threadpool was likely exhausted");
    }
}
