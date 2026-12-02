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
import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.test.TwoControllerTestCase;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * INT-2000: Only a completed handshake warns the connection problems of a node again, a failed connection not.
 */
public class MemberConnectionProblemResetTest extends TwoControllerTestCase {

    @Test
    public void testResetByCompletedHandshakeOnly() throws Exception {
        MemberInfo unreachableInfo = new MemberInfo("unreachable", IdGenerator.makeId(), null);
        unreachableInfo.setConnectAddress(new InetSocketAddress("127.0.0.1", 1));
        Member unreachable = getContollerBart().getNodeManager().addNode(unreachableInfo);
        unreachable.setServer(true);
        assertFalse(unreachable.reconnect().isSuccess(), "Nothing listens there");
        assertFalse(unreachable.reconnect().isSuccess());
        assertEquals(Level.FINE, unreachable.nextConnectionProblemLevel(Member.UNABLE_TO_CONNECT),
            "Recorded by the first failed connect, not reset by the second");

        Member lisa = getContollerBart().getNodeManager().addNode(getContollerLisa().getMySelf().getInfo());
        assertEquals(Level.WARNING, lisa.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
        assertEquals(Level.FINE, lisa.nextConnectionProblemLevel(Member.CONNECTION_CLOSED));
        connectBartAndLisa();
        assertEquals(Level.WARNING, lisa.nextConnectionProblemLevel(Member.CONNECTION_CLOSED), "Completed: reset");
    }
}
