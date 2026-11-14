package ro.ppc.filegrid.storage;

import ro.ppc.filegrid.common.StorageType;

import java.io.InputStream;

/**
 * Unified storage abstraction. Every implementation streams: no method may
 * buffer a whole object in memory (constant heap regardless of file size).
 */
public interface StorageEngine {

    StorageType type();

    /**
     * Streams {@code in} into the backend under {@code key}. The write must be
     * atomic from a reader's point of view (no partially visible objects).
     *
     * @param contentLength exact length when known, otherwise -1
     * @return number of bytes written
     */
    long storeStream(String key, InputStream in, long contentLength);

    /** Opens a stream over the stored bytes. The caller must close it. */
    InputStream retrieveStream(String key);

    void delete(String key);

    HealthStatus healthCheck();

    /**
     * Chaos/demo hook: flips one byte of the stored object directly inside the
     * backend, bypassing FileGrid's metadata — simulates silent corruption or an
     * attacker editing storage.
     */
    TamperResult tamper(String key, long offset);

    record HealthStatus(boolean up, double latencyMs, String detail) {}

    record TamperResult(StorageType storage, String key, long offset, int originalByte, int newByte, long objectSize) {}
}
