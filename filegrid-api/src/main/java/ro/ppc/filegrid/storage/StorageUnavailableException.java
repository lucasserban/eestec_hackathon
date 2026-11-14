package ro.ppc.filegrid.storage;

import java.util.Map;

/** Primary and fallback storage both failed: the request cannot be confirmed. */
public class StorageUnavailableException extends RuntimeException {

    private final transient Map<String, Object> details;

    public StorageUnavailableException(String message, Map<String, Object> details, Throwable cause) {
        super(message, cause);
        this.details = details;
    }

    public Map<String, Object> details() { return details == null ? Map.of() : details; }
}
