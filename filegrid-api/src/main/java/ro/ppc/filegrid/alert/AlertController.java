package ro.ppc.filegrid.alert;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.security.Actor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    public record ManualAlertRequest(@NotBlank String title, @NotBlank String message, String severity, String region) {}

    private final AlertService alerts;
    private final AuditService audit;

    public AlertController(AlertService alerts, AuditService audit) {
        this.alerts = alerts;
        this.audit = audit;
    }

    @GetMapping
    public List<AlertService.AlertDto> list(@RequestParam(defaultValue = "false") boolean active,
                                            @RequestParam(defaultValue = "50") int limit) {
        return alerts.list(active, Math.max(1, Math.min(limit, 500)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> raiseManual(@Valid @RequestBody ManualAlertRequest req) {
        Actor.RequestActor actor = Actor.current();
        AlertService.Severity sev = AlertService.Severity.WARNING;
        if (req.severity() != null && !req.severity().isBlank()) {
            try {
                sev = AlertService.Severity.valueOf(req.severity().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_SEVERITY", "severity must be INFO, WARNING or CRITICAL");
            }
        }
        String dedupeKey = "manual:" + UUID.randomUUID();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("triggeredBy", actor.username());
        if (req.region() != null && !req.region().isBlank()) {
            details.put("region", req.region().trim());
        }
        String title = req.title().trim();
        String msg = req.message().trim();
        alerts.raise("MANUAL_DISPATCH", dedupeKey, sev, title, msg, details);
        try {
            audit.record(actor, "ALERT_RAISE", null, null, "SUCCESS",
                    Map.of("title", title, "severity", sev.name(), "dedupeKey", dedupeKey));
        } catch (RuntimeException ignored) {
        }
        return Map.of("dedupeKey", dedupeKey, "severity", sev.name(), "title", title, "triggeredBy", actor.username());
    }

    @PostMapping("/{id}/ack")
    public Map<String, Object> ack(@PathVariable long id) {
        if (!alerts.acknowledge(id, Actor.username())) throw ApiException.notFound("Alert " + id);
        return Map.of("id", id, "acknowledged", true);
    }

    @PostMapping("/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable long id) {
        if (!alerts.close(id, Actor.username())) throw ApiException.notFound("Alert " + id);
        return Map.of("id", id, "resolved", true);
    }
}
