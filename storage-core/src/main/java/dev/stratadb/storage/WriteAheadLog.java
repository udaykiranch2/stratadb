package dev.stratadb.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

final class WriteAheadLog implements AutoCloseable {
    record Recovery(long sequence, long replayed, long trimmedBytes) {}

    private final FileChannel file;

    private WriteAheadLog(FileChannel file) {
        this.file = file;
    }

    static WriteAheadLog open(Path directory, long checkpoint) throws IOException {
        Path path = directory.resolve("WAL");
        // A missing WAL after a checkpoint is indistinguishable from losing acknowledged writes.
        if (checkpoint != 0 && Files.notExists(path)) {
            throw new IOException("Missing WAL for existing manifest");
        }
        FileChannel channel = FileChannel.open(path, CREATE, READ, WRITE);
        try {
            channel.force(true);
            DiskFiles.syncDirectory(directory);
            return new WriteAheadLog(channel);
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
    }

    Recovery recover(long checkpoint, Consumer<RecordCodec.Decoded> replay) throws IOException {
        long size = file.size();
        long position = 0;
        long previous = 0;
        long sequence = checkpoint;
        long replayed = 0;
        while (position < size) {
            RecordCodec.Decoded record;
            try {
                record = RecordCodec.read(file, position, size);
            } catch (EOFException tornTail) {
                file.truncate(position);
                file.force(true);
                break;
            }
            long next = record.entry().sequence();
            if ((previous != 0 && next != previous + 1) || (next > checkpoint && next != sequence + 1)) {
                throw new IOException("Non-contiguous WAL sequence at offset " + position);
            }
            if (next > checkpoint) {
                replay.accept(record);
                sequence = next;
                replayed++;
            }
            previous = next;
            position = record.nextOffset();
        }
        file.position(position);
        return new Recovery(sequence, replayed, size - position);
    }

    void append(ByteBuffer record, boolean sync) throws IOException {
        DiskFiles.write(file, record);
        if (sync) {
            file.force(true);
        }
    }

    long size() throws IOException {
        return file.size();
    }

    void reset() throws IOException {
        file.truncate(0);
        file.force(true);
    }

    @Override
    public void close() throws IOException {
        try (file) {
            file.force(true);
        }
    }
}
