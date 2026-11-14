package ro.ppc.filegrid.files;

import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A source that can be (re)opened from the start: every storage attempt —
 * retry or failover — re-streams the content without ever holding it in heap
 * (files on disk / spooled multipart parts / tiny in-memory meter payloads).
 */
public interface ReplayableSource {

    InputStream open() throws IOException;

    long size();

    static ReplayableSource ofBytes(byte[] data) {
        return new ReplayableSource() {
            @Override public InputStream open() { return new ByteArrayInputStream(data); }
            @Override public long size() { return data.length; }
        };
    }

    static ReplayableSource ofFile(Path path) throws IOException {
        long size = Files.size(path);
        return new ReplayableSource() {
            @Override public InputStream open() throws IOException { return Files.newInputStream(path); }
            @Override public long size() { return size; }
        };
    }

    static ReplayableSource ofMultipart(MultipartFile file) {
        return new ReplayableSource() {
            @Override public InputStream open() throws IOException { return file.getInputStream(); }
            @Override public long size() { return file.getSize(); }
        };
    }
}
