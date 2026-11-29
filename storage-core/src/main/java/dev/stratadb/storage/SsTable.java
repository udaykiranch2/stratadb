package dev.stratadb.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

final class SsTable {
    private static final int MAGIC = 0x53535431; // SST1
    private static final int STRIDE = 32;
    private static final int MAX_METADATA_BYTES = 64 * 1024 * 1024;
    private static final int METADATA_FIXED = Long.BYTES + Integer.BYTES * 3;
    private static final int FOOTER_BYTES = Integer.BYTES * 2;

    @FunctionalInterface
    interface Entries {
        Entry next() throws IOException;
    }

    private record IndexEntry(byte[] key, long offset) {}

    private final Path path;
    private final long size;
    private final long dataEnd;
    private final long count;
    private final BloomFilter bloom;
    private final NavigableMap<String, Long> index;

    private SsTable(Path path, long size, long dataEnd, long count, BloomFilter bloom,
                    NavigableMap<String, Long> index) {
        this.path = path;
        this.size = size;
        this.dataEnd = dataEnd;
        this.count = count;
        this.bloom = bloom;
        this.index = index;
    }

    String name() { return path.getFileName().toString(); }
    Path path() { return path; }
    long size() { return size; }
    long count() { return count; }

    static SsTable open(Path path) throws IOException {
        try (FileChannel file = FileChannel.open(path, READ)) {
            long size = file.size();
            if (size < METADATA_FIXED + FOOTER_BYTES) {
                throw new IOException("Incomplete SSTable " + path.getFileName());
            }
            ByteBuffer footer = DiskFiles.read(file, size - FOOTER_BYTES, FOOTER_BYTES);
            int length = footer.getInt();
            long dataEnd = size - FOOTER_BYTES - length;
            if (footer.getInt() != MAGIC || length < METADATA_FIXED || length > MAX_METADATA_BYTES || dataEnd < 0) {
                throw new IOException("Invalid SSTable footer " + path.getFileName());
            }
            ByteBuffer metadata = DiskFiles.checkedPayload(DiskFiles.read(file, dataEnd, length), path.toString());
            long count = metadata.getLong();
            int bloomBytes = metadata.getInt();
            int indexCount = metadata.getInt();
            if (count < 1 || (count - 1) / STRIDE + 1 != indexCount || bloomBytes < 8
                    || bloomBytes > BloomFilter.MAX_BYTES || bloomBytes > metadata.remaining()) {
                throw new IOException("Invalid SSTable metadata " + path.getFileName());
            }
            byte[] bits = new byte[bloomBytes];
            metadata.get(bits);
            var index = new TreeMap<String, Long>();
            long previousOffset = -1;
            String previousKey = null;
            for (int row = 0; row < indexCount; row++) {
                if (metadata.remaining() < Long.BYTES + Integer.BYTES) {
                    throw new IOException("Incomplete SSTable index");
                }
                long offset = metadata.getLong();
                int keySize = metadata.getInt();
                if (keySize < 1 || keySize > RecordCodec.MAX_KEY_BYTES || offset <= previousOffset
                        || (row == 0 && offset != 0) || offset >= dataEnd) {
                    throw new IOException("Invalid SSTable index offset or key length");
                }
                String key = RecordCodec.decodeText(metadata, keySize);
                if (key.isBlank() || (previousKey != null && key.compareTo(previousKey) <= 0)) {
                    throw new IOException("Unsorted SSTable index");
                }
                index.put(key, offset);
                previousOffset = offset;
                previousKey = key;
            }
            if (metadata.hasRemaining()) {
                throw new IOException("Unexpected SSTable metadata bytes");
            }
            return new SsTable(path, size, dataEnd, count, new BloomFilter(bits), index);
        }
    }

    static SsTable write(Path directory, long estimatedCount, Entries entries) throws IOException {
        String name = "table-" + UUID.randomUUID();
        Path target = directory.resolve(name);
        Path temporary = directory.resolve(name + ".tmp");
        var sparse = new java.util.ArrayList<IndexEntry>();
        var bloom = new BloomFilter(estimatedCount);
        long metadataBytes = METADATA_FIXED + bloom.bytes().length;
        try (FileChannel file = FileChannel.open(temporary, CREATE_NEW, WRITE)) {
            long count = 0;
            Entry entry;
            while ((entry = entries.next()) != null) {
                byte[] key = RecordCodec.keyBytes(entry.key());
                byte[] value = entry.value() == null ? null
                        : RecordCodec.encodeText(entry.value(), RecordCodec.MAX_VALUE_BYTES);
                if (count % STRIDE == 0) {
                    metadataBytes += Long.BYTES + Integer.BYTES + key.length;
                    if (metadataBytes > MAX_METADATA_BYTES) {
                        throw new IOException("SSTable sparse index exceeds metadata limit");
                    }
                    sparse.add(new IndexEntry(key, file.position()));
                }
                bloom.add(key);
                DiskFiles.write(file, RecordCodec.encode(entry, key, value));
                count++;
            }
            if (count != 0) {
                ByteBuffer metadata = ByteBuffer.allocate((int) metadataBytes);
                metadata.putLong(count).putInt(bloom.bytes().length).putInt(sparse.size()).put(bloom.bytes());
                for (IndexEntry row : sparse) {
                    metadata.putLong(row.offset()).putInt(row.key().length).put(row.key());
                }
                metadata.putInt(DiskFiles.checksum(metadata.duplicate().flip())).flip();
                DiskFiles.write(file, metadata);
                DiskFiles.write(file, ByteBuffer.allocate(FOOTER_BYTES).putInt((int) metadataBytes).putInt(MAGIC).flip());
                file.force(true);
            }
        } catch (IOException failure) {
            deleteTemporary(temporary, failure);
            throw failure;
        }
        if (sparse.isEmpty()) {
            java.nio.file.Files.delete(temporary);
            return null;
        }
        DiskFiles.publish(temporary, target);
        return open(target);
    }

    private static void deleteTemporary(Path path, IOException failure) {
        try {
            java.nio.file.Files.deleteIfExists(path);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    Entry find(String key, byte[] keyBytes) throws IOException {
        if (!bloom.mightContain(keyBytes)) {
            return null;
        }
        var block = index.floorEntry(key);
        if (block == null) {
            return null;
        }
        try (FileChannel channel = FileChannel.open(path, READ)) {
            long offset = block.getValue();
            for (int row = 0; row < STRIDE && offset < dataEnd; row++) {
                var record = RecordCodec.read(channel, offset, dataEnd);
                Entry entry = record.entry();
                int comparison = entry.key().compareTo(key);
                if (comparison >= 0) {
                    return comparison == 0 ? entry : null;
                }
                offset = record.nextOffset();
            }
            return null;
        }
    }

    Cursor cursor() throws IOException {
        return new Cursor(FileChannel.open(path, READ), dataEnd, count);
    }

    static final class Cursor implements AutoCloseable {
        private final FileChannel file;
        private final long end;
        private long remaining;
        private long position;
        private String previousKey;

        private Cursor(FileChannel file, long end, long count) {
            this.file = file;
            this.end = end;
            this.remaining = count;
        }

        Entry next() throws IOException {
            if (position == end && remaining == 0) {
                return null;
            }
            if (remaining < 1 || position >= end) {
                throw new IOException("SSTable record count does not match footer");
            }
            var record = RecordCodec.read(file, position, end);
            Entry entry = record.entry();
            if (previousKey != null && entry.key().compareTo(previousKey) <= 0) {
                throw new IOException("Unsorted SSTable data");
            }
            remaining--;
            position = record.nextOffset();
            previousKey = entry.key();
            return entry;
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
