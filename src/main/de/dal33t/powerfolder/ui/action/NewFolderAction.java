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
package de.dal33t.powerfolder.ui.action;

import static de.dal33t.powerfolder.light.FolderInfoFactory.newTopFolder;
import static de.dal33t.powerfolder.ui.wizard.WizardContextAttributes.BACKUP_ONLINE_STOARGE;
import static de.dal33t.powerfolder.ui.wizard.WizardContextAttributes.FOLDER_CREATE_ITEMS;
import static de.dal33t.powerfolder.util.StringUtils.isBlank;

import java.awt.event.ActionEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;

import com.jgoodies.forms.builder.PanelBuilder;
import com.jgoodies.forms.layout.CellConstraints;
import com.jgoodies.forms.layout.FormLayout;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderRepository;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.e2ee.CryptomatorSupport;
import de.dal33t.powerfolder.ui.e2ee.CryptomatorVaultDialog;
import de.dal33t.powerfolder.ui.wizard.FolderCreateItem;
import de.dal33t.powerfolder.ui.wizard.FolderCreatePanel;
import de.dal33t.powerfolder.ui.wizard.PFWizard;
import de.dal33t.powerfolder.ui.wizard.TextPanelPanel;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Translation;

/**
 * Action which opens folder create wizard.
 *
 * @author <a href="mailto:hglasgow@powerfolder.com">Harry Glasgow</a>
 * @version $Revision: 4.0 $
 */
public class NewFolderAction extends BaseAction {

