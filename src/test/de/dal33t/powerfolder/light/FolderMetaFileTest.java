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
package de.dal33t.powerfolder.light;

import de.dal33t.powerfolder.util.PathUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1990: The FolderInfo and the statistics in the system directory of a folder are read with their own classes
 * only.
 */
public class FolderMetaFileTest {
    private Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("int1990");
    }

    @AfterEach
    public void tearDown() throws IOException {
        PathUtils.recursiveDelete(dir);
    }

    @Test
    public void folderInfoIsRead() {
        FolderInfo foInfo = FolderInfoFactory.newTopFolderForTest("int1990");
        Path file = dir.resolve("FolderInfo");
        assertTrue(foInfo.save(file));
        FolderInfo read = FolderInfo.load(file);
        assertEquals(foInfo, read);
        assertEquals(foInfo.getName(), read.getName());
    }

    @Test
    public void folderInfoWithForeignClassIsIgnored() throws Exception {
        assertNull(FolderInfo.load(planted(dir.resolve("FolderInfo"))));
    }

    @Test
    public void statisticsAreRead() {
        FolderStatisticInfo stats = new FolderStatisticInfo(FolderInfoFactory.newTopFolderForTest("int1990"));
        MemberInfo member = new MemberInfo("member", "member", null);
        stats.getFilesCount().put(member, 3);
        stats.getSizes().put(member, 4096L);
        Path file = dir.resolve("FolderStatistic");
        assertTrue(stats.save(file));
        FolderStatisticInfo read = FolderStatisticInfo.load(file);
        assertNotNull(read);
        assertEquals(3, read.getFilesCount().get(member));
        assertEquals(4096L, read.getSizes().get(member));
    }

    @Test
    public void statisticsWithForeignClassAreIgnored() throws Exception {
        assertNull(FolderStatisticInfo.load(planted(dir.resolve("FolderStatistic"))));
    }

    private static Path planted(Path file) throws IOException {
        Map<String, Object> planted = new HashMap<>();
        planted.put("link", new URL("http://localhost/"));
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
            out.writeObject(planted);
        }
        return file;
    }
}
