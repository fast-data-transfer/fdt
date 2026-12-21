package lia.util.net.common;

import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.software.os.OperatingSystem;

public class SystemLoadMonitor implements Runnable {

    private static final long MONITOR_INTERVAL_MS = 1000;
    private static final long THROTTLE_INTERVAL = Math.max(1L, Long.getLong("sleepEvery", 999999L));
    private static final double CORE_THRESHOLD = Double.parseDouble(System.getProperty("cputh", "0.999"));
    private static final double LOAD_THRESHOLD = Double.parseDouble(System.getProperty("scputh", "0.5"));
    private static final long SWITCH_THRESHOLD = Long.getLong("ctxth", 100000L);
    private static final double CPU_SCALE = Double.parseDouble(System.getProperty("cpuscl", "1000.0"));
    private static final double SWITCH_SCALE = Double.parseDouble(System.getProperty("ctxscl", "0.0001"));

    private volatile double cpuLoad = 0.0;
    private volatile double[] perCoreLoads = new double[0];
    private volatile double[] systemLoadAverage = new double[3]; // 1, 5, 15-minute averages
    private volatile long contextSwitches = 0;
    private volatile long throttleNanos;

    private final SystemInfo systemInfo;
    private final CentralProcessor processor;
    private final OperatingSystem os;
    private Thread monitorThread;

    private long[] prevTicks;
    private long[][] prevProcTicks;
    private long prevContextSwitches = 0;

    private static final SystemLoadMonitor instance = new SystemLoadMonitor();

    private SystemLoadMonitor() {
        systemInfo = new SystemInfo();
        processor = systemInfo.getHardware().getProcessor();
        os = systemInfo.getOperatingSystem();
        prevTicks = processor.getSystemCpuLoadTicks();
        prevProcTicks = processor.getProcessorCpuLoadTicks();
        prevContextSwitches = getRawContextSwitches();
        startMonitoring();
    }

    public static SystemLoadMonitor getInstance() {
        return instance;
    }

    public static long throttleIntervalNanos() {
        return THROTTLE_INTERVAL;
    }

    public static void sleepIfBusy() throws InterruptedException {
        long delay = instance.throttleNanos;
        if (delay > 1) {
            java.util.concurrent.locks.LockSupport.parkNanos(delay);
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
    }

    private void startMonitoring() {
        monitorThread = new Thread(this, "SystemLoadMonitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    @Override
    public void run() {
        while (true) {
            cpuLoad = calculateCpuLoad();
            perCoreLoads = calculatePerCoreCpuLoad();
            systemLoadAverage = getSystemLoadAverage();
            contextSwitches = calculateContextSwitches();
            double maxLoad = 0;
            for (double load : perCoreLoads) {
                maxLoad = Math.max(maxLoad, load);
            }
            double perCpuLoad = systemLoadAverage[0] / Runtime.getRuntime().availableProcessors();
            double delay = (Math.max(0, maxLoad - CORE_THRESHOLD) + Math.max(0, perCpuLoad - LOAD_THRESHOLD))
                    * CPU_SCALE + Math.max(0, contextSwitches - SWITCH_THRESHOLD) * SWITCH_SCALE;
            throttleNanos = (long) Math.min(9999, delay);

            try {
                Thread.sleep(MONITOR_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private double calculateCpuLoad() {
        double load = processor.getSystemCpuLoadBetweenTicks(prevTicks);
        prevTicks = processor.getSystemCpuLoadTicks();
        return load; // Value between 0.0 and 1.0
    }

    private double[] calculatePerCoreCpuLoad() {
        double[] loads = processor.getProcessorCpuLoadBetweenTicks(prevProcTicks);
        prevProcTicks = processor.getProcessorCpuLoadTicks();
        return loads; // Per-core loads
    }

    public double[] getSystemLoadAverage() {
        double[] loadAverages = processor.getSystemLoadAverage(1);
        if (loadAverages[0] < 0) {
            // Load averages not available
            java.util.Arrays.fill(loadAverages, 0.0);
        }
        return loadAverages;
    }

    private long getRawContextSwitches() {
        // Use CentralProcessor's method to get context switches
        long contextSwitches = processor.getContextSwitches();
        return contextSwitches;
    }

    private long calculateContextSwitches() {
        long currentContextSwitches = getRawContextSwitches();
        long delta = currentContextSwitches - prevContextSwitches;
        prevContextSwitches = currentContextSwitches;
        return delta; // Context switches since last check
    }

    public double getCpuLoad() {
        return cpuLoad;
    }

    public double[] getPerCoreLoads() {
        return perCoreLoads;
    }

    public double[] getSystemLoadAverages() {
        return systemLoadAverage;
    }

    public long getContextSwitches() {
        return contextSwitches;
    }
}
