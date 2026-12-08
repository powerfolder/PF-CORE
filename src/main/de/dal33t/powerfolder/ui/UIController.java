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
package de.dal33t.powerfolder.ui;

import com.jgoodies.forms.builder.PanelBuilder;
import com.jgoodies.forms.layout.CellConstraints;
import com.jgoodies.forms.layout.FormLayout;
import de.dal33t.powerfolder.*;
import de.dal33t.powerfolder.clientserver.AgreeToSListener;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.ScanResult;
import de.dal33t.powerfolder.event.*;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.message.Invitation;
import de.dal33t.powerfolder.security.ChangePreferencesPermission;
import de.dal33t.powerfolder.skin.Skin;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.dialog.PauseDialog;
import de.dal33t.powerfolder.ui.dialog.SingleFileTransferDialog;
import de.dal33t.powerfolder.ui.e2ee.CryptomatorSupport;
import de.dal33t.powerfolder.ui.information.InformationFrame;
import de.dal33t.powerfolder.ui.model.ApplicationModel;
import de.dal33t.powerfolder.ui.model.BoundPermission;
import de.dal33t.powerfolder.ui.model.TransferManagerModel;
import de.dal33t.powerfolder.ui.notices.*;
import de.dal33t.powerfolder.ui.notification.PreviewNotificationHandler;
import de.dal33t.powerfolder.ui.preferences.PreferencesDialog;
import de.dal33t.powerfolder.ui.util.ActionIcons;
import de.dal33t.powerfolder.ui.util.DelayedUpdater;
import de.dal33t.powerfolder.ui.util.Icons;
import de.dal33t.powerfolder.ui.util.NeverAskAgainResponse;
import de.dal33t.powerfolder.ui.util.UIUtil;
import de.dal33t.powerfolder.ui.util.update.UIUpdateHandler;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.BrowserLauncher.URLProducer;
import de.dal33t.powerfolder.ui.tray.SniTray;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.os.SystemUtil;
import de.dal33t.powerfolder.util.update.Updater;
import de.dal33t.powerfolder.util.update.UpdaterHandler;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The ui controller.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.86 $
 */
public class UIController extends PFComponent {

    public static final int MAIN_FRAME_ID = 0;
    public static final int INFO_FRAME_ID = 1;
    public static final int WIZARD_DIALOG_ID = 3;

    public static final int MAX_RECENTLY_CHANGED_FILES = 20;

    private static final String COMMAND_OPEN_UI = "open-ui";
    private static final String COMMAND_HIDE_UI = "hide-ui";
    private static final String COMMAND_SYNC_ALL = "sync-all";
    private static final String COMMAND_EXIT = "exit";
    private static final String COMMAND_SYNC_SHUTDOWN = "sync-shutdown";
    private static final String COMMAND_SYNC_EXIT = "sync-exit";
    private static final String COMMAND_WEB = "web";
    private static final String COMMAND_PAUSE = "pause";
    private static final String COMMAND_RESUME = "resume";
    private static final String COMMAND_PREFERENCES = "preferences";
    private static final String COMMAND_BROWSE = "browse";
    private static final String COMMAND_RECENTLY_CHANGED = "recently-changed-";

    private boolean started;
    private SplashScreen splash;
    private TrayIconManager trayIconManager;
    /** PFC-3096: StatusNotifierItem (D-Bus) tray backend, used on Linux
     * GNOME/KDE where the AWT SystemTray is unavailable. Null on other paths. */
    private SniTray sniTray;
    /** PFC-3096: menu-entry id of the SNI "Show/Hide" toggle. */
    private int sniShowHideId = -1;
    /** PFC-3096: menu-entry id of the SNI "Pause/Resume" entry. */
    private int sniPauseResumeId = -1;
    private MainFrame mainFrame;
    private final InformationFrame informationFrame;
    private WeakReference<JDialog> wizardDialogReference;

    // List of pending jobs, execute when ui is opened
    private final List<Runnable> pendingJobs;
    private JMenu sysTrayFoldersMenu;
    private JMenuItem pauseResumeMenu;
    private JMenu recentlyChangedMenu;
    @SuppressWarnings("unused")
    private BoundPermission changePrefsPermission;

    // The root of all models
    private ApplicationModel applicationModel;

    private AgreeToSListener agreeToSListener;

    private boolean seenOome;

    private TransferManagerModel transferManagerModel;
    private FolderListener folderListener;

    private final AtomicInteger activeFrame;
    private final AtomicBoolean synchronizing = new AtomicBoolean();
    private final DelayedUpdater statusUpdater;

    private final Map<Long, FileInfo> recentlyChangedFiles = new HashMap<Long, FileInfo>(
        MAX_RECENTLY_CHANGED_FILES);
    private final JMenuItem[] recentMenuItems = new JMenuItem[MAX_RECENTLY_CHANGED_FILES];
    private final PreferencesDialog preferencesDialog;
    /**
     * The UI distribution running.
     */
    private Skin[] skins;

    private Skin activeSkin;

    private final DelayedUpdater recentlyChangedUpdater = new DelayedUpdater(
        getController(), 5000L);

    /**
     * Initializes a new UI controller. open UI with #start
     *
     * @param controller
     */
    public UIController(Controller controller) {
        super(controller);

        activeFrame = new AtomicInteger();
        statusUpdater = new DelayedUpdater(getController(), 1000L);

        preferencesDialog = new PreferencesDialog(controller);

        configureOomeHandler();

        // Initialize look and feel / icon set
        initSkin();

        if (OSUtil.isMacOS()) {
            UIUtil.setMacDockImage(Icons.getImageById(Icons.LOGO128X128));
        }

        if (OSUtil.isLinux()) {
            // PFC-3096: brand the X11 WM_CLASS (before the splash) so GNOME/KDE
            // show our icon and name instead of "de.dal33t.Start". Use the
            // branded binary name the launcher passes in awt.appName.
            String appName = System.getProperty("awt.appName");
            UIUtil.setLinuxAppClassName(
                appName != null && !appName.trim().isEmpty()
                    ? appName
                    : "PowerFolder");
        }

        pendingJobs = Collections.synchronizedList(new LinkedList<Runnable>());

        if (!controller.isStartMinimized()) {
            // Show splash if not starting minimized
            try {
                EventQueue.invokeAndWait(new Runnable() {
                    @Override
                    public void run() {
                        logFiner("Opening splash screen");
                        splash = new SplashScreen(getController(), 260 * 1000);
                    }
                });
            } catch (InterruptedException e) {
                logSevere("InterruptedException", e);
            } catch (InvocationTargetException e) {
                logSevere("InvocationTargetException", e);
            }
        }

        informationFrame = new InformationFrame(getController());
        started = false;
    }

    /**
     * Configure a handler for OutOfMemoryErrors. Note that the Logger must be
     * configured to process Severe messages.
     */
    private void configureOomeHandler() {
        Handler oomeHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                Throwable throwable = record.getThrown();
                if (throwable instanceof OutOfMemoryError) {
                    OutOfMemoryError oome = (OutOfMemoryError) throwable;
                    showOutOfMemoryError(oome);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() throws SecurityException {
            }
        };
        Logger logger = Logger.getLogger("");
        logger.addHandler(oomeHandler);
    }

    public AgreeToSListener getAgreeToSListener() {
        return agreeToSListener;
    }

