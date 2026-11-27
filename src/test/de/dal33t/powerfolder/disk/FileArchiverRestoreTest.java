package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.util.PathUtilsTest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** INT-1979: a restore reads only a plain file of the archive - never through a link, never one outside of it. */
public class FileArchiverRestoreTest {

    private static final byte[] ARCHIVED = "archived".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECRET = "secret".getBytes(StandardCharsets.UTF_8);

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final FolderInfo folderInfo = FolderInfoFactory.newTopFolderForTest("Archived", "archivedFolderId");

    @Test
    public void testPlainVersionIsRestored() throws IOException {
        Path dir = temp.getRoot().toPath();
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Files.write(archiveDir.resolve("doc_K_1.txt"), ARCHIVED);
        Path target = dir.resolve("folder/doc.txt");

        assertTrue(archiver(archiveDir).restore(version("doc.txt"), target));
        assertArrayEquals(ARCHIVED, Files.readAllBytes(target));
    }

    @Test
    public void testLinkInTheArchiveIsNotRestored() throws IOException {
        Path dir = temp.getRoot().toPath();
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Path outside = Files.write(dir.resolve("config.properties"), SECRET);
        link(archiveDir.resolve("doc_K_1.txt"), outside);
        Path target = dir.resolve("folder/doc.txt");

        assertFalse("A link is no archived version", archiver(archiveDir).restore(version("doc.txt"), target));
        assertFalse(Files.exists(target));
    }

    @Test
    public void testFileBehindALinkedArchiveDirectoryIsNotRestored() throws IOException {
        Path dir = temp.getRoot().toPath();
        Path archiveDir = Files.createDirectories(dir.resolve("archive"));
        Path outside = Files.createDirectories(dir.resolve("installation"));
        Files.write(outside.resolve("doc_K_1.txt"), SECRET);
        Path link = archiveDir.resolve("sub");
        assumeTrue("No directory link possible here", PathUtilsTest.linkDirectory(link, outside));
        Path target = dir.resolve("folder/sub/doc.txt");
        try {
            assertFalse("The file lies outside the archive",
                archiver(archiveDir).restore(version("sub/doc.txt"), target));
            assertFalse(Files.exists(target));
        } finally {
            // The link first - a cleanup must never walk through it
            Files.deleteIfExists(link);
        }
    }

    private FileArchiver archiver(Path archiveDir) {
        return new FileArchiver(archiveDir, new MemberInfo("me", "myId", null));
    }

    private FileInfo version(String name) {
        return FileInfoFactory.archivedFile(folderInfo, name, "oid-" + name, ARCHIVED.length, null, null, new Date(), 1,
            null, null);
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue("Symbolic links not permitted here: " + e, false);
        }
    }
}
