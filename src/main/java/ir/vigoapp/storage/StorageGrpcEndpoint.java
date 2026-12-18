package ir.vigoapp.storage;

import io.grpc.*;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.storage.v1.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The only inbound interface of this service. Reached exclusively by trusted
 * backend callers; no HTTP controller exists.
 */
@Component
public class StorageGrpcEndpoint extends StorageServiceGrpc.StorageServiceImplBase {
    private static final Logger log = LoggerFactory.getLogger(StorageGrpcEndpoint.class);
    private final InternalFileService files;

    public StorageGrpcEndpoint(InternalFileService files) { this.files = files; }

    @Override
    public StreamObserver<UploadFileRequest> uploadFile(StreamObserver<UploadFileResponse> response) {
        return new UploadObserver(response, files);
    }

    @Override
    public void getFileMetadata(GetFileMetadataRequest request, StreamObserver<FileMetadataResponse> response) {
        reply(response, () -> FileMetadataResponse.newBuilder().setFile(toProto(files.metadata(parse(request.getFileId())))).build());
    }

    @Override
    public void getPublicUrl(GetPublicUrlRequest request, StreamObserver<PublicUrlResponse> response) {
        reply(response, () -> {
            var id = parse(request.getFileId());
            return PublicUrlResponse.newBuilder().setFileId(id.toString()).setUrl(files.publicUrl(id)).build();
        });
    }

    @Override
    public void createPrivateDownloadUrl(CreatePrivateDownloadUrlRequest request, StreamObserver<PrivateDownloadUrlResponse> response) {
        reply(response, () -> {
            var id = parse(request.getFileId());
            StorageRequestLog.field("requested_ttl_seconds", request.getTtlSeconds());
            Duration ttl = request.getTtlSeconds() > 0 ? Duration.ofSeconds(request.getTtlSeconds()) : null;
            var result = files.privateDownloadUrl(id, ttl);
            return PrivateDownloadUrlResponse.newBuilder().setFileId(id.toString())
                    .setUrl(result.getKey()).setExpiresAt(result.getValue().toString()).build();
        });
    }

    @Override
    public void downloadFile(DownloadFileRequest request, StreamObserver<DownloadFileResponse> response) {
        try (InputStream in = files.openPrivate(parse(request.getFileId()))) {
            byte[] buffer = new byte[16 * 1024];
            long sent = 0;
            StorageRequestLog.field("stage", "stream_download");
            int read;
            while ((read = in.read(buffer)) != -1) {
                response.onNext(DownloadFileResponse.newBuilder().setChunk(com.google.protobuf.ByteString.copyFrom(buffer, 0, read)).build());
                sent += read;
                StorageRequestLog.field("bytes_sent", sent);
            }
            response.onCompleted();
        } catch (Exception e) {
            response.onError(map(e));
        }
    }

    @Override
    public void deleteFile(DeleteFileRequest request, StreamObserver<DeleteFileResponse> response) {
        reply(response, () -> {
            StorageRequestLog.field("requested_owner_user_id", request.getOwnerUserId());
            var id = parse(request.getFileId());
            files.delete(id, request.getOwnerUserId());
            return DeleteFileResponse.newBuilder().setFileId(id.toString()).setStatus(FileStatus.FILE_STATUS_DELETED).build();
        });
    }

    static FileMetadata toProto(InternalFileService.Stored f) {
        var builder = FileMetadata.newBuilder()
                .setFileId(f.fileId().toString())
                .setOwnerUserId(f.ownerUserId())
                .setVisibility(FileVisibility.valueOf("FILE_VISIBILITY_" + f.visibility().name()))
                .setPurpose(FilePurpose.valueOf(f.purpose().name()))
                .setStatus(FileStatus.FILE_STATUS_ACTIVE)
                .setOriginalFilename(f.originalFilename())
                .setContentType(f.contentType())
                .setSizeBytes(f.sizeBytes())
                .setChecksumSha256(f.checksum())
                .setCreatedAt(f.createdAt().toString())
                .setUpdatedAt(f.updatedAt().toString());
        if (f.publicUrl() != null) builder.setPublicUrl(f.publicUrl());
        return builder.build();
    }

    static UUID parse(String value) {
        StorageRequestLog.field("stage", "parse_file_id");
        try {
            UUID id = UUID.fromString(value);
            StorageRequestLog.field("file_id", id);
            return id;
        } catch (RuntimeException e) {
            throw Api.fail(400, "VALIDATION_FAILED");
        }
    }

    @FunctionalInterface
    interface Call<T> { T get() throws Exception; }

    private static <T> void reply(StreamObserver<T> response, Call<T> work) {
        try {
            response.onNext(work.get());
            response.onCompleted();
        } catch (Exception e) {
            response.onError(map(e));
        }
    }

    /** Maps internal failures to gRPC statuses without leaking storage internals. */
    static StatusRuntimeException map(Exception e) {
        StorageRequestLog.failure(e);
        if (e instanceof Api.Fault fault) {
            var status = switch (fault.status) {
                case 400 -> Status.INVALID_ARGUMENT;
                case 403 -> Status.PERMISSION_DENIED;
                case 404 -> Status.NOT_FOUND;
                case 412 -> Status.FAILED_PRECONDITION;
                case 413 -> Status.RESOURCE_EXHAUSTED;
                case 415 -> Status.INVALID_ARGUMENT;
                case 501 -> Status.UNIMPLEMENTED;
                default -> Status.INTERNAL;
            };
            return status.withDescription(safeMessage(fault)).asRuntimeException();
        }
        if (e instanceof IOException) {
            return Status.FAILED_PRECONDITION.withDescription("Storage backend unavailable").asRuntimeException();
        }
        return Status.INTERNAL.withDescription("Storage operation failed").asRuntimeException();
    }

