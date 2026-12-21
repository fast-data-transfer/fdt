/*
 * $Id$
 */
package lia.util.net.copy;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.UUID;

/**
 * Wrapper class for a simple block ( can be an offset in whatever stream ... not only a file )
 *
 * @author ramiro
 */
public class FileBlock {

    //used for signaling between Producers/Consumers
    //public static final FileBlock EOF_FB = new FileBlock(UUID.randomUUID(), UUID.randomUUID(), -1, ByteBuffer.allocate(0));

    public final UUID fdtSessionID;
    public final UUID fileSessionID;
    public final long fileOffset;
    public final ByteBuffer buff;
    public final FileChannel source;
    public final int length;

    private FileBlock(UUID fdtSessionID, UUID fileSessionID, long fileOffset, ByteBuffer buff, FileChannel source, int length) {
        if (fdtSessionID == null) {
            throw new NullPointerException(" [ FDT Bug ? ] fdtSessionID cannot be null; fileSessionID: " + fileSessionID);
        }

        if (fileSessionID == null) {
            throw new NullPointerException(" [ FDT Bug ? ] fileSessionID cannot be null; fdtSessionID: " + fdtSessionID);
        }

        if (buff == null && source == null) {
            throw new NullPointerException(" [ FDT Bug ? ] buff cannot be null; fdtSessionID: " + fdtSessionID + " fileSessionID: " + fileSessionID);
        }

        this.fdtSessionID = fdtSessionID;
        this.fileSessionID = fileSessionID;
        this.fileOffset = fileOffset;
        this.buff = buff;
        this.source = source;
        this.length = length;
    }

    //TODO - Make a simple cache of FileBlock-s objects ... I don't think FDT will gain anything from this "feature"
    // so I will not implement it, yet
    public static FileBlock getInstance(UUID fdtSessionID, UUID fileSessionID, long fileOffset, ByteBuffer buff) {
        return new FileBlock(fdtSessionID, fileSessionID, fileOffset, buff, null, buff.remaining());
    }

    public static FileBlock fileRange(UUID session, UUID file, long offset, FileChannel source, int length) {
        return new FileBlock(session, file, offset, null, source, length);
    }

    public String toString() {
        return "FileBlock for [ " + fileSessionID + " ] offset: " + fileOffset + " payload: " + buff;
    }
}
