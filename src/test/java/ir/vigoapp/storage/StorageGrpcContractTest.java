package ir.vigoapp.storage;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import ir.vigoapp.contracts.storage.v1.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

/**
 * End-to-end coverage of the internal contract on a real database and real file
 * store: public vs private visibility, temporary links, deletion, and the
 * absence of any public HTTP surface.
 */
class StorageGrpcContractTest {
    static EmbeddedPostgres postgres;
    static DataSource dataSource;
    @TempDir static Path storageRoot;

    InternalFileService service;
    Server server;
    ManagedChannel channel;
    StorageServiceGrpc.StorageServiceBlockingStub client;
    StorageServiceGrpc.StorageServiceStub asyncClient;
    FileSystemBlobStore blobs;
    static final long OWNER = 42L;

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = EmbeddedPostgres.builder().setPort(0).start();
        dataSource = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @AfterAll
    static void stopDatabase() throws Exception { if (postgres != null) postgres.close(); }

    @BeforeEach
    void wire() throws Exception {
        new JdbcTemplate(dataSource).update("delete from file_asset_grants; delete from file_assets");
        blobs = new FileSystemBlobStore(storageRoot.resolve("root-" + UUID.randomUUID()).toString());
        service = new InternalFileService(new JdbcTemplate(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                blobs, new FileValidator(), "https://cdn.example.com/bucket/", Duration.ofMinutes(15), Duration.ofHours(1));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new StorageGrpcEndpoint(service)).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        client = StorageServiceGrpc.newBlockingStub(channel);
        asyncClient = StorageServiceGrpc.newStub(channel);
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    private UploadFileResponse upload(FileVisibility visibility, FilePurpose purpose, String name, String body) {
        var requests = java.util.List.of(
                UploadFileRequest.newBuilder().setMetadata(UploadMetadata.newBuilder()
                        .setOriginalFilename(name).setContentType("text/plain")
                        .setVisibility(visibility).setPurpose(purpose).setOwnerUserId(OWNER)).build(),
                UploadFileRequest.newBuilder().setChunk(com.google.protobuf.ByteString.copyFrom(
                        body.getBytes(StandardCharsets.UTF_8))).build());
        return uploadViaStream(requests);
    }


    /** Client-streaming needs the async stub; this helper bridges it to the test. */
    private UploadFileResponse uploadViaStream(java.util.List<UploadFileRequest> requests) {
        var result = new java.util.concurrent.atomic.AtomicReference<UploadFileResponse>();
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var done = new java.util.concurrent.CountDownLatch(1);
        var request = asyncClient.uploadFile(new io.grpc.stub.StreamObserver<>() {
            @Override public void onNext(UploadFileResponse value) { result.set(value); }
            @Override public void onError(Throwable t) { error.set(t); done.countDown(); }
            @Override public void onCompleted() { done.countDown(); }
        });
        try {
            requests.forEach(request::onNext);
            request.onCompleted();
            if (!done.await(10, TimeUnit.SECONDS)) throw new AssertionError("upload timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        if (error.get() != null) {
            if (error.get() instanceof RuntimeException runtime) throw runtime;
            throw new AssertionError(error.get());
        }
        return result.get();
    }

    @Test
    void publicUploadReturnsStableUrlAndNoTemporaryLink() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PUBLIC, FilePurpose.PROFILE_IMAGE,
                "avatar.txt", "public image");
        assertThat(response.getFile().getVisibility()).isEqualTo(FileVisibility.FILE_VISIBILITY_PUBLIC);
        String fileId = response.getFile().getFileId();
        String key = new JdbcTemplate(dataSource).queryForObject(
                "select object_key from file_assets where file_id=?", String.class, UUID.fromString(fileId));
        String expected = "https://cdn.example.com/bucket/public/" + key;
        assertThat(response.getFile().getPublicUrl()).isEqualTo(expected);
        assertThat(client.getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(fileId).build())
                .getFile().getPublicUrl()).isEqualTo(expected);
        assertThat(response.getFile().getOwnerUserId()).isEqualTo(OWNER);

        var again = client.getPublicUrl(GetPublicUrlRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build());
        assertThat(again.getFileId()).isEqualTo(fileId);
        assertThat(again.getUrl()).isEqualTo(expected);

