package ro.ppc.filegrid.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * Runs a task on exactly one API replica at a time using a PostgreSQL
 * session-level advisory lock (no extra coordination service needed).
 */
@Component
public class ClusterLock {

    private static final Logger log = LoggerFactory.getLogger(ClusterLock.class);

    public static final long ALERT_EVALUATOR = 7_243_001L;
    public static final long RETENTION = 7_243_002L;
    public static final long FAILBACK = 7_243_003L;
    public static final long GRID_EVALUATOR = 7_243_004L;

    private final JdbcTemplate jdbc;

    public ClusterLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if this replica held the lock and ran the task */
    public boolean runIfLeader(long lockId, Runnable task) {
        try {
            Boolean ran = jdbc.execute((ConnectionCallback<Boolean>) c -> {
                boolean locked;
                try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                    ps.setLong(1, lockId);
                    try (ResultSet rs = ps.executeQuery()) {
                        locked = rs.next() && rs.getBoolean(1);
                    }
                }
                if (!locked) return false;
                try {
                    task.run();
                    return true;
                } finally {
                    try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                        ps.setLong(1, lockId);
                        ps.execute();
                    }
                }
            });
            return Boolean.TRUE.equals(ran);
        } catch (Exception e) {
            log.warn("Leader task {} failed: {}", lockId, e.getMessage());
            return false;
        }
    }
}