    /**
     * Starts the UI
     */
    public void start() {
        if (getController().isVerbose()) {
            // EventDispatchThreadHangMonitor.initMonitoring();
            // RepaintManager
            // .setCurrentManager(new CheckThreadViolationRepaintManager());
        }

        // PFC-2423
        if (PreferencesEntry.EXPERT_MODE.getValueBoolean(getController()))
        {
            // Show it in Expert and Advanced mode
            ConfigurationEntry.FILES_ENABLED.setValue(getController(), true);
            ConfigurationEntry.SETTINGS_ENABLED.setValue(getController(), true);
            ConfigurationEntry.MEMBERS_ENABLED.setValue(getController(), true);
            // ConfigurationEntry.PROBLEMS_ENABLED.setValue(getController(),
            // false);
        } else {
            // Configure view for beginner mode:
            ConfigurationEntry.FILES_ENABLED.setValue(getController(), false);
            ConfigurationEntry.SETTINGS_ENABLED
            .setValue(getController(), false);
            ConfigurationEntry.MEMBERS_ENABLED.setValue(getController(), false);
            // ConfigurationEntry.PROBLEMS_ENABLED.setValue(getController(),
            // false);
        }

        // The central application model
        applicationModel = new ApplicationModel(getController());
        applicationModel.initialize();

        // create the Frame
        mainFrame = new MainFrame(getController());

        // create the models
        folderListener = new MyFolderListener();
        for (Folder folder : getController().getFolderRepository().getFolders())
        {
            folder.addFolderListener(folderListener);
        }
        getController().getFolderRepository().addFolderRepositoryListener(
            new MyFolderRepositoryListener());
        getController().getTransferManager().addListener(
            new MyTransferManagerListener());

        transferManagerModel = new TransferManagerModel(getController()
            .getTransferManager());
        transferManagerModel.initialize();

        if (OSUtil.isLinux()) {
            // PFC-2331
            TrayIconManager.whitelistSystray(getController());
        }

        // PFC-3096: On Linux prefer the StatusNotifierItem (D-Bus) tray when a
        // watcher is present (KDE, or GNOME with the AppIndicator extension) - the
        // AWT SystemTray is unsupported there. Falls back to the AWT tray
        // (Windows, macOS, KDE-on-X11) and finally to exit-on-close.
        boolean useSni = OSUtil.isLinux() && SniTray.isAvailable();
        if (useSni) {
            OSUtil.setSNITrayAvailable(true);
        }

        if (useSni) {
            initializeSniTray();
        } else if (OSUtil.isSystraySupported()) {
            initializeSystray();
        } else {
            logWarning("System tray not supported on this platform/desktop");
            mainFrame.getUIComponent().setDefaultCloseOperation(
                JFrame.EXIT_ON_CLOSE);
        }

        if (getController().isStartMinimized()) {
            logInfo("Starting minimized");
        }

        // Show main window
        try {
            EventQueue.invokeAndWait(new Runnable() {
                @Override
                public void run() {
                    boolean isLinux = OSUtil.isLinux();
                    boolean isStartMinimized = getController()
                        .isStartMinimized();

                    // PFC-3643: bring the main window up on start unless the user
                    // explicitly chose "start minimized". Previously non-expert
                    // mode also kept the window hidden behind the tray icon, so the
                    // client never came up on a normal start.
                    // PFC-2806 never minimize on Linux. Without a tray the window is the only way back in.
                    mainFrame.getUIComponent().setVisible(isLinux || !OSUtil.isSystraySupported() || !isStartMinimized);
                    if (!isStartMinimized) {
                        mainFrame.toFront();
                    }
                }
            });
        } catch (InterruptedException e) {
            logSevere("InterruptedException", e);
        } catch (InvocationTargetException e) {
            logSevere("InvocationTargetException", e);
        }

        started = true;

        // Process all pending runners
        synchronized (pendingJobs) {
            if (!pendingJobs.isEmpty()) {
                logFiner("Executing " + pendingJobs.size() + " pending ui jobs");
                for (Runnable runner : pendingJobs) {
                    SwingUtilities.invokeLater(runner);
                }
            }
        }

        agreeToSListener = new AgreeToSListener(getController());
        getController().getOSClient().addListener(agreeToSListener);

        UpdaterHandler updateHandler = new UIUpdateHandler(getController());
        Updater.installPeriodicalUpdateCheck(getController(), updateHandler);

        getController().addInvitationHandler(new MyInvitationHandler());
        getController().getFolderRepository().addFolderAutoCreateListener(
            new MyFolderAutoCreateListener());
    }

    public void askToPauseResume() {
        if (!agreeToSListener.hasAgreedOnToS()) {
            logInfo("Not agreed to latest version of Terms of Service.");
            DialogFactory.genericDialog(getController(),
                    Translation.get("dialog.tos.title"),
                    Translation.get("dialog.tos.text"),
                    new String[]{"OK"}, 0, GenericDialogType.INFO);

            getController().getIOProvider().startIO(() -> {
                try {
                    BrowserLauncher.openURL(getController().getOSClient().getLoginURLWithCredentials());
                } catch (IOException ioe) {
                    logWarning("Could not open browser to view ToS. " + ioe);
                }
            });
            return;
        }
        final boolean silent = getController().isPaused();
        if (silent) {
            // Resuming - nothing to ask.
            getController().schedule(() -> {
                getController().setPaused(!silent);
            } , 0);
        } else {
            if (PreferencesEntry.SHOW_ASK_FOR_PAUSE
                .getValueBoolean(getController()))
            {
                PauseDialog pd = new PauseDialog(getController());
                pd.open();
            } else {
                getController().schedule(() -> {
                    getController().setPaused(!silent);
                } , 0);
            }
        }

    }

