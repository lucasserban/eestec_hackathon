package ro.ppc.filegrid.metrics;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.alert.AlertService;
import ro.ppc.filegrid.bulkhead.Bulkheads;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.policy.PolicyService;
import ro.ppc.filegrid.simulator.SimulationService;
import ro.ppc.filegrid.storage.StorageHealthMonitor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/metrics")
public class MetricsController {

    private final MetricsQueryService metrics;
    private final StorageHealthMonitor health;
    private final Bulkheads bulkheads;
    private final AlertService alerts;
    private final PolicyService policies;
    private final SimulationService simulation;
    private final String instance;

    public MetricsController(MetricsQueryService metrics, StorageHealthMonitor health, Bulkheads bulkheads,
                             AlertService alerts, PolicyService policies, SimulationService simulation,
                             FileGridProperties props) {
        this.metrics = metrics;
        this.health = health;
        this.bulkheads = bulkheads;
        this.alerts = alerts;
        this.policies = policies;
        this.simulation = simulation;
        this.instance = props.instanceId();
    }

    @GetMapping("/summary")
    public List<Map<String, Object>> summary(@RequestParam(defaultValue = "15") int windowMinutes) {
        return metrics.summary(clampWindow(windowMinutes));
    }

    @GetMapping("/timeseries")
    public List<Map<String, Object>> timeseries(@RequestParam(defaultValue = "15") int windowMinutes,
                                                @RequestParam(defaultValue = "15") int bucketSeconds,
                                                @RequestParam(defaultValue = "ingest") String operation,
                                                @RequestParam(defaultValue = "category") String groupBy) {
        return metrics.timeseries(clampWindow(windowMinutes), bucketSeconds, operation, groupBy);
    }

    /** One call for the dashboard header: health, bulkheads, alerts, policies, regime. */
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("servedBy", instance);
        m.put("storages", health.all());
        m.put("bulkheads", bulkheads.snapshot());
        m.put("activeAlerts", alerts.list(true, 20));
        m.put("policies", policies.list());
        m.put("simulation", simulation.current());
        m.put("headline", metrics.headline(15));
        return m;
    }

    private static int clampWindow(int w) {
        return Math.max(1, Math.min(w, 24 * 60));
    }
}
