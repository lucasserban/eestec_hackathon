package ro.ppc.filegrid.maintenance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.ClusterLock;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.upload.UploadService;

/** Hourly housekeeping on one elected replica: trace/metric retention, stale uploads. */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final JdbcTemplate jdbc;
    private final ClusterLock lock;
    private final UploadService uploads;
    private final FileGridProperties props;

    public RetentionJob(JdbcTemplate jdbc, ClusterLock lock, UploadService uploads, FileGridProperties props) {
        this.jdbc = jdbc;
        this.lock = lock;
        this.uploads = uploads;
        this.props = props;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    public void run() {
        lock.runIfLeader(ClusterLock.RETENTION, () -> {
            int spans = jdbc.update("DELETE FROM trace_spans WHERE started_at < now() - make_interval(secs => ?)",
                    props.retention().traces().toSeconds());
            int ops = jdbc.update("DELETE FROM operation_log WHERE ts < now() - make_interval(secs => ?)",
                    props.retention().operations().toSeconds());
            int expired = uploads.expireStale(props.upload().sessionTtl().toSeconds());
            log.info("Retention: removed {} trace spans, {} operation rows, expired {} upload sessions", spans, ops, expired);
        });
    }
}
