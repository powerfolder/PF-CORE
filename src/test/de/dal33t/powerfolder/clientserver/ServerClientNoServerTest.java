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
package de.dal33t.powerfolder.clientserver;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.net.ConnectionHandler;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PF-1972: An empty server.host means no server: nothing is resolved and incoming connections are still checked.
 */
public class ServerClientNoServerTest extends ControllerTestCase {

    @Test
    public void emptyHostHasNoServerAddress() {
        Properties config = new Properties();
        ConfigurationEntry.SERVER_HOST.setValue(config, "");
        ServerClient client = new ServerClient(getController(), config);

        assertNull(client.getServer().getReconnectAddress());
        assertTrue(ServerClient.isTempServerNode(client.getServer()));
        ConnectionHandler incoming = mock(ConnectionHandler.class);
        when(incoming.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 50123));
        assertFalse(client.isPrimaryServer(incoming));
    }

    @Test
    public void configuredHostIsTheServer() {
        Properties config = new Properties();
        ConfigurationEntry.SERVER_HOST.setValue(config, "127.0.0.1:50124");
        ServerClient client = new ServerClient(getController(), config);

        assertEquals(new InetSocketAddress("127.0.0.1", 50124), client.getServer().getReconnectAddress());
        ConnectionHandler incoming = mock(ConnectionHandler.class);
        when(incoming.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 50124));
        assertTrue(client.isPrimaryServer(incoming));
    }
}
