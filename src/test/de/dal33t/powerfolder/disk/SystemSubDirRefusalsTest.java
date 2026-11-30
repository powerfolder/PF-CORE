package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * INT-1980: refused entries inside the system directory are logged once per folder, member and kind with the first
 * paths, then summarised at most once an hour.
 */
public class SystemSubDirRefusalsTest {

    private static final long HOUR = SystemSubDirRefusals.SUMMARY_INTERVAL_MS;
    private FolderInfo folder;

    @BeforeEach
    public void setUp() {
        SystemSubDirRefusals.reset();
        folder = mock(FolderInfo.class);
        when(folder.getId()).thenReturn("F1");
        when(folder.toString()).thenReturn("Folder Maintenance");
    }

    @AfterEach
    public void tearDown() {
        SystemSubDirRefusals.reset();
    }

    @Test
    public void firstRefusalWarnsWithCountAndPaths() {
        String line = SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(7), 1000);

        assertNotNull(line);
        assertTrue(line.startsWith("Folder Maintenance: Refused storing of 7 entries inside the system directory"),
            line);
        assertTrue(line.contains(" from node2"), line);
        assertTrue(line.contains(".PowerFolder/f0, .PowerFolder/f1, .PowerFolder/f2, .PowerFolder/f3, .PowerFolder/f4, "
            + "..."), line);
        assertFalse(line.contains(".PowerFolder/f5"), line);
    }

    @Test
    public void repeatsAreCountedAndSummarisedHourly() {
        assertNotNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(3), 1000));
        assertNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(10), 2000));
        assertNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(5), 1000 + HOUR - 1));

        String summary = SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(1), 1000 + HOUR);
        assertNotNull(summary);
        assertTrue(summary.contains("of another 16 entries"), summary);
        assertNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(1), 1000 + HOUR + 1));
    }

    @Test
    public void eachMemberAndKindWarnsOnItsOwn() {
        assertNotNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(1), 1000));
        assertNotNull(SystemSubDirRefusals.refused(folder, "node3", "node3", "storing", files(1), 1000));
        assertNotNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "deletion", files(1), 1000));
        assertNotNull(SystemSubDirRefusals.refused(folder, null, null, "scan", files(1), 1000));
        assertNull(SystemSubDirRefusals.refused(folder, null, null, "scan", files(1), 1001));
    }

    @Test
    public void pathsAreSanitisedAndCut() {
        FileInfo odd = mock(FileInfo.class);
        when(odd.getRelativeName()).thenReturn(".PowerFolder/a\nb" + "x".repeat(300));
        String paths = SystemSubDirRefusals.paths(List.of(odd));
        assertFalse(paths.contains("\n"), paths);
        assertEquals(SystemSubDirRefusals.MAX_PATH_LENGTH + 3, paths.length(), paths);

        FileInfo unicode = mock(FileInfo.class);
        when(unicode.getRelativeName()).thenReturn(".PowerFolder/a b‮c d");
        assertEquals(".PowerFolder/a_b_c_d", SystemSubDirRefusals.paths(List.of(unicode)));
    }

    /** The burst of one connect: 344 file-list parts of one member, one WARNING */
    @Test
    public void burstOfOneConnectWarnsOnce() {
        int warnings = 0;
        for (int i = 0; i < 344; i++) {
            if (SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", files(2), 1000 + i) != null) {
                warnings++;
            }
        }
        assertEquals(1, warnings);
    }

    @Test
    public void boundedKeysDropQuietPairsFirst() {
        assertNotNull(SystemSubDirRefusals.refused(folder, "active", "active", "storing", files(1), 2 * HOUR));
        for (int i = 0; i < SystemSubDirRefusals.MAX_KEYS - 1; i++) {
            SystemSubDirRefusals.refused(folder, "old" + i, "old" + i, "storing", files(1), 1000);
        }
        // Full: the quiet pairs go, the active one is kept and stays silent
        assertNotNull(SystemSubDirRefusals.refused(folder, "new", "new", "storing", files(1), 2 * HOUR + 10));
        assertNull(SystemSubDirRefusals.refused(folder, "active", "active", "storing", files(1), 2 * HOUR + 20));
    }

    @Test
    public void nothingRefusedNothingLogged() {
        assertNull(SystemSubDirRefusals.refused(folder, "node2", "node2", "storing", List.of(), 1000));
    }

    private static List<FileInfo> files(int n) {
        List<FileInfo> files = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            FileInfo fInfo = mock(FileInfo.class);
            when(fInfo.getRelativeName()).thenReturn(".PowerFolder/f" + i);
            files.add(fInfo);
        }
        return files;
    }
}
