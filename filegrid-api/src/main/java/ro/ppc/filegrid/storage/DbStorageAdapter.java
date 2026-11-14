package ro.ppc.filegrid.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.postgresql.PGConnection;
import org.postgresql.largeobject.LargeObject;
import org.postgresql.largeobject.LargeObjectManager;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Database storage backend: PostgreSQL Large Objects on a dedicated instance
 * (blobstore-db). Large Objects are written and read in 256 KB slices through
 * the server-side lo_* API, so a 1 GB object never touches the JVM heap as a
 * whole (unlike a plain BYTEA column).
 */
@Component
public class DbStorageAdapter implements StorageEngine {

    private static final int SLICE = 256 * 1024;

    private final HikariDataSource ds;
    private volatile boolean schemaReady;

    public DbStorageAdapter(FileGridProperties props) {
        FileGridProperties.Db cfg = props.storage().db();
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("blobstore");
        hc.setJdbcUrl(cfg.url());
        hc.setUsername(cfg.username());
        hc.setPassword(cfg.password());
        hc.setMaximumPoolSize(Math.max(2, cfg.maxPoolSize()));
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(3000);
        hc.setValidationTimeout(2000);
        // Do not fail application startup if the storage DB is down: FileGrid
        // must keep serving the other backends.
        hc.setInitializationFailTimeout(-1);
        hc.addDataSourceProperty("connectTimeout", "3");
        hc.addDataSourceProperty("socketTimeout", "60");
        hc.addDataSourceProperty("tcpKeepAlive", "true");
        this.ds = new HikariDataSource(hc);
    }

    @Override
    public StorageType type() { return StorageType.DB; }

