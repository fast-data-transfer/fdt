package lia.util.net.copy.transport;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;

/** Per-stream payload credit; headers are framing overhead, not payload credit. */
final class FrameWriteState {
    interface Allowance { int acquire(int requested) throws InterruptedException; }
    private int granted;

    long write(GatheringByteChannel channel, ByteBuffer[] frame, Allowance allowance)
            throws IOException, InterruptedException {
        ByteBuffer payload = frame[1];
        if (allowance == null) {
            granted = 0;
        } else if (granted == 0 && payload.hasRemaining()) {
            granted = allowance.acquire(payload.remaining());
            if (granted == 0) return 0;
        }
        int position = payload.position();
        int limit = payload.limit();
        if (allowance != null && granted < payload.remaining()) payload.limit(position + granted);
        try {
            return channel.write(frame);
        } finally {
            if (allowance != null) granted -= payload.position() - position;
            payload.limit(limit);
        }
    }

    void reset() { granted = 0; }
}
