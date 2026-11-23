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
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Path;
import java.util.List;

import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JTextField;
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
 * PF-1968: Shows the values for the Cryptomator vault wizard (vault name, location), launches Cryptomator and waits
 * until the vault exists. The values stay visible while the user works in Cryptomator. The user may also select a
 * vault created elsewhere.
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

    @Override
    protected JComponent getContent() {
        String location = baseDir.toAbsolutePath().toString();
        JLabel intro = wrappedLabel(Translation.get("e2ee.create.intro"), false);
        JLabel mountWarning = wrappedLabel(Translation.get("e2ee.create.mount_warning", location), true);

        openCryptomatorButton = new JButton(Translation.get("e2ee.create.open_cryptomator"));
        openCryptomatorButton.addActionListener(e -> {
            if (!CryptomatorSupport.launch()) {
                DialogFactory.genericDialog(getController(), getTitle(), Translation.get("e2ee.create.start_failed"),
                    GenericDialogType.WARN);
            }
        });

        FormLayout layout = new FormLayout("pref, 3dlu, fill:120dlu:grow, 3dlu, pref",
            "pref, 7dlu, pref, 3dlu, pref, 7dlu, pref, 7dlu, pref, 7dlu, pref");
        PanelBuilder builder = new PanelBuilder(layout);
        CellConstraints cc = new CellConstraints();

        builder.add(intro, cc.xyw(1, 1, 5));
        addCopyRow(builder, cc, 3, Translation.get("e2ee.create.vault_name"), vaultName);
        addCopyRow(builder, cc, 5, Translation.get("e2ee.create.location"), location);
        builder.add(mountWarning, cc.xyw(1, 7, 5));
        builder.add(openCryptomatorButton, cc.xyw(1, 9, 5, "left, center"));
        builder.add(new JLabel(Translation.get("e2ee.create.waiting")), cc.xyw(1, 11, 5));
        return builder.getPanel();
    }

    /** A label that wraps its text at {@link #TEXT_WIDTH}, as high as the text needs. */
    private static JLabel wrappedLabel(String text, boolean bold) {
        String html = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        if (bold) {
            html = "<b>" + html + "</b>";
        }
        return new JLabel("<html><body style='width: " + TEXT_WIDTH + "px'>" + html + "</body></html>");
    }

    private static void addCopyRow(PanelBuilder builder, CellConstraints cc, int row, String label, String value) {
        JTextField field = new JTextField(value);
        field.setEditable(false);
        JButton copyButton = new JButton(Translation.get("e2ee.create.copy"));
        copyButton.addActionListener(
            e -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(value), null));
        builder.add(new JLabel(label), cc.xy(1, row));
        builder.add(field, cc.xy(3, row));
        builder.add(copyButton, cc.xy(5, row));
    }

    @Override
    protected JButton getDefaultButton() {
        return openCryptomatorButton;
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
