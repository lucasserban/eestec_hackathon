package ro.ppc.filegrid.upload;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.files.FileRecord;
import ro.ppc.filegrid.security.Actor;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
@RequestMapping("/api/v1/uploads")
public class UploadController {

    private final UploadService uploads;
    private final long syncWaitMs;

    public UploadController(UploadService uploads, FileGridProperties props) {
        this.uploads = uploads;
        this.syncWaitMs = props.upload().syncWait().toMillis();
    }

    @PostMapping("/init")
    public ResponseEntity<UploadService.SessionView> init(@RequestBody UploadService.InitRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(uploads.init(req, Actor.current()));
    }

    @PatchMapping("/{id}/chunk")
    public Map<String, Object> chunk(@PathVariable UUID id, @RequestParam int index,
                                     @RequestHeader(value = "X-Chunk-Sha256", required = false) String sha256,
                                     HttpServletRequest request) throws IOException {
        return uploads.putChunk(id, index, request.getInputStream(), sha256);
    }

    /** Same as PATCH, for clients/proxies that cannot send PATCH. */
    @PutMapping("/{id}/chunks/{index}")
    public Map<String, Object> chunkPut(@PathVariable UUID id, @PathVariable int index,
                                        @RequestHeader(value = "X-Chunk-Sha256", required = false) String sha256,
                                        HttpServletRequest request) throws IOException {
        return uploads.putChunk(id, index, request.getInputStream(), sha256);
    }

    @GetMapping("/{id}")
    public UploadService.SessionView status(@PathVariable UUID id) {
        return uploads.status(id);
    }

    /**
     * Small/medium files usually finish within the sync window → 200 with the file.
     * Otherwise 202 Accepted; poll GET /uploads/{id} until COMPLETED.
     */
    @PostMapping("/{id}/complete")
    public ResponseEntity<?> complete(@PathVariable UUID id) throws InterruptedException {
        CompletableFuture<FileRecord> f = uploads.complete(id, Actor.current());
        try {
            FileRecord r = f.get(syncWaitMs, TimeUnit.MILLISECONDS);
            if (r != null) return ResponseEntity.ok(Map.of("status", "COMPLETED", "file", r.view()));
        } catch (TimeoutException e) {
            // still assembling: fall through to 202
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new IllegalStateException(e.getCause());
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(uploads.status(id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> abort(@PathVariable UUID id) {
        uploads.abort(id, Actor.current());
        return ResponseEntity.noContent().build();
    }
}
