package ro.ppc.filegrid.benchmark;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.metrics.OperationRecorder.Source;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.trace.TraceContext;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * "Benchmark all storages": writes, reads back and deletes synthetic small /
 * medium / large payloads on S3, FTP and DB, so the suitability matrix has
 * comparable numbers within seconds. Results are recorded in the operation log
 * (source BENCHMARK) like any other measurement.
 */
@Service
public class BenchmarkService {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkService.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    public record Params(Integer smallCount, Integer smallKb, Integer mediumCount, Integer mediumMb,
                         Integer largeCount, Integer largeMb) {
        Params normalized() {
            return new Params(clamp(smallCount, 40, 1, 500), clamp(smallKb, 10, 1, 64),
                    clamp(mediumCount, 10, 1, 100), clamp(mediumMb, 2, 1, 16),
                    clamp(largeCount, 2, 0, 10), clamp(largeMb, 64, 16, 1024));
        }

        private static int clamp(Integer v, int def, int min, int max) {
            return v == null ? def : Math.max(min, Math.min(max, v));
        }
    }

    record Sample(StorageType storage, String sizeClass, long bytes, double writeMs, double readMs, boolean ok, String error) {}

    private final StorageGateway gateway;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "benchmark-executor");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean();

    public BenchmarkService(StorageGateway gateway, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.gateway = gateway;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Map<String, Object> start(Params requested, Actor.RequestActor actor) {
        Params p = (requested == null ? new Params(null, null, null, null, null, null) : requested).normalized();
        Integer busy = jdbc.queryForObject(
                "SELECT count(*) FROM benchmark_runs WHERE status = 'RUNNING' AND started_at > now() - interval '10 minutes'", Integer.class);
        if ((busy != null && busy > 0) || !running.compareAndSet(false, true)) {
            throw new ApiException(HttpStatus.CONFLICT, "BENCHMARK_RUNNING", "A benchmark is already running");
        }
        UUID id = UUID.randomUUID();
        int steps = StorageType.values().length * (p.smallCount() + p.mediumCount() + p.largeCount());
        try {
            jdbc.update("INSERT INTO benchmark_runs (id, status, params, total_steps, requested_by) VALUES (?, 'RUNNING', ?::jsonb, ?, ?)",
                    id, mapper.writeValueAsString(p), steps, actor.username());
        } catch (Exception e) {
            running.set(false);
            throw new IllegalStateException(e);
        }
        executor.submit(TraceContext.wrap(() -> run(id, p)));
        return Map.of("runId", id, "status", "RUNNING", "totalSteps", steps, "params", p);
    }

    private void run(UUID id, Params p) {
        List<Sample> samples = new ArrayList<>();
        int done = 0;
        try {
            for (StorageType s : StorageType.values()) {
                Object[][] plan = {
                        {"SMALL", p.smallCount(), (long) p.smallKb() * 1024},
                        {"MEDIUM", p.mediumCount(), (long) p.mediumMb() * 1024 * 1024},
                        {"LARGE", p.largeCount(), (long) p.largeMb() * 1024 * 1024}};
                boolean storageDead = false;
                for (Object[] step : plan) {
                    String cls = (String) step[0];
                    int count = (Integer) step[1];
                    long size = (Long) step[2];
                    for (int i = 0; i < count; i++) {
                        if (storageDead) {
                            samples.add(new Sample(s, cls, size, 0, 0, false, "skipped: storage failing"));
                        } else {
                            Sample smp = once(id, s, cls, i, size);
                            samples.add(smp);
                            if (!smp.ok() && samples.stream().filter(x -> x.storage() == s && !x.ok()).count() >= 3) {
                                storageDead = true;
                            }
                        }
                        done++;
                        if (done % 5 == 0) jdbc.update("UPDATE benchmark_runs SET progress = ? WHERE id = ?", done, id);
                    }
                }
            }
            jdbc.update("UPDATE benchmark_runs SET status = 'DONE', progress = total_steps, finished_at = now(), results = ?::jsonb WHERE id = ?",
                    mapper.writeValueAsString(aggregate(samples)), id);
            log.info("Benchmark {} finished ({} samples)", id, samples.size());
        } catch (Exception e) {
            log.error("Benchmark {} failed", id, e);
            jdbc.update("UPDATE benchmark_runs SET status = 'FAILED', finished_at = now(), error = ? WHERE id = ?", e.getMessage(), id);
        } finally {
            running.set(false);
        }
    }

    private Sample once(UUID runId, StorageType s, String cls, int i, long size) {
        String key = "benchmark/" + runId + "/" + s.name().toLowerCase(Locale.ROOT) + "/" + cls.toLowerCase(Locale.ROOT) + "-" + i;
        long seed = runId.getLeastSignificantBits() ^ (i * 31L + cls.hashCode());
        double writeMs;
        double readMs;
        try {
            long t0 = System.nanoTime();
            gateway.write(s, key, new SyntheticInputStream(size, seed), size, null, Source.BENCHMARK, null);
            writeMs = (System.nanoTime() - t0) / 1e6;
            long t1 = System.nanoTime();
            long read = 0;
            try (InputStream in = gateway.read(s, key, null, "read", Source.BENCHMARK)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) read += n;
            }
            readMs = (System.nanoTime() - t1) / 1e6;
            if (read != size) throw new IllegalStateException("read back " + read + " of " + size + " bytes");
            return new Sample(s, cls, size, writeMs, readMs, true, null);
        } catch (Exception e) {
            return new Sample(s, cls, size, 0, 0, false, e.getMessage());
        } finally {
            try {
                gateway.delete(s, key, null, Source.BENCHMARK);
            } catch (Exception ignored) {
                // object may not exist if the write failed
            }
        }
    }

    private Map<String, Object> aggregate(List<Sample> samples) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StorageType s : StorageType.values()) {
            for (String cls : List.of("SMALL", "MEDIUM", "LARGE")) {
                List<Sample> group = samples.stream().filter(x -> x.storage() == s && x.sizeClass().equals(cls)).toList();
                if (group.isEmpty()) continue;
                List<Sample> ok = group.stream().filter(Sample::ok).toList();
                double[] w = ok.stream().mapToDouble(Sample::writeMs).sorted().toArray();
                double[] r = ok.stream().mapToDouble(Sample::readMs).sorted().toArray();
                double bytes = ok.stream().mapToLong(Sample::bytes).sum();
                double wSum = Arrays.stream(w).sum();
                double rSum = Arrays.stream(r).sum();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("storage", s.name());
                m.put("sizeClass", cls);
                m.put("objectBytes", group.get(0).bytes());
                m.put("samples", group.size());
                m.put("errors", group.size() - ok.size());
                m.put("writeP50Ms", pct(w, 0.50));
                m.put("writeP95Ms", pct(w, 0.95));
                m.put("readP50Ms", pct(r, 0.50));
                m.put("readP95Ms", pct(r, 0.95));
                m.put("writeMBps", wSum > 0 ? bytes / 1e6 / (wSum / 1000) : null);
                m.put("readMBps", rSum > 0 ? bytes / 1e6 / (rSum / 1000) : null);
                group.stream().filter(x -> !x.ok()).findFirst().ifPresent(x -> m.put("firstError", x.error()));
                rows.add(m);
            }
        }
        return Map.of("rows", rows, "finishedAt", Instant.now().toString());
    }

    private static Double pct(double[] sorted, double q) {
        if (sorted.length == 0) return null;
        int idx = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    public Map<String, Object> get(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, status, params::text AS params, results::text AS results, progress, total_steps, requested_by,
                       started_at, finished_at, error FROM benchmark_runs WHERE id = ?""", id);
        if (rows.isEmpty()) throw ApiException.notFound("Benchmark " + id);
        return decorate(rows.get(0));
    }

    public Map<String, Object> latest() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, status, params::text AS params, results::text AS results, progress, total_steps, requested_by,
                       started_at, finished_at, error FROM benchmark_runs ORDER BY started_at DESC LIMIT 1""");
        return rows.isEmpty() ? Map.of("status", "NONE") : decorate(rows.get(0));
    }

    private Map<String, Object> decorate(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        m.put("params", parse((String) row.get("params")));
        m.put("results", parse((String) row.get("results")));
        return m;
    }

    private Object parse(String json) {
        if (json == null) return null;
        try {
            return mapper.readValue(json, MAP);
        } catch (Exception e) {
            return null;
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
