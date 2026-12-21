package lia.util.net.copy.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs(OS.LINUX)
class MemoryFileSenderTest {
    @Test
    void backpressurePreservesPositionAndLimit() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                sender.setOption(java.net.StandardSocketOptions.SO_SNDBUF, 4096);
                sender.configureBlocking(false);
                ByteBuffer payload = ByteBuffer.allocateDirect(1024 * 1024);
                try (MemoryFileSender output = new MemoryFileSender(payload, sender)) {
                    for (int i = 0; i < 1024; i++) {
                        if (!payload.hasRemaining()) payload.clear();
                        int position = payload.position();
                        int limit = payload.limit();
                        int sent = output.write(payload);
                        assertEquals(position + sent, payload.position());
                        assertEquals(limit, payload.limit());
                        if (sent == 0) return;
                    }
                    fail("Undrained socket never reached backpressure");
                }
            }
        }
    }

    @Test
    void sendsSnapshotAtExactOffsetsAndLeavesSocketOpen() throws Exception {
        sendsSnapshot(false);
    }

    @Test
    void nonblockingSnapshotUsesExactOffsetsAndLeavesSocketOpen() throws Exception {
        sendsSnapshot(true);
    }

    private void sendsSnapshot(boolean nonblocking) throws Exception {
        byte[] expected = new byte[8192];
        new Random(17).nextBytes(expected);
        ByteBuffer payload = ByteBuffer.allocateDirect(expected.length);
        payload.put(expected).flip();
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                sender.configureBlocking(!nonblocking);
                MemoryFileSender output = new MemoryFileSender(payload, sender);
                try {
                    payload.put(0, (byte) ~expected[0]); // Snapshot must stay immutable in flight.
                    for (int start = 0; start < expected.length;) {
                        int end = Math.min(start + 37, expected.length);
                        payload.position(start).limit(end);
                        while (payload.hasRemaining()) assertTrue(output.write(payload) > 0);
                        assertEquals(end, payload.position());
                        payload.limit(payload.capacity());
                        start = end;
                    }
                    ByteBuffer received = ByteBuffer.allocate(expected.length);
                    while (received.hasRemaining()) assertTrue(receiver.read(received) > 0);
                    assertArrayEquals(expected, received.array());
                } finally { output.close(); }
                output.close();
                assertTrue(sender.isOpen());
                assertThrows(ClosedChannelException.class, () -> output.write(payload));
            }
        }
    }

    @Test
    void repeatedCloseDoesNotLeakDescriptors() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                sender.configureBlocking(false);
                ByteBuffer payload = ByteBuffer.allocateDirect(1024);
                try (MemoryFileSender warmup = new MemoryFileSender(payload, sender)) { }
                long before = descriptors();
                for (int i = 0; i < 32; i++) {
                    try (MemoryFileSender output = new MemoryFileSender(payload, sender)) {
                        try (Stream<String> maps = Files.lines(Paths.get("/proc/self/maps"))) {
                            assertFalse(maps.anyMatch(line -> line.contains("/memfd:fdt-nettest")),
                                    "Snapshot setup must release its temporary writable mapping before sending");
                        }
                    }
                }
                assertEquals(before, descriptors());
                assertEquals(0, payload.position());
            }
        }
    }

    @Test
    void emptyWriteAndJavaSocketClosePreservePosition() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                sender.configureBlocking(false);
                ByteBuffer payload = ByteBuffer.allocateDirect(1024);
                try (MemoryFileSender output = new MemoryFileSender(payload, sender)) {
                    payload.position(37).limit(37);
                    assertEquals(0, output.write(payload));
                    assertEquals(37, payload.position());
                    payload.limit(1024);
                    sender.close();
                    assertFalse(output.isOpen());
                    assertThrows(ClosedChannelException.class, () -> output.write(payload));
                    assertEquals(37, payload.position());
                }
            }
        }
    }

    private long descriptors() throws Exception {
        try (Stream<java.nio.file.Path> paths = Files.list(Paths.get("/proc/self/fd"))) {
            return paths.count();
        }
    }
}
