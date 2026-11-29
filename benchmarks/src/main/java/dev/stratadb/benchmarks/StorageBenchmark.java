package dev.stratadb.benchmarks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Benchmark)
@BenchmarkMode({ Mode.Throughput, Mode.SampleTime })
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 2)
public class StorageBenchmark {
    @Param({"MEMORY", "SYNC", "ASYNC"})
    public String engine;

    @Param({"95", "50", "5"})
    public int readPercent;

    private Path path;
    private BenchmarkData data;

    @State(Scope.Thread)
    public static class Worker {
        private SplittableRandom random;

        @Setup
        public void setup() {
            random = new SplittableRandom();
        }
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        path = Files.createTempDirectory("stratadb-jmh-");
        data = new BenchmarkData(engine, path, true);
    }

    @Benchmark
    public String operation(Worker worker) throws IOException {
        return data.operation(worker.random, readPercent);
    }

    @TearDown(Level.Trial)
    public void cleanup() throws IOException {
        data.close();
        try (var paths = Files.walk(path)) {
            for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        }
    }
}
