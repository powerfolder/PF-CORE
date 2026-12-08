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

import static de.dal33t.powerfolder.util.StringUtils.isBlank;

import java.awt.Component;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.Normalizer;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.logging.Logger;

import javax.swing.JLabel;
import javax.swing.ListCellRenderer;
import javax.swing.SwingUtilities;

import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderStatistic;
import de.dal33t.powerfolder.event.FolderAdapter;
import de.dal33t.powerfolder.event.FolderEvent;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.notices.NoticeSeverity;
import de.dal33t.powerfolder.ui.notices.RunnableNotice;
import de.dal33t.powerfolder.ui.util.ActionIcons;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Translation;
import de.dal33t.powerfolder.util.os.OSUtil;

/**
 * PF-1968: End-to-end encrypted folders by a separately installed Cryptomator. Such a folder is named
 * {@code <name>.e2ee}; its local directory is {@code <name>} and is the Cryptomator vault itself (folders set up before
 * lie in {@code <name>.e2ee} with the vault in a sub-directory). PowerFolder only syncs the ciphertext; it launches
 * Cryptomator to create a vault and opens {@code vault.cryptomator} with the default handler to unlock it.
 * <p>
 * Not related to the server-side storage encryption ({@link Constants#FOLDER_ENCRYPTION_SUFFIX}).
 */
public final class CryptomatorSupport {
    private static final Logger LOG = Logger.getLogger(CryptomatorSupport.class.getName());

    /** The file Cryptomator places in the root directory of every vault. */
    public static final String VAULT_FILE = "vault.cryptomator";
    public static final String DOWNLOAD_URL = "https://cryptomator.org/downloads/";

    private static final String EXE_NAME = "Cryptomator.exe";
    private static final Path MAC_APP = Paths.get("/Applications/Cryptomator.app");
    private static final long REG_QUERY_TIMEOUT_SECONDS = 5;
    private static final long NOT_INSTALLED_TTL_MILLIS = 30_000L;
    /** Cryptomator accepts {@code [\w -]+} as vault name; letters, decimal digits, {@code _}, space, {@code -} fit. */
    private static final Pattern NOT_IN_VAULT_NAME = Pattern.compile("[^\\p{L}\\p{Nd}_ -]+");

    /** Found once = installed for the session. */
    private static volatile boolean installed;
    /** Not found: look again after {@link #NOT_INSTALLED_TTL_MILLIS} (no process per click). */
    private static volatile long notInstalledUntil;

    private CryptomatorSupport() {
    }

    // Naming *****************************************************************

    /**
     * @param folderName the name of a folder.
     * @return true if the folder is an end-to-end encrypted folder (Cryptomator vault).
     */
    public static boolean isE2EEFolderName(String folderName) {
        return suffixIndex(folderName) >= 0;
    }

    /**
     * @param folderName the name of a folder.
     * @return the name to display: without the {@link Constants#FOLDER_E2EE_SUFFIX}.
     */
    public static String displayName(String folderName) {
        int i = suffixIndex(folderName);
        if (i < 0) {
            return folderName;
        }
        return folderName.substring(0, i) + folderName.substring(i + Constants.FOLDER_E2EE_SUFFIX.length());
    }

    /**
     * @param folderInfo the folder, may be null.
     * @return true if the folder is an end-to-end encrypted folder (Cryptomator vault).
     */
    public static boolean isE2EE(FolderInfo folderInfo) {
        return folderInfo != null && isE2EEFolderName(folderInfo.getName());
    }

    /**
     * @param folderInfo the folder, may be null.
     * @return its localized name to display: without the {@link Constants#FOLDER_E2EE_SUFFIX}; null for null.
     */
    public static String displayName(FolderInfo folderInfo) {
        return folderInfo != null ? displayName(folderInfo.getLocalizedName()) : null;
    }

    /**
     * PFC-3672: Marks the label of an end-to-end encrypted folder with a lock, an accessible description and the
     * hint in front of its tooltip; removes icon and description otherwise. Set the tooltip first.
     *
     * @param label     the label showing the folder name.
     * @param encrypted whether the folder is end-to-end encrypted, see {@link #isE2EE(FolderInfo)}.
     */
    public static void markEncrypted(JLabel label, boolean encrypted) {
        String e2eeTip = encrypted ? Translation.get("exp_folder_view.e2ee_tip") : null;
        label.setIcon(encrypted ? ActionIcons.get(ActionIcons.Type.LOCK, 14) : null);
        label.getAccessibleContext().setAccessibleDescription(e2eeTip);
        if (encrypted) {
            String tip = label.getToolTipText();
            label.setToolTipText(isBlank(tip) ? e2eeTip : e2eeTip + " - " + tip);
        }
    }

