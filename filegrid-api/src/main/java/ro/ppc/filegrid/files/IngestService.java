package ro.ppc.filegrid.files;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.bulkhead.Bulkheads;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.CountingInputStream;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.crypto.CryptoService;
import ro.ppc.filegrid.crypto.StreamingAead;
import ro.ppc.filegrid.metrics.OperationRecorder;
import ro.ppc.filegrid.metrics.OperationRecorder.Source;
import ro.ppc.filegrid.metrics.OperationRecorder.Status;
import ro.ppc.filegrid.policy.PolicyService;
import ro.ppc.filegrid.policy.RoutingPolicy;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.simulator.SimulationService;
import ro.ppc.filegrid.storage.ChaosService;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.storage.StorageUnavailableException;
import ro.ppc.filegrid.trace.TraceContext;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The write path shared by every category:
 * <pre>
 * POLICY_RESOLVED → [QUEUED] → (ENCRYPTING ∥ STORAGE_WRITE)×attempts → [FAILOVER] → METADATA_COMMITTED
 * </pre>
 * Bytes are streamed source → SHA-256(original) → AES-256-GCM (if required) →
 * SHA-256(stored) → storage, in constant memory. If the primary backend fails
 * (after maxRetries) or its circuit is open, the write goes to the fallback and
 * the actual location is recorded in the metadata.
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final DateTimeFormatter DAY_PATH = DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

    public record IngestRequest(UUID fileId, FileCategory category, String originalName, String contentType,
                                ReplayableSource source, String region, String severity, Map<String, Object> attributes,
                                Actor.RequestActor actor, String idempotencyKey) {}

    public record StoredObject(StorageType storage, String key, long storedSize, String originalSha256,
                               String storedSha256, boolean encrypted, String wrappedDek, String keyId,
                               StorageType intended, boolean failover, int attempts) {}

    private final PolicyService policies;
    private final StorageGateway gateway;
    private final ChaosService chaos;
    private final CryptoService crypto;
    private final FileRepository files;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final TraceRecorder trace;
    private final OperationRecorder ops;
    private final AlertService alerts;
    private final SimulationService simulation;
    private final MeterRegistry registry;
    private final Map<String, Counter> failoverCounters = new ConcurrentHashMap<>();

    public IngestService(PolicyService policies, StorageGateway gateway, ChaosService chaos, CryptoService crypto,
                         FileRepository files, TransactionTemplate tx, JdbcTemplate jdbc, TraceRecorder trace,
                         OperationRecorder ops, AlertService alerts, SimulationService simulation, MeterRegistry registry) {
        this.policies = policies;
        this.gateway = gateway;
        this.chaos = chaos;
        this.crypto = crypto;
        this.files = files;
        this.tx = tx;
        this.jdbc = jdbc;
        this.trace = trace;
        this.ops = ops;
        this.alerts = alerts;
        this.simulation = simulation;
        this.registry = registry;
    }

    public static String storageKey(FileCategory category, UUID fileId, Instant at) {
        return category.name().toLowerCase() + "/" + DAY_PATH.format(at) + "/" + fileId;
    }

    /**
     * Stores the content and commits its metadata. {@code inTransaction} runs inside
     * the metadata transaction (e.g. meter analytics row + idempotency receipt), so
     * metadata and business rows commit atomically.
     */
    public FileRecord ingest(IngestRequest r, Consumer<FileRecord> inTransaction) {
        long t0 = System.nanoTime();
        Double queuedMs = Bulkheads.QueueWait.get();
        if (queuedMs != null) {
            trace.measured("QUEUED", Instant.now().minusNanos((long) (queuedMs * 1e6)), queuedMs, "OK",
                    Map.of("executor", r.category().bulkheadName() + "-executor"));
        }
        StoredObject stored = null;
        try {
            TraceRecorder.Span ps = trace.start("POLICY_RESOLVED");
            RoutingPolicy policy = policies.get(r.category());
            ps.attr("category", r.category()).attr("primary", policy.primaryStorage())
                    .attr("fallback", policy.fallbackStorage()).attr("encryption", policy.encryptionRequired())
                    .attr("maxRetries", policy.maxRetries()).attr("policyVersion", policy.version()).end();

            Instant now = Instant.now();
            stored = write(r.fileId(), r.category(), policy, r.source(), now);

            FileRecord record = new FileRecord(r.fileId(), r.category(), r.originalName(), r.contentType(),
                    r.source().size(), stored.storedSize(), stored.originalSha256(), stored.storedSha256(),
                    stored.encrypted(), stored.encrypted() ? StreamingAead.ALGORITHM : null, stored.wrappedDek(),
                    stored.keyId(), stored.storage(), stored.key(), stored.intended(), stored.failover(),
                    FileRecord.AVAILABLE, r.region(), r.severity(), r.attributes(), r.actor().username(),
                    TraceContext.traceId(), r.idempotencyKey(), now, null, null, null);

            TraceRecorder.Span ms = trace.start("METADATA_COMMITTED");
            try {
                tx.executeWithoutResult(s -> {
                    files.insert(record);
                    if (inTransaction != null) inTransaction.accept(record);
                });
                ms.attr("fileId", record.id()).attr("storage", record.storageBackend())
                        .attr("originalSha256", record.originalSha256()).end();
            } catch (RuntimeException e) {
                ms.fail(e);
                throw e;
            }
            long total = System.nanoTime() - t0 + (queuedMs == null ? 0 : (long) (queuedMs * 1e6));
            ops.record(r.category().name(), stored.storage(), "ingest", Status.SUCCESS, total, r.source().size(), Source.LIVE);
            return record;
        } catch (RuntimeException e) {
            long total = System.nanoTime() - t0 + (queuedMs == null ? 0 : (long) (queuedMs * 1e6));
            ops.record(r.category().name(), stored == null ? null : stored.storage(), "ingest", Status.ERROR, total, 0, Source.LIVE);
            if (stored != null) deleteQuietly(stored, r.category());
            throw e;
        }
    }

    private void deleteQuietly(StoredObject s, FileCategory category) {
        try {
            gateway.delete(s.storage(), s.key(), category.name(), Source.LIVE);
        } catch (Exception e) {
            log.warn("Could not remove orphaned object {} on {}: {}", s.key(), s.storage(), e.getMessage());
        }
    }

    /** Policy-driven write with retries, circuit-breaker skip and failover. */
    public StoredObject write(UUID fileId, FileCategory category, RoutingPolicy policy, ReplayableSource src, Instant at) {
        String key = storageKey(category, fileId, at);
        List<StorageType> chain = policy.primaryStorage() == policy.fallbackStorage()
                ? List.of(policy.primaryStorage())
                : List.of(policy.primaryStorage(), policy.fallbackStorage());
        List<String> failures = new ArrayList<>();
        Exception last = null;
        int attempts = 0;
        for (int i = 0; i < chain.size(); i++) {
            StorageType target = chain.get(i);
            boolean isLast = i == chain.size() - 1;
            if (!isLast && !gateway.isAvailable(target)) {
                String reason = chaos.isDown(target) ? "simulated outage" : "circuit open after repeated failures";
                trace.event("STORAGE_SKIPPED", Map.of("storage", target, "reason", reason));
                failures.add(target + " skipped (" + reason + ")");
                continue;
            }
            int tries = 1 + Math.max(0, policy.maxRetries());
            for (int a = 1; a <= tries; a++) {
                attempts++;
                try {
                    StoredObject so = writeOnce(target, key, fileId, category, policy, src, attempts);
                    boolean failover = target != policy.primaryStorage();
                    if (failover) onFailover(category, policy.primaryStorage(), target, String.join("; ", failures), fileId);
                    return new StoredObject(so.storage(), so.key(), so.storedSize(), so.originalSha256(), so.storedSha256(),
                            so.encrypted(), so.wrappedDek(), so.keyId(), policy.primaryStorage(), failover, attempts);
                } catch (SourceReadException e) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "SOURCE_READ_FAILED",
                            "Could not read the uploaded content: " + e.getMessage());
                } catch (Exception e) {
                    last = e;
                    failures.add(target + " attempt " + a + ": " + e.getMessage());
                    if (chaos.isDown(target)) break; // no point retrying a disabled backend
                    if (a < tries) sleep(Math.min(1000, 100L << (a - 1)));
                }
            }
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("category", category.name());
        details.put("attempts", failures);
        throw new StorageUnavailableException("No storage backend accepted the " + category + " write: "
                + String.join("; ", failures), details, last);
    }

    private StoredObject writeOnce(StorageType target, String key, UUID fileId, FileCategory category,
                                   RoutingPolicy policy, ReplayableSource src, int attempt) throws IOException {
        CryptoService.Material mat = policy.encryptionRequired() ? crypto.newMaterial(fileId) : null;
        long plainSize = src.size();
        long expectedStored = mat != null ? crypto.ciphertextSize(plainSize) : plainSize;
        TraceRecorder.Span span = trace.start("STORAGE_WRITE").attr("storage", target).attr("attempt", attempt).attr("key", key);
        Instant encStart = Instant.now();
        SourceGuard guard = null;
        try (InputStream raw = src.open()) {
            guard = new SourceGuard(raw);
            MessageDigest plainMd = Hashing.sha256();
            CountingInputStream plainCount = new CountingInputStream(new DigestInputStream(guard, plainMd));
            StreamingAead.EncryptingInputStream enc = mat != null ? crypto.encrypt(plainCount, mat, fileId) : null;
            MessageDigest storedMd = Hashing.sha256();
            InputStream toStore = new DigestInputStream(enc != null ? enc : plainCount, storedMd);
            final SourceGuard g = guard;
            long written = gateway.write(target, key, toStore, expectedStored, category.name(), Source.LIVE, g::failed);
            if (plainCount.count() != plainSize) {
                throw new IOException("source size changed during upload (" + plainCount.count() + " != " + plainSize + ")");
            }
            double ms = span.elapsedMs();
            span.attr("bytes", written)
                    .attr("throughputMBps", ms > 0 ? Math.round(written / 1048.576 / ms * 100) / 100.0 : null)
                    .end();
            String originalHex = Hashing.hex(plainMd.digest());
            String storedHex = Hashing.hex(storedMd.digest());
            if (enc != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("algorithm", StreamingAead.ALGORITHM);
                attrs.put("segments", enc.segments());
                attrs.put("keyId", mat.keyId());
                attrs.put("mode", "streamed inline with STORAGE_WRITE (CPU time shown)");
                trace.measured("ENCRYPTING", encStart, enc.cryptoNanos() / 1e6, "OK", attrs);
            }
            return new StoredObject(target, key, written, originalHex, storedHex, mat != null,
                    mat == null ? null : mat.wrappedDek(), mat == null ? null : mat.keyId(), policy.primaryStorage(),
                    false, attempt);
        } catch (IOException | RuntimeException e) {
            span.fail(e);
            if (guard != null && guard.failed()) throw new SourceReadException(e.getMessage(), e);
            throw e;
        }
    }

    private void onFailover(FileCategory category, StorageType from, StorageType to, String reason, UUID fileId) {
        SimulationService.Modes modes = simulation.current();
        trace.event("FAILOVER", Map.of("from", from, "to", to, "reason", reason));
        log.warn("FAILOVER {}: {} -> {} for file {} ({})", category, from, to, fileId, reason);
        failoverCounters.computeIfAbsent(category + "|" + from + "|" + to, k -> Counter.builder("filegrid.failover")
                .description("Writes redirected from the primary to the fallback storage")
                .tag("category", category.name()).tag("from", from.name()).tag("to", to.name())
                .register(registry)).increment();
        try {
            jdbc.update("""
                    INSERT INTO failover_events (category, from_storage, to_storage, reason, file_id, meter_mode, fault_mode, trace_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", category.name(), from.name(), to.name(),
                    reason.length() > 1000 ? reason.substring(0, 1000) : reason, fileId,
                    modes.meterMode(), modes.faultMode(), TraceContext.traceId());
        } catch (Exception e) {
            log.warn("Could not record failover event: {}", e.getMessage());
        }
        alerts.raise("FAILOVER", "failover:" + category + ":" + from + ":" + to, AlertService.Severity.WARNING,
                category + " failing over " + from + " → " + to,
                "Primary storage " + from + " did not accept " + category + " writes (" + reason + "). Files are being "
                        + "written to fallback " + to + " and their real location is recorded in metadata. No data lost.",
                Map.of("category", category.name(), "from", from.name(), "to", to.name()));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Distinguishes "the client's bytes are unreadable" from "the storage failed". */
    static final class SourceReadException extends IOException {
        SourceReadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class SourceGuard extends FilterInputStream {
        private volatile boolean failed;

        SourceGuard(InputStream in) {
            super(in);
        }

        boolean failed() { return failed; }

        @Override
        public int read() throws IOException {
            try {
                return super.read();
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return super.read(b, off, len);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }
    }
}
