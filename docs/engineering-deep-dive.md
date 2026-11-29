# StrataDB — Engineering Deep Dive

> A persistent, single-node key-value database implemented in Core Java. This document explains the architecture, correctness invariants, implementation choices, and operational trade-offs.

[Project README](../README.md) · [Storage design](design.md) · [Wire protocol](protocol.md) · [Benchmarks](../benchmarks/README.md)

Reviewed against repository tree `02786a16af06034d2d999d496271f5aa3ae1031d` (29 November 2026). This is a static engineering walkthrough; tests and benchmarks were not independently rerun.

## Architecture overview

```mermaid
flowchart LR
  C[CLI / Java SDK] -->|TCP frames| S[NIO server]
  S --> E[Storage engine]
  E --> W[Write-ahead log]
  E --> M[Sorted MemTable]
  M -->|Flush| T[Immutable SSTables]
  E -->|Point lookup| T
  T --- I[Bloom filter / sparse index]
  T --> B[Background compaction]
  B --> F[Manifest]
  T --> F
```

## 1. Purpose and scope

### Overview

StrataDB is a single-node, persistent key-value database built in Core Java. The engine implements an LSM-style storage engine with a checksummed write-ahead log, sorted in-memory state, immutable SSTables, Bloom filters, sparse indexes and background compaction. A TCP server and Java SDK expose point operations, and recovery reconstructs state after process termination.

### Why build it?

A HashMap gives fast point access but loses state on restart. Serializing the whole map after every write causes unnecessary I/O. An append-only log improves write behavior but grows indefinitely and is expensive to scan. StrataDB combines an append log, a sorted working set, searchable immutable files and compaction to address these problems.

### What is the real-world use case?

A local persistent mapping for metadata, configuration, simple application state or cached data that should survive restarts. For example, order-104 maps to paid. It is not a transactional order/payment system, and a TTL key does not constitute a distributed lock.

### Why not Redis or RocksDB?

Those are mature existing solutions. This project is an educational systems implementation intended to expose durability, indexing, concurrency and I/O trade-offs. Do not argue that it is faster or more reliable than production engines without comparative evidence.

### What it does not implement

SQL, range scans as a public operation, multi-key transactions, replication, sharding, authentication, TLS or exactly-once request processing. Raft and a block cache are stretch goals.

## 2. Architecture and module boundaries

### Maven reactor

JDK 21 minimum; Maven 3.9+ recommended. Modules: storage-core, protocol, server, client and integration-tests. Benchmarks are an opt-in Maven profile. JUnit 5 provides test infrastructure.

### storage-core

PersistentKeyValueStore orchestrates state, locks, recovery and maintenance. WriteAheadLog and RecordCodec handle persisted mutations. SsTable, BloomFilter, Compaction, Manifest and DiskFiles implement immutable storage and publication.

### protocol / server / client

Wire defines binary framing. StrataServer manages connections and dispatches requests; ServerMain configures startup. StrataClient is the reusable SDK and StrataDbCli translates human commands. InMemoryKeyValueStore is a separate baseline.

### Key invariant

Only the manifest identifies the committed set of SSTables. The WAL carries mutations after its checkpoint; the MemTable is a reconstructible, latest-per-key working set. An SSTable file alone is not proof of commitment.

```mermaid
flowchart LR
  N0["Client"] --> N1
  N1["Wire"] --> N2
  N2["Server"] --> N3
  N3["Store"] --> N4
  N4["WAL / SST"]
```

## 3. LSM trees from first principles

### Log-structured merge

An LSM tree batches updates in memory and writes sorted immutable runs instead of modifying disk pages for each logical update. A later merge reconciles versions. The design trades write locality for read and compaction amplification.

### Three different jobs

WAL: recovery of recent mutations. MemTable: fastest lookup of recent state and sorted flush input. SSTable: persistent sorted run with metadata to avoid scanning every record.

### Worked example

