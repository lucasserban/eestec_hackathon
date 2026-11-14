package ro.ppc.filegrid.audit;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    private final AuditService audit;

    public AuditController(AuditService audit) {
        this.audit = audit;
    }

    @GetMapping
    public List<AuditService.AuditEntry> list(@RequestParam(required = false) UUID fileId,
                                              @RequestParam(required = false) String action,
                                              @RequestParam(defaultValue = "100") int limit) {
        return audit.list(fileId, action, Math.max(1, Math.min(limit, 1000)));
    }

    @GetMapping("/verify-chain")
    public AuditService.ChainReport verifyChain() {
        return audit.verifyChain();
    }
}
