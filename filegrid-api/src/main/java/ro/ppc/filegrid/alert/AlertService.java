package ro.ppc.filegrid.alert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Business alerts. Raising is idempotent across replicas (partial unique index
 * on active dedupe keys): N replicas detecting the same condition produce one
 * alert, and only the replica that created it sends the notification.
 */
@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger("filegrid.alerts");
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    public enum Severity { INFO, WARNING, CRITICAL }

    public record AlertDto(long id, String rule, String severity, String title, String message,
                           Map<String, Object> details, Instant firstSeen, Instant lastSeen, int occurrences,
                           Instant resolvedAt, String acknowledgedBy, Instant acknowledgedAt) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AlertNotifier notifier;

    public AlertService(JdbcTemplate jdbc, ObjectMapper mapper, AlertNotifier notifier) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.notifier = notifier;
    }

    public void raise(String rule, String dedupeKey, Severity severity, String title, String message,
                      Map<String, Object> details) {
        try {
            String json = mapper.writeValueAsString(details == null ? Map.of() : details);
            Map<String, Object> row = jdbc.queryForMap("""
                    INSERT INTO alerts (dedupe_key, rule, severity, title, message, details)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb)
                    ON CONFLICT (dedupe_key) WHERE resolved_at IS NULL
                    DO UPDATE SET last_seen = now(), occurrences = alerts.occurrences + 1,
                                  message = EXCLUDED.message,
                                  details = COALESCE(alerts.details, '{}'::jsonb) || EXCLUDED.details,
                                  severity = EXCLUDED.severity, title = EXCLUDED.title
                    RETURNING id, (xmax = 0) AS inserted""",
                    dedupeKey, rule, severity.name(), title, message, json);
            if (Boolean.TRUE.equals(row.get("inserted"))) {
                var ev = severity == Severity.CRITICAL ? log.atError() : log.atWarn();
                ev.addKeyValue("alertRule", rule).addKeyValue("severity", severity.name())
                        .addKeyValue("dedupeKey", dedupeKey)
                        .log("ALERT [{}] {} — {}", severity, title, message);
                notifier.send(AlertNotifier.Event.RAISED, ((Number) row.get("id")).longValue(), rule,
                        severity.name(), title, message, details);
            }
        } catch (Exception e) {
            log.error("Could not record alert {} ({}): {}", rule, title, e.getMessage());
        }
    }

    public void resolve(String dedupeKey) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    UPDATE alerts SET resolved_at = now() WHERE dedupe_key = ? AND resolved_at IS NULL
                    RETURNING id, rule, severity, title, details::text AS details""", dedupeKey);
            if (!rows.isEmpty()) log.info("Alert resolved: {}", dedupeKey);
            notifyResolved(rows, "Condition cleared — resolved automatically by FileGrid.");
        } catch (Exception e) {
            log.warn("Could not resolve alert {}: {}", dedupeKey, e.getMessage());
        }
    }

    /** Auto-resolves event-style alerts (e.g. failover) that stopped recurring. */
    public void resolveQuiet(String rule, int quietSeconds) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE alerts SET resolved_at = now()
                WHERE rule = ? AND resolved_at IS NULL AND last_seen < now() - make_interval(secs => ?)
                RETURNING id, rule, severity, title, details::text AS details""",
                rule, quietSeconds);
        notifyResolved(rows, "No recurrence for " + quietSeconds + " s — resolved automatically by FileGrid.");
    }

    private void notifyResolved(List<Map<String, Object>> rows, String message) {
        for (Map<String, Object> r : rows) {
            try {
                notifier.send(AlertNotifier.Event.RESOLVED, ((Number) r.get("id")).longValue(), (String) r.get("rule"),
                        (String) r.get("severity"), (String) r.get("title"), message, parse((String) r.get("details")));
            } catch (Exception e) {
                log.warn("Could not notify resolution of alert {}: {}", r.get("id"), e.getMessage());
            }
        }
    }

    public List<AlertDto> list(boolean activeOnly, int limit) {
        String where = activeOnly ? "WHERE resolved_at IS NULL" : "";
        return jdbc.query("""
                SELECT id, rule, severity, title, message, details::text, first_seen, last_seen, occurrences,
                       resolved_at, acknowledged_by, acknowledged_at
                FROM alerts %s
                ORDER BY (resolved_at IS NULL) DESC,
                         CASE severity WHEN 'CRITICAL' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END,
                         last_seen DESC
                LIMIT ?""".formatted(where), (rs, i) -> new AlertDto(
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                parse(rs.getString(6)), rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant(),
                rs.getInt(9), ts(rs.getTimestamp(10)), rs.getString(11), ts(rs.getTimestamp(12))), limit);
    }

    /**
     * Cheap change detector over the most recent alerts (state, occurrences, ticket details).
     * Compared by every replica to push live updates to open dashboards.
     */
    public String fingerprint() {
        String fp = jdbc.queryForObject("""
                SELECT coalesce(md5(string_agg(id::text || ':' || coalesce(resolved_at::text, '') || ':' ||
                                               coalesce(acknowledged_at::text, '') || ':' || occurrences::text || ':' ||
                                               last_seen::text || ':' || coalesce(details::text, ''),
                                               '|' ORDER BY id)), '')
                FROM (SELECT * FROM alerts ORDER BY id DESC LIMIT 300) t""", String.class);
        return fp == null ? "" : fp;
    }

    /** Assignee confirms they received the task: recorded inside the ticket so dispatch can see it. */
    public boolean markAccepted(long id, String username) {
        return jdbc.update("""
                UPDATE alerts
                SET details = jsonb_set(COALESCE(details, '{}'::jsonb), '{ticket,acceptedBy}',
                        COALESCE(details #> '{ticket,acceptedBy}', '{}'::jsonb) ||
                        jsonb_build_object(?::text, to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')), true)
                WHERE id = ? AND details -> 'ticket' IS NOT NULL""", username, id) > 0;
    }

    public boolean acknowledge(long id, String actor) {
        return jdbc.update("UPDATE alerts SET acknowledged_by = ?, acknowledged_at = now() WHERE id = ?", actor, id) > 0;
    }

    /** Assess and assign an alert ticket without resolving it yet. */
    public boolean assign(long id, String actor, Map<String, Object> detailsPatch) {
        try {
            String patchJson = mapper.writeValueAsString(detailsPatch == null ? Map.of() : detailsPatch);
            return jdbc.update("""
                    UPDATE alerts
                    SET acknowledged_by = COALESCE(acknowledged_by, ?),
                        acknowledged_at = COALESCE(acknowledged_at, now()),
                        details = COALESCE(details, '{}'::jsonb) || ?::jsonb
                    WHERE id = ?""", actor, patchJson, id) > 0;
        } catch (Exception e) {
            log.warn("Could not assign alert {}: {}", id, e.getMessage());
            return false;
        }
    }

    /** Acknowledge + resolve (operator confirms the condition is handled). */
    public boolean close(long id, String actor) {
        return close(id, actor, Map.of(), null);
    }

    /** Acknowledge + resolve with full dispatch ticket assessment & user/group assignment metadata. */
    public boolean close(long id, String actor, Map<String, Object> detailsPatch, String resolutionSummary) {
        String patchJson = "{}";
        try {
            patchJson = mapper.writeValueAsString(detailsPatch == null ? Map.of() : detailsPatch);
        } catch (Exception ignored) {
        }
        // prev captures whether the alert was still active, so only a real resolution is notified.
        List<Map<String, Object>> rows = jdbc.queryForList("""
                WITH prev AS (SELECT id, resolved_at IS NULL AS was_active FROM alerts WHERE id = ? FOR UPDATE)
                UPDATE alerts a SET acknowledged_by = COALESCE(a.acknowledged_by, ?),
                                    acknowledged_at = COALESCE(a.acknowledged_at, now()),
                                    resolved_at = COALESCE(a.resolved_at, now()),
                                    details = COALESCE(a.details, '{}'::jsonb) || ?::jsonb
                FROM prev WHERE a.id = prev.id
                RETURNING a.id, a.rule, a.severity, a.title, a.details::text AS details, prev.was_active""",
                id, actor, patchJson);
        if (rows.isEmpty()) return false;
        if (Boolean.TRUE.equals(rows.get(0).get("was_active"))) {
            String msg = (resolutionSummary != null && !resolutionSummary.isBlank())
                    ? resolutionSummary
                    : "Resolved by " + actor + ".";
            notifyResolved(rows, msg);
        }
        return true;
    }

    private static Instant ts(java.sql.Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private Map<String, Object> parse(String json) {
        if (json == null) return Map.of();
        try {
            return mapper.readValue(json, MAP);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
