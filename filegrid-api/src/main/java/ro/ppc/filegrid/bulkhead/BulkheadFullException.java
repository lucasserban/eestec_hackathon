package ro.ppc.filegrid.bulkhead;

import ro.ppc.filegrid.common.FileCategory;

/** The category's dedicated executor and queue are full: shed load (HTTP 429). */
public class BulkheadFullException extends RuntimeException {

    private final FileCategory category;

    public BulkheadFullException(FileCategory category) {
        super("The " + category + " pipeline is saturated; retry shortly (other categories are unaffected)");
        this.category = category;
    }

    public FileCategory category() { return category; }
}
