package ro.ppc.filegrid.meter;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.bulkhead.BulkheadFullException;
import ro.ppc.filegrid.bulkhead.Bulkheads;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.metrics.OperationRecorder;
import ro.ppc.filegrid.security.Actor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

@RestController
@RequestMapping("/api/v1/meter-readings")
public class MeterController {

    private static final int MAX_BODY = 64 * 1024;

    private final MeterIngestService meters;
    private final Bulkheads bulkheads;
    private final OperationRecorder ops;

    public MeterController(MeterIngestService meters, Bulkheads bulkheads, OperationRecorder ops) {
        this.meters = meters;
        this.bulkheads = bulkheads;
        this.ops = ops;
    }

    /**
     * 201 Created — new reading stored; 200 OK + duplicate=true — already stored
     * (original receipt returned); 409 — same reading in flight (retry);
     * 429/503 — temporarily unable (retry with the same key; nothing is lost).
     */
    @PostMapping
    public CompletableFuture<ResponseEntity<MeterIngestService.Result>> submit(
            HttpServletRequest request,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey) throws IOException {
        byte[] body = readBounded(request.getInputStream());
        MeterIngestService.Reading reading = meters.parse(body);
        String key = meters.idempotencyKey(reading, idempotencyKey);
        Actor.RequestActor actor = Actor.current();
        long t0 = System.nanoTime();
        return bulkheads.submit(FileCategory.METER_READINGS, () -> meters.ingest(body, reading, key, actor))
                .whenComplete((r, e) -> {
                    Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                    if (cause instanceof BulkheadFullException) {
                        ops.record(FileCategory.METER_READINGS.name(), null, "ingest", OperationRecorder.Status.ERROR,
                                System.nanoTime() - t0, 0, OperationRecorder.Source.LIVE);
                    }
                })
                .thenApply(r -> ResponseEntity.status(r.duplicate() ? HttpStatus.OK : HttpStatus.CREATED)
                        .header("X-Idempotency-Key", key)
                        .body(r));
    }

    @GetMapping("/integrity")
    public Map<String, Object> integrity() {
        return meters.integrityReport();
    }

    @GetMapping("/recent")
    public List<Map<String, Object>> recent(@RequestParam(defaultValue = "20") int limit) {
        return meters.recent(Math.max(1, Math.min(limit, 200)));
    }

    private static byte[] readBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > MAX_BODY) {
                throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "READING_TOO_LARGE",
                        "A meter reading must be at most " + MAX_BODY + " bytes");
            }
            out.write(buf, 0, n);
        }
        if (total == 0) throw ApiException.badRequest("EMPTY_BODY", "Request body is empty");
        return out.toByteArray();
    }
}
