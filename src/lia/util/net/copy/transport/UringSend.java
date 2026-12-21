package lia.util.net.copy.transport;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Experimental Linux TCP transmitter. Native code retains a payload until its reuse completion. */
final class UringSend implements WritableByteChannel {
    private static final ConcurrentLinkedQueue<ByteBuffer> retainedBuffers = new ConcurrentLinkedQueue<>();
    public interface API extends Library {
        int fdt_uring_probe();
        Pointer fdt_uring_open(int descriptor);
        int fdt_uring_send(Pointer context, Pointer buffer, int length);
        long fdt_uring_copied_requests(Pointer context);
        void fdt_uring_close(Pointer context);
    }

    private static final class NativeAPI {
        static final API INSTANCE = Native.load("fdt_uring", API.class);
    }

    private final Pointer context;
    private final SocketChannel socket;
    private boolean open = true;
    private boolean canReleaseBuffer = true;

    static void validate() throws IOException {
        if (!Platform.isLinux()) throw new IOException("io_uring SEND_ZC requires Linux");
        try {
            Class<?> channel = Class.forName("sun.nio.ch.SocketChannelImpl");
            channel.getDeclaredField("fdVal").setAccessible(true);
            int result = NativeAPI.INSTANCE.fdt_uring_probe();
            if (result != 0) throw new IOException("io_uring SEND_ZC is unavailable (errno " + -result + ")");
        } catch (LinkageError failure) {
            throw new IOException("Cannot load libfdt_uring; build the Linux native prototype", failure);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            throw new IOException("io_uring requires OpenJDK and --add-opens=java.base/sun.nio.ch=ALL-UNNAMED", failure);
        }
    }

    UringSend(SocketChannel socket) throws IOException {
        this.socket = socket;
        try {
            Field descriptor = socket.getClass().getDeclaredField("fdVal");
            descriptor.setAccessible(true);
            context = NativeAPI.INSTANCE.fdt_uring_open(descriptor.getInt(socket));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            throw new IOException("io_uring requires an OpenJDK socket and --add-opens=java.base/sun.nio.ch=ALL-UNNAMED", failure);
        }
        if (context == null) {
            throw new IOException("Cannot initialize the io_uring transmitter (errno " + Native.getLastError() + ")");
        }
    }

    @Override
    public int write(ByteBuffer source) throws IOException {
        if (!isOpen()) throw new java.nio.channels.ClosedChannelException();
        int count = NativeAPI.INSTANCE.fdt_uring_send(context,
                Native.getDirectBufferPointer(source).share(source.position()), source.remaining());
        if (count == Integer.MIN_VALUE) {
            canReleaseBuffer = false;
            retainedBuffers.add(source);
            throw new IOException("io_uring lost a buffer reuse notification");
        }
        if (count < 0) throw new IOException("io_uring SEND_ZC failed (errno " + -count + ")");
        source.position(source.position() + count);
        return count;
    }

    boolean canReleaseBuffer() {
        return canReleaseBuffer;
    }

    @Override
    public boolean isOpen() {
        return open && socket.isOpen();
    }

    @Override
    public void close() {
        if (open) {
            open = false;
            long copied = NativeAPI.INSTANCE.fdt_uring_copied_requests(context);
            NativeAPI.INSTANCE.fdt_uring_close(context);
            java.util.logging.Logger.getLogger(UringSend.class.getName())
                    .info("io_uring SEND_ZC requests that used a copy: " + copied);
        }
    }
}
