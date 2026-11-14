package ro.ppc.filegrid.metrics;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cluster-wide latency / throughput / error statistics computed from the
 * operation log (all replicas write to it), for the UI dashboards.
 */
@Service
public class MetricsQueryService {

    private static final Set<String> OPERATIONS = Set.of("ingest", "write", "read", "verify", "delete");

    private final JdbcTemplate jdbc;

    public MetricsQueryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> summary(int windowMinutes) {
        double windowSeconds = windowMinutes * 60.0;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT coalesce(category, 'NONE') AS category, coalesce(storage, 'NONE') AS storage, operation,
                       count(*) AS total,
                       count(*) FILTER (WHERE status = 'ERROR') AS errors,
                       count(*) FILTER (WHERE status = 'DUPLICATE') AS duplicates,
                       percentile_cont(0.50) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p95,
                       percentile_cont(0.99) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p99,
                       coalesce(sum(bytes) FILTER (WHERE status = 'SUCCESS'), 0) AS bytes,
                       coalesce(sum(duration_ms) FILTER (WHERE status = 'SUCCESS'), 0) AS busy_ms
                FROM operation_log
                WHERE ts > now() - make_interval(mins => ?) AND source = 'LIVE'
                GROUP BY 1, 2, 3
                ORDER BY 3, 1, 2""", windowMinutes);
        for (Map<String, Object> r : rows) {
            long total = ((Number) r.get("total")).longValue();
            long errors = ((Number) r.get("errors")).longValue();
            double bytes = ((Number) r.get("bytes")).doubleValue();
            double busy = ((Number) r.get("busy_ms")).doubleValue();
            r.put("errorRate", total == 0 ? 0 : (double) errors / total);
            r.put("filesPerSecond", total / windowSeconds);
            r.put("mbPerSecond", bytes / 1_000_000.0 / windowSeconds);
            r.put("transferMBps", busy > 0 ? bytes / 1_000_000.0 / (busy / 1000.0) : null);
        }
        return rows;
    }

    public List<Map<String, Object>> timeseries(int windowMinutes, int bucketSeconds, String operation, String groupBy) {
        String op = OPERATIONS.contains(operation) ? operation : "ingest";
        String group = "storage".equals(groupBy) ? "coalesce(storage, 'NONE')" : "coalesce(category, 'NONE')";
        int bucket = Math.max(5, Math.min(bucketSeconds, 3600));
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT to_timestamp(floor(extract(epoch FROM ts) / ?) * ?) AS t, %s AS series,
                       count(*) AS total,
                       count(*) FILTER (WHERE status = 'ERROR') AS errors,
                       percentile_cont(0.50) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p95,
                       percentile_cont(0.99) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p99,
                       coalesce(sum(bytes) FILTER (WHERE status = 'SUCCESS'), 0) AS bytes
                FROM operation_log
                WHERE ts > now() - make_interval(mins => ?) AND operation = ? AND source = 'LIVE'
                GROUP BY 1, 2
                ORDER BY 1, 2""".formatted(group), bucket, bucket, windowMinutes, op);
        for (Map<String, Object> r : rows) {
            long total = ((Number) r.get("total")).longValue();
            r.put("perSecond", total / (double) bucket);
            r.put("mbPerSecond", ((Number) r.get("bytes")).doubleValue() / 1_000_000.0 / bucket);
        }
        return rows;
    }

    public Map<String, Object> headline(int windowMinutes) {
        Map<String, Object> m = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE operation = 'ingest' AND status = 'SUCCESS') AS ingested,
                       count(*) FILTER (WHERE operation = 'ingest' AND status = 'ERROR') AS ingest_errors,
                       count(*) FILTER (WHERE operation = 'ingest' AND status = 'DUPLICATE') AS duplicates_blocked,
                       coalesce(sum(bytes) FILTER (WHERE operation = 'write' AND status = 'SUCCESS'), 0) AS bytes_written,
                       coalesce(sum(bytes) FILTER (WHERE operation = 'read' AND status = 'SUCCESS'), 0) AS bytes_read
                FROM operation_log WHERE ts > now() - make_interval(mins => ?) AND source = 'LIVE'""", windowMinutes));
        m.put("failovers", jdbc.queryForObject(
                "SELECT count(*) FROM failover_events WHERE ts > now() - make_interval(mins => ?)", Long.class, windowMinutes));
        m.put("windowMinutes", windowMinutes);
        return m;
    }
}
