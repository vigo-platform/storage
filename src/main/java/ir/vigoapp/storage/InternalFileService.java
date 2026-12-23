package ir.vigoapp.storage;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Internal file service. Reached only through the gRPC contract; there is no
 * HTTP surface.
 *
 * <p>Storage deliberately performs <strong>no business authorization</strong>.
 * It records who owns a file and which users were granted read access, and it
 * refuses to hand out a private capability for a file that does not exist, is
 * deleted, or is public. Deciding whether a user may read a document is the
 * calling service's job, done before the call.
 */
@Service
class InternalFileService {
    private static final Logger log = LoggerFactory.getLogger(InternalFileService.class);
    static final long MAX_BYTES = 20L * 1024 * 1024;

    enum Visibility { PUBLIC, PRIVATE }
    enum Purpose { PROFILE_IMAGE, COACH_CERTIFICATE, ATHLETE_PROGRAM, INTERNAL_DOCUMENT }

    record Stored(UUID fileId, long ownerUserId, Visibility visibility, Purpose purpose, String status,
                  String originalFilename, String contentType, long sizeBytes, String checksum,
                  String publicUrl, Instant createdAt, Instant updatedAt) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BlobStore blobs;
    private final FileValidator validator;
    private final String publicBaseUrl;
    private final Duration defaultTtl;
    private final Duration maxTtl;

    InternalFileService(JdbcTemplate db, TransactionTemplate tx, BlobStore blobs, FileValidator validator,
                        @Value("${storage.public-base-url:}") String publicBaseUrl,
                        @Value("${storage.presign-ttl:PT15M}") Duration defaultTtl,
                        @Value("${storage.presign-max-ttl:PT1H}") Duration maxTtl) {
        this.db = db; this.tx = tx; this.blobs = blobs; this.validator = validator;
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.strip().replaceAll("/+$", "");
        if (defaultTtl.isZero() || defaultTtl.isNegative()) throw new IllegalArgumentException("Presign TTL must be positive");
        if (maxTtl.compareTo(defaultTtl) < 0) throw new IllegalArgumentException("Max presign TTL must be at least the default");
        this.defaultTtl = defaultTtl; this.maxTtl = maxTtl;
    }

    /**
     * Streams an upload, validates the real bytes, then writes metadata and bytes.
     * The caller has already decided who the owner is; this method never derives
     * identity from file content.
     */
    Stored upload(InputStream input, long ownerUserId, Visibility visibility, Purpose purpose,
                  String originalFilename, String declaredContentType) throws IOException {
        if (ownerUserId <= 0) throw Api.fail(400, "VALIDATION_FAILED");
        if (visibility == null || purpose == null) throw Api.fail(400, "VALIDATION_FAILED");

        BlobStore.Staged staged;
        StorageRequestLog.field("stage", "stage_upload");
        try (input) {
            // Reject a misconfigured PUBLIC upload before writing bytes or metadata.
            if (visibility == Visibility.PUBLIC) requirePublicBaseUrl();
            String storedName = FileValidator.sanitize(originalFilename);
            staged = blobs.put(input, storedName);
        }
        boolean promoted = false;
        try {
            StorageRequestLog.field("stage", "validate_content");
            var valid = validator.validate(staged, originalFilename);
            StorageRequestLog.field("content_type", valid.mime());
            StorageRequestLog.field("stage", "promote_blob");
            blobs.promote(staged, BlobStore.Visibility.valueOf(visibility.name()), valid.mime());
            promoted = true;
            UUID id = UUID.randomUUID();
            StorageRequestLog.field("file_id", id);
            StorageRequestLog.field("stage", "insert_metadata");
            Instant now = Instant.now();
            tx.executeWithoutResult(s -> db.update("""
                    insert into file_assets(file_id,owner_user_id,visibility,purpose,status,object_key,
                        storage_backend,original_filename,content_type,size_bytes,checksum_sha256,created_at,updated_at)
                    values(?,?,?,?,'ACTIVE',?,?,?,?,?,?,?,?)
                    """, id, ownerUserId, visibility.name(), purpose.name(), staged.key(), blobs.backend(),
                    valid.name(), valid.mime(), staged.size(), staged.sha256(), Timestamp.from(now), Timestamp.from(now)));
            return metadata(id);
        } catch (IOException | RuntimeException e) {
            compensate(staged, visibility, promoted);
            throw e;
        }
    }