    private static String safeMessage(Api.Fault fault) {
        return switch (fault.code) {
            case "NOT_FOUND" -> "File not found";
            case "FORBIDDEN" -> "Not allowed for this file";
            case "VALIDATION_FAILED" -> "Invalid request";
            case "NOT_PUBLIC" -> "File is not public";
            case "PUBLIC_URL_UNAVAILABLE" -> "Public URL base is missing or invalid";
            case "NOT_PRIVATE" -> "File is not private";
            case "PRESIGN_UNAVAILABLE" -> "Signed URLs are unavailable on this backend; use DownloadFile";
            case "FILE_TOO_LARGE" -> "File exceeds the size limit";
            case "UNSUPPORTED_MEDIA_TYPE" -> "Unsupported file type";
            case "FILE_CONTENT_MISMATCH" -> "File content does not match its extension";
            default -> "Storage operation failed";
        };
    }

    /** Client-streaming upload: metadata first, then chunks written to a bounded temp file. */
    static final class UploadObserver implements StreamObserver<UploadFileRequest> {
        private final StreamObserver<UploadFileResponse> response;
        private final InternalFileService files;
        private Path temp;
        private OutputStream out;
        private UploadMetadata metadata;
        private long size;
        private boolean finished;

        UploadObserver(StreamObserver<UploadFileResponse> response, InternalFileService files) {
            this.response = response; this.files = files;
        }

        @Override
        public void onNext(UploadFileRequest message) {
            if (finished) return;
            try {
                if (metadata == null) {
                    StorageRequestLog.field("stage", "upload_metadata");
                    if (!message.hasMetadata()) throw Api.fail(400, "VALIDATION_FAILED");
                    metadata = message.getMetadata();
                    StorageRequestLog.field("owner_user_id", metadata.getOwnerUserId());
                    StorageRequestLog.field("purpose", metadata.getPurpose().name());
                    StorageRequestLog.field("visibility", metadata.getVisibility().name().replace("FILE_VISIBILITY_", ""));
                    if (metadata.getOriginalFilename().isBlank()) throw Api.fail(400, "VALIDATION_FAILED");
                    if (metadata.getOwnerUserId() <= 0) throw Api.fail(400, "VALIDATION_FAILED");
                    if (metadata.getVisibility() == FileVisibility.FILE_VISIBILITY_UNSPECIFIED) throw Api.fail(400, "VALIDATION_FAILED");
                    if (metadata.getPurpose() == FilePurpose.FILE_PURPOSE_UNSPECIFIED) throw Api.fail(400, "VALIDATION_FAILED");
                    StorageRequestLog.field("stage", "receive_upload");
                    temp = Files.createTempFile("vigo-upload-", ".bin");
                    out = Files.newOutputStream(temp);
                    return;
                }
                if (message.hasMetadata()) throw Api.fail(400, "VALIDATION_FAILED");
                var chunk = message.getChunk();
                size += chunk.size();
                StorageRequestLog.field("size_bytes", size);
                if (size > InternalFileService.MAX_BYTES) throw Api.fail(413, "FILE_TOO_LARGE");
                chunk.writeTo(out);
            } catch (Exception e) {
                finished = true;
                closeQuietly();
                deleteQuietly();
                response.onError(map(e));
            }
        }

        @Override
        public void onError(Throwable t) {
            finished = true;
            closeQuietly();
            deleteQuietly();
        }

        @Override
        public void onCompleted() {
            if (finished) return;
            finished = true;
            try {
                if (metadata == null) throw Api.fail(400, "VALIDATION_FAILED");
                closeQuietly();
                InternalFileService.Stored stored;
                try (var in = Files.newInputStream(temp)) {
                    stored = files.upload(in,
                            metadata.getOwnerUserId(),
                            InternalFileService.Visibility.valueOf(metadata.getVisibility().name().replace("FILE_VISIBILITY_", "")),
                            InternalFileService.Purpose.valueOf(metadata.getPurpose().name()),
                            metadata.getOriginalFilename(), metadata.getContentType());
                }
                response.onNext(UploadFileResponse.newBuilder().setFile(toProto(stored)).build());
                response.onCompleted();
            } catch (Exception e) {
                response.onError(map(e));
            } finally {
                deleteQuietly();
            }
        }

        private void closeQuietly() {
            try {
                if (out != null) out.close();
            } catch (IOException e) {
                cleanupWarning("close", e);
            }
        }

        private void deleteQuietly() {
            try {
                if (temp != null) Files.deleteIfExists(temp);
            } catch (IOException e) {
                cleanupWarning("delete", e);
            }
        }

        private void cleanupWarning(String stage, IOException e) {
            log.atWarn().addKeyValue("event", "upload_cleanup_failed").addKeyValue("stage", stage)
                    .addKeyValue("reason", e.getClass().getSimpleName()).addKeyValue("size_bytes", size)
                    .log("Storage could not clean up the temporary upload.");
        }
    }
}
