package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.message.Message;
import de.dal33t.powerfolder.util.logging.LoggingManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PFC-3677: A full send queue costs no more than the offer itself - its content is never rendered and a server to
 * server connection without fine logging does not even count it.
 */
public class SendQueueTest {
    private final AtomicInteger sizeCalls = new AtomicInteger();

    @BeforeEach
    public void setUp() {
        sizeCalls.set(0);
    }

    @AfterEach
    public void tearDown() {
        LoggingManager.setConsoleLogging(Level.SEVERE);
    }

    @Test
    public void testFullQueueNeverRendersMessages() throws Exception {
        LoggingManager.setConsoleLogging(Level.FINE);
        assertTrue(Logger.getLogger(PlainSocketConnectionHandler.class.getName()).isLoggable(Level.FINE));
        AbstractSocketConnectionHandler handler = newHandler(new Controller());
        for (int i = 0; i < Constants.MAX_MESSAGES_IN_SEND_QUEUE; i++) {
            handler.sendMessagesAsynchron(new UnprintableMessage());
        }
        assertEquals(Constants.MAX_MESSAGES_IN_SEND_QUEUE, handler.messagesToSendQueue.size());
    }

    @Test
    public void testServerToServerWithoutFineNeverCountsQueue() throws Exception {
        LoggingManager.setConsoleLogging(Level.SEVERE);
        Member mySelf = mock(Member.class);
        when(mySelf.isServer()).thenReturn(true);
        Controller controller = mock(Controller.class);
        when(controller.getMySelf()).thenReturn(mySelf);
        AbstractSocketConnectionHandler handler = newHandler(controller);
        Member remote = mock(Member.class);
        when(remote.isServer()).thenReturn(true);
        handler.member = remote;
        int n = Constants.MAX_MESSAGES_IN_SEND_QUEUE + 500;
        for (int i = 0; i < n; i++) {
            handler.sendMessagesAsynchron(new UnprintableMessage());
        }
        assertEquals(0, sizeCalls.get(), "size() walks the whole queue");
        assertEquals(n, handler.messagesToSendQueue.size());
    }

    private AbstractSocketConnectionHandler newHandler(Controller controller) throws Exception {
        AbstractSocketConnectionHandler handler = new PlainSocketConnectionHandler(controller, null);
        handler.messagesToSendQueue = new ConcurrentLinkedQueue<Message>() {
            @Override
            public int size() {
                sizeCalls.incrementAndGet();
                return super.size();
            }
        };
        handler.senderSpawnLock = new ReentrantLock();
        // A sender "already running" keeps the offers in the queue.
        Field sender = AbstractSocketConnectionHandler.class.getDeclaredField("sender");
        sender.setAccessible(true);
        sender.set(handler, (Runnable) () -> {
        });
        return handler;
    }

    private static class UnprintableMessage extends Message {
        @Override
        public String toString() {
            throw new AssertionError("Message rendered while queued");
        }
    }
}
