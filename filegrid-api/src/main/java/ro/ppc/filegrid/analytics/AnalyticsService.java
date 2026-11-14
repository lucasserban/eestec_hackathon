package ro.ppc.filegrid.analytics;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.policy.PolicyService;
import ro.ppc.filegrid.policy.RoutingPolicy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Turns measurements into decisions:
 * <ol>
 *   <li><b>Storage suitability</b> — which backend fits which category, and why
 *       (latency per size class, throughput, error rate + architectural traits);</li>
 *   <li><b>Normal vs. storm</b> — throughput, latency, errors and failovers per
 *       regime, and whether a spike in one category degraded the others;</li>
 *   <li><b>Grid insights</b> — what the meter readings and fault records say about
 *       the network per region (anomalies, EN 50160 voltage violations, hotspots).</li>
 * </ol>
 */
@Service
public class AnalyticsService {

    static final long SMALL_MAX = 64 * 1024;          // < 64 KB  → meter readings
    static final long MEDIUM_MAX = 16L * 1024 * 1024; // < 16 MB  → fault records, connection docs
    static final double UNDERVOLTAGE = 207.0;         // EN 50160: 230 V −10 %
    static final double OVERVOLTAGE = 253.0;          // EN 50160: 230 V +10 %

    private static final Map<StorageType, String> TRAITS = Map.of(
            StorageType.S3, "object storage with multipart streaming; scales horizontally and cheapest per TB, but every "
                    + "request pays HTTP + signing overhead, which dominates for tiny objects",
            StorageType.FTP, "plain sequential streaming with low per-byte overhead, but each operation pays login + PASV "
                    + "setup; no native checksums/versioning and a plaintext protocol (kept on the internal network only)",
            StorageType.DB, "transactional and co-located with FileGrid's metadata — ideal for small records; large objects "
                    + "inflate database size, backups and VACUUM, and pin a connection for the whole transfer");

    private static final Map<FileCategory, String> NEEDS = Map.of(
            FileCategory.METER_READINGS, "billing-critical, very high volume of 1–50 KB records → per-operation latency "
                    + "and error rate dominate",
            FileCategory.FAULT_RECORDS, "rare but bursty (storms), 1–10 MB, must be readable by dispatch immediately → "
                    + "p95 write + read latency",
            FileCategory.CONNECTION_DOCS, "personal data, 0.1–10 MB; encrypted by FileGrid (AES-256-GCM) before storage, "
                    + "so backend confidentiality is not a differentiator → reliability and latency",
            FileCategory.DRONE_VIDEOS, "few 100 MB–1 GB+ files over unstable links → sustained throughput (MB/s)");

    private final JdbcTemplate jdbc;
    private final PolicyService policies;

