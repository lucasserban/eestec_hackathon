package ro.ppc.filegrid.storage;

import ro.ppc.filegrid.common.StorageType;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Generic "flip one byte in place" for backends without random-access writes
 * (S3, FTP): stream the object to a temp file, flip, stream it back under the
 * same key. Constant heap; disk-bound.
 */
final class TamperSupport {

    private TamperSupport() {}

    static StorageEngine.TamperResult viaTempFile(StorageEngine engine, String key, long requestedOffset) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("filegrid-tamper-", ".bin");
            try (InputStream in = engine.retrieveStream(key)) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            long size = Files.size(tmp);
            if (size == 0) throw new StorageException(engine.type(), "cannot tamper an empty object");
            long offset = requestedOffset >= 0 && requestedOffset < size ? requestedOffset : size / 2;
            int original;
            int flipped;
            try (RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw")) {
                raf.seek(offset);
                original = raf.read();
                flipped = original ^ 0xFF;
                raf.seek(offset);
                raf.write(flipped);
            }
            try (InputStream in = Files.newInputStream(tmp)) {
                engine.storeStream(key, in, size);
            }
            return new StorageEngine.TamperResult(engine.type(), key, offset, original, flipped, size);
        } catch (IOException e) {
            throw new StorageException(engine.type(), "tamper failed: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
        }
    }

    static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    static StorageException wrap(StorageType type, String op, Exception e) {
        if (e instanceof StorageException se) return se;
        return new StorageException(type, op + " failed: " + e.getMessage(), e);
    }
}
