package de.dal33t.powerfolder.ui.e2ee;

import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderStatistic;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Translation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import javax.swing.DefaultListCellRenderer;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.ListCellRenderer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PF-1968: an end-to-end encrypted folder is a Cryptomator vault named {@code <name>.e2ee} in the directory
 * {@code <name>}; the client shows it without the suffix, never accepts the {@code .crypto} marker of the storage
 * encryption and lets the user unlock it only when the local copy is complete.
 */
public class CryptomatorSupportTest {

    @Test
    public void suffixMarksAnEncryptedFolder() {
        assertTrue(CryptomatorSupport.isE2EEFolderName("Docs.e2ee"));
        assertTrue(CryptomatorSupport.isE2EEFolderName("Docs.E2EE"));
        assertTrue(CryptomatorSupport.isE2EEFolderName("Docs.e2ee (owner)"));
        assertFalse(CryptomatorSupport.isE2EEFolderName("Docs"));
        assertFalse(CryptomatorSupport.isE2EEFolderName("Docs.e2ee.old"));
        assertFalse(CryptomatorSupport.isE2EEFolderName(null));
    }

    @Test
    public void displayNameDropsOnlyTheSuffix() {
        assertEquals("Docs", CryptomatorSupport.displayName("Docs.e2ee"));
        assertEquals("Docs", CryptomatorSupport.displayName("Docs.E2EE"));
        assertEquals("Docs (owner)", CryptomatorSupport.displayName("Docs.e2ee (owner)"));
        assertEquals("Docs", CryptomatorSupport.displayName("Docs"));
        assertEquals("", CryptomatorSupport.displayName(".e2ee"));
    }

    @Test
    public void folderInfoOverloadsUseNameAndLocalizedName() {
        FolderInfo vault = folderInfo("00 Shared Vault.e2ee");
        assertTrue(CryptomatorSupport.isE2EE(vault));
        assertEquals("00 Shared Vault", CryptomatorSupport.displayName(vault));
        FolderInfo plain = folderInfo("Docs.e2ee.old");
        assertFalse(CryptomatorSupport.isE2EE(plain));
        assertEquals("Docs.e2ee.old", CryptomatorSupport.displayName(plain));
        assertFalse(CryptomatorSupport.isE2EE(null));
        assertNull(CryptomatorSupport.displayName((FolderInfo) null));
    }

    private static FolderInfo folderInfo(String name) {
        FolderInfo folderInfo = mock(FolderInfo.class);
        when(folderInfo.getName()).thenReturn(name);
        when(folderInfo.getLocalizedName()).thenReturn(name);
        return folderInfo;
    }

    @Test
    public void folderNameRendererShowsAnEncryptedFolderWithoutSuffix() {
        // PFC-3675: a combo box of folder names keeps the raw names as items
        ListCellRenderer<String> renderer = CryptomatorSupport.folderNameRenderer(new DefaultListCellRenderer());
        JList<String> list = new JList<>();
        JLabel vault = (JLabel) renderer.getListCellRendererComponent(list, "00 Shared Vault.e2ee", 0, false, false);
        assertEquals("00 Shared Vault", vault.getText());
        assertNotNull(vault.getIcon());
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"), vault.getToolTipText());
        vault = (JLabel) renderer.getListCellRendererComponent(list, "00 Shared Vault.e2ee", 0, false, false);
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"), vault.getToolTipText(), "no piled up tooltip");
        JLabel plain = (JLabel) renderer.getListCellRendererComponent(list, "Docs.e2ee.old", 1, false, false);
        assertEquals("Docs.e2ee.old", plain.getText());
        assertNull(plain.getIcon());
        assertNull(plain.getToolTipText());
        assertNull(plain.getAccessibleContext().getAccessibleDescription());
    }

    @Test
    public void showFolderNameTwiceKeepsOneEncryptedHint() {
        JLabel label = new JLabel();
        CryptomatorSupport.showFolderName(label, folderInfo("00 Shared Vault.e2ee"));
        CryptomatorSupport.showFolderName(label, folderInfo("00 Shared Vault.e2ee"));
        assertEquals("00 Shared Vault", label.getText());
        assertNotNull(label.getIcon());
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"), label.getToolTipText());
        CryptomatorSupport.showFolderName(label, "Docs");
        assertEquals("Docs", label.getText());
        assertNull(label.getIcon());
        assertNull(label.getToolTipText());
        assertNull(label.getAccessibleContext().getAccessibleDescription());
    }

