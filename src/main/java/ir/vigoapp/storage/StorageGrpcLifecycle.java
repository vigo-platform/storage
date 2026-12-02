package ir.vigoapp.storage;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.File;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.SmartLifecycle;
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
    private final StorageGrpcEndpoint endpoint;
    private final Environment env;
    private volatile Server server;

    StorageGrpcLifecycle(StorageGrpcEndpoint endpoint, Environment env) {
        this.endpoint = endpoint; this.env = env;
    }

    @Override
    public synchronized void start() {
        if (isRunning()) return;
        boolean plaintext = CallerIdentityInterceptor.devPlaintext(env);
        String identity = env.getProperty("storage.grpc.caller-identity", "");
        try {
            var builder = NettyServerBuilder
                    .forAddress(new InetSocketAddress(env.getProperty("storage.grpc.bind-address", "127.0.0.1"),
                            env.getProperty("storage.grpc.port", Integer.class, 9090)))
                    .maxInboundMessageSize(1024 * 1024)
                    .addService(ServerInterceptors.intercept(endpoint,
                            new CallerIdentityInterceptor(identity, plaintext)));
            if (!plaintext) {
                String certificate = required("storage.grpc.certificate");
                String key = required("storage.grpc.private-key");
                String trust = required("storage.grpc.trust-certificate");
                if (identity.isBlank() || !identity.startsWith("spiffe://"))
                    throw new IllegalStateException("Exact caller SPIFFE URI SAN required");
                builder.sslContext(GrpcSslContexts.forServer(new File(certificate), new File(key))
                        .trustManager(new File(trust)).clientAuth(ClientAuth.REQUIRE).build());
            }
            server = builder.build().start();
        } catch (Exception e) {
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
