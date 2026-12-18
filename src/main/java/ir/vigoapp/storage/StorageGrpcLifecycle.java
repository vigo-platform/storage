package ir.vigoapp.storage;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import java.io.File;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Starts the internal Storage gRPC server and exposes its state as a health signal.
 *
 * <p>The bean name is explicit because Spring Boot derives the health contributor
 * name from it; the readiness group in application.yaml includes {@code storageGrpc}.
 * Relying on the default name ({@code storageGrpcLifecycle}) made the context fail
 * to start with "Health contributor 'storageGrpc' ... does not exist".
 */
@Component("storageGrpc")
class StorageGrpcLifecycle implements SmartLifecycle, HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(StorageGrpcLifecycle.class);
    private final StorageGrpcEndpoint endpoint;
    private final Environment env;
    private final ObservationRegistry observations;
    private volatile Server server;

    StorageGrpcLifecycle(StorageGrpcEndpoint endpoint, Environment env, ObservationRegistry observations) {
        this.endpoint = endpoint;
        this.env = env;
        this.observations = observations;
    }

    @Override
    public synchronized void start() {
        if (isRunning()) return;
        boolean plaintext;
        try {
            plaintext = CallerIdentityInterceptor.devPlaintext(env);
        } catch (IllegalStateException e) {
            log.atError().addKeyValue("event", "grpc_server_start_failed")
                    .addKeyValue("reason", "plaintext_requires_dev_profile")
                    .log("Storage gRPC plaintext requires the dev profile.");
            throw e;
        }
        String identity = env.getProperty("storage.grpc.caller-identity", "");
        String transport = plaintext ? "plaintext" : "mtls";
        String stage = "server_configuration";
        try {
            var address = new InetSocketAddress(env.getProperty("storage.grpc.bind-address", "127.0.0.1"),
                    env.getProperty("storage.grpc.port", Integer.class, 9090));
            var builder = NettyServerBuilder.forAddress(address)
                    .maxInboundMessageSize(1024 * 1024)
                    .addService(ServerInterceptors.interceptForward(endpoint,
                            new ObservationGrpcServerInterceptor(observations),
                            new CallerIdentityInterceptor(identity, plaintext),
                            new StorageRequestLog(identity, plaintext, env.getProperty("storage.backend", "filesystem"))));
            if (!plaintext) {
                stage = "tls_configuration";
                String certificate = required("storage.grpc.certificate");
                String key = required("storage.grpc.private-key");
                String trust = required("storage.grpc.trust-certificate");
                if (identity.isBlank() || !identity.startsWith("spiffe://"))
                    throw new IllegalStateException("Exact caller SPIFFE URI SAN required");
                builder.sslContext(GrpcSslContexts.forServer(new File(certificate), new File(key))
                        .trustManager(new File(trust)).clientAuth(ClientAuth.REQUIRE).build());
            }
            stage = "listen";
            server = builder.build().start();
            log.atInfo().addKeyValue("event", "grpc_server_started").addKeyValue("transport", transport)
                    .addKeyValue("bind_address", address.getHostString()).addKeyValue("port", server.getPort())
                    .log("Storage gRPC server is listening.");
        } catch (Exception e) {
            log.atError().addKeyValue("event", "grpc_server_start_failed").addKeyValue("transport", transport)
                    .addKeyValue("stage", stage)
                    .addKeyValue("reason", NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName())
                    .log("Storage gRPC server could not start.");
            if (server != null) server.shutdownNow();
            server = null;
            throw new IllegalStateException("Secure gRPC startup failed; check transport configuration");
        }
    }

    private String required(String name) {
        String value = env.getProperty(name, "");
        if (value.isBlank()) throw new IllegalStateException("TLS configuration required");
        return value;
    }

    @Override
    public synchronized void stop() {
        if (server == null) return;
        server.shutdown();
        try {
            if (!server.awaitTermination(15, TimeUnit.SECONDS)) {
                server.shutdownNow();
                server.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            if (server.isTerminated()) {
                log.atInfo().addKeyValue("event", "grpc_server_stopped").log("Storage gRPC server stopped.");
            } else {
                log.atWarn().addKeyValue("event", "grpc_server_stop_incomplete")
                        .log("Storage gRPC server termination did not complete before shutdown.");
            }
            server = null;
        }
    }

    @Override
    public void stop(Runnable callback) { try { stop(); } finally { callback.run(); } }

    /** Actual bound port; useful when the configured port is 0 (ephemeral) in tests. */
    int port() {
        Server current = server;
        return current == null ? -1 : current.getPort();
    }

    @Override
    public boolean isRunning() { return server != null && !server.isShutdown(); }

    @Override
    public int getPhase() { return Integer.MAX_VALUE - 100; }

    @Override
    public Health health() {
        Server current = server;
        return current != null && !current.isShutdown() ? Health.up().build() : Health.down().build();
    }
}
