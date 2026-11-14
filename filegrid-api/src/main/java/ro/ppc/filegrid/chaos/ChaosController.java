package ro.ppc.filegrid.chaos;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.files.FileRecord;
import ro.ppc.filegrid.files.FileService;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.storage.ChaosService;
import ro.ppc.filegrid.storage.StorageEngine;
import ro.ppc.filegrid.storage.StorageGateway;
import ro.ppc.filegrid.trace.TraceRecorder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Live-demo controls: simulated storage outages / latency and direct byte
 * tampering inside a storage backend (to prove corruption detection).
 */
@RestController
@RequestMapping("/api/v1/chaos")
public class ChaosController {

    public record OutageRequest(Boolean down, Integer latencyMs) {}

    public record TamperRequest(Long offset) {}

    private final ChaosService chaos;
    private final StorageGateway gateway;
    private final FileService files;
    private final AuditService audit;
    private final TraceRecorder trace;

    public ChaosController(ChaosService chaos, StorageGateway gateway, FileService files, AuditService audit, TraceRecorder trace) {
        this.chaos = chaos;
        this.gateway = gateway;
        this.files = files;
        this.audit = audit;
        this.trace = trace;
    }

    @GetMapping("/storage")
    public Map<StorageType, ChaosService.Flag> flags() {
        return chaos.all();
    }

    @PutMapping("/storage/{storage}")
    public Map<StorageType, ChaosService.Flag> setOutage(@PathVariable String storage, @RequestBody OutageRequest req) {
        StorageType t = StorageType.parse(storage);
        ChaosService.Flag current = chaos.get(t);
        boolean down = req.down() != null ? req.down() : current.down();
        int latency = req.latencyMs() != null ? req.latencyMs() : current.latencyMs();
        Actor.RequestActor actor = Actor.current();
        chaos.set(t, down, latency, actor.username());
        audit.record(actor, "CHAOS_STORAGE", null, null, "SUCCESS", Map.of("storage", t.name(), "down", down, "latencyMs", latency));
        return chaos.all();
    }

    /** Flips one byte of the stored object directly in its backend, bypassing FileGrid's metadata. */
    @PostMapping("/tamper/{fileId}")
    public Map<String, Object> tamper(@PathVariable UUID fileId, @RequestBody(required = false) TamperRequest req) {
        FileRecord f = files.get(fileId);
        long offset = req == null || req.offset() == null ? -1 : req.offset();
        StorageEngine.TamperResult r = gateway.tamper(f.storageBackend(), f.storageKey(), offset);
        Actor.RequestActor actor = Actor.current();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("storage", r.storage().name());
        details.put("key", r.key());
        details.put("offset", r.offset());
        details.put("originalByte", String.format("0x%02X", r.originalByte()));
        details.put("newByte", String.format("0x%02X", r.newByte()));
        audit.record(actor, "TAMPER", f.id(), f.category().name(), "SUCCESS", details);
        trace.event("TAMPERED_IN_STORAGE", details);
        Map<String, Object> out = new LinkedHashMap<>(details);
        out.put("fileId", f.id());
        out.put("objectSize", r.objectSize());
        out.put("metadataUntouched", true);
        out.put("next", "Click 'Verify integrity' or download the file: FileGrid will detect the altered byte.");
        return out;
    }
}
