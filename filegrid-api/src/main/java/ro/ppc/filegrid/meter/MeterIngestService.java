package ro.ppc.filegrid.meter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.common.Region;
import ro.ppc.filegrid.files.FileRecord;
import ro.ppc.filegrid.files.IngestService;
import ro.ppc.filegrid.files.ReplayableSource;
import ro.ppc.filegrid.metrics.OperationRecorder;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Smart-meter ingestion with exactly-once semantics.
 *
 * <ol>
 *   <li>Idempotency key = {@code X-Idempotency-Key} or SHA-256(meterId | timestamp).</li>
 *   <li>CLAIM: {@code INSERT ... ON CONFLICT DO NOTHING} into the ledger. A conflict
 *       means the reading is known: COMMITTED → return the original receipt
 *       (duplicate, 200); PENDING → another attempt is in flight (409, retry).</li>
 *   <li>STORE the raw reading on the policy's storage (with failover).</li>
 *   <li>COMMIT metadata + analytics row + ledger status in ONE transaction.</li>
 * </ol>
 * If storing fails the claim is released, so the meter's retry succeeds later:
 * nothing is lost, nothing is counted twice (UNIQUE constraints back this up).
 */
@Service
public class MeterIngestService {

    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    private static final Pattern METER_FORMAT = Pattern.compile("[A-Za-z0-9._-]{3,64}");
    private static final int STALE_CLAIM_SECONDS = 60;

    /**
     * @param maxCurrentA    highest phase current over the reading's samples (A), null if none were sent
     * @param minPowerFactor lowest power factor over the samples, null if none were sent
     */
    public record Reading(String meterId, String region, Instant timestamp, BigDecimal kwh, BigDecimal voltage,
                          boolean anomalyFlag, String anomalyReason, BigDecimal maxCurrentA, BigDecimal minPowerFactor) {

        public Reading(String meterId, String region, Instant timestamp, BigDecimal kwh, BigDecimal voltage,
                       boolean anomalyFlag, String anomalyReason) {
            this(meterId, region, timestamp, kwh, voltage, anomalyFlag, anomalyReason, null, null);
        }
    }

    private static final int MAX_SAMPLES = 2000;

    public record Result(String status, boolean duplicate, UUID fileId, String idempotencyKey, String storage,
                         Instant receivedAt) {}

    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final IngestService ingest;
    private final OperationRecorder ops;
    private final TraceRecorder trace;
    private final MeterRegistry registry;
    private final Counter duplicates;

