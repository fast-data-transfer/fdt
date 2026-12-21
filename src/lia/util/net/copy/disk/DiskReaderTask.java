/*
 * $Id$
 */
package lia.util.net.copy.disk;

import lia.util.net.common.Config;
import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.common.SystemLoadMonitor;
import lia.util.net.common.Utils;
import lia.util.net.copy.FDTReaderSession;
import lia.util.net.copy.FileBlock;
import lia.util.net.copy.FileSession;
import lia.util.net.copy.FileReaderSession;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * This class will read the files for a specific partitionID
 * and FDTReaderSession. The tuple ( partitionID, FDTReaderSession ) identifies
 * this task.
 */
public class DiskReaderTask extends GenericDiskTask {

    private static final Logger logger = Logger.getLogger(DiskReaderTask.class.getName());

    private static final DiskReaderManager diskReaderManager = DiskReaderManager.getInstance();
    private final MessageDigest md5Sum;
    private final boolean computeMD5;
    private final FDTReaderSession fdtSession;
    List<FileSession> fileSessions;
    private AtomicBoolean isFinished = new AtomicBoolean(false);
    private int addedFBS = 0;

    private final boolean throttleReads;
    private final AtomicLong nextOffset;
    private long nextThrottleCheck;

    /**
     * @throws NullPointerException if fdtSession is null or fileSessions list is null
     **/
    public DiskReaderTask(final int partitionID, final int taskIndex, final List<FileSession> fileSessions, final FDTReaderSession fdtSession) {
        this(partitionID, taskIndex, fileSessions, fdtSession, null);
    }

    public DiskReaderTask(int partitionID, int taskIndex, List<FileSession> fileSessions,
                          FDTReaderSession fdtSession, AtomicLong nextOffset) {
        super(partitionID, taskIndex);
        boolean bComputeMD5 = Config.getInstance().computeMD5();
        MessageDigest md5SumTMP = null;

        if (fdtSession == null) throw new NullPointerException("FDTSession cannot be null");
        if (fileSessions == null) throw new NullPointerException("FileSessions cannot be null");

        this.fileSessions = fileSessions;
        this.fdtSession = fdtSession;
        this.nextOffset = nextOffset;
        this.myName = new StringBuilder("DiskReaderTask - partitionID: ").append(partitionID).append(" taskID: ").append(taskIndex).append(" - [ ").append(fdtSession.toString()).append(" ]").toString();

        if (bComputeMD5) {
            try {
                md5SumTMP = MessageDigest.getInstance("MD5");
            } catch (Throwable t) {
                logger.log(Level.WARNING, " \n\n\n Cannot compute MD5. Unable to initiate the MessageDigest engine. Cause: ", t);
                md5SumTMP = null;
            }
        }

        if (md5SumTMP != null) {
            bComputeMD5 = true;
        } else {
            bComputeMD5 = false;
        }

        md5Sum = md5SumTMP;
        computeMD5 = bComputeMD5;
        throttleReads = Config.getInstance().isThrottlingEnabled();
    }

    public void stopIt() {
        if (isFinished.compareAndSet(false, true)) {
            //interrupt it if it's blocked in waiting
            fdtSession.finishReader(partitionID, this);
        }
    }

    private static int readDirectFile(FileSession file, FileChannel channel, ByteBuffer buffer, long offset)
            throws IOException {
        long remaining = file.sessionSize() - offset;
        int logical = (int) Math.min(buffer.capacity(), remaining);
        int emptyReads = 0;
        while (buffer.position() < logical) {
            long position = offset + buffer.position();
            file.checkDirectBuffer(buffer, position);
            int count = channel.read(buffer, position);
            if (count < 0 || (count == 0 && ++emptyReads == 3)) {
                throw new IOException("Short direct read from " + file.fileName() + " at offset " + position);
            }
            if (count > 0) emptyReads = 0;
        }
        buffer.position(logical);
        return logical;
    }

    private void throttle() throws InterruptedException {
        if (throttleReads) {
            long now = System.nanoTime();
            if (nextThrottleCheck == 0 || now - nextThrottleCheck >= 0) {
                SystemLoadMonitor.sleepIfBusy();
                nextThrottleCheck = now + SystemLoadMonitor.throttleIntervalNanos();
            }
        }
    }

