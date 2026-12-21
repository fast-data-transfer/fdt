package lia.util.net.copy;

import lia.util.net.common.Config;
import lia.util.net.common.Utils;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

final class AgentTransferPorts {
    private static final Logger LOG = Logger.getLogger(AgentTransferPorts.class.getName());
    private static final Map<Integer, FDTServer> LISTENERS = new HashMap<>();

    private AgentTransferPorts() {}

    static synchronized int reserve(Config config, InetAddress peer) {
        for (Object value : config.getRemoteTransferPorts()) {
            int requestedPort = (Integer) value;
            if (requestedPort != 0 && (requestedPort == config.getPort() || LISTENERS.containsKey(requestedPort))) continue;
            try {
                FDTServer server = new FDTServer(requestedPort, peer);
                final int port = server.ss.getLocalPort();
                LISTENERS.put(port, server);
                Thread listener = new Thread(() -> {
                    server.run();
                    synchronized (AgentTransferPorts.class) {
                        LISTENERS.remove(port, server);
                    }
                }, "FDT transfer listener " + port);
                listener.setDaemon(true);
                listener.start();
                Utils.getMonitoringExecService().schedule(() -> {
                    synchronized (AgentTransferPorts.class) {
                        if (LISTENERS.get(port) == server && !server.sessionAttached) server.closeListener();
                    }
                }, 60, TimeUnit.SECONDS);
                return port;
            } catch (Exception failure) {
                LOG.log(Level.WARNING, "Cannot reserve transfer port " + requestedPort, failure);
            }
        }
        return -1;
    }

    static synchronized void attach(FDTSession session) {
        FDTServer server = LISTENERS.get(session.controlChannel.localPort);
        if (server != null) server.sessionAttached = true;
    }

    static synchronized void release(FDTSession session) {
        FDTServer server = LISTENERS.remove(session.controlChannel.localPort);
        if (server != null) server.closeListener();
    }
}
