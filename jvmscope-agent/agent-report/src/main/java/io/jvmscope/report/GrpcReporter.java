package io.jvmscope.report;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.TlsChannelCredentials;
import io.grpc.okhttp.OkHttpChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.jvmscope.proto.v1.*;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class GrpcReporter implements AutoCloseable {
    private static final int PENDING_LIMIT = 30;
    private static final int DEADLINE_SECONDS = 5;
    private final ArrayDeque<ReportBatch> pending = new ArrayDeque<>();
    private static final int PENDING_BYTES = 12 * 1024 * 1024;
    private int pendingBytes;
    private final Consumer<AgentConfig> onConfig;
    private final Consumer<ReportBatch.Builder> drain;
    private final boolean locallyEnabled;
    private final Object samplingTimer = new Object();
    private volatile AgentConfig config;
    private final Thread sender;
    private volatile boolean closed;

    private GrpcReporter(OkHttpChannelBuilder transport, String app, String token, String instanceId, boolean enabled,
                         Consumer<AgentConfig> onConfig, Consumer<ReportBatch.Builder> drain, long readyMs, long readyNanos) {
        this.onConfig = onConfig;
        this.drain = drain;
        this.locallyEnabled = enabled;
        this.config = AgentConfig.newBuilder().setEnabled(enabled).setReportIntervalSec(10).build();
        sender = daemon("jvmscope-report", () -> run(transport, app, token, instanceId, readyMs, readyNanos));
    }

    public static GrpcReporter start(String server, String app, String token, String instanceId, boolean tls, boolean enabled,
                                     Consumer<AgentConfig> onConfig) {
        return start(server, app, token, instanceId, tls, enabled, onConfig, batch -> {});
    }

    public static GrpcReporter start(String server, String app, String token, String instanceId, boolean tls, boolean enabled,
                                     Consumer<AgentConfig> onConfig, Consumer<ReportBatch.Builder> drain) {
        return start(server, app, token, instanceId, tls, enabled, onConfig, drain, System.currentTimeMillis(), System.nanoTime());
    }

    public static GrpcReporter start(String server, String app, String token, String instanceId, boolean tls, boolean enabled,
                                     Consumer<AgentConfig> onConfig, Consumer<ReportBatch.Builder> drain, long readyMs, long readyNanos) {
        return start(server, app, token, instanceId, tls, null, enabled, onConfig, drain, readyMs, readyNanos);
    }

    public static GrpcReporter start(String server, String app, String token, String instanceId, boolean tls, String tlsCa,
                                     boolean enabled, Consumer<AgentConfig> onConfig, Consumer<ReportBatch.Builder> drain,
                                     long readyMs, long readyNanos) {
        OkHttpChannelBuilder transport;
        if (tlsCa != null && !tlsCa.isEmpty()) {
            if (!tls) throw new IllegalArgumentException("tls_ca requires tls=true");
            try {
                transport = OkHttpChannelBuilder.forTarget(server,
                        TlsChannelCredentials.newBuilder().trustManager(new File(tlsCa)).build());
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot load tls_ca certificate", e);
            }
        } else {
            transport = OkHttpChannelBuilder.forTarget(server);
            if (tls) transport.useTransportSecurity();
            else transport.usePlaintext();
        }
        GrpcReporter reporter = new GrpcReporter(transport, app, token, instanceId, enabled, onConfig, drain, readyMs, readyNanos);
        reporter.sender.start();
        return reporter;
    }

    private static Thread daemon(String name, Runnable task) {
        Thread worker = new Thread(task, name);
        worker.setContextClassLoader(GrpcReporter.class.getClassLoader());
        worker.setDaemon(true);
        return worker;
    }

    private void run(OkHttpChannelBuilder transport, String app, String token, String instanceId, long readyMs, long readyNanos) {
        ManagedChannel channel = null;
        Thread sampler = null;
        try {
            Instance instance = identify(app, instanceId);
            channel = transport.build();
            Metadata headers = new Metadata();
            headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
            AgentServiceGrpc.AgentServiceBlockingStub stub = AgentServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)).withCompression("gzip");
            sampler = daemon("jvmscope-jvm", () -> collect(instance.getInstanceId(), readyMs, readyNanos));
            sampler.start();
            send(stub, instance);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError failure) {
            System.err.println("[jvmscope] reporter stopped: " + failure.getClass().getSimpleName());
        } finally {
            closed = true;
            if (sampler != null) sampler.interrupt();
            if (channel != null) channel.shutdownNow();
        }
    }

    private void send(AgentServiceGrpc.AgentServiceBlockingStub stub, Instance instance) throws InterruptedException {
        RegisterRequest registration = RegisterRequest.newBuilder().setInstance(instance).build();
        boolean registered = false;
        int backoffSeconds = 1;
        while (!closed) {
            try {
                if (!registered) {
                    RegisterResponse reply = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS).register(registration);
                    if (!reply.getAccepted()) throw new IllegalStateException("registration rejected");
                    if (reply.hasConfig()) apply(reply.getConfig());
                    registered = true;
                }
                ReportBatch batch;
                synchronized (pending) {
                    while (!closed && pending.isEmpty()) pending.wait();
                    if (closed) return;
                    batch = pending.getFirst();
                }
                ReportAck reply = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS).report(batch);
                if (!reply.getAccepted()) throw new IllegalStateException("batch rejected");
                if (reply.hasConfig()) apply(reply.getConfig());
                synchronized (pending) {
                    // A long RPC may outlive the head when the bounded queue evicts it.
                    if (pending.peekFirst() == batch) pendingBytes -= pending.removeFirst().getSerializedSize();
                }
                backoffSeconds = 1;
            } catch (RuntimeException failure) {
                if (closed) return;
                if (backoffSeconds == 1 || backoffSeconds == 60) {
                    System.err.println("[jvmscope] report retry: " + failure.getClass().getSimpleName());
                }
                registered = false;
                int delay = backoffSeconds * 1000;
                Thread.sleep(ThreadLocalRandom.current().nextInt(delay / 2, delay + 1));
                backoffSeconds = Math.min(60, backoffSeconds * 2);
            }
        }
    }

    private void apply(AgentConfig updated) {
        if (Long.compareUnsigned(updated.getVersion(), config.getVersion()) <= 0) return;
        if (!locallyEnabled && updated.getEnabled()) updated = updated.toBuilder().setEnabled(false).build();
        onConfig.accept(updated);
        synchronized (samplingTimer) {
            config = updated;
            samplingTimer.notifyAll();
        }
    }

    private void collect(String instanceId, long windowStart, long tick) {
        JvmCollector collector = new JvmCollector();
        long seq = windowStart;
        try {
            while (!closed) {
                synchronized (samplingTimer) {
                    while (!closed) {
                        long interval = TimeUnit.SECONDS.toNanos(Math.max(1, config.getReportIntervalSec()));
                        long remaining = interval - (System.nanoTime() - tick);
                        if (remaining <= 0) break;
                        TimeUnit.NANOSECONDS.timedWait(samplingTimer, remaining);
                    }
                    if (closed) return;
                }
                tick = System.nanoTime();
                AgentConfig current = config;
                long end = System.currentTimeMillis();
                ReportBatch.Builder batch = ReportBatch.newBuilder().setInstanceId(instanceId)
                        .setSeq(++seq).setWindowStartMs(windowStart).setWindowEndMs(end)
                        .setAppliedConfigVersion(current.getVersion());
                if (current.getEnabled()) {
                    try {
                        batch.setJvm(collector.sample());
                    } catch (RuntimeException ignored) {
                        // Restricted MXBeans must not stop heartbeats or configuration delivery.
                    }
                }
                drain.accept(batch);
                synchronized (pending) {
                    int size = batch.build().getSerializedSize();
                    while (!pending.isEmpty() && (pending.size() == PENDING_LIMIT || pendingBytes + size + 8 > PENDING_BYTES)) {
                        ReportBatch lost = pending.removeFirst();
                        pendingBytes -= lost.getSerializedSize();
                        batch.setDroppedByQueue((int) Math.min(Integer.MAX_VALUE,
                                1L + batch.getDroppedByQueue() + lost.getDroppedByQueue()));
                    }
                    ReportBatch ready = batch.build();
                    pending.addLast(ready);
                    pendingBytes += ready.getSerializedSize();
                    pending.notifyAll();
                }
                windowStart = end;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Instance identify(String app, String id) {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException ignored) {
            host = "unknown";
        }
        String runtimeName = runtime.getName();
        String pidPart = runtimeName.split("@", 2)[0];
        int pid;
        try {
            pid = Integer.parseInt(pidPart);
        } catch (NumberFormatException ignored) {
            pid = 0;
        }
        Instance.Builder result = Instance.newBuilder().setAppName(app).setHost(host).setPid(pid)
                .setInstanceId(id == null || id.isEmpty() ? host + ":" + pidPart : id)
                .setJvmVendor(runtime.getVmVendor()).setJvmVersion(System.getProperty("java.version"))
                .setAgentVersion("0.1.0-SNAPSHOT").setStartTimeMs(runtime.getStartTime());
        // Launcher arguments and system property values can contain credentials.
        for (String arg : runtime.getInputArguments()) {
            if (arg.startsWith("-Xmx") || arg.startsWith("-Xms") || arg.startsWith("-Xss")
                    || arg.matches("-XX:[+-][A-Za-z0-9]+")) result.addJvmArgs(arg);
        }
        return result.build();
    }

    @Override
    public void close() {
        closed = true;
        sender.interrupt();
        synchronized (pending) {
            pending.notifyAll();
        }
    }
}
