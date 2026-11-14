package ro.ppc.filegrid.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.trace.TraceContext;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Immutable, tamper-evident audit trail. Rows are append-only (DB trigger
 * rejects UPDATE/DELETE/TRUNCATE) and hash-chained: each entry stores
 * SHA-256(previous hash | its own fields). Editing or deleting any historic row
 * breaks the chain, which {@link #verifyChain()} detects.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final long CHAIN_LOCK = 7_243_100L;
    private static final String GENESIS = "0".repeat(64);

    public record AuditEntry(long id, Instant ts, String actor, String clientIp, String action, UUID fileId,
                             String category, String status, String traceId, String details, String entryHash) {}

    public record ChainReport(boolean valid, long entriesChecked, Long firstBrokenId, String message) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper canonical;

    public AuditService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.canonical = mapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public void record(Actor.RequestActor actor, String action, UUID fileId, String category, String status,
                       Map<String, Object> details) {
        try {
            String detailsJson = canonical.writeValueAsString(new TreeMap<>(details == null ? Map.of() : details));
            Instant ts = Instant.now().truncatedTo(ChronoUnit.MICROS);
            String traceId = TraceContext.traceId();
            tx.executeWithoutResult(status_ -> {
                jdbc.execute("SELECT pg_advisory_xact_lock(" + CHAIN_LOCK + ")");
                List<String> prev = jdbc.queryForList("SELECT entry_hash FROM audit_logs ORDER BY id DESC LIMIT 1", String.class);
                String prevHash = prev.isEmpty() ? GENESIS : prev.get(0);
                String hash = hash(prevHash, ts, actor.username(), actor.clientIp(), action, fileId, category, status, traceId, detailsJson);
                jdbc.update("""
                        INSERT INTO audit_logs (ts, actor, client_ip, action, file_id, category, status, trace_id,
                                                details, prev_hash, entry_hash)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        Timestamp.from(ts), actor.username(), actor.clientIp(), action, fileId, category, status,
                        traceId, detailsJson, prevHash, hash);
            });
        } catch (Exception e) {
            // Auditing failures are logged loudly; callers decide whether to fail the request.
            log.error("AUDIT WRITE FAILED action={} file={} status={}: {}", action, fileId, status, e.getMessage());
            throw new IllegalStateException("Audit log unavailable", e);
        }
    }

    static String hash(String prevHash, Instant ts, String actor, String ip, String action, UUID fileId,
                       String category, String status, String traceId, String details) {
        String material = String.join("|", prevHash, ts.toString(), n(actor), n(ip), n(action),
                fileId == null ? "" : fileId.toString(), n(category), n(status), n(traceId), n(details));
        return Hashing.sha256Hex(material);
    }

    private static String n(String s) {
        return s == null ? "" : s;
    }

    public List<AuditEntry> list(UUID fileId, String action, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, ts, actor, client_ip, action, file_id, category, status, trace_id, details, entry_hash
                FROM audit_logs WHERE 1=1""");
        List<Object> args = new java.util.ArrayList<>();
        if (fileId != null) { sql.append(" AND file_id = ?"); args.add(fileId); }
        if (action != null && !action.isBlank()) { sql.append(" AND action = ?"); args.add(action.trim().toUpperCase()); }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, i) -> new AuditEntry(rs.getLong(1), rs.getTimestamp(2).toInstant(),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getObject(6, UUID.class), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11)), args.toArray());
    }

    /** Recomputes the whole chain (streamed). */
    public ChainReport verifyChain() {
        final String[] expectedPrev = {GENESIS};
        final long[] count = {0};
        final Long[] broken = {null};
        final String[] msg = {"chain intact"};
        jdbc.query(con -> {
            var ps = con.prepareStatement("""
                    SELECT id, ts, actor, client_ip, action, file_id, category, status, trace_id, details,
                           prev_hash, entry_hash FROM audit_logs ORDER BY id""");
            ps.setFetchSize(1000);
            return ps;
        }, rs -> {
            if (broken[0] != null) return;
            count[0]++;
            long id = rs.getLong(1);
            Instant ts = rs.getTimestamp(2).toInstant();
            String prev = rs.getString(11);
            String stored = rs.getString(12);
            if (!expectedPrev[0].equals(prev)) {
                broken[0] = id;
                msg[0] = "entry " + id + " does not link to its predecessor (a row was deleted or reordered)";
                return;
            }
            String recomputed = hash(prev, ts, rs.getString(3), rs.getString(4), rs.getString(5),
                    rs.getObject(6, UUID.class), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10));
            if (!recomputed.equals(stored)) {
                broken[0] = id;
                msg[0] = "entry " + id + " content does not match its hash (row was modified)";
                return;
            }
            expectedPrev[0] = stored;
        });
        return new ChainReport(broken[0] == null, count[0], broken[0], msg[0]);
    }
}
