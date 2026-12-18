package ir.vigoapp.storage;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.annotation.*;

@Configuration
class DependencyHealth {
    // Reuse a single client across health probes; Spring closes it on shutdown.
    // Lazy initialization preserves readiness failure handling if Kafka is unavailable at startup.
    @Bean(destroyMethod = "close")
    @Lazy
    AdminClient kafkaHealthAdminClient(@Value("${spring.kafka.bootstrap-servers}") String servers) {
        return AdminClient.create(Map.of("bootstrap.servers", servers,
                "request.timeout.ms", 3000, "default.api.timeout.ms", 4000));
    }

    @Bean HealthIndicator kafkaHealthIndicator(
            @Qualifier("kafkaHealthAdminClient") ObjectProvider<AdminClient> adminClient) {
        return () -> {
            try {
                adminClient.getObject().describeCluster().clusterId().get(4, TimeUnit.SECONDS);
                return Health.up().build();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Health.down().build();
            } catch (Exception e) {
                return Health.down().build();
            }
        };
    }
    /**
     * Delegates to the configured backend. Each adapter knows which local
     * resources it needs, so a new backend only has to implement {@code isReady()}
     * instead of editing this check.
     */
    @Bean HealthIndicator storageHealthIndicator(BlobStore blobStore) {
        return ()->{
            try {
                return blobStore.isReady()
                        ? Health.up().withDetail("backend", blobStore.backend()).build()
                        : Health.down().withDetail("backend", blobStore.backend()).build();
            } catch (RuntimeException e) {
                return Health.down().withDetail("backend", blobStore.backend()).build();
            }
        };
    }
}
