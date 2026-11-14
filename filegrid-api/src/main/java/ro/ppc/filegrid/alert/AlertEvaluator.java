package ro.ppc.filegrid.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.ClusterLock;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.simulator.SimulationService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Evaluates the business guarantees of table 2.1 against the cluster-wide
 * operation log every 10 s (on one elected replica):
 * <ol>
 *   <li>METER_READINGS: any failed ingest in the last minute (billing at risk);</li>
 *   <li>METER_READINGS: duplicate-retry spike (blocked, but a symptom);</li>
 *   <li>FAULT_RECORDS: p95 ingest latency above threshold (dispatch at risk).</li>
 * </ol>
 * Storage-down and integrity alerts are raised immediately where detected.
 */
@Component
public class AlertEvaluator {

    private static final Logger log = LoggerFactory.getLogger(AlertEvaluator.class);

    private final JdbcTemplate jdbc;
    private final AlertService alerts;
    private final ClusterLock lock;
    private final SimulationService simulation;
    private final double faultP95ThresholdMs;
    private final int duplicateSpikePerMinute;

    public AlertEvaluator(JdbcTemplate jdbc, AlertService alerts, ClusterLock lock, SimulationService simulation,
                          FileGridProperties props) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.lock = lock;
        this.simulation = simulation;
        this.faultP95ThresholdMs = props.alerts().faultP95Threshold().toMillis();
        this.duplicateSpikePerMinute = props.alerts().duplicateSpikePerMinute();
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 20_000)
    public void evaluate() {
        lock.runIfLeader(ClusterLock.ALERT_EVALUATOR, () -> {
            safely("meter-errors", this::meterErrors);
            safely("meter-duplicates", this::meterDuplicates);
            safely("fault-latency", this::faultLatency);
            safely("meter-ingest-stopped", this::meterIngestStopped);
            safely("quiet-events", () -> alerts.resolveQuiet("FAILOVER", 300));
        });
    }

    /**
     * Platform-wide silence: meter readings were flowing and none has been stored for 60 s
     * (gateway/API/storage path broken, or meters can't reach FileGrid). Skipped while the
     * simulator is deliberately OFF. A drop in only ONE region is a grid matter instead
     * (GRID_READINGS_LOW, for dispatch).
     */
    void meterIngestStopped() {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE received_at > now() - interval '60 seconds') AS last_minute,
                       count(*) FILTER (WHERE received_at <= now() - interval '60 seconds') AS before
                FROM meter_readings WHERE received_at > now() - interval '11 minutes'""");
        long lastMinute = ((Number) row.get("last_minute")).longValue();
        long before = ((Number) row.get("before")).longValue();
        boolean deliberatelyOff = "OFF".equals(simulation.current().meterMode());
        if (lastMinute == 0 && before >= 30 && !deliberatelyOff) {
            alerts.raise("METER_INGEST_STOPPED", "meter-ingest-stopped", AlertService.Severity.CRITICAL,
                    "No meter readings stored for 60 s — ingestion stopped",
                    "Meter readings were arriving (" + before + " in the previous 10 min) but none has been stored in "
                            + "the last 60 s, in any region. Check the gateway, the filegrid-api replicas, the metadata "
                            + "database and the meter storage backend. Meters keep unacknowledged readings and retry.",
                    Map.of("storedLast60s", lastMinute, "storedPrevious10min", before));
        } else if (lastMinute > 0 || deliberatelyOff) {
            alerts.resolve("meter-ingest-stopped");
        }
    }

    private void safely(String name, Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            log.warn("Alert rule {} failed: {}", name, e.getMessage());
        }
    }

    void meterErrors() {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE status = 'ERROR') AS errors, count(*) AS total
                FROM operation_log
                WHERE category = 'METER_READINGS' AND operation = 'ingest'
                  AND ts > greatest(
                      now() - interval '60 seconds',
                      coalesce((SELECT max(resolved_at) FROM alerts WHERE dedupe_key = 'meter-errors'), '-infinity'::timestamptz)
                  )""");
        long errors = ((Number) row.get("errors")).longValue();
        long total = ((Number) row.get("total")).longValue();
        if (errors > 0) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("errors", errors);
            d.put("total", total);
            d.put("windowSeconds", 60);
            alerts.raise("METER_ERRORS", "meter-errors", AlertService.Severity.CRITICAL,
                    "Meter readings failing — billing data at risk",
                    errors + " of " + total + " meter reading submissions failed in the last 60 s. Meters keep "
                            + "unacknowledged readings and retry them (idempotently), so nothing is lost yet, but "
                            + "billing data is delayed. Check storage health and the meter bulkhead.", d);
        } else {
            alerts.resolve("meter-errors");
        }
    }

    void meterDuplicates() {
        Long dups = jdbc.queryForObject("""
                SELECT count(*) FROM operation_log
                WHERE category = 'METER_READINGS' AND operation = 'ingest' AND status = 'DUPLICATE'
                  AND ts > greatest(
                      now() - interval '60 seconds',
                      coalesce((SELECT max(resolved_at) FROM alerts WHERE dedupe_key = 'meter-duplicates'), '-infinity'::timestamptz)
                  )""", Long.class);
        long n = dups == null ? 0 : dups;
        if (n > duplicateSpikePerMinute) {
            Long persistedDuplicates = jdbc.queryForObject("""
                    SELECT count(*) FROM (SELECT meter_id, reading_ts FROM meter_readings
                                          WHERE received_at > now() - interval '1 hour'
                                          GROUP BY 1, 2 HAVING count(*) > 1) d""", Long.class);
            alerts.raise("METER_DUPLICATES", "meter-duplicates", AlertService.Severity.WARNING,
                    "Duplicate meter retries spiking",
                    n + " duplicate submissions were blocked by the idempotency ledger in the last 60 s (threshold "
                            + duplicateSpikePerMinute + "/min). Persisted duplicates: " + persistedDuplicates
                            + ". Likely cause: meters retrying after timeouts or a flapping field network.",
                    Map.of("blockedLastMinute", n, "persistedDuplicates", persistedDuplicates == null ? 0 : persistedDuplicates));
        } else {
            alerts.resolve("meter-duplicates");
        }
    }

    void faultLatency() {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) AS p95, count(*) AS n
                FROM operation_log
                WHERE category = 'FAULT_RECORDS' AND operation = 'ingest' AND status = 'SUCCESS'
                  AND ts > greatest(
                      now() - interval '5 minutes',
                      coalesce((SELECT max(resolved_at) FROM alerts WHERE dedupe_key = 'fault-latency'), '-infinity'::timestamptz)
                  )""");
        long n = ((Number) row.get("n")).longValue();
        Number p95 = (Number) row.get("p95");
        if (n >= 3 && p95 != null && p95.doubleValue() > faultP95ThresholdMs) {
            alerts.raise("FAULT_LATENCY", "fault-latency", AlertService.Severity.WARNING,
                    "Fault records slow — dispatch availability at risk",
                    String.format("FAULT_RECORDS p95 ingest latency is %.0f ms over the last 5 min (threshold %.0f ms, %d uploads).",
                            p95.doubleValue(), faultP95ThresholdMs, n),
                    Map.of("p95Ms", p95.doubleValue(), "thresholdMs", faultP95ThresholdMs, "samples", n));
        } else {
            alerts.resolve("fault-latency");
        }
    }
}
