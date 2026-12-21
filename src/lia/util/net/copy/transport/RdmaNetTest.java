package lia.util.net.copy.transport;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.copy.FDTSession;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** An opt-in, single-QP memory benchmark with TCP control. */
final class RdmaNetTest {
    public interface API extends Library {
        int fdt_rdma_probe();
        Pointer fdt_rdma_listen(String address);
        int fdt_rdma_port(Pointer listener);
        int fdt_rdma_accept(Pointer listener, byte[] cookie, int size, PointerByReference receiver);
        void fdt_rdma_close_listener(Pointer listener);
        int fdt_rdma_receive(Pointer receiver);
        void fdt_rdma_close_receiver(Pointer receiver);
        Pointer fdt_rdma_connect(String address, int port, byte[] cookie, Pointer payload, int size);
        int fdt_rdma_send(Pointer sender, int allowPost);
        int fdt_rdma_pending(Pointer sender);
        void fdt_rdma_close_sender(Pointer sender);
    }

    private static final class NativeAPI {
        static final API INSTANCE = Native.load("fdt_rdma", API.class);
    }

    private final FDTSession session;
    private final byte[] cookie;
    private final int payloadSize;
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile long bytes;
    private volatile boolean active;

    RdmaNetTest(FDTSession session) throws IOException {
        this.session = session;
        UUID id = session.sessionID();
        cookie = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        payloadSize = session.payloadBufferSize();
        if (payloadSize <= 0 || payloadSize > 16 * 1024 * 1024) {
            throw new IOException("RDMA benchmark requires blocks up to 16 MiB");
        }
        if (!Platform.isLinux()) throw new IOException("RDMA requires Linux");
        try {
            check(NativeAPI.INSTANCE.fdt_rdma_probe(), "Enumerating RDMA devices");
        } catch (LinkageError failure) {
            throw new IOException("Cannot load libfdt_rdma; build the Linux RDMA prototype", failure);
        }
    }

    int listen(String address, TCPTransportProvider transport) throws IOException {
        API api = NativeAPI.INSTANCE;
        Pointer listener = api.fdt_rdma_listen(address);
        if (listener == null) throw nativeError("Opening RDMA listener");
        int port = api.fdt_rdma_port(listener);
        if (port == 0) {
            api.fdt_rdma_close_listener(listener);
            throw new IOException("RDMA listener did not get a data port");
        }
        active = true;
        try {
            transport.executor.execute(() -> receive(api, listener));
        } catch (RuntimeException failure) {
            active = false;
            api.fdt_rdma_close_listener(listener);
            throw failure;
        }
        return port;
    }

    private void receive(API api, Pointer listener) {
        Pointer receiver = null;
        try {
            PointerByReference result = new PointerByReference();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!session.isClosed() && receiver == null) {
                int accepted = api.fdt_rdma_accept(listener, cookie, payloadSize, result);
                check(accepted, "Accepting RDMA connection");
                if (accepted > 0) receiver = result.getValue();
                else if (System.nanoTime() - deadline >= 0) throw new IOException("Timed out accepting RDMA connection");
            }
            long lastTrafficNanos = System.nanoTime();
            while (!session.isClosed() && receiver != null) {
                int count = api.fdt_rdma_receive(receiver);
                check(count, "Receiving RDMA payload");
                if (count != 0) {
                    bytes += count;
                    lastTrafficNanos = System.nanoTime();
                } else if (System.nanoTime() - lastTrafficNanos >= TimeUnit.SECONDS.toNanos(20)) {
                    throw new IOException("RDMA stream stopped making progress");
                }
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            failed(failure);
        } finally {
            if (receiver != null) api.fdt_rdma_close_receiver(receiver);
            api.fdt_rdma_close_listener(listener);
            finished.countDown();
        }
    }

    void connect(String address, int port, TCPTransportProvider transport) {
        active = true;
        transport.executor.execute(() -> send(address, port));
    }

    private void send(String address, int port) {
        API api = NativeAPI.INSTANCE;
        DirectByteBufferPool pool = null;
        ByteBuffer payload = null;
        Pointer sender = null;
        try {
            pool = session.payloadPool();
            payload = pool.poll(3, TimeUnit.SECONDS);
            if (payload == null) throw new IOException("No RDMA transmit buffer available");
            NetTestTask.fillPayload(payload, session.useRandomBenchmarkPayload());
            sender = api.fdt_rdma_connect(address, port, cookie, Native.getDirectBufferPointer(payload), payloadSize);
            if (sender == null) throw nativeError("Connecting RDMA stream");
            long deadline = 0;
            while (true) {
                boolean sending = !session.isClosed();
                if (!sending) {
                    if (deadline == 0) deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    if (api.fdt_rdma_pending(sender) == 0 || System.nanoTime() - deadline >= 0) break;
                }
                int count = api.fdt_rdma_send(sender, sending ? 1 : 0);
                check(count, "Sending RDMA payload");
                if (count != 0) bytes += count;
            }
        } catch (IOException | InterruptedException | RuntimeException | LinkageError failure) {
            failed(failure);
        } finally {
            if (sender != null) api.fdt_rdma_close_sender(sender);
            if (payload != null) pool.put(payload);
            finished.countDown();
        }
    }

    private void failed(Throwable error) {
        if (!session.isClosed()) session.close("RDMA benchmark failed", error);
    }

    private static void check(int result, String operation) throws IOException {
        if (result < 0) throw new IOException(operation + " failed (errno " + -result + ")");
    }

    private static IOException nativeError(String operation) {
        return new IOException(operation + " failed (errno " + Native.getLastError() + ")");
    }

    long bytes() {
        return bytes;
    }

    boolean await() throws InterruptedException {
        return !active || finished.await(3, TimeUnit.SECONDS);
    }
}
