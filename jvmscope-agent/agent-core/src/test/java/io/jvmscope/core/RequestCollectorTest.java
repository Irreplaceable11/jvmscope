package io.jvmscope.core;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.*;
import io.jvmscope.proto.v1.*;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class RequestCollectorTest {
    private final RequestCollector collector = new RequestCollector();
    private final DbPlugin db = new DbPlugin() {
        public String id() { return "test"; }
        public List<InstrumentationPoint> points() { return Collections.emptyList(); }
        public SqlRecord.Builder describe(Object stmt, String sql, boolean real, int max, boolean batch) {
            return SqlRecord.newBuilder().setDbType(id()).setSqlTemplate("?").setSql(real ? "42" : "?");
        }
    };
    private final EntryPlugin entry = new EntryPlugin() {
        public String id() { return "test"; }
        public List<InstrumentationPoint> points() { return Collections.emptyList(); }
        public String method(Object req) { return "GET"; }
        public String uri(Object req) { return "/"; }
        public String route(Object req) { return "/"; }
        public boolean excluded(Object req, AgentConfig config) { return false; }
        public Object wrap(Object req, AgentConfig config) { return req; }
        public int status(Object resp) { return 200; }
        public void details(RequestRecord.Builder b, Object req, AgentConfig config) {}
    };

    @Test public void unsampledFailureRetainsOnlyOuterExecutionsAndReleasesContext() {
        collector.config = collector.config.toBuilder().setRequestSampleRate(0).setMaxSqlPerRequest(1).build();
        Spy.Scope request = collector.enter(entry, this);
        assertNull(collector.enter(entry, this));
        Spy.Scope first = collector.sqlEnter(db, this, null, false);
        assertNull(collector.sqlEnter(db, this, null, false));
        first.finish(this, 3, null);
        collector.sqlEnter(db, this, null, false).finish(this, null, null);
        request.finish(this, this, new IllegalStateException("query failed"));
        assertNull(collector.sqlEnter(db, this, null, false));
        ReportBatch.Builder b = ReportBatch.newBuilder();
        collector.window.drain(b);
        assertEquals(1, b.getEndpoints(0).getErrorCount());
        RequestRecord r = b.getRequests(0);
        assertEquals(1, r.getSqlOverflow());
        assertEquals(1, r.getSqlsCount());
        assertEquals(3, r.getSqls(0).getAffectedRows());
    }

    @Test public void slowOrphansRequireOptInAndHaveNoHttpRequest() {
        assertNull(collector.sqlEnter(db, this, null, false));
        collector.config = collector.config.toBuilder().setCaptureOrphanSql(true).setSlowThresholdMs(0)
                .setSqlMode(SqlMode.SQL_MODE_REAL).build();
        Spy.Scope first = collector.sqlEnter(db, this, null, false);
        assertNull(collector.sqlEnter(db, this, null, false));
        first.finish(this, null, null);
        collector.config = collector.config.toBuilder().setSlowThresholdMs(60000).build();
        collector.sqlEnter(db, this, null, false).finish(this, null, null);
        ReportBatch.Builder b = ReportBatch.newBuilder();
        collector.window.drain(b);
        assertEquals(0, b.getRequestsCount());
        assertEquals(1, b.getOrphanSqlsCount());
        assertEquals("42", b.getOrphanSqls(0).getSql());
    }

    @Test public void requestHooksDriveThrottlingAndKeepErrorsAndEndpointCounts() {
        RequestCollector adaptive = new RequestCollector(.000001);
        adaptive.config = adaptive.config.toBuilder().setRequestSampleRate(0).setSlowThresholdMs(60000).build();
        for (int i = 0; i < 16; i++) {
            Spy.Scope request = adaptive.enter(entry, this);
            adaptive.sqlEnter(db, this, null, false).finish(this, 1, null);
            request.finish(this, this, null);
        }
        adaptive.sampling.adjust();
        assertEquals(.5, adaptive.sampling.rate(1), 0);
        Spy.Scope request = adaptive.enter(entry, this);
        adaptive.sqlEnter(db, this, null, false).finish(this, 1, null);
        request.finish(this, this, new IllegalStateException("failed request"));
        ReportBatch.Builder batch = ReportBatch.newBuilder();
        adaptive.window.drain(batch);
        assertEquals(17, batch.getEndpoints(0).getCount());
        assertEquals(1, batch.getRequestsCount());
        assertEquals(1, batch.getRequests(0).getSqlsCount());
    }
}