    public NewFolderAction(Controller controller) {
        super("action_new_folder", controller);
    }
    public void actionPerformed(ActionEvent e) {
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                // Check login
                getUIController().getApplicationModel().getServerClientModel()
                    .checkAndSetupAccount();

                // Suspend new folder search in the FolderRepository.
                FolderRepository folderRepository = getController()
                    .getFolderRepository();
                folderRepository.setSuspendNewFolderSearch(true);

                try {
                    // Benutzereingabe für neuen Ordnernamen
                    NameInput input = inputName();
                    if (input == null || isBlank(input.name())) {
                        return;
                    }
                    String folderName = input.name().trim();
                    Path baseDir = folderRepository.getFoldersBasedir();
                    Path newFolderPath;
                    if (input.e2ee()) {
                        // PF-1968: The folder is set up on the vault directory Cryptomator created. Cryptomator
                        // allows no dots in a vault name, so the directory is named differently than the folder.
                        Path expectedVaultDir = freeVaultDir(folderName, baseDir);
                        newFolderPath = setupVault(CryptomatorSupport.withSuffix(folderName), expectedVaultDir);
                        if (newFolderPath == null) {
                            return;
                        }
                        // A vault selected manually elsewhere is named after its directory
                        String name = newFolderPath.equals(expectedVaultDir) ? folderName
                            : newFolderPath.getFileName().toString();
                        folderName = CryptomatorSupport.withSuffix(name);
                        if (!checkE2EEFolder(folderName, newFolderPath)) {
                            return;
                        }
                    } else {
                        newFolderPath = baseDir.resolve(PathUtils.removeInvalidFilenameChars(folderName));
                    }

                    if (syncFolderWithSamePath(newFolderPath) || ownsFolderWithSameName(folderName)) {
                        showFolderExists(folderName);
                        return;
                    }

                    // Wizard-Setup
                    FolderCreatePanel createPanel = new FolderCreatePanel(getController());
                    TextPanelPanel successPanel = new TextPanelPanel(
                            getController(),
                            Translation.get("wizard.setup_success"),
                            Translation.get("wizard.what_to_do.folder_backup_success") +
                                    Translation.get("wizard.what_to_do.pcs_join"));

                    PFWizard wizard = new PFWizard(getController(),
                            Translation.get("wizard.pfwizard.folder_title"));

                    wizard.getWizardContext().setAttribute(
                            PFWizard.SUCCESS_PANEL, successPanel);
                    wizard.getWizardContext().setAttribute(
                            BACKUP_ONLINE_STOARGE,
                            getController().getOSClient().isBackupByDefault());

                    FolderInfo folderInfo = newTopFolder(folderName);
                    FolderCreateItem item = new FolderCreateItem(newFolderPath);
                    item.setSyncProfile(SyncProfile.AUTOMATIC_SYNCHRONIZATION);
                    item.setFolderInfo(folderInfo);
                    item.setArchiveHistory(ConfigurationEntry.DEFAULT_ARCHIVE_VERSIONS
                            .getValueInt(getController()));

                    List<FolderCreateItem> folderCreateItems = new ArrayList<>();
                    folderCreateItems.add(item);

                    wizard.getWizardContext().setAttribute(FOLDER_CREATE_ITEMS, folderCreateItems);
                    wizard.open(createPanel);

                } finally {
                    try {
                        folderRepository.setSuspendNewFolderSearch(false);
                    } catch (Exception ex) {
                        // Ignore
                    }
                }
            }
        });
    }

    /** The folder name and whether the folder is end-to-end encrypted. */
    private record NameInput(String name, boolean e2ee) {
    }

    /**
     * PF-1968: Offers the end-to-end encryption checkbox only if the distribution enables it and Cryptomator is
     * installed. Otherwise the dialog stays unchanged.
     *
     * @return the input or null if cancelled.
     */
    private NameInput inputName() {
        String title = Translation.get("dialog.new_folder_name.title");
        String prompt = Translation.get("dialog.new_folder_name.prompt");
        if (!ConfigurationEntry.E2EE_CRYPTOMATOR_ENABLED.getValueBoolean(getController())
            || !CryptomatorSupport.isInstalled())
        {
            String name = DialogFactory.inputDialog(getController(), title, prompt, "");
            return name != null ? new NameInput(name, false) : null;
        }

        JTextField nameField = new JTextField(25);
        nameField.addAncestorListener(new AncestorListener() {
            public void ancestorAdded(AncestorEvent event) {
                SwingUtilities.invokeLater(nameField::requestFocusInWindow);
            }

            public void ancestorRemoved(AncestorEvent event) {
            }

            public void ancestorMoved(AncestorEvent event) {
            }
        });
        JCheckBox e2eeBox = new JCheckBox(Translation.get("dialog.new_folder_name.e2ee"));

        FormLayout layout = new FormLayout("pref:grow", "pref, 3dlu, pref, 3dlu, pref");
        PanelBuilder builder = new PanelBuilder(layout);
        CellConstraints cc = new CellConstraints();
        builder.add(new JLabel(prompt), cc.xy(1, 1));
        builder.add(nameField, cc.xy(1, 3));
        builder.add(e2eeBox, cc.xy(1, 5));

        int result = JOptionPane.showConfirmDialog(getUIController().getActiveFrame(), builder.getPanel(), title,
            JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) {
            return null;
        }
        return new NameInput(nameField.getText(), e2eeBox.isSelected());
    }

    /**
     * PF-1968: The directory for the new vault in the base dir: named as Cryptomator accepts it, an existing vault of
     * that name is reused, an existing other directory is skipped ({@code _2}, {@code _3} ...) because Cryptomator
     * creates a vault only in a new directory.
     */
    private static Path freeVaultDir(String name, Path baseDir) {
        String vaultName = CryptomatorSupport.vaultName(name);
        Path vaultDir = baseDir.resolve(vaultName);
        for (int i = 2; Files.exists(vaultDir) && !CryptomatorSupport.hasVault(vaultDir); i++) {
            vaultDir = baseDir.resolve(vaultName + "_" + i);
        }
        return vaultDir;
    }

    /**
     * PF-1968: Lets the user create the Cryptomator vault in the given directory and waits for it.
     *
     * @return the root directory of the vault or null if rejected or cancelled (nothing created).
     */
    private Path setupVault(String folderName, Path vaultDir) {
        if (!checkE2EEFolder(folderName, vaultDir)) {
            return null;
        }
        return new CryptomatorVaultDialog(getController(), vaultDir.getParent(), vaultDir.getFileName().toString())
            .waitForVault();
    }

    /**
     * PF-1968: Checks name and location of the vault, before the vault dialog (expected vault) and after it (the vault
     * found or selected manually): no {@code .crypto}, no existing folder of that name or directory, neither inside
     * nor around an existing folder.
     *
     * @return true if the folder may be set up on the vault directory.
     */
    private boolean checkE2EEFolder(String folderName, Path vaultDir) {
        String title = Translation.get("e2ee.create.title");
        if (CryptomatorSupport.containsStorageEncryptionSuffix(folderName)) {
            DialogFactory.genericDialog(getController(), title, Translation.get("e2ee.create.crypto_name"),
                GenericDialogType.ERROR);
            return false;
        }
        if (syncFolderWithSamePath(vaultDir) || ownsFolderWithSameName(folderName)) {
            showFolderExists(folderName);
            return false;
        }
        FolderRepository folderRepository = getController().getFolderRepository();
        Path vaultPath = vaultDir.toAbsolutePath();
        if (folderRepository.isDriveRefused(vaultPath)) {
            DialogFactory.genericDialog(getController(), title,
                Translation.get("dialog.folder.drive_not_allowed", vaultPath.toString()), GenericDialogType.ERROR);
            return false;
        }
        Folder containing = folderRepository.findContainingFolder(vaultPath);
        if (containing != null) {
            DialogFactory.genericDialog(getController(), title, Translation.get("e2ee.create.inside_folder",
                vaultPath.toString(), CryptomatorSupport.displayName(containing.getName())), GenericDialogType.ERROR);
            return false;
        }
        for (Folder folder : folderRepository.getFolders()) {
            if (folder.getLocalBase().toAbsolutePath().startsWith(vaultPath)) {
                DialogFactory.genericDialog(getController(), title, Translation.get("e2ee.create.contains_folder",
                    vaultPath.toString(), CryptomatorSupport.displayName(folder.getName())), GenericDialogType.ERROR);
                return false;
            }
        }
        return true;
    }

    private void showFolderExists(String folderName) {
        DialogFactory.genericDialog(
                getController(),
                Translation.get("general.directory"),
                Translation.get("general.folder_already_exists", CryptomatorSupport.displayName(folderName)),
                GenericDialogType.ERROR);
    }

    private boolean ownsFolderWithSameName(String folderName) {
        Account account = getController().getOSClient().getAccount();
        if (!account.isValid()) {
            return false;
        }
        for (FolderInfo ownerFolderInfo : getController().getOSClient().getAccount().getFoldersCharged()) {
            if (folderName.equalsIgnoreCase(ownerFolderInfo.getName())) {
                return true;
            }
        }
        return false;
    }

    private boolean syncFolderWithSamePath(Path newFolderPath) {
        FolderRepository folderRepository = getController().getFolderRepository();
        return folderRepository.findExistingFolder(newFolderPath) != null;
    }
}
