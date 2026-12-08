package de.dal33t.powerfolder.disk.problem;

import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.Translation;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3675: the problems of an end-to-end encrypted folder name it without its ".e2ee" suffix.
 */
public class EncryptedFolderProblemTest {

    private static final String VAULT = "00 Shared Vault.e2ee";
    private static final String SHOWN = "00 Shared Vault";

    @Test
    public void unsynchronizedFolderShowsWithoutSuffix() {
        FolderInfo vault = folderInfo(VAULT);
        assertEquals(Translation.get("folder_problem.unsynchronized_minutes", SHOWN, "5"),
            new UnsynchronizedFolderProblem(vault, ago(TimeUnit.MINUTES, 5)).getDescription());
        assertEquals(Translation.get("folder_problem.unsynchronized_hours", SHOWN, "5"),
            new UnsynchronizedFolderProblem(vault, ago(TimeUnit.HOURS, 5)).getDescription());
        String days = new UnsynchronizedFolderProblem(vault, ago(TimeUnit.DAYS, 5)).getDescription();
        assertEquals(Translation.get("folder_problem.unsynchronized", SHOWN, "5"), days);
        assertFalse(days.contains(".e2ee"), days);
    }

    @Test
    public void plainFolderKeepsItsName() {
        assertEquals(Translation.get("folder_problem.unsynchronized_minutes", "Docs.e2ee.old", "5"),
            new UnsynchronizedFolderProblem(folderInfo("Docs.e2ee.old"), ago(TimeUnit.MINUTES, 5)).getDescription());
    }

    @Test
    public void folderDatabaseProblemShowsWithoutSuffix() {
        assertEquals(Translation.get("folder_problem.folderdb.description", SHOWN),
            new FolderDatabaseProblem(folderInfo(VAULT)).getDescription());
    }

    @Test
    public void fileConflictShowsTheFolderWithoutSuffix() {
        FileInfo fileInfo = mock(FileInfo.class);
        FolderInfo vault = folderInfo(VAULT);
        when(fileInfo.getFolderInfo()).thenReturn(vault);
        when(fileInfo.getRelativeName()).thenReturn("d/vault.cryptomator");
        String description = new FileConflictProblem(fileInfo).getDescription();
        assertEquals(Translation.get("file_conflict_problem.description", SHOWN + "/d/vault.cryptomator"),
            description);
        assertFalse(description.contains(".e2ee"), description);
    }

    private static Date ago(TimeUnit unit, long amount) {
        // Half a minute more, so the whole units count as passed
        return new Date(System.currentTimeMillis() - unit.toMillis(amount) - 30_000L);
    }

    private static FolderInfo folderInfo(String name) {
        FolderInfo folderInfo = mock(FolderInfo.class);
        when(folderInfo.getName()).thenReturn(name);
        when(folderInfo.getLocalizedName()).thenReturn(name);
        return folderInfo;
    }
}
