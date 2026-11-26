package de.dal33t.powerfolder.ui.e2ee;

import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.FolderStatistic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PF-1968: an end-to-end encrypted folder is a Cryptomator vault named {@code <name>.e2ee}; the client shows it
 * without the suffix, never accepts the {@code .crypto} marker of the storage encryption and lets the user unlock it
 * only when the local copy is complete.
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
    public void withSuffixAddsItExactlyOnce() {
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix("Docs"));
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix(" Docs "));
        assertEquals("Docs.e2ee", CryptomatorSupport.withSuffix("Docs.e2ee"));
        assertEquals("Docs.E2EE", CryptomatorSupport.withSuffix("Docs.E2EE"));
    }

    @Test
    public void vaultNameHasOnlyWhatCryptomatorAccepts() {
        assertEquals("Test_e2ee", CryptomatorSupport.vaultName("!Test e2ee"));
        assertEquals("1e2ee_e2ee", CryptomatorSupport.vaultName("1e2ee.e2ee"));
        assertEquals("Über_Ordner", CryptomatorSupport.vaultName(" Über  Ordner "));
        assertEquals("a-b_c", CryptomatorSupport.vaultName("a-b_c"));
        assertEquals("Vault", CryptomatorSupport.vaultName("..."));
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
    public void newVaultLiesBelowTheE2EEDirectory(@TempDir Path baseDir) {
        Path folderDir = CryptomatorSupport.newFolderDir(baseDir, "Tax 2026");
        assertEquals(baseDir.resolve("Tax 2026.e2ee"), folderDir);
        assertEquals(folderDir, CryptomatorSupport.newFolderDir(baseDir, "Tax 2026.e2ee"), "suffix only once");
        assertEquals(folderDir.resolve("Tax_2026"), CryptomatorSupport.newVaultDir(folderDir, "Tax 2026.e2ee"),
            "vault named as Cryptomator accepts it, without the suffix");
    }

    @Test
    public void emptyE2EEDirectoryIsReused(@TempDir Path baseDir) throws Exception {
        Files.createDirectory(baseDir.resolve("Docs.e2ee"));
        assertEquals(baseDir.resolve("Docs.e2ee"), CryptomatorSupport.newFolderDir(baseDir, "Docs"));
    }

    @Test
    public void usedE2EEDirectoryIsSkipped(@TempDir Path baseDir) throws Exception {
        // Plain files would be synced unencrypted, an old vault would be found instead of the new one
        Files.createDirectory(baseDir.resolve("Docs.e2ee"));
        Files.writeString(baseDir.resolve("Docs.e2ee").resolve("plain.txt"), "secret");
        Files.createDirectory(baseDir.resolve("Docs_2.e2ee"));
        Files.writeString(baseDir.resolve("Docs_2.e2ee").resolve("vault.cryptomator"), "jwt");
        assertEquals(baseDir.resolve("Docs_3.e2ee"), CryptomatorSupport.newFolderDir(baseDir, "Docs"));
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
