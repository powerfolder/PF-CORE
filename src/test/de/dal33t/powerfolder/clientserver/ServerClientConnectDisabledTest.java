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
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.message.clientserver.AccountDetails;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.security.Token;
import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.LoginUtil;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * INT-2071: server.connect.enabled=false means no connect and no automatic login at runtime. A disabled server
 * drops its stored login tokens, a desktop client keeps them. Enabled, both store the token like before.
 */
public class ServerClientConnectDisabledTest extends ControllerTestCase {
    private final SecurityService securityService = mock(SecurityService.class);
    private final Member server = mock(Member.class);
    private final String username = IdGenerator.makeId();
    private Properties config;
    private ServerClient client;
    private String token;

    @BeforeEach
    void setUpClient() {
        config = new Properties();
        ConfigurationEntry.SERVER_HOST.setValue(config, "127.0.0.1:50125");
        ConfigurationEntry.SERVER_FEDERATED_LOGIN.setValue(config, false);
        ConfigurationEntry.SERVER_CONFIG_UPDATE.setValue(config, false);
        client = new ServerClient(getController(), config);
        client.setServerForTests(server, securityService);

        when(server.isConnected()).thenReturn(true);
        token = newToken();
        Account account = mock(Account.class);
        when(account.isValid()).thenReturn(true);
        when(account.getUsername()).thenReturn(username);
        when(securityService.login(anyString(), any(char[].class))).thenReturn(true);
        when(securityService.login(anyString())).thenReturn(true);
        when(securityService.getAccountDetails()).thenReturn(new AccountDetails(account, 0, 0, false));
        when(securityService.requestToken()).thenReturn(token);
        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), true);
    }

    @Test
    public void clientStoresToken() {
        assertTrue(client.login(username, newPassword()).isValid());

        verify(securityService).requestToken();
        assertEquals(token, ConfigurationEntry.SERVER_CONNECT_TOKEN.getValue(config));
    }

    @Test
    public void serverStoresTokenLikeClient() {
        getController().getMySelf().setServer(true);

        assertTrue(client.login(username, newPassword()).isValid());

        verify(securityService).requestToken();
        assertEquals(token, ConfigurationEntry.SERVER_CONNECT_TOKEN.getValue(config));
        assertFalse(ConfigurationEntry.SERVER_CONNECT_PASSWORD.hasValue(config), "The token replaces the password");
    }

    @Test
    public void autoLoginOnlyWhenEnabled() {
        assertTrue(client.login(username, newPassword()).isValid());
        verify(securityService, times(1)).getAccountDetails();

        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), false);
        client.new AutoLoginTask().run();
        verify(securityService, times(1)).getAccountDetails();

        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), true);
        client.new AutoLoginTask().run();
        verify(securityService, times(2)).getAccountDetails();
    }

    @Test
    public void connectOnlyWhenEnabled() {
        when(server.isConnected()).thenReturn(false);
        when(server.isOnLAN()).thenReturn(true);
        if (!getController().getReconnectManager().isStarted()) {
            getController().getReconnectManager().start();
        }
        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), false);
        client.new ServerConnectTask().run();
        verify(server, never()).markForImmediateConnect();

        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), true);
        client.new ServerConnectTask().run();
        verify(server).markForImmediateConnect();
    }

    /** The token replaced the password before: the username alone is left, a new login is needed to reconnect. */
    @Test
    public void disabledServerDropsStoredTokens() {
        getController().getMySelf().setServer(true);
        ConfigurationEntry.SERVER_CONNECT_USERNAME.setValue(config, username);
        ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(config, newToken());
        ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.setValue(config, newToken());
        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), false);

        assertFalse(client.loginWithLastKnown().isValid());

        verifyNoInteractions(securityService);
        assertFalse(ConfigurationEntry.SERVER_CONNECT_TOKEN.hasValue(config));
        assertFalse(ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.hasValue(config));
        assertFalse(ConfigurationEntry.SERVER_CONNECT_PASSWORD.hasValue(config));
        assertEquals(username, ConfigurationEntry.SERVER_CONNECT_USERNAME.getValue(config));
    }

    @Test
    public void serverConfigCountsBeforeTheServerStarts() {
        getController().getConfig().setProperty("plugin.server.maintenancefolderid", IdGenerator.makeId());
        storeLastLogin();
        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), false);

        assertFalse(client.loginWithLastKnown().isValid());

        assertFalse(ConfigurationEntry.SERVER_CONNECT_TOKEN.hasValue(config));
        assertFalse(ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.hasValue(config));
    }

    @Test
    public void disabledClientKeepsStoredTokens() {
        storeLastLogin();
        ConfigurationEntry.SERVER_CONNECT.setValue(getController(), false);

        assertFalse(client.loginWithLastKnown().isValid());

        verifyNoInteractions(securityService);
        assertTrue(ConfigurationEntry.SERVER_CONNECT_TOKEN.hasValue(config));
        assertTrue(ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.hasValue(config));
    }

    private void storeLastLogin() {
        ConfigurationEntry.SERVER_CONNECT_USERNAME.setValue(config, username);
        ConfigurationEntry.SERVER_CONNECT_PASSWORD.setValue(config, LoginUtil.obfuscate(newPassword()));
        ConfigurationEntry.SERVER_CONNECT_TOKEN.setValue(config, newToken());
        ConfigurationEntry.SERVER_CONNECT_TOKEN_WEBDAV.setValue(config, newToken());
    }

    private String newToken() {
        return Token.newAccessToken(1000L * 60 * 60 * 24 * 30, new AccountInfo(IdGenerator.makeId(), username))
            .generateSecret();
    }

    private static char[] newPassword() {
        return IdGenerator.makeId().toCharArray();
    }
}
