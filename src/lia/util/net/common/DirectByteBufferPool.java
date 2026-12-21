/*
 * $Id$
 */
package lia.util.net.common;

import lia.util.net.copy.monitoring.jmx.DBPoolJMX;

import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The main pool of direct NIO buffers in FDT
 *
 * @author ramiro
 */
public class DirectByteBufferPool extends AbstractBPool {

    /**
     * Logger used by this class
     */
    private static final transient Logger logger = Logger.getLogger(DirectByteBufferPool.class.getName());
    ;
    //the list of ByteBuffer-s
    private static DirectByteBufferPool _theInstance;
    private static final ConcurrentHashMap<Integer, DirectByteBufferPool> pools = new ConcurrentHashMap<>();
    private static final AtomicLong allocatedBytes = new AtomicLong();
    private static final long memoryBudget = Long.getLong("fdt.payloadMemoryBytes", 0L);
    //used for double checked locking
    private static volatile boolean initialized = false;

    private DirectByteBufferPool(int bufferSize, int maxPollIter, boolean trackAllocations) {
        super(bufferSize, maxPollIter, trackAllocations, false, 0);
    }

    public static DirectByteBufferPool forSize(int bufferSize) {
        if (bufferSize <= 0 || bufferSize > Integer.MAX_VALUE - 4096) {
            throw new IllegalArgumentException("Invalid payload buffer size " + bufferSize);
        }
        if (memoryBudget > 0 && memoryBudget < bufferSize + 4096L) {
            throw new IllegalArgumentException("Payload memory budget cannot fit a " + bufferSize + "-byte buffer");
        }
        return pools.computeIfAbsent(bufferSize,
                size -> new DirectByteBufferPool(size, Config.getMaxTakePollIter(), Boolean.getBoolean("fdt.trackBuffers")));
    }

    @Override
    protected boolean reserveAllocation() {
        if (memoryBudget <= 0) return true;
        long bytes = bufferSize + 4096L;
        long current;
        do {
            current = allocatedBytes.get();
            if (current > memoryBudget - bytes) return false;
        } while (!allocatedBytes.compareAndSet(current, current + bytes));
        return true;
    }

    @Override
    protected void releaseAllocation() {
        if (memoryBudget > 0) allocatedBytes.addAndGet(-(bufferSize + 4096L));
    }

    public static void recycle(ByteBuffer buffer) {
        forSize(buffer.capacity()).put(buffer);
    }

    public synchronized void prepare(int buffers) {
        if (!preallocate(buffers)) {
            throw new IllegalStateException("Cannot allocate " + buffers + " payload buffers of " + bufferSize + " bytes");
        }
    }

    public static final DirectByteBufferPool getInstance() {
        //double checked locking
        if (!initialized) {
            synchronized (DirectByteBufferPool.class) {
                while (!initialized) {
                    try {
                        DirectByteBufferPool.class.wait();
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, " Got exception waiting for initialization ", t);
                    }
                }
            }
        }

        return _theInstance;
    }

    public static final boolean initInstance(final int buffSize, final int maxTakePollIter) {

        synchronized (DirectByteBufferPool.class) {
            if (!initialized) {
                _theInstance = forSize(buffSize);

                initialized = true;

                DirectByteBufferPool.class.notifyAll();
                try { // Register MBean in Platform MBeanServer
                    ManagementFactory.getPlatformMBeanServer().
                            // TODO Replace DBPoolJMX Constructor parameters with valid values
                                    registerMBean(new DBPoolJMX(_theInstance),
                                    new ObjectName("lia.util.net.copy.monitoring.jmx:type=DBPoolJMX"));
                } catch (Throwable ex) {
                    logger.log(Level.WARNING, " Unable to init JMX monitoring for DirectByteBufferPool!", ex);
                }

                return true;
            }
        }

        return false;
    }

}
