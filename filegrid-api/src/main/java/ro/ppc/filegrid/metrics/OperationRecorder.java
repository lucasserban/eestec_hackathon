package ro.ppc.filegrid.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.simulator.SimulationService;
import ro.ppc.filegrid.trace.TraceContext;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single funnel for every measured operation. Feeds:
 * <ul>
 *   <li>Micrometer → Prometheus/Grafana: {@code filegrid_operation_duration_seconds}
 *       histogram (labels category, storage, operation, status) and
 *       {@code filegrid_operation_bytes_total};</li>
 *   <li>the {@code operation_log} table (batched) — the cluster-wide fact table
 *       behind analytics, the UI charts and the alert evaluator.</li>
 * </ul>
 */
@Component
public class OperationRecorder {

    private static final Logger log = LoggerFactory.getLogger(OperationRecorder.class);
    private static final Duration[] SLO_BUCKETS = {
            ms(1), ms(2.5), ms(5), ms(10), ms(25), ms(50), ms(100), ms(250), ms(500),
            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(120), Duration.ofSeconds(300)};

    public enum Source { LIVE, BENCHMARK }

    public enum Status {
        SUCCESS, ERROR, DUPLICATE;
        String tag() { return name().toLowerCase(); }
    }

    record Row(Instant ts, String category, String storage, String operation, String status, double durationMs,
               long bytes, String source, String meterMode, String faultMode, String traceId) {}

    private final MeterRegistry registry;
    private final JdbcTemplate jdbc;
    private final SimulationService simulation;
    private final String instance;
    private final ConcurrentHashMap<String, Timer> timers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Row> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();

    public OperationRecorder(MeterRegistry registry, JdbcTemplate jdbc, SimulationService simulation, FileGridProperties props) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.simulation = simulation;
        this.instance = props.instanceId();
    }

    private static Duration ms(double v) {
        return Duration.ofNanos((long) (v * 1_000_000));
    }

    public void record(String category, StorageType storage, String operation, Status status,
                       long durationNanos, long bytes, Source source) {
        String cat = category == null ? (source == Source.BENCHMARK ? "BENCHMARK" : "NONE") : category;
        String sto = storage == null ? "NONE" : storage.name();
        String key = cat + '|' + sto + '|' + operation + '|' + status;
        timers.computeIfAbsent(key, k -> Timer.builder("filegrid.operation.duration")
                        .description("FileGrid operation latency")
                        .tag("category", cat).tag("storage", sto).tag("operation", operation).tag("status", status.tag())
                        .serviceLevelObjectives(SLO_BUCKETS)
                        .register(registry))
                .record(durationNanos, TimeUnit.NANOSECONDS);
        if (bytes > 0 && status == Status.SUCCESS) {
            counters.computeIfAbsent(cat + '|' + sto + '|' + operation, k -> Counter.builder("filegrid.operation.bytes")
                            .description("Bytes moved by FileGrid operations")
                            .baseUnit("bytes")
                            .tag("category", cat).tag("storage", sto).tag("operation", operation)
                            .register(registry))
                    .increment(bytes);
        }
        if (queued.incrementAndGet() > 100_000) { // never let a DB outage exhaust the heap
            queued.decrementAndGet();
            return;
        }
        SimulationService.Modes modes = simulation.current();
        queue.add(new Row(Instant.now(), category, storage == null ? null : storage.name(), operation,
                status.name(), durationNanos / 1_000_000.0, Math.max(0, bytes), source.name(),
                modes.meterMode(), modes.faultMode(), TraceContext.traceId()));
    }

    @Scheduled(fixedDelay = 1000)
    public void flush() {
        List<Row> batch = new ArrayList<>();
        Row r;
        while (batch.size() < 5000 && (r = queue.poll()) != null) {
            batch.add(r);
            queued.decrementAndGet();
        }
        if (batch.isEmpty()) return;
        try {
            jdbc.batchUpdate("""
                    INSERT INTO operation_log (ts, category, storage, operation, status, duration_ms, bytes,
                                               source, meter_mode, fault_mode, trace_id, instance)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", batch, batch.size(), (ps, row) -> {
                ps.setTimestamp(1, Timestamp.from(row.ts()));
                ps.setString(2, row.category());
                ps.setString(3, row.storage());
                ps.setString(4, row.operation());
                ps.setString(5, row.status());
                ps.setDouble(6, row.durationMs());
                ps.setLong(7, row.bytes());
                ps.setString(8, row.source());
                ps.setString(9, row.meterMode());
                ps.setString(10, row.faultMode());
                ps.setString(11, row.traceId());
                ps.setString(12, instance);
            });
        } catch (Exception e) {
            log.warn("Could not persist {} operation rows: {}", batch.size(), e.getMessage());
        }
    }
}
