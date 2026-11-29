# Storage and server design

```mermaid
flowchart LR
  Client["CLI / Java SDK"] -- "TCP frames" --> Server["NIO server"]
  Server --> Engine["Request dispatch / storage engine"]
  Engine -- "append / force" --> WAL["WAL"]
  Engine -- "newest entry" --> Mem["Sorted MemTable"]
  Mem -- "flush" --> SST["Immutable SSTables"]
  Engine -- "point reads" --> SST
  SST --- Index["Bloom filter / sparse index"]
  SST --> Merge["Background size-tiered compaction"]
  Merge --> Manifest["Manifest / WAL checkpoint"]
  SST --> Manifest
```

## Write acknowledgement and recovery

One fair read/write lock serializes mutations, publishes versions, and protects concurrent readers. Every successful mutation receives a monotonic sequence number. A put stores optional absolute epoch-millisecond expiry. Deletion records a tombstone when the current key is present. A point read checks the MemTable and then table groups from newest to oldest. An expired version or tombstone ends the search for that key.

- **SYNC** calls `FileChannel.force(true)` on the WAL before acknowledging a mutation. The force and acknowledgement boundary is covered by a process-termination test.
- **ASYNC** acknowledges after writing into OS buffers. A process crash may preserve buffered records, and OS or power failure can lose acknowledged operations. Checkpointing and orderly close force their required writes.
- If an operation loses its response, it may have already taken effect. Request IDs correlate frames on a connection. They carry no deduplication guarantee.

The WAL contains big-endian records with a length and its bitwise complement, sequence, operation, expiry, UTF-8 key/value lengths and bytes, and CRC32C. Recovery validates complete records, requires consecutive sequence numbers, and replays records after the manifest checkpoint. A physically incomplete final record is truncated. A complete record with a bad checksum, an invalid length, or a sequence discontinuity fails startup with an error.

## Flush and publication

The MemTable rotates under the write lock when its estimated memory crosses the configured budget or the WAL reaches four times that budget. The latter bounds growth from overwriting the same keys. The write that triggers a flush waits for it to complete.

1. Write an SSTable to a unique temporary file, force the contents, atomically rename it, and sync the directory.
2. Write and force a checksummed temporary manifest containing the ordered table list and the latest sequence included in the flush. Atomically replace the manifest and sync the directory.
3. Clear the in-memory table and truncate and force the WAL. A restart after step 2 can ignore records already covered by the checkpoint.

A local filesystem must support same-directory atomic rename. The engine syncs the directory at each publication boundary on supported systems. Java NIO lacks a forceable Windows directory handle, so the Windows tests establish process-crash recovery. Power-loss durability depends on the filesystem, storage controller, and operating system honoring file and directory flush operations. A failed WAL write or ambiguous manifest commit blocks mutations until restart. A new table left unpublished is collected at startup. Corrupt live records fail reads with a storage error when accessed.

## SSTables and compaction

SSTables store sorted records with the same per-record checksum as the WAL. A checksummed metadata block contains record count, a Bloom filter, and the first key and byte offset of every 32-record block. A footer locates the metadata. Reads skip tables on a Bloom miss and scan at most one indexed block for a candidate. Bloom filters use seven probes with a target of ten bits per key and a capped allocation. The filter can yield false positives. Checksums detect accidental corruption.

One compaction worker merges adjacent, similarly sized tables by key and sequence. At a high table count it uses the lowest-byte adjacent group to limit read amplification. Inputs are immutable and the worker streams one record per input at a time while readers use the active version. Publication takes the write lock, updates the manifest, then retires old files after earlier readers have finished. Dropping a tombstone requires the merge to include the oldest table. Expiry markers remain in the newest version and continue to mask older values. TTL visibility uses the server wall clock.

The design favors sequential WAL and flush writes and a simple crash protocol. A B-tree would make point lookup amplification more predictable through page updates and introduce page-level persistence and concurrency concerns. This LSM implementation can read multiple tables and rewrite records during compaction. It uses synchronous flush and per-mutation forcing for an observable durability baseline. Group commit, async flush, and an immutable block cache are possible follow-up optimizations.

## Networking and operations

The server uses a NIO listener and bounded virtual-thread handlers on blocking socket channels. Each connection processes one request at a time with size limits and a deadline for reading or writing a frame. Startup and failure logs include event names. `STATS` exposes storage sequence, checkpoint, WAL recovery counts, live table sizes, flush and compaction counters and pause times, writability, and TCP request/error/connection counts.

The first release supports one process per data directory and serializable point mutations on that process. Replication, quorum reads, sharding, SQL, multi-key transactions, authentication and TLS are outside the release scope. Use a trusted network or a local bind. The Raft milestone would add persisted term, vote and replicated log, majority commit, partition tests, and a quorum-read barrier.
