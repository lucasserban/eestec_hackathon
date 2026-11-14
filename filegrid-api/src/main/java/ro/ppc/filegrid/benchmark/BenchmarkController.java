package ro.ppc.filegrid.benchmark;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.security.Actor;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/benchmark")
public class BenchmarkController {

    private final BenchmarkService benchmarks;
    private final AuditService audit;

    public BenchmarkController(BenchmarkService benchmarks, AuditService audit) {
        this.benchmarks = benchmarks;
        this.audit = audit;
    }

    @PostMapping("/run")
    public ResponseEntity<Map<String, Object>> run(@RequestBody(required = false) BenchmarkService.Params params) {
        Actor.RequestActor actor = Actor.current();
        Map<String, Object> r = benchmarks.start(params, actor);
        audit.record(actor, "BENCHMARK", null, null, "SUCCESS", Map.of("runId", r.get("runId").toString()));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(r);
    }

    @GetMapping("/latest")
    public Map<String, Object> latest() {
        return benchmarks.latest();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return benchmarks.get(id);
    }
}
