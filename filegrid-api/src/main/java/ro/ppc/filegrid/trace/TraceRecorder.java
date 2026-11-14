package ro.ppc.filegrid.trace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.config.FileGridProperties;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Records the step-by-step execution of an operation
 * (RECEIVED → POLICY_RESOLVED → ENCRYPTING → STORAGE_WRITE → METADATA_COMMITTED ...).
 * Every step is logged as a structured JSON line and persisted (batched) so the
 * UI can draw a timeline for any trace id, whichever replica served it.
 */
@Component
public class TraceRecorder {

    private static final Logger log = LoggerFactory.getLogger("filegrid.trace");
    private static final int MAX_QUEUE = 50_000;

    public record SpanRecord(String traceId, String step, Instant startedAt, double durationMs, String status,
                             Map<String, Object> attributes) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final String instance;
    private final ConcurrentLinkedQueue<SpanRecord> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();

    public TraceRecorder(JdbcTemplate jdbc, ObjectMapper mapper, FileGridProperties props) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.instance = props.instanceId();
    }

    /** A running step. Call {@link #end()} / {@link #fail(Throwable)} exactly once. */
    public final class Span {
        private final String traceId;
        private final boolean recording;
        private final String step;
        private final Instant startedAt = Instant.now();
        private final long startNanos = System.nanoTime();
        private final Map<String, Object> attrs = new LinkedHashMap<>();
        private boolean done;

        private Span(String step) {
            this.traceId = TraceContext.traceId();
            this.recording = TraceContext.recording();
            this.step = step;
        }

        public Span attr(String key, Object value) {
            if (value != null) attrs.put(key, value);
            return this;
        }

        public double elapsedMs() {
            return (System.nanoTime() - startNanos) / 1_000_000.0;
        }

        public void end() { finish("OK"); }

        public void warn(String message) {
            attr("message", message);
            finish("WARN");
        }

        public void fail(Throwable t) {
            attr("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            finish("ERROR");
        }

        private void finish(String status) {
            if (done) return;
            done = true;
            emit(traceId, recording, step, startedAt, elapsedMs(), status, attrs);
        }
    }

    public Span start(String step) {
        return new Span(step);
    }

    /** Zero-duration marker step. */
    public void event(String step, Map<String, Object> attrs) {
        emit(TraceContext.traceId(), TraceContext.recording(), step, Instant.now(), 0, "OK", attrs);
    }

    /** A step whose duration was measured elsewhere (e.g. CPU time spent encrypting while streaming). */
    public void measured(String step, Instant startedAt, double durationMs, String status, Map<String, Object> attrs) {
        emit(TraceContext.traceId(), TraceContext.recording(), step, startedAt, durationMs, status, attrs);
    }

    private void emit(String traceId, boolean recording, String step, Instant startedAt, double durationMs,
                      String status, Map<String, Object> attrs) {
        if (traceId == null) return;
        LoggingEventBuilder ev = "ERROR".equals(status) ? log.atWarn() : log.atInfo();
        ev = ev.addKeyValue("traceId", traceId)
                .addKeyValue("step", step)
                .addKeyValue("status", status)
                .addKeyValue("durationMs", Math.round(durationMs * 1000) / 1000.0);
        for (Map.Entry<String, Object> e : attrs.entrySet()) {
            ev = ev.addKeyValue(e.getKey(), e.getValue());
        }
        ev.log("{} {} {}ms", step, status, String.format("%.2f", durationMs));
        if (!recording) return;
        if (queued.incrementAndGet() > MAX_QUEUE) {
            queued.decrementAndGet();
            dropped.incrementAndGet();
            return;
        }
        queue.add(new SpanRecord(traceId, step, startedAt, durationMs, status, new LinkedHashMap<>(attrs)));
    }

    @Scheduled(fixedDelay = 500)
    public void flush() {
        List<SpanRecord> batch = new ArrayList<>();
        SpanRecord r;
        while (batch.size() < 5000 && (r = queue.poll()) != null) {
            batch.add(r);
            queued.decrementAndGet();
        }
        if (batch.isEmpty()) return;
        try {
            jdbc.batchUpdate("""
                    INSERT INTO trace_spans (trace_id, step, started_at, duration_ms, status, attributes, instance)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)""", batch, batch.size(), (ps, s) -> {
                ps.setString(1, s.traceId());
                ps.setString(2, s.step());
                ps.setTimestamp(3, Timestamp.from(s.startedAt()));
                ps.setDouble(4, s.durationMs());
                ps.setString(5, s.status());
                ps.setString(6, toJson(s.attributes()));
                ps.setString(7, instance);
            });
        } catch (Exception e) {
            log.warn("Could not persist {} trace spans: {}", batch.size(), e.getMessage());
        }
        long d = dropped.getAndSet(0);
        if (d > 0) log.warn("Dropped {} trace spans (queue full)", d);
    }

    private String toJson(Map<String, Object> attrs) {
        try {
            return mapper.writeValueAsString(attrs);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
