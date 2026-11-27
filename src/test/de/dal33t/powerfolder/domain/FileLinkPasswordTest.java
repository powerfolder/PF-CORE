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
package de.dal33t.powerfolder.domain;

import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.light.ServerInfo;
import de.dal33t.powerfolder.message.clientserver.ShareLinkInfo;
import de.dal33t.powerfolder.util.LoginUtil;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;

import static org.junit.Assert.*;

/**
 * INT-1989: the password of a protected link never leaves the server.
 */
public class FileLinkPasswordTest {

    private FileLink link;

    @Before
    public void setUp() throws Exception {
        link = new FileLink(FileInfoFactory.lookupInstance(FolderInfoFactory.newTopFolder("Link"), "a.txt"), true);
        Field password = FileLink.class.getDeclaredField("password");
        password.setAccessible(true);
        password.set(link, "SHA-256:salt:" + LoginUtil.hash(LoginUtil.SHA256_HASH_DIGEST, "secret", "salt"));
    }

    /**
     * INT-1989: A device gets the placeholder of a set password, never its hash - and the placeholder reads as a hash,
     * so a device sending it back unchanged keeps the password of the link.
     */
    @Test
    public void testShareLinkInfoCarriesNoPassword() {
        ServerInfo serverInfo = ServerInfo.newFederatedService("https://pf.example.com", null);
        assertEquals(ShareLinkInfo.PASSWORD_SET, link.toShareLinkInfo(serverInfo).getPassword());
        assertTrue(ShareLinkInfo.PASSWORD_SET.startsWith(LoginUtil.SHA256_HASH_DIGEST));
        assertTrue(link.isCorrectPassword("secret"));
        assertFalse(link.isCorrectPassword(ShareLinkInfo.PASSWORD_SET));

        FileLink open = new FileLink(FileInfoFactory.lookupInstance(FolderInfoFactory.newTopFolder("Open"), "b.txt"),
            true);
        assertNull("No password, no placeholder", open.toShareLinkInfo(serverInfo).getPassword());
    }
}
