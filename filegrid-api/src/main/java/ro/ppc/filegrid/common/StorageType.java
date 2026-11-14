package ro.ppc.filegrid.common;

import org.springframework.http.HttpStatus;

import java.util.Locale;

public enum StorageType {
    S3, FTP, DB;

    public static StorageType parse(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STORAGE", "storage is required");
        }
        try {
            return StorageType.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STORAGE",
                    "Unknown storage '" + value + "'. Expected S3, FTP or DB");
        }
    }
}
