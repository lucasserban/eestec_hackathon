package ro.ppc.filegrid.storage;

import java.time.Duration;

/**
 * Minimal per-backend circuit breaker. After N consecutive failures the
 * backend is skipped for a cool-down period so writes go straight to the
 * fallback instead of each paying a connect timeout (crucial during a storm).
 */
public class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int threshold;
    private final long openNanos;
    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openedAt;

    public CircuitBreaker(int threshold, Duration openDuration) {
        this.threshold = Math.max(1, threshold);
        this.openNanos = openDuration.toNanos();
    }

    public synchronized boolean allowRequest() {
        if (state == State.OPEN) {
            if (System.nanoTime() - openedAt >= openNanos) {
                state = State.HALF_OPEN;
                return true;
            }
            return false;
        }
        return true;
    }

    public synchronized void onSuccess() {
        consecutiveFailures = 0;
        state = State.CLOSED;
    }

    public synchronized void onFailure() {
        consecutiveFailures++;
        if (state == State.HALF_OPEN || consecutiveFailures >= threshold) {
            state = State.OPEN;
            openedAt = System.nanoTime();
        }
    }

    public synchronized void forceOpen() {
        state = State.OPEN;
        openedAt = System.nanoTime();
    }

    public synchronized State state() {
        if (state == State.OPEN && System.nanoTime() - openedAt >= openNanos) return State.HALF_OPEN;
        return state;
    }
}
