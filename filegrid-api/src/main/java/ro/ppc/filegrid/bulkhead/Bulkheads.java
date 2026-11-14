package ro.ppc.filegrid.bulkhead;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.trace.TraceContext;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Bulkhead isolation: one bounded thread pool + queue per data category
 * ({@code meter-executor}, {@code fault-executor}, {@code docs-executor},
 * {@code drone-executor}). A 10x storm in one category can only fill its own
 * queue — it never steals threads from the others. When a queue is full the
 * category sheds load with HTTP 429 + Retry-After (meters retry idempotently).
 */
@Component
public class Bulkheads {

    private final Map<FileCategory, ThreadPoolExecutor> pools = new EnumMap<>(FileCategory.class);
    private final Map<FileCategory, Counter> rejected = new EnumMap<>(FileCategory.class);

    public Bulkheads(FileGridProperties props, MeterRegistry registry) {
        for (FileCategory c : FileCategory.values()) {
            FileGridProperties.BulkheadSpec spec = props.bulkhead() == null ? null : props.bulkhead().get(c.bulkheadName());
            int threads = spec == null ? 4 : Math.max(1, spec.threads());
            int queue = spec == null ? 100 : Math.max(1, spec.queue());
            ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(queue), named(c.bulkheadName() + "-executor"), new ThreadPoolExecutor.AbortPolicy());
            pools.put(c, pool);
            Gauge.builder("filegrid.bulkhead.active", pool, ThreadPoolExecutor::getActiveCount)
                    .tag("category", c.name()).description("Tasks running in the category executor").register(registry);
            Gauge.builder("filegrid.bulkhead.queue.depth", pool, p -> p.getQueue().size())
                    .tag("category", c.name()).description("Tasks waiting in the category executor").register(registry);
            Gauge.builder("filegrid.bulkhead.capacity", pool, p -> p.getMaximumPoolSize() + p.getQueue().remainingCapacity() + p.getQueue().size())
                    .tag("category", c.name()).register(registry);
            rejected.put(c, Counter.builder("filegrid.bulkhead.rejected").tag("category", c.name())
                    .description("Requests shed because the category bulkhead was full").register(registry));
        }
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Runs the task on the category's dedicated executor, propagating the trace context. */
    public <T> CompletableFuture<T> submit(FileCategory category, Supplier<T> task) {
        long enqueued = System.nanoTime();
        Supplier<T> wrapped = TraceContext.wrap(() -> {
            QueueWait.set((System.nanoTime() - enqueued) / 1e6);
            try {
                return task.get();
            } finally {
                QueueWait.clear();
            }
        });
        try {
            return CompletableFuture.supplyAsync(wrapped, pools.get(category));
        } catch (RejectedExecutionException e) {
            rejected.get(category).increment();
            return CompletableFuture.failedFuture(new BulkheadFullException(category));
        }
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        pools.forEach((c, p) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("executor", c.bulkheadName() + "-executor");
            m.put("threads", p.getMaximumPoolSize());
            m.put("active", p.getActiveCount());
            m.put("queued", p.getQueue().size());
            m.put("queueCapacity", p.getQueue().size() + p.getQueue().remainingCapacity());
            m.put("completed", p.getCompletedTaskCount());
            m.put("rejected", (long) rejected.get(c).count());
            out.put(c.name(), m);
        });
        return out;
    }

    @PreDestroy
    public void shutdown() {
        pools.values().forEach(p -> {
            p.shutdown();
            try {
                p.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Time the current task waited in its bulkhead queue (for the QUEUED trace step). */
    public static final class QueueWait {
        private static final ThreadLocal<Double> WAIT = new ThreadLocal<>();

        private QueueWait() {}

        static void set(double ms) { WAIT.set(ms); }

        static void clear() { WAIT.remove(); }

        public static Double get() { return WAIT.get(); }
    }
}
