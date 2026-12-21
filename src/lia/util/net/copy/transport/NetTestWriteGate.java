package lia.util.net.copy.transport;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.locks.ReentrantLock;

/** Coordinates writes on separate sockets belonging to one loopback benchmark. */
final class NetTestWriteGate implements WritableByteChannel {
    private final WritableByteChannel channel;
    private final ReentrantLock gate;

    NetTestWriteGate(WritableByteChannel channel, ReentrantLock gate) {
        this.channel = channel;
        this.gate = gate;
    }

    static boolean applies(String os, boolean blocking, int streams, InetAddress peer) {
        return os.startsWith("Mac") && blocking && streams > 1 && peer.isLoopbackAddress();
    }

    @Override
    public int write(ByteBuffer source) throws IOException {
        try {
            gate.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            InterruptedIOException failure = new InterruptedIOException("Interrupted waiting to send benchmark data");
            failure.initCause(interrupted);
            throw failure;
        }
        try {
            return channel.write(source);
        } finally {
            gate.unlock();
        }
    }

    @Override
    public boolean isOpen() {
        return channel.isOpen();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
