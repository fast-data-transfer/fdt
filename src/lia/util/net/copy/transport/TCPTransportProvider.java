/*
 * $Id$
 */
package lia.util.net.copy.transport;

import lia.util.net.common.AbstractFDTIOEntity;
import lia.util.net.common.Config;
import lia.util.net.common.Utils;
import lia.util.net.copy.FDTSession;
import lia.util.net.copy.monitoring.NetSessionMonitoringTask;
import lia.util.net.copy.transport.internal.FDTSelectionKey;
import lia.util.net.copy.transport.internal.SelectionHandler;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The base class for all read/write over the wire, and also has the "SpeedLimiter" incorporated, or not :)
 *
 * @author ramiro
 */
public abstract class TCPTransportProvider extends AbstractFDTIOEntity implements SelectionHandler, SpeedLimiter {

    private static final Logger logger = Logger.getLogger(TCPTransportProvider.class.getName());
    private static final Config config = Config.getInstance();
    protected final Lock speedLimitLock = new ReentrantLock(true);

    protected final Condition isAvailable = speedLimitLock.newCondition();
    // GuardedBy - this.closeLock
    protected final HashMap<SocketChannel, FDTSelectionKey> channels = new HashMap<SocketChannel, FDTSelectionKey>();
    protected final FDTSession fdtSession;
    protected final ExecutorService executor;
    protected final ArrayList<SocketTask> socketTasks = new ArrayList<SocketTask>();
    private final List<NetTestTask> netTestTasks = new CopyOnWriteArrayList<>();
    // Created only for blocking, multi-stream Mac loopback nettest senders.
    private ReentrantLock netTestLoopbackWriteGate;
    protected final BlockingQueue<FDTSelectionKey> selectionQueue;
    public NetSessionMonitoringTask monitoringTask;
    protected long availableBytes;
    private final String nativeMode;
    private final RdmaNetTest rdma;
    protected InetAddress endPointAddress;
    protected int port;
    protected int numberOfStreams;
    ScheduledFuture<?> monitoringTaskFuture;

    ScheduledFuture<?> limiterTask;

    public TCPTransportProvider(FDTSession fdtSession) throws Exception {
        this(fdtSession, new LinkedBlockingQueue<FDTSelectionKey>());
    }

    public TCPTransportProvider(FDTSession fdtSession, BlockingQueue<FDTSelectionKey> selectionQueue) throws Exception {
        this.fdtSession = fdtSession;
        this.selectionQueue = selectionQueue;
        nativeMode = fdtSession.nativeTransportMode();
        if ("uring".equals(nativeMode)) {
            if (!isNetTest() || config.isBlocking()) {
                throw new IOException("-transport uring currently requires -nettest and -nbio on both endpoints");
            }
            UringSend.validate();
        } else if ("rdma".equals(nativeMode)) {
            if (!isNetTest() || getRateLimit() > 0) {
                throw new IOException("-transport rdma currently requires an unlimited -nettest session");
            }
            if (fdtSession.payloadStreamCount() != 1) {
                throw new IOException("-transport rdma currently requires -P 1");
            }
        } else if (!"tcp".equals(nativeMode)) {
            throw new IOException("Unsupported native data transport " + nativeMode);
        }
        rdma = "rdma".equals(nativeMode) ? new RdmaNetTest(fdtSession) : null;
        executor = Utils.getStandardExecService(" TCPTransportProvider task executor for FDTSession ( " + fdtSession.sessionID() + " )", 0, 4096, Thread.MAX_PRIORITY - 2);
    }

    public TCPTransportProvider(FDTSession fdtSession, InetAddress endPointAddress, int port, int numberOfStreams) throws Exception {
        this(fdtSession, endPointAddress, port, numberOfStreams, new LinkedBlockingQueue<FDTSelectionKey>());
    }

    public TCPTransportProvider(FDTSession fdtSession, InetAddress endPointAddress, int port, int numberOfStreams, BlockingQueue<FDTSelectionKey> selectionQueue) throws Exception {
        this(fdtSession, selectionQueue);
        this.endPointAddress = endPointAddress;
        this.port = port;
        this.numberOfStreams = numberOfStreams;
    }