PUT b=2 (seq 1), PUT a=1 (seq 2), PUT b=3 (seq 3). The WAL contains all three mutations. The MemTable contains a=1 and b=3 sorted by key. Flush produces a sorted table with the two latest versions and checkpoint 3. A later PUT a=9 is visible from memory even though the older table still has a=1.

### Why ConcurrentSkipListMap?

It offers expected logarithmic lookup and ordered iteration without a separate sort during flush. The global lock still matters for atomicity across the WAL, sequence number, table list and checkpoint. A concurrent collection does not make those combined actions atomic.

### B-tree comparison

A B-tree updates pages and provides predictable logarithmic traversal; LSM writes append and flush in bulk but can consult several runs and rewrite records during merging. Neither approach dominates every workload.

```mermaid
flowchart LR
  N0["WAL append"] --> N1
  N1["Sorted RAM"] --> N2
  N2["SSTable"] --> N3
  N3["Merge"]
```

## 4. Write path: PUT and DELETE

### Actual method flow

PersistentKeyValueStore.put validates encoded key/value and TTL, acquires the fair write lock, checks writability, calculates expiry and calls append. append assigns sequence + 1, encodes the record, appends to WAL (forcing for SYNC), updates counters and MemTable, then checks flush thresholds. Only after return can the server acknowledge success.

### Why WAL before MemTable?

If the process dies after logging but before updating memory, recovery can apply the record. If memory were updated before durability and acknowledged, a crash could lose visible state.

### DELETE behavior

Under the write lock, newest finds the latest entry. If absent, deleted or expired, DELETE returns false without a new mutation. Otherwise append a null-valued tombstone at a higher sequence. Do not physically remove only the MemTable entry: an older SSTable value could reappear.

### Flush triggers

Estimated MemTable bytes >= configured budget, or WAL bytes >= four times the budget. Default budget is 4 MiB. The estimate is 128 + twice key character count + twice value character count, not measured JVM retained size. The WAL trigger handles repeated updates to the same key.

### Failure semantics

An IOException during append/flush marks writeFailure; future mutations require restart. A failed response can still correspond to an applied write. The lock is released in finally.

```mermaid
flowchart LR
  N0["Validate"] --> N1
  N1["Write lock"] --> N2
  N2["WAL / force"] --> N3
  N3["MemTable"] --> N4
  N4["ACK"]
```

## 5. WAL binary format and durability

### Record layout

Big-endian: body length (4 bytes), bitwise complement (4), sequence (8), operation (1), absolute expiry (8), key length (4), value length (4), UTF-8 bytes, CRC32C (4). PUT code 1, DELETE code 2. RecordCodec enforces bounded sizes and validates decoding.

### Why length complement?

A damaged length must not silently be treated as a partial tail. The complement provides a cheap integrity check for framing, while CRC32C protects record content from accidental corruption. CRC is not cryptographic authentication.

### SYNC vs ASYNC

SYNC forces the WAL using FileChannel.force(true) for each mutation before ACK. ASYNC acknowledges after OS-buffered writes; a process crash may retain them, but OS/power failure can lose them. Checkpoint and orderly close force necessary writes. Even SYNC depends on the filesystem and hardware honoring flushes.

### Example failure

If seq 41 is written durably and the process dies before sending ACK, seq 41 may be replayed. The client must treat the outcome as unknown. Request IDs only correlate responses; no deduplication exists.

### Cost

The sequential append is efficient, but a force per mutation imposes storage latency and serializes writes. Group commit could batch force operations while delaying ACKs until the shared durability boundary.

## 6. Read path and sparse indexing

### Actual lookup

get validates the key, takes the read lock, calls newest, then checks visibleAt(clock.millis()). newest checks MemTable first and searches table list from last to first. It stops at the first matching version, even if that entry is deleted or expired.

### SSTable format

Sorted checksummed records followed by checksummed metadata (record count, Bloom filter, index keys and offsets); footer locates metadata. SsTable uses stride 32, maximum metadata 64 MiB and magic SST1.

