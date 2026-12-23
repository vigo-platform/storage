package ir.vigoapp.storage;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Local filesystem object store: development and tests.
 *
 * <p>Kept unchanged from the original implementation apart from the shared
 * {@link BlobStore} contract. Authorization still gates every read; the local
 * backend has no presigning, so callers fall back to streaming. Public and
 * private objects share one private directory because the filesystem itself is
 * never exposed as a web root.
 *
 * <p>New objects are written as {@code objects/<token>/<original filename>} with
 * a private per-object directory; legacy flat {@code objects/<token>} blobs stay
 * readable and deletable.
 */
@Component
@ConditionalOnProperty(name = "storage.backend", havingValue = "filesystem", matchIfMissing = true)
final class FileSystemBlobStore implements BlobStore {
    static final long MAX_BYTES = 20L * 1024 * 1024;
    private final Path root, stage, objects;

    FileSystemBlobStore(@Value("${storage.root}") String configured) throws IOException {
        root = Path.of(configured).toAbsolutePath().normalize();
        checkAncestors(root);
        Files.createDirectories(root); checkAncestors(root);
        directory(root);
        stage = directory(root.resolve("staged")); objects = directory(root.resolve("objects"));
        if (!Files.isWritable(root)) throw new IOException("Storage root must be writable by the service user");
    }

    private static Path directory(Path path) throws IOException {
        Files.createDirectories(path); checkAncestors(path);
        try { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------")); }
        catch (UnsupportedOperationException ignored) { /* Windows ACLs are an operator responsibility. */ }
        return path;
    }

    static void checkAncestors(Path path) throws IOException {
        for (Path p = path; p != null; p = p.getParent()) if (Files.isSymbolicLink(p)) throw new IOException("Symbolic link in storage path");
    }

    private Path resolve(Path dir, String key) throws IOException {
        if (!BlobStore.isValidKey(key)) throw new IOException("Invalid opaque blob key");
        int slash = key.indexOf('/');
        Path path;
        Path parent;
        if (slash < 0) {
            path = dir.resolve(key);
            parent = dir;
        } else {
            String token = key.substring(0, slash);
            String name = key.substring(slash + 1);
            Path tokenDir = dir.resolve(token);
            checkAncestors(tokenDir);
            if (Files.isSymbolicLink(tokenDir)) throw new IOException("Unsafe blob path");
            path = tokenDir.resolve(name);
            parent = tokenDir;
        }
        checkAncestors(dir);
        path = path.normalize();
        if (!path.startsWith(dir) || !path.getParent().equals(parent) || !path.getParent().equals(parent.normalize()))
            throw new IOException("Unsafe blob path");
        if (!path.startsWith(root) || Files.isSymbolicLink(path)) throw new IOException("Unsafe blob path");
        return path;
    }

    private Path resolveStage(Staged staged) throws IOException {
        String token = BlobStore.stageToken(staged.key());
        Path expected = resolve(stage, token);
        if (staged.path() == null || !staged.path().toAbsolutePath().normalize().equals(expected))
            throw new IOException("Foreign stage");
        return expected;
    }

    public Staged put(InputStream input) throws IOException {
        return putWithKey(input, BlobStore.newToken());
    }

    public Staged put(InputStream input, String filename) throws IOException {
        if (!BlobStore.isValidFilename(filename)) throw Api.fail(400, "VALIDATION_FAILED");
        return putWithKey(input, BlobStore.newToken() + "/" + filename);
    }

    private Staged putWithKey(InputStream input, String key) throws IOException {
        String token = BlobStore.stageToken(key);
        Path path = resolve(stage, token);
        long size = 0; MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[16384]; int count;
            while ((count = input.read(buffer)) != -1) {
                size += count; if (size > MAX_BYTES) throw Api.fail(413, "FILE_TOO_LARGE");
                digest.update(buffer, 0, count); ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, count);
                while (bytes.hasRemaining()) out.write(bytes);
            }
            out.force(true);
        } catch (IOException | RuntimeException e) { Files.deleteIfExists(path); throw e; }
        try { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")); }
        catch (UnsupportedOperationException ignored) { }
        if (size == 0) { Files.deleteIfExists(path); throw Api.fail(400, "FILE_CONTENT_MISMATCH"); }
        return new Staged(key, path, size, HexFormat.of().formatHex(digest.digest()));
    }

    public void promote(Staged staged, Visibility visibility) throws IOException {
        promote(staged, visibility, null);
    }

    public void promote(Staged staged, Visibility visibility, String contentType) throws IOException {
        Path source = resolveStage(staged);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing staged object");
        Path target = resolve(objects, staged.key());
        Path parent = target.getParent();
        if (!parent.equals(objects)) {
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(parent);
                try { Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------")); }
                catch (UnsupportedOperationException ignored) { }
            }
            checkAncestors(parent);
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent))
                throw new IOException("Unsafe blob directory");
        }
        // Atomic no-clobber publication on one filesystem. ATOMIC_MOVE alone may replace on Unix.
        Files.createLink(target, source);
        Files.delete(source);
        try (FileChannel dir = FileChannel.open(parent, StandardOpenOption.READ)) { dir.force(true); }
        catch (java.nio.file.AccessDeniedException | UnsupportedOperationException ignored) { /* Directory fsync unavailable on Windows. */ }
    }

    public void discardStage(Staged staged) throws IOException {
        Path path = resolveStage(staged); Files.deleteIfExists(path);
    }

    // Package-private compensation only. Caller must prove this operation's new blob has no DB reference.
    public void discardUnreferenced(Staged staged) throws IOException {
        discardUnreferenced(staged, Visibility.PRIVATE);
    }

    public void discardUnreferenced(Staged staged, Visibility visibility) throws IOException {
        Path path = resolve(objects, staged.key());
        Files.deleteIfExists(path);
        deleteEmptyTokenDirectory(path);
    }

    public InputStream open(String key, Visibility visibility) throws IOException { return Files.newInputStream(resolve(objects, key), LinkOption.NOFOLLOW_LINKS); }
    public boolean exists(String key, Visibility visibility) throws IOException { return Files.isRegularFile(resolve(objects, key), LinkOption.NOFOLLOW_LINKS); }

    public long size(String key, Visibility visibility) throws IOException {
        Path path = resolve(objects, key); if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException(); return Files.size(path);
    }

    /** The local backend cannot issue capability URLs; callers stream instead. */
    public String presignedGet(String key, Visibility visibility, Duration ttl) { return null; }

    public void delete(String key, Visibility visibility) throws IOException {
        Path path = resolve(objects, key);
        Files.deleteIfExists(path);
        deleteEmptyTokenDirectory(path);
    }

    private void deleteEmptyTokenDirectory(Path objectPath) {
        Path parent = objectPath.getParent();
        if (parent == null || parent.equals(objects) || !parent.getParent().equals(objects)) return;
        try { Files.deleteIfExists(parent); }
        catch (DirectoryNotEmptyException ignored) { }
        catch (IOException ignored) { /* Best-effort cleanup of the per-file directory. */ }
    }

    public String backend() { return "filesystem"; }

    /** Ready when the root is writable and the promoted-object directory exists. */
    public boolean isReady() {
        try {
            checkAncestors(root);
            return Files.isDirectory(root) && Files.isWritable(root) && Files.isDirectory(objects);
        } catch (IOException e) {
            return false;
        }
    }
}
