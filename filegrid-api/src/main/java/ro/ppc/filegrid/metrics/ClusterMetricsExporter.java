package ro.ppc.filegrid.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Region;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.simulator.SimulationService;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * Exposes cluster-wide operational, storage-resilience, security/audit, and
 * smart-grid electrical (EN 50160) telemetry to Prometheus &amp; Grafana via
 * Micrometer gauges refreshed every 5 s.
 */
@Component
public class ClusterMetricsExporter {

    private static final Logger log = LoggerFactory.getLogger(ClusterMetricsExporter.class);
    private static final List<String> AUDIT_ACTIONS = List.of(
            "UPLOAD", "DOWNLOAD", "VERIFY", "TAMPER", "FAILBACK", "POLICY_CHANGE", "LOGIN");

    private final JdbcTemplate jdbc;
    private final SimulationService simulation;
    private final MeterRegistry registry;

    private final Map<String, AtomicLong> longGauges = new ConcurrentHashMap<>();
    private final Map<String, Double> doubleGauges = new ConcurrentHashMap<>();

    public ClusterMetricsExporter(JdbcTemplate jdbc, SimulationService simulation, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.simulation = simulation;
        this.registry = registry;
        registerGauges();
    }

    private void registerGauges() {
        // 1. Simulator regime (0=OFF, 1=NORMAL, 2=STORM)
        Gauge.builder("filegrid.simulator.regime", () -> modeCode(simulation.current().meterMode()))
                .description("Current smart-meter simulator regime: 0=OFF, 1=NORMAL, 2=STORM")
                .tag("stream", "meter")
                .register(registry);
        Gauge.builder("filegrid.simulator.regime", () -> modeCode(simulation.current().faultMode()))
                .description("Current substation fault simulator regime: 0=OFF, 1=NORMAL, 2=STORM")
                .tag("stream", "fault")
                .register(registry);

        // 2. Storage inventory, encryption, corruption & pending failback
        for (FileCategory c : FileCategory.values()) {
            for (StorageType s : StorageType.values()) {
                bindLong("files.stored|" + c + "|" + s + "|true", "filegrid.files.stored",
                        "Stored files by category, backend and encryption state",
                        "category", c.name(), "storage", s.name(), "encrypted", "true");
                bindLong("files.stored|" + c + "|" + s + "|false", "filegrid.files.stored",
                        "Stored files by category, backend and encryption state",
                        "category", c.name(), "storage", s.name(), "encrypted", "false");
                bindLong("files.bytes|" + c + "|" + s, "filegrid.files.stored.bytes",
                        "Stored bytes by category and backend",
                        "category", c.name(), "storage", s.name());
                bindLong("files.corrupted|" + c + "|" + s, "filegrid.files.corrupted",
                        "Quarantined corrupted files detected by SHA-256 / AES-GCM verification",
                        "category", c.name(), "storage", s.name());
                for (StorageType target : StorageType.values()) {
                    if (s != target) {
                        bindLong("failback.pending|" + c + "|" + s + "|" + target, "filegrid.failback.pending.files",
                                "Files on fallback storage awaiting automatic failback to intended primary storage",
                                "category", c.name(), "from", s.name(), "to", target.name());
                    }
                }
            }
        }

        // 3. Active alerts by severity and scope (admin vs dispatch)
        for (String sev : List.of("CRITICAL", "WARNING", "INFO")) {
            for (String scope : List.of("admin", "dispatch")) {
                bindLong("alerts|" + sev + "|" + scope, "filegrid.alerts.active",
                        "Currently active business and grid dispatch alerts",
                        "severity", sev, "scope", scope);
            }
        }

        // 4. Resumable uploads & idempotency ledger
        bindLong("uploads.active", "filegrid.uploads.active.sessions",
                "Active resumable chunked upload sessions");
        bindLong("ledger.committed", "filegrid.grid.ledger.committed",
                "Committed smart-meter receipts in the idempotency ledger");
        bindLong("ledger.pending", "filegrid.grid.ledger.pending",
                "In-flight pending smart-meter claims in the idempotency ledger");

        // 5. Audit trail activity (1h rolling window)
        for (String action : AUDIT_ACTIONS) {
            for (String status : List.of("SUCCESS", "FAILURE")) {
                bindLong("audit|" + action + "|" + status, "filegrid.audit.events.1h",
                        "Audit log events in the last hour by action and status",
                        "action", action, "status", status);
            }
        }

        // 6. Regional smart-grid electrical telemetry (5m rolling window, EN 50160)
        for (Region r : Region.values()) {
            String reg = r.label();
            doubleGauges.put("grid.v.avg|" + reg, 230.0);
            doubleGauges.put("grid.v.min|" + reg, 230.0);
            doubleGauges.put("grid.v.max|" + reg, 230.0);
            doubleGauges.put("grid.i.max|" + reg, 0.0);
            doubleGauges.put("grid.pf.min|" + reg, 0.98);
            bindDouble("grid.v.avg|" + reg, "filegrid.grid.region.voltage.avg",
                    "Rolling 5m average voltage (V) per region", "region", reg);
            bindDouble("grid.v.min|" + reg, "filegrid.grid.region.voltage.min",
                    "Rolling 5m minimum voltage (V) per region (EN 50160 lower bound: 207V)", "region", reg);
            bindDouble("grid.v.max|" + reg, "filegrid.grid.region.voltage.max",
                    "Rolling 5m maximum voltage (V) per region (EN 50160 upper bound: 253V)", "region", reg);
            bindDouble("grid.i.max|" + reg, "filegrid.grid.region.current.max",
                    "Rolling 5m peak phase current (A) per region (overcurrent threshold: 40A)", "region", reg);
            bindDouble("grid.pf.min|" + reg, "filegrid.grid.region.power.factor.min",
                    "Rolling 5m minimum power factor per region", "region", reg);
            bindLong("grid.readings.5m|" + reg, "filegrid.grid.region.readings.5m",
                    "Smart-meter readings received in the last 5 minutes per region", "region", reg);
            bindLong("grid.underv.5m|" + reg, "filegrid.grid.region.undervoltage.5m",
                    "Readings below 207V (EN 50160 -10%) in the last 5 minutes per region", "region", reg);
            bindLong("grid.overv.5m|" + reg, "filegrid.grid.region.overvoltage.5m",
                    "Readings above 253V (EN 50160 +10%) in the last 5 minutes per region", "region", reg);
            bindLong("grid.overi.5m|" + reg, "filegrid.grid.region.overcurrent.5m",
                    "Readings with phase current > 40A in the last 5 minutes per region", "region", reg);
            bindLong("grid.anom.5m|" + reg, "filegrid.grid.region.anomalies.5m",
                    "Flagged meter anomalies in the last 5 minutes per region", "region", reg);
        }
    }

