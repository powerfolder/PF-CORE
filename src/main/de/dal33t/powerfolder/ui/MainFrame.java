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

import com.jgoodies.forms.builder.DefaultFormBuilder;
import com.jgoodies.forms.builder.PanelBuilder;
import com.jgoodies.forms.factories.Borders;
import com.jgoodies.forms.layout.CellConstraints;
import com.jgoodies.forms.layout.FormLayout;
import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.PreferencesEntry;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.clientserver.ServerClientEvent;
import de.dal33t.powerfolder.clientserver.ServerClientListener;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.event.FolderRepositoryAdapter;
import de.dal33t.powerfolder.event.FolderRepositoryEvent;
import de.dal33t.powerfolder.event.PausedModeEvent;
import de.dal33t.powerfolder.event.PausedModeListener;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.message.clientserver.AccountDetails;
import de.dal33t.powerfolder.security.ChangePreferencesPermission;
import de.dal33t.powerfolder.security.FolderCreatePermission;
import de.dal33t.powerfolder.ui.action.BaseAction;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.event.SyncStatusEvent;
import de.dal33t.powerfolder.ui.event.SyncStatusListener;
import de.dal33t.powerfolder.ui.model.SyncingModel;
import de.dal33t.powerfolder.ui.notices.CloudStorageNotice;
import de.dal33t.powerfolder.ui.notices.SimpleNotificationNotice;
import de.dal33t.powerfolder.ui.util.*;
import de.dal33t.powerfolder.ui.widget.ActionLabel;
import de.dal33t.powerfolder.ui.widget.AvatarLabel;
import de.dal33t.powerfolder.ui.widget.JButton3Icons;
import de.dal33t.powerfolder.ui.widget.JButtonMini;
import de.dal33t.powerfolder.ui.wizard.PFWizard;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.os.LinuxUtil;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.javasoft.plaf.synthetica.SyntheticaRootPaneUI;

import javax.swing.*;
import javax.swing.event.ChangeListener;
import javax.swing.plaf.RootPaneUI;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static de.dal33t.powerfolder.util.StringUtils.isNotBlank;

/**
 * Powerfolder gui mainframe
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.44 $
 */
public class MainFrame extends PFUIComponent {

    private enum FrameMode {MAXIMIZED, NORMAL, COMPACT, MINIMIZED}

    public static final int MIN_MAIN_TABBED_WIDTH = 300;

    private JFrame uiComponent;
    private JLabel logoLabel;
    private JPanel centralPanel;
    private MainTabbedPane mainTabbedPane;
    private JPanel inlineInfoPanel;
    private JLabel inlineInfoLabel;
    private JButton inlineInfoCloseButton;
    private JSplitPane split;
    private ServerClient client;

    // Left mini panel
    private JButtonMini allInSyncButton;
    // Uniform icon box for the avatar, the sync-status glyphs and the folder-list icons.
    private static final int STATUS_GLYPH_SIZE = 28;
    // Bottom-bar action icons, a bit smaller than the status glyphs.
    private static final int MENU_ICON_SIZE = 24;
    private SyncIconButtonMini syncingButton;
    private JButtonMini setupButton;
    private JButtonMini pauseButton;
    private JLabel notConnectedLoggedInLabel;
    private JButtonMini noticeWarningButton;
    private JButtonMini noticeInfoButton;

    private ActionLabel upperMainTextActionLabel;
    private ActionLabel setupLabel;

    private ActionLabel loginActionLabel;
    private JProgressBar usagePB;
    private JLabel noStorageText;
    /** PFC-3643: account header - avatar (from server, initials fallback). */
    private AvatarLabel avatarLabel;
    /** OID of the account whose avatar is loaded, being loaded or failed to load; null = none. */
    private String avatarOID;

    private DelayedUpdater mainStatusUpdater;
    private DelayedUpdater osStatusUpdater;

    // Right mini panel
    private ActionLabel createFolderActionLabel;
    private ActionLabel pauseResumeActionLabel;
    private ActionLabel configurationActionLabel;
    /**
     * PFC-3643: the "open PowerFolders base dir" (Explore) action. Reused by the
     * sync-status glyph and by the "All folders synchronized" text hyperlink
     * (the standalone Explore tray icon was removed in favour of that link).
     */
    private MyOpenFoldersBaseAction myOpenFoldersBaseAction;

    private FrameMode frameMode = FrameMode.NORMAL;

    /** Has the main frame state been set after init? */
    private final AtomicBoolean frameStateSet = new AtomicBoolean();

    /**
     * @param controller
     *            the controller.
     * @throws HeadlessException
     */
    public MainFrame(Controller controller) throws HeadlessException {
        super(controller);

        mainStatusUpdater = new DelayedUpdater(getController(), DelayedUpdater.DEFAULT_DELAY * 2);
        osStatusUpdater = new DelayedUpdater(getController());
        controller.getFolderRepository().addFolderRepositoryListener(
            new MyFolderRepositoryListener());

        initComponents();
        configureUi();
        updateOnlineStorageDetails();

        frameMode = FrameMode.NORMAL;
        setFrameMode(frameMode, true);
    }

    private JPanel createMiniPanel() {
        // PFC-3643 follow-up: the action column that used to sit on the right of
        // this mini panel now lives in the horizontal bottom tray (see
        // createBottomTrayPanel()), so only the account/status block remains here.
        FormLayout layout = new FormLayout("left:pref:grow", "top:pref:grow");
        DefaultFormBuilder builder = new DefaultFormBuilder(layout);
        // PFC-3643: tighten the gap below the logo (was 10dlu) so the account block
        // sits closer to it instead of floating in empty space.
        builder.setBorder(Borders.createEmptyBorder("4dlu, 0, 0, 3dlu"));
        CellConstraints cc = new CellConstraints();

        builder.add(createLeftMiniPanel(), cc.xy(1, 1));

        return builder.getPanel();
    }

    private Component createLeftMiniPanel() {
        CellConstraints cc = new CellConstraints();

        // PFC-3643: one shared grid for the whole account/status block so that
        //  - the icon column lines up the avatar and the sync-status glyph, and
        //  - the text column lines up the name, storage bar, the folder
        //    sync status and the "last check" line
        // all on a single left edge. (Previously these were two separate
        // FormLayouts with different icon widths + gaps, so the columns drifted.)
        // col1 = icons, col2 = gap, col3 = text / storage bar. PFC-3643: the text
        // column was a cramped 100dlu, leaving the name/progress bar/status squeezed
        // with lots of empty space to the right - widened so they use that space.
        // Rows carry small gaps so the fields breathe instead of stacking tightly.
        // PFC-3643 feedback: the icon->text gap must match the folder rows (3dlu)
        // so the account name / status text lines up flush with the folder names.
        FormLayout layout = new FormLayout("pref, 3dlu, 160dlu",
            "pref, 10dlu, pref");
        DefaultFormBuilder builder = new DefaultFormBuilder(layout);
        builder.setBorder(Borders.createEmptyBorder("0, 5dlu, 5dlu, 0"));

        // Sync-status glyph: all states stacked in one cell, only one visible.
        PanelBuilder b = new PanelBuilder(new FormLayout("pref:grow",
            "pref:grow"));
        b.add(allInSyncButton, cc.xy(1, 1));
        b.add(syncingButton, cc.xy(1, 1));
        b.add(setupButton, cc.xy(1, 1));
        b.add(pauseButton, cc.xy(1, 1));
        b.add(notConnectedLoggedInLabel, cc.xy(1, 1));
        b.add(noticeWarningButton, cc.xy(1, 1));
        b.add(noticeInfoButton, cc.xy(1, 1));

        // Account header in one row: avatar in the icon column, name + storage bar as one block in the text column,
        // both centred vertically (spanned rows would not centre them). Unread notices show in the status row.
        // The header must not jump when the login state changes: the name row keeps one text line while the name is
        // still empty, the hidden bar / no-quota text keep their space.
        JLabel textLine = new JLabel("Ag");
        textLine.setFont(loginActionLabel.getUIComponent().getFont());
        int lineHeight = textLine.getPreferredSize().height;
        // PFC-3666: the no-quota text sits 1dlu under the name; the storage bar keeps its 3dlu (1dlu + 2dlu inset).
        FormLayout accountLayout = new FormLayout("fill:pref:grow", "max(pref;" + lineHeight + "px), 1dlu, pref");
        accountLayout.setHonorsVisibility(false);
        PanelBuilder account = new PanelBuilder(accountLayout);
        account.add(loginActionLabel.getUIComponent(), cc.xy(1, 1));
        int barGap = com.jgoodies.forms.layout.Sizes.dialogUnitYAsPixel(2, usagePB);
        account.add(usagePB, new CellConstraints(1, 3, 1, 1, CellConstraints.LEFT, CellConstraints.TOP,
            new java.awt.Insets(barGap, 0, 0, 0)));
        account.add(noStorageText, cc.xy(1, 3));
        account.getPanel().setOpaque(false);
        builder.add(avatarLabel, cc.xy(1, 1, "center, center"));
        builder.add(account.getPanel(), cc.xy(3, 1, "fill, center"));

        // Folder sync status in one row (its height is the taller of glyph and text; spanned rows would collapse):
        // glyph centred under the avatar in the icon column, status text in the text column.
        builder.add(b.getPanel(), cc.xy(1, 3, "center, center"));
        // Status text centred next to the glyph; the last check / ETA is its tooltip, the setup link sits below.
        JPanel statusText = new JPanel();
        statusText.setLayout(new BoxLayout(statusText, BoxLayout.Y_AXIS));
        statusText.setOpaque(false);
        JComponent status = upperMainTextActionLabel.getUIComponent();
        status.setAlignmentX(Component.LEFT_ALIGNMENT);
        statusText.add(status);
        if (getController().getOSClient().isAllowedToCreateFolders() && setupLabel != null) {
            JComponent setup = setupLabel.getUIComponent();
            int gap = com.jgoodies.forms.layout.Sizes.dialogUnitYAsPixel(2, setup);
            setup.setBorder(BorderFactory.createEmptyBorder(gap, 0, 0, 0));
            setup.setAlignmentX(Component.LEFT_ALIGNMENT);
            statusText.add(setup);
        }
        builder.add(statusText, cc.xy(3, 3, "fill, center"));

        return builder.getPanel();
    }

