package ro.ppc.filegrid.maintenance;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Watches free space on the upload staging volume (ADMIN alert {@code DISK_SPACE_LOW}).
 * The staging volume lives on the same Docker disk as the storage volumes
 * (MinIO, FTP, both PostgreSQL instances), so it is the platform's early
 * warning for "running out of storage". Every replica checks; alerts are
 * deduplicated cluster-wide.
 */
@Component
public class DiskSpaceMonitor {

    private static final Logger log = LoggerFactory.getLogger(DiskSpaceMonitor.class);
    static final double WARN_FREE_RATIO = 0.15;
    static final double CRITICAL_FREE_RATIO = 0.05;
    private static final String DEDUPE_KEY = "disk-space-low:staging";

    public enum Level { OK, WARNING, CRITICAL }

    private final AlertService alerts;
    private final Path path;
    private volatile long lastFree = -1;
    private volatile long lastTotal = -1;

    public DiskSpaceMonitor(AlertService alerts, FileGridProperties props, MeterRegistry registry) {
        this.alerts = alerts;
        this.path = Path.of(props.upload().stagingDir()).toAbsolutePath();
        sampleDisk();
        Gauge.builder("filegrid.disk.free.bytes", () -> lastFree).tag("volume", "staging")
                .description("Free bytes on the Docker disk holding the staging and storage volumes").register(registry);
        Gauge.builder("filegrid.disk.total.bytes", () -> lastTotal).tag("volume", "staging").register(registry);
        Gauge.builder("filegrid.disk.free.ratio", () -> lastTotal > 0 ? (double) lastFree / lastTotal : 1.0)
                .tag("volume", "staging")
                .description("Ratio (0..1) of free disk space on the staging volume").register(registry);
    }

    private boolean sampleDisk() {
        try {
            Files.createDirectories(path);
            FileStore store = Files.getFileStore(path);
            lastFree = store.getUsableSpace();
            lastTotal = store.getTotalSpace();
            return true;
        } catch (IOException e) {
            log.warn("Could not read free space of {}: {}", path, e.getMessage());
            return false;
        }
    }

    static Level assess(long free, long total) {
        if (total <= 0) return Level.OK;
        double ratio = (double) free / total;
        if (ratio < CRITICAL_FREE_RATIO) return Level.CRITICAL;
        if (ratio < WARN_FREE_RATIO) return Level.WARNING;
        return Level.OK;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void check() {
        long free;
        long total;
        try {
            Files.createDirectories(path);
            FileStore store = Files.getFileStore(path);
            free = store.getUsableSpace();
            total = store.getTotalSpace();
        } catch (IOException e) {
            log.warn("Could not read free space of {}: {}", path, e.getMessage());
            return;
        }
        lastFree = free;
        lastTotal = total;
        Level level = assess(free, total);
        if (level == Level.OK) {
            alerts.resolve(DEDUPE_KEY);
            return;
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("volume", path.toString());
        d.put("freeGB", Math.round(free / 1e9 * 10) / 10.0);
        d.put("totalGB", Math.round(total / 1e9 * 10) / 10.0);
        d.put("freePercent", Math.round(1000.0 * free / total) / 10.0);
        alerts.raise("DISK_SPACE_LOW", DEDUPE_KEY,
                level == Level.CRITICAL ? AlertService.Severity.CRITICAL : AlertService.Severity.WARNING,
                "Storage disk running out of space (" + d.get("freePercent") + "% free)",
                "Only " + d.get("freeGB") + " GB of " + d.get("totalGB") + " GB is free on the disk that holds the upload "
                        + "staging area and the storage volumes (MinIO, FTP, PostgreSQL). Large uploads will start failing; "
                        + "free space or extend the volume.", d);
    }
}
