package ro.ppc.filegrid.upload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

/** Test bridge to the package-private chunk assembler. */
public final class ChunkAssemblyAccess {

    private ChunkAssemblyAccess() {}

    public static InputStream open(Path dir, int chunks, long size) throws IOException {
        return UploadService.chunkedSource(dir, chunks, size).open();
    }
}
