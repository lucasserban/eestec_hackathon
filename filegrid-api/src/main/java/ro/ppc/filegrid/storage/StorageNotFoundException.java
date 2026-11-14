package ro.ppc.filegrid.storage;

import ro.ppc.filegrid.common.StorageType;

/** The backend is reachable but the object does not exist (deleted / lost). */
public class StorageNotFoundException extends StorageException {

    public StorageNotFoundException(StorageType storage, String key) {
        super(storage, "object not found: " + key);
    }
}