    private void compensate(BlobStore.Staged staged, Visibility visibility, boolean promoted) {
        try {
            if (promoted) {
                Boolean referenced = tx.execute(s -> db.queryForObject(
                        "select exists(select 1 from file_assets where object_key=?)", Boolean.class, staged.key()));
                if (Boolean.FALSE.equals(referenced))
                    blobs.discardUnreferenced(staged, BlobStore.Visibility.valueOf(visibility.name()));
            } else {
                blobs.discardStage(staged);
            }
        } catch (Exception cleanup) {
            log.atWarn().addKeyValue("event", "file_compensation_deferred").addKeyValue("result", "FAILURE")
                    .addKeyValue("storage_backend", blobs.backend()).addKeyValue("promoted", promoted)
                    .addKeyValue("reason", cleanup.getClass().getSimpleName())
                    .log("File compensation deferred. Reconciliation required.");
        }
    }

    Stored metadata(UUID fileId) {
        var row = metadataRow(fileId);
        var visibility = Visibility.valueOf((String) row.get("visibility"));
        String publicUrl = visibility == Visibility.PUBLIC ? publicUrlForKey((String) row.get("object_key")) : null;
        return new Stored((UUID) row.get("file_id"), ((Number) row.get("owner_user_id")).longValue(), visibility,
                Purpose.valueOf((String) row.get("purpose")), (String) row.get("status"),
                (String) row.get("original_filename"), (String) row.get("content_type"),
                ((Number) row.get("size_bytes")).longValue(), (String) row.get("checksum_sha256"),
                publicUrl, ((Timestamp) row.get("created_at")).toInstant(), ((Timestamp) row.get("updated_at")).toInstant());
    }

    /** Stable public reference. Only reachable for PUBLIC files; PRIVATE is rejected. */
    String publicUrl(UUID fileId) {
        var row = metadataRow(fileId);
        if (!Visibility.PUBLIC.name().equals(row.get("visibility"))) throw Api.fail(412, "NOT_PUBLIC");
        return publicUrlForKey((String) row.get("object_key"));
    }

    private String publicUrlForKey(String key) {
        return requirePublicBaseUrl() + "/" + encodePath(BlobStore.objectKey(key, BlobStore.Visibility.PUBLIC));
    }

