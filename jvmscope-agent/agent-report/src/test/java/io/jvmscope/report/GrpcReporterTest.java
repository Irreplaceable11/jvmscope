package io.jvmscope.report;

import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.okhttp.OkHttpServerBuilder;
import io.grpc.stub.StreamObserver;
import io.jvmscope.proto.v1.*;
import org.junit.Test;
import java.net.InetSocketAddress;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public class GrpcReporterTest {
    @Test(timeout = 30000)
    public void retriesSameBatchAndKeepsHeartbeatsWhenDisabled() throws Exception {
        verifyReporting(true);
    }

    @Test(timeout = 30000)
    public void localDisableSurvivesRegistration() throws Exception {
        verifyReporting(false);
    }

    private void verifyReporting(boolean locallyEnabled) throws Exception {
        LinkedBlockingQueue<ReportBatch> reports = new LinkedBlockingQueue<>();
        AtomicBoolean reject = new AtomicBoolean(true);
        AtomicLong applied = new AtomicLong();
        AtomicBoolean enabledAtRegistration = new AtomicBoolean(!locallyEnabled);
        AgentConfig active = AgentConfig.newBuilder().setVersion(1).setReportIntervalSec(1).setEnabled(true).build();
        AgentConfig disabled = active.toBuilder().setVersion(2).setEnabled(false).build();
        AgentServiceGrpc.AgentServiceImplBase service = new AgentServiceGrpc.AgentServiceImplBase() {
            @Override
            public void register(RegisterRequest request, StreamObserver<RegisterResponse> reply) {
                reply.onNext(RegisterResponse.newBuilder().setAccepted(true).setConfig(active).build());
                reply.onCompleted();
            }

            @Override
            public void report(ReportBatch request, StreamObserver<ReportAck> reply) {
                reports.add(request);
                if (reject.getAndSet(false)) {
                    reply.onError(Status.UNAVAILABLE.asRuntimeException());
                } else {
                    reply.onNext(ReportAck.newBuilder().setAccepted(true).setConfig(disabled).build());
                    reply.onCompleted();
                }
            }
        };
        Server server = OkHttpServerBuilder.forPort(new InetSocketAddress("127.0.0.1", 0),
                InsecureServerCredentials.create()).addService(service).build().start();
        long readyMs = System.currentTimeMillis();
        long readyNanos = System.nanoTime();
        try (GrpcReporter reporter = GrpcReporter.start("127.0.0.1:" + server.getPort(), "demo", "secret",
                "test-instance", false, locallyEnabled, config -> {
                    if (config.getVersion() == 1) enabledAtRegistration.set(config.getEnabled());
                    applied.set(config.getVersion());
                }, batch -> {}, readyMs, readyNanos)) {
            ReportBatch first = reports.poll(10, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals(readyMs, first.getWindowStartMs());
            assertTrue(first.getWindowEndMs() - readyMs >= 990);
            assertEquals("test-instance", first.getInstanceId());
            assertEquals(locallyEnabled, first.hasJvm());
            assertEquals(locallyEnabled, enabledAtRegistration.get());
            if (locallyEnabled) {
                assertTrue(first.getJvm().hasHeap());
                assertTrue(first.getJvm().getThreads().getLive() > 0);
            }
            assertEquals(first, reports.poll(10, TimeUnit.SECONDS));
            ReportBatch heartbeat;
            do {
                heartbeat = reports.poll(5, TimeUnit.SECONDS);
                assertNotNull(heartbeat);
            } while (heartbeat.getAppliedConfigVersion() < 2);
            assertFalse(heartbeat.hasJvm());
            assertEquals(2L, applied.get());
        } finally {
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }
}
