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
    private final ThreadLocal<TaskBinding<Request>> active = new ThreadLocal<>();
    private final ThreadLocal<Boolean> inSql = new ThreadLocal<>();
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
        TaskBinding<Request> previous = active.get();
        if ((previous != null && previous.get() != null) || entry.excluded(req, settings)) return null;
        Request request = new Request(entry, req, settings, start, previous);
        active.set(request.handle);
        request.hookNanos = System.nanoTime() - start;
        return request;
    }

    Spy.Scope sqlEnter(DbPlugin plugin, Object statement, String sql, boolean batch) {
        TaskBinding<Request> handle = active.get();
        Request request = handle == null ? null : handle.get();
        if (request == null) return orphan(plugin, statement, sql, batch);
        if (inSql.get() != null) return null;
        inSql.set(true);
        long entryStart = System.nanoTime();
        if (!request.reserveSql()) return (s, result, error) -> {
            try { completeSql(handle, null, false, 0); } finally { inSql.remove(); }
        };
        try {
            int limit = request.settings.getMaxSqlLen();
            boolean real = request.settings.getSqlMode() == SqlMode.SQL_MODE_REAL;
            boolean sampled = request.sampled;
            int slowMs = request.settings.getSlowThresholdMs();
            long requestStart = request.start;
            SqlRecord.Builder detail = plugin.describe(statement, sql, real && sampled, limit, batch);
            long start = System.nanoTime();
            return (s, result, error) -> {
                long finishStart = System.nanoTime();
                SqlRecord item = null;
                try {
                    if (handle.get() == null) return;
                    double duration = (finishStart - start) / 1e6;
                    if (real && !batch && !sampled && duration >= slowMs) {
                        String rendered = plugin.describe(s, sql, true, limit, false).getSql();
                        if (!rendered.isEmpty()) detail.setSql(rendered);
                    }
                    detail.setOffsetMs((start - requestStart) / 1e6);
                    item = finishSql(detail, duration, result, error);
                } finally {
                    inSql.remove();
                    completeSql(handle, item, true, start - entryStart + (System.nanoTime() - finishStart));
                }
            };
        } catch (RuntimeException | Error e) {
            inSql.remove();
            completeSql(handle, null, true, 0);
            throw e;
        }
    }

    private static void completeSql(TaskBinding<Request> handle, SqlRecord item, boolean reserved, long hookNanos) {
        Request request = handle.get();
        if (request == null) return;
        synchronized (request) {
            if (handle.get() == null) return;
            request.hookNanos += hookNanos;
            if (reserved) {
                request.inFlightSql--;
                if (item == null) return;
                int size = item.getSerializedSize();
                if (size <= MAX_SQL_BYTES - request.sqlBytes) {
                    request.record.addSqls(item);
                    request.sqlBytes += size;
                    return;
                }
            }
            request.record.setSqlOverflow(request.record.getSqlOverflow() + 1);
        }
    }

    Object wrap(Object task, Class<?> type) {
        TaskBinding<Request> handle = active.get();
        if (task == null || handle == null) return task;
        return handle.wrap(task, type);
    }

    Spy.MethodScope methodEnter(String name, String descriptor) {
        TaskBinding<Request> parent = active.get();
        Request req = parent == null ? null : parent.get();
        if (req == null || req.methods == null || req.methods.full()) return null;
        long start = System.nanoTime();
        int id = req.methods.begin(parent.methodId, name, descriptor, start);
        if (id == 0) return null;
        active.set(parent.atMethod(id));
        return failed -> {
            long end = System.nanoTime();
            try {
                Request live = parent.get();
                if (live != null) live.methods.end(id, start, end, failed);
            } finally {
                active.set(parent);
            }
        };
    }

    private Spy.Scope orphan(DbPlugin plugin, Object stmt, String sql, boolean batch) {
        AgentConfig settings = config;
        if (!settings.getCaptureOrphanSql() || inSql.get() != null) return null;
        inSql.set(true);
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
                } finally { inSql.remove(); }
            };
        } catch (RuntimeException | Error e) {
            inSql.remove();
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
        final MethodCalls methods;
        final TaskBinding<Request> handle = new TaskBinding<>(active, this);
        final TaskBinding<Request> previous;
        int sqlBytes, inFlightSql;

        Request(EntryPlugin entry, Object original, AgentConfig settings, long start, TaskBinding<Request> previous) {
            this.previous = previous;
            this.entry = entry;
            this.settings = settings;
            this.start = start;
            sampled = ThreadLocalRandom.current().nextDouble() < sampling.rate(settings.getRequestSampleRate());
            methods = sampled && settings.getTraceMethods() ? new MethodCalls(start) : null;
            record = RequestRecord.newBuilder().setStartTimeMs(System.currentTimeMillis())
                    .setTraceId(ThreadLocalRandom.current().nextLong()).setThreadName(cap(Thread.currentThread().getName(), 256))
                    .setHttpMethod(cap(entry.method(original), 16)).setUri(cap(entry.uri(original), 2048));
            wrapped = settings.getCaptureBody() ? entry.wrap(original, settings) : original;
        }

        public Object request(Object original) { return wrapped == null ? original : wrapped; }

        synchronized boolean reserveSql() {
            if (handle.get() == null || sqlBytes >= MAX_SQL_BYTES
                    || inFlightSql >= settings.getMaxSqlPerRequest() - record.getSqlsCount()) return false;
            inFlightSql++;
            return true;
        }

        public void finish(Object req, Object resp, Throwable error) {
            long finishStart = System.nanoTime();
            // All later SQL completions see a closed handle. The Servlet now owns the builder exclusively.
            synchronized (this) { handle.clear(); }
            try {
                double duration = (finishStart - start) / 1e6;
                int status = entry.status(resp);
                String route = cap(entry.route(req), 192);
                RequestRecord detail = null;
                if (sampled || error != null || status >= 500 || duration >= settings.getSlowThresholdMs()) {
                    if (methods != null) {
                        record.setMethodTrace(methods.close(finishStart));
                        hookNanos += methods.hookNanos;
                    }
                    record.setRoute(route).setStatus(status).setDurationMs(duration);
                    if (error != null) record.setError(message(error));
                    try { entry.details(record, request(req), settings); }
                    catch (RuntimeException ignored) { /* Keep timings when optional request fields are unavailable. */ }
                    detail = record.build();
                }
                window.add(record.getHttpMethod(), route, duration, status, error != null,
                        settings.getMaxEndpoints(), detail, detail == null ? 0 : detail.getSerializedSize());
            } finally {
                if (previous == null) active.remove(); else active.set(previous);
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
