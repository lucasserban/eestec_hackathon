package ro.ppc.filegrid.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tracks which load regime the platform is in (normal day vs. storm) so every
 * recorded operation can be attributed to it — the basis of the
 * "normal vs. peak" comparison. The database is the source of truth, shared by
 * all API replicas.
 */
@Service
public class SimulationService {

    private static final Logger log = LoggerFactory.getLogger(SimulationService.class);
    public static final Set<String> METER_MODES = Set.of("OFF", "NORMAL", "STORM");
    public static final Set<String> FAULT_MODES = Set.of("OFF", "NORMAL", "STORM");

    public record Modes(String meterMode, String faultMode) {
        public boolean storm() {
            return "STORM".equals(meterMode) || "STORM".equals(faultMode);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private volatile Modes cached = new Modes("NORMAL", "OFF");
    private volatile long cachedAt;

    public SimulationService(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** Current regime, cached for 2 s (called on every recorded operation). */
    public Modes current() {
        long now = System.currentTimeMillis();
        if (now - cachedAt > 2000) {
            try {
                List<Modes> rows = jdbc.query(
                        "SELECT meter_mode, fault_mode FROM simulation_periods WHERE ended_at IS NULL LIMIT 1",
                        (rs, i) -> new Modes(rs.getString(1), rs.getString(2)));
                cached = rows.isEmpty() ? new Modes("NORMAL", "OFF") : rows.get(0);
            } catch (Exception e) {
                log.debug("could not refresh simulation mode: {}", e.getMessage());
            }
            cachedAt = now;
        }
        return cached;
    }

    public static String normalize(String mode, Set<String> allowed, String field) {
        if (mode == null) return null;
        String m = mode.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(m)) {
            throw new IllegalArgumentException(field + " must be one of " + allowed);
        }
        return m;
    }

    /** Closes the open period and opens a new one (no-op when unchanged). */
    public Modes switchTo(String meterMode, String faultMode, String actor) {
        Modes result = tx.execute(status -> {
            List<Modes> open = jdbc.query(
                    "SELECT meter_mode, fault_mode FROM simulation_periods WHERE ended_at IS NULL FOR UPDATE",
                    (rs, i) -> new Modes(rs.getString(1), rs.getString(2)));
            Modes prev = open.isEmpty() ? new Modes("NORMAL", "OFF") : open.get(0);
            Modes next = new Modes(meterMode != null ? meterMode : prev.meterMode(),
                    faultMode != null ? faultMode : prev.faultMode());
            if (!open.isEmpty() && next.equals(prev)) return prev;
            jdbc.update("UPDATE simulation_periods SET ended_at = now() WHERE ended_at IS NULL");
            jdbc.update("INSERT INTO simulation_periods (meter_mode, fault_mode, changed_by) VALUES (?, ?, ?)",
                    next.meterMode(), next.faultMode(), actor);
            return next;
        });
        cached = result;
        cachedAt = System.currentTimeMillis();
        return result;
    }
}
