package ir.vigoapp.storage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

/**
 * Object storage contract. New objects use a random token directory plus the
 * validated original filename (for example {@code <uuid>/plan.pdf}) so the
 * stored object keeps the user's filename and extension without collisions.
 * Legacy objects stored under a bare 32-character hex token remain readable.
 *
 * <p>Two implementations share this contract: the local filesystem (development
 * and tests) and S3-compatible object storage (ParsPack). Uploads always stage
 * locally first so {@link FileValidator} can inspect real bytes before anything
 * is promoted to its permanent location.
 */
interface BlobStore {
    /** Value prefix separating public from private objects. Never trust a caller-provided prefix. */
    enum Visibility { PUBLIC, PRIVATE }

    /** Shared by S3 operations and the public URL so both address the same object. */
    static String objectKey(String key, Visibility visibility) {
        if (!isValidKey(key)) throw Api.fail(400, "VALIDATION_FAILED");
        return (visibility == Visibility.PUBLIC ? "public/" : "private/") + key;
    }

    /**
     * Accepts both the legacy bare hex token and the current
     * {@code <32-hex-token>/<filename>} key. The filename must be a single safe
     * path segment so user input can never escape the object directory.
     */
    static boolean isValidKey(String key) {
        if (key == null) return false;
        if (isHexToken(key)) return true;
        int slash = key.indexOf('/');
        if (slash != 32 || key.indexOf('/', slash + 1) != -1) return false;
        return isHexToken(key.substring(0, slash)) && isValidFilename(key.substring(slash + 1));
    }

    static boolean isHexToken(String value) {
        return value != null && value.matches("[a-f0-9]{32}");
    }

    static boolean isValidFilename(String name) {
        if (name == null || name.isBlank() || name.length() > 255) return false;
        if (name.getBytes(StandardCharsets.UTF_8).length > 255) return false;
        if (name.equals(".") || name.equals("..")) return false;
        if (name.endsWith(".") || name.endsWith(" ")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || Character.isISOControl(c)) return false;
            if (Character.getType(c) == Character.FORMAT) return false;
            if ("/\\<>:\"|?*;".indexOf(c) >= 0) return false;
        }
        String base = name;
        int dot = base.indexOf('.');
        if (dot >= 0) base = base.substring(0, dot);
        return !base.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])");
    }

    static String newToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** The staging file always uses the flat random token, even when the final key has a filename. */
    static String stageToken(String key) {
        if (!isValidKey(key)) throw Api.fail(400, "VALIDATION_FAILED");
        int slash = key.indexOf('/');
        return slash < 0 ? key : key.substring(0, slash);
    }

    /** Legacy-compatible staging under a bare hex key. */
    default Staged put(InputStream input) throws IOException { throw new UnsupportedOperationException(); }

    /** Stages bytes destined for {@code <new-token>/<filename>}. */
    default Staged put(InputStream input, String filename) throws IOException { throw new UnsupportedOperationException(); }

    /** Promotes a validated staged object to permanent storage under the given visibility. */
    void promote(Staged staged, Visibility visibility) throws IOException;

    /** Promotes with the validated MIME type so S3 serves the right Content-Type. */
    default void promote(Staged staged, Visibility visibility, String contentType) throws IOException {
        promote(staged, visibility);
    }

    /** Removes a staged object that never became permanent. */
    void discardStage(Staged staged) throws IOException;

    /**
     * Compensation only: caller must have proven in a fresh transaction that no
     * database row references this key.
     */
    void discardUnreferenced(Staged staged) throws IOException;

    /** Visibility-aware compensation so PUBLIC objects are not deleted under the PRIVATE prefix. */
    default void discardUnreferenced(Staged staged, Visibility visibility) throws IOException {
        discardUnreferenced(staged);
    }

    InputStream open(String key, Visibility visibility) throws IOException;

    boolean exists(String key, Visibility visibility) throws IOException;

    long size(String key, Visibility visibility) throws IOException;

    /**
     * Time-limited direct download URL. Private objects must only be presigned
     * after the caller has authorized the request.
     */
    String presignedGet(String key, Visibility visibility, Duration ttl) throws IOException;

    /** Removes a permanent object (soft-deleted metadata never calls this). */
    void delete(String key, Visibility visibility) throws IOException;

    /** Identifier persisted with metadata so reads go back to the writing backend. */
    String backend();

    /**
     * Whether this backend can serve requests right now.
     *
     * <p>Readiness is deliberately defined by the adapter, not by the health check:
     * the filesystem adapter needs its objects directory, while the S3 adapter only
     * keeps a local staging directory and stores objects remotely. A shared check
     * that assumes one layout reports a healthy backend as down.
     */
    boolean isReady();

    record Staged(String key, Path path, long size, String sha256) {}
}
