package ro.ppc.filegrid.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.StorageType;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

/**
 * Demo/chaos switches: simulated outage or added latency per storage backend.
 * Stored in the DB so every API replica applies the same chaos within ~2 s.
 */
@Service
public class ChaosService {

    private static final Logger log = LoggerFactory.getLogger(ChaosService.class);

    public record Flag(boolean down, int latencyMs, Instant updatedAt, String updatedBy) {
        static final Flag NONE = new Flag(false, 0, null, null);
    }

    private final JdbcTemplate jdbc;
    private volatile Map<StorageType, Flag> flags = new EnumMap<>(StorageType.class);

    public ChaosService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 0)
    public void refresh() {
        try {
            Map<StorageType, Flag> next = new EnumMap<>(StorageType.class);
            jdbc.query("SELECT storage, down, latency_ms, updated_at, updated_by FROM chaos_flags", rs -> {
                next.put(StorageType.valueOf(rs.getString(1)), new Flag(rs.getBoolean(2), rs.getInt(3),
                        rs.getTimestamp(4).toInstant(), rs.getString(5)));
            });
            flags = next;
        } catch (Exception e) {
            log.debug("chaos refresh failed: {}", e.getMessage());
        }
    }

    public Flag get(StorageType t) {
        return flags.getOrDefault(t, Flag.NONE);
    }

    public Map<StorageType, Flag> all() {
        Map<StorageType, Flag> m = new EnumMap<>(StorageType.class);
        for (StorageType t : StorageType.values()) m.put(t, get(t));
        return m;
    }

    public boolean isDown(StorageType t) {
        return get(t).down();
    }

    public void set(StorageType t, boolean down, int latencyMs, String actor) {
        jdbc.update("UPDATE chaos_flags SET down = ?, latency_ms = ?, updated_at = now(), updated_by = ? WHERE storage = ?",
                down, Math.max(0, Math.min(latencyMs, 30_000)), actor, t.name());
        refresh();
    }

    /** Called before every storage operation. */
    public void beforeOperation(StorageType t) {
        Flag f = get(t);
        if (f.down()) {
            throw new StorageException(t, "simulated outage (chaos switch enabled by " + f.updatedBy() + ")");
        }
        if (f.latencyMs() > 0) {
            try {
                Thread.sleep(f.latencyMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
