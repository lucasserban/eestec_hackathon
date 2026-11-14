package ro.ppc.filegrid.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.config.FileGridProperties;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class AlertNotifierTest {

    private static AlertNotifier notifier(String webhook, String notifierUrl) {
        FileGridProperties props = new FileGridProperties("api-test", null, null, null, null, null, null, null,
                new FileGridProperties.Alerts(webhook, notifierUrl, "tok", Duration.ofSeconds(2), 30,
                        Duration.ofSeconds(10)),
                null, null);
        return new AlertNotifier(props, new ObjectMapper());
    }

    @Test
    void payloadCarriesLifecycleEventAndAlertId() {
        Map<String, Object> p = notifier(null, null).payload(AlertNotifier.Event.RAISED, 7L, "STORAGE_DOWN",
                "CRITICAL", "S3 down", "probe failed", Map.of("storage", "S3"));
        assertThat(p).containsEntry("event", "RAISED").containsEntry("alertId", 7L)
                .containsEntry("rule", "STORAGE_DOWN").containsEntry("severity", "CRITICAL")
                .containsEntry("instance", "api-test").containsKey("timestamp");
        assertThat(p.get("text")).asString().startsWith("[FileGrid PPC] [CRITICAL] S3 down");
        assertThat(p.get("details")).isEqualTo(Map.of("storage", "S3"));
    }

    @Test
    void resolvedPayloadIsLabelledResolvedAndNullDetailsBecomeEmpty() {
        Map<String, Object> p = notifier(null, null).payload(AlertNotifier.Event.RESOLVED, 7L, "STORAGE_DOWN",
                "CRITICAL", "S3 down", "cleared", null);
        assertThat(p).containsEntry("event", "RESOLVED");
        assertThat(p.get("text")).asString().startsWith("[FileGrid PPC] [RESOLVED] S3 down");
        assertThat(p.get("details")).isEqualTo(Map.of());
    }

    @Test
    void sendIsANoOpWhenNothingIsConfiguredAndNeverThrowsOnBadUrls() {
        assertThatCode(() -> notifier(null, " ").send(AlertNotifier.Event.RAISED, 1L, "R", "INFO", "t", "m", Map.of()))
                .doesNotThrowAnyException();
        assertThatCode(() -> notifier("not a url", "http://127.0.0.1:1/alerts")
                .send(AlertNotifier.Event.RAISED, 1L, "R", "INFO", "t", "m", Map.of()))
                .doesNotThrowAnyException();
    }
}