### Sparse index example

For a table with 100 records, retain first-key offsets at records 0, 32, 64 and 96. A floor lookup on the ordered index locates the candidate block. Scan from that byte offset until the key matches, a greater key appears, or the block ends. At most one indexed block needs scanning.

### Why not full index?

Storing every key and offset in RAM improves point access but increases memory. Sparse indexing saves metadata space at the cost of scanning up to 32 variable-sized records. The block is record-count based, not a fixed-size disk page.

### Complexity

Expected O(log M) MemTable lookup. With T tables and I index entries per candidate, worst-case lookup checks T filters and up to T blocks: roughly O(log M + T(log I + 32)) record-level work, ignoring key lengths and I/O. Bloom misses reduce typical disk work.

```mermaid
flowchart LR
  N0["MemTable"] --> N1
  N1["Newest SST"] --> N2
  N2["Older SST"] --> N3
  N3["Not found"]
```

## 7. Bloom filters: probabilistic indexing

### Definition

A Bloom filter uses a bit array and several hash probes. Adding a key sets its positions. If any queried bit is zero, the key is definitely absent (assuming valid construction and no corruption). If all are set, the key may exist. Never return a value from the filter alone.

### StrataDB choices

Seven probes; target ten bits per key; maximum allocation 8 MiB. For a candidate table, a negative filter avoids record scanning. A positive filter proceeds to the sparse index and record comparison.

### False positive estimate

For n keys, m bits and k probes, p ≈ (1 - exp(-kn/m))^k. At m/n=10 and k=7, the idealized probability is about 0.82%. Actual performance depends on hash quality, key distribution and allocation cap. This is a theoretical estimate, not measured project data.

### Example

Set bits 2, 5 and 8 for A; set bits 1, 5 and 9 for B. A query with bit 4 unset is definitely absent. A different key with positions 1, 2 and 5 could be a false positive. SSTable lookup must verify the actual key.

### Interview follow-up

Why no deletion from ordinary Bloom filters? Clearing a bit could erase evidence for another key. Immutable SSTables make rebuilding a filter during compaction natural. Counting filters are an alternative but cost more memory.

## 8. Flush and manifest crash protocol

### Publication order

Under the write lock, flushLocked streams sorted MemTable entries into a new SSTable. Force its contents, atomically rename the temporary file and sync the directory. Then persist a checksummed manifest containing the ordered table list and latest sequence. Only after publication update the in-memory table list, clear MemTable and reset/force WAL.

### Why manifest is critical

It is the commit point for the set of live files and checkpoint. A crash before manifest replacement leaves the old state authoritative; the new file is an orphan. A crash after replacement can recover from the new table even if WAL still contains covered records.

### Why synchronous flush?

Simplifies locking and recovery, avoiding a separate immutable MemTable queue and multiple WAL generations. The downside is a write-triggered latency spike and blocking readers while the write lock is held.

### DiskFiles responsibilities

Looped channel I/O, checksums, atomic same-directory rename, directory sync and creation. Windows lacks a forceable directory handle through this Java NIO implementation; do not claim validated power-loss safety on Windows.

```mermaid
flowchart LR
  N0["Force SST"] --> N1
  N1["Rename SST"] --> N2
  N2["Commit manifest"] --> N3
  N3["Reset WAL"]
```

| Crash point | Recovery |
| --- | --- |
| Before new manifest | Old manifest + WAL; discard orphan. |
| After manifest, before reset | New table; skip WAL sequences <= checkpoint. |
| After WAL reset | New manifest and SST contain committed state. |

## 9. Startup, recovery and corruption

### Startup sequence

Normalize directory, create it, acquire LOCK using FileChannel.tryLock, load manifest, open WAL, open each manifest table, replay records after checkpoint, reset covered WAL if appropriate, remove orphans, flush if threshold exceeded and schedule maintenance.

