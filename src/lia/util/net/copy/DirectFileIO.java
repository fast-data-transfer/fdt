package lia.util.net.copy;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Set;

/** Linux direct I/O through the JDK's POSIX file provider. */
final class DirectFileIO {
    private static final int AT_FDCWD = -100;
    private static final int STATX_DIOALIGN = 0x2000;

    public interface LibC extends Library {
        int statx(int directory, String path, int flags, int mask, Pointer result);
    }

    private static final class Linux {
        static final LibC LIBC = Native.load(Platform.C_LIBRARY_NAME, LibC.class);
    }

    static void validateRuntime() {
        if (!Platform.isLinux() || Integer.parseInt(System.getProperty("java.specification.version").replace("1.", "")) < 21) {
            throw new IllegalArgumentException("-diskIO direct requires Linux and JDK 21 or later");
        }
    }

    static FileChannel open(Path path, Set<OpenOption> options) throws IOException {
        try {
            OpenOption direct = (OpenOption) Class.forName("com.sun.nio.file.ExtendedOpenOption")
                    .getField("DIRECT").get(null);
            options.add(direct);
            return FileChannel.open(path, options);
        } catch (ReflectiveOperationException | IOException | UnsupportedOperationException failure) {
            throw new IOException("Cannot open " + path + " for direct I/O: " + failure.getMessage(), failure);
        }
    }

    static int alignment(Path path) throws IOException {
        try (Memory info = new Memory(256)) {
            // These offsets are fixed by Linux's statx UAPI, including on 32-bit userspace.
            if (Linux.LIBC.statx(AT_FDCWD, path.toString(), 0, STATX_DIOALIGN, info) != 0) {
                throw new IOException("statx failed with errno " + Native.getLastError());
            }
            if ((info.getInt(0) & STATX_DIOALIGN) == 0) {
                throw new IOException("filesystem did not report STATX_DIOALIGN");
            }
            int memory = info.getInt(0x98);
            int offset = info.getInt(0x9c);
            // The Linux JDK also validates against the filesystem's fundamental block size.
            int jdkAlignment = Math.toIntExact(((Number) java.nio.file.FileStore.class.getMethod("getBlockSize")
                    .invoke(Files.getFileStore(path))).longValue());
            if (!powerOfTwo(memory) || !powerOfTwo(offset) || !powerOfTwo(jdkAlignment)) {
                throw new IOException("unsupported direct-I/O alignment");
            }
            int combined = Math.max(jdkAlignment, Math.max(memory, offset));
            if (combined > 4096) throw new IOException("alignment " + combined + " exceeds the 4096-byte buffer alignment");
            return combined;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            throw new IOException("Cannot determine direct I/O alignment for " + path + ": " + failure.getMessage(), failure);
        }
    }

    private static boolean powerOfTwo(int value) {
        return value > 0 && Integer.bitCount(value) == 1;
    }

    static void checkBuffer(ByteBuffer buffer, long offset, int alignment, Path path) throws IOException {
        Pointer address = Native.getDirectBufferPointer(buffer);
        if (address == null || (Pointer.nativeValue(address) + buffer.position()) % alignment != 0
                || offset % alignment != 0 || buffer.remaining() % alignment != 0) {
            throw new IOException("Unaligned direct I/O for " + path + " at offset " + offset
                    + " with length " + buffer.remaining() + ", required alignment " + alignment);
        }
    }
}
