package io.jvmscope.server;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.jvmscope.proto.v1.*;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IngestLoadTest {
    @TempDir Path directory;
    private static final int CLIENTS_PER_APP = 8;
    private static final int CAPACITY = 16;
    private static final int BURST = 80;
    private static final String INSTANCE = "shared-instance";

    @Test @Timeout(90) void independentStoresCommitConcurrentlyAndRecoverFromBackpressure() throws Exception {
        int batches = Integer.getInteger("jvmscope.load.batches", 512);
        assertTrue(batches >= CLIENTS_PER_APP && batches <= 10000);
        var settings = new Settings("", "", "admin", Map.of("a", AppRegistry.hashHex("token-a"),
                "b", AppRegistry.hashHex("token-b")), directory, 0, CAPACITY, 1);
        try (var apps = new AppRegistry(settings); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var ingest = new GrpcIngest(apps, settings);
            ingest.start();
            var channel = ManagedChannelBuilder.forAddress("127.0.0.1", ingest.port()).usePlaintext().build();
            try {
                var a = stub(channel, "token-a");
                var b = stub(channel, "token-b");
                register(a);
                register(b);
                report(a, batch("a", 0));
                report(b, batch("b", 0));
                measure(workers, a, b, batches);
                verifyRows("a", batches + 1);
                verifyRows("b", batches + 1);
                verifyBackpressure(workers, a, b, batches + 1);
                verifyRows("a", batches + 1 + BURST);
                verifyRows("b", batches + 2);
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
                ingest.stop();
            }
        }
    }

    private static void measure(ExecutorService workers, AgentServiceGrpc.AgentServiceBlockingStub a,
                                AgentServiceGrpc.AgentServiceBlockingStub b, int batches) throws Exception {
        var start = new CountDownLatch(1);
        var tasks = new ArrayList<Future<?>>();
        long[] ackNanos = new long[2 * batches];
        for (int app = 0; app < 2; app++) {
            var stub = app == 0 ? a : b;
            String tenant = app == 0 ? "a" : "b";
            int offset = app * batches;
            for (int client = 0; client < CLIENTS_PER_APP; client++) {
                int first = client;
                tasks.add(workers.submit(() -> {
                    start.await();
                    for (int i = first; i < batches; i += CLIENTS_PER_APP) {
                        var message = batch(tenant, i + 1);
                        long tick = System.nanoTime();
                        report(stub, message);
                        ackNanos[offset + i] = System.nanoTime() - tick;
                    }
                    return null;
                }));
            }
        }
        long begin = System.nanoTime();
        start.countDown();
        for (var task : tasks) task.get(70, TimeUnit.SECONDS);
        double seconds = (System.nanoTime() - begin) / 1e9;
        Arrays.sort(ackNanos);
        System.out.printf(Locale.ROOT, "ingest steady: %d committed batches / %.3f s = %.1f batches/s, RPC p95 %.2f ms%n",
                ackNanos.length, seconds, ackNanos.length / seconds, ackNanos[(int) Math.ceil(ackNanos.length * .95) - 1] / 1e6);
    }

    private void verifyBackpressure(ExecutorService workers, AgentServiceGrpc.AgentServiceBlockingStub a,
                                    AgentServiceGrpc.AgentServiceBlockingStub b, int first) throws Exception {
        var start = new CountDownLatch(1);
        var queueFull = new CountDownLatch(1);
        var results = new ArrayList<Future<Boolean>>();
        var messages = new ArrayList<ReportBatch>(BURST);
        for (int i = 0; i < BURST; i++) messages.add(batch("a", first + i));
        try (var lock = DriverManager.getConnection(url("a")); var sql = lock.createStatement()) {
            sql.execute("BEGIN IMMEDIATE");
            for (var message : messages) {
                results.add(workers.submit(() -> {
                    start.await();
                    try {
                        report(a, message);
                        return true;
                    } catch (StatusRuntimeException failure) {
                        if (failure.getStatus().getCode() != Status.Code.RESOURCE_EXHAUSTED) throw failure;
                        queueFull.countDown();
                        return false;
                    }
                }));
            }
            start.countDown();
            assertTrue(queueFull.await(4, TimeUnit.SECONDS), "expected backpressure before the SQLite busy timeout");
            report(b, batch("b", first)); // B must commit while A still has its write lock.
            sql.execute("ROLLBACK");
        }
        int rejected = 0;
        for (var result : results) if (!result.get(10, TimeUnit.SECONDS)) rejected++;
        assertTrue(rejected > 0 && rejected < BURST);
        // Replay even the acknowledged batches to simulate a lost ack at the sender.
        for (var message : messages) report(a, message);
        System.out.printf("ingest recovery: %d/%d RPCs returned RESOURCE_EXHAUSTED, replayed %d batches%n",
                rejected, BURST, BURST);
    }

    private String url(String app) { return "jdbc:sqlite:" + directory.resolve("apps").resolve(app + ".db"); }

    private void verifyRows(String app, int expected) throws Exception {
        try (var conn = DriverManager.getConnection(url(app)); var sql = conn.createStatement()) {
            for (String table : List.of("report_batches", "jvm_metrics", "endpoint_stats", "requests", "sql_records")) {
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    assertTrue(rows.next());
                    assertEquals(expected, rows.getInt(1), app + "/" + table);
                }
            }
            try (var routes = sql.executeQuery("SELECT DISTINCT route FROM requests")) {
                assertTrue(routes.next());
                assertEquals("/" + app, routes.getString(1));
                assertFalse(routes.next(), "another application's data reached this file");
            }
        }
    }

    private static AgentServiceGrpc.AgentServiceBlockingStub stub(ManagedChannel channel, String token) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return AgentServiceGrpc.newBlockingStub(channel).withCompression("gzip")
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static void register(AgentServiceGrpc.AgentServiceBlockingStub stub) {
        var request = RegisterRequest.newBuilder().setInstance(Instance.newBuilder()
                .setInstanceId(INSTANCE).setStartTimeMs(123).setAppName("untrusted")).build();
        assertTrue(stub.withDeadlineAfter(10, TimeUnit.SECONDS).register(request).getAccepted());
    }

    private static void report(AgentServiceGrpc.AgentServiceBlockingStub stub, ReportBatch batch) {
        assertTrue(stub.withDeadlineAfter(10, TimeUnit.SECONDS).report(batch).getAccepted());
    }

    private static ReportBatch batch(String app, int seq) {
        long ts = System.currentTimeMillis();
        String route = "/" + app;
        return ReportBatch.newBuilder().setInstanceId(INSTANCE).setSeq(seq)
                .setWindowStartMs(ts - 1000).setWindowEndMs(ts)
                .setJvm(JvmMetrics.newBuilder().setTimestampMs(ts))
                .addEndpoints(EndpointStat.newBuilder().setHttpMethod("GET").setRoute(route).setCount(1)
                        .setSumMs(1).setMinMs(1).setMaxMs(1).addAllBuckets(List.of(1,0,0,0,0,0,0,0,0,0,0,0,0)))
                .addRequests(RequestRecord.newBuilder().setTraceId(seq).setStartTimeMs(ts).setHttpMethod("GET")
                        .setStatus(200).setUri(route).setRoute(route).setDurationMs(1)
                        .addSqls(SqlRecord.newBuilder().setDbType("mysql").setSqlTemplate("select ?").setSql("select ?")))
                .build();
    }
}
