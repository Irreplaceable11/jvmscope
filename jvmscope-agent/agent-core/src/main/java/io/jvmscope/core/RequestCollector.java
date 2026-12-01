package io.jvmscope.core;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.DbPlugin;
import io.jvmscope.core.plugin.EntryPlugin;
import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.RequestRecord;
import io.jvmscope.proto.v1.SqlMode;
import io.jvmscope.proto.v1.SqlRecord;
import java.util.concurrent.ThreadLocalRandom;

final class RequestCollector {
    private static final int MAX_SQL_BYTES = 1024 * 1024;
    final RequestWindow window = new RequestWindow();
    final AdaptiveSampling sampling;
    private final ThreadLocal<Request> active = new ThreadLocal<>();
    private final ThreadLocal<Boolean> inOrphanSql = new ThreadLocal<>();
    volatile AgentConfig config = AgentConfig.newBuilder().setEnabled(true).setRequestSampleRate(.05)
            .setSlowThresholdMs(1000).setMaxSqlLen(4096).setMaxSqlPerRequest(100).setMaxEndpoints(2000)
            .setMaxBodyBytes(4096).addMaskedKeys("password").addMaskedKeys("passwd").addMaskedKeys("pwd")
            .addMaskedKeys("token").addMaskedKeys("secret").addMaskedKeys("authorization")
            .addExcludePaths("/actuator/**").addExcludePaths("/health").addExcludePaths("/favicon.ico").build();

    RequestCollector() { this(5); }
    RequestCollector(double budgetPercent) { sampling = new AdaptiveSampling(budgetPercent); }

    Spy.Scope enter(EntryPlugin entry, Object req) {
        long start = System.nanoTime();
        AgentConfig settings = config;
        if (active.get() != null || entry.excluded(req, settings)) return null;
        Request request = new Request(entry, req, settings, start);
        active.set(request);
        request.hookNanos = System.nanoTime() - start;
        return request;
    }

    Spy.Scope sqlEnter(DbPlugin plugin, Object statement, String sql, boolean batch) {
        Request request = active.get();
        if (request == null) return orphan(plugin, statement, sql, batch);
        if (request.executing) return null;
        if (request.sqlBytes >= MAX_SQL_BYTES || request.record.getSqlsCount() >= request.settings.getMaxSqlPerRequest()) {
            request.record.setSqlOverflow(request.record.getSqlOverflow() + 1);
            request.executing = true;
            return (s, result, error) -> request.executing = false;
        }
        request.executing = true;
        long entryStart = System.nanoTime();
        try {
            int limit = request.settings.getMaxSqlLen();
            boolean real = request.settings.getSqlMode() == SqlMode.SQL_MODE_REAL;
            SqlRecord.Builder detail = plugin.describe(statement, sql, real && request.sampled, limit, batch);
            long start = System.nanoTime();
            request.hookNanos += start - entryStart;
            return (s, result, error) -> {
                long finishStart = System.nanoTime();
                try {
                    double duration = (finishStart - start) / 1e6;
                    if (real && !batch && !request.sampled && duration >= request.settings.getSlowThresholdMs()) {
                        String rendered = plugin.describe(s, sql, true, limit, false).getSql();
                        if (!rendered.isEmpty()) detail.setSql(rendered);
                    }
                    detail.setOffsetMs((start - request.start) / 1e6);
                    SqlRecord item = finishSql(detail, duration, result, error);
                    request.sqlBytes += item.getSerializedSize();
                    if (request.sqlBytes <= MAX_SQL_BYTES) request.record.addSqls(item);
                    else request.record.setSqlOverflow(request.record.getSqlOverflow() + 1);
                } finally {
                    request.executing = false;
                    request.hookNanos += System.nanoTime() - finishStart;
                }
            };
        } catch (RuntimeException | Error e) {
            request.executing = false;
            throw e;
        }
    }

