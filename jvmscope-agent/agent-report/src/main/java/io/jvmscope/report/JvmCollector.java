package io.jvmscope.report;

import io.jvmscope.proto.v1.*;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.TimeUnit;

final class JvmCollector {
    private long lastDeadlockCheck;
    private int deadlocked;
    private boolean checkedDeadlocks;

    JvmMetrics sample() {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        JvmMetrics.Builder result = JvmMetrics.newBuilder()
                .setTimestampMs(System.currentTimeMillis())
                .setUptimeMs(ManagementFactory.getRuntimeMXBean().getUptime())
                .setHeap(usage(memory.getHeapMemoryUsage()))
                .setNonHeap(usage(memory.getNonHeapMemoryUsage()))
                .setClasses(ClassLoadStat.newBuilder().setLoaded(classes.getLoadedClassCount())
                        .setTotalLoaded(classes.getTotalLoadedClassCount())
                        .setUnloaded(classes.getUnloadedClassCount()))
                .setThreads(threads())
                .setCpu(CpuStat.newBuilder().setAvailableProcessors(os.getAvailableProcessors())
                        .setLoadAverage(os.getSystemLoadAverage())
                        .setProcessLoad(optional(os, "OperatingSystemMXBean", "getProcessCpuLoad").doubleValue())
                        .setSystemLoad(optional(os, "OperatingSystemMXBean", "getSystemCpuLoad").doubleValue()))
                .setOpenFds(optional(os, "UnixOperatingSystemMXBean", "getOpenFileDescriptorCount").longValue())
                .setMaxFds(optional(os, "UnixOperatingSystemMXBean", "getMaxFileDescriptorCount").longValue());
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryPool.Builder info = MemoryPool.newBuilder().setName(pool.getName()).setType(pool.getType().name());
            java.lang.management.MemoryUsage current = pool.getUsage();
            java.lang.management.MemoryUsage peak = pool.getPeakUsage();
            if (current != null) info.setUsage(usage(current));
            if (peak != null) info.setPeak(usage(peak));
            result.addPools(info);
        }
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc.getCollectionCount() >= 0 && gc.getCollectionTime() >= 0) {
                result.addGcs(GcStat.newBuilder().setName(gc.getName())
                        .setCollectionCount(gc.getCollectionCount()).setCollectionTimeMs(gc.getCollectionTime()));
            }
        }
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            result.addBufferPools(BufferPool.newBuilder().setName(pool.getName()).setCount(pool.getCount())
                    .setUsed(pool.getMemoryUsed()).setCapacity(pool.getTotalCapacity()));
        }
        return result.build();
    }

    private static MemoryUsage usage(java.lang.management.MemoryUsage usage) {
        return MemoryUsage.newBuilder().setInit(usage.getInit()).setUsed(usage.getUsed())
                .setCommitted(usage.getCommitted()).setMax(usage.getMax()).build();
    }

    // Query the exported MXBean interface. The concrete implementation may be inaccessible on JDK 9+.
    private static Number optional(OperatingSystemMXBean os, String type, String method) {
        try {
            Class<?> api = Class.forName("com.sun.management." + type);
            if (api.isInstance(os)) return (Number) api.getMethod(method).invoke(os);
        } catch (ReflectiveOperationException | SecurityException ignored) {
            // Optional platform extension.
        }
        return -1;
    }

    private ThreadStat threads() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        int runnable = 0, blocked = 0, waiting = 0, timedWaiting = 0;
        for (ThreadInfo info : bean.getThreadInfo(bean.getAllThreadIds(), 0)) {
            if (info == null) continue;
            switch (info.getThreadState()) {
                case RUNNABLE: runnable++; break;
                case BLOCKED: blocked++; break;
                case WAITING: waiting++; break;
                case TIMED_WAITING: timedWaiting++; break;
                default: break;
            }
        }
        long now = System.nanoTime();
        if (!checkedDeadlocks || now - lastDeadlockCheck >= TimeUnit.MINUTES.toNanos(1)) {
            long[] ids = bean.isSynchronizerUsageSupported() ? bean.findDeadlockedThreads() : bean.findMonitorDeadlockedThreads();
            deadlocked = ids == null ? 0 : ids.length;
            checkedDeadlocks = true;
            lastDeadlockCheck = now;
        }
        return ThreadStat.newBuilder().setLive(bean.getThreadCount()).setDaemon(bean.getDaemonThreadCount())
                .setPeak(bean.getPeakThreadCount()).setTotalStarted(bean.getTotalStartedThreadCount())
                .setRunnable(runnable).setBlocked(blocked).setWaiting(waiting).setTimedWaiting(timedWaiting)
                .setDeadlocked(deadlocked).build();
    }
}
