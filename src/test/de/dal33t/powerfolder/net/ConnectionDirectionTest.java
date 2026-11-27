package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.d2d.D2DSocketConnectionHandler;
import de.dal33t.powerfolder.util.SplitConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * INT-1849: A connection knows whether this node dialled it. Only a socket opened by the factory counts as outgoing,
 * an accepted one or any other never (fail closed). No Mockito: runs on the release lines as well.
 */
public class ConnectionDirectionTest {

    private Controller controller;
    private ServerSocket listener;

    @Before
    public void setUp() throws Exception {
        controller = new Controller();
        Field config = Controller.class.getDeclaredField("config");
        config.setAccessible(true);
        config.set(controller, new SplitConfig());
        listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    @After
    public void tearDown() throws Exception {
        listener.close();
    }

    @Test
    public void testDialledConnectionIsOutgoing() throws Exception {
        Socket[] dialled = new Socket[1];
        ConnectionHandlerFactory factory = new ConnectionHandlerFactory(controller) {
            @Override
            public ConnectionHandler createAndInitSocketConnectionHandler(Socket socket, boolean useD2D) {
                dialled[0] = socket;
                return new PlainSocketConnectionHandler(controller, socket);
            }
        };
        ConnectionHandler handler = factory.tryToConnectTCP(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), listener.getLocalPort()));
        try (Socket accepted = listener.accept()) {
            assertTrue("Dialled by the factory", handler.isOutgoing());
            assertTrue(new D2DSocketConnectionHandler(controller, dialled[0]).isOutgoing());
            assertFalse("Accepted side", new PlainSocketConnectionHandler(controller, accepted).isOutgoing());
        } finally {
            dialled[0].close();
        }
    }

    @Test
    public void testAcceptedConnectionIsIncoming() throws Exception {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
             Socket accepted = listener.accept())
        {
            assertFalse(new PlainSocketConnectionHandler(controller, accepted).isOutgoing());
            assertFalse(new D2DSocketConnectionHandler(controller, accepted).isOutgoing());
            assertFalse("A socket not opened by the factory is never taken for outgoing, e.g. a forwarding proxy",
                new PlainSocketConnectionHandler(controller, client).isOutgoing());
        }
    }
}
