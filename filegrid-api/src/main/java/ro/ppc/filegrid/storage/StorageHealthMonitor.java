package ro.ppc.filegrid.storage;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.policy.PolicyService;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Probes every backend every 5 s (with a hard timeout), publishes
 * {@code filegrid_storage_up{storage}} and raises / resolves the
 * "storage backend DOWN" business alert on state transitions.
 */
@Component
public class StorageHealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(StorageHealthMonitor.class);
    private static final Duration STARTUP_GRACE = Duration.ofSeconds(90);

    public record Snapshot(StorageType storage, String status, double latencyMs, String detail, Instant checkedAt,
                           Instant since, boolean simulatedOutage, int simulatedLatencyMs, String circuit) {}

    private final StorageGateway gateway;
    private final ChaosService chaos;
    private final AlertService alerts;
    private final PolicyService policies;
    private final Map<StorageType, Snapshot> state = new EnumMap<>(StorageType.class);
    private final Map<StorageType, Boolean> everUp = new EnumMap<>(StorageType.class);
    private final ExecutorService probes = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "storage-health");
        t.setDaemon(true);
        return t;
    });
    private final Instant startedAt = Instant.now();

    public StorageHealthMonitor(StorageGateway gateway, ChaosService chaos, AlertService alerts, PolicyService policies,
                                MeterRegistry registry) {
        this.gateway = gateway;
        this.chaos = chaos;
        this.alerts = alerts;
        this.policies = policies;
        for (StorageType t : StorageType.values()) {
            state.put(t, new Snapshot(t, "STARTING", 0, "not checked yet", null, startedAt, false, 0, "CLOSED"));
            Gauge.builder("filegrid.storage.up", () -> "UP".equals(snapshot(t).status()) ? 1 : 0)
                    .description("1 when the storage backend is healthy")
                    .tag("storage", t.name())
                    .register(registry);
            Gauge.builder("filegrid.storage.probe.latency.ms", () -> snapshot(t).latencyMs())
                    .description("Latest health probe latency in milliseconds")
                    .tag("storage", t.name())
                    .register(registry);
            Gauge.builder("filegrid.storage.circuit.state", () -> switch (snapshot(t).circuit()) {
                        case "OPEN" -> 2;
                        case "HALF_OPEN" -> 1;
                        default -> 0;
                    })
                    .description("Circuit breaker state: 0=CLOSED, 1=HALF_OPEN, 2=OPEN")
                    .tag("storage", t.name())
                    .register(registry);
            Gauge.builder("filegrid.storage.chaos.outage", () -> snapshot(t).simulatedOutage() ? 1 : 0)
                    .description("1 when chaos outage simulation is active on this storage backend")
                    .tag("storage", t.name())
                    .register(registry);
            Gauge.builder("filegrid.storage.chaos.latency.ms", () -> snapshot(t).simulatedLatencyMs())
                    .description("Injected chaos latency in milliseconds on this storage backend")
                    .tag("storage", t.name())
                    .register(registry);
        }
    }

    public synchronized Snapshot snapshot(StorageType t) {
        return state.get(t);
    }

    public synchronized List<Snapshot> all() {
        return new ArrayList<>(state.values());
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 2000)
    public void check() {
        Map<StorageType, Future<StorageEngine.HealthStatus>> futures = new EnumMap<>(StorageType.class);
        for (StorageType t : StorageType.values()) {
            futures.put(t, probes.submit(() -> gateway.engine(t).healthCheck()));
        }
        for (StorageType t : StorageType.values()) {
            StorageEngine.HealthStatus hs;
            try {
                hs = futures.get(t).get(4, TimeUnit.SECONDS);
            } catch (Exception e) {
                futures.get(t).cancel(true);
                hs = new StorageEngine.HealthStatus(false, 4000, "health check timed out");
            }
            apply(t, hs);
        }
    }

    private void apply(StorageType t, StorageEngine.HealthStatus hs) {
        ChaosService.Flag flag = chaos.get(t);
        boolean up = hs.up() && !flag.down();
        String detail = flag.down() ? "SIMULATED OUTAGE (chaos panel) — real probe: " + hs.detail() : hs.detail();
        Snapshot prev;
        Snapshot next;
        synchronized (this) {
            prev = state.get(t);
            String status;
            if (up) {
                status = "UP";
                everUp.put(t, true);
            } else if (!everUp.getOrDefault(t, false) && Duration.between(startedAt, Instant.now()).compareTo(STARTUP_GRACE) < 0) {
                status = "STARTING";
            } else {
                status = "DOWN";
            }
            Instant since = status.equals(prev.status()) ? prev.since() : Instant.now();
            if (up && !"UP".equals(prev.status())) gateway.breaker(t).onSuccess();
            if ("DOWN".equals(status)) gateway.breaker(t).forceOpen();
            next = new Snapshot(t, status, hs.latencyMs(), detail, Instant.now(), since, flag.down(), flag.latencyMs(),
                    gateway.breaker(t).state().name());
            state.put(t, next);
        }
        if ("DOWN".equals(next.status()) && !"DOWN".equals(prev.status())) {
            log.error("Storage backend {} is DOWN: {}", t, detail);
            alerts.raise("STORAGE_DOWN", "storage-down:" + t, AlertService.Severity.CRITICAL,
                    "Storage backend " + t + " is DOWN",
                    "Health probe failed: " + detail + ". New writes are routed to each category's fallback storage; "
                            + "files already confirmed on other backends remain available.",
                    Map.of("storage", t.name(), "detail", detail, "affectedCategories", affectedCategories(t)));
        } else if ("UP".equals(next.status()) && "DOWN".equals(prev.status())) {
            log.info("Storage backend {} recovered", t);
            alerts.resolve("storage-down:" + t);
        }
    }

    /** Categories whose live routing policy uses this backend (primary or fallback). Best effort. */
    private List<String> affectedCategories(StorageType t) {
        try {
            return policies.all().values().stream()
                    .filter(p -> p.primaryStorage() == t || p.fallbackStorage() == t)
                    .map(p -> p.category().name())
                    .sorted()
                    .toList();
        } catch (Exception e) {
            log.debug("Could not resolve categories affected by {}: {}", t, e.getMessage());
            return List.of();
        }
    }

    @PreDestroy
    public void shutdown() {
        probes.shutdownNow();
    }
}
