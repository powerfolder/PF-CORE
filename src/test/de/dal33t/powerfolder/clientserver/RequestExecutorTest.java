package de.dal33t.powerfolder.clientserver;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.Member;
import de.dal33t.powerfolder.event.NodeManagerListener;
import de.dal33t.powerfolder.message.MessageListener;
import de.dal33t.powerfolder.message.clientserver.Request;
import de.dal33t.powerfolder.net.ConnectionException;
import de.dal33t.powerfolder.net.NodeManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PFC-3678: A failed send of a request leaves no listener behind.
 */
public class RequestExecutorTest {

    @Test
    public void testFailedSendRemovesListeners() throws Exception {
        Controller controller = mock(Controller.class);
        NodeManager nodeManager = mock(NodeManager.class);
        when(controller.getNodeManager()).thenReturn(nodeManager);
        Member node = mock(Member.class);
        when(node.isConnected()).thenReturn(true);
        when(node.getNick()).thenReturn("node");
        doThrow(new ConnectionException("Earlier messages still queued")).when(node).sendMessage(any());

        RequestExecutor executor = new RequestExecutor(controller, node);
        assertThrows(ConnectionException.class, () -> executor.execute(new Request() {
        }));

        ArgumentCaptor<MessageListener> messageListener = ArgumentCaptor.forClass(MessageListener.class);
        verify(node).addMessageListener(messageListener.capture());
        verify(node).removeMessageListener(messageListener.getValue());
        ArgumentCaptor<NodeManagerListener> discoListener = ArgumentCaptor.forClass(NodeManagerListener.class);
        verify(nodeManager).addNodeManagerListener(discoListener.capture());
        verify(nodeManager).removeNodeManagerListener(discoListener.getValue());
    }
}
