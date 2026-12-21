/*
 * $Id$
 */
package lia.util.net.copy.disk;

import lia.util.net.common.Utils;
import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.copy.FDTSession;
import lia.util.net.copy.FDTSessionManager;
import lia.util.net.copy.FileBlock;
import lia.util.net.copy.FileSession;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * per partition DiskWriterTask .... ( there may be more than one writer per
 * partition )
 *
 * @author ramiro
 */
public class DiskWriterTask extends GenericDiskTask {

    private static final Logger logger = Logger.getLogger(DiskWriterTask.class.getName());

    private static final DiskWriterManager dwm = DiskWriterManager.getInstance();

    private static final FDTSessionManager fsm = FDTSessionManager.getInstance();
    final BlockingQueue<FileBlock> queue;
    private final Lock countersRLock;
    private final Lock countersWLock;
    private final AtomicBoolean hasToRun;
    private final boolean doNotForceOnClose;
    public long dtTake;
    public long dtWrite;
    public long dtFinishSession;
    public long dtTotal;
    long sTime;
    long sTimeWrite;
    long sTimeFinish;
    long finishTime;

    DiskWriterTask(int partitionID, int writerID, BlockingQueue<FileBlock> queue) {
        super(partitionID, writerID);
        this.queue = queue;
        hasToRun = new AtomicBoolean(true);
        final ReadWriteLock rwl = new ReentrantReadWriteLock();
        countersRLock = rwl.readLock();
        countersWLock = rwl.writeLock();
        final boolean hasP = (System.getProperty("fdt.doNotForceOnClose") != null);
        doNotForceOnClose = (hasP) ? Boolean.getBoolean("fdt.doNotForceOnClose") : true;
    }

    static int writeFully(FileChannel channel, ByteBuffer buffer, long offset, boolean sequential) throws IOException {
        int written = 0;
        int consecutiveEmptyWrites = 0;
        while (buffer.hasRemaining()) {
            int count = sequential ? channel.write(buffer) : channel.write(buffer, offset + written);
            if (count > 0) {
                written += count;
                consecutiveEmptyWrites = 0;
            } else if (++consecutiveEmptyWrites == 3) {
                throw new IOException("Write made no progress at file offset " + (offset + written));
            }
        }
        return written;
    }

    private static int writeBlock(FileSession file, FileChannel channel, FileBlock block) throws IOException {
        ByteBuffer buffer = block.buff;
        int logical = buffer.remaining();
        int alignment = file.directAlignment();
        if (alignment == 0) {
            return writeFully(channel, buffer, block.fileOffset, file.isLoop());
        }
        if (logical % alignment != 0) {
            long paddedLength = ((long) logical + alignment - 1) & -(long) alignment;
            if (block.fileOffset != file.sessionSize() - logical || paddedLength > buffer.capacity() - buffer.position()) {
                throw new IOException("Unaligned direct write to " + file.fileName() + " at offset " + block.fileOffset);
            }
            int dataEnd = buffer.limit();
            buffer.limit(buffer.position() + (int) paddedLength);
            buffer.position(dataEnd);
            while (buffer.hasRemaining()) buffer.put((byte) 0);
            buffer.position(dataEnd - logical);
        }
        int start = buffer.position();
        int emptyWrites = 0;
        while (buffer.hasRemaining()) {
            long position = block.fileOffset + buffer.position() - start;
            file.checkDirectBuffer(buffer, position);
            int count = channel.write(buffer, position);
            if (count == 0 && ++emptyWrites == 3) {
                throw new IOException("Short direct write to " + file.fileName() + " at offset " + position);
            }
            if (count > 0) emptyWrites = 0;
        }
        return logical;
    }

    public void stopIt() {

        if (hasToRun.compareAndSet(true, false)) {
            logger.log(Level.INFO, this.myName + " STOPPED!");

        }

    }

    public final Lock getCountersRLock() {
        return countersRLock;
    }

