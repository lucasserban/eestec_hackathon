package ro.ppc.filegrid.alert;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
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
import ro.ppc.filegrid.security.UserService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    public record ManualAlertRequest(@NotBlank String title, @NotBlank String message, String severity, String region) {}

    public record AssessmentRequest(
            List<String> assignedUsers,
            List<String> assignedGroups,
            String priority,
            String assessmentCategory,
            String actionRequired,
            String sla,
            String notes,
            List<String> checklist,
            Boolean resolve
    ) {}

    public record AssigneeUserDto(String username, String role, String region, String specialty) {}

    public record AssigneeGroupDto(String id, String name, String role, String region, String description, int membersCount) {}

    private static final List<AssigneeGroupDto> DEFAULT_GROUPS = List.of(
            new AssigneeGroupDto("grp-dobrogea-field", "Echipa Intervenție Dobrogea", "FIELD", "Dobrogea",
                    "High/Medium voltage intervention crew & substation technicians (Constanța / Tulcea)", 6),
            new AssigneeGroupDto("grp-muntenia-field", "Echipa Intervenție Muntenia", "FIELD", "Muntenia",
                    "Urban & feeder intervention squad (București / Ilfov / Giurgiu)", 8),
            new AssigneeGroupDto("grp-banat-field", "Echipa Intervenție Banat", "FIELD", "Banat",
                    "Regional line & transformer maintenance crew (Timiș / Arad / Caraș-Severin)", 5),
            new AssigneeGroupDto("grp-uav-drone", "Echipa Inspecție Dronă UAV", "FIELD", "All",
                    "Thermal & HD corridor inspection unit for 110kV overhead lines (LEA)", 4),
            new AssigneeGroupDto("grp-pram-relays", "Brigada PRAM & Protecții Reluare", "FIELD", "All",
                    "Protection relay engineers, COMTRADE fault analysis & distance protection", 4),
            new AssigneeGroupDto("grp-smart-meter", "Brigada Contorizare & Antifraudă", "FIELD", "All",
                    "Smart meter seal audit, EN 50160 voltage verification & concentrator comms", 5),
            new AssigneeGroupDto("grp-dispatch-shift", "Tura Dispecerat Central", "DISPATCH", "All",
                    "Central grid dispatch operators & SCADA switching coordinators", 3),
            new AssigneeGroupDto("grp-platform-admin", "Echipa Platformă & Stocare IT", "ADMIN", "All",
                    "Storage backends (S3/FTP/DB), bulkhead isolation & ingestion pipeline on-call", 3)
    );

    private static final List<AssigneeUserDto> DEFAULT_USERS = List.of(
            new AssigneeUserDto("teren_dobrogea_1", "FIELD", "Dobrogea", "LEA 110kV & Substation Crew Lead"),
            new AssigneeUserDto("teren_dobrogea_2", "FIELD", "Dobrogea", "PRAM & Fault Record Technician"),
            new AssigneeUserDto("teren_muntenia_1", "FIELD", "Muntenia", "MT/JT Transformer & Feeder Specialist"),
            new AssigneeUserDto("teren_muntenia_2", "FIELD", "Muntenia", "Smart Metering & Tamper Inspector"),
            new AssigneeUserDto("teren_banat_1", "FIELD", "Banat", "Regional Field Intervention Engineer"),
            new AssigneeUserDto("operator_drona_uav", "FIELD", "Dobrogea", "UAV Thermal & Line Inspection Pilot"),
            new AssigneeUserDto("inginer_pram", "FIELD", "Muntenia", "Relay Protection & COMTRADE Analyst"),
            new AssigneeUserDto("dispecer_sef", "DISPATCH", "All", "Shift Supervisor · SCADA & Switching")
    );

    private final AlertService alerts;
    private final AuditService audit;
    private final UserService users;
    private final AlertStreamService stream;

    public AlertController(AlertService alerts, AuditService audit, UserService users, AlertStreamService stream) {
        this.alerts = alerts;
        this.audit = audit;
        this.users = users;
        this.stream = stream;
    }

    public record MyTask(AlertService.AlertDto alert, List<String> via) {}

    /** Live "something changed" feed (SSE) for every signed-in role; clients refetch what they may see. */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return stream.subscribe();
    }

    /**
     * Tickets assigned to the calling user — directly, or through a regional intervention
     * group matching the user's role and region. Open to every signed-in role.
     */
    @GetMapping("/mine")
    public List<MyTask> mine(@RequestParam(defaultValue = "100") int limit) {
        Actor.RequestActor actor = Actor.current();
        List<MyTask> out = new ArrayList<>();
        for (AlertService.AlertDto a : alerts.list(false, 500)) {
            List<String> via = assignmentVia(a, actor);
            if (!via.isEmpty()) out.add(new MyTask(a, via));
            if (out.size() >= Math.max(1, Math.min(limit, 200))) break;
        }
        return out;
    }

    /** The assignee confirms they have seen and accepted the task. */
    @PostMapping("/{id}/accept")
    public Map<String, Object> accept(@PathVariable long id) {
        Actor.RequestActor actor = Actor.current();
        AlertService.AlertDto a = alerts.list(false, 500).stream().filter(x -> x.id() == id).findFirst()
                .orElseThrow(() -> ApiException.notFound("Alert " + id));
        if (assignmentVia(a, actor).isEmpty()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_ASSIGNED", "This ticket is not assigned to you");
        }
        if (!alerts.markAccepted(id, actor.username())) throw ApiException.notFound("Ticket " + id);
        return Map.of("id", id, "accepted", true, "by", actor.username());
    }

    private static List<String> assignmentVia(AlertService.AlertDto a, Actor.RequestActor actor) {
        Object t = a.details() == null ? null : a.details().get("ticket");
        if (!(t instanceof Map<?, ?> ticket)) return List.of();
        String me = actor.username().toLowerCase(Locale.ROOT);
        String role = actor.has("ADMIN") ? "ADMIN" : actor.has("DISPATCH") ? "DISPATCH" : "FIELD";
        String region = inferRegion(actor.username());
        List<String> via = new ArrayList<>();
        if (ticket.get("assignedUsers") instanceof List<?> us) {
            for (Object u : us) {
                if (u != null && u.toString().trim().equalsIgnoreCase(me)) {
                    via.add("direct");
                    break;
                }
            }
        }
        if (ticket.get("assignedGroups") instanceof List<?> gs) {
            for (Object g : gs) {
                for (AssigneeGroupDto def : DEFAULT_GROUPS) {
                    if (def.name().equals(String.valueOf(g)) && def.role().equals(role)
                            && !"All".equals(def.region()) && def.region().equalsIgnoreCase(region)) {
                        via.add("group: " + def.name());
                    }
                }
            }
        }
        return via;
    }

    @GetMapping
    public List<AlertService.AlertDto> list(@RequestParam(defaultValue = "false") boolean active,
                                            @RequestParam(defaultValue = "50") int limit) {
        return alerts.list(active, Math.max(1, Math.min(limit, 500)));
    }

    @GetMapping("/assignees")
    public Map<String, Object> assignees() {
        List<AssigneeUserDto> mergedUsers = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        try {
            for (UserService.UserView u : users.list()) {
                if (!u.enabled()) continue;
                String normRole = "USER".equalsIgnoreCase(u.role()) ? "FIELD" : u.role().toUpperCase(Locale.ROOT);
                String region = inferRegion(u.username());
                String specialty = "ADMIN".equals(normRole)
                        ? "Platform Administrator"
                        : "DISPATCH".equals(normRole)
                        ? "Grid Dispatch Operator"
                        : "Field Intervention Technician";
                mergedUsers.add(new AssigneeUserDto(u.username(), normRole, region, specialty));
                seen.add(u.username().toLowerCase(Locale.ROOT));
            }
        } catch (Exception ignored) {
            // DB unavailable or empty — fallback roster still populates
        }
        for (AssigneeUserDto d : DEFAULT_USERS) {
            if (seen.add(d.username().toLowerCase(Locale.ROOT))) {
                mergedUsers.add(d);
            }
        }
        return Map.of("users", mergedUsers, "groups", DEFAULT_GROUPS);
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

    @PostMapping("/{id}/assign")
    public Map<String, Object> assign(@PathVariable long id, @RequestBody(required = false) AssessmentRequest req) {
        Actor.RequestActor actor = Actor.current();
        boolean shouldResolve = req != null && Boolean.TRUE.equals(req.resolve());
        Map<String, Object> patch = buildTicketPatch(req, actor.username(), shouldResolve);
        if (shouldResolve) {
            String summary = buildResolutionSummary(req, actor.username());
            if (!alerts.close(id, actor.username(), patch, summary)) throw ApiException.notFound("Alert " + id);
        } else {
            if (!alerts.assign(id, actor.username(), patch)) throw ApiException.notFound("Alert " + id);
        }
        try {
            audit.record(actor, shouldResolve ? "ALERT_RESOLVE" : "ALERT_ASSIGN", null, null, "SUCCESS",
                    Map.of("alertId", id, "resolved", shouldResolve, "ticket", patch.getOrDefault("ticket", Map.of())));
        } catch (RuntimeException ignored) {
        }
        return Map.of("id", id, "assigned", true, "resolved", shouldResolve, "ticket", patch.getOrDefault("ticket", Map.of()));
    }

    @PostMapping("/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable long id, @RequestBody(required = false) AssessmentRequest req) {
        Actor.RequestActor actor = Actor.current();
        Map<String, Object> patch = req != null ? buildTicketPatch(req, actor.username(), true) : Map.of();
        String summary = buildResolutionSummary(req, actor.username());
        if (!alerts.close(id, actor.username(), patch, summary)) throw ApiException.notFound("Alert " + id);
        try {
            if (req != null) {
                audit.record(actor, "ALERT_RESOLVE", null, null, "SUCCESS",
                        Map.of("alertId", id, "ticket", patch.getOrDefault("ticket", Map.of())));
            }
        } catch (RuntimeException ignored) {
        }
        return Map.of("id", id, "resolved", true, "ticket", patch.getOrDefault("ticket", Map.of()));
    }

    private static Map<String, Object> buildTicketPatch(AssessmentRequest req, String actor, boolean resolved) {
        if (req == null) return Map.of();
        List<String> users = cleanList(req.assignedUsers());
        List<String> groups = cleanList(req.assignedGroups());
        List<String> checklist = cleanList(req.checklist());
        String now = Instant.now().toString();

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("status", resolved ? "RESOLVED" : "IN_PROGRESS");
        ticket.put("priority", blankOr(req.priority(), "P2"));
        ticket.put("assignedUsers", users);
        ticket.put("assignedGroups", groups);
        ticket.put("assessmentCategory", blankOr(req.assessmentCategory(), "General Dispatch Assessment"));
        ticket.put("actionRequired", blankOr(req.actionRequired(), "Field / Dispatch Verification"));
        ticket.put("sla", blankOr(req.sla(), "2h"));
        ticket.put("notes", blankOr(req.notes(), ""));
        ticket.put("checklist", checklist);
        ticket.put("assessedBy", actor);
        ticket.put("assessedAt", now);
        if (resolved) {
            ticket.put("resolvedBy", actor);
            ticket.put("resolvedAt", now);
        }

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("ticket", ticket);
        if (!users.isEmpty()) patch.put("assignedUsers", String.join(", ", users));
        if (!groups.isEmpty()) patch.put("assignedGroups", String.join(", ", groups));
        if (req.priority() != null && !req.priority().isBlank()) patch.put("priority", req.priority().trim());
        if (req.notes() != null && !req.notes().isBlank()) patch.put("resolutionNotes", req.notes().trim());
        return patch;
    }

    private static String buildResolutionSummary(AssessmentRequest req, String actor) {
        if (req == null) return "Resolved by " + actor + ".";
        List<String> targets = new ArrayList<>();
        List<String> groups = cleanList(req.assignedGroups());
        List<String> users = cleanList(req.assignedUsers());
        if (!groups.isEmpty()) targets.add("Groups: " + String.join(", ", groups));
        if (!users.isEmpty()) targets.add("Users: " + String.join(", ", users));
        StringBuilder sb = new StringBuilder("Resolved by ").append(actor);
        if (!targets.isEmpty()) {
            sb.append(" · Assigned to [").append(String.join(" | ", targets)).append("]");
        }
        if (req.priority() != null && !req.priority().isBlank()) {
            sb.append(" · Priority ").append(req.priority().trim());
        }
        if (req.assessmentCategory() != null && !req.assessmentCategory().isBlank()) {
            sb.append(" · ").append(req.assessmentCategory().trim());
        }
        if (req.notes() != null && !req.notes().isBlank()) {
            sb.append(" — ").append(req.notes().trim());
        }
        return sb.toString();
    }

    private static List<String> cleanList(List<String> raw) {
        if (raw == null) return List.of();
        return raw.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }

    private static String blankOr(String val, String fallback) {
        return val == null || val.isBlank() ? fallback : val.trim();
    }

    private static String inferRegion(String username) {
        String u = username.toLowerCase(Locale.ROOT);
        if (u.contains("dobrogea") || u.contains("dob") || u.contains("cta")) return "Dobrogea";
        if (u.contains("muntenia") || u.contains("mun") || u.contains("buc")) return "Muntenia";
        if (u.contains("banat") || u.contains("ban") || u.contains("tm")) return "Banat";
        return "All";
    }
}
