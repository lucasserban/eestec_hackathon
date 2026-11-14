package ro.ppc.filegrid.trace;

import org.slf4j.MDC;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Per-thread trace context (trace id + whether spans are persisted).
 * Propagated explicitly to executor threads with {@link #wrap(Supplier)}.
 */
public final class TraceContext {

    public static final String HEADER = "X-Trace-Id";
    public static final String MDC_KEY = "traceId";
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    private record State(String traceId, boolean recording) {}

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private TraceContext() {}

    public static String traceId() {
        State s = CURRENT.get();
        return s == null ? null : s.traceId();
    }

    public static boolean recording() {
        State s = CURRENT.get();
        return s != null && s.recording();
    }

    public static void set(String traceId, boolean recording) {
        CURRENT.set(new State(traceId, recording));
        MDC.put(MDC_KEY, traceId);
    }

    public static void clear() {
        CURRENT.remove();
        MDC.remove(MDC_KEY);
    }

    public static String newTraceId() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return String.format("%016x%016x", r.nextLong(), r.nextLong());
    }

    public static String sanitize(String incoming) {
        return incoming != null && VALID.matcher(incoming).matches() ? incoming : null;
    }

    /** Starts a fresh, recording trace on the current thread (background jobs). */
    public static String startBackground() {
        String id = newTraceId();
        set(id, true);
        return id;
    }

    /** Captures the caller's context and re-installs it on the executing thread. */
    public static <T> Supplier<T> wrap(Supplier<T> task) {
        State captured = CURRENT.get();
        return () -> {
            State previous = CURRENT.get();
            try {
                if (captured != null) set(captured.traceId(), captured.recording());
                return task.get();
            } finally {
                if (previous != null) set(previous.traceId(), previous.recording()); else clear();
            }
        };
    }

    public static Runnable wrap(Runnable task) {
        Supplier<Void> s = wrap(() -> { task.run(); return null; });
        return s::get;
    }
}