    /**
     * PFC-3675: Renders the folder names of a list or combo box like the given renderer, an end-to-end encrypted
     * folder without its suffix and with a lock. The items stay the raw names.
     *
     * @param renderer the renderer of the list or combo box.
     * @return the renderer showing the folder names.
     */
    public static ListCellRenderer<String> folderNameRenderer(ListCellRenderer<? super String> renderer) {
        return (list, value, index, selected, focused) -> {
            Component c = renderer.getListCellRendererComponent(list, displayName(value), index, selected, focused);
            if (c instanceof JLabel) {
                showFolderName((JLabel) c, value);
            }
            return c;
        };
    }

    /**
     * PFC-3675: Shows the folder in the label, an end-to-end encrypted folder without its suffix and with a lock, see
     * {@link #markEncrypted(JLabel, boolean)}. Replaces text and tooltip of the label.
     *
     * @param label      the label to show the folder in.
     * @param folderInfo the folder.
     */
    public static void showFolderName(JLabel label, FolderInfo folderInfo) {
        showFolderName(label, displayName(folderInfo), isE2EE(folderInfo));
    }

    /**
     * PFC-3675: Shows the folder name in the label like {@link #showFolderName(JLabel, FolderInfo)}.
     *
     * @param label      the label to show the folder name in.
     * @param folderName the name of the folder.
     */
    public static void showFolderName(JLabel label, String folderName) {
        showFolderName(label, displayName(folderName), isE2EEFolderName(folderName));
    }

    private static void showFolderName(JLabel label, String text, boolean encrypted) {
        label.setText(text);
        label.setToolTipText(null);
        markEncrypted(label, encrypted);
    }

    /**
     * @param name the user given name.
     * @return the name with exactly one {@link Constants#FOLDER_E2EE_SUFFIX} at its end.
     */
    public static String withSuffix(String name) {
        String trimmed = name.trim();
        if (trimmed.toLowerCase(Locale.ROOT).endsWith(Constants.FOLDER_E2EE_SUFFIX)) {
            return trimmed;
        }
        return trimmed + Constants.FOLDER_E2EE_SUFFIX;
    }

    /**
     * PF-1968: Cryptomator accepts only letters, digits, spaces, {@code -} and {@code _} in a vault name. The vault
     * name is the name of the folder directory, so it is a valid file name too.
     *
     * @param name the user given folder name, without {@link Constants#FOLDER_E2EE_SUFFIX}.
     * @return the name for the vault: every other run of characters replaced by one space, no space at either end;
     * the same for a name already returned.
     */
    public static String vaultName(String name) {
        String vaultName = NOT_IN_VAULT_NAME.matcher(Normalizer.normalize(name, Normalizer.Form.NFC)).replaceAll(" ")
            .replaceAll(" {2,}", " ").trim();
        return vaultName.isEmpty() ? "Vault" : vaultName;
    }

    /**
     * PF-1968: The name of the local directory of a folder. An end-to-end encrypted folder {@code <name>.e2ee} lies in
     * {@code <name>}: the directory is the vault, see {@link #vaultName(String)}. An owner in brackets stays:
     * {@code <name>.e2ee (owner)} lies in {@code <name> (owner)}. Other names are returned as they are.
     *
     * @param folderName the name of a folder.
     * @return the name of its local directory; for an end-to-end encrypted folder free of characters invalid in file
     * names, the same for the folder name already freed of them.
     */
    public static String localDirName(String folderName) {
        if (!isE2EEFolderName(folderName)) {
            return folderName;
        }
        // PF-1968: Cleaned first - joining devices only get the cleaned folder name, the directory name must match
        String name = PathUtils.removeInvalidFilenameChars(folderName);
        int i = suffixIndex(name);
        if (i < 0) {
            return name;
        }
        return vaultName(name.substring(0, i)) + name.substring(i + Constants.FOLDER_E2EE_SUFFIX.length());
    }