### Incomplete vs corrupt record

A physically incomplete final record may be trimmed. A complete record with bad CRC, invalid length or discontinuous sequence fails startup. Silently skipping corruption could lose mutations or resurrect stale values.

### Worked recovery

Manifest checkpoint=100. WAL has 101 PUT x=one, 102 PUT x=two, 103 DELETE y, and incomplete 104. Replay 101–103, trim incomplete tail. x=two and y stays absent. The next successful write advances sequence from recovered state.

### Corrupt SSTable

A corrupt live record fails the read when accessed. Metadata has separate checksum validation. Checksums detect faults; they do not reconstruct corrupted data. Replication, backups and repair tooling would be separate capabilities.

### One process per directory

LOCK prevents concurrent processes from independently advancing sequences or replacing manifests. This is local ownership, not distributed coordination.

## 10. Compaction and the merge algorithm

### Why compaction?

Every flush adds a sorted run. Without merging, the number of runs and obsolete versions would grow, increasing read work and disk space. Compaction merges adjacent similarly sized tables, with a lowest-byte adjacent group fallback at high table count.

### Streaming k-way merge

Compaction.MergeInput maintains a priority queue of heads from SSTable cursors. Compare by key and select the newest sequence among duplicate keys; advance cursors as consumed. The merged output remains sorted. Conceptually O(N log K) heap work for N input records and K runs, with O(K) active heads plus metadata/output buffers.

### Example

Oldest run: a=1 seq1, b=2 seq2. Newer run: a=9 seq3, b=tombstone seq4. Output keeps a=9; b can be removed only when the merge covers the oldest table. If an unmerged older run might contain b, retain the tombstone.

### Concurrency

One platform-thread maintenance executor. Select under write lock, merge outside lock against immutable inputs, publish under write lock by replacing the selected adjacent slice in the manifest and in-memory list. Retire old files after old readers finish. New flushes append to the list while merge runs.

### Trade-off

Size-tiered style merges reduce rewrite pressure relative to more aggressive leveling in some workloads but can leave overlapping runs. Compaction consumes disk bandwidth and temporary space; measure publication pause separately from full merge time.

```mermaid
flowchart LR
  N0["Run A + B"] --> N1
  N1["Heap merge"] --> N2
  N2["New SST"] --> N3
  N3["Manifest swap"]
```

## 11. TTL, deletion and version correctness

### TTL semantics

PUTTTL accepts nonnegative milliseconds. Zero is no expiry. put calculates an absolute epoch-millisecond expiry with overflow checks. Reads compare against the server clock, so TTL remains meaningful after restart. No periodic expiry scheduler is required for visibility.

### Why expired values mask old values

If a=old in SST1 and a=new with TTL in SST2, once new expires the correct result is NOT_FOUND, not old. Lookup stops at the newest matching entry. Compaction retains expiry markers to preserve the mask.

### Tombstone safety

Dropping a deletion while an older table could still contain the key is incorrect. A merge including the oldest table can discard tombstones because no older run remains outside the merged group.

### Wall-clock issue

NTP adjustments or clock rollback can affect expiry visibility. A monotonic clock cannot by itself encode persistent absolute expiration across restart. Define expected clock behavior and test rollback if stronger TTL semantics are needed.

### Important application limitation

A TTL key is not a distributed lock. There is no atomic compare-and-set or put-if-absent operation in the exposed protocol; two clients can overwrite each other. Do not use it for distributed mutual exclusion.

## 12. Concurrency and Java engineering

### Fair ReentrantReadWriteLock

Concurrent point readers acquire read locks; mutations and version publication take the write lock. Fairness reduces starvation risk but can lower throughput. Lock scope across WAL and MemTable ensures coherent sequencing and state transitions.

### Why not lock-free?

A concurrent map alone cannot coordinate persisted records, sequence allocation, checkpoints and file retirement. A lock-free design would need a carefully proven publication protocol and lifetime management.

