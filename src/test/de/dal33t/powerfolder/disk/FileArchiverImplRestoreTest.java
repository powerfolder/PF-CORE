package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.util.PathUtilsTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** INT-1979: a restore reads only a plain file of the archive - never through a link, never one outside of it. */
public class FileArchiverImplRestoreTest {

    private static final byte[] ARCHIVED = "archived".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECRET = "secret".getBytes(StandardCharsets.UTF_8);

    private final FolderInfo folderInfo = FolderInfoFactory.newTopFolderForTest("Archived", "archivedFolderId");

    @Test
    public void testPlainVersionIsRestored(@TempDir Path dir) throws IOException {
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Files.write(archiveDir.resolve("doc_K_1.txt"), ARCHIVED);
        Path target = dir.resolve("folder/doc.txt");

        assertTrue(archiver(archiveDir).restore(version("doc.txt"), target));
        assertArrayEquals(ARCHIVED, Files.readAllBytes(target));
    }

    @Test
    public void testLinkInTheArchiveIsNotRestored(@TempDir Path dir) throws IOException {
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Path outside = Files.write(dir.resolve("config.properties"), SECRET);
        link(archiveDir.resolve("doc_K_1.txt"), outside);
        Path target = dir.resolve("folder/doc.txt");

        assertFalse(archiver(archiveDir).restore(version("doc.txt"), target), "A link is no archived version");
        assertFalse(Files.exists(target));
    }

    @Test
    public void testFileBehindALinkedArchiveDirectoryIsNotRestored(@TempDir Path dir) throws IOException {
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Path outside = Files.createDirectories(dir.resolve("installation"));
        Files.write(outside.resolve("doc_K_1.txt"), SECRET);
        PathUtilsTest.linkDirectory(archiveDir.resolve("sub"), outside);
        Path target = dir.resolve("folder/sub/doc.txt");

        assertFalse(archiver(archiveDir).restore(version("sub/doc.txt"), target), "The file lies outside the archive");
        assertFalse(Files.exists(target));
    }

    private FileArchiverImpl archiver(Path archiveDir) {
        return new FileArchiverImpl(archiveDir, new MemberInfo("me", "myId", null));
    }

    private FileInfo version(String name) {
        return FileInfoFactory.archivedFile(folderInfo, name, "oid-" + name, ARCHIVED.length, null, null, new Date(), 1,
            null, null);
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "Symbolic links not permitted here: " + e);
        }
    }
}
