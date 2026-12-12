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
*
*/
package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.message.Identity;
import de.dal33t.powerfolder.message.Message;

import java.io.InvalidObjectException;
import java.net.InetSocketAddress;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Base interface for all connection handlers doing basic I/O communication.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.5 $
 */
public interface ConnectionHandler {

    /**
     * PFS-6146: Invalid objects an unauthenticated node ({@link Member#isUnauthenticatedAtServer()}) may send on one
     * connection to a server; the last one closes it.
     */
    int MAX_INVALID_OBJECTS = 3;

    // Basic initalization/shutdown *******************************************

    /**
     * Initalizes the connection handler.
     *
     * @throws ConnectionException
     */
    void init() throws ConnectionException;

    /**
     * Shuts down the connection handler.
     */
    void shutdown();

    /**
     * Shuts down this connection handler by calling shutdown of member. If no
     * associated member is found, the con handler gets directly shut down.
     */
    void shutdownWithMember();

    // Handshake methods ******************************************************

    /**
     * Associates the node with the connection handler IF a positive remote
     * accept is removed. Otherwise the connection try is invalid and can be
     * discarded. Also sends a identity acception to the remote peer.
     *
     * @return true if our identity was accepted and is not connected with the
     *         given node/member
     * @throws ConnectionException
     *             if not accepted
     */
    boolean acceptIdentity(Member node);

    /**
     * Waits until the messages queued before this call left the send queue, at most
     * {@link Constants#SEND_QUEUE_EMPTY_TIMEOUT} seconds; later messages do not prolong the wait (PFC-3678).
     *
     * @return true if they left the queue, false after the timeout, an interrupt or a disconnect
     */
    boolean waitForEmptySendQueue();

    /**
     * PFC-3678: {@link #waitForEmptySendQueue()} of a handler that counts its queued and taken messages. The sender
     * must count a taken message, then {@code notifyAll()} on {@code monitor}.
     *
     * @param taken messages taken from the send queue so far
     * @param queued messages put into the send queue so far
     */
    static boolean awaitQueuedSent(ConnectionHandler handler, Object monitor, AtomicLong taken, AtomicLong queued) {
        long start = System.currentTimeMillis();
        boolean sent = awaitTaken(monitor, taken, queued.get(), handler::isConnected,
            Constants.SEND_QUEUE_EMPTY_TIMEOUT * 1000L);
        long waitedMS = System.currentTimeMillis() - start;
        Logger log = Logger.getLogger(handler.getClass().getName());
        if (waitedMS > 0 && log.isLoggable(Level.FINER)) {
            log.finer(handler.getMember() + ": Waited " + waitedMS + "ms for the send queue, sent: " + sent);
        }
        return sent;
    }

