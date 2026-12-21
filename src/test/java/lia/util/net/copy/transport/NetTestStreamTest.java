package lia.util.net.copy.transport;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class NetTestStreamTest {
    @Test
    void randomPayloadIsInitializedAndCanBeReplacedWithZeros() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(128);
        NetTestTask.fillPayload(buffer, true);
        byte[] random = new byte[128];
        buffer.get(random);
        assertFalse(java.util.Arrays.equals(new byte[128], random));
        NetTestTask.fillPayload(buffer, false);
        byte[] cleared = new byte[128];
        buffer.get(cleared);
        assertArrayEquals(new byte[128], cleared);
    }

    @Test
    void partialAndZeroWritesKeepTheOriginalAllowanceAndPayloadPosition() throws Exception {
        ByteBuffer payload = ByteBuffer.allocateDirect(5);
        payload.put(new byte[]{1, 2, 3, 4, 5}).flip();
        AtomicInteger grants = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        WritableByteChannel sink = new WritableByteChannel() {
            public int write(ByteBuffer source) {
                int attempt = writes.getAndIncrement();
                if (attempt == 1) return 0;
                int count = Math.min(source.remaining(), 2);
                for (int i = 0; i < count; i++) received.write(source.get());
                return count;
            }

            public boolean isOpen() { return true; }
            public void close() { }
        };
        NetTestStream transfer = new NetTestStream(payload, bytes -> {
            grants.incrementAndGet();
            return Math.min(bytes, 3);
        }, bytes -> { });

        assertEquals(2, transfer.write(sink));
        assertEquals(0, transfer.write(sink));
        assertEquals(1, transfer.write(sink));
        assertEquals(1, grants.get());
        assertEquals(2, transfer.write(sink));
        assertEquals(2, grants.get());
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, received.toByteArray());
    }

    @Test
    void flushPublishesOnlyBytesAcceptedByChannel() throws Exception {
        AtomicLong published = new AtomicLong();
        NetTestStream transfer = new NetTestStream(ByteBuffer.allocateDirect(7), null, published::addAndGet);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        assertEquals(7, transfer.write(Channels.newChannel(received)));
        WritableByteChannel broken = new WritableByteChannel() {
            public int write(ByteBuffer source) throws IOException { throw new IOException("Disconnected"); }
            public boolean isOpen() { return true; }
            public void close() { }
        };
        assertThrows(IOException.class, () -> transfer.write(broken));
        transfer.flush();
        transfer.flush();
        assertEquals(7, published.get());
    }
}