    /**
     * PFC-3096: Build and register the StatusNotifierItem (D-Bus) tray used on
     * Linux GNOME/KDE where the AWT {@link java.awt.SystemTray} is unavailable.
     * The menu mirrors the AWT tray menu but invokes the operations directly, so
     * the AWT path ({@link #initializeSystray()}) is left completely untouched.
     * On any failure it falls back to exit-on-close.
     */
    private void initializeSniTray() {
        String appId = System.getProperty("awt.appName");
        if (appId == null || appId.trim().isEmpty()) {
            appId = "powerfolder";
        }
        String title = Translation.get("general.application.name");
        if (title == null || title.trim().isEmpty() || title.startsWith("- ")) {
            title = "PowerFolder";
        }
        // Icon is resolved by freedesktop theme name; the client installs
        // /usr/share/icons/hicolor/128x128/apps/<appId>.png (see PFC-3096
        // packaging changes), so the app-id doubles as the icon name.
        sniTray = new SniTray(appId, appId, title);

        // Left-click brings the main window to front.
        sniTray.setActivateAction(() -> mainFrame.toFront());

        // Show / Hide toggle.
        sniShowHideId = sniTray.addItem(Translation.get("systray.show"),
            () -> {
                if (mainFrame.getUIComponent().isVisible()) {
                    mainFrame.getUIComponent().setVisible(false);
                } else {
                    mainFrame.toFront();
                }
            });

        // Web interface.
        if (ConfigurationEntry.WEB_LOGIN_ALLOWED
            .getValueBoolean(getController()))
        {
            sniTray.addItem(
                Translation.get("action_open_web_interface.name"),
                () -> BrowserLauncher.open(getController(),
                    () -> getController().getOSClient()
                        .getLoginURLWithCredentials()));
        }

        // Browse folders base.
        if (PreferencesEntry.SHOW_BROWSE.getValueBoolean(getController())) {
            sniTray.addItem(
                Translation.get("action_open_folders_base.name"),
                () -> {
                    if (!PreferencesEntry.WEBDAV_ONLY
                        .getValueBoolean(getController()))
                    {
                        getApplicationModel().openExplorer();
                    } else {
                        getApplicationModel().openExplorerWebDAVPath();
                    }
                });
        }

        // Pause / Resume.
        if (!PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
            sniPauseResumeId = sniTray.addItem(pauseResumeLabel(),
                this::askToPauseResume);
            getController().addPausedModeListener(new MyPausedModeListener());
        }

        // Preferences - gated by ChangePreferencesPermission, like the AWT tray
        // (PFC-3096 review): keep the entry enabled state consistent across
        // desktop environments.
        final int sniPrefId = sniTray.addItem(
            Translation.get("action_open_preferences.name"),
            () -> preferencesDialog.open());
        changePrefsPermission = new BoundPermission(getController(),
            ChangePreferencesPermission.INSTANCE)
        {
            @Override
            public void hasPermission(boolean hasPermission) {
                if (sniTray != null) {
                    sniTray.setItemEnabled(sniPrefId, hasPermission);
                }
            }
        };

        sniTray.addSeparator();

        // Sync & Exit (expert only).
        if (PreferencesEntry.EXPERT_MODE.getValueBoolean(getController())) {
            sniTray.addItem(Translation.get("systray.sync_exit"), () -> {
                getController().performFullSync();
                getController().exitAfterSync(4);
            });
        }

        // Exit.
        sniTray.addItem(Translation.get("systray.exit"), () -> {
            if (isShutdownAllowed()) {
                getController().exit(0);
            }
        });

        try {
            sniTray.show();

            // Keep the Show/Hide label in sync with the window state. Registered
            // only after show() succeeds so the listener never dereferences a
            // nulled sniTray on the fallback path (PFC-3096 review).
            mainFrame.getUIComponent()
                .addComponentListener(new ComponentAdapter() {
                    @Override
                    public void componentShown(ComponentEvent e) {
                        sniTray.updateItemLabel(sniShowHideId,
                            Translation.get("systray.hide"));
                    }

                    @Override
                    public void componentHidden(ComponentEvent e) {
                        sniTray.updateItemLabel(sniShowHideId,
                            Translation.get("systray.show"));
                    }
                });
        } catch (Exception e) {
            logSevere("Failed to initialize SNI tray; falling back to no tray",
                e);
            sniTray = null;
            OSUtil.setSNITrayAvailable(false);
            mainFrame.getUIComponent()
                .setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        }
    }

    private static final String AWT_MIRROR = "pf.awtTrayMirror";

    /**
     * macOS tray: a native AWT menu mirroring the Swing tray menu. Labels, enabled state and sub menu contents follow
     * the Swing items; a click is forwarded to the Swing item, so its current action command applies.
     */
    private static PopupMenu toAwtPopupMenu(JPopupMenu source) {
        PopupMenu target = new PopupMenu();
        mirrorChildren(source, () -> target);
        return target;
    }

    private static void mirrorChildren(JPopupMenu source, java.util.function.Supplier<Menu> target) {
        fillAwtMenu(source, target.get());
        if (source.getClientProperty(AWT_MIRROR) != null) {
            return;
        }
        source.putClientProperty(AWT_MIRROR, Boolean.TRUE);
        source.addContainerListener(new ContainerListener() {
            @Override
            public void componentAdded(ContainerEvent e) {
                refill();
            }

            @Override
            public void componentRemoved(ContainerEvent e) {
                refill();
            }

            private void refill() {
                Menu menu = target.get();
                if (menu != null) {
                    menu.removeAll();
                    fillAwtMenu(source, menu);
                }
            }
        });
    }

    private static void fillAwtMenu(JPopupMenu source, Menu target) {
        for (Component c : source.getComponents()) {
            if (c instanceof JMenuItem && c.isVisible()) {
                target.add(toAwtMenuItem((JMenuItem) c));
            } else if (c instanceof JSeparator) {
                target.addSeparator();
            }
        }
    }

    private static MenuItem toAwtMenuItem(JMenuItem item) {
        MenuItem awtItem;
        if (item instanceof JMenu) {
            JMenu jMenu = (JMenu) item;
            Menu awtMenu = new Menu(jMenu.getText());
            item.putClientProperty(AWT_MIRROR, awtMenu);
            mirrorChildren(jMenu.getPopupMenu(), () -> (Menu) jMenu.getClientProperty(AWT_MIRROR));
            awtItem = awtMenu;
        } else {
            awtItem = new MenuItem(item.getText());
            awtItem.addActionListener(e -> item.doClick(0));
            item.putClientProperty(AWT_MIRROR, awtItem);
        }
        awtItem.setEnabled(item.isEnabled());
        if (item.getClientProperty(AWT_MIRROR + ".listener") == null) {
            item.putClientProperty(AWT_MIRROR + ".listener", Boolean.TRUE);
            item.addPropertyChangeListener(evt -> {
                MenuItem current = (MenuItem) item.getClientProperty(AWT_MIRROR);
                if ("text".equals(evt.getPropertyName())) {
                    current.setLabel(item.getText());
                } else if ("enabled".equals(evt.getPropertyName())) {
                    current.setEnabled(item.isEnabled());
                }
            });
        }
        return awtItem;
    }

    /** PFC-3096: current Pause/Resume menu label depending on paused state. */
    private String pauseResumeLabel() {
        return getController().isPaused()
            ? Translation.get("action_resume_sync.name")
            : Translation.get("action_pause_sync.name");
    }

