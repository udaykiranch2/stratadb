package dev.stratadb.storage;

final class BloomFilter {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int HASHES = 7;
    private final byte[] bits;

    BloomFilter(long expectedKeys) {
        this(new byte[(int) Math.clamp((expectedKeys * 10 + 7) / 8, 8, MAX_BYTES)]);
    }

    BloomFilter(byte[] bits) {
        this.bits = bits;
    }

    byte[] bytes() {
        return bits;
    }

    void add(byte[] key) {
        probe(key, true);
    }

    boolean mightContain(byte[] key) {
        return probe(key, false);
    }

    private boolean probe(byte[] key, boolean add) {
        long hash = 0xcbf29ce484222325L;
        for (byte octet : key) {
            hash = (hash ^ Byte.toUnsignedInt(octet)) * 0x100000001b3L;
        }
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        int first = (int) hash;
        int step = (int) (hash >>> 32) | 1;
        for (int index = 0; index < HASHES; index++) {
            int bit = Integer.remainderUnsigned(first + index * step, bits.length * 8);
            int mask = 1 << (bit & 7);
            if (add) {
                bits[bit >>> 3] |= (byte) mask;
            } else if ((bits[bit >>> 3] & mask) == 0) {
                return false;
            }
        }
        return true;
    }
}
