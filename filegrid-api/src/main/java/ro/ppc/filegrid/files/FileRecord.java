package ro.ppc.filegrid.files;

import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Row of files_metadata (internal; contains the wrapped data key). */
public record FileRecord(
        UUID id,
        FileCategory category,
        String originalName,
        String contentType,
        long sizeBytes,
        long storedSizeBytes,
        String originalSha256,
        String storedSha256,
        boolean encrypted,
        String encryptionAlg,
        String wrappedDek,
        String keyId,
        StorageType storageBackend,
        String storageKey,
        StorageType intendedStorage,
        boolean failover,
        String status,
        String region,
        String severity,
        Map<String, Object> attributes,
        String uploadedBy,
        String traceId,
        String idempotencyKey,
        Instant createdAt,
        Instant lastVerifiedAt,
        Boolean lastVerifyOk,
        Map<String, Object> integrityReport) {

    public static final String AVAILABLE = "AVAILABLE";
    public static final String CORRUPTED = "CORRUPTED";

    /** Public view: never exposes key material. */
    public record View(UUID id, FileCategory category, String originalName, String contentType, long sizeBytes,
                       long storedSizeBytes, String originalSha256, String storedSha256, boolean encrypted,
                       String encryptionAlg, StorageType storageBackend, String storageKey, StorageType intendedStorage,
                       boolean failover, String status, String region, String severity, Map<String, Object> attributes,
                       String uploadedBy, String traceId, Instant createdAt, Instant lastVerifiedAt,
                       Boolean lastVerifyOk, Map<String, Object> integrityReport) {}

    public View view() {
        return new View(id, category, originalName, contentType, sizeBytes, storedSizeBytes, originalSha256,
                storedSha256, encrypted, encryptionAlg, storageBackend, storageKey, intendedStorage, failover, status,
                region, severity, attributes, uploadedBy, traceId, createdAt, lastVerifiedAt, lastVerifyOk,
                integrityReport);
    }
}
