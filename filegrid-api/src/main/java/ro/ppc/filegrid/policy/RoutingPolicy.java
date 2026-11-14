package ro.ppc.filegrid.policy;

import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;

import java.time.Instant;

public record RoutingPolicy(
        FileCategory category,
        StorageType primaryStorage,
        StorageType fallbackStorage,
        boolean encryptionRequired,
        int maxRetries,
        int version,
        Instant updatedAt,
        String updatedBy) {
}
