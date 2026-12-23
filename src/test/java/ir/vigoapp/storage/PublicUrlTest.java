package ir.vigoapp.storage;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.storage.v1.GetPublicUrlRequest;
import ir.vigoapp.contracts.storage.v1.PublicUrlResponse;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class PublicUrlTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";
    private final UUID id = UUID.randomUUID();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final BlobStore blobs = mock(BlobStore.class);

    private InternalFileService service(String base, String visibility) {
        return service(base, visibility, KEY);
    }

    private InternalFileService service(String base, String visibility, String key) {
        when(db.queryForList(anyString(), eq(id))).thenReturn(List.of(Map.of(
                "visibility", visibility, "object_key", key)));
        return new InternalFileService(db, mock(TransactionTemplate.class), blobs, new FileValidator(), base,
                Duration.ofMinutes(15), Duration.ofHours(1));
    }

    @Test
    void publicUrlUsesStoredKeyAndPreservesBucketPath() {
        var files = service("https://cdn.example.com/bucket///", "PUBLIC");
        StreamObserver<PublicUrlResponse> response = mock();
        new StorageGrpcEndpoint(files).getPublicUrl(
                GetPublicUrlRequest.newBuilder().setFileId(id.toString()).build(), response);
        verify(response).onNext(PublicUrlResponse.newBuilder().setFileId(id.toString())
                .setUrl("https://cdn.example.com/bucket/public/" + KEY).build());
        verify(response).onCompleted();
    }

    @Test
    void publicUrlKeepsFilenameAndExtensionFromKey() {
        String key = KEY + "/برنامه تمرین.pdf";
        var files = service("https://cdn.example.com/bucket", "PUBLIC", key);
        StreamObserver<PublicUrlResponse> response = mock();
        new StorageGrpcEndpoint(files).getPublicUrl(
                GetPublicUrlRequest.newBuilder().setFileId(id.toString()).build(), response);
        verify(response).onNext(PublicUrlResponse.newBuilder().setFileId(id.toString())
                .setUrl("https://cdn.example.com/bucket/public/" + KEY
                        + "/%D8%A8%D8%B1%D9%86%D8%A7%D9%85%D9%87%20%D8%AA%D9%85%D8%B1%DB%8C%D9%86.pdf").build());
        verify(response).onCompleted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/bucket", "ftp://example.com", "https://bad host",
            "https://user:pass@example.com", "https://example.com/?key=x", "https://example.com/#test"})
    void invalidBaseRejectsPublicLookupAndUploadBeforeStorage(String base) {
        var files = service(base, "PUBLIC");
        assertThatThrownBy(() -> files.publicUrl(id)).isInstanceOf(Api.Fault.class)
                .hasMessage("PUBLIC_URL_UNAVAILABLE");
        assertThatThrownBy(() -> files.upload(InputStream.nullInputStream(), 42,
                InternalFileService.Visibility.PUBLIC, InternalFileService.Purpose.PROFILE_IMAGE,
                "photo.png", "image/png")).hasMessage("PUBLIC_URL_UNAVAILABLE");
        verifyNoInteractions(blobs);
    }

    @Test
    void privatePresigningWorksWithoutPublicBase() throws Exception {
        var files = service("", "PRIVATE");
        assertThatThrownBy(() -> files.publicUrl(id)).hasMessage("NOT_PUBLIC");
        when(blobs.presignedGet(KEY, BlobStore.Visibility.PRIVATE, Duration.ofMinutes(15)))
                .thenReturn("signed-url");
        assertThat(files.privateDownloadUrl(id, null).getKey()).isEqualTo("signed-url");
    }
}