    @Test
    public void withSuffixAddsItExactlyOnce() {
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix("Docs"));
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix(" Docs "));
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix("Docs.e2ee"));
        assertEquals("Docs.E2EE", CryptomatorSupport.withSuffix("Docs.E2EE"));
    }

    @Test
    public void vaultNameHasOnlyWhatCryptomatorAccepts() {
        assertEquals("My Vault", CryptomatorSupport.vaultName("My Vault"));
        assertEquals("Test e2ee", CryptomatorSupport.vaultName("!Test e2ee"));
        assertEquals("1e2ee e2ee", CryptomatorSupport.vaultName("1e2ee.e2ee"));
        assertEquals("Über Ordner", CryptomatorSupport.vaultName(" Über  Ordner "));
        assertEquals("Über", CryptomatorSupport.vaultName("U\u0308ber"), "combined as one letter");
        assertEquals("a-b_c", CryptomatorSupport.vaultName("a-b_c"));
        assertEquals("Tax old", CryptomatorSupport.vaultName("Tax (old)"));
        assertEquals("Tax 2026", CryptomatorSupport.vaultName("Tax.2026"));
        assertEquals("a b", CryptomatorSupport.vaultName("a ... b"), "one space for a run");
        assertEquals("Vault", CryptomatorSupport.vaultName("..."));
        assertEquals("_", CryptomatorSupport.vaultName(" _ "));
    }

    @Test
    public void vaultNameOfAVaultNameIsTheSame() {
        for (String name : new String[]{"Tax (old)", "Tax.2026", " a -- b ", "x_(y)_z", "...", "Über  Ordner"}) {
            String vaultName = CryptomatorSupport.vaultName(name);
            assertEquals(vaultName, CryptomatorSupport.vaultName(vaultName), name);
        }
    }

    @Test
    public void creatorAndJoinerUseTheSameDirectory(@TempDir Path baseDir) {
        // The joining device only gets the folder name freed of characters invalid in file names
        for (String name : new String[]{"Tax (old)", "Tax.2026", "a:b", "a::b", "x/y\\z", "Docs.", "Re: *urgent*?",
            "Über  Ordner", "<>"}) {
            String folderName = CryptomatorSupport.withSuffix(name);
            String cleaned = PathUtils.removeInvalidFilenameChars(folderName);
            assertEquals(CryptomatorSupport.localDirName(folderName), CryptomatorSupport.localDirName(cleaned), name);
            Path joinDir = CryptomatorSupport.localDir(baseDir, cleaned, 1);
            assertEquals(CryptomatorSupport.newFolderDir(baseDir, name), joinDir, name);
        }
    }

    @Test
    public void localDirDropsTheSuffix() {
        assertEquals("My Vault", CryptomatorSupport.localDirName("My Vault.e2ee"));
        assertEquals("Docs", CryptomatorSupport.localDirName("Docs.E2EE"));
        assertEquals("Docs (owner)", CryptomatorSupport.localDirName("Docs.e2ee (owner)"));
        assertEquals("Tax 2026", CryptomatorSupport.localDirName("Tax.2026.e2ee"), "named as the vault");
        assertEquals("a_b", CryptomatorSupport.localDirName("a:b.e2ee"), "free of characters invalid in file names");
        assertEquals("Vault", CryptomatorSupport.localDirName(".e2ee"));
        assertEquals("Docs", CryptomatorSupport.localDirName("Docs"), "other folders unchanged");
        assertEquals("Docs.e2ee.old", CryptomatorSupport.localDirName("Docs.e2ee.old"));
    }

    @Test
    public void localDirNameMatchesTheFolder() {
        assertTrue(CryptomatorSupport.isLocalDirName("Docs", "Docs.e2ee"));
        assertTrue(CryptomatorSupport.isLocalDirName("Docs.e2ee", "Docs.e2ee"), "set up before");
        assertTrue(CryptomatorSupport.isLocalDirName("Docs (owner)", "Docs.e2ee (owner)"));
        assertTrue(CryptomatorSupport.isLocalDirName("Tax 2026", "Tax.2026.e2ee"));
        assertTrue(CryptomatorSupport.isLocalDirName("Tax (old)", "Tax (old).e2ee"));
        assertTrue(CryptomatorSupport.isLocalDirName("Docs", "Docs"));
        assertFalse(CryptomatorSupport.isLocalDirName("Docs", "Other.e2ee"));
        assertFalse(CryptomatorSupport.isLocalDirName("Docs", "Docs.old"));
        assertFalse(CryptomatorSupport.isLocalDirName("Docs", ".e2ee"));
        assertFalse(CryptomatorSupport.isLocalDirName("", "Docs.e2ee"));
    }

    @Test
    public void exactLocalDirNameTakesNoBrackets() {
        assertTrue(CryptomatorSupport.isExactLocalDirName("Docs", "Docs.e2ee"));
        assertTrue(CryptomatorSupport.isExactLocalDirName("Docs.e2ee", "Docs.e2ee"));
        assertTrue(CryptomatorSupport.isExactLocalDirName("Docs", "Docs"));
        assertFalse(CryptomatorSupport.isExactLocalDirName("Docs (2)", "Docs"));
        assertFalse(CryptomatorSupport.isExactLocalDirName("Docs (2)", "Docs.e2ee"));
        assertFalse(CryptomatorSupport.isExactLocalDirName(null, "Docs"));
    }

    @Test
    public void storageEncryptionMarkerIsRejected() {
        assertTrue(CryptomatorSupport.containsStorageEncryptionSuffix("Docs.crypto"));
        assertTrue(CryptomatorSupport.containsStorageEncryptionSuffix("Docs.CRYPTO.e2ee"));
        assertTrue(CryptomatorSupport.containsStorageEncryptionSuffix("Docs.cryptomator"));
        assertFalse(CryptomatorSupport.containsStorageEncryptionSuffix("Docs.e2ee"));
        assertFalse(CryptomatorSupport.containsStorageEncryptionSuffix("Cryptography"));
        assertFalse(CryptomatorSupport.containsStorageEncryptionSuffix(null));
    }

    @Test
    public void vaultNeedsTheVaultFile(@TempDir Path dir) throws Exception {
        assertFalse(CryptomatorSupport.hasVault(dir));
        assertFalse(CryptomatorSupport.hasVault(null));
        Files.createDirectory(dir.resolve("vault.cryptomator"));
        assertFalse(CryptomatorSupport.hasVault(dir), "a directory named like the vault file is no vault");
        Files.delete(dir.resolve("vault.cryptomator"));
        Files.writeString(dir.resolve("vault.cryptomator"), "jwt");
        assertTrue(CryptomatorSupport.hasVault(dir));
    }

    @Test
    public void newFolderDirIsTheVault(@TempDir Path baseDir) {
        Path folderDir = CryptomatorSupport.newFolderDir(baseDir, "Tax 2026");
        assertEquals(baseDir.resolve("Tax 2026"), folderDir, "no suffix, no sub-directory");
        assertEquals(folderDir, CryptomatorSupport.newFolderDir(baseDir, "Tax 2026.e2ee"), "suffix only once");
        assertEquals(baseDir.resolve("Tax 2026"), CryptomatorSupport.newFolderDir(baseDir, "Tax.2026"),
            "named as Cryptomator accepts it");
    }

    @Test
    public void existingDirectoryIsSkipped(@TempDir Path baseDir) throws Exception {
        // Cryptomator creates a vault only in a new directory
        Files.createDirectory(baseDir.resolve("Docs"));
        Files.createDirectory(baseDir.resolve("Docs 2"));
        Files.writeString(baseDir.resolve("Docs 2").resolve("vault.cryptomator"), "jwt");
        assertEquals(baseDir.resolve("Docs 3"), CryptomatorSupport.newFolderDir(baseDir, "Docs"));
    }

    @Test
    public void localDirCountsWithoutBrackets(@TempDir Path baseDir) {
        assertEquals(baseDir.resolve("Docs"), CryptomatorSupport.localDir(baseDir, "Docs.e2ee", 1));
        assertEquals(baseDir.resolve("Docs 2"), CryptomatorSupport.localDir(baseDir, "Docs.e2ee", 2));
        assertEquals(baseDir.resolve("Docs 2"), CryptomatorSupport.localDir(baseDir, "Docs", 2), "suffix added");
        assertEquals(baseDir.resolve("Docs (owner) 3"), CryptomatorSupport.localDir(baseDir, "Docs.e2ee (owner)", 3));
    }

    @Test
    public void vaultDirHoldsVaultsOnly(@TempDir Path dir) throws Exception {
        assertFalse(CryptomatorSupport.isVaultDir(dir), "empty");
        Files.createDirectory(dir.resolve(".PowerFolder"));
        assertFalse(CryptomatorSupport.isVaultDir(dir), "no vault");
        Files.createDirectory(dir.resolve("Docs"));
        Files.writeString(dir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertTrue(CryptomatorSupport.isVaultDir(dir), "set up before: vault in a sub-directory");
        // Plain files next to the vault would be synced unencrypted
        Files.writeString(dir.resolve("plain.txt"), "secret");
        assertFalse(CryptomatorSupport.isVaultDir(dir));
        assertFalse(CryptomatorSupport.isUsableFolderDir(dir));
        Files.writeString(dir.resolve("vault.cryptomator"), "jwt");
        assertTrue(CryptomatorSupport.isVaultDir(dir), "the directory is the vault");
        assertFalse(CryptomatorSupport.isVaultDir(null));
    }

    @Test
    public void usableFolderDir(@TempDir Path baseDir) throws Exception {
        assertTrue(CryptomatorSupport.isUsableFolderDir(baseDir.resolve("missing")));
        assertTrue(CryptomatorSupport.isUsableFolderDir(Files.createDirectory(baseDir.resolve("Empty"))));
        Path plainDir = Files.createDirectory(baseDir.resolve("Plain"));
        Files.createDirectory(plainDir.resolve("sub"));
        assertFalse(CryptomatorSupport.isUsableFolderDir(plainDir));
    }

    @Test
    public void encryptedFolderDirIsNamedAfterItAndHoldsItsVault(@TempDir Path baseDir) throws Exception {
        Path dir = Files.createDirectory(baseDir.resolve("Docs"));
        Files.createDirectory(dir.resolve("Docs"));
        Files.writeString(dir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertTrue(CryptomatorSupport.isE2EEFolderDir(dir, "Docs.e2ee"));
        assertFalse(CryptomatorSupport.isE2EEFolderDir(dir, "Other.e2ee"), "another folder");
        assertFalse(CryptomatorSupport.isE2EEFolderDir(dir, "Docs"), "no encrypted folder");
        Files.writeString(dir.resolve("plain.txt"), "secret");
        assertFalse(CryptomatorSupport.isE2EEFolderDir(dir, "Docs.e2ee"), "plain files next to the vault");
    }

    @Test
    public void vaultFoundBelowTheFolderDirectory(@TempDir Path folderDir) throws Exception {
        Files.writeString(folderDir.resolve("desktop.ini"), "ini");
        Files.createDirectory(folderDir.resolve("Other"));
        Files.createDirectory(folderDir.resolve("Docs"));
        Files.writeString(folderDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertEquals(folderDir.resolve("Docs"), CryptomatorSupport.vaultRoot(folderDir));
    }

    @Test
    public void vaultSetUpBeforeStillFound(@TempDir Path folderDir) throws Exception {
        Files.writeString(folderDir.resolve("vault.cryptomator"), "jwt");
        Files.createDirectory(folderDir.resolve("Docs"));
        Files.writeString(folderDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertEquals(folderDir, CryptomatorSupport.vaultRoot(folderDir), "vault in the folder directory first");
    }

    @Test
    public void noVaultYet(@TempDir Path folderDir) throws Exception {
        assertNull(CryptomatorSupport.vaultRoot(folderDir));
        Files.createDirectories(folderDir.resolve("Docs").resolve("d"));
        assertNull(CryptomatorSupport.vaultRoot(folderDir));
        assertNull(CryptomatorSupport.vaultRoot(folderDir.resolve("missing")));
        assertNull(CryptomatorSupport.vaultRoot(null));
    }

    @Test
    public void syncingWhileDownloading() {
        assertTrue(CryptomatorSupport.isSyncing(folder(true, 100.0d)));
    }

    @Test
    public void syncingBelowHundredPercent() {
        assertTrue(CryptomatorSupport.isSyncing(folder(false, 99.9d)));
    }

    @Test
    public void completeLocalCopyIsNotSyncing() {
        assertFalse(CryptomatorSupport.isSyncing(folder(false, 100.0d)));
    }

    @Test
    public void unknownSyncStatusDoesNotBlock() {
        assertFalse(CryptomatorSupport.isSyncing(folder(false, FolderStatistic.UNKNOWN_SYNC_STATUS)));
    }

    @Test
    public void uploadingAloneDoesNotBlock() {
        Folder folder = folder(false, 100.0d);
        when(folder.isUploading()).thenReturn(true);
        when(folder.isTransferring()).thenReturn(true);
        assertFalse(CryptomatorSupport.isSyncing(folder));
    }

    private static Folder folder(boolean downloading, double localSync) {
        Folder folder = mock(Folder.class);
        FolderStatistic statistic = mock(FolderStatistic.class);
        when(folder.isDownloading()).thenReturn(downloading);
        when(folder.getStatistic()).thenReturn(statistic);
        when(statistic.getLocalSyncPercentage()).thenReturn(localSync);
        return folder;
    }
}
