package de.dal33t.powerfolder.ui.notices;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.Translation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3672: the notice about a new folder shows an end-to-end encrypted folder without its ".e2ee" suffix.
 */
public class FolderAutoCreateNoticeTest {

    @Test
    public void encryptedFolderShowsWithoutSuffix() {
        String summary = noticeFor("00 Shared Vault.e2ee").getSummary();
        assertEquals(text("00 Shared Vault"), summary);
        assertTrue(summary.contains("00 Shared Vault"), summary);
        assertFalse(summary.contains(".e2ee"), summary);
        assertEquals(text("Docs (owner)"), noticeFor("Docs.e2ee (owner)").getSummary());
    }

    @Test
    public void plainFolderShowsItsName() {
        assertEquals(text("Docs.e2ee.old"), noticeFor("Docs.e2ee.old").getSummary());
    }

    private static String text(String shownName) {
        return Translation.get("folder_auto_create_notice.text", shownName);
    }

    private static FolderAutoCreateNotice noticeFor(String folderName) {
        FolderInfo folderInfo = mock(FolderInfo.class);
        when(folderInfo.getName()).thenReturn(folderName);
        when(folderInfo.getLocalizedName()).thenReturn(folderName);
        return new FolderAutoCreateNotice(folderInfo);
    }
}
