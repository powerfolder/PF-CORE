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
package de.dal33t.powerfolder.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

/**
 * INT-1980: {@link PathUtils#isInSystemSubDir(String)} - every spelling a user or a member may give the system
 * directory of a folder, and the names that only look like it.
 */
public class PathUtilsSystemSubDirTest {

    @Test
    public void theSystemDirectoryInAnyPlaceAndCase() {
        assertNamed(".PowerFolder", "a/.PowerFolder/b", ".powerfolder/x", "a\\.POWERFOLDER\\x", "./.PowerFolder",
            "//.PowerFolder//x", "sub/.powerfolder/FolderInfo", ".PowerFolder/archive/x.txt");
    }

    @Test
    public void aSegmentCountsAlsoWhenALaterParentLeavesIt() {
        assertNamed("a/../.PowerFolder/x", ".PowerFolder/../x");
    }

    @Test
    public void encodedOnceTwiceOrWithAnEncodedSeparator() {
        assertNamed("%2EPowerFolder", "%2epowerfolder/x", "a%2F.PowerFolder%2Fx", "%252EPowerFolder",
            "a%252F.PowerFolder", "%25252EPowerFolder", "%2E%50owerFolder");
    }

    @Test
    public void whatWindowsDropsOrShortens() {
        assertNamed(".PowerFolder./x", ".PowerFolder  /x", ".PowerFolder. . ", ".PowerFolder::$INDEX_ALLOCATION",
            ".PowerFolder:stream", "POWERF~1", "powerf~12/x", "POWERF~1./x");
    }

    @Test
    public void compatibilityFormsAndInvisibleChars() {
        assertNamed("．PowerFolder", "．ＰｏｗｅｒＦｏｌｄｅｒ",
            ".Power​Folder", "​.PowerFolder", ".Power­Folder/x", ".PowerFolder /x",
            "%EF%BC%8EPowerFolder");
    }

    @Test
    public void namesThatOnlyLookLikeIt() {
        assertNotNamed(null, "", "/", "Konzept.PowerFolder.docx", ".PowerFolderX", "PowerFolder", "a.PowerFolder",
            ".PowerFolder.db", "POWERF~x", "POWERF~", "POWERF~1.TXT", "%zz", "100%.txt", "a/b/c.txt",
            "Ünterordner/Bericht.pdf", "数据/报告.txt", ".Power Folder", "PowerFolders/x");
    }

    @Test
    public void decodedThreeTimesAtMost() {
        // Four layers of encoding: not decoded down to the name - no channel encodes that often
        assertNotNamed("%2525252EPowerFolder");
    }

    @Test
    public void nestedEncodedSeparatorsCostNoMoreThanThreeDecodes() {
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            path.append("a%25252F");
        }
        String nested = path.toString();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(PathUtils.isInSystemSubDir(nested)));
    }

    private static void assertNamed(String... paths) {
        for (String path : paths) {
            assertTrue(PathUtils.isInSystemSubDir(path), path);
        }
    }

    private static void assertNotNamed(String... paths) {
        for (String path : paths) {
            assertFalse(PathUtils.isInSystemSubDir(path), path);
        }
    }
}
