package ro.ppc.filegrid.files;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.bulkhead.Bulkheads;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.Region;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.security.TokenService;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@RestController
@RequestMapping("/api/v1/files")
public class FileController {

    static final Set<String> SEVERITIES = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");

    private final FileRepository repo;
    private final FileService files;
    private final IngestService ingest;
    private final FailbackService failback;
    private final Bulkheads bulkheads;
    private final AuditService audit;
    private final TokenService tokens;

    public FileController(FileRepository repo, FileService files, IngestService ingest, FailbackService failback,
                          Bulkheads bulkheads, AuditService audit, TokenService tokens) {
        this.repo = repo;
        this.files = files;
        this.ingest = ingest;
        this.failback = failback;
        this.bulkheads = bulkheads;
        this.audit = audit;
        this.tokens = tokens;
    }

    @GetMapping
    public FileRepository.Page search(@RequestParam(required = false) String category,
                                      @RequestParam(required = false) String storage,
                                      @RequestParam(required = false) String region,
                                      @RequestParam(required = false) String status,
                                      @RequestParam(required = false) String q,
                                      @RequestParam(defaultValue = "false") boolean includeMeterReadings,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "25") int size) {
        return repo.search(new FileRepository.Filter(
                category == null || category.isBlank() ? null : FileCategory.parse(category),
                storage == null || storage.isBlank() ? null : StorageType.parse(storage),
                Region.normalizeOptional(region),
                status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT),
                q, includeMeterReadings, Math.max(0, page), Math.max(1, Math.min(size, 200))));
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return repo.stats();
    }

    /** Manually triggers failback reconciliation of failover files back to their recovered primary storage. */
    @PostMapping("/reconcile")
    public FailbackService.ReconcileResult reconcile() {
        return failback.reconcileNow(Actor.current());
    }

    @GetMapping("/{id}")
    public FileRecord.View get(@PathVariable UUID id) {
        return files.get(id).view();
    }

    /**
     * Single-shot multipart upload (≤ 100 MB) — used by scripts and field devices.
     * The UI uses the resumable chunked API for everything.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public CompletableFuture<ResponseEntity<FileRecord.View>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam String category,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String description,
            @RequestParam(required = false) String reference) {
        FileCategory c = FileCategory.parse(category);
        Actor.RequestActor actor = Actor.current();
        if (!c.manualUpload()) {
            throw ApiException.badRequest("WRONG_ENDPOINT", "Meter readings must be sent to POST /api/v1/meter-readings");
        }
        if (actor.has("FIELD") && !actor.has("ADMIN") && !actor.has("DISPATCH")
                && c != FileCategory.FAULT_RECORDS && c != FileCategory.DRONE_VIDEOS) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "FIELD role may only upload FAULT_RECORDS and DRONE_VIDEOS");
        }
        if (!actor.has("ADMIN") && !actor.has("DISPATCH") && !actor.has("FIELD") && !actor.has("USER") && c != FileCategory.FAULT_RECORDS) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Device API keys may only upload FAULT_RECORDS");
        }
        if (file.isEmpty()) throw ApiException.badRequest("EMPTY_FILE", "file is empty");
        if (file.getSize() > c.maxSizeBytes()) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "TOO_LARGE", c + " limit is " + c.maxSizeBytes() + " bytes");
        }
        Meta meta = validateMeta(c, region, severity, description, reference);
        UUID id = UUID.randomUUID();
        String name = sanitizeName(file.getOriginalFilename());
        ReplayableSource src = ReplayableSource.ofMultipart(file);
        return bulkheads.submit(c, () -> {
            try {
                FileRecord r = ingest.ingest(new IngestService.IngestRequest(id, c, name, file.getContentType(), src,
                        meta.region(), meta.severity(), meta.attributes(), actor, null), null);
                audit.record(actor, "UPLOAD", r.id(), c.name(), "SUCCESS", uploadDetails(r));
                return ResponseEntity.status(HttpStatus.CREATED).body(r.view());
            } catch (RuntimeException e) {
                audit.record(actor, "UPLOAD", id, c.name(), "FAILURE", Map.of("error", String.valueOf(e.getMessage())));
                throw e;
            }
        });
    }

    @GetMapping("/{id}/content")
    public void download(@PathVariable UUID id, HttpServletResponse response) throws IOException {
        String scopedTo = Actor.downloadTicketFileId();
        if (scopedTo != null && !scopedTo.equals(id.toString())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "TICKET_SCOPE", "This download ticket is for a different file");
        }
        files.download(id, Actor.current(), response);
    }

    /** Short-lived, single-file URL so the browser can stream a download natively. */
    @PostMapping("/{id}/download-ticket")
    public Map<String, Object> downloadTicket(@PathVariable UUID id) {
        files.get(id);
        TokenService.IssuedToken t = tokens.issueDownloadTicket(Actor.username(), id);
        return Map.of("url", "/api/v1/files/" + id + "/content?access_token=" + t.token(), "expiresAt", t.expiresAt());
    }

    @GetMapping("/{id}/verify")
    public FileService.VerificationResult verify(@PathVariable UUID id) {
        return files.verify(id, Actor.current());
    }

    @PostMapping("/{id}/verify")
    public FileService.VerificationResult verifyPost(@PathVariable UUID id) {
        return files.verify(id, Actor.current());
    }

    @GetMapping("/{id}/audit")
    public List<AuditService.AuditEntry> fileAudit(@PathVariable UUID id) {
        return audit.list(id, null, 200);
    }

    // ------------------------------------------------------------------------------------------

    public record Meta(String region, String severity, Map<String, Object> attributes) {}

    public static Meta validateMeta(FileCategory c, String region, String severity, String description, String reference) {
        String reg = Region.normalizeOptional(region);
        String sev = severity == null || severity.isBlank() ? null : severity.trim().toUpperCase(Locale.ROOT);
        if (sev != null && !SEVERITIES.contains(sev)) {
            throw ApiException.badRequest("INVALID_SEVERITY", "severity must be one of " + SEVERITIES);
        }
        if (c == FileCategory.FAULT_RECORDS) {
            if (reg == null) throw ApiException.badRequest("REGION_REQUIRED", "Fault records need a region (Muntenia, Banat, Dobrogea)");
            if (sev == null) throw ApiException.badRequest("SEVERITY_REQUIRED", "Fault records need a severity " + SEVERITIES);
        } else if (c != FileCategory.FAULT_RECORDS) {
            sev = null;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (description != null && !description.isBlank()) attrs.put("description", truncate(description, 500));
        if (reference != null && !reference.isBlank()) attrs.put("reference", truncate(reference, 120));
        return new Meta(reg, sev, attrs);
    }

    public static String sanitizeName(String name) {
        if (name == null || name.isBlank()) return "upload-" + Instant.now().toEpochMilli() + ".bin";
        String n = name.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "");
        return truncate(n.isBlank() ? "upload.bin" : n, 255);
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    static Map<String, Object> uploadDetails(FileRecord r) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", r.originalName());
        d.put("bytes", r.sizeBytes());
        d.put("storage", r.storageBackend().name());
        d.put("failover", r.failover());
        d.put("encrypted", r.encrypted());
        d.put("originalSha256", r.originalSha256());
        return d;
    }
}
