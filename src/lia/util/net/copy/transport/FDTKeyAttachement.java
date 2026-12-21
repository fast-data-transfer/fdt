/*
 * $Id$
 */
package lia.util.net.copy.transport;

import lia.util.net.common.DirectByteBufferPool;
import lia.util.net.common.Config;
import lia.util.net.copy.transport.internal.FDTSelectionKey;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Abstract class implemented by both the reader and writer keys TODO - Use finer grained synchronization mechanism
 * instead of syncronized on the entire key
 *
 * @author ramiro
 */
public abstract class FDTKeyAttachement {

    private static final AtomicInteger SEQ = new AtomicInteger(0);

    private final DirectByteBufferPool payloadPool;

    /*
     * int - version 32 bits ( 4 bytes ) int - headerSize 32 bits ( 4 bytes ) int - buffer size 32 bits ( 4 bytes ) long
     * - timeStamp 64 bits ( 8 bytes ) long - seq 64 bits ( 8 bytes ) int - packet type 32 bits ( 4 bytes ) UUID - 2
     * long-s 128 bits ( 16 bytes ) long - offset in file 64 bits ( 8 bytes )
     */
    protected final int seq;
    private final ByteBuffer[] _array = new ByteBuffer[2];
    public FDTSelectionKey fdtSelectionKey;
    protected boolean useFixedSizeBlocks;
    private final ByteBuffer header;
    private ByteBuffer payload;

    public FDTKeyAttachement(FDTSelectionKey fdtSelectionKey, boolean useFixedSizeBlocks, DirectByteBufferPool payloadPool) {
        this.payloadPool = payloadPool;
        this.header = ByteBuffer.allocateDirect(Config.HEADER_SIZE);
        this.payload = null;
        this.seq = SEQ.getAndIncrement();
        this.fdtSelectionKey = fdtSelectionKey;
        this.useFixedSizeBlocks = useFixedSizeBlocks;
        setArray();
    }

    /**
     * This MUST stay synchronized
     *
     * @param payload
     */
    public synchronized void setPayload(ByteBuffer payload) {
        this.payload = payload;
        setArray();
    }

    /**
     * will always be called from synchronized block
     */
    private void setArray() {
        this._array[0] = this.header;
        this._array[1] = this.payload;
    }

    /**
     * This MUST stay synchronized
     */
    public synchronized void recycleBuffers() {
        if (this.payload != null) {
            payloadPool.put(this.payload);
            this.payload = null;
        }

        setArray();
    }

    public synchronized void recyclePaylod() {
        if (this.payload != null) {
            payloadPool.put(this.payload);
            this.payload = null;
        }
        setArray();
    }

    public synchronized boolean recycleAndSetBuffers() throws InterruptedException {

        recycleBuffers();

        ByteBuffer nextPayload = payloadPool.poll(2, TimeUnit.SECONDS);
        if (nextPayload == null) return false;
        header.clear();
        setPayload(nextPayload);

        return true;
    }

    public synchronized boolean hasBuffers() {
        return payload != null;
    }

    public synchronized boolean hasHeader() {
        return (header != null);
    }

    public synchronized boolean hasPayload() {
        return (payload != null);
    }

    public synchronized ByteBuffer[] asArray() {
        return _array;
    }

    public final boolean useFixedSizeBlocks() {
        return useFixedSizeBlocks;
    }

    public synchronized final ByteBuffer header() {
        return header;
    }

    public synchronized final ByteBuffer payload() {
        return payload;
    }

    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("SocketAttachement :- header: ").append(header).append(" :- payload: ").append(payload);
        return sb.toString();
    }

}