    private Spy.Scope orphan(DbPlugin plugin, Object stmt, String sql, boolean batch) {
        AgentConfig settings = config;
        if (!settings.getCaptureOrphanSql() || inOrphanSql.get() != null) return null;
        inOrphanSql.set(true);
        try {
            // Queued bindings may disappear after executeBatch returns.
            SqlRecord.Builder before = batch ? plugin.describe(stmt, sql, false, settings.getMaxSqlLen(), true) : null;
            long start = System.nanoTime();
            return (s, result, error) -> {
                try {
                    double duration = elapsed(start);
                    if (duration < settings.getSlowThresholdMs()) return;
                    SqlRecord.Builder detail = before != null ? before : plugin.describe(s, sql,
                            settings.getSqlMode() == SqlMode.SQL_MODE_REAL, settings.getMaxSqlLen(), false);
                    window.addOrphan(finishSql(detail, duration, result, error));
                } finally { inOrphanSql.remove(); }
            };
        } catch (RuntimeException | Error e) {
            inOrphanSql.remove();
            throw e;
        }
    }

    private static SqlRecord finishSql(SqlRecord.Builder detail, double duration, Object result, Throwable error) {
        detail.setDurationMs(duration).setAffectedRows(result instanceof Number ? ((Number) result).longValue() : -1);
        if (result instanceof int[]) detail.setBatchSize(((int[]) result).length);
        if (result instanceof long[]) detail.setBatchSize(((long[]) result).length);
        if (error != null) detail.setError(message(error));
        return detail.build();
    }

    private final class Request implements Spy.Scope {
        final long start;
        long hookNanos;
        final EntryPlugin entry;
        final Object wrapped;
        final AgentConfig settings;
        final RequestRecord.Builder record;
        final boolean sampled;
        boolean executing;
        int sqlBytes;

        Request(EntryPlugin entry, Object original, AgentConfig settings, long start) {
            this.entry = entry;
            this.settings = settings;
            this.start = start;
            sampled = ThreadLocalRandom.current().nextDouble() < sampling.rate(settings.getRequestSampleRate());
            record = RequestRecord.newBuilder().setStartTimeMs(System.currentTimeMillis())
                    .setTraceId(ThreadLocalRandom.current().nextLong()).setThreadName(cap(Thread.currentThread().getName(), 256))
                    .setHttpMethod(cap(entry.method(original), 16)).setUri(cap(entry.uri(original), 2048));
            wrapped = settings.getCaptureBody() ? entry.wrap(original, settings) : original;
        }

        public Object request(Object original) { return wrapped == null ? original : wrapped; }

        public void finish(Object req, Object resp, Throwable error) {
            long finishStart = System.nanoTime();
            try {
                double duration = (finishStart - start) / 1e6;
                int status = entry.status(resp);
                String route = cap(entry.route(req), 192);
                RequestRecord detail = null;
                if (sampled || error != null || status >= 500 || duration >= settings.getSlowThresholdMs()) {
                    record.setRoute(route).setStatus(status).setDurationMs(duration);
                    if (error != null) record.setError(message(error));
                    try { entry.details(record, request(req), settings); }
                    catch (RuntimeException ignored) { /* Keep timings when optional request fields are unavailable. */ }
                    detail = record.build();
                }
                window.add(record.getHttpMethod(), route, duration, status, error != null,
                        settings.getMaxEndpoints(), detail, detail == null ? 0 : detail.getSerializedSize());
            } finally {
                active.remove();
                long end = System.nanoTime();
                sampling.completed(end - start, hookNanos + (end - finishStart));
            }
        }
    }

    private static double elapsed(long start) { return (System.nanoTime() - start) / 1e6; }
    private static String message(Throwable t) {
        String msg = t.getMessage();
        return cap(t.getClass().getName() + (msg == null ? "" : ": " + msg), 512);
    }
    private static String cap(String value, int limit) {
        if (value == null) return "";
        return value.length() <= limit ? value : value.substring(0, limit);
    }
}
