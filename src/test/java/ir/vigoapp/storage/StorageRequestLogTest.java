package ir.vigoapp.storage;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import io.grpc.*;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import ir.vigoapp.contracts.storage.v1.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(classes = StorageRequestLogTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"logging.vector.mode=docker", "management.endpoint.health.validate-group-membership=false"})
@ExtendWith(OutputCaptureExtension.class)
class StorageRequestLogTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    static class Config {}

    @Autowired ObservationRegistry observations;
    @TempDir Path root;
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        var files = new InternalFileService(db, mock(TransactionTemplate.class),
                new FileSystemBlobStore(root.toRealPath().toString()), new FileValidator(),
                "https://cdn.example.com", Duration.ofMinutes(10), Duration.ofHours(1));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(ServerInterceptors.interceptForward(new StorageGrpcEndpoint(files),
                        new ObservationGrpcServerInterceptor(observations),
                        new CallerIdentityInterceptor("", true),
                        new StorageRequestLog("", true, "filesystem"))).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }

    @AfterEach
    void stop() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    void oneTracedResultForAnEntireProfileImageUpload(CapturedOutput output) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
        var image = ByteString.copyFrom(bytes.toByteArray());
        var now = Timestamp.from(Instant.now());
        when(db.queryForList(anyString(), any(UUID.class))).thenAnswer(call -> {
            var row = new HashMap<String, Object>(Map.of(
                "object_key", "0123456789abcdef0123456789abcdef", "owner_user_id", 42L, "visibility", "PUBLIC",
                "purpose", "PROFILE_IMAGE", "original_filename", "sensitive.png", "content_type", "image/png",
                "size_bytes", image.size(), "checksum_sha256", "private-checksum", "created_at", now, "updated_at", now));
            row.put("file_id", call.getArgument(1));
            return List.of(row);
        });
        var headers = new Metadata();
        String traceId = "0123456789abcdef0123456789abcdef";
        headers.put(Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER),
                "00-" + traceId + "-0123456789abcdef-01");
        var client = StorageServiceGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
        StreamObserver<UploadFileResponse> response = mock();
        var stream = client.uploadFile(response);
        stream.onNext(UploadFileRequest.newBuilder().setMetadata(UploadMetadata.newBuilder()
                .setOriginalFilename("sensitive.png").setOwnerUserId(42).setPurpose(FilePurpose.PROFILE_IMAGE)
                .setVisibility(FileVisibility.FILE_VISIBILITY_PUBLIC)).build());
        stream.onNext(UploadFileRequest.newBuilder().setChunk(image.substring(0, 8)).build());
        stream.onNext(UploadFileRequest.newBuilder().setChunk(image.substring(8)).build());
        stream.onCompleted();
        verify(response).onNext(argThat(upload -> upload.getFile().getPublicUrl().equals(
                "https://cdn.example.com/public/0123456789abcdef0123456789abcdef")));
        verify(response).onCompleted();

        var event = onlyResult(output);
        assertThat(event.path("service_name").asText()).isEqualTo("storage");
        assertThat(event.path("traceId").asText()).isEqualTo(traceId);
        assertThat(event.path("spanId").asText()).hasSize(16).isNotEqualTo("0123456789abcdef");
        assertThat(event.path("grpc_method").asText()).endsWith("/UploadFile");
        assertThat(event.path("result").asText()).isEqualTo("SUCCESS");
        assertThat(event.path("file_id").asText()).isNotBlank();
        assertThat(event.path("owner_user_id").asLong()).isEqualTo(42);
        assertThat(event.path("purpose").asText()).isEqualTo("PROFILE_IMAGE");
        assertThat(event.path("size_bytes").asInt()).isEqualTo(image.size());
        assertThat(event.toString()).doesNotContain("sensitive.png", "private-checksum");
    }

    @Test
    void unexpectedFailureHidesExceptionText(CapturedOutput output) throws Exception {
        var id = UUID.randomUUID();
        when(db.queryForList(anyString(), eq(id))).thenThrow(new IllegalStateException("private-db-value"));
        var client = StorageServiceGrpc.newBlockingStub(channel);
        assertThatThrownBy(() -> client.deleteFile(DeleteFileRequest.newBuilder()
                .setFileId(id.toString()).setOwnerUserId(42).build())).isInstanceOf(StatusRuntimeException.class);
        var event = onlyResult(output);
        assertThat(event.path("grpc_status").asText()).isEqualTo("INTERNAL");
        assertThat(event.path("reason").asText()).isEqualTo("IllegalStateException");
        assertThat(event.path("stage").asText()).isEqualTo("read_metadata");
        assertThat(event.toString()).doesNotContain("private-db-value");
    }

    @Test
    void cancelledUploadHasOneResult(CapturedOutput output) throws Exception {
        var stream = StorageServiceGrpc.newStub(channel).uploadFile(mock());
        stream.onError(Status.CANCELLED.withDescription("private-client-message").asRuntimeException());
        var event = onlyResult(output);
        assertThat(event.path("result").asText()).isEqualTo("CANCELLED");
        assertThat(event.toString()).doesNotContain("private-client-message");
    }

    private JsonNode onlyResult(CapturedOutput output) throws IOException {
        var lines = output.getOut().lines().filter(line -> line.contains("grpc_request_completed")).toList();
        assertThat(lines).hasSize(1);
        return new ObjectMapper().readTree(lines.getFirst());
    }
}