    private void ensureSchema(Connection c) throws SQLException {
        if (schemaReady) return;
        try (Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS blob_objects (
                        object_key  TEXT PRIMARY KEY,
                        lo_oid      OID NOT NULL,
                        size_bytes  BIGINT NOT NULL,
                        created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
                    )""");
        }
        schemaReady = true;
    }

    private static LargeObjectManager lom(Connection c) throws SQLException {
        return c.unwrap(PGConnection.class).getLargeObjectAPI();
    }

    @Override
    public long storeStream(String key, InputStream in, long contentLength) {
        try (Connection c = ds.getConnection()) {
            ensureSchema(c);
            c.setAutoCommit(false);
            try {
                LargeObjectManager lom = lom(c);
                long oid = lom.createLO(LargeObjectManager.READWRITE);
                long total = 0;
                try (LargeObject lo = lom.open(oid, LargeObjectManager.WRITE)) {
                    byte[] buf = new byte[SLICE];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        lo.write(buf, 0, n);
                        total += n;
                    }
                }
                if (contentLength >= 0 && total != contentLength) {
                    throw new IOException("source ended after " + total + " of " + contentLength + " bytes");
                }
                Long previous = null;
                try (PreparedStatement ps = c.prepareStatement("SELECT lo_oid FROM blob_objects WHERE object_key = ? FOR UPDATE")) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) previous = rs.getLong(1);
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO blob_objects (object_key, lo_oid, size_bytes) VALUES (?, ?, ?)
                        ON CONFLICT (object_key) DO UPDATE SET lo_oid = EXCLUDED.lo_oid,
                            size_bytes = EXCLUDED.size_bytes, created_at = now()""")) {
                    ps.setString(1, key);
                    ps.setLong(2, oid);
                    ps.setLong(3, total);
                    ps.executeUpdate();
                }
                if (previous != null) lom.delete(previous);
                c.commit();
                return total;
            } catch (Exception e) {
                safeRollback(c);
                throw e;
            }
        } catch (Exception e) {
            if (e instanceof SQLException) schemaReady = false;
            throw TamperSupport.wrap(type(), "store " + key, e);
        }
    }

    @Override
    public InputStream retrieveStream(String key) {
        Connection c = null;
        try {
            c = ds.getConnection();
            ensureSchema(c);
            c.setAutoCommit(false);
            long oid;
            try (PreparedStatement ps = c.prepareStatement("SELECT lo_oid FROM blob_objects WHERE object_key = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        safeRollback(c);
                        c.close();
                        throw new StorageNotFoundException(type(), key);
                    }
                    oid = rs.getLong(1);
                }
            }
            LargeObject lo = lom(c).open(oid, LargeObjectManager.READ);
            return new LargeObjectInputStream(c, lo);
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            if (c != null) {
                safeRollback(c);
                try { c.close(); } catch (SQLException ignored) { }
            }
            throw TamperSupport.wrap(type(), "retrieve " + key, e);
        }
    }

    /** Holds the connection + transaction open for the lifetime of the stream. */
    private static final class LargeObjectInputStream extends InputStream {
        private final Connection conn;
        private final LargeObject lo;
        private boolean closed;

        LargeObjectInputStream(Connection conn, LargeObject lo) {
            this.conn = conn;
            this.lo = lo;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            try {
                int n = lo.read(b, off, Math.min(len, SLICE));
                return n <= 0 ? -1 : n;
            } catch (SQLException e) {
                throw new IOException("large object read failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                lo.close();
                conn.commit();
            } catch (SQLException e) {
                safeRollback(conn);
            } finally {
                try { conn.close(); } catch (SQLException ignored) { }
            }
        }
    }

    @Override
    public void delete(String key) {
        try (Connection c = ds.getConnection()) {
            ensureSchema(c);
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM blob_objects WHERE object_key = ? RETURNING lo_oid")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) lom(c).delete(rs.getLong(1));
                }
                c.commit();
            } catch (Exception e) {
                safeRollback(c);
                throw e;
            }
        } catch (Exception e) {
            throw TamperSupport.wrap(type(), "delete " + key, e);
        }
    }

    @Override
    public HealthStatus healthCheck() {
        long t0 = System.nanoTime();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("SELECT 1");
            ensureSchema(c);
            return new HealthStatus(true, (System.nanoTime() - t0) / 1e6, "blobstore-db reachable");
        } catch (Exception e) {
            schemaReady = false;
            return new HealthStatus(false, (System.nanoTime() - t0) / 1e6, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** Native in-place tamper: lo_lseek + overwrite one byte, no copy needed. */
    @Override
    public TamperResult tamper(String key, long requestedOffset) {
        try (Connection c = ds.getConnection()) {
            ensureSchema(c);
            c.setAutoCommit(false);
            try {
                long oid;
                try (PreparedStatement ps = c.prepareStatement("SELECT lo_oid FROM blob_objects WHERE object_key = ?")) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new StorageNotFoundException(type(), key);
                        oid = rs.getLong(1);
                    }
                }
                try (LargeObject lo = lom(c).open(oid, LargeObjectManager.READWRITE)) {
                    long size = lo.size64();
                    if (size == 0) throw new StorageException(type(), "cannot tamper an empty object");
                    long offset = requestedOffset >= 0 && requestedOffset < size ? requestedOffset : size / 2;
                    lo.seek64(offset, LargeObject.SEEK_SET);
                    int original = lo.read(1)[0] & 0xFF;
                    int flipped = original ^ 0xFF;
                    lo.seek64(offset, LargeObject.SEEK_SET);
                    lo.write(new byte[]{(byte) flipped});
                    c.commit();
                    return new TamperResult(type(), key, offset, original, flipped, size);
                }
            } catch (Exception e) {
                safeRollback(c);
                throw e;
            }
        } catch (Exception e) {
            throw TamperSupport.wrap(type(), "tamper " + key, e);
        }
    }

    private static void safeRollback(Connection c) {
        try {
            if (!c.isClosed() && !c.getAutoCommit()) c.rollback();
        } catch (SQLException ignored) {
            // connection already broken
        }
    }

    @PreDestroy
    public void close() {
        ds.close();
    }
}
