package ro.ppc.filegrid.crypto;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Segmented AES-256-GCM streaming encryption ("FGE1" format).
 *
 * <p>A single GCM operation over a 1 GB file cannot be decrypted in constant
 * memory (the JDK buffers all plaintext until the tag is verified). FileGrid
 * therefore splits the plaintext into fixed-size segments, each sealed with its
 * own GCM tag, in the style of Tink's streaming AEAD:
 *
 * <pre>
 * header  = "FGE1" | version(1) | segmentSize(4) | noncePrefix(7)          (16 bytes)
 * segment = AES-GCM(key, nonce = noncePrefix | counter(4) | lastFlag(1),
 *                   aad = header | fileId, plaintext_i)                   (len + 16)
 * </pre>
 *
 * The counter prevents reordering, the last-segment flag prevents truncation
 * and the AAD binds the ciphertext to its header and to its file id (blobs
 * cannot be swapped between files). Memory use is one segment, whatever the
 * file size.
 */
public final class StreamingAead {

    public static final String ALGORITHM = "AES-256-GCM-STREAM-64K";
    static final byte[] MAGIC = "FGE1".getBytes(StandardCharsets.US_ASCII);
    static final byte VERSION = 1;
    public static final int HEADER_SIZE = 16;
    public static final int TAG_SIZE = 16;
    static final int NONCE_PREFIX_SIZE = 7;

    private StreamingAead() {}

    /** Exact ciphertext size for a plaintext of {@code plainSize} bytes. */
    public static long ciphertextSize(long plainSize, int segmentSize) {
        long segments = plainSize == 0 ? 1 : (plainSize + segmentSize - 1) / segmentSize;
        return HEADER_SIZE + plainSize + segments * TAG_SIZE;
    }

    static byte[] nonce(byte[] prefix, long counter, boolean last) {
        if (counter > 0xFFFF_FFFFL) throw new IllegalStateException("Too many segments");
        ByteBuffer b = ByteBuffer.allocate(12);
        b.put(prefix).putInt((int) counter).put((byte) (last ? 1 : 0));
        return b.array();
    }

    static byte[] aad(byte[] header, String fileId) {
        byte[] id = fileId.getBytes(StandardCharsets.UTF_8);
        byte[] aad = Arrays.copyOf(header, header.length + id.length);
        System.arraycopy(id, 0, aad, header.length, id.length);
        return aad;
    }

    static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    // ------------------------------------------------------------------------------------------
    // Encryption: pull-based stream that turns plaintext into FGE1 ciphertext on the fly.
    // ------------------------------------------------------------------------------------------
    public static final class EncryptingInputStream extends InputStream {
        private final InputStream plain;
        private final SecretKeySpec key;
        private final int segmentSize;
        private final byte[] noncePrefix = new byte[NONCE_PREFIX_SIZE];
        private final byte[] aad;
        private final Cipher cipher;
        private final byte[] current;
        private final byte[] next;
        private int currentLen;
        private int nextLen = -1;
        private long counter;
        private byte[] out;
        private int outPos;
        private boolean finished;
        private long cryptoNanos;
        private long segments;

