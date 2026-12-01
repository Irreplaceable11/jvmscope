package io.jvmscope.core;

import io.jvmscope.proto.v1.EndpointStat;
import io.jvmscope.proto.v1.ReportBatch;
import io.jvmscope.proto.v1.RequestRecord;
import io.jvmscope.proto.v1.SqlRecord;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Swap the entire window under one lock so each completed request belongs to exactly one batch. */
final class RequestWindow {
    private static final double[] BOUNDS = {1,5,10,25,50,100,250,500,1000,2500,5000,10000};
    private static final int DETAIL_BYTES = 2 * 1024 * 1024;
    private static final int ENDPOINT_BYTES = 1536 * 1024;
    private Map<String, Stat> endpoints = new LinkedHashMap<>();
    private List<RequestRecord> details = new ArrayList<>();
    private List<SqlRecord> orphanSql = new ArrayList<>();
    private int bytes, endpointBytes, dropped;

    synchronized void add(String method, String route, double duration, int status, boolean failed,
                          int limit, RequestRecord detail, int size) {
        String key = method + " " + route;
        Stat stat = endpoints.get(key);
        if (stat == null) {
            // Reserve enough wire space for a UTF-8 key, counters and all histogram buckets.
            int reserve = 192 + 3 * key.length();
            if (endpoints.size() >= limit || reserve > ENDPOINT_BYTES - endpointBytes) {
                key = "__other__";
                method = "*";
                route = "__other__";
            } else endpointBytes += reserve;
            stat = endpoints.get(key);
            if (stat == null) endpoints.put(key, stat = new Stat(method, route));
        }
        stat.add(duration, status, failed);
        if (detail != null) {
            if (details.size() == 200 || size > DETAIL_BYTES - bytes) dropped++;
            else {
                details.add(detail);
                bytes += size;
            }
        }
    }

    synchronized void addOrphan(SqlRecord sql) {
        int size = sql.getSerializedSize();
        if (orphanSql.size() < 200 && size <= DETAIL_BYTES - bytes) {
            orphanSql.add(sql);
            bytes += size;
        }
    }

    void drain(ReportBatch.Builder batch) {
        Map<String, Stat> completed;
        synchronized (this) {
            completed = endpoints;
            endpoints = new LinkedHashMap<>();
            batch.addAllRequests(details).setDroppedRequests(dropped);
            batch.addAllOrphanSqls(orphanSql);
            orphanSql = new ArrayList<>();
            details = new ArrayList<>();
            bytes = endpointBytes = dropped = 0;
        }
        for (Stat stat : completed.values()) batch.addEndpoints(stat.snapshot());
    }

    private static final class Stat {
        final String method, route;
        final int[] buckets = new int[BOUNDS.length + 1];
        long count, errors, clientErrors;
        double sum, min = Double.POSITIVE_INFINITY, max;

        Stat(String method, String route) { this.method = method; this.route = route; }
        void add(double ms, int status, boolean failed) {
            count++;
            if (failed || status >= 500) errors++;
            if (status >= 400 && status < 500) clientErrors++;
            sum += ms;
            min = Math.min(min, ms);
            max = Math.max(max, ms);
            int i = 0;
            while (i < BOUNDS.length && ms > BOUNDS[i]) i++;
            buckets[i]++;
        }
        EndpointStat snapshot() {
            EndpointStat.Builder b = EndpointStat.newBuilder().setHttpMethod(method).setRoute(route)
                    .setCount(count).setErrorCount(errors).setClientErrorCount(clientErrors)
                    .setSumMs(sum).setMinMs(min).setMaxMs(max);
            for (int bucket : buckets) b.addBuckets(bucket);
            return b.build();
        }
    }
}