    private void reportRead(long count) {
        diskReaderManager.addAndGetTotalBytes(count);
        diskReaderManager.addAndGetUtilBytes(count);
        addAndGetTotalBytes(count);
        addAndGetUtilBytes(count);
        fdtSession.addAndGetTotalBytes(count);
        fdtSession.addAndGetUtilBytes(count);
    }

    private void readRanges(FileSession file, FileChannel channel, DirectByteBufferPool pool)
            throws IOException, InterruptedException {
        int blockSize = pool.getBufferSize();
        while (!fdtSession.isClosed()) {
            long offset = nextOffset.getAndAdd(blockSize);
            if (offset >= file.sessionSize()) return;
            throttle();
            ByteBuffer buffer = pool.poll(100, TimeUnit.MILLISECONDS);
            while (buffer == null && !fdtSession.isClosed()) {
                buffer = pool.poll(100, TimeUnit.MILLISECONDS);
            }
            if (buffer == null) return;
            boolean queued = false;
            try {
                int count = (int) Math.min(blockSize, file.sessionSize() - offset);
                if (file.directAlignment() > 0) {
                    readDirectFile(file, channel, buffer, offset);
                } else {
                    buffer.limit(count);
                    int emptyReads = 0;
                    while (buffer.hasRemaining()) {
                        int read = channel.read(buffer, offset + buffer.position());
                        if (read < 0 || (read == 0 && ++emptyReads == 3)) {
                            throw new IOException("Short read from " + file.fileName() + " at offset " + offset);
                        }
                        if (read > 0) emptyReads = 0;
                    }
                }
                buffer.flip();
                FileBlock block = FileBlock.getInstance(fdtSession.sessionID(), file.sessionID(), offset, buffer);
                while (!queued && !fdtSession.isClosed()) {
                    queued = fdtSession.fileBlockQueue.offer(block, 100, TimeUnit.MILLISECONDS);
                }
                if (queued) {
                    reportRead(count);
                    if (file.cProcessedBytes.addAndGet(count) == file.sessionSize()) {
                        fdtSession.finishFileSession(file.sessionID(), null);
                    }
                }
            } finally {
                if (!queued) pool.put(buffer);
            }
        }
    }

    private void queueFileRanges(FileSession file, FileChannel channel, int blockSize)
            throws InterruptedException {
        long offset = 0;
        while (!fdtSession.isClosed() && offset < file.sessionSize()) {
            int count = (int) Math.min(blockSize, file.sessionSize() - offset);
            FileBlock block = FileBlock.fileRange(fdtSession.sessionID(), file.sessionID(), offset, channel, count);
            if (fdtSession.fileBlockQueue.offer(block, 100, TimeUnit.MILLISECONDS)) {
                offset += count;
            }
        }
        // The channel is released by session cleanup once socket workers stop using the ranges.
    }

