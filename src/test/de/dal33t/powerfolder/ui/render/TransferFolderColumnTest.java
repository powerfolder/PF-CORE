package de.dal33t.powerfolder.ui.render;

import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.transfer.Download;
import de.dal33t.powerfolder.util.Translation;
import org.junit.jupiter.api.Test;

import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.table.TableCellRenderer;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3675: the folder column of the uploads and downloads tables shows an end-to-end encrypted folder without its
 * ".e2ee" suffix, with a lock and the encrypted tooltip; no other cell keeps that lock or tooltip.
 */
public class TransferFolderColumnTest {

    @Test
    public void uploadsShowEncryptedFolderWithoutSuffix() {
        UploadTableCellRenderer renderer = new UploadTableCellRenderer(null);
        assertFolderColumn(renderer);
        assertNoLockAfterFolder(renderer, member());
    }

    @Test
    public void downloadsShowEncryptedFolderWithoutSuffix() {
        DownloadManagerTableCellRenderer renderer = new DownloadManagerTableCellRenderer(null);
        assertFolderColumn(renderer);
        Download download = mock(Download.class);
        Member partner = member();
        when(download.getPartner()).thenReturn(partner);
        assertNoLockAfterFolder(renderer, List.of(download));
    }

    /** The To/From column is rendered by the same renderer: it never keeps the lock of the folder column. */
    private static void assertNoLockAfterFolder(TableCellRenderer renderer, Object partnerValue) {
        JTable table = new JTable();
        assertNotNull(render(renderer, table, folderInfo("00 Shared Vault.e2ee")).getIcon());
        JLabel partner = render(renderer, table, partnerValue);
        assertEquals("partner", partner.getText());
        assertNull(partner.getIcon());
        assertNull(partner.getToolTipText());
    }

    private static Member member() {
        Member member = mock(Member.class);
        when(member.getNick()).thenReturn("partner");
        return member;
    }

    private static void assertFolderColumn(TableCellRenderer renderer) {
        JTable table = new JTable();
        JLabel vault = render(renderer, table, folderInfo("00 Shared Vault.e2ee"));
        assertEquals("00 Shared Vault", vault.getText());
        assertNotNull(vault.getIcon());
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"), vault.getToolTipText());
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"),
            vault.getAccessibleContext().getAccessibleDescription());

        // Rendered again: the tooltip does not pile up
        assertEquals(Translation.get("exp_folder_view.e2ee_tip"),
            render(renderer, table, folderInfo("00 Shared Vault.e2ee")).getToolTipText());

        JLabel plain = render(renderer, table, folderInfo("Docs.e2ee.old"));
        assertEquals("Docs.e2ee.old", plain.getText());
        assertNull(plain.getIcon());
        assertNull(plain.getToolTipText());

        render(renderer, table, folderInfo("00 Shared Vault.e2ee"));
        JLabel size = render(renderer, table, 1024L);
        assertNull(size.getToolTipText());
        assertNull(size.getAccessibleContext().getAccessibleDescription());
    }

    private static JLabel render(TableCellRenderer renderer, JTable table, Object value) {
        return (JLabel) renderer.getTableCellRendererComponent(table, value, false, false, 0, 0);
    }

    private static FolderInfo folderInfo(String name) {
        FolderInfo folderInfo = mock(FolderInfo.class);
        when(folderInfo.getName()).thenReturn(name);
        when(folderInfo.getLocalizedName()).thenReturn(name);
        return folderInfo;
    }
}
