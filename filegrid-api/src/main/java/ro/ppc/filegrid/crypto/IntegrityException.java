package ro.ppc.filegrid.crypto;

import java.io.IOException;

/** Ciphertext failed authentication (tampered, truncated or reordered). */
public class IntegrityException extends IOException {

    private final long segmentIndex;

    public IntegrityException(String message, long segmentIndex, Throwable cause) {
        super(message, cause);
        this.segmentIndex = segmentIndex;
    }

    public long segmentIndex() { return segmentIndex; }
}
