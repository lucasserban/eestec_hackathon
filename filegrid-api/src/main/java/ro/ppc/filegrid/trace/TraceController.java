package ro.ppc.filegrid.trace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.common.ApiException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/traces")
public class TraceController {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public TraceController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record SpanDto(String step, Instant startedAt, double offsetMs, double durationMs, String status,
                          Map<String, Object> attributes, String instance) {}

    public record TraceDto(String traceId, Instant startedAt, double totalMs, List<SpanDto> spans) {}

    public record TraceSummary(String traceId, Instant startedAt, double totalMs, int steps, String method,
                               String path, boolean hasError) {}

    @GetMapping("/{traceId}")
    public TraceDto get(@PathVariable String traceId) {
        String id = TraceContext.sanitize(traceId);
        if (id == null) throw ApiException.badRequest("INVALID_TRACE_ID", "Trace id must be 8-64 chars [A-Za-z0-9-]");
        List<Object[]> rows = jdbc.query("""
                SELECT step, started_at, duration_ms, status, attributes::text, instance
                FROM trace_spans WHERE trace_id = ? ORDER BY started_at, id""", (rs, i) -> new Object[]{
                rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getDouble(3), rs.getString(4),
                rs.getString(5), rs.getString(6)}, id);
        if (rows.isEmpty()) throw ApiException.notFound("Trace " + id);
        Instant start = (Instant) rows.get(0)[1];
        double end = 0;
        List<SpanDto> spans = new java.util.ArrayList<>();
        for (Object[] r : rows) {
            Instant st = (Instant) r[1];
            double offset = java.time.Duration.between(start, st).toNanos() / 1e6;
            double dur = (double) r[2];
            end = Math.max(end, offset + dur);
            spans.add(new SpanDto((String) r[0], st, Math.max(0, offset), dur, (String) r[3], parse((String) r[4]), (String) r[5]));
        }
        return new TraceDto(id, start, end, spans);
    }

    @GetMapping
    public List<TraceSummary> recent(@RequestParam(defaultValue = "30") int limit,
                                     @RequestParam(required = false) String q) {
        int lim = Math.max(1, Math.min(limit, 200));
        String filter = q == null || q.isBlank() ? null : "%" + q.trim() + "%";
        return jdbc.query("""
                WITH recent AS (
                    SELECT trace_id, min(started_at) AS started, max(started_at) AS last_start
                    FROM trace_spans
                    WHERE started_at > now() - interval '6 hours'
                    GROUP BY trace_id
                    ORDER BY started DESC
                    LIMIT 500
                )
                SELECT r.trace_id, r.started,
                       (SELECT max(extract(epoch FROM (s.started_at - r.started)) * 1000 + s.duration_ms)
                          FROM trace_spans s WHERE s.trace_id = r.trace_id) AS total_ms,
                       (SELECT count(*) FROM trace_spans s WHERE s.trace_id = r.trace_id) AS steps,
                       (SELECT s.attributes->>'method' FROM trace_spans s WHERE s.trace_id = r.trace_id AND s.step = 'RECEIVED' LIMIT 1) AS method,
                       (SELECT s.attributes->>'path' FROM trace_spans s WHERE s.trace_id = r.trace_id AND s.step = 'RECEIVED' LIMIT 1) AS path,
                       EXISTS (SELECT 1 FROM trace_spans s WHERE s.trace_id = r.trace_id AND s.status = 'ERROR') AS has_error
                FROM recent r
                WHERE (?::text IS NULL OR EXISTS (SELECT 1 FROM trace_spans s WHERE s.trace_id = r.trace_id
                                                   AND (s.attributes::text ILIKE ? OR s.trace_id ILIKE ?)))
                ORDER BY r.started DESC
                LIMIT ?""", (rs, i) -> new TraceSummary(rs.getString(1), rs.getTimestamp(2).toInstant(),
                rs.getDouble(3), rs.getInt(4), rs.getString(5), rs.getString(6), rs.getBoolean(7)),
                filter, filter, filter, lim);
    }

    private Map<String, Object> parse(String json) {
        if (json == null) return Map.of();
        try {
            return mapper.readValue(json, MAP);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
