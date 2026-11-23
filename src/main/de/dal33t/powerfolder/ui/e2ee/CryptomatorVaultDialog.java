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
package de.dal33t.powerfolder.ui.e2ee;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Path;
import java.util.List;

import javax.swing.Box;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import com.jgoodies.forms.builder.PanelBuilder;
import com.jgoodies.forms.factories.ButtonBarFactory;
import com.jgoodies.forms.layout.CellConstraints;
import com.jgoodies.forms.layout.FormLayout;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.ui.dialog.BaseDialog;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.util.Translation;

/**
 * PF-1968: Starts Cryptomator right away (vault name already in the clipboard) and shows the steps of its vault
 * wizard with the two values to enter, while it waits until the vault exists. The user may also select a vault
 * created elsewhere.
 */
public class CryptomatorVaultDialog extends BaseDialog {

    private static final int POLL_MILLIS = 1000;
    /** Width of the wrapped texts in pixels; their height follows the text (any language). */
    private static final int TEXT_WIDTH = 420;

    private final Path baseDir;
    private final String vaultName;
    private final Path expectedVaultDir;
    private final Timer pollTimer;
    private JButton openCryptomatorButton;
    private Path vaultDir;

    /**
     * @param controller the controller.
     * @param baseDir    the location to create the vault in (PowerFolder base dir).
     * @param vaultName  the name of the vault, ending with {@code .e2ee}.
     */
    public CryptomatorVaultDialog(Controller controller, Path baseDir, String vaultName) {
        super(Senior.MAIN_FRAME, controller, true);
        this.baseDir = baseDir;
        this.vaultName = vaultName;
        this.expectedVaultDir = baseDir.resolve(vaultName);
        this.pollTimer = new Timer(POLL_MILLIS, e -> checkVault());
    }

    /**
     * Opens the dialog and blocks until the vault exists, the user selected one or cancelled.
     *
     * @return the root directory of the vault or null if cancelled.
     */
    public Path waitForVault() {
        // The user needs the name first: it is already in the clipboard when Cryptomator comes up
        copyToClipboard(vaultName);
        if (!CryptomatorSupport.launch()) {
            SwingUtilities.invokeLater(this::showStartFailed);
        }
        pollTimer.start();
        try {
            open();
        } finally {
            pollTimer.stop();
        }
        return vaultDir;
    }

    @Override
    public String getTitle() {
        return Translation.get("e2ee.create.title");
    }

    @Override
    protected Icon getIcon() {
        return null;
    }

    /**
     * A heading and the steps in the order the user takes them: open Cryptomator (button to reopen it), then the four
     * steps of its wizard; the two values to enter each with a copy button.
     */
    @Override
    protected JComponent getContent() {
        FormLayout layout = new FormLayout("right:pref, 4dlu, pref, 4dlu, fill:pref:grow, 4dlu, pref",
            "pref, 9dlu, pref, 6dlu, pref, 6dlu, pref, 6dlu, pref, 6dlu, pref, 12dlu, pref");
        PanelBuilder builder = new PanelBuilder(layout);
        CellConstraints cc = new CellConstraints();

        JLabel heading = new JLabel(Translation.get("e2ee.create.heading"));
        heading.setFont(heading.getFont().deriveFont(Font.BOLD, heading.getFont().getSize2D() * 1.15f));
        builder.add(heading, cc.xyw(1, 1, 7));

        // 1. Cryptomator was started when the dialog opened; the button brings it back.
        JButton openButton = new JButton(Translation.get("e2ee.create.open_cryptomator"));
        openButton.addActionListener(e -> {
            if (!CryptomatorSupport.launch()) {
                showStartFailed();
            }
        });
        addNumber(builder, cc, 3, 1);
        builder.add(new JLabel(Translation.get("e2ee.create.step_open")), cc.xyw(3, 3, 3));
        builder.add(openButton, cc.xy(7, 3));

        addStep(builder, cc, 5, 2, wrappedLabel(Translation.get("e2ee.create.step_add")), null);
        addStep(builder, cc, 7, 3, new JLabel(Translation.get("e2ee.create.step_name")), vaultName);
        addStep(builder, cc, 9, 4, new JLabel(Translation.get("e2ee.create.step_location")),
            baseDir.toAbsolutePath().toString());
        addStep(builder, cc, 11, 5, wrappedLabel(Translation.get("e2ee.create.step_password")), null);

        JProgressBar progress = new JProgressBar();
        progress.setIndeterminate(true);
        progress.setPreferredSize(new Dimension(48, progress.getPreferredSize().height));
        JPanel waiting = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        waiting.setOpaque(false);
        waiting.add(progress);
        waiting.add(Box.createHorizontalStrut(8));
        waiting.add(new JLabel(Translation.get("e2ee.create.waiting")));
        builder.add(waiting, cc.xyw(1, 13, 7));
        return builder.getPanel();
    }

