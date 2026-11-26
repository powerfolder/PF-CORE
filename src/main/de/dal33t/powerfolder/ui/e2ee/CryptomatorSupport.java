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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import javax.swing.SwingUtilities;

import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderStatistic;
import de.dal33t.powerfolder.event.FolderAdapter;
import de.dal33t.powerfolder.event.FolderEvent;
import de.dal33t.powerfolder.ui.dialog.DialogFactory;
import de.dal33t.powerfolder.ui.dialog.GenericDialogType;
import de.dal33t.powerfolder.ui.notices.NoticeSeverity;
import de.dal33t.powerfolder.ui.notices.RunnableNotice;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Translation;
import de.dal33t.powerfolder.util.os.OSUtil;

/**
 * PF-1968: End-to-end encrypted folders by a separately installed Cryptomator. Such a folder is named
 * {@code <name>.e2ee} and its root directory is a Cryptomator vault. PowerFolder only syncs the ciphertext; it
 * launches Cryptomator to create a vault and opens {@code vault.cryptomator} with the default handler to unlock it.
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
     * Cryptomator accepts only letters, digits, {@code -} and {@code _} in a vault name.
     *
     * @param name the user given folder name.
     * @return the name for the vault: every other run of characters replaced by {@code _}.
     */
    public static String vaultName(String name) {
        String vaultName = name.trim().replaceAll("[^\\p{L}\\p{N}_-]+", "_").replaceAll("^_+|_+$", "");
        return vaultName.isEmpty() ? "Vault" : vaultName;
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
     * PF-1968: The directory for a new end-to-end encrypted folder: {@code <name>.e2ee} in the base dir. An existing
     * directory of that name is used only if it is empty - other files in it would be synced unencrypted, an old vault
     * in it would be found instead of the new one. Otherwise {@code <name>_2.e2ee}, {@code <name>_3.e2ee} ...
     *
     * @param baseDir    the PowerFolder base dir.
     * @param folderName the name of the folder, with or without {@link Constants#FOLDER_E2EE_SUFFIX}.
     * @return the directory for the folder, not existing or empty.
     */
    public static Path newFolderDir(Path baseDir, String folderName) {
        String name = PathUtils.removeInvalidFilenameChars(displayName(withSuffix(folderName)));
        Path folderDir = baseDir.resolve(name + Constants.FOLDER_E2EE_SUFFIX);
        for (int i = 2; Files.exists(folderDir) && !isEmptyDirectory(folderDir); i++) {
            folderDir = baseDir.resolve(name + "_" + i + Constants.FOLDER_E2EE_SUFFIX);
        }
        return folderDir;
    }

    /**
     * PF-1968: Cryptomator creates the vault in a new directory and allows no dot in its name, so the vault lies right
     * below the folder directory: {@code <name>.e2ee/<name>}.
     *
     * @param folderDir  the directory of the folder, see {@link #newFolderDir(Path, String)}.
     * @param folderName the name of the folder, with or without {@link Constants#FOLDER_E2EE_SUFFIX}.
     * @return the directory for the vault.
     */
    public static Path newVaultDir(Path folderDir, String folderName) {
        return folderDir.resolve(vaultName(displayName(withSuffix(folderName))));
    }

    private static boolean isEmptyDirectory(Path dir) {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * PF-1968: The vault lies right below the folder directory ({@code <name>.e2ee/<name>}), see
     * {@link #newVaultDir(Path, String)}. Vaults set up before lie in the folder directory itself.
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