    /** Percent-encodes user-visible path segments without touching '/' separators. */
    private static String encodePath(String path) {
        StringBuilder encoded = new StringBuilder(path.length());
        for (byte raw : path.getBytes(StandardCharsets.UTF_8)) {
            int b = raw & 0xff;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '.' || b == '_' || b == '~' || b == '/') {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(Character.toUpperCase(Character.forDigit((b >>> 4) & 0xf, 16)))
                        .append(Character.toUpperCase(Character.forDigit(b & 0xf, 16)));
            }
        }
        return encoded.toString();
    }

    private String requirePublicBaseUrl() {
        URI base;
        try {
            base = URI.create(publicBaseUrl);
        } catch (IllegalArgumentException ex) {
            throw Api.fail(412, "PUBLIC_URL_UNAVAILABLE");
        }
        if (!("https".equalsIgnoreCase(base.getScheme()) || "http".equalsIgnoreCase(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw Api.fail(412, "PUBLIC_URL_UNAVAILABLE");
        }
        return publicBaseUrl;
    }

    /**
     * Short-lived capability for a PRIVATE file. The caller authorized the user
     * before this call; Storage only issues the signed link.
     */
    Map.Entry<String, Instant> privateDownloadUrl(UUID fileId, Duration requested) throws IOException {
        var row = metadataRow(fileId);
        var visibility = Visibility.valueOf((String) row.get("visibility"));
        if (visibility != Visibility.PRIVATE) throw Api.fail(412, "NOT_PRIVATE");
        Duration ttl = requested == null || requested.isZero() ? defaultTtl : requested;
        if (ttl.compareTo(maxTtl) > 0) ttl = maxTtl;
        StorageRequestLog.field("ttl_seconds", ttl.toSeconds());
        StorageRequestLog.field("stage", "presign_url");
        String key = (String) row.get("object_key");
        String url = blobs.presignedGet(key, BlobStore.Visibility.PRIVATE, ttl);
        if (url == null) {
            // Filesystem backend cannot sign; the calling service streams through
            // its own authenticated endpoint. Never mark this as a permanent link.
            throw Api.fail(501, "PRESIGN_UNAVAILABLE");
        }
        return Map.entry(url, Instant.now().plus(ttl));
    }

    /** Streams bytes for a caller that already authorized the user (filesystem backend). */
    InputStream openPrivate(UUID fileId) throws IOException {
        var row = metadataRow(fileId);
        if (!Visibility.PRIVATE.name().equals(row.get("visibility"))) throw Api.fail(412, "NOT_PRIVATE");
        String key = (String) row.get("object_key");
        StorageRequestLog.field("stage", "open_blob");
        if (!blobs.exists(key, BlobStore.Visibility.PRIVATE)) throw new IllegalStateException("Committed object missing");
        return blobs.open(key, BlobStore.Visibility.PRIVATE);
    }

    void delete(UUID fileId, long ownerUserId) throws IOException {
        var row = metadataRow(fileId);
        long owner = ((Number) row.get("owner_user_id")).longValue();
        if (owner != ownerUserId) throw Api.fail(403, "FORBIDDEN");
        StorageRequestLog.field("stage", "mark_deleted");
        tx.executeWithoutResult(s -> db.update(
                "update file_assets set status='DELETED',deleted_at=?,updated_at=? where file_id=?",
                Timestamp.from(Instant.now()), Timestamp.from(Instant.now()), fileId));
        StorageRequestLog.field("stage", "delete_blob");
        blobs.delete((String) row.get("object_key"), BlobStore.Visibility.valueOf((String) row.get("visibility")));
    }

    void grant(UUID fileId, long userId, long grantedBy) {
        metadataRow(fileId);
        try {
            db.update("insert into file_asset_grants(file_id,user_id,granted_by,created_at) values(?,?,?,?)",
                    fileId, userId, grantedBy, Timestamp.from(Instant.now()));
        } catch (org.springframework.dao.DataIntegrityViolationException duplicate) {
            // Idempotent by design: re-granting is not an error.
        }
    }

    boolean hasGrant(UUID fileId, long userId) {
        Integer count = db.queryForObject(
                "select count(*) from file_asset_grants where file_id=? and user_id=?", Integer.class, fileId, userId);
        return count != null && count > 0;
    }

    private Map<String, Object> metadataRow(UUID fileId) {
        StorageRequestLog.field("stage", "read_metadata");
        var rows = db.queryForList(
                "select * from file_assets where file_id=? and status='ACTIVE'", fileId);
        if (rows.isEmpty()) throw Api.fail(404, "NOT_FOUND");
        var row = rows.getFirst();
        recordMetadata(row);
        return row;
    }

    private static void recordMetadata(Map<String, Object> row) {
        StorageRequestLog.field("owner_user_id", row.get("owner_user_id"));
        StorageRequestLog.field("purpose", row.get("purpose"));
        StorageRequestLog.field("visibility", row.get("visibility"));
        StorageRequestLog.field("size_bytes", row.get("size_bytes"));
        StorageRequestLog.field("content_type", row.get("content_type"));
        StorageRequestLog.field("stage", "check_file_access");
    }
}