    /**
     * One numbered step: the text, and if a value is given the value in bold plus a copy button.
     */
    private static void addStep(PanelBuilder builder, CellConstraints cc, int row, int number, JLabel text,
        String value)
    {
        addNumber(builder, cc, row, number);
        if (value == null) {
            builder.add(text, cc.xyw(3, row, 5));
            return;
        }
        JLabel valueLabel = new JLabel(value);
        valueLabel.setFont(valueLabel.getFont().deriveFont(Font.BOLD));
        JButton copyButton = new JButton(Translation.get("e2ee.create.copy"));
        copyButton.addActionListener(e -> copyToClipboard(value));
        builder.add(text, cc.xy(3, row));
        builder.add(valueLabel, cc.xy(5, row));
        builder.add(copyButton, cc.xy(7, row));
    }

    private static void addNumber(PanelBuilder builder, CellConstraints cc, int row, int number) {
        JLabel numberLabel = new JLabel(number + ".");
        numberLabel.setFont(numberLabel.getFont().deriveFont(Font.BOLD));
        builder.add(numberLabel, cc.xy(1, row, "right, top"));
    }

    /** A label that wraps its text at {@link #TEXT_WIDTH}, as high as the text needs. */
    private static JLabel wrappedLabel(String text) {
        String html = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return new JLabel("<html><body style='width: " + TEXT_WIDTH + "px'>" + html + "</body></html>");
    }

    private static void copyToClipboard(String value) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(value), null);
    }

    private void showStartFailed() {
        DialogFactory.genericDialog(getController(), getTitle(), Translation.get("e2ee.create.start_failed"),
            GenericDialogType.WARN);
    }

    @Override
    protected JButton getDefaultButton() {
        return null;
    }

    @Override
    protected Component getButtonBar() {
        JButton selectButton = new JButton(Translation.get("e2ee.create.select_manually"));
        selectButton.addActionListener(e -> selectManually());
        JButton cancelButton = createCancelButton(e -> close());
        return ButtonBarFactory.buildCenteredBar(selectButton, cancelButton);
    }

    private void checkVault() {
        if (vaultDir == null && CryptomatorSupport.hasVault(expectedVaultDir)) {
            vaultDir = expectedVaultDir;
            close();
        }
    }

    private void selectManually() {
        pollTimer.stop();
        try {
            List<Path> dirs = DialogFactory.chooseDirectory(getUIController(), baseDir, false);
            if (dirs == null || dirs.isEmpty()) {
                return;
            }
            Path dir = dirs.get(0);
            if (!CryptomatorSupport.hasVault(dir)) {
                DialogFactory.genericDialog(getController(), getTitle(),
                    Translation.get("e2ee.create.no_vault_in", dir.toAbsolutePath().toString()),
                    GenericDialogType.ERROR);
                return;
            }
            vaultDir = dir;
            close();
        } finally {
            if (vaultDir == null) {
                pollTimer.start();
            }
        }
    }
}
