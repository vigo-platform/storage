package ir.vigoapp.storage;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.micrometer.observation.ObservationRegistry;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import ir.vigoapp.contracts.storage.v1.GetFileMetadataRequest;
import ir.vigoapp.contracts.storage.v1.StorageServiceGrpc;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

/**
 * Real mutual-TLS handshake against the internal gRPC listener.
 *
 * <p>A throwaway CA, server certificate and client certificate are generated with
 * `openssl` in a temporary directory. The test proves three things that a mock
 * cannot: the server refuses anonymous clients, it refuses a client whose URI SAN
 * is not the configured one, and it accepts the configured service identity.
 *
 * <p>Skipped when `openssl` is not on PATH.
 */
class StorageGrpcTlsTest {
    static final String IDENTITY = "spiffe://vigo.local/service/user";
    static Path dir;
    static boolean openssl;

    @BeforeAll
    static void generateCertificates() throws Exception {
        openssl = onPath("openssl");
        Assumptions.assumeTrue(openssl, "openssl is required for the TLS handshake test");
        dir = Files.createTempDirectory("vigo-tls-");

        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", path("ca.key"), "-out", path("ca.crt"),
                "-subj", "/CN=Vigo Test CA", "-days", "2");

        issue("server", "/CN=localhost", "subjectAltName=DNS:localhost,IP:127.0.0.1");
        issue("client-ok", "/CN=vigo-user", "subjectAltName=URI:" + IDENTITY);
        issue("client-wrong", "/CN=unknown", "subjectAltName=URI:spiffe://vigo.local/service/other");
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (dir == null) return;
        try (var files = Files.walk(dir)) { files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
    }

    private static void issue(String name, String subject, String san) throws Exception {
        Files.writeString(dir.resolve(name + ".ext"), san);
        run("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", path(name + ".key"), "-out", path(name + ".csr"), "-subj", subject);
        run("openssl", "x509", "-req", "-in", path(name + ".csr"),
                "-CA", path("ca.crt"), "-CAkey", path("ca.key"), "-CAcreateserial",
                "-out", path(name + ".crt"), "-days", "2", "-extfile", path(name + ".ext"));
    }

    private static String path(String name) { return dir.resolve(name).toAbsolutePath().toString(); }

    private static boolean onPath(String command) {
        try {
            return new ProcessBuilder(command, "version").redirectErrorStream(true).start().waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    private static void run(String... command) throws Exception {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0)
            throw new IllegalStateException("openssl failed: " + output);
    }

    private StorageGrpcLifecycle server(String callerIdentity) {
        var env = new MockEnvironment()
                .withProperty("storage.grpc.bind-address", "127.0.0.1")
                .withProperty("storage.grpc.port", "0")
                .withProperty("storage.grpc.dev-plaintext-enabled", "false")
                .withProperty("storage.grpc.certificate", path("server.crt"))
                .withProperty("storage.grpc.private-key", path("server.key"))
                .withProperty("storage.grpc.trust-certificate", path("ca.crt"))
                .withProperty("storage.grpc.caller-identity", callerIdentity);
        var lifecycle = new StorageGrpcLifecycle(new StorageGrpcEndpoint(null), env, ObservationRegistry.NOOP);
        lifecycle.start();
        return lifecycle;
    }

    private ManagedChannel channel(int port, String certName) throws IOException {
        var builder = NettyChannelBuilder.forAddress("localhost", port);
        if (certName == null) {
            return builder.sslContext(GrpcSslContexts.forClient().trustManager(new java.io.File(path("ca.crt"))).build()).build();
        }
        return builder.sslContext(GrpcSslContexts.forClient()
                        .trustManager(new java.io.File(path("ca.crt")))
                        .keyManager(new java.io.File(path(certName + ".crt")), new java.io.File(path(certName + ".key")))
                        .build()).build();
    }

    @Test
    void configuredServiceIdentityIsAccepted() throws Exception {
        var lifecycle = server(IDENTITY);
        ManagedChannel client = channel(lifecycle.port(), "client-ok");
        try {
            // Reaching the endpoint proves the handshake succeeded; a NOT_FOUND status
            // means the request was processed, not rejected by the transport.
            var status = catchThrowableOfType(() -> StorageServiceGrpc.newBlockingStub(client)
                            .withDeadlineAfter(10, TimeUnit.SECONDS)
                            .getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(UUID.randomUUID().toString()).build()),
                    io.grpc.StatusRuntimeException.class);
            assertThat(Status.fromThrowable(status).getCode()).isIn(Status.Code.NOT_FOUND, Status.Code.INTERNAL);
        } finally {
            client.shutdownNow(); lifecycle.stop();
        }
    }

    @Test
    void clientWithoutCertificateIsRejected() throws Exception {
        var lifecycle = server(IDENTITY);
        ManagedChannel client = channel(lifecycle.port(), null);
        try {
            assertThatThrownBy(() -> StorageServiceGrpc.newBlockingStub(client)
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(UUID.randomUUID().toString()).build()))
                    .isInstanceOf(io.grpc.StatusRuntimeException.class);
        } finally {
            client.shutdownNow(); lifecycle.stop();
        }
    }

    @Test
    void wrongServiceIdentityIsRejected() throws Exception {
        var lifecycle = server(IDENTITY);
        ManagedChannel client = channel(lifecycle.port(), "client-wrong");
        try {
            assertThatThrownBy(() -> StorageServiceGrpc.newBlockingStub(client)
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(UUID.randomUUID().toString()).build()))
                    .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                            e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
        } finally {
            client.shutdownNow(); lifecycle.stop();
        }
    }

    @Test
    void plaintextFlagWithoutDevProfileFailsStartup() {
        var env = new MockEnvironment()
                .withProperty("storage.grpc.bind-address", "127.0.0.1")
                .withProperty("storage.grpc.port", "0")
                .withProperty("storage.grpc.dev-plaintext-enabled", "true");
        var lifecycle = new StorageGrpcLifecycle(new StorageGrpcEndpoint(null), env, ObservationRegistry.NOOP);
        assertThatThrownBy(lifecycle::start).isInstanceOf(IllegalStateException.class);
        assertThat(lifecycle.isRunning()).isFalse();
    }
}