    public int partitionID() {
        return partitionID;
    }

    public BlockingQueue<FileBlock> queue() {
        return queue;
    }

    public final int writerID() {
        return taskID;
    }

    @Override
    public void run() {

        final String cName = Thread.currentThread().getName();
        this.myName = new StringBuilder("DiskWriterTask [ partitionID=").append(this.partitionID)
                .append(", writerID= ").append(this.taskID).append(", tid=").append(Thread.currentThread().getId())
                .append(" ] since: ").append(new java.util.Date()).toString();

        try {
            Thread.currentThread().setName(myName);
        } catch (Throwable t1) {
            logger.log(Level.SEVERE, "Got exception trying to set thread name for DiskWriterTask", t1);
        }


        final BlockingQueue<FileBlock> queue = this.queue;

        logger.log(Level.INFO, myName + " STARTED. Active = " + hasToRun.get());

        while (hasToRun.get()) {

            FileBlock fileBlock = null;
            FileChannel fileChannel = null;
            FileSession fileSession = null;
            FDTSession fdtSession = null;

            try {
                sTime = System.nanoTime();
                sTimeFinish = 0;

                fileBlock = queue.poll(10, TimeUnit.SECONDS);

                if ((fileBlock == null) || (fileBlock.buff == null)) {// Timeout
                    if (hasToRun.get()) {
                        continue;
                    }

                    break;
                }

                fdtSession = fsm.getSession(fileBlock.fdtSessionID);

                if (fdtSession == null) {// way to fast ...
                    logger.log(Level.WARNING, myName + " Got a fileBlock for fdtSessionID: " + fileBlock.fdtSessionID
                            + " but the session does not appear to be in the manager's map");
                    continue;
                }

                fileSession = fdtSession.getFileSession(fileBlock.fileSessionID);

                if (fileSession == null) {
                    logger.log(Level.WARNING, " No such fileSession in local map [ fileSessionID: "
                            + fileBlock.fileSessionID + ", fdtSessionID: " + fileBlock.fdtSessionID + " ]");
                    continue;
                }

                sTimeWrite = System.nanoTime();

                fileChannel = fileSession.getChannel();
                if (fileChannel != null) {
                    long length = fileSession.sessionSize();
                    if (length >= 0 && (fileBlock.fileOffset < 0 || fileBlock.fileOffset > length
                            || fileBlock.buff.remaining() > length - fileBlock.fileOffset)) {
                        throw new IOException("Received block outside declared file size for " + fileSession.fileName());
                    }
                    int writtenBytes = writeBlock(fileSession, fileChannel, fileBlock);
                    long processedBytes = fileSession.cProcessedBytes.addAndGet(writtenBytes);

                    dwm.addAndGetTotalBytes(writtenBytes);
                    dwm.addAndGetUtilBytes(writtenBytes);
                    addAndGetTotalBytes(writtenBytes);
                    addAndGetUtilBytes(writtenBytes);
                    fdtSession.addAndGetTotalBytes(writtenBytes);
                    fdtSession.addAndGetUtilBytes(writtenBytes);

                    if (processedBytes == fileSession.sessionSize()) {
                        if (!fdtSession.loop()) {
                            if (!fileSession.isNull() && !fileSession.isZero() && fileSession.usesLocalFileIO()) {
                                fileChannel.truncate(fileSession.sessionSize());
                            }
                            if (!doNotForceOnClose && !fileSession.isNull() && !fileSession.isZero()) {
                                fileChannel.force(true);
                            }
                            fileChannel.close();
                        }

                        if (logger.isLoggable(Level.FINE)) {
                            logger.log(Level.FINE, "\n " + myName + " ... All the bytes ( " + fileSession.sessionSize()
                                    + " ) for [  ( " + fileSession.sessionID() + " ): " + fileSession.fileName()
                                    + " ] have been written ");
                        }

                        if (!fdtSession.loop()) {
                            fdtSession.finishFileSession(fileSession.sessionID(), null);
                        }

                        fileSession.close(null, null);

                        sTimeFinish = System.nanoTime();

                    }

                } else {
                    Throwable downCause = new NullPointerException("Null File Channel inside disk writer worker [ "
                            + myName + " ] for [  ( " + fileSession.sessionID() + " ): " + fileSession.fileName()
                            + " ]");
                    downCause.fillInStackTrace();
                    sTimeFinish = System.nanoTime();
                    fsm.getSession(fileBlock.fdtSessionID).finishFileSession(fileSession.sessionID(), downCause);
                }

                finishTime = System.nanoTime();

                countersWLock.lock();
                try {
                    dtTotal += (finishTime - sTime);
                    dtTake += (sTimeWrite - sTime);
                    if (sTimeFinish != 0) {
                        dtWrite += (sTimeFinish - sTimeWrite);
                        dtFinishSession += (finishTime - sTimeFinish);
                    } else {
                        dtWrite += (finishTime - sTimeWrite);
                    }
                } finally {
                    countersWLock.unlock();
                }

            } catch (IOException ioe) {
                sTimeFinish = System.nanoTime();
                logger.log(Level.SEVERE,
                        myName + " ... Got I/O Exception writing to file [  ( " + fileSession.sessionID() + " ): "
                                + fileSession.fileName() + " ] offset: " + fileBlock.fileOffset, ioe);
                if (fileSession.sessionID() != null) {
                    fdtSession.finishFileSession(fileSession.sessionID(), ioe);
                }
            } catch (InterruptedException ie) {
                if (fileSession == null) {
                    logger.log(
                            Level.SEVERE,
                            myName
                                    + " ... Got InterruptedException Exception writing to file [  ( fileSession is null ) ] offset: "
                                    + ((fileBlock == null) ? " fileBlock is null" : "" + fileBlock.fileOffset), ie);
                } else {
                    logger.log(Level.SEVERE, myName + " ... Got InterruptedException Exception writing to file [  ( "
                            + fileSession.sessionID() + " ): " + fileSession.fileName() + " ] offset: "
                            + ((fileBlock == null) ? " fileBlock is null" : "" + fileBlock.fileOffset), ie);
                }
            } catch (Throwable t) {
                sTimeFinish = System.nanoTime();
                if (fileSession == null) {
                    logger.log(
                            Level.SEVERE,
                            myName
                                    + " ... Got GeneralException Exception writing to file [  ( fileSession is null ) ] offset: "
                                    + ((fileBlock == null) ? " fileBlock is null" : "" + fileBlock.fileOffset), t);
                } else {
                    logger.log(Level.SEVERE, myName + " ... Got GeneralException Exception writing to file [  ( "
                            + fileSession.sessionID() + " ): " + fileSession.fileName() + " ] offset: "
                            + ((fileBlock == null) ? " fileBlock is null" : "" + fileBlock.fileOffset), t);
                }

                if (fdtSession != null && fileSession != null && fileSession.sessionID() != null) {
                    fdtSession.finishFileSession(fileSession.sessionID(), t);
                }
            } finally {
                try {
                    if ((fileBlock != null) && (fileBlock.buff != null)) {
                        DirectByteBufferPool.recycle(fileBlock.buff);
                    }
                    fileBlock = null;
                } catch (Throwable t) {
                    logger.log(Level.SEVERE, myName + " ... unable to return the buffer to the bufferPool", t);
                }
            }

        }// while()

        try {
            Utils.drainFileBlockQueue(queue);
        } catch (Throwable t) {
            logger.log(Level.SEVERE, "Possbile buff loss from the pool", t);
        }

        try {
            Thread.currentThread().setName(cName);
        } catch (Throwable t) {
            // does not matter if did not succeed
        }

        stopIt();

        logger.log(Level.INFO, myName + " STOPPED! hasToRun() = " + hasToRun.get());
    }// run()
}