        public EncryptingInputStream(InputStream plain, byte[] dek, String fileId, int segmentSize, SecureRandom random) {
            this.plain = plain;
            this.key = new SecretKeySpec(dek, "AES");
            this.segmentSize = segmentSize;
            random.nextBytes(noncePrefix);
            byte[] header = ByteBuffer.allocate(HEADER_SIZE).put(MAGIC).put(VERSION).putInt(segmentSize).put(noncePrefix).array();
            this.aad = aad(header, fileId);
            this.out = header;
            this.current = new byte[segmentSize];
            this.next = new byte[segmentSize];
            try {
                this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        /** CPU time spent inside AES-GCM so far (for the ENCRYPTING trace step). */
        public long cryptoNanos() { return cryptoNanos; }
        public long segments() { return segments; }

        private boolean fill() throws IOException {
            if (finished) return false;
            if (nextLen < 0) { // first segment
                currentLen = readFully(plain, current, 0, segmentSize);
            } else {
                System.arraycopy(next, 0, current, 0, nextLen);
                currentLen = nextLen;
            }
            // Look ahead one segment to know whether the current one is the last.
            nextLen = currentLen < segmentSize ? 0 : readFully(plain, next, 0, segmentSize);
            boolean last = nextLen == 0;
            long t0 = System.nanoTime();
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_SIZE * 8, nonce(noncePrefix, counter, last)));
                cipher.updateAAD(aad);
                out = cipher.doFinal(current, 0, currentLen);
            } catch (GeneralSecurityException e) {
                throw new IOException("Encryption failed", e);
            }
            cryptoNanos += System.nanoTime() - t0;
            outPos = 0;
            counter++;
            segments++;
            if (last) finished = true;
            return true;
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
            while (out == null || outPos >= out.length) {
                if (!fill()) return -1;
            }
            int n = Math.min(len, out.length - outPos);
            System.arraycopy(out, outPos, b, off, n);
            outPos += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            plain.close();
        }
    }

    // ------------------------------------------------------------------------------------------
    // Decryption: verifies each segment's tag before releasing a single plaintext byte of it.
    // ------------------------------------------------------------------------------------------
    public static final class DecryptingInputStream extends InputStream {
        private final PushbackInputStream in;
        private final SecretKeySpec key;
        private final String fileId;
        private Cipher cipher;
        private byte[] noncePrefix;
        private byte[] aad;
        private int segmentSize;
        private byte[] segBuf;
        private byte[] out;
        private int outPos;
        private long counter;
        private boolean headerRead;
        private boolean finished;
        private long cryptoNanos;

        public DecryptingInputStream(InputStream ciphertext, byte[] dek, String fileId) {
            this.in = new PushbackInputStream(ciphertext, 1);
            this.key = new SecretKeySpec(dek, "AES");
            this.fileId = fileId;
        }

        public long cryptoNanos() { return cryptoNanos; }

        private void readHeader() throws IOException {
            byte[] header = new byte[HEADER_SIZE];
            if (readFully(in, header, 0, HEADER_SIZE) != HEADER_SIZE) {
                throw new IntegrityException("Ciphertext shorter than FGE1 header", -1, new EOFException());
            }
            ByteBuffer b = ByteBuffer.wrap(header);
            byte[] magic = new byte[4];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC) || b.get() != VERSION) {
                throw new IntegrityException("Not an FGE1 ciphertext (bad magic/version)", -1, null);
            }
            segmentSize = b.getInt();
            if (segmentSize < 1024 || segmentSize > (16 << 20)) {
                throw new IntegrityException("Invalid segment size " + segmentSize, -1, null);
            }
            noncePrefix = new byte[NONCE_PREFIX_SIZE];
            b.get(noncePrefix);
            aad = aad(header, fileId);
            segBuf = new byte[segmentSize + TAG_SIZE];
            try {
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            headerRead = true;
        }

        private boolean fill() throws IOException {
            if (finished) return false;
            if (!headerRead) readHeader();
            int n = readFully(in, segBuf, 0, segBuf.length);
            boolean last;
            if (n < segBuf.length) {
                last = true;
            } else {
                int peek = in.read();
                last = peek < 0;
                if (!last) in.unread(peek);
            }
            if (n < TAG_SIZE) {
                throw new IntegrityException("Truncated ciphertext at segment " + counter, counter, new EOFException());
            }
            long t0 = System.nanoTime();
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_SIZE * 8, nonce(noncePrefix, counter, last)));
                cipher.updateAAD(aad);
                out = cipher.doFinal(segBuf, 0, n);
            } catch (AEADBadTagException e) {
                throw new IntegrityException("AES-GCM authentication failed at segment " + counter
                        + " (ciphertext bytes " + (HEADER_SIZE + counter * (long) (segmentSize + TAG_SIZE)) + ".."
                        + (HEADER_SIZE + counter * (long) (segmentSize + TAG_SIZE) + n - 1) + ")", counter, e);
            } catch (GeneralSecurityException e) {
                throw new IOException("Decryption failed", e);
            }
            cryptoNanos += System.nanoTime() - t0;
            outPos = 0;
            counter++;
            if (last) finished = true;
            return true;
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
            while (out == null || outPos >= out.length) {
                if (!fill()) return -1;
            }
            int n = Math.min(len, out.length - outPos);
            System.arraycopy(out, outPos, b, off, n);
            outPos += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
