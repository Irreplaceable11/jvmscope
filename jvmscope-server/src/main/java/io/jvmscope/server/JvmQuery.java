package io.jvmscope.server;

import io.jvmscope.proto.v1.GcStat;
import io.jvmscope.proto.v1.JvmMetrics;
import java.sql.Connection;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class JvmQuery {
    private static final Map<String,List<String>> GROUPS = Map.of(
            "heap", List.of("heapUsed","heapCommitted","heapMax"),
            "nonHeap", List.of("nonHeapUsed","nonHeapCommitted","nonHeapMax"),
            "threads", List.of("threads","threadsLive","threadsBlocked","threadsDeadlocked"),
            "classes", List.of("classesLoaded","classesTotalLoaded","classesUnloaded"),
            "cpu", List.of("processCpu","systemCpu","loadAverage","availableProcessors"),
            "gc", List.of("gcCountPerSec","gcTimeMsPerSec","gcs"),
            "fds", List.of("openFds","maxFds"),
            "pools", List.of("pools","bufferPools"),
            "runtime", List.of("uptimeMs"));

    static Set<String> fields(String metrics) {
        if (metrics == null || metrics.isBlank()) return Set.of();
        Set<String> fields = new LinkedHashSet<>();
        for (var token : metrics.split(",", -1)) {
            String name = token.trim();
            var group = GROUPS.get(name);
            if (group != null) fields.addAll(group);
            else if (GROUPS.values().stream().anyMatch(names -> names.contains(name))) fields.add(name);
            else throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown JVM metric");
        }
        return fields;
    }

    static List<Map<String,Object>> metrics(Connection c, String instance, long from, long to, int limit,
                                             long step, Set<String> fields) throws Exception {
        // Rank keys only. Wide ranges can contain thousands of protobuf payloads per displayed point.
        String query = step == 0 ? """
                SELECT start_time,payload FROM (
                  SELECT ts,start_time,seq,payload FROM jvm_metrics WHERE instance_id=? AND ts BETWEEN ? AND ?
                  AND payload IS NOT NULL ORDER BY ts DESC,start_time DESC,seq DESC LIMIT ?
                ) ORDER BY ts,start_time,seq
                """ : """
                WITH ranked AS (
                  SELECT rowid AS id, row_number() OVER (
                    PARTITION BY max(0,ts-?-1)/? ORDER BY ts DESC,start_time DESC,seq DESC
                  ) AS position FROM jvm_metrics WHERE instance_id=? AND ts BETWEEN ? AND ? AND payload IS NOT NULL
                )
                SELECT m.start_time,m.payload FROM ranked JOIN jvm_metrics m ON m.rowid=ranked.id
                WHERE ranked.position=1 ORDER BY m.ts,m.start_time,m.seq
                """;
        try (var p = c.prepareStatement(query)) {
            int i = 1;
            if (step > 0) {
                p.setLong(i++, from);
                p.setLong(i++, step);
            }
            p.setString(i++, instance);
            p.setLong(i++, from);
            p.setLong(i++, to);
            if (step == 0) p.setInt(i, limit);
            try (var rows = p.executeQuery()) {
                var points = new ArrayList<Map<String,Object>>();
                JvmMetrics previous = null;
                long lastStart = -1;
                while (rows.next()) {
                    long start = rows.getLong(1);
                    var current = JvmMetrics.parseFrom(rows.getBytes(2));
                    var point = point(current, start == lastStart ? previous : null);
                    if (!fields.isEmpty()) point.keySet().removeIf(key -> !key.equals("timestampMs") && !fields.contains(key));
                    points.add(point);
                    previous = current;
                    lastStart = start;
                }
                return points;
            }
        }
    }

    private static Map<String,Object> point(JvmMetrics m, JvmMetrics previous) {
        var point = new LinkedHashMap<String,Object>();
        point.put("timestampMs", m.getTimestampMs());
        point.put("heapUsed", m.getHeap().getUsed());
        point.put("heapCommitted", m.getHeap().getCommitted());
        point.put("heapMax", m.getHeap().getMax());
        point.put("nonHeapUsed", m.getNonHeap().getUsed());
        point.put("nonHeapCommitted", m.getNonHeap().getCommitted());
        point.put("nonHeapMax", m.getNonHeap().getMax());
        point.put("pools", m.getPoolsList().stream().map(p -> Map.of(
                "name", p.getName(), "type", p.getType(), "used", p.getUsage().getUsed(),
                "committed", p.getUsage().getCommitted(), "max", p.getUsage().getMax(), "peakUsed", p.getPeak().getUsed())).toList());
        point.put("bufferPools", m.getBufferPoolsList().stream().map(p -> Map.of(
                "name", p.getName(), "count", p.getCount(), "used", p.getUsed(), "capacity", p.getCapacity())).toList());
        var threads = m.getThreads();
        point.put("threadsLive", threads.getLive());
        point.put("threadsBlocked", threads.getBlocked());
        point.put("threadsDeadlocked", threads.getDeadlocked());
        point.put("threads", Map.of("live", threads.getLive(), "daemon", threads.getDaemon(), "peak", threads.getPeak(),
                "totalStarted", threads.getTotalStarted(), "runnable", threads.getRunnable(), "blocked", threads.getBlocked(),
                "waiting", threads.getWaiting(), "timedWaiting", threads.getTimedWaiting(), "deadlocked", threads.getDeadlocked()));
        point.put("classesLoaded", m.getClasses().getLoaded());
        point.put("classesTotalLoaded", m.getClasses().getTotalLoaded());
        point.put("classesUnloaded", m.getClasses().getUnloaded());
        point.put("processCpu", m.getCpu().getProcessLoad());
        point.put("systemCpu", m.getCpu().getSystemLoad());
        point.put("loadAverage", m.getCpu().getLoadAverage());
        point.put("availableProcessors", m.getCpu().getAvailableProcessors());
        point.put("openFds", m.getOpenFds());
        point.put("maxFds", m.getMaxFds());
        point.put("uptimeMs", m.getUptimeMs());
        point.put("gcs", m.getGcsList().stream().map(g -> Map.of("name", g.getName(),
                "collectionCount", g.getCollectionCount(), "collectionTimeMs", g.getCollectionTimeMs())).toList());
        point.put("gcCountPerSec", gcRate(m, previous, GcStat::getCollectionCount));
        point.put("gcTimeMsPerSec", gcRate(m, previous, GcStat::getCollectionTimeMs));
        return point;
    }

    private static Double gcRate(JvmMetrics current, JvmMetrics previous,
                                 java.util.function.ToLongFunction<GcStat> counter) {
        if (previous == null || current.getTimestampMs() <= previous.getTimestampMs()
                || current.getGcsCount() == 0 || current.getGcsCount() != previous.getGcsCount()) return null;
        Map<String,Long> old = new HashMap<>();
        for (var gc : previous.getGcsList()) old.put(gc.getName(), counter.applyAsLong(gc));
        double difference = 0;
        for (var gc : current.getGcsList()) {
            long before = old.getOrDefault(gc.getName(), -1L), after = counter.applyAsLong(gc);
            if (before < 0 || after < before) return null;
            difference += after - before;
        }
        return difference * 1000 / (current.getTimestampMs() - previous.getTimestampMs());
    }
}
