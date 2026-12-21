/*
 * $Id$
 */
package lia.util.net.copy.transport;

import lia.util.net.common.Config;
import lia.util.net.common.Utils;
import lia.util.net.copy.FDTReaderSession;
import lia.util.net.copy.FileBlock;
import lia.util.net.copy.FileSession;
import lia.util.net.copy.transport.internal.FDTSelectionKey;
import lia.util.net.copy.transport.internal.SelectionManager;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;


/**
 * The BIG "limiter" is here :)
 *
 * @author ramiro
 */
public class TCPSessionWriter extends TCPTransportProvider {

    private static final Logger logger = Logger.getLogger("lia.util.net.copy.transport.TCPSessionWriter");
    private static final Config config = Config.getInstance();
    private int startedWorkers;
    private volatile long lastPublishedLimit;

    public TCPSessionWriter(FDTReaderSession fdtSession) throws Exception {
        super(fdtSession, new PriorityBlockingQueue<FDTSelectionKey>(10, new FDTWriterKeyAttachementComparator()));
        if (!usesRdma()) limiterTask = SpeedLimitManager.getInstance().addLimiter(this);
    }

    public TCPSessionWriter(FDTReaderSession fdtSession,
                            InetAddress endPointAddress, int port,
                            int numberOfStreams) throws Exception {
        super(fdtSession, endPointAddress, port, numberOfStreams, new PriorityBlockingQueue<FDTSelectionKey>(10, new FDTWriterKeyAttachementComparator()));
        if (!usesRdma()) limiterTask = SpeedLimitManager.getInstance().addLimiter(this);
    }

    public void notifyAvailableBytes(final long available) {
        long limit = getRateLimit();
        if (limit <= 0 && lastPublishedLimit <= 0) return;
        speedLimitLock.lock();
        try {
            lastPublishedLimit = limit;
            availableBytes = limit > 0 ? available : 0;
            isAvailable.signalAll();
        } finally {
            speedLimitLock.unlock();
        }
    }

    public long awaitSend(final long bytesNo) throws InterruptedException {
        long avForWrite = 0;
        speedLimitLock.lock();
        try {
            while (avForWrite == 0 && !isClosed() && !fdtSession.isClosed()) {
                if (getRateLimit() <= 0) {
                    return bytesNo;
                }
                if (availableBytes > 0) {
                    final long remainingBytes = availableBytes - bytesNo;

                    if (remainingBytes >= 0) {
                        availableBytes = remainingBytes;
                        avForWrite = bytesNo;
                        break;
                    }

                    avForWrite = availableBytes;
                    availableBytes = 0;
                } else {
                    if (isAvailable.await(2, TimeUnit.SECONDS) && avForWrite > 0) {
                        break;
                    }
                }
            }
        } finally {
            speedLimitLock.unlock();
        }

        return avForWrite;
    }

    void fileRangeSent(FileBlock extent) {
        FileSession file = fdtSession.getFileSession(extent.fileSessionID);
        if (file == null) return;
        fdtSession.addAndGetTotalBytes(extent.length);
        fdtSession.addAndGetUtilBytes(extent.length);
        if (file.cProcessedBytes.addAndGet(extent.length) == file.sessionSize()) {
            fdtSession.finishFileSession(extent.fileSessionID, null);
        }
    }

    private int getMSS(SocketChannel sc) {

        int retMSS = Config.NETWORK_BUFF_LEN_SIZE;

        try {
            final InetAddress ia = sc.socket().getLocalAddress();
            NetworkInterface ni = NetworkInterface.getByInetAddress(ia);
            int mss = ni.getMTU() - 40;
            if (mss > 1000) {
                retMSS = mss;
            }
        } catch (Throwable t) {
            if (logger.isLoggable(Level.FINE)) {
                logger.log(Level.FINE, "Cannot determine MTU for socket channel: " + sc);
            }
        }

        return retMSS;
    }

    public void addWorkerStream(SocketChannel sc, boolean sentCookie) throws Exception {
        synchronized (this.closeLock) {
            super.addWorkerStream(sc, sentCookie);
            if (isNetTest()) {
                if (!sentCookie) {
                    throw new IOException("Benchmark worker connected without session cookie");
                }
                addNetTestWorker(sc, true);
                return;
            }
            FDTSelectionKey fsk = null;

            if (config.isBlocking()) {
                fsk = new FDTSelectionKey(fdtSession.sessionID(), sc, SelectionKey.OP_WRITE, this, null);
                fsk.attach(new FDTWriterKeyAttachement(fsk, fdtSession.useFixedBlockSize(), fdtSession.payloadPool()));
                executor.submit(new SocketWriterTask(selectionQueue, (FDTReaderSession) fdtSession, this));
                if (logger.isLoggable(Level.FINEST)) {
                    logger.log(Level.FINEST, " BIO Mode. Adding SocketChannel " + sc + " to the selection queue");
                }
                selectionQueue.add(fsk);
            } else {
                if (logger.isLoggable(Level.FINEST)) {
                    logger.log(Level.FINEST, " NBIO Mode. Adding SocketChannel " + sc + " to the SelectionManager! ");
                }
                fsk = SelectionManager.getInstance().register(fdtSession.sessionID(), sc, SelectionKey.OP_WRITE, this);
                fsk.attach(new FDTWriterKeyAttachement(fsk, fdtSession.useFixedBlockSize(), fdtSession.payloadPool()));
                if (!fsk.registerInterest()) {
                    logger.log(Level.WARNING, " \n\n Smth went terrible wrong ?? \n\n fsk.registerInterest() returned false \n\n");
                }
            }

            final int mss = getMSS(sc);
            if (logger.isLoggable(Level.FINER)) {
                logger.log(Level.FINER, " Setting MSS for: " + sc + " to: " + mss);
            }
            fsk.setMSS(mss);

            channels.put(sc, fsk);
            if (!config.isBlocking() && startedWorkers < Math.min(channels.size(), Utils.availableProcessors())) {
                SocketTask task = new SocketWriterTask(selectionQueue, (FDTReaderSession) fdtSession, this);
                if (addSocketTask(task)) {
                    executor.execute(task);
                    startedWorkers++;
                }
            }
        }
    }

    //
    //TODO - can we recover if downCause != null
    //     - implement a timeout retry ? ... for the moment it just finishes the entire session
    //     - this behaviour should be changed when dynamic creation of workers will be added

    /**
     * @param fdtSelectionKey
     */
    public void workerDown(FDTSelectionKey fdtSelectionKey, Throwable downCause) {
        //smth gone wrong ... or maybe the session finished already
        //I do not know if it should take other action ... for the moment the session will go down
        if (downCause != null) {
            logger.log(Level.WARNING, " [ TCPSessionReader ] for fdtSession [ " + fdtSession + " ] got an error on a worker", downCause);
        }

        close("Worker down", downCause);

        if (fdtSession != null) {
            try {
                ((FDTReaderSession) fdtSession).transportWorkerDown();
            } catch (Throwable ignore) {
                //really don't care
            }
        }
    }


}
