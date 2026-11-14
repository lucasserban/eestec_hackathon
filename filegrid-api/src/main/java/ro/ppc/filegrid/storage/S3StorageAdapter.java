package ro.ppc.filegrid.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * S3 (MinIO) adapter. Small objects use a single PUT; anything larger than one
 * part is streamed with a multipart upload, holding exactly one part buffer
 * (8 MB) in memory regardless of object size.
 */
@Component
public class S3StorageAdapter implements StorageEngine {

    private static final Logger log = LoggerFactory.getLogger(S3StorageAdapter.class);

    private final S3Client s3;
    private final String bucket;
    private final int partSize;
    private volatile boolean bucketReady;

    @Autowired
    public S3StorageAdapter(FileGridProperties props) {
        FileGridProperties.S3 cfg = props.storage().s3();
        this.bucket = cfg.bucket();
        this.partSize = Math.max(cfg.partSize(), 5 * 1024 * 1024);
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create(cfg.endpoint()))
                .region(Region.of(cfg.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(nonEmpty(cfg.accessKey()), nonEmpty(cfg.secretKey()))))
                .forcePathStyle(true)
                .httpClientBuilder(ApacheHttpClient.builder()
                        .connectionTimeout(cfg.connectTimeout())
                        .socketTimeout(cfg.socketTimeout())
                        .maxConnections(128))
                // FileGrid's router owns retries + failover; the SDK must fail fast.
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .retryStrategy(AwsRetryStrategy.doNotRetry())
                        .build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build();
    }

    /** Package-private for tests. */
    S3StorageAdapter(S3Client client, String bucket, int partSize) {
        this.s3 = client;
        this.bucket = bucket;
        this.partSize = partSize;
    }

    private static String nonEmpty(String s) {
        return s == null || s.isEmpty() ? "unset" : s;
    }

    @Override
    public StorageType type() { return StorageType.S3; }

    private void ensureBucket() {
        if (bucketReady) return;
        synchronized (this) {
            if (bucketReady) return;
            try {
                s3.headBucket(b -> b.bucket(bucket));
            } catch (NoSuchBucketException e) {
                try {
                    s3.createBucket(b -> b.bucket(bucket));
                    log.info("Created S3 bucket '{}'", bucket);
                } catch (BucketAlreadyOwnedByYouException ignored) {
                    // created concurrently by another replica
                }
            } catch (S3Exception e) {
                if (e.statusCode() != 404) throw e;
                s3.createBucket(b -> b.bucket(bucket));
            }
            bucketReady = true;
        }
    }

    @Override
    public long storeStream(String key, InputStream in, long contentLength) {
        try {
            ensureBucket();
            int firstSize = contentLength >= 0 && contentLength < partSize ? (int) contentLength : partSize;
            byte[] buf = new byte[Math.max(firstSize, 1)];
            int n = TamperSupport.readFully(in, buf, firstSize);
            if (n < partSize && (contentLength < 0 || contentLength < partSize)) {
                if (contentLength >= 0 && n != contentLength) {
                    throw new StorageException(type(), "source ended after " + n + " of " + contentLength + " bytes");
                }
                s3.putObject(b -> b.bucket(bucket).key(key).contentLength((long) n),
                        RequestBody.fromInputStream(new ByteArrayInputStream(buf, 0, n), n));
                return n;
            }
            return multipart(key, in, buf, n, contentLength);
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            bucketReady = bucketReady && !(e instanceof NoSuchBucketException);
            throw TamperSupport.wrap(type(), "put " + key, e);
        }
    }

    private long multipart(String key, InputStream in, byte[] buf, int firstLen, long contentLength) throws IOException {
        String uploadId = s3.createMultipartUpload(b -> b.bucket(bucket).key(key)).uploadId();
        List<CompletedPart> parts = new ArrayList<>();
        long total = 0;
        int partNo = 1;
        int n = firstLen;
        try {
            while (n > 0) {
                final int len = n;
                final int pn = partNo;
                UploadPartResponse r = s3.uploadPart(b -> b.bucket(bucket).key(key).uploadId(uploadId)
                                .partNumber(pn).contentLength((long) len),
                        RequestBody.fromInputStream(new ByteArrayInputStream(buf, 0, len), len));
                parts.add(CompletedPart.builder().partNumber(pn).eTag(r.eTag()).build());
                total += len;
                partNo++;
                n = TamperSupport.readFully(in, buf, buf.length);
            }
            if (contentLength >= 0 && total != contentLength) {
                throw new StorageException(type(), "source ended after " + total + " of " + contentLength + " bytes");
            }
            s3.completeMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(uploadId)
                    .multipartUpload(m -> m.parts(parts)));
            return total;
        } catch (RuntimeException | IOException e) {
            try {
                s3.abortMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(uploadId));
            } catch (Exception abortError) {
                log.debug("abort multipart failed: {}", abortError.getMessage());
            }
            throw e;
        }
    }

    @Override
    public InputStream retrieveStream(String key) {
        try {
            ensureBucket();
            ResponseInputStream<GetObjectResponse> body = s3.getObject(b -> b.bucket(bucket).key(key));
            return new FilterInputStream(body) {
                private boolean eof;

                @Override
                public int read() throws IOException {
                    int b = super.read();
                    if (b < 0) eof = true;
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int r = super.read(b, off, len);
                    if (r < 0) eof = true;
                    return r;
                }

                @Override
                public void close() throws IOException {
                    if (!eof) body.abort(); // do not drain the remaining body on early close
                    super.close();
                }
            };
        } catch (NoSuchKeyException e) {
            throw new StorageNotFoundException(type(), key);
        } catch (Exception e) {
            throw TamperSupport.wrap(type(), "get " + key, e);
        }
    }

    @Override
    public void delete(String key) {
        try {
            s3.deleteObject(b -> b.bucket(bucket).key(key));
        } catch (Exception e) {
            throw TamperSupport.wrap(type(), "delete " + key, e);
        }
    }

    @Override
    public HealthStatus healthCheck() {
        long t0 = System.nanoTime();
        try {
            bucketReady = false;
            ensureBucket();
            return new HealthStatus(true, (System.nanoTime() - t0) / 1e6, "bucket " + bucket + " reachable");
        } catch (Exception e) {
            return new HealthStatus(false, (System.nanoTime() - t0) / 1e6, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public TamperResult tamper(String key, long offset) {
        return TamperSupport.viaTempFile(this, key, offset);
    }

    @PreDestroy
    public void close() {
        s3.close();
    }
}
