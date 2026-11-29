package dev.stratadb.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

public final class PersistentKeyValueStore implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(PersistentKeyValueStore.class.getName());

    enum Stage { FLUSH_TABLE, FLUSH_MANIFEST, COMPACTION_TABLE, COMPACTION_MANIFEST }

    @FunctionalInterface
    interface Faults {
        void after(Stage stage) throws IOException;
    }

    public record Stats(long sequence, long checkpoint, int memtableKeys, long memtableBytes, int sstables,
                        long sstableBytes, long walBytes, long replayedRecords, long truncatedWalBytes,
                        long recoveryNanos, long logicalWriteBytes, long walBytesWritten, long tableBytesWritten,
                        long flushes, long compactions, long compactionFailures, long maxFlushNanos,
                        long maxCompactionPauseNanos, boolean writable) {}

    private final Path directory;
    private final StorageOptions options;
    private final Clock clock;
    private final Faults faults;
    private final FileChannel lockChannel;
    private final WriteAheadLog wal;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final ConcurrentSkipListMap<String, Entry> memtable = new ConcurrentSkipListMap<>();
    private final List<SsTable> tables = new ArrayList<>();
    private final ExecutorService maintenance = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("stratadb-compaction").daemon(true).factory());
    private long sequence;
    private long checkpoint;
    private long memtableBytes;
    private long walBytes;
    private long replayedRecords;
    private long truncatedWalBytes;
    private long recoveryNanos;
    private long logicalWriteBytes;
    private long walBytesWritten;
    private long tableBytesWritten;
    private long flushes;
    private long compactions;
    private long compactionFailures;
    private long maxFlushNanos;
    private long maxCompactionPauseNanos;
    private boolean scheduled;
    private boolean closing;
    private IOException writeFailure;

    public static PersistentKeyValueStore open(Path directory, StorageOptions options) throws IOException {
        return open(directory, options, Clock.systemUTC(), stage -> {});
    }

    static PersistentKeyValueStore open(Path directory, StorageOptions options, Clock clock, Faults faults)
            throws IOException {
        Objects.requireNonNull(options, "options");
        Path path = directory.toAbsolutePath().normalize();
        DiskFiles.createDirectoryTree(path);
        FileChannel channel = FileChannel.open(path.resolve("LOCK"), CREATE, WRITE);
        try {
            FileLock owner = channel.tryLock();
            if (owner == null) {
                throw new IOException("Data directory is already open: " + path);
            }
            long start = System.nanoTime();
            Manifest.State state = Manifest.load(path);
            WriteAheadLog wal = WriteAheadLog.open(path, state.checkpoint());
            var store = new PersistentKeyValueStore(path, options, clock, faults, channel, wal);
            try {
                store.recover(state, start);
                return store;
            } catch (IOException | RuntimeException failure) {
                try {
                    store.close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException | RuntimeException failure) {
            try {
                channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof OverlappingFileLockException) {
                throw new IOException("Data directory is already open: " + path, failure);
            }
            throw failure;
        }
    }

    private PersistentKeyValueStore(Path directory, StorageOptions options, Clock clock, Faults faults,
                                    FileChannel lockChannel, WriteAheadLog wal) {
        this.directory = directory;
        this.options = options;
        this.clock = clock;
        this.faults = faults;
        this.lockChannel = lockChannel;
        this.wal = wal;
    }

    private void recover(Manifest.State state, long start) throws IOException {
        checkpoint = state.checkpoint();
        for (String name : state.tables()) {
            tables.add(SsTable.open(directory.resolve(name)));
        }
        var recovery = wal.recover(checkpoint, record -> updateMemtable(record.entry()));
        sequence = recovery.sequence();
        replayedRecords = recovery.replayed();
        truncatedWalBytes = recovery.trimmedBytes();
        walBytes = wal.size();
        if (sequence == checkpoint && walBytes != 0) {
            wal.reset();
            walBytes = 0;
        }
        removeOrphans(state.tables());
        if (shouldFlush()) {
            flushLocked();
        }
        recoveryNanos = System.nanoTime() - start;
        LOG.log(INFO, "event=storage_open checkpoint={0} tables={1} replayed={2} trimmed_wal_bytes={3}",
                checkpoint, tables.size(), replayedRecords, truncatedWalBytes);
        scheduleCompaction();
    }

    private void removeOrphans(List<String> names) throws IOException {
        var live = new HashSet<>(names);
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.equals("MANIFEST.tmp") || (Manifest.isTableName(name) && !live.contains(name))
                        || (name.endsWith(".tmp") && Manifest.isTableName(name.substring(0, name.length() - 4)))) {
                    retire(file);
                }
            }
        }
    }

    public void put(String key, String value) throws IOException {
        put(key, value, 0);
    }

    public void put(String key, String value, long ttlMillis) throws IOException {
        byte[] keyBytes = RecordCodec.keyBytes(key);
        byte[] valueBytes = RecordCodec.encodeText(value, RecordCodec.MAX_VALUE_BYTES);
        if (ttlMillis < 0) {
            throw new IllegalArgumentException("TTL cannot be negative");
        }
        lock.writeLock().lock();
        try {
            requireWritable();
            long now = clock.millis();
            if (ttlMillis > 0 && (now < 0 || ttlMillis > Long.MAX_VALUE - now)) {
                throw new IllegalArgumentException("TTL exceeds supported range");
            }
            append(key, value, ttlMillis == 0 ? 0 : now + ttlMillis, keyBytes, valueBytes);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Optional<String> get(String key) throws IOException {
        byte[] keyBytes = RecordCodec.keyBytes(key);
        lock.readLock().lock();
        try {
            requireOpen();
            Entry entry = newest(key, keyBytes);
            return entry != null && entry.visibleAt(clock.millis()) ? Optional.of(entry.value()) : Optional.empty();
        } finally {
            lock.readLock().unlock();
        }
    }

    public boolean delete(String key) throws IOException {
        byte[] keyBytes = RecordCodec.keyBytes(key);
        lock.writeLock().lock();
        try {
            requireWritable();
            Entry entry = newest(key, keyBytes);
            if (entry == null || !entry.visibleAt(clock.millis())) {
                return false;
            }
            append(key, null, 0, keyBytes, null);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private Entry newest(String key, byte[] keyBytes) throws IOException {
        Entry entry = memtable.get(key);
        if (entry != null) {
            return entry;
        }
        for (int index = tables.size() - 1; index >= 0; index--) {
            entry = tables.get(index).find(key, keyBytes);
            if (entry != null) {
                return entry;
            }
        }
        return null;
    }

    private void append(String key, String value, long expiry, byte[] keyBytes, byte[] valueBytes)
            throws IOException {
        if (sequence == Long.MAX_VALUE) {
            throw new IOException("Sequence numbers exhausted");
        }
        var entry = new Entry(sequence + 1, key, value, expiry);
        var record = RecordCodec.encode(entry, keyBytes, valueBytes);
        int size = record.remaining();
        try {
            wal.append(record, options.durability() == StorageOptions.Durability.SYNC);
            sequence = entry.sequence();
            walBytes += size;
            walBytesWritten += size;
            logicalWriteBytes += keyBytes.length + (valueBytes == null ? 0 : valueBytes.length);
            updateMemtable(entry);
            if (shouldFlush()) {
                flushLocked();
                scheduleCompaction();
            }
        } catch (IOException failure) {
            writeFailure = failure;
            throw failure;
        }
    }

    private void updateMemtable(Entry entry) {
        Entry old = memtable.put(entry.key(), entry);
        memtableBytes += memoryEstimate(entry) - memoryEstimate(old);
    }

    private static long memoryEstimate(Entry entry) {
        return entry == null ? 0 : 128 + 2L * entry.key().length()
                + (entry.value() == null ? 0 : 2L * entry.value().length());
    }

    private boolean shouldFlush() {
        return memtableBytes >= options.memtableBytes() || walBytes >= 4 * options.memtableBytes();
    }

    public void flush() throws IOException {
        lock.writeLock().lock();
        try {
            requireWritable();
            flushLocked();
            scheduleCompaction();
        } catch (IOException failure) {
            if (!closing && writeFailure == null) {
                writeFailure = failure;
            }
            throw failure;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void flushLocked() throws IOException {
        if (memtable.isEmpty()) {
            return;
        }
        long start = System.nanoTime();
        var snapshot = memtable.values().iterator();
        SsTable table = SsTable.write(directory, memtable.size(), () -> snapshot.hasNext() ? snapshot.next() : null);
        faults.after(Stage.FLUSH_TABLE);
        var updated = new ArrayList<>(tables);
        updated.add(table);
        Manifest.store(directory, sequence, updated);
        faults.after(Stage.FLUSH_MANIFEST);
        tables.add(table);
        checkpoint = sequence;
        memtable.clear();
        memtableBytes = 0;
        wal.reset();
        walBytes = 0;
        tableBytesWritten += table.size();
        flushes++;
        maxFlushNanos = Math.max(maxFlushNanos, System.nanoTime() - start);
        LOG.log(System.Logger.Level.DEBUG, "event=flush checkpoint={0} bytes={1}", checkpoint, table.size());
    }

    private void scheduleCompaction() {
        if (!scheduled && tables.size() >= options.compactionThreshold()) {
            scheduled = true;
            maintenance.execute(this::compact);
        }
    }

    private void compact() {
        while (true) {
            Compaction.Selection selected;
            lock.writeLock().lock();
            try {
                selected = closing || writeFailure != null ? null : Compaction.select(tables, options.compactionThreshold());
                if (selected == null) {
                    scheduled = false;
                    return;
                }
            } finally {
                lock.writeLock().unlock();
            }
            try {
                SsTable merged = Compaction.merge(directory, selected);
                faults.after(Stage.COMPACTION_TABLE);
                publishCompaction(selected, merged);
            } catch (IOException failure) {
                lock.writeLock().lock();
                try {
                    compactionFailures++;
                    scheduled = false;
                } finally {
                    lock.writeLock().unlock();
                }
                LOG.log(ERROR, "event=compaction_failed", failure);
                return;
            }
        }
    }

    private void publishCompaction(Compaction.Selection selected, SsTable merged) throws IOException {
        lock.writeLock().lock();
        try {
            if (closing || writeFailure != null) {
                if (merged != null) {
                    retire(merged.path());
                }
                return;
            }
            long start = System.nanoTime();
            var updated = new ArrayList<>(tables);
            updated.subList(selected.first(), selected.first() + selected.tables().size()).clear();
            if (merged != null) {
                updated.add(selected.first(), merged);
            }
            try {
                Manifest.store(directory, checkpoint, updated);
                faults.after(Stage.COMPACTION_MANIFEST);
            } catch (IOException failure) {
                writeFailure = failure;
                throw failure;
            }
            tables.clear();
            tables.addAll(updated);
            compactions++;
            tableBytesWritten += merged == null ? 0 : merged.size();
            maxCompactionPauseNanos = Math.max(maxCompactionPauseNanos, System.nanoTime() - start);
        } finally {
            lock.writeLock().unlock();
        }
        // Publishing under the write lock waited for readers of the old version to finish.
        for (SsTable table : selected.tables()) {
            retire(table.path());
        }
    }

    private void retire(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            LOG.log(WARNING, "event=file_retirement_failed name=" + path.getFileName(), failure);
        }
    }

    public Stats stats() throws IOException {
        lock.readLock().lock();
        try {
            requireOpen();
            return new Stats(sequence, checkpoint, memtable.size(), memtableBytes, tables.size(),
                    tables.stream().mapToLong(SsTable::size).sum(), walBytes, replayedRecords, truncatedWalBytes,
                    recoveryNanos, logicalWriteBytes, walBytesWritten, tableBytesWritten, flushes, compactions,
                    compactionFailures, maxFlushNanos, maxCompactionPauseNanos, writeFailure == null);
        } finally {
            lock.readLock().unlock();
        }
    }

    private void requireOpen() throws IOException {
        if (closing) {
            throw new IOException("Store is closed");
        }
    }

    private void requireWritable() throws IOException {
        requireOpen();
        if (writeFailure != null) {
            throw new IOException("Store requires restart after a storage write error", writeFailure);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        lock.writeLock().lock();
        try {
            if (closing) {
                return;
            }
            closing = true;
        } finally {
            lock.writeLock().unlock();
        }
        maintenance.close();
        try (lockChannel; wal) {
            // Release the directory lock after flushing and closing the WAL.
        }
    }
}
