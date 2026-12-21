package test.java.lia.util.net.copy.transport;

import lia.util.net.copy.transport.NetTestKernelReceiver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs(OS.LINUX)
@EnabledIfSystemProperty(named = "fdt.test.skipRxCopy", matches = "true")
class NetTestKernelReceiverTest {
    @Test
    void repeatedCloseReleasesDuplicatedDescriptors() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                try (NetTestKernelReceiver warmup = new NetTestKernelReceiver(receiver)) { }
                long before = openDescriptors();
                for (int i = 0; i < 32; i++) {
                    try (NetTestKernelReceiver sink = new NetTestKernelReceiver(receiver)) {
                        assertEquals(0, sink.discard(1024));
                    }
                }
                assertEquals(before, openDescriptors());
            }
        }
    }

    private static long openDescriptors() throws Exception {
        try (java.util.stream.Stream<java.nio.file.Path> files =
                     java.nio.file.Files.list(java.nio.file.Paths.get("/proc/self/fd"))) {
            return files.count();
        }
    }

    @Test
    void discardsExactlyTheRequestedBytesAndPreservesTheOriginalSocket() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept()) {
                NetTestKernelReceiver sink = new NetTestKernelReceiver(receiver);
                try {
                    assertEquals(0, sink.discard(1024));
                    ByteBuffer source = ByteBuffer.wrap(new byte[]{1, 2, 3, 4});
                    while (source.hasRemaining()) sender.write(source);
                    sink.awaitReadable(1000);
                    assertEquals(2, sink.discard(2));
                } finally {
                    sink.close();
                }
                sink.close();
                assertThrows(ClosedChannelException.class, () -> sink.discard(1));
                ByteBuffer remaining = ByteBuffer.allocate(2);
                while (remaining.hasRemaining()) assertTrue(receiver.read(remaining) > 0);
                assertArrayEquals(new byte[]{3, 4}, remaining.array());
            }
        }
    }

    @Test
    void peerEofFollowsTheFinalPartialPayload() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel sender = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel receiver = listener.accept();
                 NetTestKernelReceiver sink = new NetTestKernelReceiver(receiver)) {
                sender.write(ByteBuffer.wrap(new byte[]{7}));
                sender.shutdownOutput();
                sink.awaitReadable(1000);
                assertEquals(1, sink.discard(1024));
                sink.awaitReadable(1000);
                assertEquals(-1, sink.discard(1024));
            }
        }
    }
}
