package ro.ppc.filegrid.common;

import org.springframework.http.HttpStatus;

import java.util.Locale;

/** Rețele Electrice România distribution areas. */
public enum Region {
    MUNTENIA("Muntenia"), BANAT("Banat"), DOBROGEA("Dobrogea");

    private final String label;

    Region(String label) { this.label = label; }

    public String label() { return label; }

    public static Region parse(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REGION", "region is required");
        }
        try {
            return Region.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REGION",
                    "Unknown region '" + value + "'. Expected Muntenia, Banat or Dobrogea");
        }
    }

    /** Lenient variant for optional metadata: returns null for blank input. */
    public static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : parse(value).label();
    }
}