    /**
     * PF-1968: The local directory of an end-to-end encrypted folder in the base dir, see
     * {@link #localDirName(String)}.
     *
     * @param baseDir    the PowerFolder base dir.
     * @param folderName the name of the end-to-end encrypted folder, with the owner in brackets for a folder of
     *                   another account; without {@link Constants#FOLDER_E2EE_SUFFIX} it is added.
     * @param n          1 for the directory of the folder, 2, 3 ... for the next ones if it is taken.
     * @return the directory {@code <name>}, {@code <name> 2}, {@code <name> 3} ...
     */
    public static Path localDir(Path baseDir, String folderName, int n) {
        String name = localDirName(isE2EEFolderName(folderName) ? folderName : withSuffix(folderName));
        // PF-1968: "<name> 2", not "<name> (2)" - Cryptomator accepts no brackets in a vault name
        return baseDir.resolve(n <= 1 ? name : name + " " + n);
    }

    /**
     * PF-1968: Whether a directory of that name is the local directory of the folder: the same name (see
     * {@link PathUtils#isSameName(String, String)}) or, for an end-to-end encrypted folder, the name without the
     * suffix - also as vault name.
     *
     * @param dirName    the name of the directory.
     * @param folderName the name of the folder.
     * @return true if the directory name matches the folder name.
     */
    public static boolean isLocalDirName(String dirName, String folderName) {
        if (isBlank(dirName) || isBlank(folderName)) {
            return false;
        }
        if (PathUtils.isSameName(dirName, folderName)) {
            return true;
        }
        if (!isE2EEFolderName(folderName)) {
            return false;
        }
        String name = displayName(folderName);
        return (!isBlank(name) && PathUtils.isSameName(dirName, name))
            || PathUtils.isSameName(dirName, localDirName(folderName));
    }

    /**
     * PF-1968: Like {@link #isLocalDirName(String, String)}, but literally: {@code <name> (...)} is no match.
     *
     * @param dirName    the name of the directory.
     * @param folderName the name of the folder.
     * @return true if the directory name is the folder name or the name of its local directory.
     */
    public static boolean isExactLocalDirName(String dirName, String folderName) {
        return dirName != null && folderName != null
            && (dirName.equals(folderName) || dirName.equals(localDirName(folderName)));
    }