    public AnalyticsService(JdbcTemplate jdbc, PolicyService policies) {
        this.jdbc = jdbc;
        this.policies = policies;
    }

    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", Instant.now().toString());
        List<Cell> cells = storageCells();
        out.put("storageMatrix", cells.stream().map(Cell::toMap).toList());
        out.put("recommendations", recommendations(cells));
        out.put("peakComparison", peakComparison());
        out.put("grid", gridInsights());
        return out;
    }

    // ==========================================================================================
    // 1. Storage suitability
    // ==========================================================================================

    record Cell(StorageType storage, String sizeClass, String operation, long samples, long errors, Double p50,
                Double p95, Double p99, double bytes, double busyMs, double avgBytes) {
        double errorRate() { return samples == 0 ? 0 : (double) errors / samples; }
        Double mbps() { return busyMs > 0 && bytes > 0 ? bytes / 1_000_000.0 / (busyMs / 1000.0) : null; }
        Double msPerMb() { return p50 == null || avgBytes <= 0 ? null : p50 / (avgBytes / 1_000_000.0); }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("storage", storage.name());
            m.put("sizeClass", sizeClass);
            m.put("operation", operation);
            m.put("samples", samples);
            m.put("errors", errors);
            m.put("errorRate", errorRate());
            m.put("p50Ms", p50);
            m.put("p95Ms", p95);
            m.put("p99Ms", p99);
            m.put("throughputMBps", mbps());
            m.put("msPerMB", msPerMb());
            m.put("avgObjectBytes", avgBytes);
            return m;
        }
    }

    List<Cell> storageCells() {
        return jdbc.query("""
                SELECT storage,
                       CASE WHEN bytes < ? THEN 'SMALL' WHEN bytes < ? THEN 'MEDIUM' ELSE 'LARGE' END AS size_class,
                       operation,
                       count(*) AS samples,
                       count(*) FILTER (WHERE status = 'ERROR') AS errors,
                       percentile_cont(0.50) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p95,
                       percentile_cont(0.99) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p99,
                       coalesce(sum(bytes) FILTER (WHERE status = 'SUCCESS'), 0) AS bytes,
                       coalesce(sum(duration_ms) FILTER (WHERE status = 'SUCCESS'), 0) AS busy_ms,
                       coalesce(avg(bytes) FILTER (WHERE status = 'SUCCESS'), 0) AS avg_bytes
                FROM operation_log
                WHERE operation IN ('write', 'read') AND storage IS NOT NULL
                  AND ts > now() - interval '24 hours'
                GROUP BY 1, 2, 3
                ORDER BY 1, 2, 3""", (rs, i) -> new Cell(StorageType.valueOf(rs.getString(1)), rs.getString(2),
                rs.getString(3), rs.getLong(4), rs.getLong(5), dbl(rs.getObject(6)), dbl(rs.getObject(7)),
                dbl(rs.getObject(8)), rs.getDouble(9), rs.getDouble(10), rs.getDouble(11)), SMALL_MAX, MEDIUM_MAX);
    }

    static String sizeClassFor(FileCategory c) {
        return switch (c) {
            case METER_READINGS -> "SMALL";
            case FAULT_RECORDS, CONNECTION_DOCS -> "MEDIUM";
            case DRONE_VIDEOS -> "LARGE";
        };
    }

    List<Map<String, Object>> recommendations(List<Cell> cells) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<FileCategory, RoutingPolicy> current = policies.all();
        for (FileCategory c : FileCategory.values()) {
            String cls = sizeClassFor(c);
            Map<StorageType, Double> scores = new EnumMap<>(StorageType.class);
            Map<StorageType, String> evidence = new EnumMap<>(StorageType.class);
            long minSamples = Long.MAX_VALUE;
            for (StorageType s : StorageType.values()) {
                Optional<Cell> w = find(cells, s, cls, "write");
                Optional<Cell> r = find(cells, s, cls, "read");
                if (w.isEmpty() || w.get().samples() < 2 || w.get().p95() == null) continue;
                Cell wc = w.get();
                double err = wc.errorRate();
                minSamples = Math.min(minSamples, wc.samples());
                double score;
                String ev;
                if (c == FileCategory.DRONE_VIDEOS) {
                    double mbps = Optional.ofNullable(wc.mbps()).orElse(0.0);
                    score = -mbps * (1 - err);
                    ev = String.format(Locale.ROOT, "%s %.1f MB/s write, p95 %.0f ms, errors %.1f%%", s, mbps, wc.p95(), err * 100);
                } else {
                    double readP95 = r.map(Cell::p95).orElse(null) == null ? wc.p95() : r.get().p95();
                    double latency = c == FileCategory.METER_READINGS ? wc.p95() : wc.p95() + readP95;
                    score = latency * (1 + 20 * err);
                    ev = c == FileCategory.METER_READINGS
                            ? String.format(Locale.ROOT, "%s p95 write %.1f ms, errors %.1f%%", s, wc.p95(), err * 100)
                            : String.format(Locale.ROOT, "%s p95 write %.0f ms + read %.0f ms, errors %.1f%%", s, wc.p95(), readP95, err * 100);
                }
                scores.put(s, score);
                evidence.put(s, ev);
            }
            RoutingPolicy pol = current.get(c);
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("category", c.name());
            rec.put("sizeClass", cls);
            rec.put("needs", NEEDS.get(c));
            rec.put("currentPrimary", pol == null ? null : pol.primaryStorage().name());
            if (scores.isEmpty()) {
                rec.put("recommended", null);
                rec.put("confidence", "NONE");
                rec.put("verdict", "INSUFFICIENT_DATA");
                rec.put("explanation", "No " + cls.toLowerCase() + "-object measurements yet. Click \"Benchmark all storages\" "
                        + "(Chaos panel) to measure S3, FTP and DB with small/medium/large payloads.");
                out.add(rec);
                continue;
            }
            List<StorageType> ranked = new ArrayList<>(scores.keySet());
            ranked.sort(Comparator.comparingDouble(scores::get));
            StorageType best = ranked.get(0);
            StorageType second = ranked.size() > 1 ? ranked.get(1) : null;
            String confidence = ranked.size() < 3 ? "LOW" : minSamples >= 20 ? "HIGH" : "MEDIUM";
            String advantage = "";
            if (second != null) {
                double a = Math.abs(scores.get(best));
                double b = Math.abs(scores.get(second));
                double factor = c == FileCategory.DRONE_VIDEOS ? (b == 0 ? 0 : a / b) : (a == 0 ? 0 : b / a);
                advantage = factor > 0 ? String.format(Locale.ROOT, " — %.1fx better than %s", factor, second) : "";
            }
            boolean keep = pol != null && pol.primaryStorage() == best;
            StringBuilder why = new StringBuilder();
            why.append(best).append(" fits ").append(c).append(" best").append(advantage).append(". ");
            why.append("Measured: ").append(String.join("; ", ranked.stream().map(evidence::get).toList())).append(". ");
            why.append("Why: ").append(c).append(" is ").append(NEEDS.get(c)).append("; ").append(best).append(" is ")
                    .append(TRAITS.get(best)).append('.');
            if (pol != null && !keep) {
                why.append(" Current policy uses ").append(pol.primaryStorage()).append(" — switching the primary to ")
                        .append(best).append(" is recommended (one click in the Policies tab, no code change).");
            }
            rec.put("recommended", best.name());
            rec.put("suggestedFallback", second == null ? null : second.name());
            rec.put("ranking", ranked.stream().map(Enum::name).toList());
            rec.put("evidence", ranked.stream().map(evidence::get).toList());
            rec.put("confidence", confidence);
            rec.put("verdict", keep ? "KEEP" : "CHANGE");
            rec.put("explanation", why.toString());
            out.add(rec);
        }
        return out;
    }

    private static Optional<Cell> find(List<Cell> cells, StorageType s, String cls, String op) {
        return cells.stream().filter(x -> x.storage() == s && x.sizeClass().equals(cls) && x.operation().equals(op)).findFirst();
    }

    // ==========================================================================================
    // 2. Normal vs. storm
    // ==========================================================================================

    Map<String, Object> peakComparison() {
        Map<String, Double> seconds = new LinkedHashMap<>();
        jdbc.query("""
                SELECT CASE WHEN meter_mode = 'STORM' OR fault_mode = 'STORM' THEN 'STORM'
                            WHEN meter_mode = 'NORMAL' OR fault_mode = 'NORMAL' THEN 'NORMAL' ELSE 'IDLE' END AS regime,
                       sum(extract(epoch FROM (coalesce(ended_at, now()) - greatest(started_at, now() - interval '24 hours'))))
                FROM simulation_periods
                WHERE coalesce(ended_at, now()) > now() - interval '24 hours'
                GROUP BY 1""", rs -> {
            seconds.put(rs.getString(1), rs.getDouble(2));
        });

        Map<String, Map<String, Map<String, Object>>> regimes = new LinkedHashMap<>();
        jdbc.query("""
                SELECT CASE WHEN meter_mode = 'STORM' OR fault_mode = 'STORM' THEN 'STORM'
                            WHEN meter_mode = 'NORMAL' OR fault_mode = 'NORMAL' THEN 'NORMAL' ELSE 'IDLE' END AS regime,
                       category,
                       count(*) FILTER (WHERE status = 'SUCCESS') AS ok,
                       count(*) FILTER (WHERE status = 'ERROR') AS errors,
                       count(*) FILTER (WHERE status = 'DUPLICATE') AS duplicates,
                       percentile_cont(0.50) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p95,
                       percentile_cont(0.99) WITHIN GROUP (ORDER BY duration_ms) FILTER (WHERE status = 'SUCCESS') AS p99,
                       coalesce(sum(bytes) FILTER (WHERE status = 'SUCCESS'), 0) AS bytes,
                       extract(epoch FROM (max(ts) - min(ts))) AS span_s
                FROM operation_log
                WHERE operation = 'ingest' AND source = 'LIVE' AND category IS NOT NULL
                  AND ts > now() - interval '24 hours'
                GROUP BY 1, 2""", rs -> {
            String regime = rs.getString(1);
            Map<String, Object> m = new LinkedHashMap<>();
            long ok = rs.getLong(3);
            long errors = rs.getLong(4);
            double secs = seconds.getOrDefault(regime, Math.max(1, rs.getDouble(10)));
            m.put("count", ok);
            m.put("errors", errors);
            m.put("duplicatesBlocked", rs.getLong(5));
            m.put("errorRate", ok + errors == 0 ? 0 : (double) errors / (ok + errors));
            m.put("p50Ms", dbl(rs.getObject(6)));
            m.put("p95Ms", dbl(rs.getObject(7)));
            m.put("p99Ms", dbl(rs.getObject(8)));
            m.put("perSecond", secs > 0 ? ok / secs : null);
            m.put("mbPerSecond", secs > 0 ? rs.getDouble(9) / 1_000_000.0 / secs : null);
            regimes.computeIfAbsent(regime, k -> new LinkedHashMap<>()).put(rs.getString(2), m);
        });

        Map<String, Long> failovers = new LinkedHashMap<>();
        jdbc.query("""
                SELECT CASE WHEN meter_mode = 'STORM' OR fault_mode = 'STORM' THEN 'STORM'
                            WHEN meter_mode = 'NORMAL' OR fault_mode = 'NORMAL' THEN 'NORMAL' ELSE 'IDLE' END, count(*)
                FROM failover_events WHERE ts > now() - interval '24 hours' GROUP BY 1""",
                rs -> { failovers.put(rs.getString(1), rs.getLong(2)); });

        List<Map<String, Object>> isolation = new ArrayList<>();
        List<String> insights = new ArrayList<>();
        Map<String, Map<String, Object>> normal = regimes.getOrDefault("NORMAL", Map.of());
        Map<String, Map<String, Object>> storm = regimes.getOrDefault("STORM", Map.of());
        for (FileCategory c : FileCategory.values()) {
            Map<String, Object> n = normal.get(c.name());
            Map<String, Object> s = storm.get(c.name());
            if (n == null || s == null) continue;
            Double np95 = (Double) n.get("p95Ms");
            Double sp95 = (Double) s.get("p95Ms");
            Double nr = (Double) n.get("perSecond");
            Double sr = (Double) s.get("perSecond");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("category", c.name());
            row.put("normalP95Ms", np95);
            row.put("stormP95Ms", sp95);
            row.put("p95DeltaPct", np95 != null && sp95 != null && np95 > 0 ? (sp95 - np95) / np95 * 100 : null);
            row.put("normalPerSecond", nr);
            row.put("stormPerSecond", sr);
            row.put("loadFactor", nr != null && sr != null && nr > 0 ? sr / nr : null);
            row.put("normalErrorRate", n.get("errorRate"));
            row.put("stormErrorRate", s.get("errorRate"));
            isolation.add(row);
        }
        for (Map<String, Object> row : isolation) {
            Double lf = (Double) row.get("loadFactor");
            Double d = (Double) row.get("p95DeltaPct");
            String cat = (String) row.get("category");
            if (lf != null && lf >= 3) {
                insights.add(String.format(Locale.ROOT, "%s carried %.1fx its normal load during storm periods (%.1f/s vs %.1f/s); "
                                + "p95 latency moved %+.0f%% and the error rate was %.2f%%.", cat, lf,
                        row.get("stormPerSecond"), row.get("normalPerSecond"), d == null ? 0 : d,
                        ((Number) row.get("stormErrorRate")).doubleValue() * 100));
            }
        }
        for (Map<String, Object> row : isolation) {
            Double lf = (Double) row.get("loadFactor");
            Double d = (Double) row.get("p95DeltaPct");
            if (lf != null && lf < 3 && d != null) {
                insights.add(String.format(Locale.ROOT, "%s was not the stormed category: its p95 changed by %+.0f%% "
                                + "(%s) — %s.", row.get("category"), d,
                        fmtMs((Double) row.get("normalP95Ms")) + " → " + fmtMs((Double) row.get("stormP95Ms")),
                        Math.abs(d) <= 25 ? "bulkhead isolation held, other categories were not degraded"
                                : "noticeable interference; consider more threads for its executor or a faster primary storage"));
            }
        }
        if (isolation.isEmpty()) {
            insights.add("Not enough data for both regimes yet: run the simulator in NORMAL for a minute, then switch to "
                    + "STORM 10x (Chaos panel) and come back.");
        }
        long nf = failovers.getOrDefault("NORMAL", 0L);
        long sf = failovers.getOrDefault("STORM", 0L);
        if (nf + sf > 0) {
            insights.add("Failovers: " + nf + " in normal periods, " + sf + " during storms — every one was written to the "
                    + "fallback storage and confirmed; none lost.");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("regimeSeconds", seconds);
        out.put("regimes", regimes);
        out.put("failovers", failovers);
        out.put("isolation", isolation);
        out.put("insights", insights);
        return out;
    }

    private static String fmtMs(Double v) {
        return v == null ? "n/a" : String.format(Locale.ROOT, "%.0f ms", v);
    }

    // ==========================================================================================
    // 3. Grid insights
    // ==========================================================================================

    Map<String, Object> gridInsights() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> regions = jdbc.queryForList("""
                WITH stats AS (
                    SELECT region, avg(kwh) AS mu, stddev_pop(kwh) AS sd
                    FROM meter_readings WHERE received_at > now() - interval '24 hours' GROUP BY region)
                SELECT m.region,
                       count(*) AS readings,
                       count(DISTINCT m.meter_id) AS meters,
                       round(sum(m.kwh), 2) AS total_kwh,
                       round(avg(m.kwh), 4) AS avg_kwh,
                       round(avg(m.voltage), 2) AS avg_voltage,
                       min(m.voltage) AS min_voltage,
                       max(m.voltage) AS max_voltage,
                       count(*) FILTER (WHERE m.anomaly_flag) AS anomalies,
                       count(*) FILTER (WHERE m.voltage < ?) AS undervoltage,
                       count(*) FILTER (WHERE m.voltage > ?) AS overvoltage,
                       count(*) FILTER (WHERE s.sd > 0 AND m.kwh > s.mu + 3 * s.sd) AS consumption_spikes
                FROM meter_readings m JOIN stats s USING (region)
                WHERE m.received_at > now() - interval '24 hours'
                GROUP BY m.region ORDER BY m.region""", UNDERVOLTAGE, OVERVOLTAGE);
        List<Map<String, Object>> faults = jdbc.queryForList("""
                SELECT coalesce(region, 'UNKNOWN') AS region, coalesce(severity, 'UNKNOWN') AS severity, count(*) AS faults
                FROM files_metadata WHERE category = 'FAULT_RECORDS' AND created_at > now() - interval '7 days'
                GROUP BY 1, 2 ORDER BY 1, 2""");
        List<Map<String, Object>> reasons = jdbc.queryForList("""
                SELECT region, coalesce(anomaly_reason, 'UNSPECIFIED') AS reason, count(*) AS n
                FROM meter_readings WHERE anomaly_flag AND received_at > now() - interval '24 hours'
                GROUP BY 1, 2 ORDER BY 3 DESC LIMIT 30""");
        List<Map<String, Object>> topMeters = jdbc.queryForList("""
                SELECT meter_id, region, count(*) AS readings,
                       count(*) FILTER (WHERE anomaly_flag) AS anomalies,
                       count(*) FILTER (WHERE voltage < ?) AS undervoltage,
                       round(min(voltage), 1) AS min_voltage, round(avg(kwh), 3) AS avg_kwh
                FROM meter_readings WHERE received_at > now() - interval '24 hours'
                GROUP BY 1, 2
                HAVING count(*) FILTER (WHERE anomaly_flag OR voltage < ?) > 0
                ORDER BY 4 DESC, 5 DESC LIMIT 10""", UNDERVOLTAGE, UNDERVOLTAGE);
        List<Map<String, Object>> hourly = jdbc.queryForList("""
                SELECT region, extract(hour FROM reading_ts AT TIME ZONE 'Europe/Bucharest')::int AS hour,
                       round(avg(kwh), 4) AS avg_kwh,
                       round(avg(voltage), 2) AS avg_voltage,
                       round(min(voltage), 2) AS min_voltage,
                       round(max(voltage), 2) AS max_voltage,
                       count(*) FILTER (WHERE anomaly_flag) AS anomalies,
                       count(*) FILTER (WHERE voltage < ? OR voltage > ?) AS voltage_violations,
                       count(*) AS readings
                FROM meter_readings WHERE received_at > now() - interval '24 hours'
                GROUP BY 1, 2 ORDER BY 1, 2""", UNDERVOLTAGE, OVERVOLTAGE);

        Map<String, Long> faultsByRegion = new LinkedHashMap<>();
        Map<String, Long> criticalByRegion = new LinkedHashMap<>();
        for (Map<String, Object> f : faults) {
            String r = (String) f.get("region");
            long n = ((Number) f.get("faults")).longValue();
            faultsByRegion.merge(r, n, Long::sum);
            if ("CRITICAL".equals(f.get("severity")) || "HIGH".equals(f.get("severity"))) criticalByRegion.merge(r, n, Long::sum);
        }

        List<String> insights = new ArrayList<>();
        long totalReadings = regions.stream().mapToLong(r -> ((Number) r.get("readings")).longValue()).sum();
        long totalAnomalies = regions.stream().mapToLong(r -> ((Number) r.get("anomalies")).longValue()).sum();
        double totalKwh = regions.stream().mapToDouble(r -> ((Number) r.get("total_kwh")).doubleValue()).sum();
        if (totalReadings > 0) {
            double avgRate = (double) totalAnomalies / totalReadings;
            regions.stream().max(Comparator.comparingDouble(r -> rate(r, "anomalies"))).ifPresent(r -> {
                double rr = rate(r, "anomalies");
                String dominant = reasons.stream().filter(x -> r.get("region").equals(x.get("region")))
                        .map(x -> (String) x.get("reason")).findFirst().orElse("n/a");
                insights.add(String.format(Locale.ROOT, "%s has the highest anomaly rate: %.2f%% of readings flagged vs %.2f%% "
                                + "network-wide (%.1fx); dominant cause: %s.", r.get("region"), rr * 100, avgRate * 100,
                        avgRate > 0 ? rr / avgRate : 0, dominant));
            });
            long under = regions.stream().mapToLong(r -> ((Number) r.get("undervoltage")).longValue()).sum();
            if (under > 0) {
                regions.stream().max(Comparator.comparingLong(r -> ((Number) r.get("undervoltage")).longValue())).ifPresent(r -> {
                    long u = ((Number) r.get("undervoltage")).longValue();
                    insights.add(String.format(Locale.ROOT, "%d readings fell below %.0f V (EN 50160 −10%% limit); %.0f%% of them in %s "
                                    + "(minimum %s V) → inspect MV/LV transformer taps and long feeders there.", under, UNDERVOLTAGE,
                            100.0 * u / under, r.get("region"), r.get("min_voltage")));
                });
            }
            regions.stream().max(Comparator.comparingDouble(r -> ((Number) r.get("total_kwh")).doubleValue())).ifPresent(r ->
                    insights.add(String.format(Locale.ROOT, "%s carries %.0f%% of metered energy in the last 24 h (%.0f kWh of %.0f kWh).",
                            r.get("region"), totalKwh > 0 ? 100 * ((Number) r.get("total_kwh")).doubleValue() / totalKwh : 0,
                            ((Number) r.get("total_kwh")).doubleValue(), totalKwh)));
            long spikes = regions.stream().mapToLong(r -> ((Number) r.get("consumption_spikes")).longValue()).sum();
            if (spikes > 0) {
                insights.add(spikes + " consumption spikes above μ+3σ of their region were detected statistically, independently "
                        + "of the meters' own anomaly flags — candidates for fraud / tamper checks.");
            }
        } else {
            insights.add("No meter readings in the last 24 h yet — start the smart-meter simulator (Chaos panel).");
        }
        faultsByRegion.entrySet().stream().max(Map.Entry.comparingByValue()).ifPresent(e -> {
            long crit = criticalByRegion.getOrDefault(e.getKey(), 0L);
            String msg = String.format(Locale.ROOT, "Fault hotspot: %s with %d fault records in 7 days (%d HIGH/CRITICAL).",
                    e.getKey(), e.getValue(), crit);
            Optional<Map<String, Object>> worstVoltage = regions.stream()
                    .max(Comparator.comparingLong(r -> ((Number) r.get("undervoltage")).longValue()));
            if (worstVoltage.isPresent() && e.getKey().equals(worstVoltage.get().get("region"))
                    && ((Number) worstVoltage.get().get("undervoltage")).longValue() > 0) {
                msg += " The same region leads in under-voltage readings — consistent signs of infrastructure stress; prioritise it for inspection.";
            }
            insights.add(msg);
        });

        out.put("regions", regions);
        out.put("faults", faults);
        out.put("faultsByRegion", faultsByRegion);
        out.put("anomalyReasons", reasons);
        out.put("topMeters", topMeters);
        out.put("hourlyProfile", hourly);
        out.put("thresholds", Map.of("undervoltage", UNDERVOLTAGE, "overvoltage", OVERVOLTAGE, "standard", "EN 50160 (230 V ±10 %)"));
        out.put("insights", insights);
        return out;
    }

    private static double rate(Map<String, Object> r, String field) {
        long n = ((Number) r.get("readings")).longValue();
        return n == 0 ? 0 : ((Number) r.get(field)).doubleValue() / n;
    }

    private static Double dbl(Object o) {
        return o == null ? null : ((Number) o).doubleValue();
    }
}