### Virtual threads

StrataServer uses Executors.newVirtualThreadPerTaskExecutor with blocking SocketChannels; a semaphore limits connection admission. Virtual threads reduce the cost of waiting on I/O but do not make disk writes faster or remove memory limits. This is not a Selector-based reactor.

### Other Java primitives

FileChannel for disk access; ByteBuffer for binary encoding; PriorityQueue for merge; NavigableMap for floor lookup; Optional for missing values; Clock injection for TTL tests; AutoCloseable for resource lifetimes; LongAdder for network counters.

### Bottlenecks

Single serialized writer, force latency, synchronous flush, disk I/O under read lock, compaction publication and unbounded data growth if maintenance cannot keep pace. Improve based on measured p99 and queue behavior, not on thread count alone.

## 13. TCP protocol and server behavior

### Framing

TCP is a byte stream, not a message queue. A 4-byte signed body length is followed by a 10-byte header (version u8, code u8, requestId i64) and operation fields. Maximum body is 1,049,626 bytes. Text fields use a 4-byte length and UTF-8 bytes.

### Operations

PUT=1 (key, TTL, value), GET=2 (key), DELETE=3 (key), PING=4 and STATS=5. Responses use code for status: OK=0, NOT_FOUND=1, BAD_REQUEST=2, STORAGE_ERROR=3, followed by a text field. Request ID is echoed.

### Connection lifecycle

NIO listener accepts sockets; semaphore limits connections (default 64); a virtual-thread handler serves requests sequentially. A watchdog enforces frame read/write deadlines (default 30 seconds). Idle clients may be disconnected while waiting for the next frame.

### Partial frames and errors

A frame may arrive split across packets; read exactly the stated lengths. Complete malformed bodies receive BAD_REQUEST. Invalid frame length, truncated frame, I/O timeout or over-limit admission closes the connection. Limits reduce allocation and slow-client risk.

### SDK semantics

StrataClient reuses one connection and serializes exchanges. Multiple clients provide parallelism. After transport failure reconnect; an unanswered mutation has an uncertain outcome. Request ID is not an idempotency key.

```mermaid
flowchart LR
  N0["Length 4B"] --> N1
  N1["Header 10B"] --> N2
  N2["Fields"] --> N3
  N3["Response"]
```

## 14. Testing and demonstration plan

### Storage evidence

PersistentKeyValueStoreTest includes reference-map comparison across flush/compaction/restart, sparse block coverage, incomplete WAL tail, corrupt CRC/length rejection, SSTable corruption, flush and compaction publication boundaries, process halts, and TTL/tombstone masking.

### Integration evidence

ServerTest includes forcible JVM termination after acknowledged writes/deletes, split frames, malformed requests, admission limits, partial-frame expiry and concurrent readers/writers during flush and compaction. These are test cases present in source; this review did not run them.

### Live demo on Windows

Run <font name="Courier">mvn verify</font>; then <font name="Courier">powershell -ExecutionPolicy Bypass -File .\infrastructure\start-local.ps1</font> and open a second terminal with the equivalent cli.ps1 script. PING, PUT order-104 paid, GET order-104, DELETE order-104, GET order-104, STATS.

### Crash demo

Run <font name="Courier">powershell -ExecutionPolicy Bypass -File .\infrastructure\demo.ps1</font>. It uses a fresh database, writes two keys, deletes one, kills JVM, restarts and verifies retained value, deleted key and three replayed WAL records. Linux equivalents use bash infrastructure/demo.sh.

### Show the files

Use a fresh data directory and a deliberately small MemTable budget to trigger flush. Inspect STATS, file sizes and table count before and after compaction. Never use irreplaceable data for fault injection.

## 15. Benchmarks and performance interpretation

### Recorded sample, not independently reproduced

