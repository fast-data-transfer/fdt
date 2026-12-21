package lia.util.net.copy.transport;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;

/** Optional kernel sink for link testing; it does not deliver a userspace payload. */
public final class NetTestKernelReceiver implements AutoCloseable {
    private static final int F_DUPFD_CLOEXEC = 1030;
    private static final int MSG_TRUNC = 0x20;
    private static final int MSG_DONTWAIT = 0x40;
    private static final int EINTR = 4;
    private static final int EAGAIN = 11;

    /** Direct mapping avoids per-receive proxy argument arrays and boxed native lengths. */
    private static final class LibC {
        static { Native.register(Platform.C_LIBRARY_NAME); }
        static native int fcntl(int descriptor, int command, int argument);
        static native long recv(int descriptor, Pointer buffer, long length, int flags);
        static native int poll(Pointer descriptors, long count, int timeout);
        static native int close(int descriptor);
    }

    // Owned by the worker thread. Closing the Java channel cannot recycle this descriptor.
    private int descriptor;
    private final Memory pollDescriptor;

    /** Socket lifecycle must be locked until duplication completes. */
    public NetTestKernelReceiver(SocketChannel socket) throws IOException {
        if (!Platform.isLinux() || Native.POINTER_SIZE != 8) {
            throw new IOException("fdt.nettestSkipRxCopy requires 64-bit Linux");
        }
        if (!socket.isOpen()) throw new ClosedChannelException();
        final int original;
        try {
            Field field = socket.getClass().getDeclaredField("fdVal");
            field.setAccessible(true);
            original = field.getInt(socket);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            throw new IOException("fdt.nettestSkipRxCopy requires OpenJDK and "
                    + "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED", unavailable);
        }
        int owned = LibC.fcntl(original, F_DUPFD_CLOEXEC, 0);
        if (owned < 0) throw new IOException("Cannot duplicate benchmark socket (errno " + Native.getLastError() + ")");
        Memory poll = null;
        try {
            poll = new Memory(8); // Linux struct pollfd: int fd, short events, short revents.
            poll.setInt(0, owned);
            poll.setShort(4, (short) 1); // POLLIN; EOF/error also wake poll.
            poll.setShort(6, (short) 0);
        } catch (RuntimeException | Error failure) {
            LibC.close(owned);
            if (poll != null) poll.close();
            throw failure;
        }
        descriptor = owned;
        pollDescriptor = poll;
    }

    public int discard(int maximum) throws IOException {
        if (descriptor < 0) throw new ClosedChannelException();
        if (maximum <= 0) throw new IllegalArgumentException("Receive size must be positive");
        long received = LibC.recv(descriptor, Pointer.NULL, maximum, MSG_TRUNC | MSG_DONTWAIT);
        if (received > 0) return (int) received;
        if (received == 0) return -1;
        int error = Native.getLastError();
        if (error == EAGAIN || error == EINTR) return 0;
        throw new IOException("Kernel benchmark receive failed (errno " + error + ")");
    }

    public void awaitReadable(int milliseconds) throws IOException {
        if (descriptor < 0) throw new ClosedChannelException();
        if (milliseconds < 0) throw new IllegalArgumentException("Wait must be bounded");
        if (LibC.poll(pollDescriptor, 1, milliseconds) < 0) {
            int error = Native.getLastError();
            if (error != EINTR) throw new IOException("Kernel benchmark poll failed (errno " + error + ")");
        }
    }

    public void close() {
        if (descriptor >= 0) {
            int owned = descriptor;
            descriptor = -1;
            // On Linux, close must not be retried on EINTR: the descriptor may already be reused.
            LibC.close(owned);
            pollDescriptor.close();
        }
    }
}
