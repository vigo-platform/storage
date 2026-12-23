package ir.vigoapp.storage;

import static org.assertj.core.api.Assertions.*;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class FileSystemBlobStoreTest {
    @TempDir Path root;
    @Test void roundTripIsImmutableAndCountsActualBytes() throws Exception {
        var store=new FileSystemBlobStore(root.toString());byte[] bytes="برنامه exercise".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var staged=store.put(new ByteArrayInputStream(bytes));assertThat(staged.size()).isEqualTo(bytes.length);
        assertThat(staged.sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertThat(store.exists(staged.key(),BlobStore.Visibility.PRIVATE)).isFalse();store.promote(staged,BlobStore.Visibility.PRIVATE);
        assertThat(store.exists(staged.key(),BlobStore.Visibility.PRIVATE)).isTrue();assertThat(store.size(staged.key(),BlobStore.Visibility.PRIVATE)).isEqualTo(bytes.length);
        try(var in=store.open(staged.key(),BlobStore.Visibility.PRIVATE)){assertThat(in.readAllBytes()).isEqualTo(bytes);}
        assertThatThrownBy(()->store.promote(staged,BlobStore.Visibility.PRIVATE)).isInstanceOf(IOException.class);
    }
    @Test void namedUploadKeepsOriginalFilenameAndExtension() throws Exception {
        var store=new FileSystemBlobStore(root.toString());byte[] bytes="program".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var staged=store.put(new ByteArrayInputStream(bytes),"برنامه تمرین.pdf");
        assertThat(staged.key()).matches("[a-f0-9]{32}/برنامه تمرین\\.pdf");
        store.promote(staged,BlobStore.Visibility.PRIVATE,"application/pdf");
        String token=staged.key().substring(0,32), name="برنامه تمرین.pdf";
        Path stored=root.resolve("objects").resolve(token).resolve(name);
        assertThat(Files.isRegularFile(stored)).isTrue();
        assertThat(stored.getFileName().toString()).isEqualTo(name);
        assertThat(store.exists(staged.key(),BlobStore.Visibility.PRIVATE)).isTrue();
        try(var in=store.open(staged.key(),BlobStore.Visibility.PRIVATE)){assertThat(in.readAllBytes()).isEqualTo(bytes);}
        store.delete(staged.key(),BlobStore.Visibility.PRIVATE);
        assertThat(store.exists(staged.key(),BlobStore.Visibility.PRIVATE)).isFalse();
        assertThat(Files.exists(root.resolve("objects").resolve(token))).isFalse();
    }
    @Test void sameFilenameUploadsGetDistinctDirectories() throws Exception {
        var store=new FileSystemBlobStore(root.toString());
        var first=store.put(new ByteArrayInputStream("one".getBytes()),"report.txt");
        var second=store.put(new ByteArrayInputStream("two".getBytes()),"report.txt");
        assertThat(first.key()).isNotEqualTo(second.key());
        assertThat(first.key()).endsWith("/report.txt");
        assertThat(second.key()).endsWith("/report.txt");
        store.promote(first,BlobStore.Visibility.PRIVATE);store.promote(second,BlobStore.Visibility.PRIVATE);
        try(var in=store.open(first.key(),BlobStore.Visibility.PRIVATE)){assertThat(new String(in.readAllBytes())).isEqualTo("one");}
        try(var in=store.open(second.key(),BlobStore.Visibility.PRIVATE)){assertThat(new String(in.readAllBytes())).isEqualTo("two");}
    }
    @Test void traversalAndForeignKeysAreRejected() throws Exception {
        var store=new FileSystemBlobStore(root.toString());
        for(String key:new String[]{"../secret","/etc/passwd","a\\b","file.txt","","A".repeat(32),
                "0123456789abcdef0123456789abcdef/../secret","0123456789abcdef0123456789abcdef/a/b.txt",
                "0123456789abcdef0123456789abcdef/..","0123456789abcdef0123456789abcdef/bad?.txt"})
            assertThatThrownBy(()->store.open(key,BlobStore.Visibility.PRIVATE)).isInstanceOf(IOException.class);
        for(String filename:new String[]{"../evil.txt","a/b.txt","a\\b.txt","bad?.txt",".","..","CON.txt"})
            assertThatThrownBy(()->store.put(new ByteArrayInputStream(new byte[]{1}),filename))
                    .isInstanceOfSatisfying(Api.Fault.class,e->assertThat(e.status).isEqualTo(400));
    }
    @Test void actualStreamingLimitRejectsOversizeAndCleansOnlyStage() throws Exception {
        var store=new FileSystemBlobStore(root.toString());
        InputStream oversized=new InputStream(){long n;public int read(){return n++<=FileSystemBlobStore.MAX_BYTES?65:-1;}};
        assertThatThrownBy(()->store.put(oversized)).isInstanceOfSatisfying(Api.Fault.class,e->assertThat(e.code).isEqualTo("FILE_TOO_LARGE"));
        try(var paths=Files.list(root.resolve("staged"))){assertThat(paths.count()).isZero();}
    }
    @Test void emptyContentRejected() throws Exception {
        var store=new FileSystemBlobStore(root.toString());assertThatThrownBy(()->store.put(InputStream.nullInputStream())).isInstanceOf(Api.Fault.class);
    }
    @Test void symbolicLinkRootIsRejectedWhenSupported() throws Exception {
        Path target=Files.createDirectory(root.resolve("target")),link=root.resolve("link");
        try{Files.createSymbolicLink(link,target);}catch(IOException|UnsupportedOperationException e){Assumptions.abort("Symlink privilege unavailable");}
        assertThatThrownBy(()->new FileSystemBlobStore(link.toString())).isInstanceOf(IOException.class);
    }
    @Test void compensationCannotTouchForeignStage()throws Exception{
        var store=new FileSystemBlobStore(root.toString());var staged=store.put(new ByteArrayInputStream(new byte[]{1}));
        var forged=new BlobStore.Staged(staged.key(),root.resolve("foreign"),1,"");
        assertThatThrownBy(()->store.discardStage(forged)).isInstanceOf(IOException.class);assertThat(Files.exists(staged.path())).isTrue();
    }
}