    private static List<SocketChannel> tryToConnect(InetSocketAddress addr, int numberOfStreams, ByteBuffer connectCookie) throws Exception {

        if (addr == null) {
            throw new NullPointerException("Address cannot be null");
        }
        if (numberOfStreams <= 0) {
            throw new IllegalArgumentException("Number of streams must be > 0 ( " + numberOfStreams + ")");
        }
        ArrayList<SocketChannel> tmpChannels = new ArrayList<SocketChannel>();

        // use a temporary selector to wait for sockets to finish their connect()
        Selector tmpSelector = null;
        ArrayList<SocketChannel> connectedChannels = new ArrayList<SocketChannel>();

        try {
            int explicitSend = config.getTcpSendBuffer();
            int explicitReceive = config.getTcpReceiveBuffer();
            int windowSize = explicitSend > 0 ? explicitSend : config.getSockBufSize();
            String dataBind = config.getDataBindAddress();
            InetSocketAddress localAddress = dataBind == null ? null : new InetSocketAddress(InetAddress.getByName(dataBind), 0);
            boolean noDelay = config.isNagleEnabled();
            int usedWindowSize = -1;

            tmpSelector = Selector.open();

            final int bSockConn = Config.getBulkSockConnect();
            final long bSockConnWait = Config.getBulkSockConnectWait();

            logger.log(Level.FINER, " bSockConn: " + bSockConn + " bSockConnWait: " + bSockConnWait);
            int cCounter = 0;
            for (int i = 0; i < numberOfStreams; i++) {

                if (bSockConn > 0 && cCounter >= bSockConn) {
                    try {
                        final long sTime = Math.max(0, bSockConnWait);
                        logger.log(Level.INFO, " connected " + i + " sockets. sleeping " + sTime + " ms");
                        Thread.sleep(sTime);
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, " Exception trying to wait for bulk connections", t);
                    }
                    cCounter = 0;
                }

                cCounter++;
                final SocketChannel sc = SocketChannel.open();
                tmpChannels.add(sc);

                sc.configureBlocking(config.isBlocking());
                final Socket s = sc.socket();
                if (windowSize > 0) {
                    s.setSendBufferSize(windowSize);
                }
                if (explicitReceive > 0) {
                    s.setReceiveBufferSize(explicitReceive);
                }
                if (localAddress != null) {
                    sc.bind(localAddress);
                }
                boolean connected = sc.connect(addr);
                final String sdpConfFlag = System.getProperty("com.sun.sdp.conf");
                final boolean bSDP = (sdpConfFlag != null && !sdpConfFlag.isEmpty());

                if (!bSDP) {
                    try {
                        s.setKeepAlive(true);
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, "[ FDTServer ] [ AcceptableTask ] Cannot set KEEP_ALIVE for " + sc + ". Will ignore the error. Contact your sys admin.", t);
                    }

                    try {
                        //IPTOS_LOWCOST (0x02) IPTOS_RELIABILITY (0x04) IPTOS_THROUGHPUT (0x08) IPTOS_LOWDELAY (0x10)
                        s.setTrafficClass(0x04 | 0x08 | 0x010);
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, "[ FDTServer ] [ AcceptableTask ] Cannot set traffic class for " + sc + "[ IPTOS_RELIABILITY (0x04) | IPTOS_THROUGHPUT (0x08) | IPTOS_LOWDELAY (0x10) ] Will ignore the error. Contact your sys admin.", t);
                    }
                }

