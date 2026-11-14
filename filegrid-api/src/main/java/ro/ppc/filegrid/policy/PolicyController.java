package ro.ppc.filegrid.policy;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.security.Actor;
import ro.ppc.filegrid.trace.TraceContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/policies")
public class PolicyController {

    private final PolicyService policies;
    private final AuditService audit;

    public PolicyController(PolicyService policies, AuditService audit) {
        this.policies = policies;
        this.audit = audit;
    }

    @GetMapping
    public List<RoutingPolicy> list() {
        return policies.list();
    }

    @GetMapping("/{category}")
    public RoutingPolicy get(@PathVariable String category) {
        return policies.get(FileCategory.parse(category));
    }

    @PutMapping("/{category}")
    public RoutingPolicy update(@PathVariable String category, @RequestBody PolicyService.PolicyUpdate body) {
        FileCategory c = FileCategory.parse(category);
        Actor.RequestActor actor = Actor.current();
        RoutingPolicy before = policies.get(c);
        RoutingPolicy after = policies.update(c, body, actor.username(), TraceContext.traceId());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("before", before.primaryStorage() + "->" + before.fallbackStorage() + " enc=" + before.encryptionRequired()
                + " retries=" + before.maxRetries());
        details.put("after", after.primaryStorage() + "->" + after.fallbackStorage() + " enc=" + after.encryptionRequired()
                + " retries=" + after.maxRetries());
        details.put("version", after.version());
        audit.record(actor, "POLICY_CHANGE", null, c.name(), "SUCCESS", details);
        return after;
    }

    @GetMapping("/history")
    public List<Map<String, Object>> history(@RequestParam(defaultValue = "50") int limit) {
        return policies.history(Math.max(1, Math.min(limit, 500)));
    }
}
