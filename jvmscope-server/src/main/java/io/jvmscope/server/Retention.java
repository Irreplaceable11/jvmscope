package io.jvmscope.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

final class Retention {
    private static final int PAGE = 512;
    private final long detailMs, metricMs;
    private long nextRun;

    Retention(Statement sql, Settings.Hardening settings) throws SQLException {
        detailMs = TimeUnit.DAYS.toMillis(settings.detailRetentionDays());
        metricMs = TimeUnit.DAYS.toMillis(settings.metricRetentionDays());
        sql.execute("CREATE TABLE IF NOT EXISTS retention_schedule (id INTEGER PRIMARY KEY CHECK(id=1), next_run INTEGER NOT NULL)");
        sql.execute("INSERT OR IGNORE INTO retention_schedule VALUES(1, (unixepoch()+86400)*1000)");
        try (var row = sql.executeQuery("SELECT next_run FROM retention_schedule WHERE id=1")) {
            row.next();
            nextRun = row.getLong(1);
        }
    }

    boolean due(long now) { return now >= nextRun; }

    void retryLater(long now) { nextRun = now + TimeUnit.MINUTES.toMillis(1); }

    /** Run on the store's writer. Commit a bounded page before giving queued ingest work another turn. */
    void sweep(Connection c, long now) throws SQLException {
        long detailCutoff = now - detailMs;
        long metricCutoff = now - metricMs;
        boolean more = prune(c, "sql_records", "instance_id,trace_id,ordinal", "ts", detailCutoff);
        if (!more) more = prune(c, "requests", "rowid", "ts", detailCutoff);
        more |= prune(c, "orphan_sql_records", "rowid", "ts", detailCutoff);
        more |= prune(c, "jvm_metrics", "rowid", "ts", metricCutoff);
        more |= prune(c, "endpoint_stats", "rowid", "ts", metricCutoff);
        more |= prune(c, "report_batches", "instance_id,start_time,seq", "received_at", Math.min(detailCutoff, metricCutoff));
        long next = now + TimeUnit.DAYS.toMillis(1);
        if (!more) {
            try (var save = c.prepareStatement("UPDATE retention_schedule SET next_run=? WHERE id=1")) {
                save.setLong(1, next);
                save.executeUpdate();
            }
            try (var vacuum = c.createStatement()) { vacuum.execute("PRAGMA incremental_vacuum(512)"); }
        }
        c.commit();
        if (!more) nextRun = next;
    }

    private static boolean prune(Connection c, String table, String key, String time, long cutoff) throws SQLException {
        String sql = "DELETE FROM " + table + " WHERE (" + key + ") IN (SELECT " + key + " FROM " + table
                + " WHERE " + time + " < ? ORDER BY " + time + " LIMIT " + PAGE + ")";
        try (var delete = c.prepareStatement(sql)) {
            delete.setLong(1, cutoff);
            return delete.executeUpdate() == PAGE;
        }
    }
}
