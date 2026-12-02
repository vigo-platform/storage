package ir.vigoapp.storage;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.annotation.*;

@Configuration
class DependencyHealth {
    @Bean HealthIndicator kafkaHealthIndicator(@Value("${spring.kafka.bootstrap-servers}")String servers) {
        return ()->{
            try(var admin=AdminClient.create(Map.of("bootstrap.servers",servers,"request.timeout.ms",3000,"default.api.timeout.ms",4000))){
                admin.describeCluster().clusterId().get(4,TimeUnit.SECONDS);return Health.up().build();
            }catch(Exception e){return Health.down().build();}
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
