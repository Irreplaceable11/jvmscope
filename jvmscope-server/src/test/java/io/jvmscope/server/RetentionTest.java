package io.jvmscope.server;

import io.jvmscope.proto.v1.*;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RetentionTest {
    @TempDir Path directory;

    @Test void prunesExpiredRowsInPagesAcrossRestartsAndPreservesConfigAndDedup() throws Exception {
        var file = directory.resolve("one.db");
        String url = "jdbc:sqlite:" + file;
        try (var conn = DriverManager.getConnection(url); var sql = conn.createStatement()) {
            sql.execute("CREATE TABLE report_batches (instance_id TEXT, start_time INTEGER, seq INTEGER, PRIMARY KEY(instance_id,start_time,seq)) WITHOUT ROWID");
            sql.execute("INSERT INTO report_batches VALUES('legacy',1,1)");
        }
        long now = System.currentTimeMillis();
        var policy = new Settings.Hardening("", "", 2, 4);
        try (var app = new AppStore(file, 16, 1, policy)) {
            app.register(Instance.newBuilder().setInstanceId("i").setStartTimeMs(123).build()).join();
            app.updateConfig(java.util.Map.of("sqlMode", "REAL"));
            for (int days : List.of(1, 3, 5)) {
                long ts = now - TimeUnit.DAYS.toMillis(days);
                var statement = SqlRecord.newBuilder().setSqlTemplate("select ?").setDurationMs(20);
                app.report(ReportBatch.newBuilder().setInstanceId("i").setSeq(days).setWindowEndMs(ts)
                        .setJvm(JvmMetrics.newBuilder().setTimestampMs(ts))
                        .addEndpoints(EndpointStat.newBuilder().setCount(1).addAllBuckets(List.of(1,0,0,0,0,0,0,0,0,0,0,0,0)))
                        .addRequests(RequestRecord.newBuilder().setStartTimeMs(ts).setTraceId(days).addSqls(statement))
                        .addOrphanSqls(statement).build()).join();
            }
        }
        try (var conn = DriverManager.getConnection(url); var sql = conn.createStatement()) {
            sql.execute("UPDATE retention_schedule SET next_run=0");
            sql.execute("UPDATE report_batches SET received_at=1 WHERE seq=5");
            sql.execute("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<550) INSERT INTO orphan_sql_records SELECT 'old',1,'','',0,x'00' FROM n");
        }
        try (var app = new AppStore(file, 16, 1, policy);
             var conn = DriverManager.getConnection(url); var sql = conn.createStatement()) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (scalar(sql, "SELECT next_run FROM retention_schedule") <= now && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue(scalar(sql, "SELECT next_run FROM retention_schedule") > now);
            for (String table : List.of("requests", "sql_records", "orphan_sql_records"))
                assertEquals(1, scalar(sql, "SELECT COUNT(*) FROM " + table), table);
            for (String table : List.of("jvm_metrics", "endpoint_stats"))
                assertEquals(2, scalar(sql, "SELECT COUNT(*) FROM " + table), table);
            assertEquals(3, scalar(sql, "SELECT COUNT(*) FROM report_batches"));
            assertEquals(1, scalar(sql, "SELECT COUNT(*) FROM report_batches WHERE instance_id='legacy'"));
            assertEquals(1, app.instances(1).size());
            assertEquals(SqlMode.SQL_MODE_REAL, app.config().getSqlMode());
        }
    }

    private static long scalar(Statement sql, String query) throws Exception {
        try (var row = sql.executeQuery(query)) { assertTrue(row.next()); return row.getLong(1); }
    }

    @Test void rejectsInvalidRetentionAndIncompleteTlsSettings() {
        assertThrows(IllegalArgumentException.class, () -> new Settings.Hardening("", "", 0, 30));
        assertThrows(IllegalArgumentException.class, () -> new Settings.Hardening("cert", "", 7, 30));
        assertThrows(IllegalArgumentException.class, () -> new Settings.Hardening("", "key", 7, 30));
    }
}
