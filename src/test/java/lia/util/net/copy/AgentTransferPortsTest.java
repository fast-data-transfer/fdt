package lia.util.net.copy;

import lia.util.net.common.Config;
import lia.util.net.common.Utils;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class AgentTransferPortsTest {
    @Test
    void omittedPortsUseAnOsAssignedListenerForEveryReservation() throws Exception {
        Config.initInstance(new HashMap<String, Object>());
        assertEquals(Collections.singletonList(0), Config.getInstance().getRemoteTransferPorts());
        Set<Integer> ports = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            int port = AgentTransferPorts.reserve(Config.getInstance(), InetAddress.getLoopbackAddress());
            assertTrue(port > 0);
            assertTrue(ports.add(port), "Each reservation needs a live, distinct listener");
            assertThrows(java.io.IOException.class, () -> {
                try (ServerSocket ignored = new ServerSocket(port)) { }
            });
        }
    }

    @Test
    void explicitPortsAreValidatedAndNotLimitedToTen() {
        Map<String, Object> options = new HashMap<>();
        options.put("-tp", "41001,41002,41003,41004,41005,41006,41007,41008,41009,41010,41011");
        assertEquals(11, Utils.getTransportPortsValue(options, "-tp", 43210).size());
        for (String invalid : Arrays.asList("0", "65536", "-1", "41001,", "41001,41001", "bad")) {
            options.put("-tp", invalid);
            assertThrows(IllegalArgumentException.class,
                    () -> Utils.getTransportPortsValue(options, "-tp", 43210), invalid);
        }
    }
}
