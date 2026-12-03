package io.jvmscope.server;

import io.jvmscope.proto.v1.EndpointStat;
import io.jvmscope.proto.v1.ReportBatch;
import io.jvmscope.proto.v1.SqlRecord;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

final class TraceStorage {
    static final double[] BUCKETS = {1, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000, Double.POSITIVE_INFINITY};
    static final String BUCKET_SUMS = columns("SUM(b%d)");
    private static String columns(String pattern) {
        return IntStream.range(0, BUCKETS.length).mapToObj(pattern::formatted).collect(Collectors.joining(","));
    }

    static void create(Statement sql) throws SQLException {
        sql.execute("""
                CREATE TABLE IF NOT EXISTS report_batches (
                  instance_id TEXT NOT NULL,start_time INTEGER NOT NULL,seq INTEGER NOT NULL,received_at INTEGER NOT NULL,
                  PRIMARY KEY(instance_id,start_time,seq)) WITHOUT ROWID""");
        boolean hasReceivedAt = false;
        try (var columns = sql.executeQuery("PRAGMA table_info(report_batches)")) {
            while (columns.next()) if ("received_at".equals(columns.getString("name"))) hasReceivedAt = true;
        }
        if (!hasReceivedAt) {
            sql.execute("ALTER TABLE report_batches ADD COLUMN received_at INTEGER NOT NULL DEFAULT 0");
        }
        // Preserve the deduplication horizon of pre-migration batches, including after an interrupted upgrade.
        sql.executeUpdate("UPDATE report_batches SET received_at=unixepoch()*1000 WHERE received_at=0");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_batches_received ON report_batches(received_at)");
        sql.execute("""
                CREATE TABLE IF NOT EXISTS endpoint_stats (
                  ts INTEGER NOT NULL, instance_id TEXT NOT NULL, method TEXT NOT NULL, route TEXT NOT NULL,
                  cnt INTEGER NOT NULL, errors INTEGER NOT NULL, client_errors INTEGER NOT NULL,
                  sum_ms REAL NOT NULL, min_ms REAL NOT NULL, max_ms REAL NOT NULL,
                """ + columns("b%d INTEGER NOT NULL") + ")");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_endpoint_ts ON endpoint_stats(ts)");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_endpoint_route_ts ON endpoint_stats(route,ts)");
        sql.execute("""
                CREATE TABLE IF NOT EXISTS requests (
                  instance_id TEXT NOT NULL, trace_id INTEGER NOT NULL, ts INTEGER NOT NULL, duration_ms REAL NOT NULL,
                  method TEXT NOT NULL, uri TEXT NOT NULL, route TEXT NOT NULL, status INTEGER NOT NULL,
                  sql_count INTEGER NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(instance_id,trace_id))""");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_request_ts ON requests(ts)");
        sql.execute("""
                CREATE TABLE IF NOT EXISTS sql_records (
                  instance_id TEXT NOT NULL, trace_id INTEGER NOT NULL, ordinal INTEGER NOT NULL,
                  ts INTEGER NOT NULL, db_type TEXT NOT NULL, template TEXT NOT NULL, duration_ms REAL NOT NULL,
                  PRIMARY KEY(instance_id,trace_id,ordinal)) WITHOUT ROWID""");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_sql_ts ON sql_records(ts)");
        sql.execute("""
                CREATE TABLE IF NOT EXISTS orphan_sql_records (
                  instance_id TEXT NOT NULL, ts INTEGER NOT NULL, db_type TEXT NOT NULL, template TEXT NOT NULL,
                  duration_ms REAL NOT NULL, payload BLOB NOT NULL)""");
        sql.execute("CREATE INDEX IF NOT EXISTS idx_orphan_sql_ts ON orphan_sql_records(ts)");
    }

    static boolean markBatch(Connection conn, ReportBatch b) throws SQLException {
        try (var sql = conn.prepareStatement("""
                INSERT INTO report_batches(instance_id,start_time,seq,received_at)
                SELECT instance_id,start_time,?,? FROM instances WHERE instance_id=?
                ON CONFLICT DO NOTHING""")) {
            sql.setLong(1, b.getSeq());
            sql.setLong(2, System.currentTimeMillis());
            sql.setString(3, b.getInstanceId());
            return sql.executeUpdate() == 1;
        }
    }

    static boolean valid(ReportBatch batch) {
        if (batch.getRequestsCount() > 200 || batch.getEndpointsCount() > 10001 || batch.getOrphanSqlsCount() > 200) return false;
        for (var sql : batch.getOrphanSqlsList()) {
            if (!validSql(sql)) return false;
        }
        for (var e : batch.getEndpointsList()) {
            if (e.getHttpMethod().length() > 32 || e.getRoute().length() > 8192 || !validStats(e)) return false;
        }
        for (var r : batch.getRequestsList()) {
            if (r.getHttpMethod().length() > 32 || r.getUri().length() > 8192 || r.getRoute().length() > 8192
                    || r.getBodyBytes().size() > 262144 || !duration(r.getDurationMs()) || r.getStartTimeMs() < 0
                    || r.getSqlsCount() > 1000) return false;
            for (var sql : r.getSqlsList()) {
                if (!validSql(sql)) return false;
            }
            var tree = r.getMethodTrace();
            if (tree.getCallsCount() > 256) return false;
            for (int i = 0; i < tree.getCallsCount(); i++) {
                var call = tree.getCalls(i);
                if (call.getParentId() < 0 || call.getParentId() > i || call.getMethod().isEmpty()
                        || call.getMethod().length() > 512 || call.getJvmDescriptor().length() > 512
                        || !duration(call.getDurationMs()) || !duration(call.getOffsetMs())) return false;
            }
        }
        return true;
    }

    private static boolean validSql(SqlRecord sql) {
        return duration(sql.getDurationMs()) && duration(sql.getOffsetMs()) && sql.getSql().length() <= 65536
                && sql.getSqlTemplate().length() <= 65536 && sql.getDbType().length() <= 128;
    }

    private static boolean validStats(EndpointStat e) {
        if (e.getBucketsCount() != BUCKETS.length || e.getCount() < 1 || e.getErrorCount() < 0
                || e.getClientErrorCount() < 0 || e.getErrorCount() > e.getCount()
                || e.getClientErrorCount() > e.getCount()
                || !duration(e.getMinMs()) || !duration(e.getMaxMs()) || !duration(e.getSumMs())
                || e.getMinMs() > e.getMaxMs()) return false;
        long count = 0;
        for (int bucket : e.getBucketsList()) count += Integer.toUnsignedLong(bucket);
        return count == e.getCount();
    }

    private static boolean duration(double n) { return n >= 0 && Double.isFinite(n); }

    static void write(Connection c, ReportBatch b) throws SQLException {
        if (b.getEndpointsCount() > 0) {
            try (var p = c.prepareStatement("INSERT INTO endpoint_stats VALUES(" +
                    String.join(",", Collections.nCopies(10 + BUCKETS.length, "?")) + ")")) {
                for (var e : b.getEndpointsList()) {
                    p.setLong(1, b.getWindowEndMs());
                    p.setString(2, b.getInstanceId());
                    p.setString(3, e.getHttpMethod());
                    p.setString(4, e.getRoute());
                    p.setLong(5, e.getCount());
                    p.setLong(6, e.getErrorCount());
                    p.setLong(7, e.getClientErrorCount());
                    p.setDouble(8, e.getSumMs());
                    p.setDouble(9, e.getMinMs());
                    p.setDouble(10, e.getMaxMs());
                    for (int i=0; i<BUCKETS.length; i++) p.setLong(11+i, Integer.toUnsignedLong(e.getBuckets(i)));
                    p.addBatch();
                }
                p.executeBatch();
            }
        }
        if (b.getOrphanSqlsCount() > 0) {
            try (var sql = c.prepareStatement("""
                    INSERT INTO orphan_sql_records(instance_id,ts,db_type,template,duration_ms,payload)
                    VALUES(?,?,?,?,?,?)""")) {
                for (var record : b.getOrphanSqlsList()) {
                    sql.setString(1, b.getInstanceId());
                    sql.setLong(2, b.getWindowEndMs());
                    sql.setString(3, record.getDbType());
                    sql.setString(4, record.getSqlTemplate());
                    sql.setDouble(5, record.getDurationMs());
                    sql.setBytes(6, record.toByteArray());
                    sql.addBatch();
                }
                sql.executeBatch();
            }
        }
        if (b.getRequestsCount() == 0) return;
        try (var request = c.prepareStatement("INSERT INTO requests VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING");
             var sql = c.prepareStatement("INSERT INTO sql_records VALUES(?,?,?,?,?,?,?)")) {
            for (var r : b.getRequestsList()) {
                request.setString(1, b.getInstanceId());
                request.setLong(2, r.getTraceId());
                request.setLong(3, r.getStartTimeMs());
                request.setDouble(4, r.getDurationMs());
                request.setString(5, r.getHttpMethod());
                request.setString(6, r.getUri());
                request.setString(7, r.getRoute());
                request.setInt(8, r.getStatus());
                request.setInt(9, r.getSqlsCount());
                request.setBytes(10, r.toByteArray());
                if (request.executeUpdate() == 0) continue;
                int ordinal = 0;
                for (var s : r.getSqlsList()) {
                    sql.setString(1, b.getInstanceId());
                    sql.setLong(2, r.getTraceId());
                    sql.setInt(3, ordinal++);
                    sql.setLong(4, r.getStartTimeMs());
                    sql.setString(5, s.getDbType());
                    sql.setString(6, s.getSqlTemplate());
                    sql.setDouble(7, s.getDurationMs());
                    sql.addBatch();
                }
            }
            sql.executeBatch();
        }
    }
}
