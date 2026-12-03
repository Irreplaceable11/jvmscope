package io.jvmscope.server;

import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.jvmscope.proto.v1.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IngestTest {
    @TempDir Path directory;

    @Test void orphanSqlUpgradesAnExistingDatabaseAndCombinesWithRequestSql() throws Exception {
        var database = Files.createDirectories(directory.resolve("apps")).resolve("demo.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var ddl = connection.createStatement()) {
            ddl.execute("""
                    CREATE TABLE sql_records (
                      instance_id TEXT NOT NULL, trace_id INTEGER NOT NULL, ordinal INTEGER NOT NULL, ts INTEGER NOT NULL,
                      db_type TEXT NOT NULL, template TEXT NOT NULL, duration_ms REAL NOT NULL,
                      PRIMARY KEY(instance_id,trace_id,ordinal)) WITHOUT ROWID""");
            ddl.execute("INSERT INTO sql_records VALUES('old',1,0,199,'mysql','select ?',12)");
        }
        var settings = new Settings("admin", Map.of("demo", AppRegistry.hashHex("token")), directory, 0, 16, 10);
        var statement = SqlRecord.newBuilder().setSqlTemplate("select ?").setSql("select 42")
                .setDbType("mysql").setDurationMs(1500).build();
        var batch = ReportBatch.newBuilder().setInstanceId("worker").setSeq(1)
                .setWindowStartMs(100).setWindowEndMs(200).addOrphanSqls(statement).build();
        assertTrue(TraceStorage.valid(batch));
        assertFalse(TraceStorage.valid(batch.toBuilder().addAllOrphanSqls(Collections.nCopies(200,statement)).build()));
        assertFalse(TraceStorage.valid(batch.toBuilder().addOrphanSqls(statement.toBuilder().setDurationMs(Double.NaN)).build()));
        try (var apps = new AppRegistry(settings)) {
            var app = apps.get("demo");
            assertFalse(app.config().getCaptureOrphanSql());
            assertTrue(app.updateConfig(Map.of("captureOrphanSql",true)).getCaptureOrphanSql());
            app.register(Instance.newBuilder().setInstanceId("worker").setStartTimeMs(10).build()).get(5,TimeUnit.SECONDS);
            app.report(batch).get(5,TimeUnit.SECONDS);
        }
        try (var apps = new AppRegistry(settings)) {
            var app = apps.get("demo");
            assertTrue(app.config().getCaptureOrphanSql());
            app.report(batch).get(5,TimeUnit.SECONDS);
            var api = new JvmApi(apps);
            assertTrue(api.requests("demo","Bearer admin",0L,1000L,null,null,0,"",1,50,null).isEmpty());
            assertTrue(api.endpoints("demo","Bearer admin",0L,1000L).isEmpty());
            assertEquals(List.of(new TraceQuery.SlowSql("mysql","select ?",2,756,1500)),
                    api.slowSql("demo","Bearer admin",0L,1000L,10));
            assertEquals(List.of(new TraceQuery.SlowSql("mysql","select ?",1,12,12)),
                    api.slowSql("demo","Bearer admin",0L,199L,10));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT payload FROM orphan_sql_records")) {
                assertTrue(rows.next());
                assertEquals(statement,SqlRecord.parseFrom(rows.getBytes(1)));
                assertFalse(rows.next());
            }
        }
    }

    @Test void reportIsDurableDeduplicatedAndRoutedByCredential() throws Exception {
        var settings = new Settings("admin", Map.of("one", AppRegistry.hashHex("first"),
                "two", AppRegistry.hashHex("second")), directory, 0, 16, 10);
        var instance = Instance.newBuilder().setInstanceId("host:12").setAppName("two").setStartTimeMs(20).build();
        var batch = ReportBatch.newBuilder().setInstanceId(instance.getInstanceId()).setSeq(1)
                .setWindowStartMs(100).setWindowEndMs(200)
                .addEndpoints(EndpointStat.newBuilder().setHttpMethod("GET").setRoute("/users/{id}")
                        .setCount(2).setClientErrorCount(1).setSumMs(16).setMinMs(6).setMaxMs(10)
                        .addAllBuckets(List.of(0,0,2,0,0,0,0,0,0,0,0,0,0)))
                .addRequests(RequestRecord.newBuilder().setTraceId(-1L).setStartTimeMs(101).setDurationMs(10)
                        .setHttpMethod("GET").setRoute("/users/{id}").setUri("/users/98").setStatus(200)
                        .putPathParams("id","98").addSqls(SqlRecord.newBuilder().setDbType("postgresql")
                                .setSql("select 98").setSqlTemplate("select ?").setDurationMs(2).setOffsetMs(1)))
                .setJvm(JvmMetrics.newBuilder().setTimestampMs(200).setHeap(MemoryUsage.newBuilder().setUsed(32))).build();
        try (var apps = new AppRegistry(settings)) {
            var grpc = new GrpcIngest(apps, settings);
            grpc.start();
            var channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port()).usePlaintext().build();
            try {
                var stub = AgentServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
                assertEquals(Status.Code.UNAUTHENTICATED, assertThrows(StatusRuntimeException.class,
                        () -> stub.report(batch)).getStatus().getCode());
                var metadata = new Metadata();
                metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer first");
                var authed = stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
                assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class,
                        () -> authed.report(batch)).getStatus().getCode());
                assertTrue(authed.register(RegisterRequest.newBuilder().setInstance(instance).build()).getAccepted());
                var config = apps.get("one").updateConfig(Map.of("sqlMode", "REAL", "maskedKeys",List.of(),"requestSampleRate",1.0));
                assertEquals(2,config.getVersion());
                assertEquals(0,config.getMaskedKeysCount());
                var ack = authed.report(batch);
                assertTrue(ack.getAccepted());
                assertEquals(SqlMode.SQL_MODE_REAL, ack.getConfig().getSqlMode());
                assertFalse(authed.report(batch.toBuilder().setAppliedConfigVersion(2).build()).hasConfig());
                assertTrue(authed.report(batch).getAccepted());
                assertTrue(apps.get("two").instances(10).isEmpty());
                assertEquals(SqlMode.SQL_MODE_TEMPLATE, apps.get("two").config().getSqlMode());
                assertFalse(apps.isAdmin("Bearer first"));
                assertTrue(apps.isAdmin("Bearer admin"));
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
                grpc.stop();
            }
        }
        try (var reopened = new AppRegistry(settings)) {
            var rows = reopened.get("one").metrics("host:12", 0, 200, 10, 0, Set.of());
            assertEquals(1, rows.size());
            assertEquals(32L, rows.getFirst().get("heapUsed"));
            assertTrue(reopened.get("one").metrics("host:12", 201, 300, 10, 0, Set.of()).isEmpty());
            reopened.get("one").report(batch).get(5, TimeUnit.SECONDS);
            assertEquals(1, reopened.get("one").metrics("host:12", 0, 200, 10, 0, Set.of()).size());
            var app = reopened.get("one");
            assertEquals(2,app.config().getVersion());
            var queries = new JvmApi(reopened);
            var endpoints = queries.endpoints("one","Bearer admin",0L,1000L);
            assertEquals(1,endpoints.size());
            var endpoint = endpoints.getFirst().stats();
            assertEquals(2,endpoint.count());
            assertEquals(2.0,endpoint.qps());
            assertEquals(8.0,endpoint.avgMs());
            assertEquals(8.0,endpoint.p50());
            var requests = queries.requests("one","Bearer admin",0L,1000L,"/users/{id}",200,5,"98",1,10,null);
            assertEquals(1, requests.size());
            var detail = queries.detail("one","host:12",requests.getFirst().traceId(),"Bearer admin");
            assertEquals("18446744073709551615",detail.traceId());
            assertEquals("98",detail.pathParams().get("id"));
            assertEquals("select 98",detail.sqls().getFirst().sql());
            var slow = queries.slowSql("one","Bearer admin",0L,1000L,10);
            assertEquals(List.of(new TraceQuery.SlowSql("postgresql","select ?",1,2.0,2.0)),slow);
            assertTrue(queries.endpoints("two","Bearer admin",0L,1000L).isEmpty());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> app.updateConfig(Map.of("sqlMode","TYPO")));
        }
    }
}