    private void bindLong(String key, String metricName, String desc, String... tags) {
        AtomicLong holder = new AtomicLong(0);
        longGauges.put(key, holder);
        Gauge.Builder<AtomicLong> b = Gauge.builder(metricName, holder, AtomicLong::get).description(desc);
        for (int i = 0; i + 1 < tags.length; i += 2) {
            b.tag(tags[i], tags[i + 1]);
        }
        b.register(registry);
    }

    private void bindDouble(String key, String metricName, String desc, String... tags) {
        Gauge.Builder<Map<String, Double>> b = Gauge.builder(metricName, doubleGauges, m -> m.getOrDefault(key, 0.0))
                .description(desc);
        for (int i = 0; i + 1 < tags.length; i += 2) {
            b.tag(tags[i], tags[i + 1]);
        }
        b.register(registry);
    }

    private static int modeCode(String mode) {
        if ("STORM".equalsIgnoreCase(mode)) return 2;
        if ("NORMAL".equalsIgnoreCase(mode)) return 1;
        return 0;
    }

    @PostConstruct
    public void init() {
        refresh();
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 3_000)
    public void refresh() {
        if (jdbc == null) return;
        try {
            refreshFilesAndFailback();
            refreshAlerts();
            refreshUploadsAndLedger();
            refreshAudit();
            refreshGridRegions();
        } catch (Exception e) {
            log.debug("Could not refresh cluster metrics: {}", e.getMessage());
        }
    }

    private void resetPrefix(String prefix) {
        longGauges.forEach((k, v) -> {
            if (k.startsWith(prefix)) v.set(0);
        });
    }

    private void setLong(String key, long value) {
        AtomicLong holder = longGauges.get(key);
        if (holder != null) holder.set(value);
    }

