/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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
package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.MemberInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InvalidObjectException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFS-6146: An invalid object is logged with the remote address. It closes the connection at once before the
 * identity; after it only from a node unauthenticated at a server, at the
 * {@link ConnectionHandler#MAX_INVALID_OBJECTS}th. Regular peers (e.g. a name refused only on Windows, INT-1989) stay.
 */
public class InvalidObjectConnectionTest {

    private static final InetSocketAddress REMOTE = new InetSocketAddress("10.0.0.7", 4711);

    private final Controller controller = mock(Controller.class);
    private final ConnectionHandler handler = mock(ConnectionHandler.class);
    private final InvalidObjectException invalid = new InvalidObjectException("relativeName escapes the folder: ../x");
    private final List<LogRecord> records = new ArrayList<>();
    private final Handler collector = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private Logger log;
    private Level levelBefore;

    @BeforeEach
    public void setUp() {
        // A real subclass, no spy: the test runs with the Mockito of the hotfix lines too
        Member mySelf = new Member(controller, new MemberInfo("myself", "MYSELF_ID", null)) {
            @Override
            public boolean isServer() {
                return true;
            }
        };
        when(controller.getMySelf()).thenReturn(mySelf);
        when(controller.getOSClient()).thenReturn(mock(ServerClient.class));
        when(handler.getRemoteAddress()).thenReturn(REMOTE);

        log = Logger.getLogger(handler.getClass().getName());
        levelBefore = log.getLevel();
        log.setLevel(Level.ALL);
        log.addHandler(collector);
    }

    @AfterEach
    public void tearDown() {
        log.removeHandler(collector);
        log.setLevel(levelBefore);
    }

    @Test
    public void testClosedAtOnceBeforeIdentity() {
        assertTrue(ConnectionHandler.closesOnInvalidObject(handler, invalid, 1));
        assertEquals(1, records.size(), records.toString());
        assertEquals(Level.WARNING, records.get(0).getLevel());
        assertTrue(records.get(0).getMessage().startsWith(REMOTE + ": "), records.get(0).getMessage());
        assertTrue(records.get(0).getMessage().contains("relativeName escapes the folder"));
    }

    @Test
    public void testUnauthenticatedNodeClosedAtLimit() {
        when(handler.getMember()).thenReturn(node(false, null));

        for (int i = 1; i < ConnectionHandler.MAX_INVALID_OBJECTS; i++) {
            assertFalse(ConnectionHandler.closesOnInvalidObject(handler, invalid, i), "Invalid object #" + i);
        }
        assertTrue(ConnectionHandler.closesOnInvalidObject(handler, invalid, ConnectionHandler.MAX_INVALID_OBJECTS));

        assertEquals(ConnectionHandler.MAX_INVALID_OBJECTS, records.size(), records.toString());
        for (LogRecord record : records) {
            assertEquals(Level.WARNING, record.getLevel());
            assertTrue(record.getMessage().startsWith("node (" + REMOTE), record.getMessage());
        }
        String closed = records.get(records.size() - 1).getMessage();
        assertTrue(closed.contains("no account") && closed.contains("Connection closed"), closed);
    }

    @Test
    public void testServerNeverClosed() {
        when(handler.getMember()).thenReturn(node(true, null));

        assertNeverClosed();
    }

    @Test
    public void testLoggedInNodeNeverClosed() {
        when(handler.getMember()).thenReturn(node(false, new AccountInfo("ACCOUNT_OID", "account-name")));

        assertNeverClosed();
    }

    @Test
    public void testHandlerLoggedWithoutRemoteAddress() {
        when(handler.getRemoteAddress()).thenReturn(null);

        assertTrue(ConnectionHandler.closesOnInvalidObject(handler, invalid, 1));
        assertTrue(records.get(0).getMessage().startsWith(handler + ": "), records.get(0).getMessage());
    }

    private void assertNeverClosed() {
        for (int i = 1; i <= ConnectionHandler.MAX_INVALID_OBJECTS + 1; i++) {
            assertFalse(ConnectionHandler.closesOnInvalidObject(handler, invalid, i), "Invalid object #" + i);
        }
        assertEquals(ConnectionHandler.MAX_INVALID_OBJECTS + 1, records.size(), "Each one warned: " + records);
        assertTrue(records.get(0).getMessage().startsWith("node (" + REMOTE), records.get(0).getMessage());
    }

    private Member node(boolean server, AccountInfo account) {
        return new Member(controller, new MemberInfo("node", "NODE_ID", null)) {
            @Override
            public boolean isServer() {
                return server;
            }

            @Override
            public AccountInfo getAccountInfo() {
                return account;
            }
        };
    }
}
