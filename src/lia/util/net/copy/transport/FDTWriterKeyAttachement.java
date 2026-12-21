/*
 * $Id$
 */
package lia.util.net.copy.transport;

import lia.util.net.common.Config;
import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.copy.FileBlock;
import lia.util.net.copy.transport.internal.FDTSelectionKey;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;


/**
 * Specific FDT attachement for a channel performing write.
 *
 * @author ramiro
 */
class FDTWriterKeyAttachement extends FDTKeyAttachement implements Comparable<FDTWriterKeyAttachement> {

    private static AtomicLong SEQ = new AtomicLong(0L);
    final AtomicLong lastOperation = new AtomicLong(0L);
    volatile int payloadSize;
    FileBlock fileBlock;
    final FrameWriteState frameWriteState = new FrameWriteState();

    public FDTWriterKeyAttachement(FDTSelectionKey fdtSelectionKey, boolean useFixedSizeBlocks, DirectByteBufferPool pool) {
        super(fdtSelectionKey, useFixedSizeBlocks, pool);
    }

    public static final boolean fromFileBlock(FileBlock fileBlock, FDTWriterKeyAttachement wsa) throws InterruptedException {
        if (fileBlock == null) return false;

        wsa.recycleBuffers();

        ByteBuffer header = wsa.header();
        header.clear();

        long seq = SEQ.getAndIncrement();

        //the version
        //TODO - make it parameter
        header.putInt(2);

        //the packet type
        header.putInt(1);

        //Header Size
        header.putInt(Config.HEADER_SIZE);

        //payload size()
        header.putInt(fileBlock.length);

        //the tstamp - future use for MUX streams?
        header.putLong(0L);

        //packet SEQ - future use for MUX streams
        header.putLong(seq);


        //the UUID
        header.putLong(fileBlock.fileSessionID.getMostSignificantBits()).putLong(fileBlock.fileSessionID.getLeastSignificantBits());

        //the offset
        header.putLong(fileBlock.fileOffset);


        //make it ready :)
        header.flip();

        //if used fixed size ... than increase the limit to the buffer capacity
        if (wsa.useFixedSizeBlocks && fileBlock.buff != null) {
            int dataLength = fileBlock.buff.limit();
            fileBlock.buff.limit(fileBlock.buff.capacity());
            fileBlock.buff.position(dataLength);
            while (fileBlock.buff.remaining() >= Long.BYTES) {
                fileBlock.buff.putLong(0);
            }
            while (fileBlock.buff.hasRemaining()) {
                fileBlock.buff.put((byte) 0);
            }
            fileBlock.buff.position(0);
        }
        wsa.setPayload(fileBlock.buff);
        wsa.payloadSize = fileBlock.buff == null ? fileBlock.length : fileBlock.buff.limit();
        wsa.fileBlock = fileBlock;

        return true;
    }

    @Override
    public synchronized boolean hasBuffers() {
        return fileBlock != null || super.hasBuffers();
    }

    @Override
    public synchronized void recycleBuffers() {
        super.recycleBuffers();
        fileBlock = null;
        rangeSent = 0;
        rangeAllowance = 0;
        frameWriteState.reset();
    }

    int rangeSent;
    int rangeAllowance;

    public synchronized boolean isHeaderWritten() {
        return !header().hasRemaining();
    }

    public synchronized boolean isPayloadWritten() {
        return !(payload().position() < payloadSize);
    }

    public final void updateLastOperation() {
        this.lastOperation.set(System.nanoTime());
    }

    public int compareTo(FDTWriterKeyAttachement o) {

        if (this == o) return 0;

        final long diff = this.lastOperation.get() - o.lastOperation.get();

        if (diff < 0L) return -1;
        if (diff > 0L) return 1;

        //should return 0; check the seq anyway
        if (this.seq < o.seq) return -1;

        return 1;
    }

}
