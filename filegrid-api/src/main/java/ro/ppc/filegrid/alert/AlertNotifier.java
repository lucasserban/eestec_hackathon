package ro.ppc.filegrid.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.config.FileGridProperties;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pushes alert lifecycle events (RAISED / RESOLVED) to:
 * <ul>
 *   <li>an optional Slack/Teams-compatible webhook ({@code ALERT_WEBHOOK_URL});</li>
 *   <li>an optional internal notifier service ({@code ALERT_NOTIFIER_URL}, e.g. the
 *       {@code discord-notifier} container), authenticated with a shared token.</li>
 * </ul>
 * Fire-and-forget: notification problems never affect request processing.
 * Alerts are always logged and shown in the UI.
 */
@Component
public class AlertNotifier {

    public static final String TOKEN_HEADER = "X-FileGrid-Notifier-Token";

    public enum Event { RAISED, RESOLVED }

    private static final Logger log = LoggerFactory.getLogger(AlertNotifier.class);

    private final String webhookUrl;
    private final String notifierUrl;
    private final String notifierToken;
    private final ObjectMapper mapper;
    private final String instance;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public AlertNotifier(FileGridProperties props, ObjectMapper mapper) {
        this.webhookUrl = props.alerts().webhookUrl();
        this.notifierUrl = props.alerts().notifierUrl();
        this.notifierToken = props.alerts().notifierToken();
        this.mapper = mapper;
        this.instance = props.instanceId();
    }

    public void send(Event event, Long alertId, String rule, String severity, String title, String message,
                     Map<String, Object> details) {
        if (blank(webhookUrl) && blank(notifierUrl)) return;
        Map<String, Object> payload = payload(event, alertId, rule, severity, title, message, details);
        if (!blank(webhookUrl)) post("webhook", webhookUrl, payload, null);
        if (!blank(notifierUrl)) post("notifier", notifierUrl, payload, notifierToken);
    }

    Map<String, Object> payload(Event event, Long alertId, String rule, String severity, String title,
                                String message, Map<String, Object> details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        String label = event == Event.RESOLVED ? "RESOLVED" : severity;
        payload.put("text", "[FileGrid PPC] [" + label + "] " + title + "\n" + message);
        payload.put("event", event.name());
        payload.put("alertId", alertId);
        payload.put("rule", rule);
        payload.put("severity", severity);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("details", details == null ? Map.of() : details);
        payload.put("instance", instance);
        payload.put("timestamp", Instant.now().toString());
        return payload;
    }

    private void post(String target, String url, Map<String, Object> payload, String token) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)));
            if (!blank(token)) b.header(TOKEN_HEADER, token);
            http.sendAsync(b.build(), HttpResponse.BodyHandlers.discarding())
                    .whenComplete((r, e) -> {
                        if (e != null) log.warn("Alert {} failed: {}", target, e.getMessage());
                        else if (r.statusCode() >= 300) log.warn("Alert {} returned HTTP {}", target, r.statusCode());
                    });
        } catch (Exception e) {
            log.warn("Alert {} not sent: {}", target, e.getMessage());
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
