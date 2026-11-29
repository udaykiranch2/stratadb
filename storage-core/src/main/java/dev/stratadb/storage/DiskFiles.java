package dev.stratadb.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.zip.CRC32C;

final class DiskFiles {
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT)
            .startsWith("windows");

    private DiskFiles() {}

    static void write(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    static ByteBuffer read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            int count = channel.read(buffer, position + buffer.position());
            if (count == -1) {
                throw new EOFException("Unexpected EOF at file offset " + (position + buffer.position()));
            }
        }
        return buffer.flip();
    }

    static void publish(Path temporary, Path target) throws IOException {
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDirectory(target.getParent());
    }

    static void syncDirectory(Path directory) throws IOException {
        // Windows NIO does not expose a forceable directory handle.
        if (!WINDOWS) {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        }
    }

    static void createDirectoryTree(Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        Path parent = directory.getParent();
        if (parent != null) {
            createDirectoryTree(parent);
        }
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException collision) {
            if (!Files.isDirectory(directory)) {
                throw collision;
            }
        }
        if (parent != null) {
            syncDirectory(parent);
        }
    }

    static int checksum(ByteBuffer payload) {
        var crc = new CRC32C();
        crc.update(payload.duplicate());
        return (int) crc.getValue();
    }

    static ByteBuffer checkedPayload(ByteBuffer block, String description) throws IOException {
        if (block.remaining() < Integer.BYTES) {
            throw new IOException("Missing checksum for " + description);
        }
        int expected = block.getInt(block.limit() - Integer.BYTES);
        ByteBuffer payload = block.slice(block.position(), block.remaining() - Integer.BYTES);
        if (checksum(payload) != expected) {
            throw new IOException("Checksum mismatch for " + description);
        }
        return payload;
    }
}
