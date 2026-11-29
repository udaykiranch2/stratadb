package dev.stratadb.benchmarks;

import dev.stratadb.storage.PersistentKeyValueStore.Stats;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.SplittableRandom;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;

public final class BenchmarkMain {
    private BenchmarkMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3 || args.length > 4) {
            throw new IllegalArgumentException(
                    "Usage: BenchmarkMain <MEMORY|SYNC|ASYNC> <ops> <output-directory> [recording.jfr]");
        }
        if (args.length == 4) {
            try (var recording = new Recording(Configuration.getConfiguration("profile"))) {
                recording.setDestination(Path.of(args[3]));
                recording.start();
                run(args);
                recording.stop();
            }
        } else {
            run(args);
        }
    }

    private static void run(String[] args) throws Exception {
        String engine = args[0].toUpperCase(Locale.ROOT);
        int operations = Integer.parseInt(args[1]);
        if (operations < 100 || operations > 10_000_000) {
            throw new IllegalArgumentException("Operation count must be between 100 and 10,000,000");
        }
        Path output = Files.createDirectories(Path.of(args[2]));
        System.err.printf("java=%s os=%s arch=%s logical_cpus=%d max_heap_bytes=%d keys=%d value_bytes=%d%n",
                System.getProperty("java.runtime.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(),
                BenchmarkData.KEYS, BenchmarkData.INITIAL.length());
        System.out.println("engine,read_percent,operations,ops_per_sec,p50_us,p95_us,p99_us,heap_before_bytes,"
                + "heap_after_bytes,live_data_bytes,logical_data_bytes,write_amplification,recovery_ms,"
                + "flushes,compactions,max_flush_us,max_compaction_publish_us");
        for (int readPercent : new int[] {95, 50, 5}) {
            measure(engine, operations, Files.createTempDirectory(output, "read-" + readPercent + "-"), readPercent);
        }
    }

    private static void measure(String engine, int operations, Path path, int readPercent) throws Exception {
        boolean inMemory = engine.equals("MEMORY");
        var dataDirectory = path.resolve("db");
        if (!inMemory) {
            try (var seeded = new BenchmarkData(engine, dataDirectory, true)) {
                // Reopen a seeded store so measurement counters exclude initial writes.
            }
        }
        long[] samples = new long[operations];
        var random = new SplittableRandom(42 + readPercent);
        long elapsed;
        long before;
        long after;
        long logicalBytes;
        Stats stats;
        try (var data = new BenchmarkData(engine, dataDirectory, inMemory)) {
            for (int warmup = 0; warmup < 1_000; warmup++) {
                data.operation(random, 100);
            }
            before = heapBytes();
            long start = System.nanoTime();
            for (int index = 0; index < operations; index++) {
                long opStart = System.nanoTime();
                data.operation(random, readPercent);
                samples[index] = System.nanoTime() - opStart;
            }
            elapsed = System.nanoTime() - start;
            after = heapBytes();
            stats = data.stats();
            logicalBytes = data.logicalDataBytes();
        }
        Arrays.sort(samples);
        String disk = ",,,,,,,";
        if (stats != null) {
            long recovery;
            try (var reopened = new BenchmarkData(engine, dataDirectory, false)) {
                recovery = reopened.stats().recoveryNanos();
            }
            disk = String.format(Locale.ROOT, "%d,%d,%.3f,%.3f,%d,%d,%.3f,%.3f",
                    stats.sstableBytes() + stats.walBytes(), logicalBytes,
                    (double) (stats.walBytesWritten() + stats.tableBytesWritten()) / Math.max(1, stats.logicalWriteBytes()),
                    recovery / 1_000_000.0, stats.flushes(), stats.compactions(), stats.maxFlushNanos() / 1_000.0,
                    stats.maxCompactionPauseNanos() / 1_000.0);
        }
        System.out.printf(Locale.ROOT, "%s,%d,%d,%.2f,%.3f,%.3f,%.3f,%d,%d,%s%n", engine, readPercent,
                operations, operations * 1_000_000_000.0 / elapsed, percentile(samples, 0.50),
                percentile(samples, 0.95), percentile(samples, 0.99), before, after, disk);
    }

    private static long heapBytes() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static double percentile(long[] sorted, double quantile) {
        return sorted[(int) Math.ceil(sorted.length * quantile) - 1] / 1_000.0;
    }
}