    /**
     * The bottom tray: the seven former right-column actions re-laid-out as a
     * flat horizontal dock at the bottom of the main window. Each item is the
     * existing {@link ActionLabel} (same action, label and tooltip as before)
     * shown as icon-above-label, centred, with a theme-aware monochrome vector
     * glyph. Visibility gating matches the former right column, so the tray
     * sizes itself to however many actions are enabled.
     */
    private Component createBottomTrayPanel() {
        // PFC-3643: Explore moved to the "All folders synchronized" hyperlink and
        // the web interface moved to the logo / account name / email links, so
        // neither is a tray icon any more.
        applyTrayIcon(pauseResumeActionLabel, ActionIcons.Type.PAUSE);
        applyTrayIcon(createFolderActionLabel, ActionIcons.Type.CREATE_FOLDER);
        applyTrayIcon(configurationActionLabel, ActionIcons.Type.PREFERENCES);

        // Bottom bar: Create Folder, Pause, Preferences; Transfers and Logging live in Preferences > Information.
        java.util.List<ActionLabel> items = new java.util.ArrayList<ActionLabel>();
        if (!PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
            items.add(createFolderActionLabel);
            items.add(pauseResumeActionLabel);
        }
        items.add(configurationActionLabel);

        StringBuilder colSpec = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                colSpec.append(", ");
            }
            colSpec.append("center:pref:grow");
        }
        FormLayout layout = new FormLayout(colSpec.toString(), "pref");
        // Equal column widths, so the items stay put when a label changes length (Pause <-> Resume).
        int[] group = new int[items.size()];
        for (int i = 0; i < group.length; i++) {
            group[i] = i + 1;
        }
        layout.setColumnGroups(new int[][]{group});
        DefaultFormBuilder builder = new DefaultFormBuilder(layout);
        CellConstraints cc = new CellConstraints();
        for (int i = 0; i < items.size(); i++) {
            builder.add(items.get(i).getUIComponent(),
                cc.xy(i + 1, 1, "center, center"));
        }

        JPanel panel = builder.getPanel();
        java.awt.Color sep = javax.swing.UIManager.getColor("Separator.foreground");
        if (sep == null) {
            sep = javax.swing.UIManager.getColor("controlShadow");
        }
        if (sep == null) {
            sep = java.awt.Color.GRAY;
        }
        panel.setBorder(javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createMatteBorder(1, 0, 0, 0, sep),
            javax.swing.BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        return panel;
    }

    /**
     * Attach a vector icon to a bottom-tray action label as icon-above-label,
     * centred. The label foreground drives the glyph colour (black in light
     * mode / white in dark mode). The link underline-on-hover is disabled so the
     * tray stays flat - no highlight.
     */
    private void applyTrayIcon(ActionLabel label, ActionIcons.Type type) {
        if (label == null) {
            return;
        }
        label.setNeverUnderline(true);
        // PFC-3643 feedback: bottom-bar (menu) icons sized to match the folder icons.
        label.setIcon(ActionIcons.get(type, MENU_ICON_SIZE));
        JComponent ui = label.getUIComponent();
        if (ui instanceof JLabel) {
            JLabel jl = (JLabel) ui;
            jl.setHorizontalTextPosition(SwingConstants.CENTER);
            jl.setVerticalTextPosition(SwingConstants.BOTTOM);
            jl.setHorizontalAlignment(SwingConstants.CENTER);
            jl.setIconTextGap(3);
        }
    }

    private void configureUi() {

        // On macOS the window uses the native title bar (see LookAndFeelSupport:
        // Synthetica.window.decoration=false), which provides the close/minimize/
        // zoom controls, so leave that native title pane in place. On Windows/Linux
        // hide Synthetica's title pane; MainFrame draws its own window buttons.
        if (!OSUtil.isMacOS()) {
            // Display the title pane.
            uiComponent.getRootPane().putClientProperty(
                "Synthetica.titlePane.enabled", Boolean.FALSE);
            uiComponent.getRootPane().updateUI();
        }

        FormLayout layout = new FormLayout("fill:pref:grow, pref, 3dlu, pref",
            "pref, pref, fill:0:grow, pref");
        DefaultFormBuilder builder = new DefaultFormBuilder(layout);
        CellConstraints cc = new CellConstraints();


        // The native window title bar provides minimize/maximize/close on every platform.
        builder.add(logoLabel, cc.xyw(1, 1, 4));
        // PFC-3643: the inline info title + close X are no longer a floating row here;
        // they are a header row directly above the card's tabs (see configureInlineInfo),
        // so the title lines up with the Downloads/Uploads tabs and the X sits at the
        // right pane's edge (same column as the native window X), highlighting red.

        builder.add(centralPanel, cc.xyw(1, 3, 4));

        builder.add(createMiniPanel(), cc.xyw(1, 2, 4));

        builder.add(createBottomTrayPanel(), cc.xyw(1, 4, 4));

        uiComponent.getContentPane().removeAll();
        uiComponent.getContentPane().add(builder.getPanel());
        uiComponent.setResizable(true);

        Controller c = getController();

        // Pack elements and set to default size.
        uiComponent.pack();
        uiComponent.setSize(uiComponent.getWidth(),
            UIConstants.MAIN_FRAME_DEFAULT_HEIGHT);

        // Centre in the usable area of the primary screen (user space, without the taskbar). The display mode is in
        // device pixels and put the window too low - partly under the taskbar - on scaled displays (150 %).
        GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
            .getDefaultConfiguration();
        Rectangle screen = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        Rectangle usable = new Rectangle(screen.x + insets.left, screen.y + insets.top,
            screen.width - insets.left - insets.right, screen.height - insets.top - insets.bottom);
        uiComponent.setSize(Math.min(uiComponent.getWidth(), usable.width),
            Math.min(uiComponent.getHeight(), usable.height));
        uiComponent.setLocation(usable.x + (usable.width - uiComponent.getWidth()) / 2,
            usable.y + (usable.height - uiComponent.getHeight()) / 2);

        configureInlineInfo();
        if (!getController().getNodeManager().isStarted()) {
            updateMainStatus(SyncStatusEvent.NOT_STARTED);            
        } else {
            updateMainStatus(SyncStatusEvent.NOT_CONNECTED);
        }
        updateNoticesLabel();
    }

    /**
     * PFC-3643: the unread notices count lives in the status row ("1 notification") while a notice status is shown.
     */
    private void updateNoticesLabel() {
        if (noticeWarningButton.isVisible() || noticeInfoButton.isVisible()) {
            String text = getUnreadNoticesText();
            if (text != null) {
                upperMainTextActionLabel.setText(text);
            }
        }
    }

    /** @return "1 notification" / "3 notifications", or {@code null} without unread notices. */
    private String getUnreadNoticesText() {
        int unreadCount = (Integer) getController().getUIController().getApplicationModel().getNoticesModel()
            .getUnreadNoticesCountVM().getValue();
        if (unreadCount <= 0) {
            return null;
        }
        return unreadCount == 1
            ? Translation.get("main_frame.unread_notices.single.text")
            : Translation.get("main_frame.unread_notices.plural.text", String.valueOf(unreadCount));
    }

    /**
     * Asks user about exit behavior of the program when the program is used for
     * the first time
     */
    private void handleExitFirstRequest() {
        boolean askForQuitOnX = PreferencesEntry.ASK_FOR_QUIT_ON_X
            .getValueBoolean(getController());
        if (askForQuitOnX) {
            // Prompt for personal message.
            String[] options = {
                Translation
                    .get("dialog.ask_for_quit_on_x.Minimize_button"),
                Translation
                    .get("dialog.ask_for_quit_on_x.Exit_button")};

            NeverAskAgainResponse response = DialogFactory.genericDialog(
                getController(),
                Translation.get("dialog.ask_for_quit_on_x.title"),
                Translation.get("dialog.ask_for_quit_on_x.text"),
                options, 0, GenericDialogType.QUESTION,
                Translation.get("general.neverAskAgain"));

            if (response.getButtonIndex() == 1) { // == Exit
                PreferencesEntry.QUIT_ON_X.setValue(getController(), true);
            } else {
                PreferencesEntry.QUIT_ON_X.setValue(getController(), false);
            }

            if (response.isNeverAskAgain()) {
                // don't ask me again
                PreferencesEntry.ASK_FOR_QUIT_ON_X.setValue(getController(),
                    false);
            }
        }
    }

    /**
     * Theme-aware styling for the online-storage usage bar: a light grey/white fill on a subtle track, taller and
     * with rounded ends (FlatLaf largeHeight).
     */
    private void styleUsageBar() {
        if (usagePB == null) {
            return;
        }
        boolean dark = LookAndFeelSupport.isDarkMode();
        usagePB.putClientProperty("JProgressBar.largeHeight", Boolean.TRUE);
        usagePB.setBorderPainted(false);
        usagePB.setStringPainted(false);
        // PFC-3643: keep the storage bar at its previous ~100dlu length. The text
        // column was widened to 160dlu (for the name/status), which would otherwise
        // stretch the bar across the whole width.
        int barWidth = com.jgoodies.forms.layout.Sizes
            .dialogUnitXAsPixel(100, usagePB);
        usagePB.setPreferredSize(new java.awt.Dimension(barWidth, 14));
        usagePB.setMaximumSize(new java.awt.Dimension(barWidth, 14));
        // Fill: light grey (light mode) / near-white (dark mode).
        java.awt.Color fill = dark
            ? new java.awt.Color(0xE6E6E6) : new java.awt.Color(0xB8B8B8);
        // Track: subtle, slightly lighter/darker than the surrounding surface.
        java.awt.Color track = dark
            ? new java.awt.Color(0x4A4A4A) : new java.awt.Color(0xEAEAEA);
        usagePB.setForeground(fill);
        usagePB.setBackground(track);
    }

    /**
     * Initializes all ui components
     */
    private void initComponents() {
        uiComponent = new JFrame();
        uiComponent.setTransferHandler(new MyTransferHandler());
        uiComponent.addWindowFocusListener(new MyWindowFocusListener());
        uiComponent.setIconImage(Icons.getImageById(Icons.SMALL_LOGO));
        uiComponent.setBackground(Color.white);

        BaseAction mySetupAction = new MySetupAction(getController());
        if (ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
            .getValueBoolean(getController()))
        {
            mySetupAction.allowWith(FolderCreatePermission.INSTANCE);
        }

        myOpenFoldersBaseAction = new MyOpenFoldersBaseAction(getController());
        myOpenFoldersBaseAction.setEnabled(PreferencesEntry.SHOW_BROWSE
            .getValueBoolean(getController()));
        allInSyncButton = new JButtonMini(myOpenFoldersBaseAction);
        allInSyncButton.setIcon(Icons.getSyncCompleteIcon(STATUS_GLYPH_SIZE));
        allInSyncButton.setText(null);

        pauseButton = new JButtonMini(new MyPauseResumeAction(getController()));
        // The status shows the state (paused: || ), the bottom tray's "Resume" button the action.
        pauseButton.setIcon(Icons.getStatusGlyph(Icons.PAUSE, STATUS_GLYPH_SIZE));
        pauseButton.setText(null);

        syncingButton = new SyncIconButtonMini(getController());
        syncingButton.setSpinnerSize(STATUS_GLYPH_SIZE);
        syncingButton.addActionListener(myOpenFoldersBaseAction);
        syncingButton.setVisible(false);

        setupButton = new JButtonMini(mySetupAction);
        setupButton.setIcon(Icons.getStatusGlyph(Icons.ACTION_ARROW, STATUS_GLYPH_SIZE));
        setupButton.setText(null);

        notConnectedLoggedInLabel = new JLabel(Icons.getStatusGlyph(Icons.STATUS_WAITING, STATUS_GLYPH_SIZE));

        MyShowNoticesAction myShowNoticesAction = new MyShowNoticesAction(getController());
        noticeWarningButton = new JButtonMini(myShowNoticesAction);
        noticeWarningButton.setIcon(Icons.getStatusGlyph(Icons.WARNING, STATUS_GLYPH_SIZE));
        noticeWarningButton.setText(null);

        noticeInfoButton = new JButtonMini(myShowNoticesAction);
        noticeInfoButton.setIcon(Icons.getStatusGlyph(Icons.INFORMATION, STATUS_GLYPH_SIZE));
        noticeInfoButton.setText(null);

        upperMainTextActionLabel = new ActionLabel(getController(),
            new AbstractAction() {
                public void actionPerformed(ActionEvent e) {
                    handleSyncTextClick();
                }
            });

        upperMainTextActionLabel.setNeverUnderline(true);

        if (!ConfigurationEntry.SECURITY_PERMISSIONS_STRICT
            .getValueBoolean(getController())
            || getController().getOSClient().getAccount()
                .hasPermission(FolderCreatePermission.INSTANCE))
        {
            setupLabel = new ActionLabel(getController(), mySetupAction);
        }

        // PFC-3643: the account name always opens the in-client login panel (see openLoginPanel), so credentials
        // can be re-entered after a password change; the avatar/logo/bar link to the web account (see openAccount).
        loginActionLabel = new ActionLabel(getController(), new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                openLoginPanel(e);
            }
        });

        // PFC-3643: the avatar, logo and storage bar link to the web account (see openAccount).
        MouseListener accountLoginOpener = new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                // Left-click only, so a right-click (avatar context menu) does not also open the web account.
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 1) {
                    openAccount(null, true);
                }
            }
        };

        noStorageText = SimpleComponentFactory.createLabel(Translation.get("main_frame.no_quota"));
        noStorageText.addMouseListener(accountLoginOpener);
        noStorageText.setVisible(false);

        usagePB = new JProgressBar();
        usagePB.addMouseListener(accountLoginOpener);
        styleUsageBar();

        // PFC-3643: account header avatar (initials until the server image loads).
        avatarLabel = new AvatarLabel(STATUS_GLYPH_SIZE);
        avatarLabel.setToolTipText(Translation.get("main_frame.avatar.tip"));
        avatarLabel.addMouseListener(accountLoginOpener);
        // The picture is changed on the web; Enter / Space open the account there.
        InputMap avatarKeys = avatarLabel.getInputMap(JComponent.WHEN_FOCUSED);
        avatarKeys.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "avatarOpen");
        avatarKeys.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "avatarOpen");
        avatarLabel.getActionMap().put("avatarOpen", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                openAccount(e, true);
            }
        });

        // PFC-3643: account header - a plain (non-bold) account name. No explicit
        // font size so it inherits the 13px defaultFont, matching the folder names
        // and the sync-status header.
        loginActionLabel.setNeverUnderline(true);

        createFolderActionLabel = new ActionLabel(getController(),
                getApplicationModel().getActionModel().getNewFolderAction());
        pauseResumeActionLabel = new ActionLabel(getController(),
            new MyPauseResumeAction(getController()));
        configurationActionLabel = new ActionLabel(getController(),
            new MyOpenPreferencesAction(getController()));

        // add window listener, checks if exit is needed on pressing X
        MyWindowListener myWindowListener = new MyWindowListener();
        uiComponent.addWindowListener(myWindowListener);
        uiComponent.addWindowStateListener(myWindowListener);

        split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        split.setOneTouchExpandable(false);

        // everything is decided in window listener
        uiComponent
            .setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);

        logoLabel = new JLabel();
        logoLabel.setIcon(Icons.getIconById(Icons.LOGO400UI));
        logoLabel.setHorizontalAlignment(SwingConstants.LEFT);
        // PFC-3652: indent the brand logo by the same 5dlu as the avatar column in
        // createLeftMiniPanel, so the logo's left edge lines up with the avatar circle
        // and the account/status text below it instead of hugging the window edge.
        logoLabel.setBorder(Borders.createEmptyBorder("0, 5dlu, 0, 0"));

        MyMouseWindowDragListener logoMouseListener = new MyMouseWindowDragListener();
        logoLabel.addMouseListener(logoMouseListener);
        logoLabel.addMouseMotionListener(logoMouseListener);
        // PFC-3643: the logo links to the server's web portal (a plain click; dragging the window still works).
        logoLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 1 && client.hasWebURL()) {
                    BrowserLauncher.open(getController(), () -> client.getWebURL());
                }
            }
        });

        centralPanel = new JPanel(new BorderLayout(0, 0));

        mainTabbedPane = new MainTabbedPane(getController());

        updateTitle();

        // PFC-3643: monochrome black X (matches the toolbar action icons) instead
        // of the old red clear-filter glyph.
        inlineInfoCloseButton = new JButton3Icons(
            ActionIcons.get(ActionIcons.Type.CLOSE, 14),
            ActionIcons.get(ActionIcons.Type.CLOSE, 14),
            ActionIcons.get(ActionIcons.Type.CLOSE, 14));
        inlineInfoCloseButton.setToolTipText(Translation
            .get("main_frame.inline_info_close.tip"));
        inlineInfoCloseButton
            .addActionListener(new MyInlineCloseInfoActionListener());
        inlineInfoCloseButton.setContentAreaFilled(false);
        // PFC-3643: highlight the X red on hover, like the native window close button.
        // The CLOSE glyph is drawn in the component foreground, so recolouring the
        // button foreground recolours the X.
        inlineInfoCloseButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                inlineInfoCloseButton.setForeground(new java.awt.Color(0xE81123));
            }

            @Override
            public void mouseExited(MouseEvent e) {
                inlineInfoCloseButton.setForeground(null);
            }
        });

        inlineInfoLabel = new JLabel();

        configurePauseResumeLink();

        client = getApplicationModel().getServerClientModel().getClient();
        client.addListener(new MyServerClientListener());

        // Start listening to notice changes.
        getController().getUIController().getApplicationModel()
            .getNoticesModel().getAllNoticesCountVM()
            .addValueChangeListener(new PropertyChangeListener() {
                public void propertyChange(PropertyChangeEvent evt) {
                    updateNoticesLabel();
                }
            });

        getController().getUIController().getApplicationModel()
            .getNoticesModel().getUnreadNoticesCountVM()
            .addValueChangeListener(new PropertyChangeListener() {
                public void propertyChange(PropertyChangeEvent evt) {
                    updateNoticesLabel();
                }
            });

        getController().getUIController().getApplicationModel().addSyncStatusListener(new SyncStatusListener() {
                public void syncStatusChanged(final SyncStatusEvent event) {
                    mainStatusUpdater.schedule(new Runnable() {
                        public void run() {
                            updateMainStatus(event);
                        }
                    });
                }

                public boolean fireInEventDispatchThread() {
                    return true;
                }
            });

        getController().addPausedModeListener(new MyPausedModeListener());
    }

    /**
     * The account name always opens the in-client login panel. Re-login after a password change needs the client's
     * own login - the web {@code /myaccount} (reached via the avatar/logo/storage bar) cannot re-authenticate the
     * client. Falls back to license activation while the node is not started yet, as {@link #openAccount} does.
     */
    private void openLoginPanel(ActionEvent e) {
        if (getController().getNodeManager().isStarted()
            || getApplicationModel().getLicenseModel().getActivationAction() == null)
        {
            PFWizard.openLoginWizard(getController(), client);
        } else {
            getApplicationModel().getLicenseModel().getActivationAction().actionPerformed(e);
        }
    }

    /**
     * PFC-3643: account header click for the avatar/logo/storage bar. Not logged in: license activation or the
     * login wizard. Space exceeded: the storage notice. Otherwise the account on the web (pre-authenticated,
     * {@code /myaccount}) if web login is allowed; the pure web links ({@code webOnly}) do nothing when it is not.
     */
    private void openAccount(ActionEvent e, boolean webOnly) {
        if (client.isLoggedIn()) {
            AccountDetails ad = client.getAccountDetails();
            if (ad != null && ad.isSpaceExceededOrDisabled()) {
                getController().getIOProvider().startIO(CloudStorageNotice.full().getPayload(getController()));
                return;
            }
            if (client.supportsWebLogin()) {
                BrowserLauncher.open(getController(), () -> client.getWebURL(Constants.MY_ACCOUNT_URI, true));
                return;
            }
            if (webOnly) {
                return;
            }
        }
        if (getController().getNodeManager().isStarted()
            || getApplicationModel().getLicenseModel().getActivationAction() == null)
        {
            PFWizard.openLoginWizard(getController(), client);
        } else {
            getApplicationModel().getLicenseModel().getActivationAction().actionPerformed(e);
        }
    }

    /** PFC-3643: hand cursor on the logo, avatar and storage bar only where a click opens something. */
    private void updateAccountLinks() {
        Cursor hand = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR);
        boolean linked = !client.isLoggedIn() || client.supportsWebLogin();
        Cursor cursor = linked ? hand : Cursor.getDefaultCursor();
        logoLabel.setCursor(client.hasWebURL() ? hand : Cursor.getDefaultCursor());
        avatarLabel.setCursor(cursor);
        usagePB.setCursor(cursor);
        noStorageText.setCursor(cursor);
    }

    /**
     * PFC-3643: loads the avatar of the logged in account once per account OID. Skipped while the same account is
     * loaded, being loaded or failed; another account or a logout resets it, a disconnect keeps it.
     */
    private void updateAvatar() {
        if (!client.isLoggedIn() && StringUtils.isNotBlank(client.getUsername())) {
            return;
        }
        AccountInfo aInfo = client.isLoggedIn() ? client.getAccountInfo() : null;
        String oid = aInfo != null ? aInfo.getOID() : null;
        if (java.util.Objects.equals(oid, avatarOID)) {
            return;
        }
        avatarOID = oid;
        avatarLabel.clearAvatar();
        if (oid != null) {
            loadAvatar(aInfo);
        } else {
            avatarLabel.setName(null);
        }
    }

    private void loadAvatar(AccountInfo aInfo) {
        String oid = aInfo.getOID();
        try {
            getController().getThreadPool().execute(() -> {
                try {
                    BufferedImage img = client.loadAvatar(aInfo);
                    if (img != null) {
                        UIUtil.invokeLaterInEDT(() -> {
                            // Ignore a stale result after an account switch.
                            if (oid.equals(avatarOID)) {
                                avatarLabel.setAvatar(img);
                            }
                        });
                    }
                } catch (Exception e) {
                    logFine(aInfo + ": Avatar not loaded. " + e);
                }
            });
        } catch (RejectedExecutionException e) {
            logFine(aInfo + ": Avatar not loaded, shutting down");
        }
    }

    private void handleSyncTextClick() {
        // Not logged in ("Logging in...", "Login failed", "Connecting..."): the click opens the login (or activation).
        if (!client.isLoggedIn()) {
            openAccount(null, false);
            return;
        }
        if (noticeWarningButton.isVisible() || noticeInfoButton.isVisible()) {
            setFrameMode(FrameMode.NORMAL);

            int unreadNoticesCount = (Integer) getController().getUIController()
                .getApplicationModel().getNoticesModel()
                .getUnreadNoticesCountVM().getValue();

            if (unreadNoticesCount > 0) {
                getController().getUIController().openNoticesCard();
            } else {
                for (Folder folder : getController().getFolderRepository()
                    .getFolders())
                {
                    if (folder.getProblems().size() > 0) {
                        getController().getUIController()
                            .openProblemsInformation(folder.getInfo());
                        break;
                    }
                }
            }
        } else if (myOpenFoldersBaseAction != null
            && myOpenFoldersBaseAction.isEnabled())
        {
            // PFC-3643: with no pending notices/problems, the sync-status text
            // ("All folders synchronized") acts as the Explore hyperlink and
            // opens the PowerFolders base directory - same action as the former
            // tray Explore icon and the sync-status glyph.
            myOpenFoldersBaseAction.actionPerformed(null);
        }
    }

    private void updateMainStatus(SyncStatusEvent event) {

        SyncingModel folderRepositoryModel = getUIController()
            .getApplicationModel().getSyncingModel();
        boolean notStartedOrNoFolders = event.equals(SyncStatusEvent.NOT_STARTED)
            || event.equals(SyncStatusEvent.NO_FOLDERS);
        boolean showSetupLabel = getController().getOSClient()
            .isAllowedToCreateFolders() && setupLabel != null;

        // Set visibility of buttons and labels.
        pauseButton.setVisible(event.equals(SyncStatusEvent.PAUSED));
        if (showSetupLabel) {
            setupLabel.setVisible(notStartedOrNoFolders);

        }
        setupButton.setEnabled(getController().getOSClient()
            .isAllowedToCreateFolders());
        // PFC-3643: the same symbol as the tray icon (StatusGlyph); the buttons carry the clicks.
        StatusGlyph glyph = StatusGlyph.of(event, client);
        boolean spinning = glyph == StatusGlyph.SYNCING;
        setupButton.setVisible(glyph == StatusGlyph.SETUP);
        allInSyncButton.setVisible(glyph == StatusGlyph.SYNCED);
        syncingButton.setVisible(spinning);
        syncingButton.spin(spinning);
        noticeWarningButton.setVisible(event.equals(SyncStatusEvent.WARNING));
        noticeInfoButton.setVisible(glyph == StatusGlyph.INFORMATION);
        // Logged in before, now offline (waiting) or the login failed (warning): no click action.
        boolean offline = glyph == StatusGlyph.WAITING
            || (glyph == StatusGlyph.WARNING && !event.equals(SyncStatusEvent.WARNING));
        if (offline) {
            notConnectedLoggedInLabel.setIcon(Icons.getStatusGlyph(
                glyph == StatusGlyph.WAITING ? Icons.STATUS_WAITING : Icons.WARNING, STATUS_GLYPH_SIZE));
        }
        notConnectedLoggedInLabel.setVisible(offline);

        // Default sync date.
        Date syncDate = folderRepositoryModel.getLastSyncDate();

        // Upper text / setup text stuff.
        double overallSyncPercentage = folderRepositoryModel
            .getOverallSyncPercentage();
        String upperText = " ";
        String setupText = " ";

        if (event.equals(SyncStatusEvent.PAUSED)) {
            String pausedTemp = overallSyncPercentage >= 0
                && overallSyncPercentage < 99.5d ? Format
                .formatDecimal(overallSyncPercentage) + '%' : "";
            upperText = Translation.get("main_frame.paused",
                pausedTemp);
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.NOT_STARTED)) {
            upperText = Translation.get("main_frame.not_running");
            setupText = Translation.get("main_frame.activate_now");
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.NO_FOLDERS)) {
            if(getController().getOSClient().getAccount().getFolders().isEmpty()){
                upperText = Translation.get("folders_tab.no_folders_found");
            } else {
                upperText = Translation.get("main_frame.no_folders");
            }
            setupText = getApplicationModel().getActionModel()
                .getNewFolderAction().getName();
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.SYNCING)
            || event.equals(SyncStatusEvent.SYNC_INCOMPLETE))
        {
            syncDate = folderRepositoryModel.getEstimatedSyncDate();
            boolean percentKnown = overallSyncPercentage >= 0 && overallSyncPercentage < 99.5d;
            String syncingTemp = percentKnown ? Format.formatDecimal(overallSyncPercentage) + '%' : "...";
            upperText = Translation.get("main_frame.syncing",
                syncingTemp);
            // With an ETA between 1 s and 6 h it replaces "Synchronizing", e.g. "87% · 15 minutes remaining".
            if (syncDate != null) {
                long remaining = syncDate.getTime() - System.currentTimeMillis();
                if (remaining > 1000L && remaining < 6L * 3600L * 1000L) {
                    String duration = Format.formatDeltaTime(remaining);
                    String pattern = Translation.get("main_frame.sync_remaining");
                    if (!pattern.startsWith("{0}") && !duration.isEmpty()) {
                        // Mid-sentence ("noch weniger als eine Minute"): no capital first letter.
                        duration = Character.toLowerCase(duration.charAt(0)) + duration.substring(1);
                    }
                    String eta = Translation.get("main_frame.sync_remaining", duration);
                    if (percentKnown) {
                        upperText = syncingTemp + " · " + eta;
                    } else {
                        upperText = eta.isEmpty() ? eta : Character.toUpperCase(eta.charAt(0)) + eta.substring(1);
                    }
                }
            }
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.SYNCHRONIZED)) {
            upperText = Translation.get("main_frame.in_sync");
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.NOT_CONNECTED)) {
            upperText = Translation.get("main_frame.connecting.text");
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.LOGGING_IN) || !client.isLoginExecuted()) {
            upperText = Translation.get("main_frame.logging_in.text");
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.NOT_LOGGED_IN)) {
            upperText = Translation.get("main_frame.log_in_failed.text");
            upperMainTextActionLabel.setNeverUnderline(true);
        } else if (event.equals(SyncStatusEvent.WARNING)) {
            String notices = getUnreadNoticesText();
            upperText = notices != null ? notices : Translation.get("main_frame.warning_notice.text");
            upperMainTextActionLabel.setNeverUnderline(false);
        } else if (event.equals(SyncStatusEvent.INFORMATION)) {
            String notices = getUnreadNoticesText();
            upperText = notices != null ? notices : Translation.get("main_frame.info_notice.text");
            upperMainTextActionLabel.setNeverUnderline(false);
        } else {
            logSevere("Not handling all sync states: " + event);
            upperMainTextActionLabel.setNeverUnderline(true);
        }

        upperMainTextActionLabel.setText(upperText);
        if (showSetupLabel) {
            setupLabel.setText(setupText);
            setupLabel.setVisible(notStartedOrNoFolders);
        }

        // Lower text - sync date stuff.
        String lowerText = " ";
        if (syncDate != null) {
            // If ETA sync > 3 days: no text.
            if (!DateUtil.isDateMoreThanNDaysInFuture(syncDate, 3)) {
                String date = Format.formatDateShort(syncDate);
                boolean inFuture = syncDate.after(new Date());
                if (inFuture) {
                    // If ETA sync > 20 hours show text: "Estimated sync: in X days"
                    // If ETA sync > 45 minutes show text: "Estimated sync: in X hours"
                    // If ETA sync < 45 minutes show text: "Estimated sync: in X minutes"
                    if (DateUtil.isDateMoreThanNHoursInFuture(syncDate, 20)) {
                        int days = DateUtil.getDaysInFuture(syncDate);
                        if (days <= 1) {
                        lowerText = Translation.get(
                                "main_frame.sync_eta_one_day");
                        } else {
                            lowerText = Translation.get(
                                    "main_frame.sync_eta_days", String.valueOf(
                                            days));
                        }
                    } else if (DateUtil.isDateMoreThanNMinutesInFuture(syncDate,
                            45)) {
                        int hours = DateUtil.getHoursInFuture(syncDate);
                        if (hours <= 1) {
                        lowerText = Translation.get(
                                "main_frame.sync_eta_one_hour");
                        } else {
                            lowerText = Translation.get(
                                    "main_frame.sync_eta_hours", String.valueOf(
                                            hours));
                        }
                    } else {
                        int minutes = DateUtil.getMinutesInFuture(syncDate);
                        if (minutes <= 1) {
                        lowerText = Translation.get(
                                "main_frame.sync_eta_one_minute");
                        } else {
                            lowerText = Translation.get(
                                "main_frame.sync_eta_minutes",
                                String.valueOf(minutes));
                        }
                    }
                } else {
                    lowerText = Translation.get(
                        "main_frame.last_synced", date);
                }
            }
        }
        // "Last check" / ETA only as tooltip of the status text.
        boolean noTooltip = notStartedOrNoFolders || StringUtils.isBlank(lowerText);
        upperMainTextActionLabel.setToolTipText(noTooltip ? null : lowerText);
    }

    /**
     * Updates the title
     */
    public void updateTitle() {
        String appName = Translation.get("general.application.name");
        // Unbranded/missing translation ("- key -") falls back to the product name.
        if (StringUtils.isEmpty(appName) || appName.startsWith("- ")) {
            appName = "PowerFolder";
        }
        // PFC-3652: the app name only - the taskbar, Alt-Tab and screen readers know a client by this title.
        uiComponent.setTitle(appName);
    }

    /**
     * @return the ui panel of the mainframe.
     */
    public JFrame getUIComponent() {
        return uiComponent;
    }

    /**
     * Add a change listener to the main tabbed pane selection.
     *
     * @param l
     */
    public void addTabbedPaneChangeListener(ChangeListener l) {
        mainTabbedPane.addTabbedPaneChangeListener(l);
    }

    /**
     * Remove a change listener from the main tabbed pane.
     *
     * @param l
     */
    public void removeTabbedPaneChangeListener(ChangeListener l) {
        mainTabbedPane.removeTabbedPaneChangeListener(l);
    }

    /**
     * Stores all current window values.
     */
    public void storeValues() {
        // Store main window preferences
        Controller controller = getController();

        if (isMaximized()) {
            PreferencesEntry.MAIN_FRAME_MAXIMIZED.setValue(controller, true);
        } else {
            PreferencesEntry.MAIN_FRAME_MAXIMIZED.setValue(controller, false);
        }
    }

    /**
     * @return true, if application is currently minimized
     */
    public boolean isIconified() {
        return (uiComponent.getExtendedState() & Frame.ICONIFIED) != 0;
    }

    /**
     * @return true, if application is currently minimized
     */
    public boolean isMaximized() {
        return (uiComponent.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0;
    }

    /**
     * Whether the window currently fills (roughly) the whole screen - either via
     * the app's own maximize ({@link Frame#MAXIMIZED_BOTH}) or the native macOS
     * green "zoom" button. The native zoom does NOT go through
     * {@link #setFrameMode(FrameMode)}, so {@code frameMode} stays
     * {@code NORMAL} and {@link #isMaximized()} may not report it. Used to avoid
     * force-resizing a window the OS is keeping maximized (which left an
     * unpainted black area on macOS).
     *
     * @return true if the window effectively occupies the whole usable screen.
     */
    private boolean isEffectivelyMaximized() {
        if (isMaximized()) {
            return true;
        }
        GraphicsConfiguration gc = uiComponent.getGraphicsConfiguration();
        if (gc == null) {
            return false;
        }
        Rectangle screen = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        int usableW = screen.width - insets.left - insets.right;
        int usableH = screen.height - insets.top - insets.bottom;
        Dimension size = uiComponent.getSize();
        // Small tolerance for window shadows / rounding.
        return size.width >= usableW - 20 && size.height >= usableH - 20;
    }

    /**
     * Determine if application is currently minimized or hidden (for example,
     * in the systray)
     *
     * @return true, if application is currently minimized or hidden
     */
    public boolean isIconifiedOrHidden() {
        return isIconified() || !uiComponent.isVisible();
    }

    /**
     * For non-experts, if they log in
     * and only have online folders and no local folders,
     * and if the user has not already changed the frame state manually
     * then change from compact to normal,
     * helping the user to see the online folders
     * so they can do something about it.
     */
    private void showOSFolderList() {
        if (frameStateSet.get()) {
            return;
        }
        if (PreferencesEntry.EXPERT_MODE.getValueBoolean(getController())) {
            return;
        }
        if (!getController().getFolderRepository().getFolders().isEmpty()) {
            return;
        }
        if (client.getAccountFolders().isEmpty()) {
            return;
        }
        if (frameMode == FrameMode.COMPACT) {
            setFrameMode(FrameMode.NORMAL);
        }
    }

    /**
     * @return the selected main tab index.
     */
    public int getSelectedMainTabIndex() {
        return mainTabbedPane.getSelectedTabIndex();
    }

    /**
     * Shows the folders tab.
     */
    public void showFoldersTab() {
        mainTabbedPane.setActiveTab(MainTabbedPane.FOLDERS_INDEX);
    }

    public void showInlineInfoPanel(JPanel panel, String title) {
        // Fix Synthetica maximization, otherwise it covers the task bar.
        // See http://www.javasoft.de/jsf/public/products/synthetica/faq#q13
        RootPaneUI ui = uiComponent.getRootPane().getUI();
        if (ui instanceof SyntheticaRootPaneUI) {
            ((SyntheticaRootPaneUI) ui).setMaximizedBounds(uiComponent);
        }

        inlineInfoPanel = panel;
        inlineInfoLabel.setText(title);

        configureInlineInfo();
    }

    private void closeInlineInfoPanel() {
        inlineInfoPanel = null;
        configureInlineInfo();
    }

    public boolean isShowingInfoInline() {
        return inlineInfoPanel != null;
    }

    private void configureInlineInfo() {
        boolean displaying = isShowingInfoInline();
        inlineInfoCloseButton.setVisible(displaying);

        if (displaying) {

            centralPanel.removeAll();
            split.setLeftComponent(mainTabbedPane.getUIComponent());
            // PFC-3643: overlay the title + close X at the TOP-RIGHT of the card (via a
            // JLayeredPane), so they sit on the same row as the card's own controls
            // (Downloads/Uploads tabs, CPU dump) with the X flush at the right edge -
            // the native window-X column - instead of on a separate row above.
            final JPanel overlay = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 2));
            overlay.setOpaque(false);
            overlay.add(inlineInfoLabel);
            overlay.add(inlineInfoCloseButton);
            final JPanel card = inlineInfoPanel;
            final JLayeredPane layered = new JLayeredPane();
            layered.setLayout(null);
            layered.add(card, JLayeredPane.DEFAULT_LAYER);
            layered.add(overlay, JLayeredPane.PALETTE_LAYER);
            layered.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override
                public void componentResized(java.awt.event.ComponentEvent e) {
                    int w = layered.getWidth();
                    int h = layered.getHeight();
                    card.setBounds(0, 0, w, h);
                    java.awt.Dimension d = overlay.getPreferredSize();
                    overlay.setBounds(Math.max(0, w - d.width), 0, d.width, d.height);
                    card.revalidate();
                }
            });
            split.setRightComponent(layered);

            centralPanel.add(split, BorderLayout.CENTER);

        } else {
            // Split pane place holders
            split.setLeftComponent(new JPanel());
            split.setRightComponent(new JPanel());

            centralPanel.removeAll();
            centralPanel.add(mainTabbedPane.getUIComponent(),
                BorderLayout.CENTER);
            inlineInfoPanel = null;
            inlineInfoLabel.setText("");
        }
        // Only shrink to the normal docked size when the window is genuinely in
        // NORMAL mode. On macOS the native title bar's green "zoom" button
        // maximizes the window WITHOUT going through setFrameMode(), so frameMode
        // stays NORMAL; resizing to 1100x600 here while the OS keeps the window
        // full-screen left the exposed surface unpainted (a black area, cleared
        // only by minimizing/restoring). Guard against that with the effective
        // maximized check.
        if (frameMode == FrameMode.NORMAL && !isEffectivelyMaximized()) {
            configureNormalSize();
        }
        // Re-layout and repaint the swapped-in central panel. When we do NOT
        // resize (e.g. the window is maximized natively) the new panel would
        // otherwise not be laid out/painted, leaving the black area described
        // above.
        centralPanel.revalidate();
        centralPanel.repaint();
    }

    /**
     * Source:
     * http://stackoverflow.com/questions/309023/howto-bring-a-java-window-to-the-front
     */
    public void toFront() {
        uiComponent.setVisible(true);
        int state = uiComponent.getExtendedState();
        state &= ~Frame.ICONIFIED;
        uiComponent.setExtendedState(state);
        uiComponent.toFront();
        uiComponent.requestFocus();
    }

    private void doCloseOperation() {
        if (OSUtil.isSystraySupported()) {
            if (PreferencesEntry.EXPERT_MODE.getValueBoolean(getController())) {
                handleExitFirstRequest();
            }
            boolean quitOnX = PreferencesEntry.QUIT_ON_X
                .getValueBoolean(getController());
            if (quitOnX) {
                exitProgram();
            } else {
                getUIController().hideChildPanels();
                uiComponent.setVisible(false);
            }
        } else {
            // Quit if systray is not Supported by OS.
            exitProgram();
        }
    }

    /**
     * Shuts down the program
     */
    private void exitProgram() {
        if (getUIController().isShutdownAllowed()) {
            uiComponent.setVisible(false);
            uiComponent.dispose();
            new Thread("Close PowerFolder Thread") {
                @Override
                public void run() {
                    getController().exit(0);
                }
            }.start();
        }
    }

    // ////////////////
    // Inner Classes //
    // ////////////////

    private class MyWindowFocusListener implements WindowFocusListener {
        public void windowGainedFocus(WindowEvent e) {
            getUIController().setActiveFrame(UIController.MAIN_FRAME_ID);
        }

        public void windowLostFocus(WindowEvent e) {
            // Nothing to do here.
        }
    }

    private class MyWindowListener extends WindowAdapter {

        public void windowClosing(WindowEvent e) {
            doCloseOperation();
        }

        /**
         * Hide other frames when main frame gets minimized.
         *
         * @param e
         */
        public void windowIconified(WindowEvent e) {

            /** PFC-2914: Currently plasma (KDE's window manager) lacks proper support for java
             *            tray handling, so hiding all windows on iconification makes it impossible
             *            to get the window back.
             */
            if(LinuxUtil.isNotKDE()) {
//                getUIController().hideChildPanels();
//                if (OSUtil.isSystraySupported()) {
//                    //uiComponent.setVisible(false);
//                }
            }
        }
    }

    private class MyFolderRepositoryListener extends FolderRepositoryAdapter {

        // If showing the inline panel and the folder has been removed,
        // close the inline panel.
        public void folderRemoved(FolderRepositoryEvent e) {
            if (isShowingInfoInline()) {
                closeInlineInfoPanel();
            }
        }

        public void folderMoved(FolderRepositoryEvent e) {
            if (isShowingInfoInline()) {
                closeInlineInfoPanel();
            }
        }

        public boolean fireInEventDispatchThread() {
            return true;
        }
    }

    private void configurePauseResumeLink() {
        if (getController().isPaused()) {
            pauseResumeActionLabel.setText(Translation
                .get("action_resume_sync.name"));
            pauseResumeActionLabel.setToolTipText(Translation
                .get("action_resume_sync.description"));
            // PFC-3643: paused -> the action resumes, so show a play glyph.
            pauseResumeActionLabel.setIcon(
                ActionIcons.get(ActionIcons.Type.PLAY, MENU_ICON_SIZE));
        } else {
            pauseResumeActionLabel.setText(Translation
                .get("action_pause_sync.name"));
            pauseResumeActionLabel.setToolTipText(Translation
                .get("action_pause_sync.description"));
            pauseResumeActionLabel.setIcon(
                ActionIcons.get(ActionIcons.Type.PAUSE, MENU_ICON_SIZE));
        }
    }

    private void updateOnlineStorageDetails() {
        osStatusUpdater.schedule(new Runnable() {
            public void run() {
                updateOnlineStorageDetails0();
            }
        });
    }

    private void updateOnlineStorageDetails0() {
        double percentageUsed = 0;
        long totalStorage = 0;
        long spaceUsed = 0;
        boolean ownStorage = true;
        if (StringUtils.isBlank(client.getUsername())) {
            loginActionLabel.setText(Translation
                .get("main_frame.account_not_set.text"));
        } else if (client.isPasswordRequired() && client.isPasswordEmpty()) {
            loginActionLabel.setText(Translation
                .get("main_frame.password_required.text"));
        } else if (client.isConnected()) {
            if (client.isLoggedIn()) {
                String text = "";

                AccountDetails ad = client.getAccountDetails();

                if (ad.getAccount().hasOwnStorage()) {
                    totalStorage = ad.getAccount().getOSSubscription().getStorageSize();
                    spaceUsed = ad.getSpaceUsed();
                    percentageUsed = 100.0d * (double) spaceUsed / (double) totalStorage;
                    percentageUsed = Math.max(0.0d, percentageUsed);
                    percentageUsed = Math.min(100.0d, percentageUsed);
                    if (ad.isSpaceExceededOrDisabled()) {
                        text = Translation.get("main_frame.storage_subscription_disabled.text");
                    }
                } else {
                    ownStorage = false;
                }

                String s = ad.getAccount().getDisplayName();
                if (text.isBlank() && isNotBlank(s)) {
                    text = s;
                }
                loginActionLabel.setText(text);
                // PFC-3643: account header avatar - initials now, the image once per account.
                avatarLabel.setName(ad.getAccount().getDisplayName());
            } else if (client.isLoggingIn() || !client.isLoginExecuted()) {
                // loginActionLabel.setText(Translation
                // .getTranslation("main_frame.logging_in.text"));
                loginActionLabel.setText(" ");
            } else {
                // Not logged in and not logging in? Looks like it has failed.
                loginActionLabel.setText(Translation
                    .get("main_frame.log_in_failed.text_click"));
                if (!PFWizard.isWizardOpen() && client.isPasswordRequired()) {
                    getController().getUIController().getApplicationModel().getNoticesModel().handleNotice(new SimpleNotificationNotice(Translation.get("main_frame.log_in_failed.text"), Translation.get("exp.uilock.dialog.error.wronglogin")));
                    PFWizard.openLoginWizard(getController(), client);
                }
            }
        } else {
            // loginActionLabel.setText(Translation
            // .getTranslation("main_frame.connecting.text"));
            loginActionLabel.setText(" ");
        }
        updateAvatar();
        updateAccountLinks();

        // No bar while not logged in (connecting, login failed): there is no quota to show.
        boolean loggedIn = client.isLoggedIn();
        noStorageText.setVisible(loggedIn && !ownStorage);
        usagePB.setVisible(loggedIn && ownStorage);
        usagePB.setValue((int) percentageUsed);
        usagePB.setToolTipText(Format.formatBytesShort(spaceUsed) + " / "
                + Format.formatBytesShort(totalStorage));

    }

    private void setFrameMode(FrameMode frameMode) {

        // Remember that the frame has been set manually.
        frameStateSet.set(true);

        setFrameMode(frameMode, false);
    }

    private void setFrameMode(FrameMode frameMode, boolean init) {
        this.frameMode = frameMode;
        // PFC-2417:
        centralPanel.setVisible(true);
        switch (frameMode) {
            case MAXIMIZED :
                // http://www.javasoft.de/synthetica/faq/#general-7
                if (uiComponent.getRootPane().getUI() instanceof SyntheticaRootPaneUI)
                {
                    ((SyntheticaRootPaneUI) uiComponent.getRootPane().getUI())
                        .setMaximizedBounds(uiComponent);
                }
                uiComponent.setExtendedState(Frame.MAXIMIZED_BOTH);
                checkSplitMinWidth();
                break;
            case NORMAL :
                uiComponent.setExtendedState(Frame.NORMAL);
                uiComponent.setResizable(true);


                configureNormalSize();
                UIUtil.invokeLaterInEDT(new Runnable() {
                    public void run() {
                        configureNormalSize();
                    }
                });
                break;
            case COMPACT :
                uiComponent.setExtendedState(Frame.NORMAL);
                // Need to hide the child windows when minimizing.
                if (!init) {
                    hideInlineInfoPanel();
                }
                uiComponent.setSize(uiComponent.getMinimumSize());
                uiComponent.setResizable(false);
                toFront();
                UIUtil.invokeLaterInEDT(new Runnable() {
                    public void run() {
                        uiComponent.setSize(uiComponent.getMinimumSize());
                    }
                });

                // PFC-2417: To hide on startup
                if (init) {
                    centralPanel.setVisible(false);
                }
                break;
            case MINIMIZED :
                uiComponent.setExtendedState(Frame.ICONIFIED);
                break;
        }

    }

    public void hideInlineInfoPanel() {
        closeInlineInfoPanel();
        getUIController().hideChildPanels();
    }

    private void configureNormalSize() {
        int w = isShowingInfoInline()
            ? Constants.DEFAULT_NORMAL_DOCKED_WIDTH
            : (int) uiComponent.getMinimumSize().getWidth();
        int h = Constants.DEFAULT_NORMAL_HEIGHT;
        uiComponent.setSize(w, h);

        // Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
        // int x = (int) ((screenSize.getWidth() - w) / 2.0);
        // int y = (int) ((screenSize.getHeight() - h) / 2.0);
        // uiComponent.setLocation(x, y);
        checkSplitMinWidth();
    }

    /**
     * If showing inline, check that the divider is not too wide.
     */
    private void checkSplitMinWidth() {
        if (isShowingInfoInline()) {
            if (split.getDividerLocation() < MIN_MAIN_TABBED_WIDTH) {
                split.setDividerLocation(MIN_MAIN_TABBED_WIDTH);
            }

            // No clue why this have to be done later.
            // However if not this change does not come thru
            // on the first time the inline component/splitpane is shown.
            UIUtil.invokeLaterInEDT(new Runnable() {
                public void run() {
                    if (split.getDividerLocation() < MIN_MAIN_TABBED_WIDTH) {
                        split.setDividerLocation(MIN_MAIN_TABBED_WIDTH);
                    }
                }
            });
        }
    }

    // ////////////////
    // Inner classes //
    // ////////////////

    private class MyInlineCloseInfoActionListener implements ActionListener {
        public void actionPerformed(ActionEvent e) {
            Object source = e.getSource();
            if (source == inlineInfoCloseButton) {
                closeInlineInfoPanel();
            }
        }
    }

    private static class MyOpenFoldersBaseAction extends BaseAction {

        private MyOpenFoldersBaseAction(Controller controller) {
            super("action_open_folders_base", controller);
        }

        public void actionPerformed(ActionEvent e) {
            if (PreferencesEntry.WEBDAV_ONLY.getValueBoolean(getController())) {
                getUIController().getApplicationModel().openExplorerWebDAVPath();
            } else {
                getUIController().getApplicationModel().openExplorer();
            }
        }
    }

    private class MySetupAction extends BaseAction {

        protected MySetupAction(Controller controller) {
            super(null, controller);
        }

        public void actionPerformed(ActionEvent e) {
            if (!getController().getNodeManager().isStarted()
                && getApplicationModel().getLicenseModel()
                    .getActivationAction() != null)
            {
                getApplicationModel().getLicenseModel().getActivationAction()
                    .actionPerformed(e);
            } else if (getController().getFolderRepository().getFoldersCount() == 0)
            {
                getApplicationModel().getActionModel().getNewFolderAction()
                    .actionPerformed(e);
            }
        }
    }

    private class MyPauseResumeAction extends BaseAction {

        private MyPauseResumeAction(Controller controller) {
            super("action_resume_sync", controller);
        }

        public void actionPerformed(ActionEvent e) {
            getUIController().askToPauseResume();
        }
    }

    private class MyServerClientListener implements ServerClientListener {

        public boolean fireInEventDispatchThread() {
            return true;
        }

        public void accountUpdated(ServerClientEvent event) {
            updateOnlineStorageDetails();
        }

        public void login(ServerClientEvent event) {
            showOSFolderList();
            updateOnlineStorageDetails();
        }

        public void serverConnected(ServerClientEvent event) {
            updateOnlineStorageDetails();
        }

        public void serverDisconnected(ServerClientEvent event) {
            updateOnlineStorageDetails();
        }

        public void nodeServerStatusChanged(ServerClientEvent event) {
            updateOnlineStorageDetails();
        }

        @Override
        public void childClientSpawned(ServerClientEvent event) {
            updateOnlineStorageDetails();
        }
    }

    private class MyShowNoticesAction extends BaseAction {

        MyShowNoticesAction(Controller controller) {
            super("action_show_notices", controller);
        }

        public void actionPerformed(ActionEvent e) {
            if (frameMode == FrameMode.COMPACT) {
                setFrameMode(FrameMode.NORMAL);
            }
            if (getController().getUIController().getApplicationModel()
                .getNoticesModel().getUnreadNoticesCount() > 0)
            {
                getController().getUIController().openNoticesCard();
            } else if (getController().getFolderRepository()
                .getFolderProblemsCount() > 0)
            {
                for (Folder fo : getController().getFolderRepository()
                    .getFolders())
                {
                    if (fo.getProblems().size() > 0) {
                        getController().getUIController()
                            .openProblemsInformation(fo.getInfo());
                        mainTabbedPane.getFoldersTab().getFoldersList()
                            .scrollToFolderInfo(fo.getInfo());
                        getController().getUIController()
                            .openProblemsInformation(fo.getInfo());
                        break;
                    }
                }
            } else {
                logFine("No Notices and no Problems to show");
            }
        }
    }

    private class MyMouseWindowDragListener extends MouseAdapter {
        private static final int UPDATE_INTERVAL = 30;
        private boolean inDrag;
        private WindowDragManager dragManager;

        @Override
        public void mouseClicked(MouseEvent e) {
            if (e.getClickCount() == 2) {
                if (isMaximized()) {
                    setFrameMode(FrameMode.NORMAL);
                } else {
                    setFrameMode(FrameMode.MAXIMIZED);
                }
            }
        }

        /** Called when the mouse has been pressed. */
        public void mousePressed(MouseEvent e) {
            if (isMaximized()) {
                // No drag allowed if maximized
                return;
            }
            dragManager = new WindowDragManager(uiComponent, UPDATE_INTERVAL);
            dragManager.start(e);
            inDrag = true;
        }

        /** Called when the mouse has been released. */
        public void mouseReleased(MouseEvent e) {
            if (isMaximized()) {
                // No drag allowed if maximized
                return;
            }
            dragManager.stop(e);
            inDrag = false;
        }

        // And two methods from MouseMotionListener:
        public void mouseDragged(MouseEvent e) {
            if (isMaximized()) {
                // No drag allowed if maximized
                return;
            }
            if (inDrag) {
                dragManager.update(e);
            }
        }
    }

    /**
     * Handle drag-n-drops of Folders direct into the application.
     */
    @SuppressWarnings("serial")
    private class MyTransferHandler extends TransferHandler {
        public boolean canImport(TransferSupport support) {
            return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
        }

        @SuppressWarnings("unchecked")
        public boolean importData(TransferSupport support) {
            try {
                Transferable t = support.getTransferable();
                List<Path> fileList = (List<Path>)
                        t.getTransferData(DataFlavor.javaFileListFlavor);

                // One at a time!
                if (fileList == null || fileList.size() != 1) {
                    logInfo("Skipping importData (multiple).");
                    return false;
                }

                // Directories only.
                Path file = fileList.get(0);
                if (!Files.isDirectory(file)) {
                    logInfo("Skipping importData (not directory).");
                    return false;
                }

                // Does user have folder create permission?
                if (!getController().getOSClient().isAllowedToCreateFolders()) {
                    logInfo("Skipping importData (no folder create permission).");
                    return false;
                }

                // Make sure we do not already have this as a folder.
                if (getController().getFolderRepository()
                        .doesFolderAlreadyExist(file)) {
                    logInfo("Skipping importData (already have).");
                    return false;
                }

                // All good then...
                PFWizard.openExistingDirectoryWizard(getController(), file);

            } catch (UnsupportedFlavorException e) {
                logSevere(e);
                return false;
            } catch (IOException e) {
                logSevere(e);
                return false;
            }
            return true;
        }
    }

    private static class MyOpenPreferencesAction extends BaseAction {

        private MyOpenPreferencesAction(Controller controller) {
            super("action_open_preferences", controller);
            allowWith(ChangePreferencesPermission.INSTANCE);
        }

        public void actionPerformed(ActionEvent e) {
            getUIController().openPreferences();
        }
    }

    private class MyPausedModeListener implements PausedModeListener {
        public void setPausedMode(PausedModeEvent event) {
            configurePauseResumeLink();
        }

        public boolean fireInEventDispatchThread() {
            return true;
        }
    }
}