    private void initializeSystray() {
        trayIconManager = new TrayIconManager(this);
        // PFC-3643: a Swing JPopupMenu (FlatLaf themes it dark in dark mode) on Windows/Linux, where the native
        // java.awt.PopupMenu is always light; shown manually on the popup trigger (see below). macOS keeps the
        // native menu (opens on left-click, follows dark mode) as an AWT mirror of this menu.
        final JPopupMenu menu = new JPopupMenu();

        TrayIcon trayIcon = trayIconManager.getTrayIcon();

        ActionListener systrayActionHandler = new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (COMMAND_OPEN_UI.equals(e.getActionCommand())) {
                    mainFrame.toFront();
                } else if (COMMAND_HIDE_UI.equals(e.getActionCommand())) {
                    mainFrame.getUIComponent().setVisible(false);
                } else if (COMMAND_EXIT.equals(e.getActionCommand())) {
                    // Exit to system
                    if (isShutdownAllowed()) {
                        getController().exit(0);
                    }
                } else if (COMMAND_SYNC_SHUTDOWN.equals(e.getActionCommand())) {
                    if (OSUtil.isLinux()) {
                        FormLayout layout = new FormLayout(
                            "pref, pref:grow, 3dlu, pref, pref",
                            "3dlu, pref, 3dlu, pref, 3dlu");
                        PanelBuilder builder = new PanelBuilder(layout);
                        CellConstraints cc = new CellConstraints();
                        builder.add(
                            new JLabel(Translation
                                .get("shutdown.message")), cc.xyw(2,
                                2, 3));
                        builder.add(
                            new JLabel(Translation
                                .get("shutdown.prompt")), cc
                                .xy(2, 4));
                        JPasswordField textField = new JPasswordField(20);
                        builder.add(textField, cc.xy(4, 4));
                        int i = DialogFactory.genericDialog(
                            getController(),
                            Translation.get("shutdown.title"),
                            builder.getPanel(),
                            new String[]{
                                Translation.get("general.ok"),
                                Translation.get("general.cancel")},
                            0, GenericDialogType.QUESTION);
                        if (i == 0) {
                            String password = Util.toString(textField
                                .getPassword());
                            getController().performFullSync();
                            getController().shutdownAfterSync(password);
                        }
                    } else {
                        getController().performFullSync();
                        getController().shutdownAfterSync(null);
                    }
                } else if (COMMAND_SYNC_EXIT.equals(e.getActionCommand())) {
                    getController().performFullSync();
                    getController().exitAfterSync(4);
                } else if (COMMAND_SYNC_ALL.equals(e.getActionCommand())) {
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override
                        public void run() {
                            getController().performFullSync();
                        }
                    });
                } else if (COMMAND_WEB.equals(e.getActionCommand())) {
                    BrowserLauncher.open(getController(), new URLProducer() {
                        @Override
                        public String url() {
                            return getController().getOSClient()
                                .getLoginURLWithCredentials();
                        }
                    });
                } else if (COMMAND_BROWSE.equals(e.getActionCommand())) {
                    if (!PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
                        getApplicationModel().openExplorer();
                    } else {
                        getApplicationModel().openExplorerWebDAVPath();
                    }
                } else if (COMMAND_PAUSE.equals(e.getActionCommand())
                    || COMMAND_RESUME.equals(e.getActionCommand()))
                {
                    askToPauseResume();
                } else if (COMMAND_PREFERENCES.equals(e.getActionCommand())) {
                    preferencesDialog.open();
                } else if (e.getActionCommand().startsWith(
                    COMMAND_RECENTLY_CHANGED))
                {
                    int index = e.getActionCommand().lastIndexOf('-');
                    String suffix = e.getActionCommand().substring(index + 1);
                    int item = Integer.valueOf(suffix);
                    synchronized (recentlyChangedFiles) {
                        int i = 0;
                        for (FileInfo fileInfo : recentlyChangedFiles.values())
                        {
                            if (i++ == item) {
                                // Open file in the file browser, checking if
                                // deleted.
                                UIController uiController = getController()
                                    .getUIController();
                                uiController.openFileInformation(fileInfo);
                                break;
                            }
                        }
                    }
                }
            }
        };

        // /////////////////////////
        // Open / close menu item //
        // /////////////////////////
        final JMenuItem openUI = new JMenuItem(
            Translation.get("systray.show"));
        menu.add(openUI);
        openUI.setActionCommand(COMMAND_OPEN_UI);
        openUI.addActionListener(systrayActionHandler);

        // //////
        // Web //
        // //////
        JMenuItem item;
        if (ConfigurationEntry.WEB_LOGIN_ALLOWED
            .getValueBoolean(getController()))
        {
            item = menu.add(new JMenuItem(Translation
                .get("action_open_web_interface.name")));
            item.setActionCommand(COMMAND_WEB);
            item.addActionListener(systrayActionHandler);
        }

        // //////////
        // Folders //
        // //////////
        sysTrayFoldersMenu = new JMenu(
            Translation.get("general.folder"));
        sysTrayFoldersMenu.setEnabled(false);
        if (Feature.SYSTRAY_ALL_FOLDERS.isEnabled()) {
            menu.add(sysTrayFoldersMenu);
        }

        // /////////
        // Browse //
        // /////////
        if (PreferencesEntry.SHOW_BROWSE.getValueBoolean(getController())) {
            item = menu.add(new JMenuItem(Translation
                .get("action_open_folders_base.name")));
            item.setActionCommand(COMMAND_BROWSE);
            item.addActionListener(systrayActionHandler);
        }

        // /////////////////
        // Pause / Resume //
        // /////////////////
        if (!PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
            pauseResumeMenu = new JMenuItem(
                    Translation.get("action_resume_sync.name"));
            menu.add(pauseResumeMenu);
            pauseResumeMenu.addActionListener(systrayActionHandler);
            getController().addPausedModeListener(new MyPausedModeListener());
            configurePauseResumeLink();
        }

        // /////////
        // Recent //
        // /////////
        if (!PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
            recentlyChangedMenu = new JMenu(
                    Translation.get("uicontroller.recently_changed"));
            recentlyChangedMenu.setEnabled(false);
            menu.add(recentlyChangedMenu);
            for (int i = 0; i < MAX_RECENTLY_CHANGED_FILES; i++) {
                recentMenuItems[i] = new JMenuItem();
                recentMenuItems[i].setActionCommand(COMMAND_RECENTLY_CHANGED + i);
                recentMenuItems[i].addActionListener(systrayActionHandler);
            }
        }

        // //////////////
        // Preferences //
        // //////////////
        final JMenuItem prefItem = menu.add(new JMenuItem(Translation
            .get("action_open_preferences.name")));
        prefItem.setActionCommand(COMMAND_PREFERENCES);
        prefItem.addActionListener(systrayActionHandler);
        changePrefsPermission = new BoundPermission(getController(),
            ChangePreferencesPermission.INSTANCE)
        {
            @Override
            public void hasPermission(boolean hasPermission) {
                prefItem.setEnabled(hasPermission);
            }
        };

        menu.addSeparator();

        // ////////////////
        // Sync Shutdown //
        // ////////////////
        if (SystemUtil.isShutdownSupported()
            && PreferencesEntry.EXPERT_MODE.getValueBoolean(getController()))
        {
            item = menu.add(new JMenuItem(Translation
                .get("systray.sync_shutdown")));
            item.setActionCommand(COMMAND_SYNC_SHUTDOWN);
            item.addActionListener(systrayActionHandler);
        }

        // ////////////
        // Sync Exit //
        // ////////////
        if (PreferencesEntry.EXPERT_MODE.getValueBoolean(getController())) {
            item = menu.add(new JMenuItem(Translation
                .get("systray.sync_exit")));
            item.setActionCommand(COMMAND_SYNC_EXIT);
            item.addActionListener(systrayActionHandler);
        }

        // ///////
        // Exit //
        // ///////
        item = menu
            .add(new JMenuItem(Translation.get("systray.exit")));
        item.setActionCommand(COMMAND_EXIT);
        item.addActionListener(systrayActionHandler);

        if (trayIcon != null && OSUtil.isMacOS()) {
            trayIcon.setPopupMenu(toAwtPopupMenu(menu));
        }
        if (trayIcon != null && !OSUtil.isMacOS()) {
            trayIcon.addActionListener(new ActionListener() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    mainFrame.toFront();
                }
            });

            // PFC-3643: show the (FlatLaf-themed, dark-mode-aware) Swing menu on
            // the tray popup trigger. A TrayIcon can't host a JPopupMenu directly,
            // so an invisible, focusable owner window is positioned at the cursor
            // and the popup is shown on it; losing focus (click-away) or picking an
            // item hides the owner again. TrayIcon mouse coordinates are screen
            // coordinates; Swing auto-flips the menu upward near the taskbar.
            // A JWindow (not a JDialog): FlatLaf decorates JDialogs, and applying
            // its rounded/translucent popup on a decorated-dialog owner throws
            // IllegalComponentStateException ("The dialog is decorated") on every
            // open. A JWindow is undecorated by nature; the heavyweight popup still
            // dismisses on click-away via its own grab.
            final JWindow trayMenuOwner = new JWindow();
            trayMenuOwner.setAlwaysOnTop(true);
            trayMenuOwner.setSize(1, 1);
            menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                @Override
                public void popupMenuWillBecomeVisible(
                    javax.swing.event.PopupMenuEvent e)
                {
                }

                @Override
                public void popupMenuWillBecomeInvisible(
                    javax.swing.event.PopupMenuEvent e)
                {
                    trayMenuOwner.setVisible(false);
                }

                @Override
                public void popupMenuCanceled(
                    javax.swing.event.PopupMenuEvent e)
                {
                    trayMenuOwner.setVisible(false);
                }
            });
            trayIcon.addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    maybeShowMenu(e);
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    maybeShowMenu(e);
                }

                private void maybeShowMenu(MouseEvent e) {
                    if (!e.isPopupTrigger()) {
                        return;
                    }
                    // The pointer location is in user space; TrayIcon event coordinates are device pixels on
                    // scaled Windows displays.
                    PointerInfo pointer = MouseInfo.getPointerInfo();
                    final int x = pointer != null ? pointer.getLocation().x : e.getX();
                    final int y = pointer != null ? pointer.getLocation().y : e.getY();
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override
                        public void run() {
                            trayMenuOwner.setLocation(x, y);
                            trayMenuOwner.setVisible(true);
                            trayMenuOwner.toFront();
                            menu.show(trayMenuOwner, 0, 0);
                        }
                    });
                }
            });
        }

        try {
            SystemTray.getSystemTray().add(trayIcon);
        } catch (Exception e) {
            logSevere("Exception", e);
            OSUtil.disableSystray();
            return;
        }

        // Switch Systray show/hide menuitem dynamically
        mainFrame.getUIComponent().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentShown(ComponentEvent arg0) {
                openUI.setText(Translation.get("systray.hide"));
                openUI.setActionCommand(COMMAND_HIDE_UI);
            }

            @Override
            public void componentHidden(ComponentEvent arg0) {
                openUI.setText(Translation.get("systray.show"));
                openUI.setActionCommand(COMMAND_OPEN_UI);
            }
        });

        mainFrame.getUIComponent().addWindowListener(new WindowAdapter() {
            @Override
            public void windowIconified(WindowEvent e) {
                openUI.setText(Translation.get("systray.show"));
                openUI.setActionCommand(COMMAND_OPEN_UI);
            }

            @Override
            public void windowDeiconified(WindowEvent e) {
                openUI.setText(Translation.get("systray.hide"));
                openUI.setActionCommand(COMMAND_HIDE_UI);
            }
        });

        // Load initial folders in menu.
        for (Folder folder : getController().getFolderRepository().getFolders())
        {
            addFolderToSysTray(folder);
        }
    }

    /**
     * Add a folder to the SysTray menu structure.
     *
     * @param folder
     */
    private void addFolderToSysTray(Folder folder) {
        // PFC-3675: An end-to-end encrypted folder shows without its suffix; the entry is found by its folder.
        String text = CryptomatorSupport.displayName(folder.getInfo());
        JMenuItem menuItem = new JMenuItem(text);
        menuItem.putClientProperty(FolderInfo.class, folder.getInfo());
        if (CryptomatorSupport.isE2EE(folder.getInfo())) {
            // A lock like in the folder list. The native macOS tray shows no icons, see markSameNamedSysTrayFolders
            String e2eeTip = Translation.get("exp_folder_view.e2ee_tip");
            menuItem.setIcon(ActionIcons.get(ActionIcons.Type.LOCK, 14));
            menuItem.setToolTipText(e2eeTip);
            menuItem.getAccessibleContext().setAccessibleDescription(e2eeTip);
        }
        // Insert in the correct position.
        boolean done = false;
        for (int i = 0; i < sysTrayFoldersMenu.getItemCount(); i++) {
            if (sysTrayFoldersMenu.getItem(i).getText().toLowerCase()
                .compareTo(text.toLowerCase()) > 0)
            {
                sysTrayFoldersMenu.insert(menuItem, i);
                done = true;
                break;
            }
        }
        if (!done) {
            sysTrayFoldersMenu.add(menuItem);
        }
        markSameNamedSysTrayFolders();
        sysTrayFoldersMenu.setEnabled(true);
        final Path localBase = folder.getCommitOrLocalDir();
        menuItem.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (Files.exists(localBase)) {
                    PathUtils.openFile(localBase);
                }
            }
        });
    }

    /**
     * Remove a folder from the SysTray menu structure.
     *
     * @param folder
     */
    private void removeFolderFromSysTray(Folder folder) {
        for (int i = 0; i < sysTrayFoldersMenu.getItemCount(); i++) {
            JMenuItem menuItem = sysTrayFoldersMenu.getItem(i);
            if (menuItem != null
                && folder.getInfo().equals(menuItem.getClientProperty(FolderInfo.class)))
            {
                sysTrayFoldersMenu.remove(i);
            }
        }
        markSameNamedSysTrayFolders();
        if (sysTrayFoldersMenu.getItemCount() == 0) {
            sysTrayFoldersMenu.setEnabled(false);
        }
    }

    /**
     * PFC-3675: The native macOS tray menu shows no lock. There an encrypted folder named like another folder says
     * that it is encrypted.
     */
    private void markSameNamedSysTrayFolders() {
        if (!OSUtil.isMacOS()) {
            return;
        }
        Map<String, Integer> shownNames = new HashMap<>();
        for (int i = 0; i < sysTrayFoldersMenu.getItemCount(); i++) {
            FolderInfo folderInfo = sysTrayFolderOf(sysTrayFoldersMenu.getItem(i));
            if (folderInfo != null) {
                shownNames.merge(CryptomatorSupport.displayName(folderInfo).toLowerCase(Locale.ROOT), 1, Integer::sum);
            }
        }
        for (int i = 0; i < sysTrayFoldersMenu.getItemCount(); i++) {
            JMenuItem menuItem = sysTrayFoldersMenu.getItem(i);
            FolderInfo folderInfo = sysTrayFolderOf(menuItem);
            if (folderInfo != null) {
                String name = CryptomatorSupport.displayName(folderInfo);
                boolean mark = CryptomatorSupport.isE2EE(folderInfo)
                    && shownNames.get(name.toLowerCase(Locale.ROOT)) > 1;
                menuItem.setText(mark ? name + " (" + Translation.get("exp_folder_view.e2ee_tip") + ")" : name);
            }
        }
    }

    private static FolderInfo sysTrayFolderOf(JMenuItem menuItem) {
        return menuItem != null ? (FolderInfo) menuItem.getClientProperty(FolderInfo.class) : null;
    }

    public void hideSplash() {
        if (splash != null) {
            splash.shutdown();
        }
    }

    public TransferManagerModel getTransferManagerModel() {
        return transferManagerModel;
    }

    /**
     * @return the available skins - may be empty;
     */
    public Skin[] getSkins() {
        return skins;
    }

    /**
     * @return the active skin - may be null.
     */
    public Skin getActiveSkin() {
        return activeSkin;
    }

    private void initSkin() {

        List<Skin> skinList = new ArrayList<Skin>();

        // Now all skins (defaults + additional skins)
        ServiceLoader<Skin> skinLoader = ServiceLoader.load(Skin.class);
        for (Skin sk : skinLoader) {
            logFine("Loading skin " + sk.getName());
            skinList.add(sk);
        }

        skins = new Skin[skinList.size()];
        int i = 0;
        for (Skin skin : skinList) {
            // Check for dupes.
            for (int j = 0; j < i; j++) {
                if (skins[j].getName().equals(skin.getName())) {
                    logSevere("Multiple skins with name: " + skin.getName());
                }
            }
            skins[i++] = skin;
        }

        String skinName = PreferencesEntry.SKIN_NAME
            .getValueString(getController());
        boolean found = false;
        for (Skin skin : skins) {
            if (skin.getName().equals(skinName)) {
                activeSkin = skin;
                found = true;
                break;
            }
        }
        if (!found) {
            // Can not find one with this name - use the first one.
            activeSkin = skins[0];
            PreferencesEntry.SKIN_NAME.setValue(getController(),
                activeSkin.getName());
        }

        Properties props = activeSkin.getIconsProperties();
        if (props != null) {
            Icons.setIconProperties(props);
        }
        try {
            LookAndFeelSupport.setLookAndFeel(activeSkin);
            // Give the appearance watcher a controller so it can offer a restart
            // when the OS light/dark setting changes.
            LookAndFeelSupport.setThemeController(getController());
        } catch (UnsupportedLookAndFeelException e) {
            logWarning("Failed to set look and feel for skin " + activeSkin.getName(), e);
        }
    }

    /**
     * Shows an OutOfMemoryError to the user.
     *
     * @param oome
     */
    public void showOutOfMemoryError(OutOfMemoryError oome) {
        if (!seenOome) {
            seenOome = true;
            applicationModel.getNoticesModel().handleNotice(
                new OutOfMemoryNotice(oome));
        }
    }

    /**
     * Displays the information window if not already displayed.
     */
    private void displayInformationWindow() {
        mainFrame.showInlineInfoPanel((JPanel) informationFrame
            .getUIComponent().getContentPane(), informationFrame
            .getUIComponent().getTitle());
    }

    public void openFileInformation(FileInfo fileInfo) {
        if (ConfigurationEntry.FILES_ENABLED.getValueBoolean(getController())) {
            informationFrame.displayFile(fileInfo);
            displayInformationWindow();
        }
    }

    /**
     * Opens the Files information for a folder.
     *
     * @param folderInfo
     *            info of the folder to display files information for.
     */
    public void openFilesInformationLatest(FolderInfo folderInfo) {
        if (ConfigurationEntry.FILES_ENABLED.getValueBoolean(getController())) {
            informationFrame.displayFolderFilesLatest(folderInfo);
            displayInformationWindow();
        }
    }

    public void openFilesInformationDeleted(FolderInfo folderInfo) {
        if (ConfigurationEntry.FILES_ENABLED.getValueBoolean(getController())) {
            informationFrame.displayFolderFilesDeleted(folderInfo);
            displayInformationWindow();
        }
    }

    public void openFilesInformationUnsynced(FolderInfo folderInfo) {
        if (ConfigurationEntry.FILES_ENABLED.getValueBoolean(getController())) {
            informationFrame.displayFolderFilesUnsynced(folderInfo);
            displayInformationWindow();
        }
    }

    /**
     * Opens the Files information for a folder.
     *
     * @param folderInfo
     *            info of the folder to display files information for.
     * @return if the files information was actually opened
     */
    public boolean openFilesInformation(FolderInfo folderInfo) {
        if (ConfigurationEntry.FILES_ENABLED.getValueBoolean(getController())) {
            informationFrame.displayFolderFiles(folderInfo);
            displayInformationWindow();
            return true;
        }
        return false;
    }

    /**
     * Opens the Settings information for a folder.
     *
     * @param folderInfo
     *            info of the folder to display member settings information for.
     */
    public void openSettingsInformation(FolderInfo folderInfo) {
        if (ConfigurationEntry.SETTINGS_ENABLED
            .getValueBoolean(getController()))
        {
            informationFrame.displayFolderSettings(folderInfo);
            displayInformationWindow();
        }
    }

    /**
     * Displays the Settings information move folder dialog.
     *
     * @param folderInfo
     *            info of the folder to display member settings information for.
     */
    public void moveLocalFolder(FolderInfo folderInfo) {
        informationFrame.moveLocalFolder(folderInfo);
    }

    /**
     * Opens the Members information for a folder.
     *
     * @param folderInfo
     *            info of the folder to display member computer information for.
     */
    public void openMembersInformation(FolderInfo folderInfo) {
        if (ConfigurationEntry.MEMBERS_ENABLED.getValueBoolean(getController()))
        {
            informationFrame.displayFolderMembers(folderInfo);
            displayInformationWindow();
        }
    }

    /**
     * Opens the Problems information for a folder.
     *
     * @param folderInfo
     *            info of the folder to display problems information for.
     */
    public void openProblemsInformation(FolderInfo folderInfo) {
        if (ConfigurationEntry.PROBLEMS_ENABLED
            .getValueBoolean(getController()))
        {
            informationFrame.displayFolderProblems(folderInfo);
            displayInformationWindow();
        }
    }

    public void openTransfersInformation() {
        informationFrame.displayTransfers();
        displayInformationWindow();
    }

    public void openDebugInformation() {
        informationFrame.displayDebug();
        displayInformationWindow();
    }

    public void openNoticesCard() {
        informationFrame.displayNotices();
        displayInformationWindow();
    }

    /**
     * Call when non-quitOnX close called. Hides child frames.
     */
    public void hideChildPanels() {
        informationFrame.getUIComponent().setVisible(false);
    }

    /**
     * Handles single file transfer requests. Displays dialog to send offer to
     * member.
     *
     * @param file
     * @param node
     */
    public void transferSingleFile(Path file, Member node) {
        SingleFileTransferDialog sftd = new SingleFileTransferDialog(
            getController(), file, node);
        sftd.open();
    }

    /**
     * Attention: If possible use method
     * {@link UIUtil#getParentWindow(ActionEvent)} to determine the active
     * window.
     * <p>
     * This returns most recently active PowerFolder frame. Possibly the
     * InformationFrame or (default) MainFrame. Used by dialogs, so focus does
     * not always jump to the wrong (Main) frame.
     * <P>
     *
     * @return the active frame.
     */
    public Window getActiveFrame() {

        int f = activeFrame.get();
        if (f == INFO_FRAME_ID) {
            JFrame infoComponent = informationFrame.getUIComponent();
            if (infoComponent.isVisible()) {
                return infoComponent;
            }
        } else if (f == WIZARD_DIALOG_ID) {
            if (wizardDialogReference != null) {
                JDialog wizardDialog = wizardDialogReference.get();
                if (wizardDialog != null) {
                    return wizardDialog;
                }
            }
        }

        // Default - main frame
        return mainFrame.getUIComponent();
    }

    public void setActiveFrame(int activeFrameId) {
        activeFrame.set(activeFrameId);
    }

    public void setWizardDialogReference(JDialog wizardDialog) {
        wizardDialogReference = new WeakReference<JDialog>(wizardDialog);
    }

    /**
     * Shuts the ui down
     */
    public void shutdown() {
        hideSplash();

        if (started) {
            informationFrame.getUIComponent().setVisible(false);
            informationFrame.getUIComponent().dispose();

            if (wizardDialogReference != null
                && wizardDialogReference.get() != null)
            {
                wizardDialogReference.get().setVisible(false);
                wizardDialogReference.get().dispose();
            }

            mainFrame.storeValues();
            mainFrame.getUIComponent().setVisible(false);
            mainFrame.getUIComponent().dispose();

            // Close systray
            if (sniTray != null) {
                // PFC-3096: SNI (D-Bus) tray teardown. Clear the backend flag so
                // isSystraySupported() no longer reports a tray that is gone.
                sniTray.dispose();
                sniTray = null;
                OSUtil.setSNITrayAvailable(false);
            } else if (OSUtil.isSystraySupported() && trayIconManager != null) {
                SystemTray.getSystemTray()
                    .remove(trayIconManager.getTrayIcon());
            }

            getController().getOSClient().removeListener(agreeToSListener);
        }

        started = false;
    }

    /**
     * @return true if the ui controller is started
     */
    public boolean isStarted() {
        return started;
    }

    /**
     * @return true if the information frame is showing a folder.
     */
    public boolean isShowingFolder() {
        return isShowingInfo() && informationFrame.isShowingFolder();
    }

    /**
     * @return true if the info panel is displayed currently
     */
    public boolean isShowingInfo() {
        return mainFrame.isShowingInfoInline();
    }

    /**
     * Sets the loading percentage
     *
     * @param percentage
     * @param nextPercentage
     */
    public void setLoadingCompletion(int percentage, int nextPercentage) {
        if (splash != null) {
            splash.setCompletionPercentage(percentage, nextPercentage);
        }
    }

    // Exposing ***************************************************************

    /**
     * @return the mainframe
     */
    public MainFrame getMainFrame() {
        return mainFrame;
    }

    /**
     * For a more convenience way you can also use
     * PFUIComponent.getApplicationModel()
     *
     * @return the application model
     * @see PFUIComponent#getApplicationModel()
     */
    public ApplicationModel getApplicationModel() {
        return applicationModel;
    }

    // Message dialog helpers *************************************************

    /**
     * Invokes a runner for later processing. It is ENSURED, that UI is open,
     * when the runner is executed
     *
     * @param runner
     */
    public void invokeLater(Runnable runner) {
        if (started) {
            SwingUtilities.invokeLater(runner);
        } else {
            logFine("Added runner to pending jobs: " + runner);
            // Add to pending jobs
            pendingJobs.add(runner);
        }
    }

    /**
     * Only use this for preview from the DialogSettingsTab.
     *
     * @param title
     * @param message
     */
    public void previewMessage(String title, String message) {
        PreviewNotificationHandler notificationHandler = new PreviewNotificationHandler(
            getController(), title, message);
        notificationHandler.show();
    }

    private void handleFolderAutoCreate(FolderAutoCreateEvent event) {
        applicationModel.getNoticesModel().handleNotice(
            new FolderAutoCreateNotice(event.getFolderInfo()));
    }

    /**
     * Scan results have been created after the user requested folder sync. So
     * give the user some feedback.
     *
     * @param scanResult
     */
    public void scanResultCreated(ScanResult scanResult) {
        // UI hidden?
        if (mainFrame == null || mainFrame.isIconifiedOrHidden()) {
            return;
        }
        int newSize = scanResult.getNewFiles().size();
        int changedSize = scanResult.getChangedFiles().size();
        int deletedSize = scanResult.getDeletedFiles().size();
        StringBuilder sb = new StringBuilder();
        sb.append(Translation.get("uicontroller.sync_info.start")
            + "\n\n" + '(');
        boolean addComma = false;
        if (newSize > 0) {
            sb.append(Translation.get("uicontroller.sync_info.new",
                String.valueOf(newSize)));
            addComma = true;
        }
        if (changedSize > 0) {
            if (addComma) {
                sb.append(", ");
            }
            sb.append(Translation.get(
                "uicontroller.sync_info.changed", String.valueOf(changedSize)));
            addComma = true;
        }
        if (deletedSize > 0) {
            if (addComma) {
                sb.append(", ");
            }
            sb.append(Translation.get(
                "uicontroller.sync_info.deleted", String.valueOf(deletedSize)));
        }
        if (newSize == 0 && changedSize == 0 && deletedSize == 0) {
            sb.append(Translation
                .get("uicontroller.sync_info.no_changes_detected"));
        }
        sb.append(')');
        if (newSize > 0 || changedSize > 0) {
            sb.append("\n\n");
            sb.append(Translation.get(
                "uicontroller.sync_info.transfer",
                String.valueOf(newSize + changedSize)));
        }
        DialogFactory.genericDialog(getController(),
            Translation.get("uicontroller.sync_info.title"),
            sb.toString(), GenericDialogType.INFO);
    }

    // public void clearBlink() {
    // if (trayIconManager != null) {
    // trayIconManager.clearBlink();
    // }
    // }

    /**
     * Special case. A folder has just been created from an invite. Switch to
     * the folder tab and crack open the new folder info.
     *
     * @param folderInfo
     */
    public void displayInviteFolderContents(FolderInfo folderInfo) {
        mainFrame.showFoldersTab();
        openFilesInformation(folderInfo);
    }

    private void configurePauseResumeLink() {
        // AWT tray path.
        if (pauseResumeMenu != null) {
            if (getController().isPaused()) {
                pauseResumeMenu.setText(Translation
                    .get("action_resume_sync.name"));
                pauseResumeMenu.setActionCommand(COMMAND_RESUME);
            } else {
                pauseResumeMenu.setText(Translation
                    .get("action_pause_sync.name"));
                pauseResumeMenu.setActionCommand(COMMAND_PAUSE);
            }
        }
        // PFC-3096: SNI tray path.
        if (sniTray != null && sniPauseResumeId != -1) {
            sniTray.updateItemLabel(sniPauseResumeId, pauseResumeLabel());
        }
    }

    private void checkStatus() {
        // logInfo("From", new RuntimeException());
        statusUpdater.schedule(new Runnable() {
            @Override
            public void run() {
                checkStatus0();
            }
        });
    }

    /**
     * Display folder synchronization info. A copy of the MyFolders quick info
     * panel text.
     */
    private void checkStatus0() {
        long nTotalBytes = 0;
        FolderRepository repo = getController().getFolderRepository();
        Collection<Folder> folders = repo.getFolders();

        int synchronizingFolders = 0;
        for (Folder folder : folders) {
            if (folder.isTransferring()
                || Double.compare(folder.getStatistic()
                    .getAverageSyncPercentage(), 100.0d) != 0)
            {
                synchronizingFolders++;
            }
            nTotalBytes += folder.getStatistic().getTotalSize();
        }

        String text1;
        boolean changed = false;
        synchronized (synchronizing) {
            if (synchronizingFolders == 0) {
                text1 = Translation.get("check_status.in_sync_all");
                if (synchronizing.get()) {
                    changed = true;
                    synchronizing.set(false);
                }
            }

            else {
                text1 = Translation.get("check_status.syncing",
                    String.valueOf(synchronizingFolders));
                if (!synchronizing.get()) {
                    changed = true;
                    synchronizing.set(true);
                }
            }
        }

        // Disabled popup of sync start.
        if (changed) {
            String text2 = Translation.get(
                "check_status.powerfolders", Format.formatBytes(nTotalBytes),
                String.valueOf(folders.size()));

            applicationModel.getNoticesModel().handleNotice(
                new SimpleNotificationNotice(Translation
                    .get("check_status.title"), text1 + "\n\n"
                    + text2));
        }
    }

    /**
     * Maintain a list of the most recently changed files.
     *
     * @param fileInfo
     */
    private void addRecentFileChange(FileInfo fileInfo) {
        if (recentlyChangedMenu == null) {
            return;
        }
        if (fileInfo.getFolderInfo().isMetaFolder()) {
            return;
        }
        Folder folder = fileInfo.getFolder(getController()
            .getFolderRepository());
        if (folder == null) {
            return;
        }
        if (folder.getDiskItemFilter().isExcluded(fileInfo)) {
            return;
        }
        synchronized (recentlyChangedFiles) {

            // Only keep latest version of any particular file; remove earlier
            // versions.
            for (Iterator<Long> iterator = recentlyChangedFiles.keySet()
                .iterator(); iterator.hasNext();)
            {
                Long next = iterator.next();
                FileInfo info = recentlyChangedFiles.get(next);
                if (fileInfo.getRelativeName().equals(info.getRelativeName())) {
                    iterator.remove();
                }
            }

            Long time = new Date().getTime();
            while (recentlyChangedFiles.containsKey(time)) {
                // Get a unique time for the key.
                time += 1;
            }
            recentlyChangedFiles.put(time, fileInfo);

            // Find the earliest change.
            if (recentlyChangedFiles.size() > MAX_RECENTLY_CHANGED_FILES) {
                Long first = recentlyChangedFiles.keySet().iterator().next();
                recentlyChangedFiles.remove(first);
            }
        }

        // Delay updating the actual menu so we don't spam the UI with multiple
        // updates.
        recentlyChangedUpdater.schedule(new Runnable() {
            @Override
            public void run() {

                // Update menu.
                synchronized (recentlyChangedFiles) {
                    recentlyChangedMenu.removeAll();
                    int i = 0;
                    for (FileInfo info : recentlyChangedFiles.values()) {
                        JMenuItem menuItem = recentMenuItems[i++];
                        recentlyChangedMenu.add(menuItem);
                        menuItem.setText(info.getFilenameOnly());
                    }
                    recentlyChangedMenu.setEnabled(!recentlyChangedFiles
                        .isEmpty());
                }
            }
        });

    }

    public void closePreferencesDialog() {
        if (preferencesDialog != null) {
            preferencesDialog.close();
        }
    }

    public void openPreferences() {
        if (preferencesDialog != null) {
            preferencesDialog.open();
        }
    }

    // ////////////////
    // Inner Classes //
    // ////////////////

    private class MyFolderRepositoryListener extends FolderRepositoryAdapter
    {
        @Override
        public void folderRemoved(FolderRepositoryEvent e) {
            removeFolderFromSysTray(e.getFolder());
            e.getFolder().removeFolderListener(folderListener);
            checkStatus();
        }

        @Override
        public void folderCreated(FolderRepositoryEvent e) {
            addFolderToSysTray(e.getFolder());
            e.getFolder().addFolderListener(folderListener);
            checkStatus();
        }

        @Override
        public void folderMoved(FolderRepositoryEvent e) {
            removeFolderFromSysTray(e.getOldFolder());
            e.getOldFolder().removeFolderListener(folderListener);

            addFolderToSysTray(e.getFolder());
            e.getFolder().addFolderListener(folderListener);
            checkStatus();
        }

        @Override
        public boolean fireInEventDispatchThread() {
            return false;
        }
    }

    private class MyFolderListener extends FolderAdapter {

        @Override
        public boolean fireInEventDispatchThread() {
            return false;
        }

        @Override
        public void statisticsCalculated(FolderEvent folderEvent) {
            // logWarning("Stats calced for " + folderEvent.getFolder(), new
            // RuntimeException());
            checkStatus();
        }

        @Override
        public void fileChanged(FolderEvent folderEvent) {
            Collection<FileInfo> collection = folderEvent.getScannedFileInfos();
            if (collection != null) {
                for (FileInfo fileInfo : collection) {
                    if (!fileInfo.isDiretory()) {
                        addRecentFileChange(fileInfo);
                    }
                }
            }
        }

        @Override
        public void filesDeleted(FolderEvent folderEvent) {
            Collection<FileInfo> collection = folderEvent.getDeletedFileInfos();
            if (collection != null) {
                for (FileInfo fileInfo : collection) {
                    if (!fileInfo.isDiretory()) {
                        addRecentFileChange(fileInfo);
                    }
                }
            }
        }
    }

    private class MyTransferManagerListener extends TransferManagerAdapter {

        @Override
        public boolean fireInEventDispatchThread() {
            return false;
        }

        @Override
        public void downloadQueued(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void downloadStarted(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void downloadAborted(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void downloadBroken(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void downloadCompleted(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void uploadStarted(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void uploadAborted(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void uploadBroken(TransferManagerEvent event) {
            checkStatus();
        }

        @Override
        public void uploadCompleted(TransferManagerEvent event) {
            checkStatus();
        }

    }

    private class MyInvitationHandler implements InvitationHandler {
        @Override
        public void gotInvitation(Invitation invitation) {
            applicationModel.getNoticesModel().handleNotice(new InvitationNotice(invitation));
        }
    }

    private class MyFolderAutoCreateListener implements
        FolderAutoCreateListener
    {

        @Override
        public boolean fireInEventDispatchThread() {
            return true;
        }

        @Override
        public void folderAutoCreated(FolderAutoCreateEvent e) {
            handleFolderAutoCreate(e);
        }
    }

    /**
     * Can we shut down? If WARN_ON_CLOSE, let user know if there are any
     * folders still syncing.
     *
     * @return if all clear to shut down.
     */
    public boolean isShutdownAllowed() {
        boolean warnOnClose = PreferencesEntry.WARN_ON_CLOSE
            .getValueBoolean(getController());
        if (warnOnClose) {
            Collection<Folder> folderCollection = getController()
                .getFolderRepository().getFolders();
            List<Folder> foldersToWarn = new ArrayList<Folder>(
                folderCollection.size());
            for (Folder folder : folderCollection) {
                if (folder.isTransferring()) {
                    logFine("Close warning on folder: " + folder);
                    foldersToWarn.add(folder);
                }
            }
            if (!foldersToWarn.isEmpty()) {
                StringBuilder folderslist = new StringBuilder();
                for (Folder folder : foldersToWarn) {
                    folderslist.append("\n     - "
                        + CryptomatorSupport.displayName(folder.getInfo()));
                }
                String title = Translation
                    .get("uicontroller.warn_on_close.title");
                String text;
                if (applicationModel.getSyncingModel().isSyncing()) {
                    Date syncDate = applicationModel.getSyncingModel()
                        .getEstimatedSyncDate();
                    text = Translation.get(
                        "uicontroller.warn_on_close_eta.text",
                        folderslist.toString(),
                        Format.formatDateShort(syncDate));
                } else {
                    text = Translation.get(
                        "uicontroller.warn_on_close.text",
                        folderslist.toString());
                }
                String question = Translation
                    .get("general.neverAskAgain");
                NeverAskAgainResponse response = DialogFactory.genericDialog(
                    getController(),
                    title,
                    text,
                    new String[]{
                        Translation
                            .get("uicontroller.continue_exit"),
                        Translation.get("general.cancel")}, 0,
                    GenericDialogType.QUESTION, question);
                if (response.isNeverAskAgain()) {
                    PreferencesEntry.WARN_ON_CLOSE.setValue(getController(),
                        false);
                }
                return response.getButtonIndex() == 0;
            }

            // No folders unsynced
            return true;
        }

        // Do not warn on close, so we allow shut down
        return true;
    }

    private class MyPausedModeListener implements PausedModeListener {

        @Override
        public boolean fireInEventDispatchThread() {
            return true;
        }

        @Override
        public void setPausedMode(PausedModeEvent event) {
            configurePauseResumeLink();
        }
    }

}
