package de.dal33t.powerfolder.disk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

/**
 * PF-1968: a drive (file system root or mount point of another volume) can be kept out of sync. A normal directory,
 * a symbolic link and a directory that does not exist are no drive.
 */
public class FolderRepositoryDriveTest {

    @Test
    public void normalDirectoryIsNoDrive(@TempDir Path dir) throws IOException {
        assertFalse(FolderRepository.isDrive(dir));
        Path sub = Files.createDirectory(dir.resolve("sub"));
        assertFalse(FolderRepository.isDrive(sub));
    }

    @Test
    public void fileSystemRootIsADrive(@TempDir Path dir) {
        Path root = dir.toAbsolutePath().getRoot();
        assertTrue(FolderRepository.isDrive(root), root + " is the root of the file system");
    }

    @Test
    public void symbolicLinkIsNoDrive(@TempDir Path dir) throws IOException {
        Path target = Files.createDirectory(dir.resolve("target"));
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            abort("Symbolic links not permitted here: " + e);
        }
        assertFalse(FolderRepository.isDrive(link));
    }

    @Test
    public void missingDirectoryIsNoDrive(@TempDir Path dir) {
        assertFalse(FolderRepository.isDrive(dir.resolve("missing")));
        assertFalse(FolderRepository.isDrive(null));
    }
}
