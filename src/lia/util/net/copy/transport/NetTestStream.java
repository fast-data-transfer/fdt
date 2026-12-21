package lia.util.net.copy.transport;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.util.function.LongConsumer;

/** Payload state and accounting for one unframed benchmark stream. */
final class NetTestStream {
    private static final long REPORT_BATCH_BYTES = 8L * 1024 * 1024;
    private static final int REPORT_BATCH_OPERATIONS = 32;

    interface Allowance {
        int acquire(int requested) throws InterruptedException;
    }

    private final ByteBuffer payload;
    private final Allowance allowance;
    private final LongConsumer reportBytes;
    private int granted;
    private long pendingBytes;
    private int pendingOperations;

    NetTestStream(ByteBuffer payload, Allowance allowance, LongConsumer reportBytes) {
        this.payload = payload;
        this.allowance = allowance;
        this.reportBytes = reportBytes;
    }

    int write(WritableByteChannel channel) throws IOException, InterruptedException {
        if (!payload.hasRemaining()) {
            payload.clear();
        }
        if (allowance != null && granted == 0) {
            int next = allowance.acquire(payload.remaining());
            if (next == 0) {
                return 0;
            }
            granted = next;
        }
        int fullLimit = payload.limit();
        boolean capped = allowance != null && granted < payload.remaining();
        if (capped) payload.limit(payload.position() + granted);
        try {
            int written = channel.write(payload);
            if (allowance != null) granted -= written;
            record(written);
            return written;
        } finally {
            if (capped) payload.limit(fullLimit);
        }
    }

    int read(ReadableByteChannel channel) throws IOException {
        payload.clear();
        int received = channel.read(payload);
        if (received > 0) {
            record(received);
        }
        return received;
    }

    int discard(NetTestKernelReceiver receiver) throws IOException {
        int received = receiver.discard(payload.capacity());
        if (received > 0) record(received);
        return received;
    }

    private void record(int count) {
        if (count == 0) return;
        pendingBytes += count;
        if (pendingBytes >= REPORT_BATCH_BYTES || ++pendingOperations >= REPORT_BATCH_OPERATIONS) {
            flush();
        }
    }

    void flush() {
        if (pendingBytes != 0) {
            reportBytes.accept(pendingBytes);
            pendingBytes = 0;
            pendingOperations = 0;
        }
    }
}
