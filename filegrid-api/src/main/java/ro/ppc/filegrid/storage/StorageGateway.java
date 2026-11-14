package ro.ppc.filegrid.storage;

import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.metrics.OperationRecorder;
import ro.ppc.filegrid.metrics.OperationRecorder.Source;
import ro.ppc.filegrid.metrics.OperationRecorder.Status;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Every storage call goes through here: chaos switches, circuit breaker and
 * metrics (latency, bytes, errors per category × storage × operation).
 */
@Component
public class StorageGateway {

    private final Map<StorageType, StorageEngine> engines = new EnumMap<>(StorageType.class);
    private final Map<StorageType, CircuitBreaker> breakers = new EnumMap<>(StorageType.class);
    private final ChaosService chaos;
    private final OperationRecorder recorder;

    public StorageGateway(List<StorageEngine> adapters, ChaosService chaos, OperationRecorder recorder,
                          FileGridProperties props) {
        this.chaos = chaos;
        this.recorder = recorder;
        for (StorageEngine e : adapters) {
            engines.put(e.type(), e);
            breakers.put(e.type(), new CircuitBreaker(props.storage().circuitFailureThreshold(),
                    props.storage().circuitOpenDuration()));
        }
        for (StorageType t : StorageType.values()) {
            if (!engines.containsKey(t)) throw new IllegalStateException("No StorageEngine for " + t);
        }
    }

    public StorageEngine engine(StorageType t) {
        return engines.get(t);
    }

    public CircuitBreaker breaker(StorageType t) {
        return breakers.get(t);
    }

    /** False when the backend is chaos-disabled or its circuit is open. */
    public boolean isAvailable(StorageType t) {
        return !chaos.isDown(t) && breakers.get(t).allowRequest();
    }

    public long write(StorageType t, String key, InputStream in, long contentLength, String category,
                      Source source, BooleanSupplier sourceFailed) {
        long t0 = System.nanoTime();
        try {
            chaos.beforeOperation(t);
            long n = engines.get(t).storeStream(key, in, contentLength);
            breakers.get(t).onSuccess();
            recorder.record(category, t, "write", Status.SUCCESS, System.nanoTime() - t0, n, source);
            return n;
        } catch (RuntimeException e) {
            boolean blameSource = sourceFailed != null && sourceFailed.getAsBoolean();
            if (!blameSource) breakers.get(t).onFailure();
            // intended size keeps failed writes in the right size class for analytics
            recorder.record(category, t, "write", Status.ERROR, System.nanoTime() - t0, Math.max(0, contentLength), source);
            throw e;
        }
    }

    /**
     * Opens a metered stream. Latency is measured until the stream is closed
     * (full transfer), bytes are counted, mid-stream I/O errors count as errors.
     */
    public InputStream read(StorageType t, String key, String category, String operation, Source source) {
        long t0 = System.nanoTime();
        InputStream raw;
        try {
            chaos.beforeOperation(t);
            raw = engines.get(t).retrieveStream(key);
        } catch (StorageNotFoundException e) {
            recorder.record(category, t, operation, Status.ERROR, System.nanoTime() - t0, 0, source);
            throw e;
        } catch (RuntimeException e) {
            breakers.get(t).onFailure();
            recorder.record(category, t, operation, Status.ERROR, System.nanoTime() - t0, 0, source);
            throw e;
        }
        return new FilterInputStream(raw) {
            private long bytes;
            private boolean failed;
            private boolean closed;

            @Override
            public int read() throws IOException {
                try {
                    int b = super.read();
                    if (b >= 0) bytes++;
                    return b;
                } catch (IOException e) {
                    failed = true;
                    throw e;
                }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                try {
                    int n = super.read(b, off, len);
                    if (n > 0) bytes += n;
                    return n;
                } catch (IOException e) {
                    failed = true;
                    throw e;
                }
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    super.close();
                } finally {
                    if (failed) breakers.get(t).onFailure(); else breakers.get(t).onSuccess();
                    recorder.record(category, t, operation, failed ? Status.ERROR : Status.SUCCESS,
                            System.nanoTime() - t0, bytes, source);
                }
            }
        };
    }

    public void delete(StorageType t, String key, String category, Source source) {
        long t0 = System.nanoTime();
        try {
            chaos.beforeOperation(t);
            engines.get(t).delete(key);
            recorder.record(category, t, "delete", Status.SUCCESS, System.nanoTime() - t0, 0, source);
        } catch (RuntimeException e) {
            recorder.record(category, t, "delete", Status.ERROR, System.nanoTime() - t0, 0, source);
            throw e;
        }
    }

    /** Direct, un-metered byte flip inside the backend (chaos demo). */
    public StorageEngine.TamperResult tamper(StorageType t, String key, long offset) {
        return engines.get(t).tamper(key, offset);
    }
}
