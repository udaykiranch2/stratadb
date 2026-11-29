# StrataDB benchmarks

The workloads use 2,048 preloaded UTF-8 keys and 128-byte values. They draw uniformly from existing keys and overwrite the same set of keys on writes. The read-heavy, mixed, and write-heavy workloads use 95%, 50%, and 5% reads. `MEMORY` uses the existing concurrent in-memory map. `SYNC` and `ASYNC` exercise the embedded LSM engine with a 64 KiB MemTable and a four-table compaction group. These measurements exclude the TCP layer.

## Native benchmark

The lightweight benchmark uses the same workload definition with a fixed seed and a single caller. The program writes CSV to stdout and environment metadata and engine logs to stderr. Run from the StrataDB directory.

```powershell
New-Item -ItemType Directory -Force .local | Out-Null
foreach ($engine in 'MEMORY', 'ASYNC', 'SYNC') {
  powershell -ExecutionPolicy Bypass -File .\benchmarks\run.ps1 -Engine $engine -Operations 10000 |
    Set-Content ".local/$engine.csv"
}
```

```bash
mkdir -p .local
for engine in MEMORY ASYNC SYNC; do
  bash benchmarks/run.sh "$engine" 10000 > ".local/$engine.csv"
done
```

CSV reports throughput, p50/p95/p99 latency, live heap usage snapshots, live SSTable and WAL sizes, logical dataset size, observed write amplification, WAL recovery time, and the largest observed flush and compaction publication pauses. Write amplification divides WAL and SSTable bytes emitted in the measurement process by logical key and value bytes written. Disk space amplification is `live_data_bytes / logical_data_bytes`. The heap snapshots include JVM heap occupancy and depend on GC timing. Recovery measures opening a previously seeded and measured on-disk dataset with the OS cache in its existing state.

### Recorded sample

The [raw CSV](results/windows-native.csv) records one run on November 29, 2026. The host ran Windows 11 on an AMD Ryzen 7 7435HS with 16 logical CPUs and Micron NVMe storage. The JVM was Liberica 25.0.5.0.3 with a 512 MiB heap limit. Each measured workload ran 5,000 operations after 1,000 warmup reads.

| Mode | Reads | Ops/sec | p99 | Reopen |
|---|---:|---:|---:|---:|
| SYNC | 95% | 5,409 | 0.80 ms | 19.16 ms |
| SYNC | 50% | 1,780 | 1.14 ms | 19.49 ms |
| SYNC | 5% | 1,022 | 1.65 ms | 23.74 ms |
| ASYNC | 50% | 8,115 | 0.34 ms | 24.01 ms |

These are single-host, embedded-engine measurements. The in-memory baseline has no storage work, and ASYNC has a different acknowledgement boundary from SYNC. The results depend on JVM warmup, filesystem caching, and how much compaction overlaps measurement.

## JMH and Java Flight Recorder

The JMH profile adds JVM forks, warmup iterations, and concurrent callers. Choose one thread count per invocation and compare runs using the same heap and workload parameters.

```sh
mvn -Pbenchmarks -pl benchmarks -am -DskipTests package
java -jar benchmarks/target/stratadb-benchmarks.jar -bm thrpt -tu s -t 4 -rf json -rff throughput.json
java -jar benchmarks/target/stratadb-benchmarks.jar -bm sample -tu us -t 4 -rf json -rff latency.json
```

For a short JFR capture, use `-FlightRecording .local/stratadb.jfr` with the PowerShell native runner or pass `.local/stratadb.jfr` as the third argument to the Bash runner. Open the recording in JDK Mission Control, or use `jfr summary .local/stratadb.jfr`. Review file I/O, Java thread activity, and allocations alongside the measured flush and compaction times. Capture JFR separately from throughput runs.
