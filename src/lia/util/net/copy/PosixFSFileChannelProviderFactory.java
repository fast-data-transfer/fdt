/*
 * Created on Jan 10, 2010
 *
 */
package lia.util.net.copy;

import lia.util.net.common.FileChannelProvider;
import lia.util.net.common.FileChannelProviderFactory;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.OpenOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/**
 * @author ramiro
 */
public class PosixFSFileChannelProviderFactory implements FileChannelProviderFactory {

    private final FileChannelProvider readerFileChannelProvider;
    private final FileChannelProvider writerFileChannelProvider;
    private final FileChannelProvider coordinatorChannelProvider;


    public PosixFSFileChannelProviderFactory() {
        this(false);
    }

    public PosixFSFileChannelProviderFactory(boolean direct) {
        if (direct) DirectFileIO.validateRuntime();
        this.readerFileChannelProvider = new PosixFSReaderFileChannelProvider(direct);
        this.writerFileChannelProvider = new PosixFSWriterFileChannelProvider(direct);
        this.coordinatorChannelProvider = new PosixFSCoordinatorChannelProvider();
    }

    /**
     * @param readerSession
     */
    public FileChannelProvider newReaderFileChannelProvider(FDTReaderSession readerSession) {
        return readerFileChannelProvider;
    }

    /**
     * @param writerSession
     */
    public FileChannelProvider newWriterFileChannelProvider(FDTWriterSession writerSession) {
        return writerFileChannelProvider;
    }

//    /**
//     * @param coordinatorSession
//     */
//    public FileChannelProvider newCoordinatorChannelProvider(FDTCoordinatorSession coordinatorSession) {
//        return coordinatorChannelProvider;
//    }

    private static final class PosixFSReaderFileChannelProvider implements FileChannelProvider, Serializable {
        private final boolean direct;

        private PosixFSReaderFileChannelProvider(boolean direct) {
            this.direct = direct;
        }

        public boolean usesDirectIO() { return direct; }

        public boolean supportsPositionalReads() { return true; }

        /**
         * @throws IOException
         */
        public File getFile(String fileName) throws IOException {
            return new File(fileName);
        }

        /**
         * @throws IOException
         */
        public int getPartitionID(File file) throws IOException {
            return PartitionMap.getPartitionFromCache(file);
        }

        /**
         * @param openMode
         */
        @SuppressWarnings("resource")
        public FileChannel getFileChannel(File file, String openMode) throws IOException {
            if (direct && file.isFile()) {
                Set<OpenOption> options = new HashSet<>();
                options.add(StandardOpenOption.READ);
                return DirectFileIO.open(file.toPath(), options);
            }
            return new FileInputStream(file).getChannel();
        }

    }

    private static final class PosixFSWriterFileChannelProvider implements FileChannelProvider {
        private final boolean direct;

        private PosixFSWriterFileChannelProvider(boolean direct) {
            this.direct = direct;
        }

        public boolean usesDirectIO() { return direct; }

        public boolean supportsPositionalReads() { return true; }

        /**
         * @throws IOException
         */
        public File getFile(String fileName) throws IOException {
            return new File(fileName);
        }

        /**
         * @throws IOException
         */
        public int getPartitionID(File file) throws IOException {
            if (file.exists()) {
                return PartitionMap.getPartitionFromCache(file);
            }

            return PartitionMap.getPartitionFromCache(file.getParentFile());
        }

        @SuppressWarnings("resource")
        public FileChannel getFileChannel(File file, final String openMode) throws IOException {
            if (direct && !FileSession.DEV_NULL_FILENAME.equals(file.getPath())) {
                Set<OpenOption> options = new HashSet<>();
                options.add(StandardOpenOption.WRITE);
                options.add(StandardOpenOption.READ);
                options.add(StandardOpenOption.CREATE);
                if ("rws".equals(openMode)) options.add(StandardOpenOption.SYNC);
                if ("rwd".equals(openMode)) options.add(StandardOpenOption.DSYNC);
                return DirectFileIO.open(file.toPath(), options);
            }
            if (openMode != null) {
                return new RandomAccessFile(file, openMode).getChannel();
            }

            return new FileOutputStream(file).getChannel();
        }

    }

    private static final class PosixFSCoordinatorChannelProvider implements FileChannelProvider {

        /**
         * @throws IOException
         */
        public File getFile(String fileName) throws IOException {
            return new File(fileName);
        }

        /**
         * @throws IOException
         */
        public int getPartitionID(File file) throws IOException {
            if (file.exists()) {
                return PartitionMap.getPartitionFromCache(file);
            }

            return PartitionMap.getPartitionFromCache(file.getParentFile());
        }

        @SuppressWarnings("resource")
        public FileChannel getFileChannel(File file, final String openMode) throws IOException {
            if (openMode != null) {
                return new RandomAccessFile(file, openMode).getChannel();
            }

            return new FileOutputStream(file).getChannel();
        }

    }

}
