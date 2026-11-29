package dev.stratadb.storage;

import java.util.Objects;

public record StorageOptions(long memtableBytes, int compactionThreshold, Durability durability) {
    public enum Durability { SYNC, ASYNC }

    public static final StorageOptions DEFAULT = new StorageOptions(4L * 1024 * 1024, 4, Durability.SYNC);

    public StorageOptions {
        if (memtableBytes < 1 || memtableBytes > 1024L * 1024 * 1024) {
            throw new IllegalArgumentException("MemTable budget must be between 1 byte and 1 GiB");
        }
        if (compactionThreshold < 2 || compactionThreshold > 64) {
            throw new IllegalArgumentException("Compaction threshold must be between 2 and 64");
        }
        Objects.requireNonNull(durability, "durability");
    }
}
