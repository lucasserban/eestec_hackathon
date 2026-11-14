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
 * Pushes new alerts to an optional Slack/Teams-compatible webhook
 * ({@code ALERT_WEBHOOK_URL}). Fire-and-forget: notification problems never
 * affect request processing. Alerts are always logged and shown in the UI.
 */
@Component
public class AlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(AlertNotifier.class);

    private final String webhookUrl;
    private final ObjectMapper mapper;
    private final String instance;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public AlertNotifier(FileGridProperties props, ObjectMapper mapper) {
        this.webhookUrl = props.alerts().webhookUrl();
        this.mapper = mapper;
        this.instance = props.instanceId();
    }

    public void send(String rule, String severity, String title, String message, Map<String, Object> details) {
        if (webhookUrl == null || webhookUrl.isBlank()) return;
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("text", "[FileGrid PPC] [" + severity + "] " + title + "\n" + message);
            payload.put("rule", rule);
            payload.put("severity", severity);
            payload.put("title", title);
            payload.put("message", message);
            payload.put("details", details);
            payload.put("instance", instance);
            payload.put("timestamp", Instant.now().toString());
            HttpRequest req = HttpRequest.newBuilder(URI.create(webhookUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();
            http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((r, e) -> {
                        if (e != null) log.warn("Alert webhook failed: {}", e.getMessage());
                        else if (r.statusCode() >= 300) log.warn("Alert webhook returned HTTP {}", r.statusCode());
                    });
        } catch (Exception e) {
            log.warn("Alert webhook not sent: {}", e.getMessage());
        }
    }
}
