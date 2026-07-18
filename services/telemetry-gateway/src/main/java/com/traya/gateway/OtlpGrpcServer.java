package com.traya.gateway;

import com.traya.security.TenantTokenResolver;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.collector.logs.v1.LogsServiceGrpc;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.opentelemetry.proto.collector.metrics.v1.MetricsServiceGrpc;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import io.opentelemetry.proto.collector.trace.v1.TraceServiceGrpc;
import java.io.IOException;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** OTLP/gRPC receiver on the standard collector port, sharing the HTTP ingest path. */
@Component
class OtlpGrpcServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OtlpGrpcServer.class);
    private static final Context.Key<String> TENANT = Context.key("traya-tenant");
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final IngestService ingest;
    private final TenantTokenResolver resolver;
    private final int port;
    private Server server;

    OtlpGrpcServer(IngestService ingest, GatewayProperties properties) {
        this.ingest = ingest;
        this.resolver = TenantTokenResolver.fromSpec(properties.authTokens());
        this.port = properties.grpcPort();
    }

    int port() {
        return server.getPort();
    }

    @Override
    public void start() {
        try {
            server = Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
                    .intercept(new TenantAuthInterceptor())
                    .addService(new MetricsService())
                    .addService(new LogsService())
                    .addService(new TraceService())
                    .build()
                    .start();
            log.info("otlp grpc listening on {}", server.getPort());
        } catch (IOException e) {
            throw new IllegalStateException("failed to start otlp grpc server", e);
        }
    }

    @Override
    public void stop() {
        if (server != null) {
            server.shutdown();
        }
    }

    @Override
    public boolean isRunning() {
        return server != null && !server.isShutdown();
    }

    private final class TenantAuthInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            String header = headers.get(AUTHORIZATION);
            String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
            Optional<String> tenant = resolver.tenantFor(token);
            if (tenant.isEmpty()) {
                call.close(Status.UNAUTHENTICATED.withDescription("missing or unknown ingest token"), new Metadata());
                return new ServerCall.Listener<>() {};
            }
            return Contexts.interceptCall(Context.current().withValue(TENANT, tenant.get()), call, headers, next);
        }
    }

    private <T> void export(Supplier<OtlpSignalMapper.Mapped> mapper, T response, StreamObserver<T> observer) {
        ingest.ingest(mapper.get().signals())
                .subscribe(
                        summary -> {
                            if (!observerCompleted(summary, response, observer)) {
                                observer.onError(Status.RESOURCE_EXHAUSTED
                                        .withDescription("gateway shedding load")
                                        .asRuntimeException());
                            }
                        },
                        error -> observer.onError(Status.UNAVAILABLE
                                .withDescription("telemetry backbone unavailable")
                                .asRuntimeException()));
    }

    private <T> boolean observerCompleted(IngestService.Summary summary, T response, StreamObserver<T> observer) {
        if (summary.accepted() == 0 && summary.shed() > 0) {
            return false;
        }
        observer.onNext(response);
        observer.onCompleted();
        return true;
    }

    private final class MetricsService extends MetricsServiceGrpc.MetricsServiceImplBase {
        @Override
        public void export(ExportMetricsServiceRequest request, StreamObserver<ExportMetricsServiceResponse> observer) {
            OtlpGrpcServer.this.export(
                    () -> OtlpSignalMapper.fromMetrics(request, TENANT.get()),
                    ExportMetricsServiceResponse.getDefaultInstance(),
                    observer);
        }
    }

    private final class LogsService extends LogsServiceGrpc.LogsServiceImplBase {
        @Override
        public void export(ExportLogsServiceRequest request, StreamObserver<ExportLogsServiceResponse> observer) {
            OtlpGrpcServer.this.export(
                    () -> OtlpSignalMapper.fromLogs(request, TENANT.get()),
                    ExportLogsServiceResponse.getDefaultInstance(),
                    observer);
        }
    }

    private final class TraceService extends TraceServiceGrpc.TraceServiceImplBase {
        @Override
        public void export(ExportTraceServiceRequest request, StreamObserver<ExportTraceServiceResponse> observer) {
            OtlpGrpcServer.this.export(
                    () -> OtlpSignalMapper.fromTraces(request, TENANT.get()),
                    ExportTraceServiceResponse.getDefaultInstance(),
                    observer);
        }
    }
}
