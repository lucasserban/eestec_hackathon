package ro.ppc.filegrid.storage;

import ro.ppc.filegrid.common.StorageType;

/** A storage backend failed (unreachable, timeout, protocol error ...). */
public class StorageException extends RuntimeException {

    private final StorageType storage;

    public StorageException(StorageType storage, String message, Throwable cause) {
        super(storage + ": " + message, cause);
        this.storage = storage;
    }

    public StorageException(StorageType storage, String message) {
        this(storage, message, null);
    }

    public StorageType storage() { return storage; }
}
