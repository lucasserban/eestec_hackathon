package ro.ppc.filegrid.benchmark;

import java.io.InputStream;

/**
 * Deterministic pseudo-random bytes generated on the fly (xorshift64*):
 * incompressible benchmark payloads of any size with O(1) memory.
 */
public class SyntheticInputStream extends InputStream {

    private final long size;
    private long position;
    private long state;

    public SyntheticInputStream(long size, long seed) {
        this.size = size;
        this.state = seed == 0 ? 0x9E3779B97F4A7C15L : seed;
    }

    private long next() {
        state ^= state >>> 12;
        state ^= state << 25;
        state ^= state >>> 27;
        return state * 0x2545F4914F6CDD1DL;
    }

    @Override
    public int read() {
        if (position >= size) return -1;
        position++;
        return (int) (next() & 0xFF);
    }

    @Override
    public int read(byte[] b, int off, int len) {
        if (position >= size) return -1;
        int n = (int) Math.min(len, size - position);
        int i = 0;
        while (i + 8 <= n) {
            long v = next();
            for (int k = 0; k < 8; k++) {
                b[off + i + k] = (byte) v;
                v >>>= 8;
            }
            i += 8;
        }
        while (i < n) {
            b[off + i++] = (byte) next();
        }
        position += n;
        return n;
    }

    @Override
    public int available() {
        return (int) Math.min(Integer.MAX_VALUE, size - position);
    }
}