    private void refreshFilesAndFailback() {
        resetPrefix("files.");
        resetPrefix("failback.pending|");
        jdbc.query("""
                SELECT category, storage_backend, encrypted, status,
                       count(*) AS cnt, coalesce(sum(stored_size_bytes), 0) AS bytes
                FROM files_metadata
                GROUP BY 1, 2, 3, 4""", rs -> {
            String cat = rs.getString(1);
            String sto = rs.getString(2);
            boolean enc = rs.getBoolean(3);
            String status = rs.getString(4);
            long cnt = rs.getLong(5);
            long bytes = rs.getLong(6);
            if ("CORRUPTED".equals(status)) {
                AtomicLong c = longGauges.get("files.corrupted|" + cat + "|" + sto);
                if (c != null) c.addAndGet(cnt);
            } else {
                AtomicLong s = longGauges.get("files.stored|" + cat + "|" + sto + "|" + enc);
                if (s != null) s.addAndGet(cnt);
                AtomicLong b = longGauges.get("files.bytes|" + cat + "|" + sto);
                if (b != null) b.addAndGet(bytes);
            }
        });
        jdbc.query("""
                SELECT category, storage_backend, intended_storage, count(*)
                FROM files_metadata
                WHERE failover = true AND status = 'AVAILABLE' AND storage_backend <> intended_storage
                GROUP BY 1, 2, 3""", rs -> {
            setLong("failback.pending|" + rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3), rs.getLong(4));
        });
    }

    private void refreshAlerts() {
        resetPrefix("alerts|");
        jdbc.query("""
                SELECT severity,
                       CASE WHEN rule LIKE 'GRID_%' OR rule LIKE 'DISPATCH_%' THEN 'dispatch' ELSE 'admin' END AS scope,
                       count(*)
                FROM alerts
                WHERE resolved_at IS NULL
                GROUP BY 1, 2""", rs -> {
            setLong("alerts|" + rs.getString(1) + "|" + rs.getString(2), rs.getLong(3));
        });
    }

    private void refreshUploadsAndLedger() {
        Long activeUploads = jdbc.queryForObject(
                "SELECT count(*) FROM upload_sessions WHERE status IN ('UPLOADING', 'ASSEMBLING')", Long.class);
        setLong("uploads.active", activeUploads == null ? 0 : activeUploads);

        jdbc.query("""
                SELECT count(*) FILTER (WHERE status = 'COMMITTED') AS committed,
                       count(*) FILTER (WHERE status = 'PENDING') AS pending
                FROM ingest_receipts""", rs -> {
            setLong("ledger.committed", rs.getLong(1));
            setLong("ledger.pending", rs.getLong(2));
        });
    }

    private void refreshAudit() {
        resetPrefix("audit|");
        jdbc.query("""
                SELECT action,
                       CASE WHEN status = 'SUCCESS' THEN 'SUCCESS' ELSE 'FAILURE' END AS norm_status,
                       count(*)
                FROM audit_logs
                WHERE ts > now() - interval '1 hour'
                GROUP BY 1, 2""", rs -> {
            setLong("audit|" + rs.getString(1) + "|" + rs.getString(2), rs.getLong(3));
        });
    }

    private void refreshGridRegions() {
        resetPrefix("grid.readings.5m|");
        resetPrefix("grid.underv.5m|");
        resetPrefix("grid.overv.5m|");
        resetPrefix("grid.overi.5m|");
        resetPrefix("grid.anom.5m|");
        jdbc.query("""
                SELECT region,
                       count(*) AS n,
                       coalesce(avg(voltage), 230.0) AS v_avg,
                       coalesce(min(voltage), 230.0) AS v_min,
                       coalesce(max(voltage), 230.0) AS v_max,
                       coalesce(max(max_current_a), 0.0) AS i_max,
                       coalesce(min(min_power_factor), 0.98) AS pf_min,
                       count(*) FILTER (WHERE voltage < 207.0) AS underv,
                       count(*) FILTER (WHERE voltage > 253.0) AS overv,
                       count(*) FILTER (WHERE max_current_a > 40.0) AS overi,
                       count(*) FILTER (WHERE anomaly_flag) AS anom
                FROM meter_readings
                WHERE received_at > now() - interval '5 minutes'
                GROUP BY region""", rs -> {
            String reg = rs.getString("region");
            setLong("grid.readings.5m|" + reg, rs.getLong("n"));
            doubleGauges.put("grid.v.avg|" + reg, rs.getDouble("v_avg"));
            doubleGauges.put("grid.v.min|" + reg, rs.getDouble("v_min"));
            doubleGauges.put("grid.v.max|" + reg, rs.getDouble("v_max"));
            doubleGauges.put("grid.i.max|" + reg, rs.getDouble("i_max"));
            doubleGauges.put("grid.pf.min|" + reg, rs.getDouble("pf_min"));
            setLong("grid.underv.5m|" + reg, rs.getLong("underv"));
            setLong("grid.overv.5m|" + reg, rs.getLong("overv"));
            setLong("grid.overi.5m|" + reg, rs.getLong("overi"));
            setLong("grid.anom.5m|" + reg, rs.getLong("anom"));
        });
    }
}
