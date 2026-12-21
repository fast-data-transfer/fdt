package lia.util.net.copy.transport;

import lia.util.net.common.DirectByteBufferPool;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class NetTestTask implements Runnable {
    private final TCPTransportProvider transport;
    private final SocketChannel channel;
    private final boolean sending;
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile long bytes;

    NetTestTask(TCPTransportProvider transport, SocketChannel channel, boolean sending) {
        this.transport = transport;
        this.channel = channel;
        this.sending = sending;
    }

    @Override
    public void run() {
        DirectByteBufferPool pool = null;
        ByteBuffer buffer = null;
        NetTestStream stream = null;
        UringSend uring = null;
        MemoryFileSender memorySender = null;
        NetTestKernelReceiver kernelReceiver = null;
        Throwable failure = null;
        boolean kernelSink = !sending && Boolean.getBoolean("fdt.nettestSkipRxCopy");
        // The native sink already has a bounded poll wait. Persistent epoll registration
        // adds callbacks to data arrivals even while this dedicated worker is draining data.
        try (Selector selector = channel.isBlocking() || kernelSink ? null : Selector.open()) {
            if (sending && transport.usesUring()) uring = new UringSend(channel);
            if (kernelSink) {
                kernelReceiver = transport.openKernelReceiver(channel);
                java.util.logging.Logger.getLogger(NetTestTask.class.getName()).info(
                        "Kernel-discard nettest receiver enabled (Linux MSG_TRUNC; link testing only)");
            }
            pool = transport.getSession().payloadPool();
            if (selector != null) {
                channel.register(selector, sending ? SelectionKey.OP_WRITE : SelectionKey.OP_READ);
            }
            long allocationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (buffer == null && running()) {
                buffer = pool.poll(100, TimeUnit.MILLISECONDS);
                if (buffer == null && System.nanoTime() - allocationDeadline >= 0) {
                    throw new IOException("No benchmark buffer available for " + channel);
                }
            }
            if (buffer == null) {
                return;
            }
            if (sending) {
                fillPayload(buffer, transport.getSession().useRandomBenchmarkPayload());
                if (Boolean.getBoolean("fdt.nettestMemorySendfile")) {
                    if (uring != null) throw new IOException("Memory sendfile requires TCP transport");
                    memorySender = new MemoryFileSender(buffer, channel);
                    java.util.logging.Logger.getLogger(NetTestTask.class.getName()).info(
                            "Memory sendfile nettest sender enabled (sealed anonymous RAM payload"
                                    + (memorySender.hugePageSnapshotBytes() > 0
                                    ? "; huge-page snapshot=" + memorySender.hugePageSnapshotBytes() + " bytes" : "") + ")");
                }
            }
            NetTestStream.Allowance allowance = sending ? this::acquireAllowance : null;
            stream = new NetTestStream(buffer, allowance, this::reportBytes);
            WritableByteChannel output = memorySender != null ? memorySender : uring != null ? uring
                    : sending ? transport.netTestSocketWriter(channel) : channel;
            while (running()) {
                int count = sending ? stream.write(output)
                        : kernelReceiver == null ? stream.read(channel) : stream.discard(kernelReceiver);
                if (count < 0) {
                    throw new EOFException("Benchmark data stream closed");
                }
                if (count == 0) {
                    stream.flush();
                    if (selector != null && running()) {
                        selector.select(100);
                        selector.selectedKeys().clear();
                    } else if (kernelReceiver != null && running()) {
                        kernelReceiver.awaitReadable(100);
                    }
                }
            }
        } catch (IOException | InterruptedException | RuntimeException | LinkageError | OutOfMemoryError exception) {
            failure = exception;
        } finally {
            if (stream != null) {
                stream.flush();
            }
            try {
                if (kernelReceiver != null) kernelReceiver.close();
                if (memorySender != null) {
                    try { memorySender.close(); } catch (IOException closeFailure) {
                        if (failure == null) failure = closeFailure;
                        else failure.addSuppressed(closeFailure);
                    }
                }
                if (uring != null) uring.close();
                if (buffer != null && (uring == null || uring.canReleaseBuffer())) pool.put(buffer);
            } finally {
                finished.countDown();
            }
        }
        if (failure != null && running()) {
            transport.getSession().close("Benchmark stream failed", failure);
        }
    }

    private void reportBytes(long count) {
        bytes += count;
    }

    long bytes() {
        return bytes;
    }

    private boolean running() {
        return !transport.isClosed() && !transport.getSession().isClosed();
    }

    private int acquireAllowance(int requested) throws InterruptedException {
        TCPSessionWriter writer = (TCPSessionWriter) transport;
        return writer.getRateLimit() > 0 ? (int) writer.awaitSend(requested) : requested;
    }

    static void fillPayload(ByteBuffer buffer, boolean random) {
        Random generator = random ? new Random() : null;
        byte[] chunk = new byte[Math.min(buffer.capacity(), 8192)];
        buffer.clear();
        while (buffer.hasRemaining()) {
            if (generator != null) {
                generator.nextBytes(chunk);
            }
            buffer.put(chunk, 0, Math.min(chunk.length, buffer.remaining()));
        }
        buffer.flip();
    }

    boolean await(long nanos) throws InterruptedException {
        return finished.await(nanos, TimeUnit.NANOSECONDS);
    }
}
