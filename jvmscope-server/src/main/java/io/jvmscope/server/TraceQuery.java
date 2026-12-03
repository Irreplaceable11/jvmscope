package io.jvmscope.server;

import io.jvmscope.proto.v1.RequestRecord;
import io.jvmscope.proto.v1.SqlRecord;
import io.jvmscope.proto.v1.MethodCall;
import io.jvmscope.proto.v1.MethodTrace;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class TraceQuery {
    record Stats(long count, long errorCount, long clientErrorCount,
                    double qps, double errorRate, double avgMs, double minMs, double maxMs,
                    double p50, double p95, double p99, long[] buckets) {}
    record Endpoint(String httpMethod, String route, @JsonUnwrapped Stats stats) {}
    record TrendPoint(long timestampMs, @JsonUnwrapped Stats stats) {}
    record Overview(Stats summary, List<TrendPoint> trend, List<Endpoint> topSlow) {}
    record RequestRow(String instanceId, String traceId, long startTimeMs, double durationMs, String httpMethod,
                      String uri, String route, int status, int sqlCount) {}
    record SlowSql(String dbType, String sqlTemplate, long count, double avgMs, double maxMs) {}
    record SqlSample(String instanceId, String traceId, long timestampMs, String sql, double durationMs,
                     String dbTarget, String error) {}
    record Sql(String dbType, String dbTarget, String sql, String sqlTemplate, double offsetMs, double durationMs,
               long affectedRows, int batchSize, String error) {
        Sql(SqlRecord s) { this(s.getDbType(), s.getDbTarget(), s.getSql(), s.getSqlTemplate(), s.getOffsetMs(),
                s.getDurationMs(), s.getAffectedRows(), s.getBatchSize(), s.getError()); }
    }
    record Call(int parentId, String method, String descriptor, double offsetMs, double durationMs,
                boolean failed, boolean incomplete) {
        Call(MethodCall c) { this(c.getParentId(), c.getMethod(), c.getJvmDescriptor(), c.getOffsetMs(),
                c.getDurationMs(), c.getFailed(), c.getIncomplete()); }
    }
    record Calls(List<Call> calls, boolean truncated) {
        Calls(MethodTrace trace) { this(trace.getCallsList().stream().map(Call::new).toList(), trace.getTruncated()); }
    }
    record Detail(String instanceId, String traceId, long startTimeMs, double durationMs, String httpMethod,
                  String uri, String route, int status, String clientIp, String threadName,
                  Map<String,String> queryParams, Map<String,String> formParams, Map<String,String> pathParams,
                  String body, boolean bodyTruncated, String error, List<Sql> sqls, int sqlOverflow, Calls methodTrace) {
        Detail(String instance, RequestRecord r) {
            this(instance, Long.toUnsignedString(r.getTraceId()), r.getStartTimeMs(), r.getDurationMs(),
                    r.getHttpMethod(), r.getUri(), r.getRoute(), r.getStatus(), r.getClientIp(), r.getThreadName(),
                    r.getQueryParamsMap(), r.getFormParamsMap(), r.getPathParamsMap(), r.getBody(), r.getBodyTruncated(),
                    r.getError(), r.getSqlsList().stream().map(Sql::new).toList(), r.getSqlOverflow(),
                    r.hasMethodTrace() ? new Calls(r.getMethodTrace()) : null);
        }
    }

    private static final String TOTALS = "SUM(cnt),SUM(errors),SUM(client_errors),SUM(sum_ms),MIN(min_ms),MAX(max_ms),"
            + TraceStorage.BUCKET_SUMS;
    private static final String IN_RANGE = " FROM endpoint_stats WHERE ts BETWEEN ? AND ?";

    static List<Endpoint> endpoints(Connection c, long from, long to, boolean slowest) throws SQLException {
        String order = slowest ? "SUM(sum_ms)/SUM(cnt) DESC,method,route LIMIT 10" : "SUM(cnt) DESC,method,route";
        try (var p = c.prepareStatement("SELECT method,route," + TOTALS + IN_RANGE + " GROUP BY method,route ORDER BY " + order)) {
            p.setLong(1, from);
            p.setLong(2, to);
            try (var rows = p.executeQuery()) {
                var result = new ArrayList<Endpoint>();
                while (rows.next()) {
                    result.add(new Endpoint(rows.getString(1), rows.getString(2), stats(rows, 3, to-from)));
                }
                return result;
            }
        }
    }

    static Overview overview(Connection c, long from, long to, long step) throws SQLException {
        // All three result sets describe the same committed reports, even during ongoing ingest.
        c.setAutoCommit(false);
        try (var p = c.prepareStatement("SELECT " + TOTALS + IN_RANGE)) {
            p.setLong(1, from);
            p.setLong(2, to);
            Stats summary;
            try (var rows = p.executeQuery()) {
                rows.next();
                summary = stats(rows, 1, to-from);
            }
            return new Overview(summary, trend(c, from, to, step, null, null), endpoints(c, from, to, true));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    static List<TrendPoint> trend(Connection c, long from, long to, long step, String method, String route) throws SQLException {
        // Report timestamps mark window ends, so a report at a bucket boundary belongs to the bucket just ended.
        String filter = method == null ? "" : " AND method=? AND route=?";
        String query = "SELECT max(0,ts-?-1)/? AS bucket," + TOTALS + IN_RANGE + filter + " GROUP BY bucket ORDER BY bucket";
        try (var p = c.prepareStatement(query)) {
            p.setLong(1, from);
            p.setLong(2, step);
            p.setLong(3, from);
            p.setLong(4, to);
            if (method != null) {
                p.setString(5, method);
                p.setString(6, route);
            }
            var points = new ArrayList<TrendPoint>();
            try (var rows = p.executeQuery()) {
                while (rows.next()) {
                    long timestamp = from + rows.getLong(1) * step;
                    points.add(new TrendPoint(timestamp, stats(rows, 2, Math.min(step, to-timestamp))));
                }
            }
            return points;
        }
    }

    private static Stats stats(ResultSet rows, int first, long intervalMs) throws SQLException {
        long count = rows.getLong(first);
        long errors = rows.getLong(first+1);
        double min = rows.getDouble(first+4), max = rows.getDouble(first+5);
        long[] buckets = new long[TraceStorage.BUCKETS.length];
        for (int i=0; i<buckets.length; i++) buckets[i] = rows.getLong(first+6+i);
        return new Stats(count, errors, rows.getLong(first+2), count*1000.0/intervalMs,
                count == 0 ? 0 : (double) errors/count, count == 0 ? 0 : rows.getDouble(first+3)/count,
                min, max, percentile(buckets,count,min,max,.50), percentile(buckets,count,min,max,.95),
                percentile(buckets,count,min,max,.99), buckets);
    }

    private static double percentile(long[] buckets, long count, double min, double max, double fraction) {
        if (count == 0) return 0;
        long before = 0;
        double rank = count * fraction;
        for (int i=0; i<buckets.length; i++) {
            if (before + buckets[i] >= rank) {
                if (!Double.isFinite(TraceStorage.BUCKETS[i])) return max;
                double low = Math.max(min, i == 0 ? 0 : TraceStorage.BUCKETS[i-1]);
                double high = Math.min(max, TraceStorage.BUCKETS[i]);
                return low + (high-low) * (rank-before)/buckets[i];
            }
            before += buckets[i];
        }
        return max;
    }

    static List<RequestRow> requests(Connection c, long from, long to, String route, String method, Integer status, double minMs,
                                      String keyword, int limit, int page) throws SQLException {
        try (var p = c.prepareStatement("""
                SELECT instance_id,trace_id,ts,duration_ms,method,uri,route,status,sql_count FROM requests
                WHERE ts BETWEEN ? AND ? AND duration_ms>=? AND (? IS NULL OR route=?)
                AND (? IS NULL OR status=?) AND (instr(uri,?)>0 OR instr(route,?)>0) AND (? IS NULL OR method=?)
                ORDER BY ts DESC,instance_id,trace_id LIMIT ? OFFSET ?""")) {
            p.setLong(1,from); p.setLong(2,to); p.setDouble(3,minMs);
            p.setString(4,route); p.setString(5,route);
            p.setObject(6,status); p.setObject(7,status);
            p.setString(8,keyword); p.setString(9,keyword);
            p.setString(10,method); p.setString(11,method);
            p.setInt(12,limit); p.setLong(13, (long)(page-1)*limit);
            try (var rows=p.executeQuery()) {
                var result = new ArrayList<RequestRow>();
                while (rows.next()) result.add(new RequestRow(rows.getString(1),Long.toUnsignedString(rows.getLong(2)),
                        rows.getLong(3),rows.getDouble(4),rows.getString(5),rows.getString(6),rows.getString(7),
                        rows.getInt(8),rows.getInt(9)));
                return result;
            }
        }
    }

    static Detail detail(Connection c, String instance, long trace) throws Exception {
        try (var p = c.prepareStatement("SELECT payload FROM requests WHERE instance_id=? AND trace_id=?")) {
            p.setString(1,instance);
            p.setLong(2,trace);
            try (var rows=p.executeQuery()) {
                if (!rows.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown trace");
                return new Detail(instance, RequestRecord.parseFrom(rows.getBytes(1)));
            }
        }
    }

    static List<SlowSql> slowSql(Connection c, long from, long to, int limit) throws SQLException {
        try (var p = c.prepareStatement("""
                SELECT db_type,template,count(*),avg(duration_ms),max(duration_ms)
                FROM (
                  SELECT ts, db_type, template, duration_ms FROM sql_records
                  UNION ALL
                  SELECT ts, db_type, template, duration_ms FROM orphan_sql_records
                ) WHERE ts BETWEEN ? AND ? AND template<>'' GROUP BY db_type,template
                ORDER BY avg(duration_ms) DESC,max(duration_ms) DESC,db_type,template LIMIT ?""")) {
            p.setLong(1,from);
            p.setLong(2,to);
            p.setInt(3,limit);
            try (var rows=p.executeQuery()) {
                var result = new ArrayList<SlowSql>();
                while (rows.next()) result.add(new SlowSql(rows.getString(1),rows.getString(2),
                        rows.getLong(3),rows.getDouble(4),rows.getDouble(5)));
                return result;
            }
        }
    }

    static List<SqlSample> samples(Connection c, long from, long to, String dbType, String template, int limit) throws Exception {
        // Sort compact keys before loading the request protobuf. One payload may contain many SQL executions.
        String query = """
                WITH candidates AS (
                  SELECT instance_id,trace_id,ordinal,NULL orphan_id,ts,duration_ms FROM sql_records
                  WHERE ts BETWEEN ? AND ? AND db_type=? AND template=?
                  UNION ALL
                  SELECT instance_id,NULL,NULL,rowid,ts,duration_ms FROM orphan_sql_records
                  WHERE ts BETWEEN ? AND ? AND db_type=? AND template=?
                  ORDER BY duration_ms DESC,ts DESC,instance_id,trace_id,ordinal,orphan_id LIMIT ?
                )
                SELECT s.instance_id,s.trace_id,s.ordinal,s.ts,r.payload,o.payload
                FROM candidates s LEFT JOIN requests r ON r.instance_id=s.instance_id AND r.trace_id=s.trace_id
                LEFT JOIN orphan_sql_records o ON o.rowid=s.orphan_id
                ORDER BY s.duration_ms DESC,s.ts DESC,s.instance_id,s.trace_id,s.ordinal,s.orphan_id
                """;
        try (var p = c.prepareStatement(query)) {
            for (int offset : new int[]{0,4}) {
                p.setLong(offset+1, from);
                p.setLong(offset+2, to);
                p.setString(offset+3, dbType);
                p.setString(offset+4, template);
            }
            p.setInt(9, limit);
            var samples = new ArrayList<SqlSample>();
            try (var rows = p.executeQuery()) {
                while (rows.next()) {
                    String traceId = null;
                    SqlRecord sql;
                    if (rows.getObject(2) != null) {
                        byte[] payload = rows.getBytes(5);
                        if (payload == null) continue;
                        sql = RequestRecord.parseFrom(payload).getSqls(rows.getInt(3));
                        traceId = Long.toUnsignedString(rows.getLong(2));
                    } else {
                        sql = SqlRecord.parseFrom(rows.getBytes(6));
                    }
                    samples.add(new SqlSample(rows.getString(1), traceId, rows.getLong(4), sql.getSql(),
                            sql.getDurationMs(), sql.getDbTarget(), sql.getError()));
                }
            }
            return samples;
        }
    }
}