    public MeterIngestService(ObjectMapper mapper, JdbcTemplate jdbc, IngestService ingest, OperationRecorder ops,
                              TraceRecorder trace, MeterRegistry registry) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.ingest = ingest;
        this.ops = ops;
        this.trace = trace;
        this.registry = registry;
        this.duplicates = Counter.builder("filegrid.meter.duplicates")
                .description("Duplicate meter submissions blocked by the idempotency ledger").register(registry);
    }

    public Reading parse(byte[] body) {
        JsonNode n;
        try {
            n = mapper.readTree(body);
        } catch (Exception e) {
            throw ApiException.badRequest("INVALID_JSON", "Body must be a JSON meter reading: " + e.getMessage());
        }
        if (n == null || !n.isObject()) throw ApiException.badRequest("INVALID_JSON", "Body must be a JSON object");
        String meterId = text(n, "meterId");
        if (meterId == null || !METER_FORMAT.matcher(meterId).matches()) {
            throw ApiException.badRequest("INVALID_METER_ID", "meterId is required (3-64 chars [A-Za-z0-9._-])");
        }
        String region = Region.parse(text(n, "region")).label();
        String ts = text(n, "timestamp");
        Instant timestamp;
        try {
            timestamp = OffsetDateTime.parse(ts).toInstant();
        } catch (DateTimeParseException | NullPointerException e) {
            throw ApiException.badRequest("INVALID_TIMESTAMP", "timestamp must be ISO-8601 with offset, e.g. 2026-11-14T10:15:00Z");
        }
        BigDecimal kwh = decimal(n, "kwh");
        BigDecimal voltage = decimal(n, "voltage");
        if (kwh.signum() < 0 || kwh.compareTo(new BigDecimal("100000")) > 0) {
            throw ApiException.badRequest("INVALID_KWH", "kwh must be between 0 and 100000");
        }
        if (voltage.signum() < 0 || voltage.compareTo(new BigDecimal("1000")) > 0) {
            throw ApiException.badRequest("INVALID_VOLTAGE", "voltage must be between 0 and 1000 V");
        }
        boolean anomaly = n.path("anomalyFlag").asBoolean(false);
        String reason = text(n, "anomalyReason");
        BigDecimal[] electrical = electrical(n.path("samples"));
        return new Reading(meterId, region, timestamp, kwh, voltage, anomaly, reason == null ? null : truncate(reason, 200),
                electrical[0], electrical[1]);
    }

    /**
     * Peak phase current and minimum power factor over the reading's samples
     * ({@code samples[].i[]} in A, {@code samples[].pf}). Optional and lenient:
     * malformed or absent samples yield nulls, never a rejected reading.
     */
    static BigDecimal[] electrical(JsonNode samples) {
        double maxI = Double.NaN;
        double minPf = Double.NaN;
        if (samples != null && samples.isArray()) {
            int seen = 0;
            for (JsonNode s : samples) {
                if (++seen > MAX_SAMPLES) break;
                JsonNode currents = s.path("i");
                if (currents.isArray()) {
                    for (JsonNode c : currents) {
                        double v = c.asDouble();
                        if (c.isNumber() && v >= 0 && v < 100_000) {
                            maxI = Double.isNaN(maxI) ? v : Math.max(maxI, v);
                        }
                    }
                }
                JsonNode pf = s.path("pf");
                if (pf.isNumber() && pf.asDouble() >= 0 && pf.asDouble() <= 1) {
                    minPf = Double.isNaN(minPf) ? pf.asDouble() : Math.min(minPf, pf.asDouble());
                }
            }
        }
        return new BigDecimal[]{
                Double.isNaN(maxI) ? null : BigDecimal.valueOf(maxI).setScale(2, java.math.RoundingMode.HALF_UP),
                Double.isNaN(minPf) ? null : BigDecimal.valueOf(minPf).setScale(3, java.math.RoundingMode.HALF_UP)};
    }

    public String idempotencyKey(Reading r, String header) {
        if (header != null && !header.isBlank()) {
            String k = header.trim();
            if (!KEY_FORMAT.matcher(k).matches()) {
                throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "X-Idempotency-Key must be 8-128 chars [A-Za-z0-9._:-]");
            }
            return k;
        }
        return Hashing.sha256Hex(r.meterId() + "|" + r.timestamp());
    }

    /** Runs on the meter-executor bulkhead. */
    public Result ingest(byte[] body, Reading r, String key, Actor.RequestActor actor) {
        long t0 = System.nanoTime();
        TraceRecorder.Span claimSpan = trace.start("IDEMPOTENCY_CHECK").attr("idempotencyKey", key).attr("meterId", r.meterId());
        int claimed = jdbc.update("""
                INSERT INTO ingest_receipts (idempotency_key, status) VALUES (?, 'PENDING')
                ON CONFLICT (idempotency_key) DO NOTHING""", key);
        if (claimed == 0) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT status, file_id, claimed_at, committed_at FROM ingest_receipts WHERE idempotency_key = ?", key);
            if (!rows.isEmpty() && "COMMITTED".equals(rows.get(0).get("status"))) {
                jdbc.update("UPDATE ingest_receipts SET duplicate_hits = duplicate_hits + 1, last_duplicate_at = now() WHERE idempotency_key = ?", key);
                duplicates.increment();
                claimSpan.attr("result", "DUPLICATE — original receipt returned, nothing stored").end();
                ops.record(FileCategory.METER_READINGS.name(), null, "ingest", OperationRecorder.Status.DUPLICATE,
                        System.nanoTime() - t0, 0, OperationRecorder.Source.LIVE);
                Object committedAt = rows.get(0).get("committed_at");
                return new Result("DUPLICATE", true, (UUID) rows.get(0).get("file_id"), key, null,
                        committedAt instanceof Timestamp t ? t.toInstant() : null);
            }
            // PENDING: reclaim only if the previous attempt is clearly dead.
            int reclaimed = jdbc.update("""
                    UPDATE ingest_receipts SET claimed_at = now()
                    WHERE idempotency_key = ? AND status = 'PENDING' AND claimed_at < now() - make_interval(secs => ?)""",
                    key, STALE_CLAIM_SECONDS);
            if (reclaimed == 0) {
                claimSpan.attr("result", "IN_PROGRESS").end();
                throw new ApiException(HttpStatus.CONFLICT, "IN_PROGRESS",
                        "This reading is being processed by another attempt; retry shortly",
                        Map.of("idempotencyKey", key));
            }
        }
        claimSpan.attr("result", "CLAIMED").end();

        UUID fileId = UUID.randomUUID();
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("meterId", r.meterId());
        attrs.put("readingTimestamp", r.timestamp().toString());
        attrs.put("kwh", r.kwh());
        attrs.put("voltage", r.voltage());
        if (r.maxCurrentA() != null) attrs.put("maxCurrentA", r.maxCurrentA());
        if (r.minPowerFactor() != null) attrs.put("minPowerFactor", r.minPowerFactor());
        if (r.anomalyFlag()) attrs.put("anomaly", r.anomalyReason() == null ? true : r.anomalyReason());
        String name = r.meterId() + "_" + r.timestamp().toString().replace(":", "") + ".json";
        try {
            FileRecord rec = ingest.ingest(new IngestService.IngestRequest(fileId, FileCategory.METER_READINGS, name,
                    "application/json", ReplayableSource.ofBytes(body), r.region(), null, attrs, actor, key), stored -> {
                jdbc.update("""
                        INSERT INTO meter_readings (file_id, idempotency_key, meter_id, region, reading_ts, kwh, voltage,
                                                    anomaly_flag, anomaly_reason, max_current_a, min_power_factor)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", stored.id(), key, r.meterId(), r.region(),
                        Timestamp.from(r.timestamp()), r.kwh(), r.voltage(), r.anomalyFlag(), r.anomalyReason(),
                        r.maxCurrentA(), r.minPowerFactor());
                int n = jdbc.update("""
                        UPDATE ingest_receipts SET status = 'COMMITTED', file_id = ?, committed_at = now()
                        WHERE idempotency_key = ? AND status = 'PENDING'""", stored.id(), key);
                if (n != 1) throw new IllegalStateException("idempotency claim lost for " + key);
            });
            recordGridMetrics(r);
            return new Result("CREATED", false, rec.id(), key, rec.storageBackend().name(), rec.createdAt());
        } catch (RuntimeException e) {
            // Release the claim so the meter's retry can store the reading (zero loss).
            jdbc.update("DELETE FROM ingest_receipts WHERE idempotency_key = ? AND status = 'PENDING'", key);
            if (e instanceof org.springframework.dao.DuplicateKeyException) {
                // Same meter + timestamp already stored under a different client key.
                duplicates.increment();
                throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_READING",
                        "A reading for meter " + r.meterId() + " at " + r.timestamp() + " is already stored; not stored twice");
            }
            throw e;
        }
    }

    public Map<String, Object> integrityReport() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.putAll(jdbc.queryForMap("""
                SELECT count(*) AS committed_receipts,
                       count(*) FILTER (WHERE status = 'PENDING') AS pending_claims,
                       coalesce(sum(duplicate_hits), 0) AS duplicates_blocked,
                       coalesce(sum(duplicate_hits) FILTER (WHERE last_duplicate_at > now() - interval '10 minutes'), 0) AS duplicates_blocked_10m
                FROM ingest_receipts"""));
        out.put("stored_readings", jdbc.queryForObject("SELECT count(*) FROM meter_readings", Long.class));
        out.put("duplicate_readings_persisted", jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT meter_id, reading_ts FROM meter_readings GROUP BY 1, 2 HAVING count(*) > 1) d""", Long.class));
        out.put("readings_without_receipt", jdbc.queryForObject("""
                SELECT count(*) FROM meter_readings m
                WHERE NOT EXISTS (SELECT 1 FROM ingest_receipts r WHERE r.idempotency_key = m.idempotency_key AND r.status = 'COMMITTED')""", Long.class));
        out.put("guarantee", "UNIQUE(idempotency_key) + UNIQUE(meter_id, reading_ts) + claim/commit ledger");
        return out;
    }

    public List<Map<String, Object>> recent(int limit) {
        return jdbc.queryForList("""
                SELECT file_id, meter_id, region, reading_ts, kwh, voltage, anomaly_flag, anomaly_reason, received_at
                FROM meter_readings ORDER BY received_at DESC LIMIT ?""", limit);
    }

    private void recordGridMetrics(Reading r) {
        String reg = r.region();
        Counter.builder("filegrid.grid.readings")
                .description("Ingested smart meter readings by region and anomaly status")
                .tag("region", reg)
                .tag("anomaly", Boolean.toString(r.anomalyFlag()))
                .register(registry)
                .increment();
        Counter.builder("filegrid.grid.kwh")
                .description("Total metered energy in kWh by region")
                .baseUnit("kwh")
                .tag("region", reg)
                .register(registry)
                .increment(r.kwh().doubleValue());
        double v = r.voltage().doubleValue();
        if (v < 207.0) {
            Counter.builder("filegrid.grid.voltage.violations")
                    .description("EN 50160 voltage violations (<207V undervoltage or >253V overvoltage)")
                    .tag("region", reg)
                    .tag("type", "undervoltage")
                    .register(registry)
                    .increment();
        } else if (v > 253.0) {
            Counter.builder("filegrid.grid.voltage.violations")
                    .description("EN 50160 voltage violations (<207V undervoltage or >253V overvoltage)")
                    .tag("region", reg)
                    .tag("type", "overvoltage")
                    .register(registry)
                    .increment();
        }
        if (r.maxCurrentA() != null && r.maxCurrentA().doubleValue() > 40.0) {
            Counter.builder("filegrid.grid.overcurrent")
                    .description("Meter readings with peak phase current above 40 A")
                    .tag("region", reg)
                    .register(registry)
                    .increment();
        }
        if (r.anomalyFlag()) {
            String reason = (r.anomalyReason() == null || r.anomalyReason().isBlank()) ? "UNSPECIFIED" : r.anomalyReason();
            Counter.builder("filegrid.grid.anomalies")
                    .description("Meter anomaly flags by region and reason")
                    .tag("region", reg)
                    .tag("reason", reason)
                    .register(registry)
                    .increment();
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static BigDecimal decimal(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !(v.isNumber() || v.isTextual())) {
            throw ApiException.badRequest("INVALID_" + field.toUpperCase(), field + " is required and must be numeric");
        }
        try {
            return new BigDecimal(v.asText());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("INVALID_" + field.toUpperCase(), field + " must be numeric");
        }
    }

    private static String truncate(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }
}
