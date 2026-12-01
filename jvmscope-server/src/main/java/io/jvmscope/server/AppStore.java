package io.jvmscope.server;

import io.grpc.Status;
import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.Instance;
import io.jvmscope.proto.v1.ReportBatch;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class AppStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AppStore.class);
    private final String url;
    private final ArrayBlockingQueue<Job> queue;
    private final Connection writer;
    private final Retention retention;
    private final Thread worker;
    private final Semaphore readers = new Semaphore(4);
    private volatile boolean closing;
    private volatile AgentConfig config;
    private final Object configLock = new Object();

    AppStore(Path file, int capacity, int initialInterval) throws SQLException {
        this(file, capacity, initialInterval, Settings.Hardening.defaults());
    }

    AppStore(Path file, int capacity, int initialInterval, Settings.Hardening settings) throws SQLException {
        url = "jdbc:sqlite:" + file.toAbsolutePath();
        queue = new ArrayBlockingQueue<>(capacity);
        writer = DriverManager.getConnection(url);
        try (var sql = writer.createStatement()) {
            sql.execute("PRAGMA auto_vacuum=INCREMENTAL");
            sql.execute("PRAGMA journal_mode=WAL");
            sql.execute("PRAGMA synchronous=NORMAL");
            sql.execute("PRAGMA busy_timeout=5000");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS instances (
                      instance_id TEXT PRIMARY KEY, host TEXT, pid INTEGER, jvm_version TEXT,
                      agent_version TEXT, start_time INTEGER, last_seen INTEGER NOT NULL)""");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS jvm_metrics (
                      instance_id TEXT NOT NULL, start_time INTEGER NOT NULL, seq INTEGER NOT NULL,
                      ts INTEGER NOT NULL, payload BLOB, PRIMARY KEY (instance_id,start_time,seq))""");
            sql.execute("CREATE INDEX IF NOT EXISTS idx_jvm ON jvm_metrics(instance_id,ts)");
            sql.execute("CREATE INDEX IF NOT EXISTS idx_jvm_ts ON jvm_metrics(ts)");
            TraceStorage.create(sql);
            sql.execute("CREATE TABLE IF NOT EXISTS app_config (id INTEGER PRIMARY KEY CHECK(id=1), payload BLOB NOT NULL)");
            try (var row = sql.executeQuery("SELECT payload FROM app_config WHERE id=1")) {
                config = row.next() ? AgentConfig.parseFrom(row.getBytes(1)) : AppConfig.defaults(initialInterval);
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new SQLException("Invalid stored application configuration", e);
            }
            retention = new Retention(sql, settings);
            writer.setAutoCommit(false);
        } catch (SQLException e) {
            writer.close();
            throw e;
        }
        worker = Thread.ofPlatform().name("jvmscope-writer-" + file.getFileName()).start(this::run);
    }

    CompletableFuture<Void> register(Instance instance) {
        return submit(connection -> {
            try (var sql = connection.prepareStatement("""
                    INSERT INTO instances VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT(instance_id) DO UPDATE SET host=excluded.host,pid=excluded.pid,
                      jvm_version=excluded.jvm_version,agent_version=excluded.agent_version,
                      start_time=excluded.start_time,last_seen=excluded.last_seen""")) {
                sql.setString(1, instance.getInstanceId());
                sql.setString(2, instance.getHost());
                sql.setInt(3, instance.getPid());
                sql.setString(4, instance.getJvmVersion());
                sql.setString(5, instance.getAgentVersion());
                sql.setLong(6, instance.getStartTimeMs());
                sql.setLong(7, System.currentTimeMillis());
                sql.executeUpdate();
            }
        });
    }

    CompletableFuture<Void> report(ReportBatch batch) {
        return submit(connection -> {
            try (var heartbeat = connection.prepareStatement("UPDATE instances SET last_seen=? WHERE instance_id=?");
                 var insert = connection.prepareStatement("""
                         INSERT INTO jvm_metrics(instance_id,start_time,seq,ts,payload)
                         SELECT instance_id,start_time,?,?,? FROM instances WHERE instance_id=?
                         ON CONFLICT(instance_id,start_time,seq) DO NOTHING""")) {
                heartbeat.setLong(1, System.currentTimeMillis());
                heartbeat.setString(2, batch.getInstanceId());
                if (heartbeat.executeUpdate() == 0) {
                    throw Status.FAILED_PRECONDITION.withDescription("Register the instance first").asRuntimeException();
                }
                if (!TraceStorage.markBatch(connection, batch)) return;
                TraceStorage.write(connection, batch);
                if (!batch.hasJvm()) return;
                insert.setLong(1, batch.getSeq());
                insert.setLong(2, batch.getJvm().getTimestampMs());
                insert.setBytes(3, batch.getJvm().toByteArray());
                insert.setString(4, batch.getInstanceId());
                insert.executeUpdate();
            }
        });
    }

    AgentConfig config() { return config; }

    AgentConfig updateConfig(Map<String, Object> changes) {
        synchronized (configLock) {
            var next = AppConfig.update(config, changes);
            if (next.equals(config)) return config;
            submit(connection -> {
                try (var sql = connection.prepareStatement("INSERT OR REPLACE INTO app_config VALUES(1,?)")) {
                    sql.setBytes(1, next.toByteArray());
                    sql.executeUpdate();
                }
            }).join();
            config = next;
            return next;
        }
    }

    private synchronized CompletableFuture<Void> submit(Write write) {
        var result = new CompletableFuture<Void>();
        if (closing) result.completeExceptionally(Status.UNAVAILABLE.asRuntimeException());
        else if (!queue.offer(new Job(write, result))) result.completeExceptionally(Status.RESOURCE_EXHAUSTED.asRuntimeException());
        return result;
    }

    private void run() {
        var jobs = new ArrayList<Job>(32);
        try {
            while (!closing || !queue.isEmpty()) {
                long now = System.currentTimeMillis();
                if (!closing && retention.due(now)) {
                    try {
                        retention.sweep(writer, now);
                    } catch (SQLException e) {
                        writer.rollback();
                        LOG.error("SQLite retention failed for {}", Thread.currentThread().getName(), e);
                        retention.retryLater(now);
                    }
                }
                var first = queue.poll(retention.due(now) ? 0 : 200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                jobs.add(first);
                queue.drainTo(jobs, 31);
                try {
                    for (var job : jobs) {
                        try {
                            job.write().execute(writer);
                        } catch (io.grpc.StatusRuntimeException e) {
                            // A missing registration affects only this report.
                            job.done().completeExceptionally(e);
                        }
                    }
                    writer.commit();
                    jobs.forEach(job -> job.done().complete(null));
                } catch (SQLException e) {
                    LOG.error("SQLite write failed for {}", worker.getName(), e);
                    writer.rollback();
                    jobs.forEach(job -> job.done().completeExceptionally(Status.UNAVAILABLE.asRuntimeException()));
                }
                jobs.clear();
            }
        } catch (InterruptedException | SQLException e) {
            LOG.error("SQLite worker stopped", e);
        } finally {
            synchronized (this) { closing = true; }
            queue.drainTo(jobs);
            jobs.forEach(job -> job.done().completeExceptionally(Status.UNAVAILABLE.asRuntimeException()));
            try { writer.close(); } catch (SQLException e) { LOG.error("Closing SQLite", e); }
        }
    }

    record InstanceRow(String instanceId, String host, int pid, String jvmVersion, String agentVersion,
                       long startTime, long lastSeen, boolean online) {}

    List<InstanceRow> instances(int interval) throws Exception {
        return read(connection -> {
            try (var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT * FROM instances ORDER BY instance_id")) {
                var result = new ArrayList<InstanceRow>();
                long onlineSince = System.currentTimeMillis() - interval * 3000L;
                while (rows.next()) {
                    long lastSeen = rows.getLong("last_seen");
                    result.add(new InstanceRow(rows.getString("instance_id"), rows.getString("host"), rows.getInt("pid"),
                            rows.getString("jvm_version"), rows.getString("agent_version"), rows.getLong("start_time"),
                            lastSeen, lastSeen >= onlineSince));
                }
                return result;
            }
        });
    }

    List<Map<String,Object>> metrics(String instance, long from, long to, int limit, long step,
                                     java.util.Set<String> fields) throws Exception {
        return read(c -> JvmQuery.metrics(c, instance, from, to, limit, step, fields));
    }

    <T> T read(Read<T> query) throws Exception {
        synchronized (this) {
            if (closing) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE);
            if (!readers.tryAcquire()) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
        }
        try (var connection = DriverManager.getConnection(url); var pragma = connection.createStatement()) {
            pragma.execute("PRAGMA query_only=ON");
            return query.execute(connection);
        } finally { readers.release(); }
    }

    @Override public void close() {
        synchronized (this) { closing = true; }
        boolean interrupted = false;
        while (worker.isAlive()) {
            try { worker.join(); } catch (InterruptedException e) { interrupted = true; }
        }
        readers.acquireUninterruptibly(4);
        readers.release(4);
        if (interrupted) Thread.currentThread().interrupt();
    }

    interface Read<T> { T execute(Connection connection) throws Exception; }
    private interface Write { void execute(Connection connection) throws SQLException; }
    private record Job(Write write, CompletableFuture<Void> done) {}
}
