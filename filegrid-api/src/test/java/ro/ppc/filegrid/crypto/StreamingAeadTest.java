package ro.ppc.filegrid.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StreamingAeadTest {

    private static final int SEG = 4096; // small segments to exercise many boundaries
    private static final SecureRandom RNG = new SecureRandom();

    private static byte[] key() {
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        return k;
    }

    private static byte[] data(int n) {
        byte[] d = new byte[n];
        new Random(n).nextBytes(d);
        return d;
    }

    private static byte[] encrypt(byte[] plain, byte[] key, String fileId) throws IOException {
        try (InputStream in = new StreamingAead.EncryptingInputStream(new ByteArrayInputStream(plain), key, fileId, SEG, RNG)) {
            return in.readAllBytes();
        }
    }

    private static byte[] decrypt(byte[] ct, byte[] key, String fileId) throws IOException {
        try (InputStream in = new StreamingAead.DecryptingInputStream(new ByteArrayInputStream(ct), key, fileId)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[777]; // odd read sizes
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 15, SEG - 1, SEG, SEG + 1, 3 * SEG, 3 * SEG + 17, 100_000})
    void roundTripAndExactCiphertextSize(int size) throws IOException {
        byte[] k = key();
        byte[] plain = data(size);
        byte[] ct = encrypt(plain, k, "file-1");
        assertThat((long) ct.length).isEqualTo(StreamingAead.ciphertextSize(size, SEG));
        assertThat(decrypt(ct, k, "file-1")).isEqualTo(plain);
    }

    @Test
    void ciphertextDoesNotContainPlaintext() throws IOException {
        byte[] plain = "CNP 1900101123456 — Ion Popescu, Str. Exemplu 1, Constanța".repeat(50).getBytes();
        byte[] ct = encrypt(plain, key(), "doc");
        assertThat(new String(ct, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Popescu");
    }

    @Test
    void singleFlippedByteIsDetected() throws IOException {
        byte[] k = key();
        byte[] ct = encrypt(data(5 * SEG), k, "f");
        ct[StreamingAead.HEADER_SIZE + 2 * (SEG + 16) + 100] ^= 0x01; // inside segment #2
        assertThatThrownBy(() -> decrypt(ct, k, "f"))
                .isInstanceOf(IntegrityException.class)
                .satisfies(e -> assertThat(((IntegrityException) e).segmentIndex()).isEqualTo(2));
    }

    @Test
    void truncationAtSegmentBoundaryIsDetected() throws IOException {
        byte[] k = key();
        byte[] ct = encrypt(data(4 * SEG), k, "f");
        byte[] truncated = Arrays.copyOf(ct, StreamingAead.HEADER_SIZE + 2 * (SEG + 16));
        assertThatThrownBy(() -> decrypt(truncated, k, "f")).isInstanceOf(IntegrityException.class);
    }

    @Test
    void ciphertextIsBoundToItsFileId() throws IOException {
        byte[] k = key();
        byte[] ct = encrypt(data(1000), k, "file-A");
        assertThatThrownBy(() -> decrypt(ct, k, "file-B")).isInstanceOf(IntegrityException.class);
    }

    @Test
    void wrongKeyFails() throws IOException {
        byte[] ct = encrypt(data(1000), key(), "f");
        assertThatThrownBy(() -> decrypt(ct, key(), "f")).isInstanceOf(IntegrityException.class);
    }

    @Test
    void sameInputEncryptsDifferentlyEachTime() throws IOException {
        byte[] k = key();
        byte[] plain = data(2000);
        assertThat(encrypt(plain, k, "f")).isNotEqualTo(encrypt(plain, k, "f"));
    }
}
