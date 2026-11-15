package ro.ppc.filegrid.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-sent events: tells open browsers "alerts changed" within ~1 s so the
 * dashboards refetch immediately instead of waiting for the next poll. Every
 * replica compares the database fingerprint itself, so it works with N API
 * pods without any shared broker. The event carries no data: clients refetch
 * through the normal, role-checked endpoints.
 */
@Service
public class AlertStreamService {

    private static final Logger log = LoggerFactory.getLogger(AlertStreamService.class);

    private final AlertService alerts;
    private final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
    private volatile String last;
    private int ticks;

    public AlertStreamService(AlertService alerts) {
        this.alerts = alerts;
    }

    public SseEmitter subscribe() {
        SseEmitter em = new SseEmitter(0L);
        emitters.add(em);
        em.onCompletion(() -> emitters.remove(em));
        em.onTimeout(() -> emitters.remove(em));
        em.onError(e -> emitters.remove(em));
        try {
            em.send(SseEmitter.event().name("hello").data("ok"));
        } catch (IOException | RuntimeException e) {
            emitters.remove(em);
        }
        return em;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 5000)
    public void tick() {
        if (emitters.isEmpty()) {
            last = null;
            return;
        }
        boolean heartbeat = ++ticks % 15 == 0;
        String fp = null;
        try {
            fp = alerts.fingerprint();
        } catch (Exception e) {
            log.debug("alert fingerprint failed: {}", e.getMessage());
        }
        boolean changed = fp != null && !fp.equals(last);
        if (fp != null) last = fp;
        if (!changed && !heartbeat) return;
        for (SseEmitter em : emitters) {
            try {
                if (changed) em.send(SseEmitter.event().name("alerts").data(fp));
                else em.send(SseEmitter.event().comment("keep-alive"));
            } catch (IOException | RuntimeException e) {
                emitters.remove(em);
                try {
                    em.complete();
                } catch (RuntimeException ignored) {
                    // already closed
                }
            }
        }
    }
}
