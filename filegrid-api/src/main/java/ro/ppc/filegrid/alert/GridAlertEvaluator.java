package ro.ppc.filegrid.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.ClusterLock;
import ro.ppc.filegrid.common.Region;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Grid alerts for DISPATCH: what the uploaded data itself says about the network,
 * evaluated every minute per region on one elected replica. All rule names start
 * with {@code GRID_}, which the Discord notifier routes to #dispatch-alerts.
 *
 * <p>Every rule compares the last {@value #WINDOW_MIN} minutes with the region's own
 * baseline, so a region that is always a bit noisy (e.g. Dobrogea's rural feeders)
 * does not alert permanently: a share must exceed an absolute threshold AND be
 * {@value #BASELINE_FACTOR}× the baseline share.
 *
 * <ul>
 *   <li>{@code GRID_VOLTAGE}: readings outside EN 50160 (230 V ±10 %: &lt;207 V / &gt;253 V);</li>
 *   <li>{@code GRID_OVERCURRENT}: peak phase current above {@value #OVERCURRENT_A} A;</li>
 *   <li>{@code GRID_CONSUMPTION_SPIKE}: kWh above the region's μ+3σ (24 h), independent of meter flags;</li>
 *   <li>{@code GRID_TAMPER}: a meter reporting TAMPER_DETECTED repeatedly within an hour;</li>
 *   <li>{@code GRID_READINGS_LOW}: a region sends far fewer readings than usual while the others are
 *       normal (possible outage or communications loss there). If every region drops it is a
 *       platform problem, handled by the admin rule {@code METER_INGEST_STOPPED};</li>
 *   <li>{@code GRID_READINGS_HIGH}: a region sends far more readings than usual (storm, mass retries);</li>
 *   <li>{@code GRID_FAULT_CLUSTER}: many HIGH/CRITICAL fault records from one region in 15 minutes.</li>
 * </ul>
 */
@Component
public class GridAlertEvaluator {

    private static final Logger log = LoggerFactory.getLogger(GridAlertEvaluator.class);

    static final int WINDOW_MIN = 5;
    static final double BASELINE_FACTOR = 3.0;
    static final int MIN_WINDOW_READINGS = 20;
    static final int MIN_BASELINE_READINGS = 100;
    static final double UNDERVOLTAGE = 207.0;
    static final double OVERVOLTAGE = 253.0;
    static final double OVERCURRENT_A = 40.0;

    public enum Level { NONE, WARNING, CRITICAL }

    /** Absolute share thresholds + minimum count of bad readings for a share-based rule. */
    record ShareRule(double warnShare, double critShare, int minBad) {}

    static final ShareRule VOLTAGE = new ShareRule(0.05, 0.15, 5);
    static final ShareRule OVERCURRENT = new ShareRule(0.02, 0.10, 3);
    static final ShareRule SPIKE = new ShareRule(0.05, 0.15, 5);

    private final JdbcTemplate jdbc;
    private final AlertService alerts;
    private final ClusterLock lock;

    public GridAlertEvaluator(JdbcTemplate jdbc, AlertService alerts, ClusterLock lock) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.lock = lock;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void evaluate() {
        lock.runIfLeader(ClusterLock.GRID_EVALUATOR, () -> {
            safely("grid-quality", this::qualityRules);
            safely("grid-volume", this::volumeRules);
            safely("grid-tamper", this::tamperRule);
            safely("grid-faults", this::faultClusterRule);
        });
    }

    private void safely(String name, Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            log.warn("Grid rule {} failed: {}", name, e.getMessage());
        }
    }

    // ------------------------------------------------------------------------------------------
    // Pure decision logic (unit-tested)
    // ------------------------------------------------------------------------------------------

    static Level assessShare(long windowN, long windowBad, long baseN, long baseBad, ShareRule rule) {
        if (windowN < MIN_WINDOW_READINGS || windowBad < rule.minBad()) return Level.NONE;
        double share = (double) windowBad / windowN;
        double baseShare = baseN >= MIN_BASELINE_READINGS ? (double) baseBad / baseN : 0;
        boolean aboveBaseline = share >= BASELINE_FACTOR * baseShare;
        if (share >= rule.critShare() && aboveBaseline) return Level.CRITICAL;
        if (share >= rule.warnShare() && aboveBaseline) return Level.WARNING;
        return Level.NONE;
    }

    /** @param expected average readings per window over the previous hour */
    static Level assessLow(long windowN, double expected, boolean otherRegionsNormal) {
        if (expected < MIN_WINDOW_READINGS || !otherRegionsNormal) return Level.NONE;
        if (windowN < 0.15 * expected) return Level.CRITICAL;
        if (windowN < 0.40 * expected) return Level.WARNING;
        return Level.NONE;
    }

    static Level assessHigh(long windowN, double expected) {
        if (expected < MIN_WINDOW_READINGS) return Level.NONE;
        return windowN > 3 * expected ? Level.WARNING : Level.NONE;
    }

    static Level assessFaultCluster(long count15m, double avg15m) {
        double threshold = Math.max(5, BASELINE_FACTOR * avg15m);
        if (count15m >= 2 * threshold) return Level.CRITICAL;
        if (count15m >= threshold) return Level.WARNING;
        return Level.NONE;
    }

    // ------------------------------------------------------------------------------------------
    // Rules
    // ------------------------------------------------------------------------------------------

    void qualityRules() {
        Map<String, Map<String, Object>> rows = byRegion(jdbc.queryForList("""
                WITH stats AS (
                    SELECT region, avg(kwh) AS mu, coalesce(stddev_pop(kwh), 0) AS sd
                    FROM meter_readings WHERE received_at > now() - interval '24 hours' GROUP BY region),
                cur AS (
                    SELECT m.region, count(*) AS n,
                           count(*) FILTER (WHERE m.voltage < ? OR m.voltage > ?) AS volt_bad,
                           count(*) FILTER (WHERE m.max_current_a > ?) AS over_i,
                           count(*) FILTER (WHERE s.sd > 0 AND m.kwh > s.mu + 3 * s.sd) AS spikes,
                           min(m.voltage) AS vmin, max(m.voltage) AS vmax, max(m.max_current_a) AS imax
                    FROM meter_readings m JOIN stats s USING (region)
                    WHERE m.received_at > now() - make_interval(mins => ?)
                    GROUP BY m.region),
                base AS (
                    SELECT m.region, count(*) AS n,
                           count(*) FILTER (WHERE m.voltage < ? OR m.voltage > ?) AS volt_bad,
                           count(*) FILTER (WHERE m.max_current_a > ?) AS over_i,
                           count(*) FILTER (WHERE s.sd > 0 AND m.kwh > s.mu + 3 * s.sd) AS spikes
                    FROM meter_readings m JOIN stats s USING (region)
                    WHERE m.received_at > now() - interval '24 hours'
                      AND m.received_at <= now() - make_interval(mins => ?)
                    GROUP BY m.region)
                SELECT c.region, c.n, c.volt_bad, c.over_i, c.spikes, c.vmin, c.vmax, c.imax,
                       coalesce(b.n, 0) AS base_n, coalesce(b.volt_bad, 0) AS base_volt_bad,
                       coalesce(b.over_i, 0) AS base_over_i, coalesce(b.spikes, 0) AS base_spikes
                FROM cur c LEFT JOIN base b USING (region)""",
                UNDERVOLTAGE, OVERVOLTAGE, OVERCURRENT_A, WINDOW_MIN, UNDERVOLTAGE, OVERVOLTAGE, OVERCURRENT_A, WINDOW_MIN));

        for (Region region : Region.values()) {
            String reg = region.label();
            Map<String, Object> r = rows.get(reg);
            long n = r == null ? 0 : num(r, "n");
            long baseN = r == null ? 0 : num(r, "base_n");

            // Voltage quality (EN 50160)
            long vBad = r == null ? 0 : num(r, "volt_bad");
            Level v = assessShare(n, vBad, baseN, r == null ? 0 : num(r, "base_volt_bad"), VOLTAGE);
            apply("GRID_VOLTAGE", "grid-voltage:" + reg, v, () -> {
                Map<String, Object> d = details(reg, n, vBad, baseN, r == null ? 0 : num(r, "base_volt_bad"));
                d.put("minVoltage", r.get("vmin"));
                d.put("maxVoltage", r.get("vmax"));
                d.put("worstMeters", worstMeters("abs(voltage - 230)", "voltage", reg));
                return new Text(reg + ": voltage outside EN 50160 on " + pct(vBad, n) + " of readings",
                        String.format("%d of %d readings in %s over the last %d min are below %.0f V or above %.0f V "
                                        + "(min %s V, max %s V; normal share here %s). Likely feeder or transformer problem: "
                                        + "check the substations serving the listed meters.", vBad, n, reg, WINDOW_MIN,
                                UNDERVOLTAGE, OVERVOLTAGE, r.get("vmin"), r.get("vmax"),
                                pct(num(r, "base_volt_bad"), baseN)), d);
            });

            // Phase current
            long iBad = r == null ? 0 : num(r, "over_i");
            Level i = assessShare(n, iBad, baseN, r == null ? 0 : num(r, "base_over_i"), OVERCURRENT);
            apply("GRID_OVERCURRENT", "grid-overcurrent:" + reg, i, () -> {
                Map<String, Object> d = details(reg, n, iBad, baseN, r == null ? 0 : num(r, "base_over_i"));
                d.put("maxCurrentA", r.get("imax"));
                d.put("worstMeters", worstMeters("max_current_a", "max_current_a", reg));
                return new Text(reg + ": abnormal phase currents (> " + (int) OVERCURRENT_A + " A)",
                        String.format("%d of %d readings in %s over the last %d min show a phase current above %.0f A "
                                        + "(peak %s A). Possible overload, short circuit or illegal connection.",
                                iBad, n, reg, WINDOW_MIN, OVERCURRENT_A, r.get("imax")), d);
            });

            // Consumption spikes (statistical, independent of meter flags)
            long sBad = r == null ? 0 : num(r, "spikes");
            Level s = assessShare(n, sBad, baseN, r == null ? 0 : num(r, "base_spikes"), SPIKE);
            apply("GRID_CONSUMPTION_SPIKE", "grid-spike:" + reg, s, () -> {
                Map<String, Object> d = details(reg, n, sBad, baseN, r == null ? 0 : num(r, "base_spikes"));
                d.put("worstMeters", worstMeters("kwh", "kwh", reg));
                return new Text(reg + ": unusual consumption spikes on " + pct(sBad, n) + " of readings",
                        String.format("%d of %d readings in %s over the last %d min exceed the region's μ+3σ consumption "
                                        + "(normal share %s). Candidates for fraud/tamper inspection or a local load event.",
                                sBad, n, reg, WINDOW_MIN, pct(num(r, "base_spikes"), baseN)), d);
            });
        }
    }

    void volumeRules() {
        Map<String, Map<String, Object>> rows = byRegion(jdbc.queryForList("""
                SELECT region,
                       count(*) FILTER (WHERE received_at > now() - make_interval(mins => ?)) AS n,
                       count(*) FILTER (WHERE received_at <= now() - make_interval(mins => ?)) / 12.0 AS expected
                FROM meter_readings
                WHERE received_at > now() - make_interval(mins => ?) - interval '60 minutes'
                GROUP BY region""", WINDOW_MIN, WINDOW_MIN, WINDOW_MIN));
        Map<String, long[]> counts = new HashMap<>();
        Map<String, Double> expected = new HashMap<>();
        for (Region region : Region.values()) {
            Map<String, Object> r = rows.get(region.label());
            counts.put(region.label(), new long[]{r == null ? 0 : num(r, "n")});
            expected.put(region.label(), r == null ? 0.0 : ((Number) r.get("expected")).doubleValue());
        }
        for (Region region : Region.values()) {
            String reg = region.label();
            long n = counts.get(reg)[0];
            double exp = expected.get(reg);
            boolean othersNormal = false;
            for (Region other : Region.values()) {
                if (other == region) continue;
                double e = expected.get(other.label());
                if (e >= MIN_WINDOW_READINGS && counts.get(other.label())[0] >= 0.7 * e) othersNormal = true;
            }
            Level low = assessLow(n, exp, othersNormal);
            apply("GRID_READINGS_LOW", "grid-readings-low:" + reg, low, () -> new Text(
                    reg + ": meter readings dropped to " + Math.round(100.0 * n / exp) + "% of normal",
                    String.format("Only %d readings from %s in the last %d min (≈%.0f expected), while the other regions "
                            + "report normally. Possible power outage or communications loss in %s: check the area's "
                            + "substations and data concentrators.", n, reg, WINDOW_MIN, exp, reg),
                    volumeDetails(reg, n, exp)));
            Level high = assessHigh(n, exp);
            apply("GRID_READINGS_HIGH", "grid-readings-high:" + reg, high, () -> new Text(
                    reg + ": meter reading volume " + String.format("%.1f", n / exp) + "× normal",
                    String.format("%d readings from %s in the last %d min (≈%.0f expected). Typical of a storm or mass "
                            + "meter retries after a network event; watch this region for faults.", n, reg, WINDOW_MIN, exp),
                    volumeDetails(reg, n, exp)));
        }
    }

    void tamperRule() {
        List<Map<String, Object>> meters = jdbc.queryForList("""
                SELECT region, meter_id, count(*) AS flags
                FROM meter_readings
                WHERE anomaly_reason = 'TAMPER_DETECTED' AND received_at > now() - interval '1 hour'
                GROUP BY region, meter_id HAVING count(*) >= 2
                ORDER BY flags DESC""");
        for (Region region : Region.values()) {
            String reg = region.label();
            List<Map<String, Object>> hits = meters.stream().filter(m -> reg.equals(m.get("region"))).toList();
            Level level = hits.isEmpty() ? Level.NONE : hits.size() >= 5 ? Level.CRITICAL : Level.WARNING;
            apply("GRID_TAMPER", "grid-tamper:" + reg, level, () -> {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("region", reg);
                d.put("meters", hits.stream().limit(10).map(m -> m.get("meter_id") + " (" + m.get("flags") + "×)").toList());
                return new Text(reg + ": " + hits.size() + " meter(s) repeatedly report tampering",
                        hits.size() + " meter(s) in " + reg + " sent TAMPER_DETECTED at least twice in the last hour. "
                                + "Send a field crew to inspect them.", d);
            });
        }
    }

    void faultClusterRule() {
        Map<String, Map<String, Object>> rows = byRegion(jdbc.queryForList("""
                SELECT region,
                       count(*) FILTER (WHERE created_at > now() - interval '15 minutes') AS n,
                       count(*) FILTER (WHERE created_at <= now() - interval '15 minutes') / 96.0 AS avg15,
                       count(*) FILTER (WHERE created_at > now() - interval '15 minutes' AND severity = 'CRITICAL') AS critical
                FROM files_metadata
                WHERE category = 'FAULT_RECORDS' AND severity IN ('HIGH', 'CRITICAL') AND region IS NOT NULL
                  AND created_at > now() - interval '24 hours 15 minutes'
                GROUP BY region"""));
        for (Region region : Region.values()) {
            String reg = region.label();
            Map<String, Object> r = rows.get(reg);
            long n = r == null ? 0 : num(r, "n");
            double avg = r == null ? 0 : ((Number) r.get("avg15")).doubleValue();
            Level level = assessFaultCluster(n, avg);
            apply("GRID_FAULT_CLUSTER", "grid-faults:" + reg, level, () -> {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("region", reg);
                d.put("highOrCriticalFaults15m", n);
                d.put("criticalFaults15m", r.get("critical"));
                d.put("usual15m", Math.round(avg * 10) / 10.0);
                return new Text(reg + ": " + n + " HIGH/CRITICAL fault records in 15 min",
                        String.format("%d HIGH/CRITICAL fault records were uploaded for %s in the last 15 min (%s CRITICAL; "
                                + "usually ≈%.1f). Likely a storm or a cascading network event in the area.",
                                n, reg, r.get("critical"), avg), d);
            });
        }
    }

    // ------------------------------------------------------------------------------------------

    record Text(String title, String message, Map<String, Object> details) {}

    private void apply(String rule, String dedupeKey, Level level, java.util.function.Supplier<Text> text) {
        if (level == Level.NONE) {
            alerts.resolve(dedupeKey);
            return;
        }
        Text t = text.get();
        alerts.raise(rule, dedupeKey, level == Level.CRITICAL ? AlertService.Severity.CRITICAL : AlertService.Severity.WARNING,
                t.title(), t.message(), t.details());
    }

    private List<String> worstMeters(String orderExpr, String valueColumn, String region) {
        // orderExpr/valueColumn are compile-time constants from this class, never user input.
        return jdbc.queryForList("""
                SELECT meter_id || ' (' || %s || ')' FROM meter_readings
                WHERE region = ? AND received_at > now() - make_interval(mins => ?) AND %s IS NOT NULL
                ORDER BY %s DESC LIMIT 5""".formatted(valueColumn, valueColumn, orderExpr), String.class, region, WINDOW_MIN);
    }

    private static Map<String, Object> details(String region, long n, long bad, long baseN, long baseBad) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("region", region);
        d.put("windowMinutes", WINDOW_MIN);
        d.put("readings", n);
        d.put("affected", bad);
        d.put("share", pct(bad, n));
        d.put("normalShare24h", pct(baseBad, baseN));
        return d;
    }

    private static Map<String, Object> volumeDetails(String region, long n, double expected) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("region", region);
        d.put("windowMinutes", WINDOW_MIN);
        d.put("readings", n);
        d.put("expected", Math.round(expected));
        return d;
    }

    private static Map<String, Map<String, Object>> byRegion(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> m = new HashMap<>();
        for (Map<String, Object> r : rows) m.put((String) r.get("region"), r);
        return m;
    }

    private static long num(Map<String, Object> r, String key) {
        Object v = r.get(key);
        return v == null ? 0 : ((Number) v).longValue();
    }

    static String pct(long part, long whole) {
        return whole <= 0 ? "n/a" : String.format("%.1f%%", 100.0 * part / whole);
    }
}
