package lia.util.net.copy.transport;

import lia.util.net.common.AbstractFDTCloseable;
import lia.util.net.common.Config;
import org.junit.jupiter.api.Test;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class ControlChannelTest {
    private static class Notifications extends AbstractFDTCloseable implements ControlChannelNotifier {
        final BlockingQueue<Object> messages = new LinkedBlockingQueue<>();
        public void notifyCtrlMsg(ControlChannel channel, Object message) { messages.add(message); }
        public void notifyCtrlSessionDown(ControlChannel channel, Throwable cause) { }
        protected void internalClose() { }
    }

    @Test
    void outgoingMessageDoesNotWaitForTheReadTimeout() throws Exception {
        Config.initInstance(new HashMap<String, Object>());
        ExecutorService setup = Executors.newSingleThreadExecutor();
        Notifications received = new Notifications();
        ControlChannel client = null, server = null;
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Future<ControlChannel> accepted = setup.submit(() -> {
                Socket socket = listener.accept();
                assertEquals(0, socket.getInputStream().read());
                return new ControlChannel(socket, received);
            });
            client = new ControlChannel("127.0.0.1", listener.getLocalPort(), UUID.randomUUID(), new Notifications());
            server = accepted.get(5, TimeUnit.SECONDS);
            Thread reader = new Thread(client);
            reader.setDaemon(true);
            reader.start();
            Thread receiver = new Thread(server);
            receiver.setDaemon(true);
            receiver.start();
            // The peer sends nothing: the control reader remains blocked in readObject.
            Thread.sleep(150);
            client.sendCtrlMessage(new CtrlMsg(CtrlMsg.START_SESSION, 12345));
            CtrlMsg message = (CtrlMsg) received.messages.poll(400, TimeUnit.MILLISECONDS);
            assertNotNull(message, "Sending must not wait for the one-second receive timeout");
            assertEquals(12345, message.message);
        } finally {
            if (client != null) client.close(null, null);
            if (server != null) server.close(null, null);
            setup.shutdownNow();
        }
    }
}
