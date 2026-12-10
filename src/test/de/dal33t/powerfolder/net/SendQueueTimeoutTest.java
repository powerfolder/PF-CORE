package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.message.Message;
import de.dal33t.powerfolder.message.Ping;
import de.dal33t.powerfolder.transfer.BandwidthLimiter;
import de.dal33t.powerfolder.transfer.BandwidthLimiterInfo;
import de.dal33t.powerfolder.transfer.LimitedOutputStream;
import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.SplitConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PFC-3678: Sending to a busy node never blocks for hours. No Mockito: runs on the release lines as well.
 */
public class SendQueueTimeoutTest {

    @Test
    public void testQueueNeverDrainingReturnsAfterTimeout() {
        Object monitor = new Object();
        long start = System.currentTimeMillis();
        assertFalse(ConnectionHandler.awaitTaken(monitor, new AtomicLong(0), 1, () -> true, 300));
        long took = System.currentTimeMillis() - start;
        assertTrue(took >= 250, "Waited for the timeout: " + took);
        assertTrue(took < 5000, "Returned after the timeout: " + took);
    }

    @Test
    public void testSenderWakesTheWaiterAndLaterMessagesDoNotCount() throws Exception {
        Object monitor = new Object();
        AtomicLong queued = new AtomicLong(2);
        AtomicLong taken = new AtomicLong(0);
        Thread sender = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            // Queued after the wait began: never waited for
            queued.addAndGet(1000);
            // Like the sender of a connection handler: count the taken message, then notify
            for (int i = 0; i < 2; i++) {
                taken.incrementAndGet();
                synchronized (monitor) {
                    monitor.notifyAll();
                }
            }
        });
        sender.start();
        long start = System.currentTimeMillis();
        assertTrue(ConnectionHandler.awaitQueuedSent(handler(true), monitor, taken, queued));
        assertTrue(System.currentTimeMillis() - start < 5000, "Woken by the sender, not by the timeout");
        sender.join();
    }

    @Test
    public void testNothingQueuedAndDisconnectReturnAtOnce() {
        long start = System.currentTimeMillis();
        assertTrue(ConnectionHandler.awaitTaken(new Object(), new AtomicLong(5), 5, () -> true, 30000));
        AtomicBoolean connected = new AtomicBoolean(true);
        Thread disconnect = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            // No notify: a disconnect is seen by the bounded wait
            connected.set(false);
        });
        disconnect.start();
        assertFalse(ConnectionHandler.awaitTaken(new Object(), new AtomicLong(0), 1, connected::get, 30000));
        assertTrue(System.currentTimeMillis() - start < 5000, "Disconnect ends the wait");
    }

    @Test
    public void testInterruptEndsTheWaitAndStaysSet() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(ConnectionHandler.awaitTaken(new Object(), new AtomicLong(0), 1, () -> true, 30000));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void testStallDecision() {
        long now = System.currentTimeMillis();
        assertTrue(AbstractSocketConnectionHandler.isStalled(now - 121000, now, 120000));
        assertFalse(AbstractSocketConnectionHandler.isStalled(now - 60000, now, 120000), "Within the timeout");
        assertFalse(AbstractSocketConnectionHandler.isStalled(0, now, 120000), "No write in progress");
        assertFalse(AbstractSocketConnectionHandler.isStalled(now - 3600000, now, 0), "0 disables it");
    }

    @Test
    public void testBlockedSliceIsTracked() throws Exception {
        AbstractSocketConnectionHandler handler = socketHandler();
        CountDownLatch release = new CountDownLatch(1);
        OutputStream blocking = new OutputStream() {
            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        };
        OutputStream out = handler.stallTracked(blocking);
        long before = System.currentTimeMillis();
        Thread writer = new Thread(() -> {
            try {
                out.write(new byte[10]);
            } catch (IOException e) {
                // Ignore
            }
        });
        writer.start();
        long since = 0;
        for (int i = 0; i < 100 && since == 0; i++) {
            Thread.sleep(20);
            since = handler.getSliceWriteSince();
        }
        assertTrue(since >= before, "Write in progress is stamped");
        assertTrue(AbstractSocketConnectionHandler.isStalled(since, since + 121000, 120000));
        release.countDown();
        writer.join(5000);
        assertEquals(0, handler.getSliceWriteSince(), "Cleared after the write");
    }

    @Test
    public void testLongMessageIsStampedPerSlice() throws Exception {
        AbstractSocketConnectionHandler handler = socketHandler();
        List<Long> stamps = new ArrayList<>();
        OutputStream recording = new OutputStream() {
            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) {
                assertTrue(len <= 64 * 1024, "Written in slices");
                stamps.add(handler.getSliceWriteSince());
            }
        };
        handler.stallTracked(recording).write(new byte[1024 * 1024]);
        assertEquals(16, stamps.size(), "Each slice gets its own stamp, a long message is no stall");
        assertTrue(stamps.stream().allMatch(s -> s > 0));
        assertEquals(0, handler.getSliceWriteSince());
    }

    @Test
    public void testBandwidthLimiterWaitIsNoStall() throws Exception {
        AbstractSocketConnectionHandler handler = socketHandler();
        BandwidthLimiter limiter = new BandwidthLimiter(BandwidthLimiterInfo.LAN_OUTPUT);
        limiter.setAvailable(0);
        AtomicBoolean written = new AtomicBoolean();
        OutputStream sink = new OutputStream() {
            @Override
            public void write(int b) {
                written.set(true);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                written.set(true);
            }
        };
        LimitedOutputStream out = new LimitedOutputStream(limiter, handler.stallTracked(sink));
        Thread writer = new Thread(() -> {
            try {
                out.write(new byte[10], 0, 10, false);
            } catch (IOException e) {
                // Ignore
            }
        });
        writer.start();
        Thread.sleep(300);
        assertFalse(written.get(), "Still waiting for bandwidth");
        assertEquals(0, handler.getSliceWriteSince(), "Waiting for bandwidth is no write in progress");
        limiter.setAvailable(BandwidthLimiter.UNLIMITED);
        writer.join(5000);
        assertTrue(written.get());
    }

    @Test
    public void testSyncSendFailsWhenEarlierMessagesStayQueued() throws Exception {
        List<Message> sent = new ArrayList<>();
        Member node = nodeWithPeer(false, sent);
        ConnectionException e = assertThrows(ConnectionException.class, () -> node.sendMessage(new Ping(1)));
        assertTrue(e.getMessage().contains("still queued"), e.getMessage());
        assertTrue(sent.isEmpty(), "Not sent behind the queue's back");

        Thread.currentThread().interrupt();
        try {
            e = assertThrows(ConnectionException.class, () -> node.sendMessage(new Ping(1)));
            assertTrue(e.getMessage().contains("Interrupted"), e.getMessage());
        } finally {
            Thread.interrupted();
        }

        Member drained = nodeWithPeer(true, sent);
        drained.sendMessage(new Ping(2));
        assertEquals(1, sent.size());
    }

    private static Controller controller() throws Exception {
        Controller controller = new Controller();
        Field config = Controller.class.getDeclaredField("config");
        config.setAccessible(true);
        config.set(controller, new SplitConfig());
        return controller;
    }

    private static AbstractSocketConnectionHandler socketHandler() throws Exception {
        return new PlainSocketConnectionHandler(controller(), new Socket());
    }

    private static ConnectionHandler handler(boolean drains) {
        return handler(drains, new ArrayList<>());
    }

    private static ConnectionHandler handler(boolean drains, List<Message> sent) {
        return (ConnectionHandler) Proxy.newProxyInstance(ConnectionHandler.class.getClassLoader(),
            new Class<?>[]{ConnectionHandler.class}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "isConnected":
                        return true;
                    case "waitForEmptySendQueue":
                        return drains && !Thread.currentThread().isInterrupted();
                    case "sendMessage":
                        sent.add((Message) args[0]);
                        return null;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    case "toString":
                        return "peer";
                    default:
                        return method.getReturnType() == boolean.class ? false : null;
                }
            });
    }

    private static Member nodeWithPeer(boolean drains, List<Message> sent) throws Exception {
        Member node = new Member(controller(), new MemberInfo("node", IdGenerator.makeId(), null));
        Field peerField = Member.class.getDeclaredField("peer");
        peerField.setAccessible(true);
        peerField.set(node, handler(drains, sent));
        return node;
    }
}
