package ir.vigoapp.storage;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the complete application, not just the gRPC endpoint.
 *
 * <p>This is the regression guard for the startup failure where the management
 * filter chain was declared after a chain that matches every request, which makes
 * it unreachable. A standalone gRPC test cannot catch that class of bug.
 */
@SpringBootTest(classes = StorageApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.profiles.active=dev",
                "storage.grpc.dev-plaintext-enabled=true",
                "storage.grpc.port=0",
                "storage.backend=filesystem",
                "management.server.port=0",
                "management.server.address=127.0.0.1",
                "spring.kafka.bootstrap-servers=localhost:9092",
                "storage.outbox-delay-ms=600000"
        })
class StorageApplicationStartupTest {
    private static EmbeddedPostgres postgres;

    private static synchronized EmbeddedPostgres postgres() throws Exception {
        if (postgres == null) postgres = EmbeddedPostgres.builder().setPort(0).start();
        return postgres;
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (postgres != null) { postgres.close(); postgres = null; }
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) throws Exception {
        String url = postgres().getJdbcUrl("postgres", "postgres");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
        registry.add("storage.root", () -> {
            try { return Files.createTempDirectory("vigo-storage-startup-").toString(); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
    }

    @Autowired ApplicationContext context;
    @Autowired FilterChainProxy filterChainProxy;
    @org.springframework.boot.test.web.server.LocalServerPort int appPort;
    @org.springframework.boot.test.web.server.LocalManagementPort int managementPort;

    @Test
    void fullApplicationStartsAndRegistersEveryFilterChain() {
        assertThat(context.getBeansOfType(SecurityFilterChain.class)).hasSize(2);
        // A reachable chain list means Spring Security did not detect an unreachable chain.
        assertThat(filterChainProxy.getFilterChains()).hasSize(2);
    }

    @Test
    void bothChainsAreNamedAndReachable() {
        var chains = context.getBeansOfType(SecurityFilterChain.class);
        assertThat(chains).containsKeys("managementSecurity", "noPublicApi");
    }

    @Test
    void grpcServerStartedWithTheApplication() {
        var lifecycle = context.getBean(StorageGrpcLifecycle.class);
        assertThat(lifecycle.isRunning()).isTrue();
        assertThat(lifecycle.port()).isPositive();
    }

    @Test
    void managementPortServesHealthWithoutAuthentication() {
        // Liveness proves the chain allowed an anonymous read. The aggregate health
        // endpoint is also checked, but it reports 503 when a dependency such as Kafka
        // is absent in this environment; 503 still means the request was permitted.
        assertThat(status("http://127.0.0.1:" + managementPort + "/actuator/health/liveness")).isEqualTo(200);
        assertThat(status("http://127.0.0.1:" + managementPort + "/actuator/health")).isIn(200, 503);
    }

    @Test
    void managementPortDeniesBusinessPaths() {
        assertThat(status("http://127.0.0.1:" + managementPort + "/api/v1/files")).isIn(401, 403);
    }

    @Test
    void applicationPortDeniesEveryRequest() {
        for (String path : new String[]{"/", "/api/v1/files", "/api/v1/assets/x/content", "/actuator/health"}) {
            assertThat(status("http://127.0.0.1:" + appPort + path))
                    .as("path %s must not be served by the application port", path)
                    .isIn(401, 403);
        }
    }

    private static int status(String url) {
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).GET().build();
            return client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void noRestControllerIsRegistered() {
        // The only inbound interface is gRPC; there is no public HTTP surface.
        assertThat(context.getBeansWithAnnotation(
                org.springframework.web.bind.annotation.RestController.class)).isEmpty();
    }
}
