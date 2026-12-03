package io.jvmscope.server;

import io.jvmscope.proto.v1.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class QueryTest {
    @TempDir Path directory;

    @Test void methodTraceKeepsOldRecordsReadableAndRejectsInvalidCallTrees() {
        var req = RequestRecord.newBuilder();
        assertNull(new TraceQuery.Detail("web", req.build()).methodTrace());
        var call = MethodCall.newBuilder().setMethod("orders.Service.place").setJvmDescriptor("()V");
        var tree = MethodTrace.newBuilder().addCalls(call);
        req.setMethodTrace(tree);
        assertTrue(TraceStorage.valid(ReportBatch.newBuilder().addRequests(req).build()));
        req.setMethodTrace(tree.setCalls(0, call.setParentId(1)));
        assertFalse(TraceStorage.valid(ReportBatch.newBuilder().addRequests(req).build()));
        req.setMethodTrace(tree.setCalls(0, call.setParentId(0).setDurationMs(Double.NaN)));
        assertFalse(TraceStorage.valid(ReportBatch.newBuilder().addRequests(req).build()));
    }

    @Test void overviewMergesHistogramAndSumsAcrossInstancesAndUsesActualBucketDuration() throws Exception {
        try (var store = new AppStore(directory.resolve("metrics.db"), 16, 1)) {
            register(store,"web1",1);
            register(store,"web2",1);
            store.report(batch("web1",1,1000).addEndpoints(stat("/fast",9,1,0)).build()).join();
            store.report(batch("web2",1,1500).addEndpoints(stat("/slow",1,100,5).setErrorCount(1)).build()).join();
            var overview = store.read(c -> TraceQuery.overview(c,0,1500,1000));
            var s = overview.summary();
            assertEquals(10,s.count());
            assertEquals(10.9,s.avgMs(),0.0001);
            assertEquals(10/1.5,s.qps(),0.0001);
            assertEquals(0.1,s.errorRate());
            assertEquals(1,s.p50());
            assertEquals(75,s.p95(),0.0001);
            assertEquals("/slow",overview.topSlow().getFirst().route());
            assertEquals(2,overview.trend().size());
            assertEquals(0,overview.trend().getFirst().timestampMs());
            assertEquals(9,overview.trend().getFirst().stats().qps());
            assertEquals(2,overview.trend().getLast().stats().qps());
            var filtered = store.read(c -> TraceQuery.trend(c,0,1500,1000,"GET","/slow"));
            assertEquals(List.of(1000L), filtered.stream().map(TraceQuery.TrendPoint::timestampMs).toList());
            var json = new ObjectMapper().valueToTree(overview);
            assertEquals(9,json.at("/trend/0/qps").doubleValue());
            assertEquals(100,json.at("/topSlow/0/avgMs").doubleValue());
            var empty = store.read(c -> TraceQuery.overview(c,1501,2000,1000));
            assertEquals(0,empty.summary().p99());
            assertTrue(empty.topSlow().isEmpty());
        }
    }

    @Test void sqlSamplesLinkRequestOrOrphanAndPreserveMethodFilters() throws Exception {
        var statement = SqlRecord.newBuilder().setDbType("mysql").setSqlTemplate("select ?").setSql("select 12")
                .setDbTarget("db:3306/demo").setDurationMs(15);
        var request = RequestRecord.newBuilder().setStartTimeMs(100).setDurationMs(30).setTraceId(-1)
                .setRoute("/users").setHttpMethod("GET").addSqls(statement);
        try (var store = new AppStore(directory.resolve("sql.db"),16,1)) {
            register(store,"web",1);
            store.report(batch("web",1,200).addRequests(request)
                    .addRequests(request.clone().setTraceId(5).setHttpMethod("POST").clearSqls())
                    .addOrphanSqls(statement.clone().setSql("select 16").setDurationMs(20)).build()).join();
            var rows = store.read(c -> TraceQuery.samples(c,0,200,"mysql","select ?",10));
            assertEquals(2,rows.size());
            assertNull(rows.getFirst().traceId());
            assertEquals("select 16",rows.getFirst().sql());
            assertEquals("18446744073709551615",rows.getLast().traceId());
            assertEquals("select 12",rows.getLast().sql());
            assertEquals("db:3306/demo",rows.getLast().dbTarget());
            var filtered = store.read(c -> TraceQuery.requests(c,0,200,"/users","GET",null,0,"",10,1));
            assertEquals(1,filtered.size());
            assertEquals(rows.getLast().traceId(), filtered.getFirst().traceId());
        }
    }

    @Test void jvmRatesUseCounterDifferencesAndResetOnRestart() throws Exception {
        try (var store = new AppStore(directory.resolve("jvm.db"),16,1)) {
            register(store,"web",100);
            store.report(batch("web",1,1000).setJvm(jvm(1000,12,40)).build()).join();
            store.report(batch("web",2,2000).setJvm(jvm(2000,14,46)).build()).join();
            register(store,"web",2200);
            store.report(batch("web",1,3000).setJvm(jvm(3000,20,70)).build()).join();
            store.report(batch("web",2,4000).setJvm(jvm(4000,19,90)).build()).join();
            var rows = store.metrics("web",0,4000,20,0,JvmQuery.fields("gc,heapUsed"));
            assertEquals(4,rows.size());
            assertEquals(Set.of("timestampMs","gcTimeMsPerSec","gcCountPerSec","gcs","heapUsed"),rows.getFirst().keySet());
            assertNull(rows.getFirst().get("gcCountPerSec"));
            assertEquals(2.0,rows.get(1).get("gcCountPerSec"));
            assertEquals(6.0,rows.get(1).get("gcTimeMsPerSec"));
            assertNull(rows.get(2).get("gcCountPerSec"));
            assertNull(rows.get(3).get("gcCountPerSec"));
            var sampled = store.metrics("web",0,4000,2,2000,Set.of());
            assertEquals(List.of(2000L,4000L),sampled.stream().map(p -> p.get("timestampMs")).toList());
        }
    }

    private static EndpointStat.Builder stat(String route, int count, double duration, int bucket) {
        var buckets = new ArrayList<>(Collections.nCopies(TraceStorage.BUCKETS.length,0));
        buckets.set(bucket,count);
        return EndpointStat.newBuilder().setHttpMethod("GET").setRoute(route).setCount(count)
                .setMinMs(duration).setMaxMs(duration).setSumMs(count*duration).addAllBuckets(buckets);
    }

    private static void register(AppStore store, String id, long start) {
        store.register(Instance.newBuilder().setInstanceId(id).setStartTimeMs(start).build()).join();
    }

    private static ReportBatch.Builder batch(String id, long seq, long ts) {
        return ReportBatch.newBuilder().setInstanceId(id).setSeq(seq).setWindowStartMs(ts-1).setWindowEndMs(ts);
    }

    private static JvmMetrics jvm(long ts, long count, long duration) {
        return JvmMetrics.newBuilder().setTimestampMs(ts)
                .addGcs(GcStat.newBuilder().setName("young").setCollectionCount(count).setCollectionTimeMs(duration)).build();
    }
}