                if (!sc.isBlocking()) {
                    sc.register(tmpSelector, connected ? SelectionKey.OP_WRITE : SelectionKey.OP_CONNECT,
                            connectCookie.duplicate());
                } else {
                    sc.finishConnect();

                    usedWindowSize = sc.socket().getSendBufferSize();

                    while (connectCookie.hasRemaining()) {
                        sc.write(connectCookie);
                    }
                    connectedChannels.add(sc);
                    connectCookie.rewind();
                }
            }

            int i = 0;

            // CONNECT
            while (tmpChannels.size() != connectedChannels.size()) {
                int n = tmpSelector.select();

                if (n == 0) {
                    continue;
                }
                Set<SelectionKey> selectedKeys = tmpSelector.selectedKeys();

                for (Iterator<SelectionKey> it = selectedKeys.iterator(); it.hasNext(); ) {
                    SelectionKey ssk = it.next();
                    it.remove();
                    SocketChannel sc = (SocketChannel) ssk.channel();
                    if (ssk.isConnectable()) {
                        if (sc.finishConnect()) {
                            ssk.interestOps(SelectionKey.OP_WRITE);
                        }
                    } else {
                        try {
                            if (noDelay) {
                                sc.socket().setTcpNoDelay(true);
                            }
                        } catch (Throwable t) {
                            logger.log(Level.WARNING, " Cannot enable/disable Nagle's alg", t);
                        }

                        try {
                            sc.socket().setKeepAlive(true);
                        } catch (Throwable t) {
                            logger.log(Level.WARNING, " Cannot set KEEP_ALIVE", t);
                        }

                        usedWindowSize = sc.socket().getSendBufferSize();

                        ByteBuffer cookie = (ByteBuffer) ssk.attachment();
                        sc.write(cookie);
                        if (cookie.hasRemaining()) {
                            continue;
                        }
                        ssk.cancel();
                        i++;
                        if (logger.isLoggable(Level.FINE)) {
                            logger.log(Level.FINE, "Connection ( " + i + " ) established [ " + sc.socket().getLocalAddress() + ":" + sc.socket().getLocalPort() + " -> " + sc.socket().getInetAddress() + ":" + sc.socket().getPort() + " ]");
                        }

                        connectedChannels.add(sc);
                    }
                }
            }

            logger.log(Level.INFO, "Requested window size " + windowSize + ". Using window size: " + usedWindowSize);
            if (explicitSend > 0 || explicitReceive > 0 || localAddress != null) {
                Socket socket = connectedChannels.get(0).socket();
                logger.info("TCP data socket " + socket.getLocalSocketAddress() + " -> "
                        + socket.getRemoteSocketAddress() + ", sendBuffer=" + socket.getSendBufferSize()
                        + ", receiveBuffer=" + socket.getReceiveBufferSize());
            }
        } catch (Throwable t) {
            logger.log(Level.WARNING, "Unable to connect to " + addr.toString(), t);
            for (SocketChannel sc : tmpChannels) {
                try {
                    sc.close();
                } catch (Throwable t1) {
                    // ignore
                }
            }

            throw new Exception(t);
        } finally {
            if (tmpSelector != null) {
                try {
                    tmpSelector.close();
                } catch (Throwable ingnore) { // ignore
                }
            }
        }

        return tmpChannels;
    }

    public final boolean useFixedBlockSize() {
        return fdtSession.useFixedBlockSize();
    }

    public final boolean localLoop() {
        return fdtSession.localLoop();
    }

    public final boolean isNetTest() {
        return fdtSession.isNetTest();
    }

    final boolean usesUring() {
        return "uring".equals(nativeMode);
    }

    public final boolean usesRdma() {
        return rdma != null;
    }

    public final int listenForRdma(InetAddress address) throws IOException {
        String bind = config.getDataBindAddress();
        return rdma.listen(bind == null ? address.getHostAddress()
                : InetAddress.getByName(bind).getHostAddress(), this);
    }

    public final void connectRdma(InetAddress address, int dataPort) throws IOException {
        if (dataPort < 1 || dataPort > 65535) throw new IOException("Invalid RDMA data port");
        rdma.connect(address.getHostAddress(), dataPort, this);
    }

    @Override
    public final long getTotalBytes() {
        if (!isNetTest()) return super.getTotalBytes();
        if (rdma != null) return rdma.bytes();
        long bytes = 0;
        for (NetTestTask task : netTestTasks) {
            bytes += task.bytes();
        }
        return bytes;
    }

    @Override
    public final long getUtilBytes() {
        return isNetTest() ? getTotalBytes() : super.getUtilBytes();
    }

    final WritableByteChannel netTestSocketWriter(SocketChannel channel) throws IOException {
        if (!isNetTest() || Boolean.getBoolean("fdt.nettestConcurrentWrites")) return channel;
        java.net.SocketAddress remote = channel.getRemoteAddress();
        if (!(remote instanceof InetSocketAddress) || !NetTestWriteGate.applies(
                System.getProperty("os.name"), channel.isBlocking(), fdtSession.payloadStreamCount(),
                ((InetSocketAddress) remote).getAddress())) return channel;
        synchronized (closeLock) {
            if (netTestLoopbackWriteGate == null) {
                // Fair handoff keeps every TCP stream active. On Mac loopback, concurrent
                // blocking sends contend inside the kernel and can cost more CPU per byte
                // than taking turns. Keep rate-limit waits outside this socket-write gate.
                netTestLoopbackWriteGate = new ReentrantLock(true);
                logger.info("Taking turns for blocking Mac loopback nettest writes across "
                        + fdtSession.payloadStreamCount() + " TCP streams");
            }
            return new NetTestWriteGate(channel, netTestLoopbackWriteGate);
        }
    }

    protected final void addNetTestWorker(SocketChannel channel, boolean sending) throws Exception {
        if (isClosed() || fdtSession.isClosed()) {
            channel.close();
            return;
        }
        try {
            fdtSession.payloadPool().prepare(channels.size());
        } catch (RuntimeException failure) {
            channels.remove(channel);
            Utils.closeIgnoringExceptions(channel);
            fdtSession.close("Unable to allocate benchmark buffers", failure);
            throw failure;
        }
        NetTestTask task = new NetTestTask(this, channel, sending);
        netTestTasks.add(task);
        executor.execute(task);
    }

    final NetTestKernelReceiver openKernelReceiver(SocketChannel channel) throws IOException {
        synchronized (closeLock) {
            if (isClosed() || fdtSession.isClosed()) throw new java.nio.channels.ClosedChannelException();
            return new NetTestKernelReceiver(channel);
        }
    }

    /** Stop data I/O and publish the final benchmark counts before session reporting. */
    public final void stopNetTestStreams() {
        if (rdma != null) {
            try {
                if (!rdma.await()) logger.warning("Timed out draining RDMA benchmark byte counters");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        List<NetTestTask> tasks;
        synchronized (closeLock) {
            for (SocketChannel channel : channels.keySet()) {
                Utils.closeIgnoringExceptions(channel);
            }
            tasks = new ArrayList<>(netTestTasks);
        }
        speedLimitLock.lock();
        try {
            isAvailable.signalAll();
        } finally {
            speedLimitLock.unlock();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (NetTestTask task : tasks) {
            try {
                if (!task.await(deadline - System.nanoTime())) {
                    logger.warning("Timed out draining benchmark byte counters");
                    break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public long getSize() {
        return -1;
    }

    public long getNotifyDelay() {
        return fdtSession.getRateLimitDelay();
    }

    public void notifyAvailableBytes(long available) {
    }

    public final long getRateLimit() {
        return fdtSession.getRateLimit();
    }

    public int getNumberOfStreams() {
        if (rdma != null) return 1;
        synchronized (this.closeLock) {
            return channels.size();
        }
    }

    public InetAddress getRemoteEndPointAddress() {
        return null;
    }

    public FDTSession getSession() {
        return fdtSession;
    }

    private final void clearSelectionQueue() {
        try {
            FDTSelectionKey fsk = selectionQueue.poll();
            while (fsk != null) {
                FDTKeyAttachement attachment = fsk.attachment();
                if (attachment != null) {
                    attachment.recycleBuffers();
                }
                fsk = selectionQueue.poll();
            }
        } catch (Throwable t) {
            logger.log(Level.WARNING, "Got exception", t);
        }
    }

    protected void internalClose() {

        if (limiterTask != null) {
            limiterTask.cancel(true);
        }

        if (monitoringTaskFuture != null) {
            monitoringTaskFuture.cancel(false);
        }

        if (monitoringTask != null) {
            ScheduledThreadPoolExecutor monitoringService = Utils.getMonitoringExecService();
            monitoringService.remove(monitoringTask);
            monitoringService.purge();
        }

        // be nice ... will be more aggressive a little bit later
        if (executor != null) {
            executor.shutdown();
        }

        if (fdtSession != null) {
            fdtSession.close(downMessage(), downCause());
        }

        for (Map.Entry<SocketChannel, FDTSelectionKey> entry : channels.entrySet()) {
            final SocketChannel sc = entry.getKey();
            final FDTSelectionKey fdtSelKey = entry.getValue();
            if (fdtSelKey == null) {
                Utils.closeIgnoringExceptions(sc);
                continue;
            }

            try {
                final FDTKeyAttachement attach = fdtSelKey.attachment();
                if (attach != null) {
                    attach.recycleBuffers();
                }
            } catch (Throwable t) {
                // ignore closing exceptions ...
            }

            try {
                sc.close();
            } catch (Throwable t) {
                // ignore closing exceptions ...
            }

            try {
                fdtSelKey.cancel();
            } catch (Throwable t) {
                // ignore closing exceptions ...
            }

        }
        channels.clear();

        synchronized (socketTasks) {
            for (SocketTask st : socketTasks) {
                try {
                    st.close(downMessage(), downCause());
                } catch (Throwable ignore) {
                }
            }

            socketTasks.clear();
        }

        clearSelectionQueue();
    }

    protected boolean addSocketTask(SocketTask socketTask) {
        synchronized (socketTasks) {
            if (isClosed()) {
                socketTask.close(downMessage(), downCause());
                return false;
            }
            return socketTasks.add(socketTask);
        }
    }

    public void startTransport(boolean sendCookie) throws Exception {
        if (endPointAddress != null) {
            InetSocketAddress addr = new InetSocketAddress(endPointAddress, port);

            ByteBuffer connectCookie = ByteBuffer.allocateDirect(17);
            connectCookie.put((byte) 1).putLong(fdtSession.sessionID().getMostSignificantBits()).putLong(fdtSession.sessionID().getLeastSignificantBits());
            connectCookie.flip();
            List<SocketChannel> connected = tryToConnect(addr, numberOfStreams, connectCookie);
            try {
                addChannels(connected, true);
            } catch (Exception failure) {
                connected.forEach(Utils::closeIgnoringExceptions);
                throw failure;
            }
        }

    }

    public void addChannels(List<SocketChannel> channels, boolean sentCookie) throws Exception {
        if (isClosed()) {
            throw new FDTProcolException("The transport provider is down");
        }
        synchronized (this.closeLock) {
            for (final SocketChannel sc : channels) {
                addWorkerStream(sc, sentCookie);
            }
        }
    }

    public void handleSelection(FDTSelectionKey fdtSelectionKey) {
        if (logger.isLoggable(Level.FINEST)) {
            logger.log(Level.FINEST, " [ TCPTransportProvider ]  [ SELECTION ] [ NBIO ] handle selection for " + Utils.toStringSelectionKey(fdtSelectionKey));
        }
        selectionQueue.add(fdtSelectionKey);
    }

    public void canceled(FDTSelectionKey fdtSelectionKey) {

        if (logger.isLoggable(Level.FINER)) {
            logger.log(Level.FINER, "  [ SELECTION ] [ NBIO ] Canceled event for " + fdtSelectionKey);
        }

        SocketChannel sc = fdtSelectionKey.channel();
        try {
            sc.close();
        } catch (Throwable ignore) {
            if (logger.isLoggable(Level.FINE)) {
                logger.log(Level.FINE, " Got exception closing socket " + sc, ignore);
            }
        }

        FDTKeyAttachement attachement = fdtSelectionKey.attachment();
        if (attachement != null) {
            attachement.recycleBuffers();
        } else {
            logger.log(Level.WARNING, " Null attachement for fdtSelectionKey: " + fdtSelectionKey + " sc: " + sc);
        }
    }

    public void addWorkerStream(SocketChannel channel, boolean sentCookie) throws Exception {
        final ScheduledExecutorService monitoringService = Utils.getMonitoringExecService();
        synchronized (closeLock) {
            if (rdma != null) {
                channel.close();
                throw new IOException("TCP data channel is invalid for an RDMA session");
            }
            if (isClosed()) {
                channel.close();
                throw new IOException("Data transport is closed");
            }
            if (config.getTcpSendBuffer() > 0) {
                channel.socket().setSendBufferSize(config.getTcpSendBuffer());
            }
            if (monitoringTaskFuture == null && !closed) {
                this.monitoringTask = new NetSessionMonitoringTask(this);
                monitoringTaskFuture = monitoringService.scheduleWithFixedDelay(monitoringTask, 1, 1, TimeUnit.SECONDS);
            }

            if (logger.isLoggable(Level.FINER)) {
                logger.log(Level.FINER, " TCPTransportProvider add working stream for channel: " + channel);
            }

            this.channels.put(channel, null);
        }
    }
}
