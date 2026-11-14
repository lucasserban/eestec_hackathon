package ro.ppc.filegrid.files;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ClusterLock;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.metrics.OperationRecorder.Source;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.storage.StorageHealthMonitor;
import ro.ppc.filegrid.trace.TraceContext;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Automatic failback (reconciliation): when a primary storage backend recovers
 * after an outage, files that were temporarily written to a fallback backend
 * ({@code failover = true}) are streamed back to their {@code intended_storage},
 * verified by SHA-256 on the wire, atomically updated in {@code files_metadata},
 * and cleaned up from the fallback storage.
 */
@Service
public class FailbackService {

    private static final Logger log = LoggerFactory.getLogger(FailbackService.class);
    private static final int BATCH_SIZE = 200;

    public record ReconcileResult(int migrated, int skipped, int failed, List<UUID> migratedIds) {}

    private final FileRepository repo;
    private final FileService files;
    private final StorageGateway gateway;
    private final StorageHealthMonitor health;
    private final AuditService audit;
    private final AlertService alerts;
    private final TraceRecorder trace;
    private final ClusterLock lock;
    private final MeterRegistry registry;

    public FailbackService(FileRepository repo, FileService files, StorageGateway gateway,
                           StorageHealthMonitor health, AuditService audit, AlertService alerts,
                           TraceRecorder trace, ClusterLock lock) {
        this(repo, files, gateway, health, audit, alerts, trace, lock, new SimpleMeterRegistry());
    }

    @Autowired
    public FailbackService(FileRepository repo, FileService files, StorageGateway gateway,
                           StorageHealthMonitor health, AuditService audit, AlertService alerts,
                           TraceRecorder trace, ClusterLock lock, MeterRegistry registry) {
        this.repo = repo;
        this.files = files;
        this.gateway = gateway;
        this.health = health;
        this.audit = audit;
        this.alerts = alerts;
        this.trace = trace;
        this.lock = lock;
        this.registry = registry;
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 8_000)
    public void scheduledReconcile() {
        lock.runIfLeader(ClusterLock.FAILBACK, () -> reconcileBatch(Actor.RequestActor.system("failback")));
    }

    public ReconcileResult reconcileNow(Actor.RequestActor actor) {
        final ReconcileResult[] holder = {new ReconcileResult(0, 0, 0, List.of())};
        lock.runIfLeader(ClusterLock.FAILBACK, () -> holder[0] = reconcileBatch(actor));
        return holder[0];
    }

    ReconcileResult reconcileBatch(Actor.RequestActor actor) {
        List<FileRecord> pending = repo.findPendingFailback(BATCH_SIZE);
        if (pending.isEmpty()) {
            return new ReconcileResult(0, 0, 0, List.of());
        }
        int migrated = 0;
        int skipped = 0;
        int failed = 0;
        List<UUID> migratedIds = new ArrayList<>();

        for (FileRecord f : pending) {
            StorageType from = f.storageBackend();
            StorageType target = f.intendedStorage();
            if (from == target || !isHealthy(from) || !isHealthy(target)) {
                skipped++;
                continue;
            }
            if (migrateOne(f, from, target, actor)) {
                migrated++;
                migratedIds.add(f.id());
                Counter.builder("filegrid.failback.migrated")
                        .description("Files automatically migrated back from fallback to primary storage")
                        .tag("category", f.category().name())
                        .tag("from", from.name())
                        .tag("to", target.name())
                        .register(registry)
                        .increment();
                if (repo.countPendingFailback(f.category(), target, from) == 0) {
                    alerts.resolve("failover:" + f.category() + ":" + target + ":" + from);
                }
            } else {
                failed++;
                Counter.builder("filegrid.failback.failed")
                        .description("Failed automatic failback attempts")
                        .tag("category", f.category().name())
                        .tag("from", from.name())
                        .tag("to", target.name())
                        .register(registry)
                        .increment();
            }
        }
        if (migrated > 0 || failed > 0) {
            log.info("Failback reconciliation finished: migrated={}, skipped={}, failed={}", migrated, skipped, failed);
        }
        return new ReconcileResult(migrated, skipped, failed, migratedIds);
    }

    private boolean isHealthy(StorageType t) {
        StorageHealthMonitor.Snapshot snap = health.snapshot(t);
        return snap != null && "UP".equals(snap.status()) && gateway.isAvailable(t);
    }

    boolean migrateOne(FileRecord f, StorageType from, StorageType target, Actor.RequestActor actor) {
        String key = f.storageKey();
        boolean writtenToTarget = false;
        String prevTrace = TraceContext.traceId();
        boolean prevRec = TraceContext.recording();
        TraceContext.set(f.traceId() != null ? f.traceId() : TraceContext.newTraceId(), true);
        try {
            TraceRecorder.Span span = trace.start("FAILBACK")
                    .attr("fileId", f.id())
                    .attr("from", from)
                    .attr("to", target)
                    .attr("key", key);
            try (InputStream raw = gateway.read(from, key, f.category().name(), "read", Source.LIVE)) {
                IngestService.SourceGuard guard = new IngestService.SourceGuard(raw);
                MessageDigest storedMd = Hashing.sha256();
                DigestInputStream digestIn = new DigestInputStream(guard, storedMd);

                long written = gateway.write(target, key, digestIn, f.storedSizeBytes(),
                        f.category().name(), Source.LIVE, guard::failed);
                writtenToTarget = true;

                String actualStoredSha = Hashing.hex(storedMd.digest());
                if (written != f.storedSizeBytes() || !actualStoredSha.equals(f.storedSha256())) {
                    deleteQuietly(target, key, f.category().name());
                    writtenToTarget = false;
                    String msg = "SHA-256 or size mismatch during failback (" + actualStoredSha + " vs " + f.storedSha256() + ")";
                    span.fail(new IllegalStateException(msg));
                    log.error("Failback integrity mismatch for {}: {}", f.id(), msg);
                    try {
                        files.verify(f.id(), Actor.RequestActor.system("failback"));
                    } catch (Exception ignoredVerify) {
                    }
                    return false;
                }

                boolean updated = repo.completeFailback(f.id(), from, target, key);
                if (!updated) {
                    deleteQuietly(target, key, f.category().name());
                    span.end();
                    return false;
                }

                span.attr("bytes", written).end();
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("from", from.name());
                details.put("to", target.name());
                details.put("bytes", written);
                details.put("storedSha256", actualStoredSha);
                audit.record(actor, "FAILBACK", f.id(), f.category().name(), "SUCCESS", details);
                deleteQuietly(from, key, f.category().name());
                log.info("Failback completed for file {} ({}): {} -> {}", f.id(), f.category(), from, target);
                return true;
            } catch (Exception e) {
                span.fail(e);
                if (writtenToTarget) {
                    deleteQuietly(target, key, f.category().name());
                }
                log.warn("Failback of file {} from {} to {} failed: {}", f.id(), from, target, e.getMessage());
                return false;
            }
        } finally {
            if (prevTrace != null) {
                TraceContext.set(prevTrace, prevRec);
            } else {
                TraceContext.clear();
            }
        }
    }

    private void deleteQuietly(StorageType storage, String key, String category) {
        try {
            gateway.delete(storage, key, category, Source.LIVE);
        } catch (Exception e) {
            log.warn("Could not delete old object {} from {} after failback: {}", key, storage, e.getMessage());
        }
    }
}
