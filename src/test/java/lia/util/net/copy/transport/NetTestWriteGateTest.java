package lia.util.net.copy.transport;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class NetTestWriteGateTest {
    interface Write { int write(ByteBuffer source) throws IOException; }

    private static WritableByteChannel sink(Write write) {
        return new WritableByteChannel() {
            public int write(ByteBuffer source) throws IOException { return write.write(source); }
            public boolean isOpen() { return true; }
            public void close() { }
        };
    }

    @Test
    void separateStreamsTakeTurnsWhileBothMakeProgress() throws Exception {
        ReentrantLock gate = new ReentrantLock(true);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondAttempted = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        NetTestWriteGate first = new NetTestWriteGate(sink(source -> {
            firstEntered.countDown();
            try {
                if (!releaseFirst.await(5, TimeUnit.SECONDS)) throw new IOException("Test release timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            source.get();
            return 1;
        }), gate);
        NetTestWriteGate second = new NetTestWriteGate(sink(source -> {
            secondEntered.countDown();
            source.get();
            return 1;
        }), gate);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = workers.submit(() -> first.write(ByteBuffer.allocate(1)));
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS));
            Future<Integer> b = workers.submit(() -> {
                secondAttempted.countDown();
                return second.write(ByteBuffer.allocate(1));
            });
            assertTrue(secondAttempted.await(2, TimeUnit.SECONDS));
            assertFalse(secondEntered.await(150, TimeUnit.MILLISECONDS), "Socket writes overlapped");
            releaseFirst.countDown();
            assertEquals(1, a.get(2, TimeUnit.SECONDS));
            assertEquals(1, b.get(2, TimeUnit.SECONDS));
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void interruptedWaitDoesNotWriteAndPreservesInterrupt() throws Exception {
        ReentrantLock gate = new ReentrantLock(true);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch attempted = new CountDownLatch(1);
        NetTestWriteGate output = new NetTestWriteGate(sink(source -> writes.incrementAndGet()), gate);
        Thread waiter = new Thread(() -> {
            attempted.countDown();
            try {
                output.write(ByteBuffer.allocate(1));
                failure.set(new AssertionError("Interrupted writer reached the socket"));
            } catch (InterruptedIOException expected) {
                if (!Thread.currentThread().isInterrupted()) failure.set(new AssertionError("Lost interrupt"));
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        });
        gate.lock();
        try {
            waiter.start();
            assertTrue(attempted.await(2, TimeUnit.SECONDS));
            waiter.interrupt();
            waiter.join(2000);
            assertFalse(waiter.isAlive());
            assertNull(failure.get());
            assertEquals(0, writes.get());
        } finally {
            gate.unlock();
            waiter.interrupt();
            waiter.join(2000);
        }
    }

    @Test
    void shortZeroAndFailedWritesDoNotConsumeExtraBytesOrBlockAnotherStream() throws Exception {
        ReentrantLock gate = new ReentrantLock(true);
        AtomicInteger attempts = new AtomicInteger();
        NetTestWriteGate output = new NetTestWriteGate(sink(source -> {
            int attempt = attempts.getAndIncrement();
            if (attempt == 0) { source.get(); return 1; }
            if (attempt == 1) return 0;
            throw new IOException("Disconnected");
        }), gate);
        ByteBuffer payload = ByteBuffer.wrap(new byte[]{1, 2, 3});
        assertEquals(1, output.write(payload));
        assertEquals(0, output.write(payload));
        assertEquals(1, payload.position());
        assertThrows(IOException.class, () -> output.write(payload));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            NetTestWriteGate other = new NetTestWriteGate(sink(source -> { source.get(); return 1; }), gate);
            assertEquals(1, worker.submit(() -> other.write(ByteBuffer.allocate(1))).get(2, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void closingAStreamDoesNotWaitForTheWriteGate() throws Exception {
        ReentrantLock gate = new ReentrantLock(true);
        CountDownLatch closed = new CountDownLatch(1);
        NetTestWriteGate output = new NetTestWriteGate(new WritableByteChannel() {
            public int write(ByteBuffer source) { return 0; }
            public boolean isOpen() { return closed.getCount() != 0; }
            public void close() { closed.countDown(); }
        }, gate);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        gate.lock();
        try {
            worker.submit(() -> { output.close(); return null; }).get(2, TimeUnit.SECONDS);
            assertFalse(output.isOpen());
        } finally {
            gate.unlock();
            worker.shutdownNow();
        }
    }

    @Test
    void policyLeavesSingleStreamRemoteLinuxAndNonblockingTransfersAlone() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        InetAddress remote = InetAddress.getByAddress(new byte[]{(byte) 192, 0, 2, 1});
        assertTrue(NetTestWriteGate.applies("Mac OS X", true, 4, loopback));
        assertFalse(NetTestWriteGate.applies("Mac OS X", true, 1, loopback));
        assertFalse(NetTestWriteGate.applies("Mac OS X", false, 4, loopback));
        assertFalse(NetTestWriteGate.applies("Mac OS X", true, 4, remote));
        assertFalse(NetTestWriteGate.applies("Linux", true, 4, loopback));
    }
}