        // A public file has no private capability.
        assertThatThrownBy(() -> client.createPrivateDownloadUrl(CreatePrivateDownloadUrlRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION));
    }

    @Test
    void privateUploadHasNoPublicUrlAndRejectsPublicLookup() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.COACH_CERTIFICATE,
                "certificate.txt", "private certificate");
        assertThat(response.getFile().getVisibility()).isEqualTo(FileVisibility.FILE_VISIBILITY_PRIVATE);
        assertThat(response.getFile().hasPublicUrl()).isFalse();

        assertThatThrownBy(() -> client.getPublicUrl(GetPublicUrlRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION));
    }

    @Test
    void privateFileStreamsThroughInternalContract() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM,
                "plan.txt", "workout program");
        Iterator<DownloadFileResponse> chunks = client.downloadFile(DownloadFileRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build());
        var out = new ByteArrayOutputStream();
        chunks.forEachRemaining(c -> out.writeBytes(c.getChunk().toByteArray()));
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("workout program");
    }


    @Test
    void athleteProgramUploadPersistsVisibilityPurposeAndFullMetadata() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM,
                "program.txt", "week 1 workout");
        var metadata = client.getFileMetadata(GetFileMetadataRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build()).getFile();

        assertThat(metadata.getVisibility()).isEqualTo(FileVisibility.FILE_VISIBILITY_PRIVATE);
        assertThat(metadata.getPurpose()).isEqualTo(FilePurpose.ATHLETE_PROGRAM);
        assertThat(metadata.getStatus()).isEqualTo(FileStatus.FILE_STATUS_ACTIVE);
        assertThat(metadata.getOwnerUserId()).isEqualTo(OWNER);
        assertThat(metadata.getOriginalFilename()).isEqualTo("program.txt");
        // The validator reports text as UTF-8 explicitly.
        assertThat(metadata.getContentType()).startsWith("text/plain");
        assertThat(metadata.getSizeBytes()).isEqualTo("week 1 workout".length());
        assertThat(metadata.getChecksumSha256()).hasSize(64);
        assertThat(metadata.getCreatedAt()).isNotBlank();
        assertThat(metadata.getUpdatedAt()).isNotBlank();
        assertThat(metadata.hasPublicUrl()).isFalse();
        // The file id is stable and reusable across calls.
        assertThat(client.getFileMetadata(GetFileMetadataRequest.newBuilder()
                .setFileId(metadata.getFileId()).build()).getFile().getFileId()).isEqualTo(metadata.getFileId());
    }

    @Test
    void temporaryUrlOnFilesystemBackendIsReportedAsUnimplemented() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM,
                "program.txt", "content");
        // The filesystem adapter cannot sign URLs; the caller must use DownloadFile.
        assertThatThrownBy(() -> client.createPrivateDownloadUrl(CreatePrivateDownloadUrlRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
    }

    @Test
    void privateFileNeverExposesAStableUrlThroughAnyRpc() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM,
                "program.txt", "content");
        String fileId = response.getFile().getFileId();
        assertThat(response.getFile().hasPublicUrl()).isFalse();
        assertThat(client.getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(fileId).build())
                .getFile().hasPublicUrl()).isFalse();
        assertThatThrownBy(() -> client.getPublicUrl(GetPublicUrlRequest.newBuilder().setFileId(fileId).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION));
    }

    @Test
    void metadataIsReadableByIdAndUnknownIdsAreNotFound() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.INTERNAL_DOCUMENT,
                "doc.txt", "content");
        var metadata = client.getFileMetadata(GetFileMetadataRequest.newBuilder()
                .setFileId(response.getFile().getFileId()).build());
        assertThat(metadata.getFile().getOriginalFilename()).isEqualTo("doc.txt");
        assertThat(metadata.getFile().getSizeBytes()).isEqualTo(7);

        assertThatThrownBy(() -> client.getFileMetadata(GetFileMetadataRequest.newBuilder()
                .setFileId(UUID.randomUUID().toString()).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
    }

    @Test
    void malformedIdAndMissingMetadataAreInvalidArgument() {
        assertThatThrownBy(() -> client.getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId("nope").build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThatThrownBy(() -> uploadViaStream(java.util.List.of(
                        UploadFileRequest.newBuilder().setChunk(com.google.protobuf.ByteString.copyFrom(new byte[]{1})).build())))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
    }

    @Test
    void onlyTheOwnerMayDeleteAndDeletionHidesTheFile() {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.COACH_CERTIFICATE,
                "certificate.txt", "private");
        String fileId = response.getFile().getFileId();

        assertThatThrownBy(() -> client.deleteFile(DeleteFileRequest.newBuilder()
                .setFileId(fileId).setOwnerUserId(OWNER + 1).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));

        client.deleteFile(DeleteFileRequest.newBuilder().setFileId(fileId).setOwnerUserId(OWNER).build());

        assertThatThrownBy(() -> client.getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(fileId).build()))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
    }

    @Test
    void storedObjectKeepsExactOriginalFilenameAndExtension() throws Exception {
        var response = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM,
                "برنامه تمرین ۱.txt", "هفته اول");
        String key = new JdbcTemplate(dataSource).queryForObject(
                "select object_key from file_assets where file_id=?", String.class, UUID.fromString(response.getFile().getFileId()));
        assertThat(key).matches("[a-f0-9]{32}/برنامه تمرین ۱\\.txt");
        assertThat(response.getFile().getOriginalFilename()).isEqualTo("برنامه تمرین ۱.txt");
        assertThat(blobs.exists(key, BlobStore.Visibility.PRIVATE)).isTrue();
        assertThat(blobs.size(key, BlobStore.Visibility.PRIVATE)).isEqualTo("هفته اول".getBytes(StandardCharsets.UTF_8).length);
        try (var in = blobs.open(key, BlobStore.Visibility.PRIVATE)) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("هفته اول");
        }
    }

    @Test
    void duplicateFilenamesGetDistinctStoredObjectsAndLongNamesFitMetadata() throws Exception {
        var first = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM, "plan.txt", "first");
        var second = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.ATHLETE_PROGRAM, "plan.txt", "second");
        String firstKey = new JdbcTemplate(dataSource).queryForObject(
                "select object_key from file_assets where file_id=?", String.class, UUID.fromString(first.getFile().getFileId()));
        String secondKey = new JdbcTemplate(dataSource).queryForObject(
                "select object_key from file_assets where file_id=?", String.class, UUID.fromString(second.getFile().getFileId()));
        assertThat(firstKey).matches("[a-f0-9]{32}/plan\\.txt");
        assertThat(secondKey).matches("[a-f0-9]{32}/plan\\.txt");
        assertThat(firstKey).isNotEqualTo(secondKey);
        assertThat(blobs.exists(firstKey, BlobStore.Visibility.PRIVATE)).isTrue();
        assertThat(blobs.exists(secondKey, BlobStore.Visibility.PRIVATE)).isTrue();

        // New keys can exceed the legacy 80-character object_key column.
        String longName = "a".repeat(120) + ".txt";
        var longUpload = upload(FileVisibility.FILE_VISIBILITY_PRIVATE, FilePurpose.INTERNAL_DOCUMENT, longName, "long");
        String longKey = new JdbcTemplate(dataSource).queryForObject(
                "select object_key from file_assets where file_id=?", String.class, UUID.fromString(longUpload.getFile().getFileId()));
        assertThat(longKey).matches("[a-f0-9]{32}/" + longName);
        assertThat(blobs.exists(longKey, BlobStore.Visibility.PRIVATE)).isTrue();
    }

    @Test
    void oversizedUploadIsRejected() {
        byte[] tooLarge = new byte[(int) InternalFileService.MAX_BYTES + 1024];
        var requests = java.util.List.of(
                UploadFileRequest.newBuilder().setMetadata(UploadMetadata.newBuilder()
                        .setOriginalFilename("big.txt").setContentType("text/plain")
                        .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE)
                        .setPurpose(FilePurpose.INTERNAL_DOCUMENT).setOwnerUserId(OWNER)).build(),
                UploadFileRequest.newBuilder().setChunk(com.google.protobuf.ByteString.copyFrom(tooLarge)).build());
        assertThatThrownBy(() -> uploadViaStream(requests))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
    }
}
