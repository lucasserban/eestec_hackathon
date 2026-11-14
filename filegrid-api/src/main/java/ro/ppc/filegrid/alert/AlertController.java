package ro.ppc.filegrid.alert;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.security.Actor;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    private final AlertService alerts;

    public AlertController(AlertService alerts) {
        this.alerts = alerts;
    }

    @GetMapping
    public List<AlertService.AlertDto> list(@RequestParam(defaultValue = "false") boolean active,
                                            @RequestParam(defaultValue = "50") int limit) {
        return alerts.list(active, Math.max(1, Math.min(limit, 500)));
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
