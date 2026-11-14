package ro.ppc.filegrid.common;

import org.springframework.http.HttpStatus;

import java.util.Locale;

/** The four data categories FileGrid guarantees, with their size envelopes. */
public enum FileCategory {

    /** 1–50 KB JSON, pushed by smart meters. Zero loss, zero duplication. */
    METER_READINGS("Meter readings", false, 64L * 1024, "meter"),
    /** 1–10 MB logs / COMTRADE. Immediately available to dispatch. */
    FAULT_RECORDS("Fault records", true, 100L * 1024 * 1024, "fault"),
    /** 0.1–10 MB PDFs / images with personal data. Always encrypted + audited. */
    CONNECTION_DOCS("Connection documents", true, 50L * 1024 * 1024, "docs"),
    /** 100 MB – 1 GB+ videos over unstable links. Resumable, constant memory. */
    DRONE_VIDEOS("Drone inspection videos", true, 20L * 1024 * 1024 * 1024, "drone");

    private final String displayName;
    private final boolean manualUpload;
    private final long maxSizeBytes;
    private final String bulkheadName;

    FileCategory(String displayName, boolean manualUpload, long maxSizeBytes, String bulkheadName) {
        this.displayName = displayName;
        this.manualUpload = manualUpload;
        this.maxSizeBytes = maxSizeBytes;
        this.bulkheadName = bulkheadName;
    }

    public String displayName() { return displayName; }
    public boolean manualUpload() { return manualUpload; }
    public long maxSizeBytes() { return maxSizeBytes; }
    public String bulkheadName() { return bulkheadName; }

    public static FileCategory parse(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CATEGORY", "category is required");
        }
        try {
            return FileCategory.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CATEGORY",
                    "Unknown category '" + value + "'. Expected one of METER_READINGS, FAULT_RECORDS, CONNECTION_DOCS, DRONE_VIDEOS");
        }
    }
}
