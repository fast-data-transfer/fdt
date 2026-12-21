/*
 * $Id$
 */
package lia.util.net.copy.transport;

import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.common.Utils;
import lia.util.net.copy.FileBlock;
import lia.util.net.copy.FileBlockProducer;
import lia.util.net.copy.transport.internal.FDTSelectionKey;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The one and (not the) only writer over a channel
 *
 * @author ramiro
 */
public class SocketWriterTask extends SocketTask {

    /**
     * Logger used by this class
     */
    private static final Logger logger = Logger.getLogger(SocketWriterTask.class.getName());
    // private static final int MSS_SIZE = 16 * 1024 * 1024;
    private final AtomicReference<FDTSelectionKey> fdtSelectionKeyRef = new AtomicReference<FDTSelectionKey>(null);

    // private static final int BUFF_LEN_SIZE = 16 * 1024 * 1024;

    // private static final int RETRY_IO_COUNT = Config.getInstance().getRetryIOCount();
    private final TCPSessionWriter master;

    private final FileBlockProducer fileBlockProducer;
    private final FrameWriteState.Allowance allowance;

    SocketWriterTask(BlockingQueue<FDTSelectionKey> readyChannelsQueue, FileBlockProducer fileBlockProducer, TCPSessionWriter master) {
        super(readyChannelsQueue);
        this.fileBlockProducer = fileBlockProducer;
        this.master = master;
        this.allowance = requested -> (int) master.awaitSend(requested);
    }

    private long writeData() throws IOException, InterruptedException {
        final FDTSelectionKey key = fdtSelectionKeyRef.get();
        final FDTWriterKeyAttachement attach = (FDTWriterKeyAttachement) key.attachment();
        final SocketChannel channel = key.channel();
        for (;;) {
            if (!attach.hasBuffers()) {
                FileBlock block = fileBlockProducer.poll(5, TimeUnit.SECONDS);
                if (block == null) {
                    attach.updateLastOperation();
                    readyChannelsQueue.offer(key);
                    return 0;
                }
                boolean attached = false;
                try {
                    attached = FDTWriterKeyAttachement.fromFileBlock(block, attach);
                } finally {
                    if (!attached) {
                        attach.recycleBuffers();
                        if (block.buff != null) DirectByteBufferPool.recycle(block.buff);
                    }
                }
            }
            if (attach.fileBlock != null && attach.fileBlock.source != null) {
                if (!writeFileRange(channel, attach)) {
                    key.renewInterest();
                    return 0;
                }
                attach.recycleBuffers();
                continue;
            }
            // Let TCP segment the block. The rate allowance limits payload bytes,
            // not write size to an MTU, and survives partial/zero socket writes.
            long count = attach.frameWriteState.write(channel, attach.asArray(),
                    master.getRateLimit() > 0 ? allowance : null);
            if (count == 0) {
                key.renewInterest();
                return 0;
            }
            key.opCount = 0;
            addAndGetTotalBytes(count);
            master.addAndGetTotalBytes(count);
            attach.updateLastOperation();
            if (attach.isPayloadWritten()) {
                long payloadBytes = attach.fileBlock.length;
                addAndGetUtilBytes(payloadBytes);
                master.addAndGetUtilBytes(payloadBytes);
                attach.recycleBuffers();
            }
        }
    }

