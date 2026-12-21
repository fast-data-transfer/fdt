package lia.util.net.copy.transport;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class FrameWriteStateTest {
    @Test
    void requestsWholePayloadAndPreservesAllowanceAcrossHeaderAndZeroWrites() throws Exception {
        FrameWriteState state = new FrameWriteState();
        ByteBuffer header = ByteBuffer.wrap(new byte[]{9, 8, 7});
        ByteBuffer payload = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5});
        ByteBuffer[] frame = {header, payload};
        AtomicInteger grants = new AtomicInteger();
        FrameWriteState.Allowance limit = requested -> {
            if (grants.getAndIncrement() == 0) assertEquals(5, requested);
            return Math.min(requested, 3);
        };
        Sink sink = new Sink(3, 0, 2, 1, 8);
        assertEquals(3, state.write(sink, frame, limit)); // Header consumes no payload allowance.
        assertEquals(0, state.write(sink, frame, limit));
        assertEquals(2, state.write(sink, frame, limit));
        assertEquals(1, state.write(sink, frame, limit));
        assertEquals(1, grants.get());
        assertEquals(2, state.write(sink, frame, limit));
        assertEquals(2, grants.get());
        assertEquals(5, payload.limit());
        assertArrayEquals(new byte[]{9, 8, 7, 1, 2, 3, 4, 5}, sink.bytes.toByteArray());
    }

    @Test
    void fullBlockUsesOneWriteWhenTheAllowanceAndSocketPermitIt() throws Exception {
        int size = 1024 * 1024;
        ByteBuffer[] frame = {ByteBuffer.allocate(56), ByteBuffer.allocate(size)};
        Sink sink = new Sink(Integer.MAX_VALUE);
        assertEquals(size + 56, new FrameWriteState().write(sink, frame, requested -> {
            assertEquals(size, requested);
            return requested;
        }));
        assertEquals(1, sink.calls);
    }

    @Test
    void unlimitedWriteDoesNotRetainAnOldRateAllowance() throws Exception {
        FrameWriteState state = new FrameWriteState();
        ByteBuffer[] frame = {ByteBuffer.allocate(0), ByteBuffer.allocate(5)};
        Sink sink = new Sink(1, 8);
        assertEquals(1, state.write(sink, frame, requested -> 2));
        assertEquals(4, state.write(sink, frame, null));
    }

    private static final class Sink implements GatheringByteChannel {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int[] amounts;
        int calls;
        Sink(int... amounts) { this.amounts = amounts; }
        public long write(ByteBuffer[] buffers, int offset, int length) {
            int left = amounts[calls++];
            int count = 0;
            for (int i = offset; i < offset + length; i++) {
                while (left > 0 && buffers[i].hasRemaining()) {
                    bytes.write(buffers[i].get());
                    left--;
                    count++;
                }
            }
            return count;
        }
        public long write(ByteBuffer[] buffers) { return write(buffers, 0, buffers.length); }
        public int write(ByteBuffer buffer) { return (int) write(new ByteBuffer[]{buffer}); }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
