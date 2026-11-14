package ro.ppc.filegrid.simulator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.meter.MeterIngestService;
import ro.ppc.filegrid.security.Actor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Controls the smart-meter simulator (internal service on app-net) through
 * FileGrid, so the UI needs no direct access to it and every change is
 * authenticated, audited and recorded as a load-regime period.
 */
@RestController
@RequestMapping("/api/v1/simulator")
public class SimulatorController {

    private static final Logger log = LoggerFactory.getLogger(SimulatorController.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    public record ModeRequest(String meterMode, String faultMode) {}

    public record DuplicateRequest(Integer count) {}

    public record GridEventRequest(String region, String type, Integer durationSeconds) {}

    static final java.util.Set<String> GRID_EVENT_TYPES =
            java.util.Set.of("VOLTAGE_SAG", "OVERCURRENT", "CONSUMPTION_SPIKE", "SILENCE", "CLEAR");

    private final SimulationService simulation;
    private final AuditService audit;
    private final MeterIngestService meters;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public SimulatorController(SimulationService simulation, AuditService audit, MeterIngestService meters,
                               ObjectMapper mapper, JdbcTemplate jdbc, FileGridProperties props) {
        this.simulation = simulation;
        this.audit = audit;
        this.meters = meters;
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.baseUrl = props.simulator().url().replaceAll("/+$", "");
    }

    /** Make sure the regime timeline starts with an open period (simulator boots in NORMAL). */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureOpenPeriod() {
        try {
            jdbc.update("""
                    INSERT INTO simulation_periods (meter_mode, fault_mode, changed_by)
                    SELECT 'NORMAL', 'OFF', 'startup'
                    WHERE NOT EXISTS (SELECT 1 FROM simulation_periods WHERE ended_at IS NULL)""");
        } catch (DuplicateKeyException ignored) {
            // another replica created it concurrently
        } catch (Exception e) {
            log.warn("Could not initialise simulation period: {}", e.getMessage());
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recorded", simulation.current());
        try {
            out.put("simulator", call("GET", "/control/status", null, 3));
            out.put("reachable", true);
        } catch (Exception e) {
            out.put("reachable", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    @PutMapping("/mode")
    public Map<String, Object> mode(@RequestBody ModeRequest req) {
        String meter = SimulationService.normalize(req.meterMode(), SimulationService.METER_MODES, "meterMode");
        String fault = SimulationService.normalize(req.faultMode(), SimulationService.FAULT_MODES, "faultMode");
        if (meter == null && fault == null) throw ApiException.badRequest("NOTHING_TO_CHANGE", "Provide meterMode and/or faultMode");
        Map<String, Object> body = new LinkedHashMap<>();
        if (meter != null) body.put("meterMode", meter);
        if (fault != null) body.put("faultMode", fault);
        Map<String, Object> simResponse;
        try {
            simResponse = call("POST", "/control/mode", body, 5);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "SIMULATOR_UNREACHABLE", "Simulator unreachable: " + e.getMessage());
        }
        Actor.RequestActor actor = Actor.current();
        SimulationService.Modes modes = simulation.switchTo(meter, fault, actor.username());
        audit.record(actor, "SIMULATOR_MODE", null, null, "SUCCESS", Map.of("meterMode", modes.meterMode(), "faultMode", modes.faultMode()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recorded", modes);
        out.put("simulator", simResponse);
        return out;
    }

    /** Replays already-acknowledged readings with the same idempotency keys to prove zero duplication. */
    @PostMapping("/duplicates")
    public Map<String, Object> duplicates(@RequestBody(required = false) DuplicateRequest req) {
        int count = req == null || req.count() == null ? 50 : Math.max(1, Math.min(req.count(), 1000));
        Map<String, Object> before = meters.integrityReport();
        Map<String, Object> simResponse;
        try {
            simResponse = call("POST", "/control/duplicates", Map.of("count", count), 60);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "SIMULATOR_UNREACHABLE", "Simulator unreachable: " + e.getMessage());
        }
        Map<String, Object> after = meters.integrityReport();
        audit.record(Actor.current(), "DUPLICATE_REPLAY", null, "METER_READINGS", "SUCCESS", Map.of("count", count));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("replay", simResponse);
        out.put("ledgerBefore", before);
        out.put("ledgerAfter", after);
        return out;
    }

    /**
     * Demo: makes one region's meter data anomalous for a while (voltage sag, overcurrent,
     * consumption spikes, or silence = outage) so the dispatch GRID_* alerts can be shown live.
     */
    @PostMapping("/grid-event")
    public Map<String, Object> gridEvent(@RequestBody GridEventRequest req) {
        String region = ro.ppc.filegrid.common.Region.parse(req.region()).label();
        String type = req.type() == null ? "" : req.type().trim().toUpperCase(java.util.Locale.ROOT);
        if (!GRID_EVENT_TYPES.contains(type)) {
            throw ApiException.badRequest("INVALID_GRID_EVENT", "type must be one of " + GRID_EVENT_TYPES);
        }
        int duration = req.durationSeconds() == null ? 300 : Math.max(30, Math.min(req.durationSeconds(), 1800));
        Map<String, Object> simResponse;
        try {
            simResponse = call("POST", "/control/grid-event",
                    Map.of("region", region, "type", type, "durationSeconds", duration), 5);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "SIMULATOR_UNREACHABLE", "Simulator unreachable: " + e.getMessage());
        }
        audit.record(Actor.current(), "SIMULATOR_GRID_EVENT", null, "METER_READINGS", "SUCCESS",
                Map.of("region", region, "type", type, "durationSeconds", duration));
        return simResponse;
    }

    private Map<String, Object> call(String method, String path, Object body, int timeoutSeconds) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(timeoutSeconds));
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 300) throw new IllegalStateException("simulator returned HTTP " + r.statusCode() + ": " + r.body());
        return mapper.readValue(r.body(), MAP);
    }
}