    private boolean writeFileRange(SocketChannel channel, FDTWriterKeyAttachement attach)
            throws IOException, InterruptedException {
        FileBlock extent = attach.fileBlock;
        ByteBuffer header = attach.header();
        while (header.hasRemaining()) {
            int count = channel.write(header);
            if (count == 0) return false;
            addAndGetTotalBytes(count);
            master.addAndGetTotalBytes(count);
        }
        while (attach.rangeSent < extent.length) {
            int remaining = extent.length - attach.rangeSent;
            int allowance = remaining;
            if (master.getRateLimit() > 0) {
                if (attach.rangeAllowance == 0) attach.rangeAllowance = (int) master.awaitSend(remaining);
                allowance = attach.rangeAllowance;
                if (allowance == 0) throw new IOException("File range transfer closed");
            }
            long count = extent.source.transferTo(extent.fileOffset + attach.rangeSent, allowance, channel);
            if (count == 0) {
                if (channel.isBlocking() || extent.source.size() < extent.fileOffset + extent.length) {
                    throw new IOException("File range made no progress at offset " + (extent.fileOffset + attach.rangeSent));
                }
                return false;
            }
            attach.rangeSent += (int) count;
            attach.rangeAllowance = Math.max(0, attach.rangeAllowance - (int) count);
            addAndGetTotalBytes(count);
            master.addAndGetTotalBytes(count);
        }
        addAndGetUtilBytes(extent.length);
        master.addAndGetUtilBytes(extent.length);
        master.fileRangeSent(extent);
        return true;
    }

    private void recycleBuffers() {
        try {
            final FDTSelectionKey fdtSelectionKey = fdtSelectionKeyRef.getAndSet(null);

            if (fdtSelectionKey != null) {
                FDTWriterKeyAttachement attach = (FDTWriterKeyAttachement) fdtSelectionKey.attachment();
                if (attach != null) {
                    attach.recycleBuffers();
                }
            }
        } catch (Throwable t1) {
            logger.log(Level.WARNING, " Got exception trying to recover the buffers and returning them to pool", t1);
        }
    }

    public void internalClose() {
        try {
            final FDTSelectionKey fdtSelectionKey = fdtSelectionKeyRef.getAndSet(null);
            if (fdtSelectionKey != null) {
                fdtSelectionKey.cancel();
                FDTWriterKeyAttachement attach = (FDTWriterKeyAttachement) fdtSelectionKey.attachment();

                if (attach != null) {
                    attach.recycleBuffers();
                }

                SocketChannel sc = fdtSelectionKey.channel();
                try {
                    sc.close();
                } catch (Throwable t) {
                }
            }

            if (fdtSelectionKey != null) {
                master.workerDown(fdtSelectionKey, downCause());
            } else {
                master.workerDown(null, downCause());
            }

            recycleBuffers();
        } catch (Throwable t1) {
            System.err.println("\n\n\n\n\\n ========================= \n\n\n");
            t1.printStackTrace();
            System.err.println("\n\n\n\n\\n ========================= \n\n\n");
        }
    }

    public void run() {

        try {
            for (; ; ) {
                fdtSelectionKeyRef.set(null);
                FDTSelectionKey iSel = null;
                while (iSel == null) {
                    fdtSelectionKeyRef.getAndSet(readyChannelsQueue.poll(2, TimeUnit.SECONDS));
                    iSel = fdtSelectionKeyRef.get();
                    if (isClosed()) {
                        break;
                    }
                }

                final FDTSelectionKey fdtSelectionKey = iSel;

                if (isClosed())
                    break;

                if (logger.isLoggable(Level.FINEST)) {
                    logger.log(Level.FINEST, " writeDate for SK: " + Utils.toStringSelectionKey(fdtSelectionKey) + " SQSize : " + readyChannelsQueue.size() + " SelQueue: " + readyChannelsQueue);
                }

                if (writeData() < 0 || master.isClosed()) {
                    return;
                }
            }
        } catch (Throwable t) {
            final FDTSelectionKey fdtSelectionKey = fdtSelectionKeyRef.get();
            master.workerDown(fdtSelectionKey, t);
            close("SocketWriterTask got exception ", t);
        } finally {
            final FDTSelectionKey fdtSelectionKey = fdtSelectionKeyRef.getAndSet(null);

            try {
                if (fdtSelectionKey != null) {
                    final FDTKeyAttachement attach = fdtSelectionKey.attachment();
                    if (attach != null) {
                        attach.recycleBuffers();
                    }
                }
            } catch (Throwable t1) {
                logger.log(Level.WARNING, " Got exception trying to return buffers to the pool", t1);
            }
            // *ALWAYS* return the buffer to the pool(s) whatever happens
            master.workerDown(fdtSelectionKey, null);

            close(null, null);
        }
    }

}