    /**
     * PFC-3678: Waits until {@code taken} reached {@code target}, the connection is gone or the timeout elapsed.
     *
     * @return true if {@code taken} reached {@code target}
     */
    static boolean awaitTaken(Object monitor, AtomicLong taken, long target, BooleanSupplier connected,
        long timeoutMS)
    {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMS);
        synchronized (monitor) {
            while (taken.get() < target && connected.getAsBoolean()) {
                long leftMS = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (leftMS <= 0) {
                    break;
                }
                try {
                    // Bounded: a disconnect does not always notify
                    monitor.wait(Math.min(leftMS, 1000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return taken.get() >= target;
        }
    }

    /**
     * PFS-6146: Logs an invalid object (e.g. a name leaving the folder) with the remote address and decides whether
     * the connection closes:
     * <ul>
     * <li>Before the identity, i.e. before a node is associated ({@code getMember() == null}): at once. The node is
     * associated before our identity reply is sent, so no regular peer sends anything before.</li>
     * <li>From an unauthenticated node at a server ({@link Member#isUnauthenticatedAtServer()}): at the
     * {@link #MAX_INVALID_OBJECTS}th.</li>
     * <li>Else never: a name refused only on this platform (INT-1989, e.g. "Q:A notes" on Windows) comes with
     * regular file lists, and a reconnect would send them again.</li>
     * </ul>
     *
     * @param invalidObjects invalid objects received on this connection so far, this one included
     * @return true if the connection is to be closed
     */
    static boolean closesOnInvalidObject(ConnectionHandler handler, InvalidObjectException e, int invalidObjects) {
        Logger log = Logger.getLogger(handler.getClass().getName());
        String remote = remoteOf(handler);
        Member node = handler.getMember();
        if (node == null) {
            log.warning(remote + ": Connection closed, invalid object before identity: " + e.getMessage());
            return true;
        }
        if (invalidObjects < MAX_INVALID_OBJECTS || !node.isUnauthenticatedAtServer()) {
            log.warning(node.getNick() + " (" + remote + "): Received invalid object, dropped: " + e.getMessage());
            return false;
        }
        log.warning(node.getNick() + " (" + remote + ", no account): Connection closed after " + invalidObjects
            + " invalid objects: " + e.getMessage());
        return true;
    }

    /**
     * PFS-6146: The remote address for the log - behind the WebSocket relay the real client (INT-1992) - or the
     * handler itself if not known.
     */
    static String remoteOf(ConnectionHandler handler) {
        try {
            InetSocketAddress address = handler.getRemoteAddress();
            if (address != null) {
                return address.toString();
            }
        } catch (RuntimeException e) {
            // Closed meanwhile
        }
        return String.valueOf(handler);
    }

    /**
     * Callback method from <code>#Member.completeHandshake()</code>. Called
     * after a successfull handshake. At this point the connection handler can
     * insert a "veto" against this connection, which leads to a disconnect
     * before the node is completely connected.
     * <p>
     * ATTENTION: Never call this method from anywhere else!
     *
     * @return true if this connection is accepted the handshake will be
     *         completed. false when the handshakre should be be aborted and the
     *         member disconnected
     */
    boolean acceptHandshake();

    // Getters/Setters ********************************************************

    /**
     * @return true if the connection is active
     */
    boolean isConnected();

    /**
     * @return false, no encryption supported.
     */
    boolean isEncrypted();

    /**
     * @return the remote socket address (ip/port)
     */
    InetSocketAddress getRemoteAddress();

    /**
     * INT-1849: Whether this node dialled the connection itself. False for a connection accepted by a listener and
     * whenever the direction is not known.
     *
     * @return true if this node opened the connection to the remote address.
     */
    default boolean isOutgoing() {
        return false;
    }

    /**
     * INT-1849: Whether the remote side proved the identity it claims (e.g. its key), before the handshake completes.
     * Checked before a new connection takes over the connection of a connected server.
     *
     * @return true if proved; false if not or if this connection cannot prove an identity.
     */
    default boolean validateIdentity() {
        return false;
    }

    /**
     * @return the remote port to connect to. Returns values <0 if there is no
     *         direct reconnection addres and/or not listening to any port.
     */
    int getRemoteListenerPort();

    /**
     * @return if this connection is on local net
     */
    boolean isOnLAN();

    /**
     * @param onlan
     *            true if this connection had be detected on lan
     */
    void setOnLAN(boolean onlan);

    /**
     * @return the time difference between this client and the remote client in
     *         milliseconds. If the remote client doesn't provide the time info
     *         (security setting or old client) this method returns 0. To check
     *         if the returned value would be valid, call
     *         canMeasureTimeDifference() first.
     */
    long getTimeDeltaMS();

    /**
     * @return true if we can measure the time difference between our location
     *         and the remote location.
     */
    boolean canMeasureTimeDifference();

    /**
     * @return the remote identity of peer
     */
    Identity getIdentity();

    /**
     * @return the member associated with this connection handler.
     */
    Member getMember();

    /**
     * @return our magic id, which has been sent to the remote side
     */
    String getMyMagicId();

    /**
     * @return my Identity sent to the remote side.
     */
    Identity getMyIdentity();

    /**
     * @return the magic id, which has been sent by the remote side
     */
    String getRemoteMagicId();

    /**
     * @return the last time a message was received
     */
    Date getLastKeepaliveMessageTime();

    /**
     * @return the quality of this connection.
     */
    ConnectionQuality getConnectionQuality();

    // IO Operations **********************************************************

    /**
     * Sends a message to the remote peer. Waits until send is complete
     *
     * @param message
     * @throws ConnectionException
     */
    void sendMessage(Message message) throws ConnectionException;

    /**
     * Sends multiple messages ansychron, all with error message = null
     *
     * @param messages
     *            the messages to send
     */
    void sendMessagesAsynchron(Message... messages);
}
