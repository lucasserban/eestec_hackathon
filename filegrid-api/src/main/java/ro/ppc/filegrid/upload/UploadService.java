package ro.ppc.filegrid.upload;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.bulkhead.Bulkheads;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.files.FileRecord;
import ro.ppc.filegrid.files.IngestService;
import ro.ppc.filegrid.files.ReplayableSource;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.trace.TraceContext;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;

/**
 * Resumable chunked uploads (init → PATCH chunk N → complete).
 *
 * <ul>
 *   <li>Chunks (5 MB) are spooled to a staging volume shared by all API replicas,
 *       written to a temp file and atomically renamed — re-sending a chunk is
 *       idempotent, any replica can receive any chunk.</li>
 *   <li>Each chunk may carry {@code X-Chunk-Sha256}; corrupted-in-transit chunks
 *       are rejected (422) and the client simply re-sends them.</li>
 *   <li>The session (and the set of acknowledged chunks) lives in PostgreSQL, so
 *       after a network drop the client asks which chunks are missing and resumes.</li>
 *   <li>Completion streams the chunks in order through the normal ingest pipeline
 *       on the category's bulkhead executor — constant memory for any size.</li>
 * </ul>
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    public record InitRequest(String category, String fileName, String contentType, Long totalSize, String region,
                              String severity, String description, String reference) {}

    public record SessionView(UUID uploadId, FileCategory category, String fileName, long totalSize, int chunkSize,
                              int totalChunks, String status, List<Integer> receivedChunks, long receivedBytes,
                              UUID fileId, String error, String traceId, Instant createdAt, Instant updatedAt) {}

    record Session(UUID id, FileCategory category, String fileName, String contentType, long totalSize, int chunkSize,
                   int totalChunks, String status, String region, String severity, String attributes, UUID fileId,
                   String error, String createdBy, String traceId, Instant createdAt, Instant updatedAt) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final IngestService ingest;
    private final Bulkheads bulkheads;
    private final AuditService audit;
    private final TraceRecorder trace;
    private final Path stagingRoot;
    private final int chunkSize;
    private final Semaphore chunkWrites;

    public UploadService(JdbcTemplate jdbc, ObjectMapper mapper, IngestService ingest, Bulkheads bulkheads,
                         AuditService audit, TraceRecorder trace, FileGridProperties props) throws IOException {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.ingest = ingest;
        this.bulkheads = bulkheads;
        this.audit = audit;
        this.trace = trace;
        this.stagingRoot = Path.of(props.upload().stagingDir()).toAbsolutePath();
        this.chunkSize = Math.max(256 * 1024, Math.min(props.upload().chunkSize(), 32 * 1024 * 1024));
        this.chunkWrites = new Semaphore(Math.max(1, props.upload().maxConcurrentChunkWrites()));
        Files.createDirectories(stagingRoot);
    }

    public Path stagingRoot() { return stagingRoot; }

    // ------------------------------------------------------------------------------------------

    public SessionView init(InitRequest req, Actor.RequestActor actor) {
        FileCategory c = FileCategory.parse(req.category());
        if (!c.manualUpload()) throw ApiException.badRequest("WRONG_ENDPOINT", "Meter readings use POST /api/v1/meter-readings");
        if (actor.has("FIELD") && !actor.has("ADMIN") && !actor.has("DISPATCH")
                && c != FileCategory.FAULT_RECORDS && c != FileCategory.DRONE_VIDEOS) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "FIELD role may only upload FAULT_RECORDS and DRONE_VIDEOS");
        }
        if (req.totalSize() == null || req.totalSize() < 0) throw ApiException.badRequest("INVALID_SIZE", "totalSize is required");
        if (req.totalSize() > c.maxSizeBytes()) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "TOO_LARGE", c + " limit is " + c.maxSizeBytes() + " bytes");
        }
        var meta = ro.ppc.filegrid.files.FileController.validateMeta(c, req.region(), req.severity(), req.description(), req.reference());
        String name = ro.ppc.filegrid.files.FileController.sanitizeName(req.fileName());
        int total = req.totalSize() == 0 ? 1 : (int) ((req.totalSize() + chunkSize - 1) / chunkSize);
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upload_sessions (id, category, file_name, content_type, total_size, chunk_size, total_chunks,
                                             status, region, severity, attributes, created_by, trace_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UPLOADING', ?, ?, ?::jsonb, ?, ?)""",
                id, c.name(), name, req.contentType(), req.totalSize(), chunkSize, total, meta.region(), meta.severity(),
                json(meta.attributes()), actor.username(), TraceContext.traceId());
        trace.event("UPLOAD_INITIATED", Map.of("uploadId", id, "category", c, "totalSize", req.totalSize(),
                "chunks", total, "chunkSize", chunkSize));
        return view(load(id));
    }

    public Map<String, Object> putChunk(UUID id, int index, InputStream body, String expectedSha256) {
        Session s = load(id);
        if (!"UPLOADING".equals(s.status()) && !"FAILED".equals(s.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "UPLOAD_NOT_ACTIVE", "Upload is " + s.status());
        }
        if (index < 0 || index >= s.totalChunks()) {
            throw ApiException.badRequest("INVALID_CHUNK", "index must be in [0, " + (s.totalChunks() - 1) + "]");
        }
        long expectedSize = index < s.totalChunks() - 1
                ? s.chunkSize()
                : s.totalSize() - (long) s.chunkSize() * (s.totalChunks() - 1);
        if (!chunkWrites.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CHUNK_WRITES_SATURATED", "Too many chunks in flight; retry");
        }
        TraceRecorder.Span span = trace.start("CHUNK_RECEIVED").attr("uploadId", id).attr("index", index);
        Path dir = stagingRoot.resolve(id.toString());
        Path tmp = null;
        try {
            Files.createDirectories(dir);
            tmp = dir.resolve(index + ".part.tmp-" + UUID.randomUUID().toString().substring(0, 8));
            MessageDigest md = Hashing.sha256();
            long written = 0;
            byte[] buf = new byte[64 * 1024];
            try (OutputStream out = Files.newOutputStream(tmp)) {
                int n;
                while ((n = body.read(buf)) != -1) {
                    written += n;
                    if (written > expectedSize) {
                        throw ApiException.badRequest("CHUNK_TOO_LARGE", "chunk " + index + " exceeds " + expectedSize + " bytes");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (written != expectedSize) {
                throw ApiException.badRequest("CHUNK_INCOMPLETE",
                        "chunk " + index + " has " + written + " bytes, expected " + expectedSize + " (connection dropped?)");
            }
            String sha = Hashing.hex(md.digest());
            if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.trim().equalsIgnoreCase(sha)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CHUNK_CHECKSUM_MISMATCH",
                        "chunk " + index + " was corrupted in transit (sha256 " + sha + "); re-send it");
            }
            Path target = dir.resolve(index + ".part");
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
            jdbc.update("""
                    INSERT INTO upload_chunks (upload_id, chunk_index, size, sha256) VALUES (?, ?, ?, ?)
                    ON CONFLICT (upload_id, chunk_index) DO UPDATE SET size = EXCLUDED.size, sha256 = EXCLUDED.sha256,
                                                                      received_at = now()""",
                    id, index, (int) written, sha);
            jdbc.update("UPDATE upload_sessions SET updated_at = now(), status = 'UPLOADING', error = NULL WHERE id = ? AND status IN ('UPLOADING','FAILED')", id);
            Integer received = jdbc.queryForObject("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", Integer.class, id);
            span.attr("bytes", written).attr("sha256", sha).end();
            return Map.of("uploadId", id, "index", index, "size", written, "sha256", sha,
                    "receivedChunks", received == null ? 0 : received, "totalChunks", s.totalChunks());
        } catch (IOException e) {
            span.fail(e);
            throw new ApiException(HttpStatus.BAD_REQUEST, "CHUNK_INTERRUPTED",
                    "chunk " + index + " transfer interrupted: " + e.getMessage() + " — re-send it");
        } catch (RuntimeException e) {
            span.fail(e);
            throw e;
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
            chunkWrites.release();
        }
    }

    public SessionView status(UUID id) {
        return view(load(id));
    }

    /**
     * Assembles and stores the file on the category bulkhead. The returned future
     * completes with the stored file; the controller waits a bounded time and
     * otherwise answers 202 (the client polls {@link #status}).
     */
    public CompletableFuture<FileRecord> complete(UUID id, Actor.RequestActor actor) {
        Session s = load(id);
        if ("COMPLETED".equals(s.status())) {
            return CompletableFuture.completedFuture(null);
        }
        List<Integer> chunks = receivedChunks(id);
        if (chunks.size() != s.totalChunks()) {
            throw new ApiException(HttpStatus.CONFLICT, "CHUNKS_MISSING",
                    "Received " + chunks.size() + "/" + s.totalChunks() + " chunks", Map.of("missing", missing(s, chunks)));
        }
        int claimed = jdbc.update("""
                UPDATE upload_sessions SET status = 'ASSEMBLING', updated_at = now(), error = NULL
                WHERE id = ? AND (status IN ('UPLOADING','FAILED')
                                  OR (status = 'ASSEMBLING' AND updated_at < now() - interval '10 minutes'))""", id);
        if (claimed == 0) {
            return CompletableFuture.completedFuture(null); // another request/replica is assembling it
        }
        Path dir = stagingRoot.resolve(id.toString());
        ReplayableSource source = chunkedSource(dir, s.totalChunks(), s.totalSize());
        UUID fileId = UUID.randomUUID();
        Map<String, Object> attrs = parseAttrs(s.attributes());
        attrs.put("uploadId", id.toString());
        attrs.put("chunks", s.totalChunks());
        return bulkheads.submit(s.category(), () -> {
            TraceRecorder.Span asm = trace.start("ASSEMBLING").attr("uploadId", id).attr("chunks", s.totalChunks())
                    .attr("bytes", s.totalSize());
            try {
                FileRecord r = ingest.ingest(new IngestService.IngestRequest(fileId, s.category(), s.fileName(),
                        s.contentType(), source, s.region(), s.severity(), attrs, actor, null), null);
                jdbc.update("UPDATE upload_sessions SET status = 'COMPLETED', file_id = ?, updated_at = now() WHERE id = ?",
                        r.id(), id);
                asm.attr("fileId", r.id()).end();
                audit.record(actor, "UPLOAD", r.id(), s.category().name(), "SUCCESS", Map.of(
                        "name", r.originalName(), "bytes", r.sizeBytes(), "storage", r.storageBackend().name(),
                        "failover", r.failover(), "encrypted", r.encrypted(), "chunks", s.totalChunks(),
                        "originalSha256", r.originalSha256()));
                deleteDirQuietly(dir);
                return r;
            } catch (RuntimeException e) {
                asm.fail(e);
                jdbc.update("UPDATE upload_sessions SET status = 'FAILED', error = ?, updated_at = now() WHERE id = ?",
                        truncate(e.getMessage(), 1000), id);
                audit.record(actor, "UPLOAD", fileId, s.category().name(), "FAILURE",
                        Map.of("uploadId", id.toString(), "error", String.valueOf(e.getMessage())));
                throw e;
            }
        });
    }

    public void abort(UUID id, Actor.RequestActor actor) {
        Session s = load(id);
        if ("COMPLETED".equals(s.status())) throw new ApiException(HttpStatus.CONFLICT, "ALREADY_COMPLETED", "Upload already completed");
        jdbc.update("UPDATE upload_sessions SET status = 'ABORTED', updated_at = now() WHERE id = ?", id);
        deleteDirQuietly(stagingRoot.resolve(id.toString()));
        trace.event("UPLOAD_ABORTED", Map.of("uploadId", id, "by", actor.username()));
    }

    /** Removes staging data of sessions idle beyond the TTL (called by the retention job). */
    public int expireStale(long ttlSeconds) {
        List<UUID> stale = jdbc.queryForList("""
                SELECT id FROM upload_sessions
                WHERE status IN ('UPLOADING','FAILED','ABORTED') AND updated_at < now() - make_interval(secs => ?)""",
                UUID.class, ttlSeconds);
        for (UUID id : stale) {
            jdbc.update("UPDATE upload_sessions SET status = 'EXPIRED', updated_at = now() WHERE id = ?", id);
            deleteDirQuietly(stagingRoot.resolve(id.toString()));
        }
        return stale.size();
    }

    // ------------------------------------------------------------------------------------------

    static ReplayableSource chunkedSource(Path dir, int totalChunks, long totalSize) {
        return new ReplayableSource() {
            @Override
            public InputStream open() {
                Enumeration<InputStream> parts = new Enumeration<>() {
                    int next = 0;

                    @Override
                    public boolean hasMoreElements() { return next < totalChunks; }

                    @Override
                    public InputStream nextElement() {
                        if (next >= totalChunks) throw new NoSuchElementException();
                        Path p = dir.resolve((next++) + ".part");
                        try {
                            return Files.newInputStream(p); // opened lazily, one at a time
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException("missing chunk file " + p.getFileName(), e);
                        }
                    }
                };
                return new SequenceInputStream(parts);
            }

            @Override
            public long size() { return totalSize; }
        };
    }

    private Session load(UUID id) {
        List<Session> r = jdbc.query("""
                SELECT id, category, file_name, content_type, total_size, chunk_size, total_chunks, status, region, severity,
                       attributes::text, file_id, error, created_by, trace_id, created_at, updated_at
                FROM upload_sessions WHERE id = ?""", (rs, i) -> new Session(rs.getObject(1, UUID.class),
                FileCategory.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getInt(6),
                rs.getInt(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11),
                rs.getObject(12, UUID.class), rs.getString(13), rs.getString(14), rs.getString(15),
                rs.getTimestamp(16).toInstant(), rs.getTimestamp(17).toInstant()), id);
        if (r.isEmpty()) throw ApiException.notFound("Upload " + id);
        return r.get(0);
    }

    private List<Integer> receivedChunks(UUID id) {
        return jdbc.queryForList("SELECT chunk_index FROM upload_chunks WHERE upload_id = ? ORDER BY chunk_index", Integer.class, id);
    }

    private static List<Integer> missing(Session s, List<Integer> have) {
        java.util.Set<Integer> set = new java.util.HashSet<>(have);
        return java.util.stream.IntStream.range(0, s.totalChunks()).filter(i -> !set.contains(i)).limit(100).boxed().toList();
    }

    private SessionView view(Session s) {
        List<Integer> chunks = receivedChunks(s.id());
        Long bytes = jdbc.queryForObject("SELECT coalesce(sum(size), 0) FROM upload_chunks WHERE upload_id = ?", Long.class, s.id());
        return new SessionView(s.id(), s.category(), s.fileName(), s.totalSize(), s.chunkSize(), s.totalChunks(),
                s.status(), chunks, bytes == null ? 0 : bytes, s.fileId(), s.error(), s.traceId(), s.createdAt(), s.updatedAt());
    }

    private String json(Map<String, Object> m) {
        try {
            return mapper.writeValueAsString(m);
        } catch (Exception e) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseAttrs(String json) {
        try {
            return json == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(mapper.readValue(json, Map.class));
        } catch (Exception e) {
            return new java.util.LinkedHashMap<>();
        }
    }

    private static String truncate(String s, int n) {
        if (s == null) return null;
        return s.length() > n ? s.substring(0, n) : s;
    }

    static void deleteDirQuietly(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException e) {
            log.debug("could not delete staging dir {}: {}", dir, e.getMessage());
        }
    }
}
