package de.dal33t.powerfolder.net;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.ConnectResult;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.clientserver.ServerClient;
import de.dal33t.powerfolder.d2d.D2DSocketConnectionHandler;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.message.Identity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * INT-1849: A LAN connection takes over the connection of a connected server only once it proved the identity of
 * the server; the old connection stays until then. Never over D2D. A client keeps switching to the better LAN
 * connection as before.
 */
public class NodeManagerServerTakeoverTest {

    private static final String NETWORK_ID = ConfigurationEntry.NETWORK_ID.getDefaultValue();
    private static final MemberInfo REMOTE = new MemberInfo("remote", "REMOTE_ID", NETWORK_ID);

    private NodeManager nodeManager;
    private Member member;

    @BeforeEach
    @SuppressWarnings("unchecked")
    public void setUp() throws Exception {
        Properties config = new Properties();
        config.setProperty(ConfigurationEntry.NICK.getConfigKey(), "self");
        config.setProperty(ConfigurationEntry.NODE_ID.getConfigKey(), "SELF_ID");
        Controller controller = mock(Controller.class);
        when(controller.getConfig()).thenReturn(config);
        ServerClient client = mock(ServerClient.class);
        when(client.isLoggedIn()).thenReturn(true);
        when(controller.getOSClient()).thenReturn(client);
        nodeManager = new NodeManager(controller);
        when(controller.getNodeManager()).thenReturn(nodeManager);
        set("started", true);

        member = mock(Member.class);
        when(member.getInfo()).thenReturn(REMOTE);
        when(member.getId()).thenReturn(REMOTE.getId());
        when(member.getNick()).thenReturn(REMOTE.getNick());
        when(member.setPeer(any())).thenReturn(ConnectResult.success());
        Field knownNodes = NodeManager.class.getDeclaredField("knownNodes");
        knownNodes.setAccessible(true);
        ((Map<String, Member>) knownNodes.get(nodeManager)).put(REMOTE.getId(), member);
    }

    @Test
    public void testValidatedLANConnectionTakesOverConnectedServer() throws Exception {
        connected(true, false);
        ConnectionHandler lan = handler(mock(ConnectionHandler.class), true);
        when(lan.validateIdentity()).thenReturn(true);
        assertSame(member, nodeManager.acceptConnection(lan));
        verify(member).shutdown();
        verify(member).setPeer(lan);
    }

    @Test
    public void testUnprovenLANConnectionKeepsConnectedServer() throws Exception {
        connected(true, false);
        ConnectionHandler lan = handler(mock(ConnectionHandler.class), true);
        when(lan.validateIdentity()).thenReturn(false);
        assertThrows(ConnectionException.class, () -> nodeManager.acceptConnection(lan));
        verify(member, never()).shutdown();
        verify(member, never()).setPeer(any());
        verify(lan).shutdown();
    }

    @Test
    public void testWANConnectionNeverTakesOverConnectedServer() {
        connected(true, false);
        ConnectionHandler wan = handler(mock(ConnectionHandler.class), false);
        when(wan.validateIdentity()).thenReturn(true);
        assertThrows(ConnectionException.class, () -> nodeManager.acceptConnection(wan), "Duplicate as before");
        verify(member, never()).shutdown();
    }

    @Test
    public void testD2DConnectionNeverTakesOverConnectedServer() throws Exception {
        connected(true, false);
        ConnectionHandler d2d = handler(mock(D2DSocketConnectionHandler.class), false);
        assertThrows(ConnectionException.class, () -> nodeManager.acceptConnection(d2d));
        verify(member, never()).shutdown();
        verify(member, never()).setPeer(any());
        verify(d2d).shutdown();
    }

    @Test
    public void testD2DNeverCarriesServerIdentity() throws Exception {
        when(member.isServer()).thenReturn(true);
        ConnectionHandler d2d = handler(mock(D2DSocketConnectionHandler.class), false);
        assertThrows(ConnectionException.class, () -> nodeManager.acceptConnection(d2d), "Server not connected");
        verify(member, never()).setPeer(any());
        verify(d2d).shutdown();
    }

    @Test
    public void testD2DOfClientAccepted() throws Exception {
        ConnectionHandler d2d = handler(mock(D2DSocketConnectionHandler.class), false);
        assertSame(member, nodeManager.acceptConnection(d2d));
        verify(member).setPeer(d2d);
    }

    @Test
    public void testServerNotConnectedAccepted() throws Exception {
        when(member.isServer()).thenReturn(true);
        ConnectionHandler lan = handler(mock(ConnectionHandler.class), true);
        assertSame(member, nodeManager.acceptConnection(lan));
        verify(member).setPeer(lan);
    }

    @Test
    public void testClientSwitchesToLANAsBefore() throws Exception {
        connected(false, false);
        ConnectionHandler lan = handler(mock(ConnectionHandler.class), true);
        assertSame(member, nodeManager.acceptConnection(lan));
        verify(member).shutdown();
        verify(member).setPeer(lan);
    }

    @Test
    public void testClientConnectedDuplicateRefusedAsBefore() {
        connected(false, true);
        ConnectionHandler lan = handler(mock(ConnectionHandler.class), true);
        assertThrows(ConnectionException.class, () -> nodeManager.acceptConnection(lan));
        verify(member, never()).shutdown();
    }

    private void connected(boolean server, boolean onLAN) {
        when(member.isServer()).thenReturn(server);
        when(member.isConnected()).thenReturn(true);
        when(member.isOnLAN()).thenReturn(onLAN);
        when(member.getPeer()).thenReturn(mock(ConnectionHandler.class));
    }

    private static <H extends ConnectionHandler> H handler(H handler, boolean onLAN) {
        Identity identity = mock(Identity.class);
        when(identity.isValid()).thenReturn(true);
        when(identity.getMemberInfo()).thenReturn(REMOTE);
        when(handler.getIdentity()).thenReturn(identity);
        when(handler.isOnLAN()).thenReturn(onLAN);
        when(handler.isConnected()).thenReturn(true);
        return handler;
    }

    private void set(String name, Object value) throws Exception {
        Field field = NodeManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(nodeManager, value);
    }
}
