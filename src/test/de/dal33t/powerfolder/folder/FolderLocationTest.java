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
 */
package de.dal33t.powerfolder.folder;

import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.util.os.OSUtil;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * INT-1978: what a folder accepts as a place inside it - the string a copy or move names ({@link
 * Folder#isPlainLocation}) and the place on disk that string really reaches ({@link Folder#resolveLocation}).
 */
public class FolderLocationTest extends ControllerTestCase {

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        setupTestFolder(SyncProfile.HOST_FILES);
    }

    @Override
    protected void tearDown() throws Exception {
        super.tearDown();
    }

    public void testPlainLocations() {
        for (String plain : new String[] {"a", "a/b c/d.txt", ".hidden", "a/.hidden/x", "x..y", "Ünïcödé/ü"}) {
            assertTrue(plain + " names a place inside the folder", Folder.isPlainLocation(plain));
        }
        String[] notPlain = {null, "", " ", "/etc/hosts", "/", "../x", "..", ".", "./a", "a/./b", "a/../../x",
            "a/..", "a//b", "a/", "a/ /b", "a/.../b", ".PowerFolder", ".PowerFolder/lp123.json", ".powerfolder/x",
            "a/.POWERFOLDER/b", ".PowerFolder./x", ".PowerFolder /x", ".PowerFolder. ./x", "a\0b", "a\nb", "a\rb",
            "a\tb", "a\u007Fb", "C:/Windows/win.ini", "a\\..\\..\\x"};
        for (String location : notPlain) {
            assertFalse(printable(location) + " is no place inside the folder", Folder.isPlainLocation(location));
        }
        if (OSUtil.isWindowsSystem()) {
            for (String location : new String[] {"C:\\Windows\\win.ini", "a\\b", "a:b", "file.txt:stream", "\\\\host\\x"}) {
                assertFalse(location + " is no place inside the folder on Windows", Folder.isPlainLocation(location));
            }
        }
    }

    public void testResolveLocationStaysInsideTheFolder() throws IOException {
        Path base = getFolder().getLocalBase().toAbsolutePath().normalize();
        TestHelper.createRandomFile(Files.createDirectories(base.resolve("dir")), "file.txt");

        assertEquals(base.resolve("dir/file.txt"), getFolder().resolveLocation("dir/file.txt"));
        assertEquals("A place that does not exist yet is judged by its nearest existing parent",
            base.resolve("dir/new/deeper.txt"), getFolder().resolveLocation("dir/new/deeper.txt"));
        assertNull("An absolute path", getFolder().resolveLocation(outsideDir().toAbsolutePath().toString()));
        assertNull("'..' out of the folder", getFolder().resolveLocation("dir/../../" + base.getFileName()));
        assertNull("The system directory", getFolder().resolveLocation(".PowerFolder/x"));
    }

    public void testResolveLocationRefusesALinkOnTheWay() throws IOException {
        Path base = getFolder().getLocalBase();
        Path outside = outsideDir();
        TestHelper.createRandomFile(outside, "secret.txt");
        Files.createDirectories(base.resolve("dir"));
        if (!createLink(base.resolve("dir/link"), outside)) {
            return; // Links cannot be created here
        }

        assertNull("The link itself", getFolder().resolveLocation("dir/link"));
        assertNull("A file through the link", getFolder().resolveLocation("dir/link/secret.txt"));
        assertNull("A new place through the link", getFolder().resolveLocation("dir/link/new.txt"));
        assertNotNull("The directory around the link stays usable", getFolder().resolveLocation("dir/other.txt"));
    }

    public void testResolveLocationRefusesALinkThatStaysInside() throws IOException {
        Path base = getFolder().getLocalBase();
        Files.createDirectories(base.resolve("real"));
        if (!createLink(base.resolve("alias"), base.resolve("real"))) {
            return; // Links cannot be created here
        }

        // Permissions are resolved on the spelled location - through a link that would be another place
        assertNull(getFolder().resolveLocation("alias/x.txt"));
        assertNotNull(getFolder().resolveLocation("real/x.txt"));
    }

    // Helpers ----------------------------------------------------------------------------------------------------

    private static String printable(String location) {
        return location == null ? "null" : location.replace("\0", "\\0").replace("\n", "\\n").replace("\r", "\\r");
    }

    /** A fresh directory outside of every folder of the test. */
    private Path outsideDir() throws IOException {
        Path baseDir = getFolder().getLocalBase().toAbsolutePath().normalize().getParent();
        return Files.createDirectories(baseDir.resolveSibling("outside-" + UUID.randomUUID()));
    }

    /**
     * A symbolic link at {@code link} to {@code target} - on Windows without the privilege for that, a junction.
     *
     * @return whether one of them could be created
     */
    static boolean createLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target.toAbsolutePath());
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            if (!OSUtil.isWindowsSystem() || !Files.isDirectory(target)) {
                return false;
            }
        }
        try {
            Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toAbsolutePath().toString(),
                target.toAbsolutePath().toString()).redirectErrorStream(true).start();
            return mklink.waitFor(30, TimeUnit.SECONDS) && mklink.exitValue() == 0 && Files.exists(link);
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
