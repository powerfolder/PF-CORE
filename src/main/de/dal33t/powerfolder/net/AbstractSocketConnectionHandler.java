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

import de.dal33t.powerfolder.*;
import de.dal33t.powerfolder.message.*;
import de.dal33t.powerfolder.transfer.LimitedInputStream;
import de.dal33t.powerfolder.transfer.LimitedOutputStream;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.net.NetworkUtil;

import java.io.*;
import java.net.*;
import java.util.Date;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

/**
 * Abstract version of a connection handler acting upon
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.72 $
 */
public abstract class AbstractSocketConnectionHandler extends PFComponent
    implements ConnectionHandler
{

    /** The basic io socket */
    protected final Socket socket;

    /** The assigned member */
    protected Member member;

    // Our identity
    protected Identity myIdentity;

    // Identity of remote peer
    protected Identity identity;
    protected IdentityReply identityReply;
    // The magic id, which has been send to the remote peer
    private String myMagicId;

    protected LimitedOutputStream out;
    protected LimitedInputStream in;
    protected ByteSerializer serializer;

    // The send buffer
    protected Queue<Message> messagesToSendQueue;
    // PFC-3678: Messages put into / taken from the send queue so far
    private final AtomicLong messagesQueued = new AtomicLong();
    private final AtomicLong messagesTaken = new AtomicLong();

    protected boolean started;
    // Flag if client is on lan
    private boolean onLAN;

    // Locks
    protected final Object identityWaiter = new Object();
    protected final Object identityAcceptWaiter = new Object();
    // Lock for sending message
    private final Object sendLock = new Object();
    // PFC-3678: Start of the socket write of the current slice, 0 = none
    private volatile long sliceWriteSince;
    private static final int WRITE_SLICE_BYTES = 64 * 1024;

    /**
     * The current active sender.
     */
    private Runnable sender;

    /**
     * Lock to ensure that modifications to senders are performed by one thread
     * only.
     */
    protected Lock senderSpawnLock;

    // Keepalive stuff
    protected Date lastKeepaliveMessage;

    /**
     * If true all bandwidth limits are omitted, if false it's handled message
     * based
     */
    private boolean omitBandwidthLimit;

    /**
     * Builds a new anonymous connection manager for the socket.
     * <p>
     * Should be called from <code>ConnectionHandlerFactory</code> only.
     *
     * @see ConnectionHandlerFactory
     * @param controller
     *            the controller.
     * @param socket
     *            the socket.
     * @throws ConnectionException
     */
    protected AbstractSocketConnectionHandler(Controller controller,
        Socket socket)
    {
        super(controller);
        this.socket = socket;
        this.serializer = new ByteSerializer();
    }

    // Abstract behaviour *****************************************************

    /**
     * Called before the message gets actally written into the socket.
     *
     * @param message
     *            the message to serialize
     * @return the serialized message
     */
    protected abstract byte[] serialize(Message message)
        throws ConnectionException;

    /**
     * Called when the data got read from the socket. Should re-construct the
     * serialized object from the data.
     *
     * @param data
     *            the serialized data
     * @param len
     *            the actual size of the data in data buffer
     * @return the deserialized object
     */
    protected abstract Object deserialize(byte[] data, int len)
        throws ConnectionException, ClassNotFoundException, InvalidObjectException;

    /**
     * (Optional) Handles the received object.
     *
     * @param obj
     *            the obj that was received
     * @return true if this object/message was handled.
     * @throws ConnectionException
     *             if something is broken.
     */
    protected boolean receivedObject(Object obj) throws ConnectionException {
        return false;
    }

    /**
     * @return an identity that gets send to the remote side.
     */
    protected abstract Identity createOwnIdentity();

    /**
     * @return the internal used serializer
     */
    protected ByteSerializer getSerializer() {
        return serializer;
    }

    /**
     * @return the tcp/ip socket
     */
    protected Socket getSocket() {
        return socket;
    }

    /**
     * Initializes the connection handler.
     *
     * @throws ConnectionException
     */
    @Override
    public void init() throws ConnectionException {
        if (socket == null) {
            throw new NullPointerException("Socket is null");
        }
        if (socket.isClosed() || !socket.isConnected()) {
            throw new ConnectionException("Connection to peer is closed")
                .with(this);
        }
        this.started = true;
        this.identity = null;
        this.identityReply = null;
        this.messagesToSendQueue = new ConcurrentLinkedQueue<Message>();
        this.senderSpawnLock = new ReentrantLock();
        long startTime = System.currentTimeMillis();

        try {
            out = new LimitedOutputStream(getController().getTransferManager()
                .getOutputLimiter(this), stallTracked(socket.getOutputStream()));

            in = new LimitedInputStream(getController().getTransferManager()
                .getInputLimiter(this), socket.getInputStream());
            if (isFiner()) {
                logFiner("Got streams");
            }

            // Pre-Analyse connection
            analyseConnection();

            // Generate magic id, 16 byte * 8 * 8 bit = 1024 bit key
            myMagicId = IdGenerator.makeId() + IdGenerator.makeId()
                + IdGenerator.makeId() + IdGenerator.makeId()
                + IdGenerator.makeId() + IdGenerator.makeId()
                + IdGenerator.makeId() + IdGenerator.makeId();

            // Create identity
            myIdentity = createOwnIdentity();
            if (isFiner()) {
                logFiner("Sending my identity, nick: '"
                    + myIdentity.getMemberInfo().nick + "', ID: "
                    + myIdentity.getMemberInfo().id);
            }

            // Start receiver
            getController().getIOProvider().startIO(new Receiver());

            // Send identity
            sendMessagesAsynchron(myIdentity);
        } catch (IOException e) {
            throw new ConnectionException("Unable to open connection: "
                + e.getMessage(), e).with(this);
        }
        waitForRemoteIdentity();

        if (!isConnected()) {
            shutdown();
            throw new ConnectionException(
                "Remote peer " + socket.getRemoteSocketAddress() +" disconnected while waiting for his identity")
                .with(this);
        }
        if (identity == null || identity.getMemberInfo() == null) {
            throw new ConnectionException(
                "Did not receive a valid identity from peer after 60s")
                .with(this);
        }

        // Check if IP is on LAN
        // onLAN = getController().getBroadcastManager().receivedBroadcastFrom(
        // socket.getInetAddress());
        // logWarning("Received broadcast from ? " + onLAN);

        long took = System.currentTimeMillis() - startTime;
        if (isFiner()) {
            logFiner("Connect took " + took + "ms, time differ: "
                + ((getTimeDeltaMS() / 1000) / 60) + " min, remote ident: "
                + getIdentity());
        }

        // Re-Analyse connection
        analyseConnection();

        // Check this connection for keep-alive
        getController().getIOProvider().startKeepAliveCheck(this);
    }

    /**
     * Shuts down this connection handler by calling shutdown of member. If no
     * associated member is found, the con handler gets directly shut down.
     * <p>
     */
    @Override
    public void shutdownWithMember() {
        Member thisMember = getMember();
        if (thisMember != null) {
            // Shutdown member. This means this connection handler gets shut
            // down by member
            thisMember.shutdown();
        }

        if (started) {
            // Not shutdown yet, just shut down
            shutdown();
        }
    }

    /**
     * Shuts down the connection handler. The member is shut down optionally
     */
    @Override
    public void shutdown() {
        if (!started) {
            return;
        }
        if (isFiner()) {
            logFiner("Shutting down");
        }
        started = false;
        // Clear magic ids
        // myMagicId = null;
        // identity = null;
        // Remove link to member
        setMember(null);
        // Clear send queue
        messagesToSendQueue.clear();

        getController().getIOProvider().removeKeepAliveCheck(this);


        try {
            if (out != null) {
                out.flush();
            }

            // Graceful TCP half-close
            try {
                socket.shutdownOutput();
            } catch (IOException ignore) {
                // On TLS sockets this may throw "unsupported", so ignore
            }
            // No draining here: the receiver thread holds the read lock until a dead peer times out in TCP
        } catch (IOException e) {
            // Ignore
        } finally {
            // Closing the socket wakes up the receiver thread
            try { if (out != null) out.close(); } catch (IOException ignore) {}
            try { if (in != null) in.close(); } catch (IOException ignore) {}

            // Close socket last
            try { if (socket != null) socket.close(); } catch (IOException ignore) {}
        }

        // Trigger all waiting treads
        synchronized (identityWaiter) {
            identityWaiter.notifyAll();
        }
        synchronized (identityAcceptWaiter) {
            identityAcceptWaiter.notifyAll();
        }
        synchronized (messagesToSendQueue) {
            messagesToSendQueue.notifyAll();
        }

        // make sure the garbage collector gets this
        serializer = null;
    }

    /**
     * @return true if the connection is active
     */
    @Override
    public boolean isConnected() {
        return (socket != null && in != null && out != null
            && socket.isConnected() && !socket.isClosed() && serializer != null);
    }

    @Override
    public boolean isEncrypted() {
        return false;
    }

    @Override
    public boolean isOnLAN() {
        return onLAN;
    }

    @Override
    public void setOnLAN(boolean onlan) {
        onLAN = onlan;
        out.setBandwidthLimiter(getController().getTransferManager()
            .getOutputLimiter(this));
        in.setBandwidthLimiter(getController().getTransferManager()
            .getInputLimiter(this));
    }

    public void setMember(Member member) {
        this.member = member;
        // Logic moved into central place <code>Member.isOnLAN()</code>
        // if (!isOnLAN()
        // && member != null
        // && getController().getNodeManager().isNodeOnConfiguredLan(
        // member.getInfo()))
        // {
        // setOnLAN(true);
        // }
    }

    @Override
    public Member getMember() {
        return member;
    }

    /**
     * PFC-3639: Whether this connection runs between two servers.
     * <p>
     * The queue limit guards a server against a peer that does not read fast enough (PFC-2591,
     * PFC-2742) - a client, where dropping the connection costs that client and nothing else.
     * Between two nodes of a cluster the same limit IS the damage: a mount wave queues one message
     * per folder, and cutting the link over it throws the whole tree away. The node reconnects,
     * mounts the tree again and fills the queue again, which is the loop seen in production. What
     * fills the queue there is work the cluster owes itself, so it is allowed to queue up. A peer that
     * stops reading is dropped by the write timeout instead (PFC-3678, {@link #checkServerWriteStall()}).
     *
     * @return true when this node and the node at the other end are both servers
     */
    private boolean isServerToServer() {
        Member remote = member;
        return remote != null && remote.isServer()
            && getController().getMySelf().isServer();
    }

    /**
     * PFC-3678: Between servers a peer that stops reading blocks the sender for good: a socket write has no
     * timeout. Drops a connection whose write stalls, the nodes reconnect and re-sync. Called periodically by the
     * keep-alive check.
     *
     * @return false if the connection was dropped
     */
    boolean checkServerWriteStall() {
        if (!started || !isServerToServer()) {
            return true;
        }
        long since = sliceWriteSince;
        long now = System.currentTimeMillis();
        long timeoutMS = 1000L * ConfigurationEntry.NET_SERVER_WRITE_TIMEOUT_SECONDS.getValueInt(getController());
        if (!isStalled(since, now, timeoutMS)) {
            return true;
        }
        logWarning(getMember() + ": Write stalled for " + (now - since) / 1000 + "s, dropping connection to re-sync");
        try {
            // Unblocks the stalled write right away, the shutdown follows
            socket.close();
        } catch (IOException ignore) {
            // Closed anyway
        }
        getController().getIOProvider().startIO(this::shutdownWithMember);
        return false;
    }

    /**
     * PFC-3678: Whether the socket write of one slice runs longer than the timeout.
     *
     * @param sliceWriteSince start of the socket write in progress, 0 = none
     * @param timeoutMS 0 = no timeout
     */
    static boolean isStalled(long sliceWriteSince, long now, long timeoutMS) {
        return timeoutMS > 0 && sliceWriteSince > 0 && now - sliceWriteSince > timeoutMS;
    }

    /**
     * PFC-3678: Writes to the socket in slices and stamps each one, so a stall is told from a long message. A
     * bandwidth limiter on top waits outside of it.
     *
     * @param socketOut the output stream of the socket
     * @return the stream to put the bandwidth limiter on
     */
    protected OutputStream stallTracked(OutputStream socketOut) {
        return new FilterOutputStream(socketOut) {
            @Override
            public void write(int b) throws IOException {
                sliceWriteSince = System.currentTimeMillis();
                try {
                    out.write(b);
                } finally {
                    sliceWriteSince = 0;
                }
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try {
                    while (len > 0) {
                        int slice = Math.min(len, WRITE_SLICE_BYTES);
                        sliceWriteSince = System.currentTimeMillis();
                        out.write(b, off, slice);
                        off += slice;
                        len -= slice;
                    }
                } finally {
                    sliceWriteSince = 0;
                }
            }
        };
    }

    long getSliceWriteSince() {
        return sliceWriteSince;
    }
    @Override
    public Date getLastKeepaliveMessageTime() {
        return lastKeepaliveMessage;
    }

    /**
     * Reads a specific amout of data from a stream. Wait util enough data is
     * available
     *
     * @param inStr
     *            the inputstream
     * @param buffer
     *            the buffer to put in the data
     * @param offset
     *            the start offset in the buffer
     * @param size
     *            the number of bytes to read
     * @throws IOException
     *             if stream error
     */
    protected void read(InputStream inStr, byte[] buffer, int offset, int size)
        throws IOException
    {
        StreamUtils.read(inStr, buffer, offset, size);
        getController().getTransferManager().getTotalDownloadTrafficCounter()
            .bytesTransferred(size);
    }

    @Override
    public void sendMessage(Message message) throws ConnectionException {
        if (message == null) {
            throw new NullPointerException("Message is null");
        }

        if (!isConnected()) {
            throw new ConnectionException("Connection to remote peer closed")
                .with(this);
        }

        // break if remote peer did no identitfy
        if (identity == null && !(message instanceof Identity)) {
            throw new ConnectionException(
                "Unable to send message, peer did not identify yet").with(this);
        }

        try {
            synchronized (sendLock) {
                if (isFiner()) {
                    logFiner("-- (sending) -> " + message);
                }
                // if (isServer()) {
                // logWarning("-- (sending) -> " + message);
                // }
                if (!isConnected() || !started) {
                    throw new ConnectionException(
                        "Connection to remote peer closed").with(this);
                }

                long start = System.currentTimeMillis();
                // Not limit some pakets
                boolean omittBandwidthLimit = !(message instanceof LimitBandwidth)
                    || this.omitBandwidthLimit;

                byte[] data = serialize(message);

                // Write paket header / total length
                if(null == data) {
                    throw new IllegalStateException("Got null while serializing message: "
                        + message);
                }

                out.write(Convert.convert2Bytes(data.length));
                getController().getTransferManager()
                    .getTotalUploadTrafficCounter()
                    .bytesTransferred(data.length + 4);
                // out.flush();

                // Do some calculations before send
                int offset = 0;

                // if (message instanceof Ping) {
                // logWarning("Ping packet size: " + data.length);
                // }

                int remaining = data.length;
                // synchronized (out) {
                while (remaining > 0) {
                    int allowed = remaining;
                    if (!started) {
                        throw new ConnectionException(
                            "Unable to send message to peer, connection shutdown")
                            .with(member).with(this);
                    }
                    out.write(data, offset, allowed, omittBandwidthLimit);
                    offset += allowed;
                    remaining -= allowed;
                }
                // }

                // No Flush since we are not using bufferstreams no more.
                // out.flush();

                long took = System.currentTimeMillis() - start;
                if (took > 40000 && isFine()) {
                    logFine("Sending (" + data.length + " bytes) took "
                        + took + "ms: " + message + " to " + getMember());
                }
            }
        } catch (IOException e) {
            // shutdown this peer
            shutdownWithMember();
            throw new ConnectionException(
                "Unable to send message to peer, connection closed: "
                    + e.toString(), e).with(member).with(this);
        } catch (ConnectionException e) {
            // Ensure shutdown
            shutdownWithMember();
            throw e;
        } catch (RuntimeException e) {
            logSevere("While sending: " + e, e);
            // Ensure shutdown
            shutdownWithMember();
        }
    }

    @Override
    public void sendMessagesAsynchron(Message... messages) {
        for (Message message : messages) {
            sendMessageAsynchron(message, null);
        }
    }

    /**
     * A message to be send later. code execution does not wait util message was
     * sent successfully
     *
     * @param message
     *            the message to be sent
     * @param errorMessage
     *            the error message to be logged on connection problem
     */
    private void sendMessageAsynchron(Message message, String errorMessage) {
        Reject.ifNull(message, "Message is null");

        senderSpawnLock.lock();
        try {
            messagesToSendQueue.offer(message);
            messagesQueued.incrementAndGet();
            // size() walks the whole queue: count only when the count is used, never render the queue content.
            boolean capped = !isServerToServer();
            boolean fine = isFine();
            int queued = capped || fine ? messagesToSendQueue.size() : 0;
            if (fine && queued > Constants.WARN_MESSAGES_IN_SEND_QUEUE) {
                logFine("Many messages in send queue: " + queued);
            }
            // PFC-2591/PFC-2742: Start
            if (capped && queued > Constants.MAX_MESSAGES_IN_SEND_QUEUE) {
                String msg = "Disconnecting " + getIdentity() + ": Too many messages in send queue: " + queued;
                logWarning(msg);
                Runnable shutdownWithMember = new Runnable() {
                    @Override
                    public void run() {
                        shutdownWithMember();
                    }
                };
                getController().getIOProvider().startIO(shutdownWithMember);
                return;
            }
            // PFC-2591/PFC-2742: End
            if (sender == null) {
                sender = new Sender();
                getController().getIOProvider().startIO(sender);
            }
        } finally {
            senderSpawnLock.unlock();
        }
    }

    @Override
    public long getTimeDeltaMS() {
        if (identity.getTimeGMT() == null)
            return 0;
        return myIdentity.getTimeGMT().getTimeInMillis()
            - identity.getTimeGMT().getTimeInMillis();
    }

    @Override
    public boolean canMeasureTimeDifference() {
        return identity.getTimeGMT() != null;
    }

    @Override
    public Identity getIdentity() {
        return identity;
    }

    @Override
    public Identity getMyIdentity() {
        return myIdentity;
    }

    @Override
    public String getMyMagicId() {
        return myMagicId;
    }

    @Override
    public String getRemoteMagicId() {
        return identity != null ? identity.getMagicId() : null;
    }

    @Override
    public ConnectionQuality getConnectionQuality() {
        // When acting as HTTP tunnel. The other side is a socket connector.
        if (identity != null && identity.isTunneled()) {
            return ConnectionQuality.POOR;
        }
        return ConnectionQuality.GOOD;
    }

    /**
     * Waits until we received the remote identity
     */
    protected void waitForRemoteIdentity() {
        synchronized (identityWaiter) {
            if (identity == null) {
                // wait for remote identity
                try {
                    identityWaiter.wait(60000);
                } catch (InterruptedException e) {
                    // Ignore
                    logFiner("InterruptedException", e);
                }
            }
        }
    }

    @Override
    public boolean acceptIdentity(Member node) {
        Reject.ifNull(node, "node is null");
        // Connect member with this node
        member = node;

        // now handshake
        if (isFiner()) {
            logFiner("Sending accept of identity to " + this);
        }
        sendMessagesAsynchron(IdentityReply.accept());

        // wait for accept of our identity
        long start = System.currentTimeMillis();
        synchronized (identityAcceptWaiter) {
            if (identityReply == null) {
                try {
                    identityAcceptWaiter.wait(60000);
                } catch (InterruptedException e) {
                    logFiner("InterruptedException", e);
                }
            }
        }

        long took = (System.currentTimeMillis() - start) / 1000;
        if (identityReply != null && !identityReply.accepted) {
            logWarning("Remote peer '" + node + "' rejected our connection: "
                + identityReply.message);
            member = null;
            return false;
        }

        if (!isConnected()) {
            if (isFiner()) {
                logFiner("Remote member disconnected while waiting for identity reply. "
                    + identity);
            }
            member = null;
            return false;
        }

        if (identityReply == null) {
            logFine("Did not receive a identity reply after " + took
                + "s. Connected? " + isConnected() + ". remote id: " + identity);
            member = null;
            return false;
        }

        if (identityReply.accepted) {
            if (isFiner()) {
                logFiner("Identity accepted by remote peer. " + this);
            }
        } else {
            member = null;
            logWarning("Identity rejected by remote peer. " + this);
        }

        return identityReply.accepted;
    }

    @Override
    public boolean waitForEmptySendQueue() {
        return ConnectionHandler.awaitQueuedSent(this, messagesToSendQueue, messagesTaken, messagesQueued);
    }

    /**
     * Analysese the connection of the user
     */
    private void analyseConnection() {
        if (Feature.CORRECT_LAN_DETECTION.isDisabled()) {
            logFine("ON LAN because of correct connection analyse disabled");
            setOnLAN(true);
            return;
        }
        if (Feature.CORRECT_INTERNET_DETECTION.isDisabled()) {
            logFine("ON Internet because of correct connection analyse disabled");
            setOnLAN(false);
            return;
        }
        if (identity != null && identity.isTunneled()) {
            setOnLAN(false);
            return;
        }
        if (getRemoteAddress() != null
            && getRemoteAddress().getAddress() != null)
        {
            InetAddress adr = getRemoteAddress().getAddress();
            setOnLAN(getController().getNodeManager().isOnLANorConfiguredOnLAN(
                adr));
            // Check if the remote address is one of this machine's
            // interfaces.
            try {
                omitBandwidthLimit = NetworkUtil.isFromThisComputer(socket
                    .getInetAddress());
            } catch (SocketException e) {
                logSevere("Omitting bandwidth", e);
            }
        }

        if (isFiner()) {
            logFiner("analyse connection: lan: " + onLAN);
        }
    }

    @Override
    public boolean acceptHandshake() {
        return true;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
        return (InetSocketAddress) socket.getRemoteSocketAddress();
    }

    /**
     * INT-1849: Only a socket dialled by {@link ConnectionHandlerFactory} counts as outgoing, an accepted one never.
     */
    @Override
    public boolean isOutgoing() {
        return socket instanceof ConnectionHandlerFactory.OutgoingSocket;
    }

    @Override
    public int getRemoteListenerPort() {
        if (identity == null || identity.getMemberInfo() == null
            || identity.getMemberInfo().getConnectAddress() == null)
        {
            return -1;
        }
        if (identity.isTunneled()) {
            // No reconnection available to a tunneled connection.
            return -1;
        }

        return identity.getMemberInfo().getConnectAddress().getPort();
    }

    /**
     * Logs a connection closed event
     *
     * @param e
     */
    protected void logConnectionClose(Exception e) {
        Member logMember = member;
        Identity thisIdentity = identity;
        if (logMember == null && thisIdentity != null) {
            logMember = thisIdentity.getMemberInfo().getNode(getController(), true);
        }
        String msg = "Connection closed to "
                + ((logMember == null) ? this.toString() : logMember.toString());

        boolean serverProblem = logMember != null
                && logMember.isServer()
                && !logMember.isMySelf()
                && !logMember.isConnected()
                && !getController().isShuttingDown()
                && getController().isStarted()
                && !(e instanceof EOFException);
        Level level = serverProblem ? logMember.nextConnectionProblemLevel(Member.CONNECTION_CLOSED) : Level.FINE;

        msg += ". Caused by ";
        if (logMember != null && logMember.getLastProblem() != null) {
            msg += logMember.getLastProblem();
            msg += ", ";
        }
        if (e instanceof ConnectionException) {
            msg += e.getCause();
        } else if (e != null) {
            msg += e.toString();
        }
        if (isLog(level)) {
            logIt(level, msg, null);
        }
        if (isFiner() && e != null) {
            logFiner("Exception", e);
        }
    }

    // General ****************************************************************

    @Override
    public String toString() {
        if (socket == null) {
            return "-disconnected-";
        }
        synchronized (socket) {
            return socket.getInetAddress() + ":" + socket.getPort();
        }
    }

    // Inner classes **********************************************************

    /**
     * The sender class, handles all asynchron messages
     *
     * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
     * @version $Revision: 1.72 $
     */
    class Sender implements Runnable {
        @Override
        public void run() {
            if (isFiner()) {
                logFiner("Asynchron message send triggered, sending "
                    + messagesToSendQueue.size() + " message(s)");
            }

            if (!isConnected()) {
                // Client disconnected, stop
                if (isFiner()) {
                    logFiner("Peer disconnected while sender got active. Msgs in queue: " + messagesToSendQueue.size());
                }
                return;
            }

            Message msg;
            while (true) {
                senderSpawnLock.lock();
                msg = messagesToSendQueue.poll();
                if (msg != null) {
                    messagesTaken.incrementAndGet();
                }
                synchronized (messagesToSendQueue) {
                    messagesToSendQueue.notifyAll();
                }
                if (msg == null) {
                    sender = null;
                    senderSpawnLock.unlock();
                    break;
                }
                senderSpawnLock.unlock();

                if (!started) {
                    logFine("Peer shutdown while sending: " + msg);
                    senderSpawnLock.lock();
                    sender = null;
                    senderSpawnLock.unlock();
                    shutdownWithMember();
                    break;
                }
                try {
                    sendMessage(msg);
                } catch (ConnectionException e) {
                    logFine("Unable to send message asynchronly. " + e);
                    logFiner("ConnectionException", e);
                    senderSpawnLock.lock();
                    sender = null;
                    senderSpawnLock.unlock();
                    shutdownWithMember();
                    // Stop thread execution
                    break;
                } catch (Throwable t) {
                    logSevere("Unable to send message asynchronly. " + t, t);
                    senderSpawnLock.lock();
                    sender = null;
                    senderSpawnLock.unlock();
                    shutdownWithMember();
                    // Stop thread execution
                    break;
                }
            }
        }
    }

    /**
     * Receiver, responsible to deserialize messages
     *
     * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
     * @version $Revision: 1.72 $
     */
    class Receiver implements Runnable {
        @Override
        public void run() {
            byte[] sizeArr = new byte[4];
            int refusedMessages = 0;
            int invalidObjects = 0;
            while (started) {
                // check connection status
                if (!isConnected()) {
                    break;
                }

                try {
                    // Read data header, total size
                    read(in, sizeArr, 0, sizeArr.length);
                    int totalSize = Convert.convert2Int(sizeArr);
                    if (!started) {
                        // Do not process this message
                        break;
                    }
                    if (totalSize == -1393754107) {
                        throw new IOException("Client has old protocol version");
                    }
                    if (totalSize == -1) {
                        break;
                    }
                    if (totalSize <= 0) {
                        throw new IOException("Illegal paket size: "
                            + totalSize);
                    }

                    ByteSerializer thisSerializer = serializer;
                    if (thisSerializer == null) {
                        throw new EOFException();
                    }
                    byte[] data = thisSerializer.read(in, totalSize);
                    Object obj = deserialize(data, totalSize);

                    lastKeepaliveMessage = new Date();
                    getController().getTransferManager()
                        .getTotalDownloadTrafficCounter()
                        .bytesTransferred(totalSize);

                    if (isFiner()) {
                        logFiner("<- (received, "
                            + Format.formatBytes(totalSize) + ") - " + obj);
                    }

                    if (!getController().isStarted()) {
                        logFiner("Peer still active, shutting down "
                            + getMember());
                        break;
                    }

                    if (obj instanceof Identity) {
                        if (isFiner()) {
                            logFiner("Received remote identity: " + obj);
                        }

                        // Trigger identitywaiter
                        synchronized (identityWaiter) {
                            // the remote identity
                            identity = (Identity) obj;
                            identityWaiter.notifyAll();
                        }
                        // Get magic id
                        if (isFiner()) {
                            logFiner("Received magicId: "
                                + identity.getMagicId());
                        }
                    } else if (obj instanceof IdentityReply) {
                        if (isFiner()) {
                            logFiner("Received identity reply: " + obj);
                        }
                        // Trigger identity accept waiter
                        synchronized (identityAcceptWaiter) {
                            // remote side accpeted our identity
                            identityReply = (IdentityReply) obj;
                            identityAcceptWaiter.notifyAll();
                        }
                    } else if (obj instanceof Pong) {
                        // Do nothing.
                        // TRAC #812: Ping is answered on Member, not here!

                    } else if (obj instanceof Problem) {
                        Problem problem = (Problem) obj;
                        if (member != null) {
                            member.handleMessage(problem,
                                AbstractSocketConnectionHandler.this);
                        } else {
                            logFine("("
                                + (identity != null
                                    ? identity.getMemberInfo().nick
                                    : "-") + ") Problem received: "
                                + problem.message);
                            if (problem.fatal) {
                                // Fatal problem, disconnecting
                                break;
                            }
                        }
                    } else if (receivedObject(obj)) {
                        // The object was handled by the subclass.
                        // OK pass through
                    } else if (obj instanceof Message) {

                        Member thisMember = member;
                        if (thisMember != null) {
                            thisMember.handleMessage((Message) obj,
                                AbstractSocketConnectionHandler.this);
                        } else if (!isConnected()) {
                            // Simply break. Already disconnected
                            break;
                        } else {
                            if (lastKeepaliveMessage == null) {
                                logWarning("Connection closed, message received, before peer identified itself: " + obj);
                            }
                            // connection closed
                            break;
                        }
                    } else {
                        logWarning("Received unknown message from peer: " + obj);
                    }
                } catch (SocketTimeoutException e) {
                    logFiner("Socket timeout on read, not disconnecting. " + e);
                } catch (SocketException e) {
                    logConnectionClose(e);
                    // connection closed
                    break;
                } catch (EOFException e) {
                    logConnectionClose(e);
                    // connection closed
                    break;
                } catch (InvalidClassException e) {
                    logFiner("InvalidClassException", e);
                    Member node = getMember();
                    String remote = ConnectionHandler.remoteOf(AbstractSocketConnectionHandler.this);
                    String from = node != null ? node.getNick() + " (" + remote + ")" : remote;
                    if (node == null) {
                        // Before the identity (no node associated, see ConnectionHandler#closesOnInvalidObject) nobody
                        // sends stray classes: close, so the allow-list can't be probed.
                        logWarning(from + ": Connection closed, refused packet/class before identity: "
                            + e.getMessage());
                        break;
                    }
                    // Message was read completely, the stream stays in sync. Do not break connection:
                    // a stray class (e.g. a Hibernate proxy) must not drop the peer. Warn once per connection.
                    if (refusedMessages++ == 0) {
                        logWarning(from + ": Refused packet/class, message skipped: " + e.getMessage());
                    } else {
                        logFine(from + ": Refused packet/class #" + refusedMessages + ", message skipped: "
                            + e.getMessage());
                    }
                } catch (InvalidObjectException e) {
                    logFiner("InvalidObjectException", e);
                    // Message was read completely, the stream stays in sync: dropped, closed only if suspicious
                    if (ConnectionHandler.closesOnInvalidObject(AbstractSocketConnectionHandler.this, e,
                        ++invalidObjects))
                    {
                        break;
                    }
                } catch (IOException e) {
                    logFiner("IOException", e);
                    logConnectionClose(e);
                    break;
                } catch (ConnectionException e) {
                    logFiner("ConnectionException", e);
                    logConnectionClose(e);
                    break;
                } catch (ClassNotFoundException e) {
                    logFiner("ClassNotFoundException", e);
                    logWarning("Received unknown packet/class: "
                        + e.getMessage() + " from "
                        + AbstractSocketConnectionHandler.this);
                    // do not break connection
                } catch (RuntimeException e) {
                    logSevere("While receiving: " + e, e);
                    shutdownWithMember();
                    break;
                }
            }

            // Shut down
            shutdownWithMember();
        }
    }
}
