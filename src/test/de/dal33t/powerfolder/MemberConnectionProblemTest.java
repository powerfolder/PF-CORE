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
package de.dal33t.powerfolder;

import de.dal33t.powerfolder.light.MemberInfo;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * INT-2000: A failing connection to a server is warned once per condition until the next completed handshake.
 */
public class MemberConnectionProblemTest {

    private final Member server = new Member(mock(Controller.class), new MemberInfo("server", "SERVER_ID", null));

    @Test
    public void testWarnedOncePerCondition() {
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
        assertEquals(Level.FINE, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED), "Every reconnect again");
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel("Identity not accepted"), "Another condition");
        assertEquals(Level.FINE, server.nextConnectionProblemLevel("Identity not accepted"));
    }

    @Test
    public void testWarnedAgainAfterCompletedHandshake() {
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
        server.resetConnectionProblems();
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
    }

    @Test
    public void testOtherServerWarnedToo() {
        Member other = new Member(mock(Controller.class), new MemberInfo("other", "OTHER_ID", null));
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
        assertEquals(Level.WARNING, other.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
    }

    @Test
    public void testNewSourceHostWarnedAgain() {
        InetSocketAddress first = new InetSocketAddress("10.0.0.1", 7000);
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.PUBLIC_KEY_MISMATCH, first));
        assertEquals(Level.FINE, server.nextConnectionProblemLevel(Member.PUBLIC_KEY_MISMATCH,
            new InetSocketAddress("10.0.0.1", 7001)), "Same host, other port");
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.PUBLIC_KEY_MISMATCH,
            new InetSocketAddress("10.0.0.2", 7000)), "Another host");
    }

    @Test
    public void testWarnedConditionsCapped() {
        for (int i = 0; i < ConnectionProblemWarnings.MAX_CONDITIONS; i++) {
            assertEquals(Level.WARNING, server.nextConnectionProblemLevel("Problem " + i));
        }
        assertEquals(Level.FINE, server.nextConnectionProblemLevel("Problem a"), "Beyond the cap");
        assertEquals(Level.FINE, server.nextConnectionProblemLevel("Problem b"));
        server.resetConnectionProblems();
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel("Problem a"), "After a handshake");
    }

    @Test
    public void testSecurityProblemsNeverCapped() {
        for (int i = 0; i <= ConnectionProblemWarnings.MAX_CONDITIONS; i++) {
            assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.PUBLIC_KEY_MISMATCH,
                new InetSocketAddress("10.0.0." + i, 7000)), "Host " + i);
        }
        assertEquals(Level.WARNING, server.nextConnectionProblemLevel(Member.CONNECTION_CLOSED),
            "Not counted for the cap of the other problems");
    }

    @Test
    public void testLoggedWithTheNickOnce() {
        // A real subclass, no spy: the test runs with the Mockito of the hotfix lines too
        Member node = new Member(mock(Controller.class), new MemberInfo("server", "SERVER_ID", null)) {
            @Override
            public boolean isServer() {
                return true;
            }
        };
        List<LogRecord> records = new ArrayList<>();
        Handler collector = new Handler() {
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
        // Named after the class of the node
        Logger log = Logger.getLogger(node.getClass().getName());
        Level levelBefore = log.getLevel();
        log.setLevel(Level.ALL);
        log.addHandler(collector);
        try {
            node.logConnectionProblem("Unable to connect", "Server of this cluster not reachable by TCP at /10.0.0.3");
            node.logConnectionProblem("Unable to connect", "Server of this cluster not reachable by TCP at /10.0.0.3");
        } finally {
            log.removeHandler(collector);
            log.setLevel(levelBefore);
        }
        assertEquals(2, records.size(), records.toString());
        assertEquals(Level.WARNING, records.get(0).getLevel());
        assertEquals("server: Server of this cluster not reachable by TCP at /10.0.0.3", records.get(0).getMessage());
        assertEquals(Level.FINE, records.get(1).getLevel(), "Then FINE");
    }
}
