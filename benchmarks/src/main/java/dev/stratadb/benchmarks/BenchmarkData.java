package dev.stratadb.benchmarks;

import dev.stratadb.storage.InMemoryKeyValueStore;
import dev.stratadb.storage.PersistentKeyValueStore;
import dev.stratadb.storage.StorageOptions;
import java.io.IOException;
import java.nio.file.Path;
import java.util.SplittableRandom;

final class BenchmarkData implements AutoCloseable {
    static final int KEYS = 2_048;
    static final String INITIAL = "a".repeat(128);
    static final String UPDATED = "b".repeat(128);
    private final PersistentKeyValueStore persistent;
    private final InMemoryKeyValueStore baseline;
    private final String[] keys;

    BenchmarkData(String engine, Path directory, boolean seed) throws IOException {
        persistent = engine.equals("MEMORY") ? null : PersistentKeyValueStore.open(directory,
                new StorageOptions(64 * 1024, 4, StorageOptions.Durability.valueOf(engine)));
        baseline = persistent == null ? new InMemoryKeyValueStore() : null;
        keys = new String[KEYS];
        try {
            for (int index = 0; index < keys.length; index++) {
                keys[index] = "key-" + index;
                if (seed) {
                    write(keys[index], INITIAL);
                }
            }
            if (seed && persistent != null) {
                persistent.flush();
            }
        } catch (IOException failure) {
            try {
                close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    String operation(SplittableRandom random, int readPercent) throws IOException {
        String key = keys[random.nextInt(keys.length)];
        if (random.nextInt(100) < readPercent) {
            return read(key);
        }
        write(key, UPDATED);
        return UPDATED;
    }

    private String read(String key) throws IOException {
        return (persistent == null ? baseline.get(key) : persistent.get(key)).orElseThrow();
    }

    private void write(String key, String value) throws IOException {
        if (persistent == null) {
            baseline.put(key, value);
        } else {
            persistent.put(key, value);
        }
    }

    long logicalDataBytes() {
        long bytes = 0;
        for (String key : keys) {
            bytes += key.length() + INITIAL.length();
        }
        return bytes;
    }

    PersistentKeyValueStore.Stats stats() throws IOException {
        return persistent == null ? null : persistent.stats();
    }

    @Override
    public void close() throws IOException {
        if (persistent != null) {
            persistent.close();
        }
    }
}
