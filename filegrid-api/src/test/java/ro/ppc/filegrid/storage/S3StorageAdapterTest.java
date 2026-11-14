package ro.ppc.filegrid.storage;

import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.benchmark.SyntheticInputStream;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the adapter's single-PUT vs multipart streaming logic against an in-memory S3. */
class S3StorageAdapterTest {

    static final int PART = 5 * 1024 * 1024;

    static final class FakeS3 implements S3Client {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final Map<String, TreeMap<Integer, byte[]>> uploads = new ConcurrentHashMap<>();
        final List<Long> partSizes = new ArrayList<>();
        int puts;
        int aborts;
        boolean failOnPart2;

        static byte[] read(RequestBody body) {
            try (InputStream in = body.contentStreamProvider().newStream()) {
                return in.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override public String serviceName() { return "s3"; }
        @Override public void close() { }

        @Override
        public HeadBucketResponse headBucket(HeadBucketRequest r) { return HeadBucketResponse.builder().build(); }

        @Override
        public PutObjectResponse putObject(PutObjectRequest r, RequestBody body) {
            puts++;
            byte[] data = read(body);
            assertThat((long) data.length).isEqualTo(r.contentLength());
            objects.put(r.key(), data);
            return PutObjectResponse.builder().eTag("etag").build();
        }

        @Override
        public CreateMultipartUploadResponse createMultipartUpload(CreateMultipartUploadRequest r) {
            String id = "u-" + uploads.size();
            uploads.put(id, new TreeMap<>());
            return CreateMultipartUploadResponse.builder().uploadId(id).build();
        }

        @Override
        public UploadPartResponse uploadPart(UploadPartRequest r, RequestBody body) {
            if (failOnPart2 && r.partNumber() == 2) throw new IllegalStateException("network down");
            byte[] data = read(body);
            partSizes.add((long) data.length);
            uploads.get(r.uploadId()).put(r.partNumber(), data);
            return UploadPartResponse.builder().eTag("p" + r.partNumber()).build();
        }

        @Override
        public CompleteMultipartUploadResponse completeMultipartUpload(CompleteMultipartUploadRequest r) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            uploads.remove(r.uploadId()).values().forEach(all::writeBytes);
            objects.put(r.key(), all.toByteArray());
            return CompleteMultipartUploadResponse.builder().build();
        }

        @Override
        public AbortMultipartUploadResponse abortMultipartUpload(AbortMultipartUploadRequest r) {
            aborts++;
            uploads.remove(r.uploadId());
            return AbortMultipartUploadResponse.builder().build();
        }

        @Override
        public ResponseInputStream<GetObjectResponse> getObject(GetObjectRequest r) {
            byte[] data = objects.get(r.key());
            if (data == null) throw NoSuchKeyException.builder().message("missing").build();
            return new ResponseInputStream<>(GetObjectResponse.builder().contentLength((long) data.length).build(),
                    AbortableInputStream.create(new ByteArrayInputStream(data)));
        }

        @Override
        public DeleteObjectResponse deleteObject(DeleteObjectRequest r) {
            objects.remove(r.key());
            return DeleteObjectResponse.builder().build();
        }
    }

    private static byte[] synthetic(long size) throws IOException {
        return new SyntheticInputStream(size, 42).readAllBytes();
    }

    @Test
    void smallObjectUsesSinglePut() throws IOException {
        FakeS3 s3 = new FakeS3();
        S3StorageAdapter a = new S3StorageAdapter(s3, "b", PART);
        byte[] data = synthetic(20_000);
        assertThat(a.storeStream("k", new ByteArrayInputStream(data), data.length)).isEqualTo(20_000);
        assertThat(s3.puts).isEqualTo(1);
        assertThat(s3.uploads).isEmpty();
        try (InputStream in = a.retrieveStream("k")) {
            assertThat(in.readAllBytes()).isEqualTo(data);
        }
    }

    @Test
    void unknownLengthSmallObjectStillSinglePut() throws IOException {
        FakeS3 s3 = new FakeS3();
        S3StorageAdapter a = new S3StorageAdapter(s3, "b", PART);
        byte[] data = synthetic(1234);
        a.storeStream("k", new ByteArrayInputStream(data), -1);
        assertThat(s3.puts).isEqualTo(1);
        assertThat(s3.objects.get("k")).isEqualTo(data);
    }

    @Test
    void largeObjectStreamsAsMultipartWithBoundedParts() throws IOException {
        FakeS3 s3 = new FakeS3();
        S3StorageAdapter a = new S3StorageAdapter(s3, "b", PART);
        long size = 3L * PART + 12345;
        long written = a.storeStream("big", new SyntheticInputStream(size, 42), size);
        assertThat(written).isEqualTo(size);
        assertThat(s3.puts).isZero();
        assertThat(s3.partSizes).containsExactly((long) PART, (long) PART, (long) PART, 12345L);
        assertThat(s3.objects.get("big")).isEqualTo(synthetic(size));
    }

    @Test
    void failedPartAbortsMultipart() {
        FakeS3 s3 = new FakeS3();
        s3.failOnPart2 = true;
        S3StorageAdapter a = new S3StorageAdapter(s3, "b", PART);
        long size = 2L * PART + 10;
        assertThatThrownBy(() -> a.storeStream("big", new SyntheticInputStream(size, 1), size))
                .isInstanceOf(StorageException.class);
        assertThat(s3.aborts).isEqualTo(1);
        assertThat(s3.objects).doesNotContainKey("big");
    }

    @Test
    void truncatedSourceIsRejected() {
        S3StorageAdapter a = new S3StorageAdapter(new FakeS3(), "b", PART);
        assertThatThrownBy(() -> a.storeStream("k", new ByteArrayInputStream(new byte[10]), 20))
                .isInstanceOf(StorageException.class).hasMessageContaining("source ended");
    }

    @Test
    void missingObjectMapsToNotFound() {
        S3StorageAdapter a = new S3StorageAdapter(new FakeS3(), "b", PART);
        assertThatThrownBy(() -> a.retrieveStream("nope")).isInstanceOf(StorageNotFoundException.class);
    }

    @Test
    void tamperFlipsExactlyOneByte() throws IOException {
        FakeS3 s3 = new FakeS3();
        S3StorageAdapter a = new S3StorageAdapter(s3, "b", PART);
        byte[] data = synthetic(1000);
        a.storeStream("k", new ByteArrayInputStream(data), data.length);
        StorageEngine.TamperResult r = a.tamper("k", 10);
        byte[] after = s3.objects.get("k");
        assertThat(r.offset()).isEqualTo(10);
        assertThat(after[10]).isEqualTo((byte) (data[10] ^ 0xFF));
        after[10] = data[10];
        assertThat(after).isEqualTo(data);
    }
}
