package ro.ppc.filegrid.config;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/** Unauthenticated liveness endpoint reachable through the gateway (used by start.sh). */
@RestController
public class PublicHealthController {

    private final String instance;

    public PublicHealthController(FileGridProperties props) {
        this.instance = props.instanceId();
    }

    @GetMapping("/api/v1/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "filegrid-api", "instance", instance, "time", Instant.now().toString());
    }
}
