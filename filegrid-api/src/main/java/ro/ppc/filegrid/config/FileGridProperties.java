package ro.ppc.filegrid.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/** Typed view of the {@code filegrid.*} configuration tree (see application.yml). */
@ConfigurationProperties(prefix = "filegrid")
public record FileGridProperties(
        String instanceId,
        Security security,
        Crypto crypto,
        Storage storage,
        Policy policy,
        Upload upload,
        Download download,
        Map<String, BulkheadSpec> bulkhead,
        Alerts alerts,
        Simulator simulator,
        Retention retention) {

    public record Security(String adminUsername, String adminPassword, String jwtSecret, String apiKey,
                           Duration tokenTtl, Duration downloadTicketTtl) {}

    public record Crypto(String masterKey, int segmentSize) {}

    public record Storage(S3 s3, Ftp ftp, Db db, Duration healthInterval,
                          int circuitFailureThreshold, Duration circuitOpenDuration) {}

    public record S3(String endpoint, String region, String accessKey, String secretKey, String bucket,
                     int partSize, Duration connectTimeout, Duration socketTimeout) {}

    public record Ftp(String host, int port, String username, String password,
                      Duration connectTimeout, Duration dataTimeout, int maxConcurrent) {}

    public record Db(String url, String username, String password, int maxPoolSize) {}

    public record Policy(String seedFile, Duration cacheTtl) {}

    public record Upload(String stagingDir, int chunkSize, Duration sessionTtl,
                         int maxConcurrentChunkWrites, Duration syncWait) {}

    public record Download(long preVerifyMaxBytes, int maxConcurrent) {}

    public record BulkheadSpec(int threads, int queue) {}

    /**
     * @param webhookUrl    optional Slack/Teams-compatible webhook
     * @param notifierUrl   optional internal notifier service (e.g. the Discord notifier container)
     * @param notifierToken shared secret sent to the notifier in {@code X-FileGrid-Notifier-Token}
     */
    public record Alerts(String webhookUrl, String notifierUrl, String notifierToken, Duration faultP95Threshold,
                         int duplicateSpikePerMinute, Duration evaluationInterval) {}

    public record Simulator(String url) {}

    public record Retention(Duration traces, Duration operations) {}
}
