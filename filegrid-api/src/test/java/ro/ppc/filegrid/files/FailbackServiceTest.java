package ro.ppc.filegrid.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ClusterLock;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.metrics.OperationRecorder;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.storage.ChaosService;
import ro.ppc.filegrid.storage.StorageEngine;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.storage.StorageHealthMonitor;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class FailbackServiceTest {

    static class MemoryEngine implements StorageEngine {
        private final StorageType type;
        final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
        volatile boolean up = true;

        MemoryEngine(StorageType type) {
            this.type = type;
        }

        @Override
        public StorageType type() {
            return type;
        }

        @Override
        public long storeStream(String key, InputStream in, long contentLength) {
            try {
                byte[] data = in.readAllBytes();
                blobs.put(key, data);
                return data.length;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public InputStream retrieveStream(String key) {
            byte[] data = blobs.get(key);
            if (data == null) throw new RuntimeException("missing " + key);
            return new ByteArrayInputStream(data);
        }

        @Override
        public void delete(String key) {
            blobs.remove(key);
        }

        @Override
        public HealthStatus healthCheck() {
            return new HealthStatus(up, 1, up ? "ok" : "down");
        }

        @Override
        public TamperResult tamper(String key, long offset) {
            throw new UnsupportedOperationException();
        }
    }

    private static FileGridProperties testProps() {
        return new FileGridProperties(
                "test-node", null, null,
                new FileGridProperties.Storage(null, null, null, Duration.ofSeconds(5), 5, Duration.ofSeconds(15)),
                null, null, null, Map.of(), null, null, null
        );
    }

    @Test
    void migratesFailoverFileBackToRecoveredPrimaryAndDeletesFallbackCopy() {
        MemoryEngine s3 = new MemoryEngine(StorageType.S3);
        MemoryEngine db = new MemoryEngine(StorageType.DB);
        MemoryEngine ftp = new MemoryEngine(StorageType.FTP);

        ChaosService chaos = new ChaosService(null);
        FileGridProperties props = testProps();
        OperationRecorder recorder = new OperationRecorder(new SimpleMeterRegistry(), null, null, props) {
            @Override
            public void record(String category, StorageType storage, String operation, Status status, long nanos, long bytes, Source source) {
            }
        };
        StorageGateway gateway = new StorageGateway(List.of(s3, db, ftp), chaos, recorder, props);
        List<String> resolvedAlerts = new ArrayList<>();
        AlertService alerts = new AlertService(null, new ObjectMapper(), null) {
            @Override
            public void resolve(String dedupeKey) {
                resolvedAlerts.add(dedupeKey);
            }
        };
        // policies = null: affected categories are best-effort and simply empty in this test
        StorageHealthMonitor health = new StorageHealthMonitor(gateway, chaos, alerts, null, new SimpleMeterRegistry());
        health.check();

        byte[] content = "substation-fault-payload".getBytes(StandardCharsets.UTF_8);
        String sha = Hashing.sha256Hex(content);
        UUID fileId = UUID.randomUUID();
        String key = "fault_records/2026/11/14/" + fileId;
        db.blobs.put(key, content);

        FileRecord record = new FileRecord(
                fileId, FileCategory.FAULT_RECORDS, "fault.bin", "application/octet-stream",
                content.length, content.length, sha, sha,
                false, null, null, null,
                StorageType.DB, key, StorageType.S3, true,
                FileRecord.AVAILABLE, "Muntenia", "HIGH", Map.of(),
                "admin", "trace-12345678", null, Instant.now(), null, null, null
        );

        AtomicBoolean completed = new AtomicBoolean();
        FileRepository repo = new FileRepository(null, new ObjectMapper()) {
            @Override
            public List<FileRecord> findPendingFailback(int limit) {
                return List.of(record);
            }

            @Override
            public boolean completeFailback(UUID id, StorageType fromBackend, StorageType toBackend, String newKey) {
                completed.set(id.equals(fileId) && fromBackend == StorageType.DB && toBackend == StorageType.S3 && key.equals(newKey));
                return completed.get();
            }

            @Override
            public long countPendingFailback(FileCategory category, StorageType intendedStorage, StorageType fallbackStorage) {
                return 0L;
            }
        };

        AuditService audit = new AuditService(null, null, new ObjectMapper()) {
            @Override
            public void record(Actor.RequestActor actor, String action, UUID fid, String category, String outcome, Map<String, Object> details) {
            }
        };
        TraceRecorder trace = new TraceRecorder(null, new ObjectMapper(), props);
        ClusterLock lock = new ClusterLock(null) {
            @Override
            public boolean runIfLeader(long lockId, Runnable task) {
                task.run();
                return true;
            }
        };

        FailbackService service = new FailbackService(repo, null, gateway, health, audit, alerts, trace, lock);
        FailbackService.ReconcileResult res = service.reconcileNow(Actor.RequestActor.system("test"));

        assertThat(res.migrated()).isEqualTo(1);
        assertThat(res.failed()).isZero();
        assertThat(completed).isTrue();
        assertThat(s3.blobs.get(key)).isEqualTo(content);
        assertThat(db.blobs).doesNotContainKey(key);
        assertThat(resolvedAlerts).containsExactly("failover:FAULT_RECORDS:S3:DB");
    }

    @Test
    void skipsWhenIntendedPrimaryIsStillDown() {
        MemoryEngine s3 = new MemoryEngine(StorageType.S3);
        s3.up = false;
        MemoryEngine db = new MemoryEngine(StorageType.DB);
        MemoryEngine ftp = new MemoryEngine(StorageType.FTP);

        ChaosService chaos = new ChaosService(null);
        FileGridProperties props = testProps();
        OperationRecorder recorder = new OperationRecorder(new SimpleMeterRegistry(), null, null, props) {
            @Override
            public void record(String category, StorageType storage, String operation, Status status, long nanos, long bytes, Source source) {
            }
        };
        StorageGateway gateway = new StorageGateway(List.of(s3, db, ftp), chaos, recorder, props);
        AlertService alerts = new AlertService(null, new ObjectMapper(), null) {
            @Override
            public void raise(String rule, String dedupeKey, Severity severity, String title, String message, Map<String, Object> details) {
            }
        };
        // policies = null: affected categories are best-effort and simply empty in this test
        StorageHealthMonitor health = new StorageHealthMonitor(gateway, chaos, alerts, null, new SimpleMeterRegistry());
        health.check();

        byte[] content = "data".getBytes(StandardCharsets.UTF_8);
        String sha = Hashing.sha256Hex(content);
        UUID fileId = UUID.randomUUID();
        String key = "fault_records/2026/11/14/" + fileId;
        db.blobs.put(key, content);

        FileRecord record = new FileRecord(
                fileId, FileCategory.FAULT_RECORDS, "fault.bin", "application/octet-stream",
                content.length, content.length, sha, sha,
                false, null, null, null,
                StorageType.DB, key, StorageType.S3, true,
                FileRecord.AVAILABLE, "Muntenia", "HIGH", Map.of(),
                "admin", "trace-12345678", null, Instant.now(), null, null, null
        );

        AtomicBoolean completed = new AtomicBoolean();
        FileRepository repo = new FileRepository(null, new ObjectMapper()) {
            @Override
            public List<FileRecord> findPendingFailback(int limit) {
                return List.of(record);
            }

            @Override
            public boolean completeFailback(UUID id, StorageType fromBackend, StorageType toBackend, String newKey) {
                completed.set(true);
                return true;
            }
        };

        AuditService audit = new AuditService(null, null, new ObjectMapper()) {
            @Override
            public void record(Actor.RequestActor actor, String action, UUID fid, String category, String outcome, Map<String, Object> details) {
            }
        };
        TraceRecorder trace = new TraceRecorder(null, new ObjectMapper(), props);
        ClusterLock lock = new ClusterLock(null) {
            @Override
            public boolean runIfLeader(long lockId, Runnable task) {
                task.run();
                return true;
            }
        };

        FailbackService service = new FailbackService(repo, null, gateway, health, audit, alerts, trace, lock);
        FailbackService.ReconcileResult res = service.reconcileNow(Actor.RequestActor.system("test"));

        assertThat(res.migrated()).isZero();
        assertThat(res.skipped()).isEqualTo(1);
        assertThat(completed).isFalse();
        assertThat(db.blobs).containsKey(key);
    }
}
