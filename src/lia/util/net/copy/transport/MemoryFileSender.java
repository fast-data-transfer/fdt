package lia.util.net.copy.transport;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;

/** Sends an immutable benchmark payload from anonymous RAM through FileChannel.transferTo. */
final class MemoryFileSender implements WritableByteChannel {
    private static final class LibC {
        static { Native.register(Platform.C_LIBRARY_NAME); }
        static native int memfd_create(String name, int flags);
        static native int fcntl(int descriptor, int command, int argument);
        static native int close(int descriptor);
    }

    // Load the additional mappings only for an explicit huge-page request.
    private static final class HugeLibC {
        static { Native.register(Platform.C_LIBRARY_NAME); }
        static native int ftruncate(int descriptor, long length);
        static native Pointer mmap(Pointer address, long length, int protection, int flags, int descriptor, long offset);
        static native int munmap(Pointer address, long length);
        static native int madvise(Pointer address, long length, int advice);
    }

    private final FileChannel memory;
    private final SocketChannel socket;
    private final int capacity;
    private final long hugePageSnapshotBytes;

    MemoryFileSender(ByteBuffer payload, SocketChannel socket) throws IOException {
        if (!Platform.isLinux()) throw new IOException("Memory sendfile requires Linux memfd_create");
        this.socket = socket;
        capacity = payload.capacity();
        int descriptor = LibC.memfd_create("fdt-nettest", 3); // CLOEXEC | ALLOW_SEALING
        if (descriptor < 0) throw new IOException("Cannot allocate benchmark memfd (errno " + Native.getLastError() + ")");
        FileChannel opened = null;
        try {
            opened = FileChannel.open(Paths.get("/proc/self/fd/" + descriptor),
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            ByteBuffer initial = payload.duplicate();
            initial.clear();
            while (initial.hasRemaining()) {
                if (opened.write(initial) <= 0) throw new IOException("Cannot initialize benchmark memfd");
            }
            hugePageSnapshotBytes = Boolean.getBoolean("fdt.nettestHugePages")
                    ? promoteHugePages(descriptor, capacity) : 0;
            // F_ADD_SEALS: prevent writes, resizing and removal of the seals while TCP owns pages.
            if (LibC.fcntl(descriptor, 1033, 15) < 0) {
                throw new IOException("Cannot seal benchmark memfd (errno " + Native.getLastError() + ")");
            }
            memory = opened;
        } catch (IOException | RuntimeException | Error failure) {
            if (opened != null) {
                try { opened.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            }
            throw failure;
        } finally {
            LibC.close(descriptor);
        }
    }

    /** Collapse only this RAM snapshot; never change host THP policy or the network block size. */
    private static long promoteHugePages(int descriptor, int capacity) throws IOException {
        if (Native.POINTER_SIZE != 8) throw new IOException("Huge-page nettest snapshots require 64-bit Linux");
        final long huge;
        try {
            huge = Long.parseLong(new String(Files.readAllBytes(Paths.get(
                    "/sys/kernel/mm/transparent_hugepage/hpage_pmd_size")), StandardCharsets.US_ASCII).trim());
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid Linux PMD huge-page size", invalid);
        }
        if (huge < 4096 || huge > (1L << 30) || (huge & (huge - 1)) != 0) {
            throw new IOException("Unsupported Linux PMD huge-page size: " + huge);
        }
        long rounded = (capacity + huge - 1) & -huge;
        if (HugeLibC.ftruncate(descriptor, rounded) < 0) throw hugePageFailure("ftruncate");
        long reservationSize = rounded + huge;
        // Reserve our own address range before using MAP_FIXED; never replace another mapping.
        Pointer reserved = HugeLibC.mmap(Pointer.NULL, reservationSize, 0, 0x22, -1, 0); // PRIVATE | ANONYMOUS
        if (Pointer.nativeValue(reserved) == -1L) throw hugePageFailure("reserve mmap");
        Throwable failure = null;
        try {
            long address = (Pointer.nativeValue(reserved) + huge - 1) & -huge;
            Pointer aligned = new Pointer(address);
            Pointer mapped = HugeLibC.mmap(aligned, rounded, 3, 0x11, descriptor, 0); // READ | WRITE; SHARED | FIXED
            if (Pointer.nativeValue(mapped) == -1L) throw hugePageFailure("snapshot mmap");
            // MADV_COLLAPSE is synchronous and process-local, even with global THP set to never.
            // It may fail under memory pressure; an explicit request must report that failure.
            if (HugeLibC.madvise(aligned, rounded, 25) < 0) throw hugePageFailure("MADV_COLLAPSE (Linux 6.1+)");
            return rounded;
        } catch (IOException | RuntimeException | Error exception) {
            failure = exception;
            throw exception;
        } finally {
            // Release the writable mapping before F_SEAL_WRITE. The file retains its pages.
            if (HugeLibC.munmap(reserved, reservationSize) < 0) {
                IOException unmapFailure = hugePageFailure("munmap");
                if (failure != null) failure.addSuppressed(unmapFailure);
                else throw unmapFailure;
            }
        }
    }

    private static IOException hugePageFailure(String operation) {
        return new IOException("Huge-page benchmark snapshot: " + operation
                + " failed (errno " + Native.getLastError() + ")");
    }

    long hugePageSnapshotBytes() { return hugePageSnapshotBytes; }

    public int write(ByteBuffer source) throws IOException {
        if (!isOpen()) throw new ClosedChannelException();
        if (source.capacity() != capacity) throw new IllegalArgumentException("Benchmark payload size changed");
        int sent = (int) memory.transferTo(source.position(), source.remaining(), socket);
        source.position(source.position() + sent);
        return sent;
    }

    public boolean isOpen() { return memory.isOpen() && socket.isOpen(); }

    public void close() throws IOException { memory.close(); }
}
