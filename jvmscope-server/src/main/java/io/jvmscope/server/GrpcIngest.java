package io.jvmscope.server;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.jvmscope.proto.v1.*;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

@Component
final class GrpcIngest extends AgentServiceGrpc.AgentServiceImplBase implements SmartLifecycle {
    private static final Context.Key<AppStore> APP = Context.key("jvmscope-app");
    private static final Metadata.Key<String> AUTH = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private final AppRegistry apps;
    private final Settings settings;
    private volatile Server server;

    GrpcIngest(AppRegistry apps, Settings settings) {
        this.apps = apps;
        this.settings = settings;
    }

    @Override public void start() {
        var auth = new ServerInterceptor() {
            @Override public <R, S> ServerCall.Listener<R> interceptCall(ServerCall<R, S> call, Metadata headers,
                                                                         ServerCallHandler<R, S> next) {
                var app = apps.authenticate(headers.get(AUTH));
                if (app == null) {
                    call.close(Status.UNAUTHENTICATED, new Metadata());
                    return new ServerCall.Listener<>() {};
                }
                return Contexts.interceptCall(Context.current().withValue(APP, app), call, headers, next);
            }
        };
        try {
            var builder = ServerBuilder.forPort(settings.grpcPort()).maxInboundMessageSize(4 * 1024 * 1024);
            var tls = settings.hardening();
            if (!tls.grpcTlsCert().isEmpty())
                builder.useTransportSecurity(new File(tls.grpcTlsCert()), new File(tls.grpcTlsKey()));
            server = builder.intercept(auth).addService(this).build().start();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start gRPC listener", e);
        }
    }

    @Override public void register(RegisterRequest request, StreamObserver<RegisterResponse> response) {
        var instance = request.getInstance();
        if (!validId(instance.getInstanceId()) || instance.getHost().length() > 255
                || instance.getJvmVersion().length() > 256 || instance.getAgentVersion().length() > 128
                || instance.getStartTimeMs() < 0 || request.getSerializedSize() > 65536) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("Invalid instance").asRuntimeException());
            return;
        }
        var app = APP.get();
        reply(app.register(instance), RegisterResponse.newBuilder().setAccepted(true).setConfig(app.config()).build(), response);
    }

    @Override public void report(ReportBatch request, StreamObserver<ReportAck> response) {
        if (!validId(request.getInstanceId()) || request.getWindowEndMs() < request.getWindowStartMs()
                || request.getWindowStartMs() < 0 || (request.hasJvm() && request.getJvm().getTimestampMs() < 1)) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("Invalid report").asRuntimeException());
            return;
        }
        if (!TraceStorage.valid(request)) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("Invalid trace data").asRuntimeException());
            return;
        }
        var ack = ReportAck.newBuilder().setAccepted(true).setServerTimeMs(System.currentTimeMillis());
        var config = APP.get().config();
        if (request.getAppliedConfigVersion() < config.getVersion()) ack.setConfig(config);
        reply(APP.get().report(request), ack.build(), response);
    }

    private static boolean validId(String id) {
        return !id.isBlank() && id.length() <= 256 && id.chars().noneMatch(Character::isISOControl);
    }

    private static <T> void reply(CompletableFuture<Void> written, T ack, StreamObserver<T> response) {
        written.whenComplete((unused, failure) -> {
            if (failure != null) {
                response.onError(failure instanceof StatusRuntimeException ? failure : Status.INTERNAL.asRuntimeException());
                return;
            }
            response.onNext(ack);
            response.onCompleted();
        });
    }

    int port() { return server.getPort(); }
    @Override public boolean isRunning() { return server != null && !server.isShutdown(); }
    @Override public void stop() {
        if (server == null) return;
        server.shutdown();
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) server.shutdownNow();
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
