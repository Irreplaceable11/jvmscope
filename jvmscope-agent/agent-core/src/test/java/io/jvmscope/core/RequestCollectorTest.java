package io.jvmscope.core;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.*;
import io.jvmscope.proto.v1.*;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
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

    @Test public void overlappingSqlOnTwoWorkersSharesOneBoundedRequest() throws Exception {
        for (int limit : new int[]{2, 1}) {
            collector.config = collector.config.toBuilder().setRequestSampleRate(1).setMaxSqlPerRequest(limit).build();
            Spy.Scope request = collector.enter(entry, this);
            CyclicBarrier bothInDriver = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<Void> sql = () -> {
                    Spy.Scope outer = collector.sqlEnter(db, this, null, false);
                    assertNotNull(outer);
                    assertNull(collector.sqlEnter(db, this, null, false));
                    bothInDriver.await(5, TimeUnit.SECONDS);
                    outer.finish(this, 1, null);
                    return null;
                };
                Callable<?> bound = (Callable<?>) collector.wrap(sql, Callable.class);
                Future<?> a = pool.submit(bound);
                Future<?> b = pool.submit(bound);
                a.get(10, TimeUnit.SECONDS);
                b.get(10, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                request.finish(this, this, null);
            }
            ReportBatch.Builder batch = ReportBatch.newBuilder();
            collector.window.drain(batch);
            assertEquals(limit, batch.getRequests(0).getSqlsCount());
            assertEquals(2 - limit, batch.getRequests(0).getSqlOverflow());
        }
    }

    @Test public void closedTaskMasksNewRequestAndRestoresItAfterFailure() {
        collector.config = collector.config.toBuilder().setRequestSampleRate(1).build();
        Spy.Scope first = collector.enter(entry, this);
        Runnable late = (Runnable) collector.wrap((Runnable) () -> {
            assertNull(collector.sqlEnter(db, this, null, false));
            throw new IllegalStateException("business failure");
        }, Runnable.class);
        Spy.Scope running = collector.sqlEnter(db, this, null, false);
        first.finish(this, this, null);
        running.finish(this, 99, null);

        Spy.Scope second = collector.enter(entry, this);
        assertEquals("business failure", assertThrows(IllegalStateException.class, late::run).getMessage());
        collector.sqlEnter(db, this, null, false).finish(this, 2, null);
        second.finish(this, this, null);
        assertNull(collector.sqlEnter(db, this, null, false));
        ReportBatch.Builder batch = ReportBatch.newBuilder();
        collector.window.drain(batch);
        assertEquals(0, batch.getRequests(0).getSqlsCount());
        assertEquals(1, batch.getRequests(1).getSqlsCount());
        assertEquals(2, batch.getRequests(1).getSqls(0).getAffectedRows());
    }

    @Test public void methodOnWorkerStopsAtRequestCloseAndItsLateTasksCannotJoinAnotherRequest() throws Exception {
        collector.config = collector.config.toBuilder().setTraceMethods(true).setRequestSampleRate(1).build();
        Spy.Scope request = collector.enter(entry, this);
        Spy.MethodScope controller = collector.methodEnter("test.Controller.run", "()V");
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Callable<Void> task = () -> {
                Spy.MethodScope worker = collector.methodEnter("test.Service.worker", "()V");
                started.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                worker.finish(false);
                assertNull(collector.methodEnter("test.Service.late", "()V"));
                return null;
            };
            Future<?> future = pool.submit((Callable<?>) collector.wrap(task, Callable.class));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Runnable late = (Runnable) collector.wrap((Runnable) () ->
                    assertNull(collector.methodEnter("test.Service.late", "()V")), Runnable.class);
            controller.finish(false);
            request.finish(this, this, null);
            release.countDown();
            future.get(5, TimeUnit.SECONDS);
            Spy.Scope next = collector.enter(entry, this);
            late.run();
            collector.methodEnter("test.Controller.next", "()V").finish(false);
            next.finish(this, this, null);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        ReportBatch.Builder batch = ReportBatch.newBuilder();
        collector.window.drain(batch);
        MethodTrace first = batch.getRequests(0).getMethodTrace();
        assertEquals(2, first.getCallsCount());
        assertTrue(first.getCalls(1).getIncomplete());
        assertEquals(1, first.getCalls(1).getParentId());
        assertEquals(1, batch.getRequests(1).getMethodTrace().getCallsCount());
        assertEquals(0, batch.getRequests(1).getMethodTrace().getCalls(0).getParentId());
    }

    @Test public void failingSqlDescriptionReleasesTheOnlySlot() {
        collector.config = collector.config.toBuilder().setRequestSampleRate(1).setMaxSqlPerRequest(1).build();
        Spy.Scope request = collector.enter(entry, this);
        DbPlugin broken = new DbPlugin() {
            public String id() { return "broken"; }
            public List<InstrumentationPoint> points() { return Collections.emptyList(); }
            public SqlRecord.Builder describe(Object stmt, String sql, boolean real, int max, boolean batch) {
                throw new IllegalStateException();
            }
        };
        assertThrows(IllegalStateException.class, () -> collector.sqlEnter(broken, this, null, false));
        collector.sqlEnter(db, this, null, false).finish(this, 7, null);
        request.finish(this, this, null);
        ReportBatch.Builder batch = ReportBatch.newBuilder();
        collector.window.drain(batch);
        assertEquals(7, batch.getRequests(0).getSqls(0).getAffectedRows());
        assertEquals(0, batch.getRequests(0).getSqlOverflow());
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
