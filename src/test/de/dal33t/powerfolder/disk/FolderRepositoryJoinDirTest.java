package de.dal33t.powerfolder.disk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PF-1968: a folder is joined in a directory of its name, never in the directory of another folder. An end-to-end
 * encrypted folder {@code <name>.e2ee} goes to {@code <name>} (the vault) unless that holds plain files, keeps a
 * directory set up before and a left one is not set up again in its other directory.
 */
public class FolderRepositoryJoinDirTest {

    private static final Predicate<Path> NONE_TAKEN = dir -> false;

    @Test
    public void joinedEncryptedFolderLiesInItsName(@TempDir Path baseDir) {
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
        assertEquals(baseDir.resolve("Docs (owner)"),
            FolderRepository.joinFolderDir(baseDir, "Docs.e2ee (owner)", NONE_TAKEN));
        assertEquals(baseDir.resolve("Tax old"), FolderRepository.joinFolderDir(baseDir, "Tax (old).e2ee", NONE_TAKEN));
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs", NONE_TAKEN),
            "other folders as before");
    }

    @Test
    public void joinKeepsTheDirectorySetUpBefore(@TempDir Path baseDir) throws Exception {
        Path legacyDir = baseDir.resolve("Docs.e2ee");
        Files.createDirectories(legacyDir.resolve("Docs"));
        Files.createDirectories(legacyDir.resolve(".PowerFolder"));
        Files.writeString(legacyDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertEquals(legacyDir, FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", legacyDir::equals),
            "not if it is the directory of another folder");
    }

    @Test
    public void directorySetUpBeforeWithPlainFilesIsSkipped(@TempDir Path baseDir) throws Exception {
        Path legacyDir = baseDir.resolve("Docs.e2ee");
        Files.createDirectories(legacyDir.resolve("Docs"));
        Files.writeString(legacyDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        Files.writeString(legacyDir.resolve("plain.txt"), "secret");
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
    }

    @Test
    public void joinReusesAnEmptyDirectoryOrAVault(@TempDir Path baseDir) throws Exception {
        Files.createDirectory(baseDir.resolve("Empty"));
        assertEquals(baseDir.resolve("Empty"), FolderRepository.joinFolderDir(baseDir, "Empty.e2ee", NONE_TAKEN));
        Files.createDirectory(baseDir.resolve("Docs"));
        Files.writeString(baseDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
    }

    @Test
    public void joinSkipsPlainFiles(@TempDir Path baseDir) throws Exception {
        // Plain files would be synced unencrypted
        Path plainDir = Files.createDirectory(baseDir.resolve("Docs"));
        Files.writeString(plainDir.resolve("plain.txt"), "secret");
        assertEquals(baseDir.resolve("Docs 2"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
        // Not even next to a vault in a sub-directory
        Files.createDirectory(plainDir.resolve("Docs"));
        Files.writeString(plainDir.resolve("Docs").resolve("vault.cryptomator"), "jwt");
        assertEquals(baseDir.resolve("Docs 2"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", NONE_TAKEN));
    }

    @Test
    public void joinSkipsOtherFolders(@TempDir Path baseDir) throws Exception {
        // The plain folder "Docs" in "Docs", the encrypted "Docs.e2ee" next to it - and the other way round
        Path plainFolderDir = Files.createDirectory(baseDir.resolve("Docs"));
        assertEquals(baseDir.resolve("Docs 2"),
            FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", plainFolderDir::equals));
        assertEquals(baseDir.resolve("Docs (2)"),
            FolderRepository.joinFolderDir(baseDir, "Docs", plainFolderDir::equals));
    }

    @Test
    public void joinEndsWhenEveryDirectoryIsTaken(@TempDir Path baseDir) {
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs.e2ee", dir -> true));
        assertEquals(baseDir.resolve("Docs"), FolderRepository.joinFolderDir(baseDir, "Docs", dir -> true));
    }

    @Test
    public void leftEncryptedFolderIsIgnoredInItsOtherDirectory() {
        assertTrue(FolderRepository.isOtherE2EEFolderDirName("Docs", "Docs.e2ee"), "left before the new layout");
        assertTrue(FolderRepository.isOtherE2EEFolderDirName("Docs.e2ee", "Docs"));
        assertTrue(FolderRepository.isOtherE2EEFolderDirName("Docs (owner)", "Docs.e2ee (owner)"));
        assertTrue(FolderRepository.isOtherE2EEFolderDirName("Tax old", "Tax (old).e2ee"));
        assertFalse(FolderRepository.isOtherE2EEFolderDirName("Other", "Docs.e2ee"));
        assertFalse(FolderRepository.isOtherE2EEFolderDirName("Docs (2)", "Docs.e2ee"));
        assertFalse(FolderRepository.isOtherE2EEFolderDirName("Docs", "Docs (2)"), "plain folders by name only");
    }
}
