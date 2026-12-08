package de.dal33t.powerfolder.ui.notices;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.message.Invitation;
import de.dal33t.powerfolder.util.Translation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3672: the notice of a received invitation shows an end-to-end encrypted folder without its ".e2ee" suffix.
 */
public class InvitationNoticeTest {

    @Test
    public void encryptedFolderShowsWithoutSuffix() {
        Invitation invitation = invitation("00 Shared Vault.e2ee");
        InvitationNotice notice = new InvitationNotice(invitation);
        String summary = notice.getSummary();
        assertEquals(Translation.get("notice.invitation.summary", "sender", "00 Shared Vault"), summary);
        assertTrue(summary.contains("00 Shared Vault"), summary);
        assertFalse(summary.contains(".e2ee"), summary);
        assertEquals(Translation.get("notice.invitation.title"), notice.getTitle());
        assertSame(invitation, notice.getPayload(null));
    }

    @Test
    public void plainFolderShowsItsName() {
        assertEquals(Translation.get("notice.invitation.summary", "sender", "Docs.e2ee.old"),
            new InvitationNotice(invitation("Docs.e2ee.old")).getSummary());
    }

    private static Invitation invitation(String folderName) {
        FolderInfo folderInfo = mock(FolderInfo.class);
        when(folderInfo.getName()).thenReturn(folderName);
        when(folderInfo.getLocalizedName()).thenReturn(folderName);
        Invitation invitation = mock(Invitation.class);
        when(invitation.getSender()).thenReturn("sender");
        invitation.folder = folderInfo;
        return invitation;
    }
}