    public void run() {


        String cName = Thread.currentThread().getName();

        Thread.currentThread().setName(myName);
        if (logger.isLoggable(Level.FINE)) {
            logger.log(Level.FINE, myName + " started");
        }

        Throwable downCause = null;
        ByteBuffer buff = null;
        FileBlock fileBlock = null;
        long cPosition, readBytes;

        FileSession currentFileSession = null;
        FileChannel cuurentFileChannel = null;
        final boolean computeMD5 = this.computeMD5;
        final FDTReaderSession fdtSession = this.fdtSession;
        final DirectByteBufferPool bufferPool = fdtSession.payloadPool();
        if (fdtSession == null) {
            logger.log(Level.WARNING, "\n\n FDT Session is null in DiskReaderTask !! Will stop reader task\n\n");
        }

        try {
            while (!fdtSession.isClosed()) {
                for (final FileSession fileSession : fileSessions) {
                    currentFileSession = fileSession;

                    if (fileSession.isClosed()) {
                        fdtSession.finishFileSession(fileSession.sessionID(), null);
                        continue;
                    }

                    if (logger.isLoggable(Level.FINE)) {
                        logger.log(Level.FINE, " [ FileReaderTask ] for FileSession (" + fileSession.sessionID() + ") " + fileSession.fileName() + " started");
                    }

                    downCause = null;
                    final FileChannel fileChannel = (fileSession.isZero()) ? null : fileSession.getChannel();
                    if (fdtSession.useFileRanges() && fileSession instanceof FileReaderSession
                            && ((FileReaderSession) fileSession).supportsPositionalReads()) {
                        queueFileRanges(fileSession, fileChannel, bufferPool.getBufferSize());
                        continue;
                    }
                    if (nextOffset != null) {
                        readRanges(fileSession, fileChannel, bufferPool);
                        return;
                    }
                    cuurentFileChannel = fileChannel;

                    if (fileChannel != null || fileSession.isZero()) {
                        if (computeMD5) {
                            md5Sum.reset();
                        }

                        cPosition = (fileSession.isZero()) ? 0 : fileChannel.position();

                        for (; ; ) {

                            throttle();

                            //try to get a new buffer from the pool
                            buff = null;
                            fileBlock = null;

                            while (buff == null) {
                                if (fdtSession.isClosed()) {
                                    return;
                                }
                                buff = bufferPool.poll(2, TimeUnit.SECONDS);
                            }

                            if (fileSession.isZero()) {
                                //Just play with the buffer markers ... do not even touch /dev/zero
                                readBytes = buff.capacity();
                                buff.position(0);
                                buff.limit(buff.capacity());
                            } else {
                                if (fileSession.directAlignment() > 0) {
                                    readBytes = cPosition == fileSession.sessionSize() ? -1
                                            : readDirectFile(fileSession, fileChannel, buff, cPosition);
                                } else {
                                    readBytes = fileChannel.read(buff);
                                }
                                if (logger.isLoggable(Level.FINEST)) {
                                    StringBuilder sb = new StringBuilder(1024);
                                    sb.append(" [ DiskReaderTask ] FileReaderSession ").append(fileSession.sessionID()).append(": ").append(fileSession.fileName());
                                    sb.append(" fdtSession: ").append(fdtSession.sessionID()).append(" read: ").append(readBytes);
                                    logger.log(Level.FINEST, sb.toString());
                                }
                            }

                            if (readBytes == -1) {//EOF
                                if (fileSession.cProcessedBytes.get() == fileSession.sessionSize()) {
                                    fdtSession.finishFileSession(fileSession.sessionID(), null);
                                } else {
                                    if (!fdtSession.loop()) {
                                        StringBuilder sbEx = new StringBuilder();
                                        sbEx.append("FileSession: ( ").append(fileSession.sessionID()).append(" ): ").append(fileSession.fileName());
                                        sbEx.append(" total length: ").append(fileSession.sessionSize()).append(" != total read until EOF: ").append(fileSession.cProcessedBytes.get());
                                        fdtSession.finishFileSession(fileSession.sessionID(), new IOException(sbEx.toString()));
                                    } else {
                                        fileChannel.position(0);
                                    }
                                }
                                bufferPool.put(buff);
                                buff = null;
                                fileBlock = null;
                                if (computeMD5) {
                                    byte[] md5ByteArray = md5Sum.digest();
                                    if (logger.isLoggable(Level.FINEST)) {
                                        logger.log(Level.FINEST, Utils.md5ToString(md5ByteArray) + "   --->  " + fileSession.fileName()
                                        );
                                    }
                                    fdtSession.setMD5Sum(fileSession.sessionID(), md5ByteArray);
                                }
                                break;
                            }

                            if (computeMD5) {
                                ByteBuffer digestBuffer = buff.duplicate();
                                if (!fileSession.isZero()) digestBuffer.flip();
                                md5Sum.update(digestBuffer);
                            }

                            fileSession.cProcessedBytes.addAndGet(readBytes);
                            reportRead(readBytes);

                            if (!fileSession.isZero()) {
                                buff.flip();
                            }

                            fileBlock = FileBlock.getInstance(fdtSession.sessionID(), fileSession.sessionID(), cPosition, buff);
                            cPosition += readBytes;

                            if (!fdtSession.isClosed()) {
                                while (!fdtSession.fileBlockQueue.offer(fileBlock, 2, TimeUnit.SECONDS)) {
                                    if (fdtSession.isClosed()) {
                                        return;
                                    }
                                }
                                fileBlock = null;
                                buff = null;
                                addedFBS++;
                            } else {
                                try {
                                    if (fileBlock != null && fileBlock.buff != null) {
                                        bufferPool.put(fileBlock.buff);
                                        buff = null;
                                        fileBlock = null;
                                    }
                                    return;
                                } catch (Throwable t1) {
                                    if (logger.isLoggable(Level.FINER)) {
                                        logger.log(Level.FINER, " Got exception returning bufer to the buffer pool", t1);
                                    }
                                }
                            }

                            fileBlock = null;
                        }//while()

                    } else {
                        if (logger.isLoggable(Level.FINER)) {
                            logger.log(Level.FINER, " Null file channel for fileSession" + fileSession);
                        }
                        downCause = new NullPointerException("Null File Channel inside reader worker");
                        downCause.fillInStackTrace();
                        fdtSession.finishFileSession(fileSession.sessionID(), downCause);
                    }

                }//for - fileSession

                if (!fdtSession.loop()) {
                    break;
                }
            }//for

        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!fdtSession.isClosed()) {
                fdtSession.close("Disk read interrupted", interrupted);
            }
        } catch (IOException ioe) {
            //check for down
            if (isFinished.get() || fdtSession.isClosed()) {//most likely a normal error
                logger.log(Level.FINEST, " [ HANDLED ] Got I/O Exception reading FileSession (" + currentFileSession.sessionID() + ") " + currentFileSession.fileName(), ioe);
                return;
            }

            if (!isFinished.getAndSet(true) && !fdtSession.isClosed()) {//most likely a normal error
                logger.log(Level.INFO, " [ HANDLED ] Got I/O Exception reading FileSession (" + currentFileSession.sessionID() + ") / " + currentFileSession.fileName(), ioe);
                downCause = ioe;
                fdtSession.finishFileSession(currentFileSession.sessionID(), downCause);
                return;
            }

            downCause = ioe;
            fdtSession.finishFileSession(currentFileSession.sessionID(), downCause);

        } catch (Throwable t) {
            if (isFinished.get() || fdtSession.isClosed()) {//most likely a normal error
                logger.log(Level.FINEST, "Got General Exception reading FileSession (" + currentFileSession.sessionID() + ") " + currentFileSession.fileName(), t);
                return;
            }

            downCause = t;
            fdtSession.finishFileSession(currentFileSession.sessionID(), downCause);
        } finally {

            if (logger.isLoggable(Level.FINE)) {
                final StringBuilder logMsg = new StringBuilder("DiskReaderTask - partitionID: ").append(partitionID).append(" taskID: ").append(this.taskID);
                if (downCause == null) {
                    logMsg.append(" Normal exit fdtSession.isClosed() = ").append(fdtSession.isClosed());
                } else {
                    logMsg.append(" Exit with error: ").append(Utils.getStackTrace(downCause)).append("fdtSession.isClosed() = ").append(fdtSession.isClosed());
                }
                logger.log(Level.FINE, logMsg.toString());
            }

            if (cuurentFileChannel != null) {
                try {
                    cuurentFileChannel.close();
                } catch (Throwable ignore) {
                }
            }

            try {
                if (buff != null) {
                    bufferPool.put(buff);
                    try {
                        if (fileBlock != null && fileBlock.buff != null && fileBlock.buff != buff) {
                            boolean bPut = bufferPool.put(fileBlock.buff);
                            if (logger.isLoggable(Level.FINEST)) {
                                logger.log(Level.FINEST, " [ FINALLY ] DiskReaderTask RETURNING FB buff: " + fileBlock.buff + " to pool [ " + bPut + " ]");
                            }
                        }
                    } catch (Throwable t1) {
                        if (logger.isLoggable(Level.FINER)) {
                            logger.log(Level.FINER, " Got exception returning bufer to the buffer pool", t1);
                        }
                    }
                    buff = null;
                    fileBlock = null;
                }
            } catch (Throwable t1) {
                if (logger.isLoggable(Level.FINER)) {
                    logger.log(Level.FINER, " Got exception returning bufer to the buffer pool", t1);
                }
            }

            if (logger.isLoggable(Level.FINE)) {
                logger.log(Level.FINE, "\n\n " + myName + " finishes. " +
                        "\n fdtSession is " + ((fdtSession.isClosed()) ? "closed" : "open") + "" +
                        " Processed FBS = " + addedFBS + " \n\n");
            }

            Thread.currentThread().setName(cName);
        }

    }//run()
}