Repository benchmarks/README.md describes Windows 11, Ryzen 7 7435HS, Micron NVMe, Liberica 25.0.5.0.3, 512 MiB heap, 2,048 keys, 128-byte values, 5,000 measured operations after 1,000 warmup reads. Embedded engine, single caller, 64 KiB MemTable; TCP excluded.

| Mode | Read share | Ops/sec | p99 | Reopen |
| --- | --- | --- | --- | --- |
| SYNC | 95% | 5,409 | 0.80 ms | 19.16 ms |
| SYNC | 50% | 1,780 | 1.14 ms | 19.49 ms |
| SYNC | 5% | 1,022 | 1.65 ms | 23.74 ms |
| ASYNC | 50% | 8,115 | 0.34 ms | 24.01 ms |

## 16. Operational limits and evolution

### Observability

STATS reports sequence, checkpoint, MemTable keys/bytes, table count/bytes, WAL bytes, recovery records/time, write bytes, flushes, compactions, failures, maximum pauses and writability; network counters expose requests, rejects, malformed frames, timeouts and storage errors. Logs contain event names.

### Deployment

Native defaults 127.0.0.1:7075, .local/data, SYNC, 4 MiB MemTable, threshold 4, 64 connections, 30s timeout. Docker Compose uses a named strata-data volume. Keep one process per directory and restrict network access; plaintext protocol is trusted-client only.

### Prioritized improvements

First: group commit and backpressure under compaction debt. Next: asynchronous flush with immutable MemTables and WAL generations, block cache, richer workload benchmarks and recovery tooling. Then security, authentication/TLS and backups if deployed beyond local trusted use.

### Raft is a future milestone

Replication requires durable term/vote/log, leader election, majority commit, deterministic state machine application, snapshots and partition tests. A local WAL is not already a consensus log. Linearizable reads need a quorum/leader-read barrier, not merely reading from any replica.

### Potential scaling

Sharding requires routing, partitioning and rebalancing. Multi-key atomic transactions need a distinct transactional design; do not claim they emerge automatically from sequence numbers or locks.

## Source navigation

| Component | Source |
| --- | --- |
| PersistentKeyValueStore | [PersistentKeyValueStore.java](../storage-core/src/main/java/dev/stratadb/storage/PersistentKeyValueStore.java) |
| WriteAheadLog | [WriteAheadLog.java](../storage-core/src/main/java/dev/stratadb/storage/WriteAheadLog.java) |
| RecordCodec | [RecordCodec.java](../storage-core/src/main/java/dev/stratadb/storage/RecordCodec.java) |
| SsTable | [SsTable.java](../storage-core/src/main/java/dev/stratadb/storage/SsTable.java) |
| BloomFilter | [BloomFilter.java](../storage-core/src/main/java/dev/stratadb/storage/BloomFilter.java) |
| Compaction | [Compaction.java](../storage-core/src/main/java/dev/stratadb/storage/Compaction.java) |
| Manifest | [Manifest.java](../storage-core/src/main/java/dev/stratadb/storage/Manifest.java) |
| DiskFiles | [DiskFiles.java](../storage-core/src/main/java/dev/stratadb/storage/DiskFiles.java) |
| StorageOptions | [StorageOptions.java](../storage-core/src/main/java/dev/stratadb/storage/StorageOptions.java) |
| Entry | [Entry.java](../storage-core/src/main/java/dev/stratadb/storage/Entry.java) |
| StrataServer | [StrataServer.java](../server/src/main/java/dev/stratadb/server/StrataServer.java) |
| Wire | [Wire.java](../protocol/src/main/java/dev/stratadb/protocol/Wire.java) |
| StrataClient | [StrataClient.java](../client/src/main/java/dev/stratadb/client/StrataClient.java) |

## Running the verification suite

```bash
mvn verify
bash infrastructure/demo.sh
```

On Windows, use `powershell -ExecutionPolicy Bypass -File .\infrastructure\demo.ps1` for the crash recovery demonstration. See the [README](../README.md) for startup instructions.
