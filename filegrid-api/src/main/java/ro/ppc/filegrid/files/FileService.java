package ro.ppc.filegrid.files;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.CountingInputStream;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.crypto.CryptoService;
import ro.ppc.filegrid.crypto.IntegrityException;
import ro.ppc.filegrid.metrics.OperationRecorder.Source;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.storage.StorageException;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.storage.StorageNotFoundException;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Read side: integrity verification and verified downloads.
 *
 * <p>Verification streams the object back from its backend, recomputes SHA-256
 * over the stored bytes (and, for encrypted files, authenticates every GCM
 * segment and recomputes SHA-256 over the decrypted original) and compares with
 * the hashes captured at upload time.
 *
 * <p>Downloads ≤ 64 MB are fully verified before the first byte is sent (clean
 * HTTP 409 with proof on mismatch). Larger downloads are verified while
 * streaming; the last block is held back until the hash matches, so a corrupted
 * file never arrives complete at the client.
 */
@Service
public class FileService {

    private static final Logger log = LoggerFactory.getLogger(FileService.class);
    private static final int BLOCK = 64 * 1024;

    public record VerificationResult(UUID fileId, boolean valid, String verdict, String storage, String storageKey,
                                     long expectedStoredBytes, long actualStoredBytes, String expectedStoredSha256,
                                     String actualStoredSha256, boolean encrypted, String expectedOriginalSha256,
                                     String actualOriginalSha256, String gcmAuthentication, Long failedSegment,
                                     double durationMs, Instant verifiedAt) {
        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("valid", valid);
            m.put("verdict", verdict);
            m.put("storage", storage);
            m.put("storageKey", storageKey);
            m.put("expectedStoredBytes", expectedStoredBytes);
            m.put("actualStoredBytes", actualStoredBytes);
            m.put("expectedStoredSha256", expectedStoredSha256);
            m.put("actualStoredSha256", actualStoredSha256);
            m.put("encrypted", encrypted);
            m.put("expectedOriginalSha256", expectedOriginalSha256);
            m.put("actualOriginalSha256", actualOriginalSha256);
            m.put("gcmAuthentication", gcmAuthentication);
            m.put("failedSegment", failedSegment);
            m.put("durationMs", durationMs);
            m.put("verifiedAt", verifiedAt.toString());
            return m;
        }
    }

    private final FileRepository files;
    private final StorageGateway gateway;
    private final CryptoService crypto;
    private final AuditService audit;
    private final AlertService alerts;
    private final TraceRecorder trace;
    private final Counter integrityFailures;
    private final long preVerifyMaxBytes;
    private final Semaphore downloadPermits;

    public FileService(FileRepository files, StorageGateway gateway, CryptoService crypto, AuditService audit,
                       AlertService alerts, TraceRecorder trace, MeterRegistry registry, FileGridProperties props) {
        this.files = files;
        this.gateway = gateway;
        this.crypto = crypto;
        this.audit = audit;
        this.alerts = alerts;
        this.trace = trace;
        this.integrityFailures = Counter.builder("filegrid.integrity.failures")
                .description("Integrity verifications that detected tampering/corruption").register(registry);
        this.preVerifyMaxBytes = props.download().preVerifyMaxBytes();
        this.downloadPermits = new Semaphore(Math.max(1, props.download().maxConcurrent()));
    }

    public FileRecord get(UUID id) {
        return files.findById(id).orElseThrow(() -> ApiException.notFound("File " + id));
    }

    // ------------------------------------------------------------------------------------------
    // Verification
    // ------------------------------------------------------------------------------------------

    public VerificationResult verify(UUID id, Actor.RequestActor actor) {
        FileRecord f = get(id);
        VerificationResult v = verify(f);
        audit.record(actor, "VERIFY", f.id(), f.category().name(), v.valid() ? "SUCCESS" : "FAILURE",
                Map.of("verdict", v.verdict(), "storage", v.storage(), "actualStoredSha256", v.actualStoredSha256()));
        return v;
    }

    VerificationResult verify(FileRecord f) {
        TraceRecorder.Span span = trace.start("INTEGRITY_VERIFY").attr("fileId", f.id()).attr("storage", f.storageBackend());
        long t0 = System.nanoTime();
        MessageDigest storedMd = Hashing.sha256();
        MessageDigest plainMd = Hashing.sha256();
        long storedBytes;
        String gcm = f.encrypted() ? "OK" : "N/A";
        Long failedSegment = null;
        String actualPlain;
        String verdict;
        try (InputStream raw = gateway.read(f.storageBackend(), f.storageKey(), f.category().name(), "verify", Source.LIVE)) {
            CountingInputStream sc = new CountingInputStream(new DigestInputStream(raw, storedMd));
            if (f.encrypted()) {
                DigestInputStream pd = new DigestInputStream(crypto.decrypt(sc, f.wrappedDek(), f.keyId(), f.id()), plainMd);
                boolean authOk = true;
                try {
                    drain(pd);
                } catch (IntegrityException ie) {
                    authOk = false;
                    gcm = "FAILED: " + ie.getMessage();
                    failedSegment = ie.segmentIndex();
                    drain(sc); // finish hashing the raw stored bytes for the proof
                }
                actualPlain = authOk ? Hashing.hex(plainMd.digest()) : null;
            } else {
                drain(sc);
                actualPlain = null;
            }
            storedBytes = sc.count();
        } catch (StorageNotFoundException e) {
            VerificationResult missing = new VerificationResult(f.id(), false, "MISSING — object no longer exists in "
                    + f.storageBackend(), f.storageBackend().name(), f.storageKey(), f.storedSizeBytes(), 0,
                    f.storedSha256(), null, f.encrypted(), f.originalSha256(), null, gcm, null,
                    (System.nanoTime() - t0) / 1e6, Instant.now());
            onResult(f, missing);
            span.warn("object missing");
            return missing;
        } catch (StorageException e) {
            span.fail(e);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE",
                    "Cannot verify right now: " + f.storageBackend() + " is unreachable (" + e.getMessage() + ")");
        } catch (IOException e) {
            span.fail(e);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_READ_FAILED",
                    "Reading " + f.storageBackend() + " failed mid-stream: " + e.getMessage());
        }
        String actualStored = Hashing.hex(storedMd.digest());
        if (!f.encrypted()) actualPlain = actualStored;
        boolean hashOk = actualStored.equals(f.storedSha256()) && storedBytes == f.storedSizeBytes();
        boolean plainOk = !f.encrypted() || (failedSegment == null && f.originalSha256().equals(actualPlain));
        boolean valid = hashOk && plainOk;
        if (valid) verdict = "INTACT — SHA-256 of stored bytes matches the upload-time fingerprint";
        else if (storedBytes != f.storedSizeBytes()) verdict = "CORRUPTED — stored size changed (" + storedBytes + " vs " + f.storedSizeBytes() + " bytes)";
        else verdict = "CORRUPTED — SHA-256 mismatch: the bytes in " + f.storageBackend() + " were altered after upload";
        VerificationResult r = new VerificationResult(f.id(), valid, verdict, f.storageBackend().name(), f.storageKey(),
                f.storedSizeBytes(), storedBytes, f.storedSha256(), actualStored, f.encrypted(), f.originalSha256(),
                actualPlain, gcm, failedSegment, (System.nanoTime() - t0) / 1e6, Instant.now());
        onResult(f, r);
        span.attr("valid", valid).attr("bytes", storedBytes);
        if (valid) span.end(); else span.warn(verdict);
        return r;
    }

    private void onResult(FileRecord f, VerificationResult r) {
        files.markVerified(f.id(), r.valid(), r.asMap());
        String key = "integrity:" + f.id();
        if (!r.valid()) {
            integrityFailures.increment();
            log.error("INTEGRITY FAILURE file={} category={} storage={} key={} expected={} actual={}", f.id(),
                    f.category(), f.storageBackend(), f.storageKey(), f.storedSha256(), r.actualStoredSha256());
            Map<String, Object> d = new LinkedHashMap<>(r.asMap());
            d.put("fileId", f.id().toString());
            d.put("fileName", f.originalName());
            d.put("category", f.category().name());
            alerts.raise("INTEGRITY_FAILURE", key, AlertService.Severity.CRITICAL,
                    "Tampered/corrupted file: " + f.originalName(),
                    r.verdict() + ". Expected SHA-256 " + f.storedSha256() + ", found " + r.actualStoredSha256()
                            + ". The file is quarantined (downloads refused).", d);
        } else if (FileRecord.CORRUPTED.equals(f.status())) {
            alerts.resolve(key);
        }
    }

    private static long drain(InputStream in) throws IOException {
        byte[] buf = new byte[BLOCK];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) total += n;
        return total;
    }

    // ------------------------------------------------------------------------------------------
    // Download
    // ------------------------------------------------------------------------------------------

    public void download(UUID id, Actor.RequestActor actor, HttpServletResponse response) throws IOException {
        FileRecord f = get(id);
        if (FileRecord.CORRUPTED.equals(f.status())) {
            audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "DENIED", Map.of("reason", "file quarantined as CORRUPTED"));
            throw new ApiException(HttpStatus.CONFLICT, "INTEGRITY_FAILURE",
                    "File is quarantined: integrity verification failed", f.integrityReport() == null ? Map.of() : f.integrityReport());
        }
        if (f.sizeBytes() <= preVerifyMaxBytes) {
            VerificationResult v = verify(f);
            if (!v.valid()) {
                audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "DENIED", Map.of("reason", v.verdict()));
                throw new ApiException(HttpStatus.CONFLICT, "INTEGRITY_FAILURE", v.verdict(), v.asMap());
            }
        }
        boolean acquired;
        try {
            acquired = downloadPermits.tryAcquire(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DOWNLOADS_SATURATED", "Too many concurrent downloads; retry shortly");
        }
        TraceRecorder.Span span = trace.start("STORAGE_READ").attr("storage", f.storageBackend()).attr("encrypted", f.encrypted());
        try (InputStream raw = gateway.read(f.storageBackend(), f.storageKey(), f.category().name(), "read", Source.LIVE)) {
            MessageDigest storedMd = Hashing.sha256();
            MessageDigest plainMd = Hashing.sha256();
            DigestInputStream sd = new DigestInputStream(raw, storedMd);
            InputStream plain = f.encrypted() ? crypto.decrypt(sd, f.wrappedDek(), f.keyId(), f.id()) : sd;
            CountingInputStream pc = new CountingInputStream(f.encrypted() ? new DigestInputStream(plain, plainMd) : plain);

            response.setStatus(200);
            response.setContentType(f.contentType() == null || f.contentType().isBlank() ? "application/octet-stream" : f.contentType());
            response.setContentLengthLong(f.sizeBytes());
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename(f.originalName(), StandardCharsets.UTF_8).build().toString());
            response.setHeader("X-FileGrid-SHA256", f.originalSha256());
            response.setHeader("X-FileGrid-Storage", f.storageBackend().name());
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

            OutputStream out = response.getOutputStream();
            byte[] buf = new byte[BLOCK];
            byte[] pending = new byte[BLOCK];
            int pendingLen = 0;
            int n;
            while ((n = readBlock(pc, buf)) > 0) {
                if (pendingLen > 0) out.write(pending, 0, pendingLen);
                byte[] t = pending;
                pending = buf;
                buf = t;
                pendingLen = n;
            }
            String actualStored = Hashing.hex(storedMd.digest());
            boolean ok = actualStored.equals(f.storedSha256()) && pc.count() == f.sizeBytes()
                    && (!f.encrypted() || Hashing.hex(plainMd.digest()).equals(f.originalSha256()));
            if (!ok) {
                throw new IntegrityException("SHA-256 mismatch detected at end of stream (expected " + f.storedSha256()
                        + ", got " + actualStored + ")", -1, null);
            }
            if (pendingLen > 0) out.write(pending, 0, pendingLen); // release the held-back tail only now
            out.flush();
            span.attr("bytes", pc.count()).end();
            trace.event("INTEGRITY_VERIFIED", Map.of("sha256", f.originalSha256(), "mode",
                    f.sizeBytes() <= preVerifyMaxBytes ? "pre-verified + re-hashed while streaming" : "verified while streaming (tail held back)"));
            audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "SUCCESS",
                    Map.of("bytes", pc.count(), "storage", f.storageBackend().name()));
        } catch (IntegrityException e) {
            span.fail(e);
            log.error("Integrity failure while streaming {}: {}", f.id(), e.getMessage());
            verifyQuietly(f);
            audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "FAILURE", Map.of("reason", e.getMessage()));
            throw new ApiException(HttpStatus.CONFLICT, "INTEGRITY_FAILURE", e.getMessage());
        } catch (StorageNotFoundException e) {
            span.fail(e);
            verifyQuietly(f);
            audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "FAILURE", Map.of("reason", "object missing"));
            throw new ApiException(HttpStatus.CONFLICT, "INTEGRITY_FAILURE",
                    "Stored object is missing from " + f.storageBackend());
        } catch (StorageException e) {
            span.fail(e);
            audit.record(actor, "DOWNLOAD", f.id(), f.category().name(), "FAILURE", Map.of("reason", e.getMessage()));
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE",
                    f.storageBackend() + " is unavailable: " + e.getMessage());
        } finally {
            downloadPermits.release();
        }
    }

    private void verifyQuietly(FileRecord f) {
        try {
            verify(f);
        } catch (Exception e) {
            log.warn("Post-failure verification of {} failed: {}", f.id(), e.getMessage());
        }
    }

    private static int readBlock(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }
}