    /**
     * {@code .crypto} marks the server-side storage encryption. An end-to-end encrypted folder must never carry it.
     *
     * @param name the folder or directory name.
     * @return true if the name must be rejected for an end-to-end encrypted folder.
     */
    public static boolean containsStorageEncryptionSuffix(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).contains(Constants.FOLDER_ENCRYPTION_SUFFIX);
    }

    /**
     * Matches {@code <name>.e2ee} as well as a name with an owner in brackets: {@code <name>.e2ee (owner)}.
     */
    private static int suffixIndex(String folderName) {
        if (folderName == null) {
            return -1;
        }
        String lower = folderName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(Constants.FOLDER_E2EE_SUFFIX)) {
            return lower.length() - Constants.FOLDER_E2EE_SUFFIX.length();
        }
        return lower.lastIndexOf(Constants.FOLDER_E2EE_SUFFIX + " (");
    }

    // Vault ******************************************************************

    /**
     * @param directory the directory to check.
     * @return true if the directory is the root of a Cryptomator vault.
     */
    public static boolean hasVault(Path directory) {
        return directory != null && Files.isRegularFile(directory.resolve(VAULT_FILE));
    }

    /**
     * PF-1968: The directory for a new end-to-end encrypted folder: {@code <name>} in the base dir, the vault itself,
     * see {@link #localDir(Path, String, int)}. Cryptomator creates a vault only in a new directory, so an existing one
     * is skipped: {@code <name> 2}, {@code <name> 3} ...
     *
     * @param baseDir    the PowerFolder base dir.
     * @param folderName the name of the folder, with or without {@link Constants#FOLDER_E2EE_SUFFIX}.
     * @return the directory for the folder and its vault, not existing.
     */
    public static Path newFolderDir(Path baseDir, String folderName) {
        Path folderDir = localDir(baseDir, folderName, 1);
        for (int n = 2; Files.exists(folderDir); n++) {
            folderDir = localDir(baseDir, folderName, n);
        }
        return folderDir;
    }

    /**
     * PF-1968: Whether an end-to-end encrypted folder may be joined in the directory: it does not exist, is empty or
     * holds a vault (the folder joined before), see {@link #isVaultDir(Path)}. Plain files in it would be synced
     * unencrypted.
     *
     * @param dir the directory to join the folder in.
     * @return true if the folder may be joined in the directory.
     */
    public static boolean isUsableFolderDir(Path dir) {
        return !Files.exists(dir) || isEmptyDirectory(dir) || isVaultDir(dir);
    }

    /**
     * PF-1968: Whether the directory is the local directory of the end-to-end encrypted folder: named after it (see
     * {@link #isLocalDirName(String, String)}) and holding its vault only, see {@link #isVaultDir(Path)}.
     *
     * @param dir        the directory.
     * @param folderName the name of the folder.
     * @return true if the directory holds the end-to-end encrypted folder.
     */
    public static boolean isE2EEFolderDir(Path dir, String folderName) {
        return isE2EEFolderName(folderName) && dir != null && dir.getFileName() != null
            && isLocalDirName(dir.getFileName().toString(), folderName) && isVaultDir(dir);
    }

    /**
     * PF-1968: Whether the directory holds a vault and nothing that would be synced unencrypted: it is the vault or,
     * set up before, holds nothing but vault directories and the PowerFolder system directory.
     *
     * @param dir the directory.
     * @return true if the directory is or only holds vaults.
     */
    public static boolean isVaultDir(Path dir) {
        if (dir == null) {
            return false;
        }
        if (hasVault(dir)) {
            return true;
        }
        boolean vaultFound = false;
        try (Stream<Path> entries = Files.list(dir)) {
            for (Iterator<Path> it = entries.iterator(); it.hasNext(); ) {
                Path entry = it.next();
                if (entry.getFileName().toString().equals(Constants.POWERFOLDER_SYSTEM_SUBDIR)) {
                    continue;
                }
                if (!hasVault(entry)) {
                    return false;
                }
                vaultFound = true;
            }
        } catch (IOException | RuntimeException e) {
            LOG.fine(dir + ": Unable to look for a vault. " + e);
            return false;
        }
        return vaultFound;
    }

    private static boolean isEmptyDirectory(Path dir) {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * PF-1968: The folder directory is the vault ({@code <name>}). Folders set up before have it right below their
     * directory ({@code <name>.e2ee/<name>}) - looked for only if there is none in the folder directory itself.
     *
     * @param folderDir the directory of the end-to-end encrypted folder.
     * @return the root directory of the vault or null if there is none (yet).
     */
    public static Path vaultRoot(Path folderDir) {
        if (folderDir == null || hasVault(folderDir)) {
            return folderDir;
        }
        try (Stream<Path> dirs = Files.list(folderDir)) {
            return dirs.filter(CryptomatorSupport::hasVault).sorted().findFirst().orElse(null);
        } catch (IOException | RuntimeException e) {
            LOG.fine(folderDir + ": Unable to look for a vault. " + e);
            return null;
        }
    }

    // Installation ***********************************************************

    /**
     * @return true if Cryptomator is installed: install path or {@code .cryptomator} file association found.
     */
    public static boolean isInstalled() {
        if (installed) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now < notInstalledUntil) {
            return false;
        }
        boolean found = findExecutable() != null || isVaultFileAssociated();
        if (found) {
            installed = true;
        } else {
            notInstalledUntil = now + NOT_INSTALLED_TTL_MILLIS;
        }
        return found;
    }

    /**
     * @return the Cryptomator executable (Windows) or app bundle (macOS) or null if not found.
     */
    public static Path findExecutable() {
        if (OSUtil.isWindowsSystem()) {
            for (String env : new String[]{"ProgramFiles", "ProgramW6432", "ProgramFiles(x86)"}) {
                Path exe = executableIn(System.getenv(env));
                if (exe != null) {
                    return exe;
                }
            }
            // Per-user installation
            String localAppData = System.getenv("LOCALAPPDATA");
            return isBlank(localAppData) ? null : executableIn(Paths.get(localAppData, "Programs").toString());
        }
        if (OSUtil.isMacOS() && Files.isDirectory(MAC_APP)) {
            return MAC_APP;
        }
        return null;
    }

    private static Path executableIn(String programsDir) {
        if (isBlank(programsDir)) {
            return null;
        }
        Path exe = Paths.get(programsDir, "Cryptomator", EXE_NAME);
        return Files.isRegularFile(exe) ? exe : null;
    }

    /**
     * @return true if Windows opens {@code .cryptomator} files with a registered application.
     */
    private static boolean isVaultFileAssociated() {
        if (!OSUtil.isWindowsSystem()) {
            return false;
        }
        try {
            Process p = new ProcessBuilder("reg", "query", "HKCR\\.cryptomator").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(REG_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroy();
                LOG.warning(".cryptomator: Registry query timed out");
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            LOG.warning(".cryptomator: Unable to query file association. " + e);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Starts Cryptomator. Starting it again while it runs brings the running instance to front.
     *
     * @return true if started, false if no executable was found or the start failed.
     */
    public static boolean launch() {
        Path exe = findExecutable();
        if (exe == null) {
            LOG.warning("Cryptomator: Executable not found");
            return false;
        }
        if (OSUtil.isMacOS()) {
            return PathUtils.openFile(exe);
        }
        try {
            new ProcessBuilder(exe.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return true;
        } catch (IOException e) {
            LOG.warning(exe + ": Unable to start Cryptomator. " + e);
            return false;
        }
    }

    // Unlock *****************************************************************

    /**
     * @param folder the folder.
     * @return true if this device has not yet received all files of the folder.
     */
    public static boolean isSyncing(Folder folder) {
        if (folder.isDownloading()) {
            return true;
        }
        double sync = folder.getStatistic().getLocalSyncPercentage();
        return sync != FolderStatistic.UNKNOWN_SYNC_STATUS && Double.compare(sync, 100.0d) < 0;
    }

    /**
     * Unlocks the vault of an end-to-end encrypted folder: opens {@code vault.cryptomator} with the default handler
     * (Cryptomator adds an unknown vault and shows its unlock dialog). Shows a notice instead if Cryptomator is not
     * installed; asks if the folder is still syncing. Call on the event dispatch thread.
     *
     * @param controller the controller.
     * @param folder     the end-to-end encrypted folder.
     */
    public static void unlock(Controller controller, Folder folder) {
        String title = Translation.get("e2ee.unlock.title");
        if (!isInstalled()) {
            DialogFactory.genericDialog(controller, title, Translation.get("e2ee.not_installed", DOWNLOAD_URL),
                GenericDialogType.WARN);
            return;
        }
        if (isSyncing(folder)) {
            // A stuck file must never lock the user out: unlock anyway on request.
            String[] options = {Translation.get("general.yes"), Translation.get("general.no")};
            int choice = DialogFactory.genericDialog(controller, title, Translation.get("e2ee.unlock.syncing"), options,
                1, GenericDialogType.QUESTION);
            if (choice != 0) {
                return;
            }
        }
        Path vaultRoot = vaultRoot(folder.getLocalBase());
        if (vaultRoot == null) {
            DialogFactory.genericDialog(controller, title,
                Translation.get("e2ee.unlock.no_vault", displayName(folder.getName())), GenericDialogType.WARN);
            return;
        }
        Path vaultFile = vaultRoot.resolve(VAULT_FILE);
        controller.getIOProvider().startIO(() -> {
            if (!PathUtils.openFile(vaultFile)) {
                LOG.warning(vaultFile + ": Unable to open vault with Cryptomator");
            }
        });
    }

    /**
     * A vault synced from the cloud can be unlocked only once it is complete. Shows a notice once that is the case;
     * clicking it unlocks the vault.
     *
     * @param controller the controller.
     * @param folder     the end-to-end encrypted folder just joined.
     */
    public static void notifyWhenReady(Controller controller, Folder folder) {
        folder.addFolderListener(new FolderAdapter() {
            private boolean notified;

            @Override
            public void statisticsCalculated(FolderEvent folderEvent) {
                double sync = folder.getStatistic().getLocalSyncPercentage();
                if (notified || folder.isDownloading() || Double.compare(sync, 100.0d) < 0
                    || vaultRoot(folder.getLocalBase()) == null)
                {
                    return;
                }
                notified = true;
                FolderAdapter listener = this;
                SwingUtilities.invokeLater(() -> folder.removeFolderListener(listener));
                String name = displayName(folder.getName());
                controller.getUIController().getApplicationModel().getNoticesModel().handleNotice(new RunnableNotice(
                    Translation.get("e2ee.ready.title"), Translation.get("e2ee.ready.text", name),
                    () -> unlock(controller, folder), NoticeSeverity.INFORMATION));
            }

            @Override
            public boolean fireInEventDispatchThread() {
                return true;
            }
        });
    }
}
