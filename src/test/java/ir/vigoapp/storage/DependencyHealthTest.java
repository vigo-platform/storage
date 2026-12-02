package ir.vigoapp.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Readiness must follow the configured backend.
 *
 * <p>Regression guard: the health check used to require a local {@code objects}
 * directory for every backend, so a working S3 deployment reported 503 because the
 * S3 adapter only keeps {@code staged} locally.
 */
class DependencyHealthTest {
    @TempDir Path root;

    private static FileSystemBlobStore filesystem(Path root) throws Exception {
        return new FileSystemBlobStore(root.toString());
    }

    private static S3BlobStore s3(Path stageRoot) throws java.io.IOException {
        return new S3BlobStore(
                "https://storage.example.test", "us-east-1", "test-bucket",
                "placeholder-access-key", "placeholder-secret-key", true, stageRoot.toString());
    }

    private static boolean up(HealthIndicator indicator) {
        return indicator.health().getStatus().getCode().equals("UP");
    }

    // ── Filesystem ───────────────────────────────────────────────────────────

    @Test
    void filesystemIsReadyWhenObjectsDirectoryExists() throws Exception {
        var store = filesystem(root);
        assertThat(Files.isDirectory(root.resolve("objects"))).isTrue();
        assertThat(store.isReady()).isTrue();
        assertThat(up(new DependencyHealth().storageHealthIndicator(store))).isTrue();
    }

    @Test
    void filesystemIsNotReadyWhenObjectsDirectoryIsMissing() throws Exception {
        var store = filesystem(root);
        Files.delete(root.resolve("objects"));
        assertThat(store.isReady()).isFalse();
        assertThat(up(new DependencyHealth().storageHealthIndicator(store))).isFalse();
    }

    // ── S3 ───────────────────────────────────────────────────────────────────

    @Test
    void s3IsReadyWhenOnlyTheStagingDirectoryExists() throws Exception {
        var store = s3(root);
        // The S3 adapter never creates a local objects directory.
        assertThat(Files.exists(root.resolve("objects"))).isFalse();
        assertThat(Files.isDirectory(root.resolve("staged"))).isTrue();
        assertThat(store.isReady()).isTrue();
        assertThat(up(new DependencyHealth().storageHealthIndicator(store))).isTrue();
    }

    @Test
    void s3DoesNotReportDownMerelyBecauseObjectsIsAbsent() throws Exception {
        var store = s3(root);
        Health health = new DependencyHealth().storageHealthIndicator(store).health();
        assertThat(health.getStatus().getCode()).isEqualTo("UP");
        assertThat(health.getDetails()).containsEntry("backend", "s3");
    }

    @Test
    void s3IsNotReadyWhenTheStagingDirectoryIsMissing() throws Exception {
        var store = s3(root);
        Files.delete(root.resolve("staged"));
        assertThat(store.isReady()).isFalse();
        assertThat(up(new DependencyHealth().storageHealthIndicator(store))).isFalse();
    }

    // ── Shared behaviour ─────────────────────────────────────────────────────

    @Test
    void healthReportsTheBackendThatAnswered() throws Exception {
        assertThat(new DependencyHealth().storageHealthIndicator(filesystem(root)).health().getDetails())
                .containsEntry("backend", "filesystem");
        assertThat(new DependencyHealth().storageHealthIndicator(s3(root)).health().getDetails())
                .containsEntry("backend", "s3");
    }

    @Test
    void aFailingBackendReportsDownInsteadOfPropagating() {
        BlobStore broken = new BlobStore() {
            public Staged put(java.io.InputStream input) { throw new UnsupportedOperationException(); }
            public void promote(Staged staged, Visibility visibility) { throw new UnsupportedOperationException(); }
            public void discardStage(Staged staged) { throw new UnsupportedOperationException(); }
            public void discardUnreferenced(Staged staged) { throw new UnsupportedOperationException(); }
            public java.io.InputStream open(String key, Visibility visibility) { throw new UnsupportedOperationException(); }
            public boolean exists(String key, Visibility visibility) { throw new UnsupportedOperationException(); }
            public long size(String key, Visibility visibility) { throw new UnsupportedOperationException(); }
            public String presignedGet(String key, Visibility visibility, Duration ttl) { throw new UnsupportedOperationException(); }
            public void delete(String key, Visibility visibility) { throw new UnsupportedOperationException(); }
            public String backend() { return "broken"; }
            public boolean isReady() { throw new IllegalStateException("backend unavailable"); }
        };
        Health health = new DependencyHealth().storageHealthIndicator(broken).health();
        assertThat(health.getStatus().getCode()).isEqualTo("DOWN");
        assertThat(health.getDetails()).containsEntry("backend", "broken");
    }
}
