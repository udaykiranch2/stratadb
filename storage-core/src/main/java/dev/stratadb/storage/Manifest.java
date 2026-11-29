package dev.stratadb.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

final class Manifest {
    private static final int MAGIC = 0x53444231; // SDB1
    private static final int FILE_NAME_BYTES = 42;
    private static final int FIXED_BYTES = Integer.BYTES * 3 + Long.BYTES;
    private static final int MAX_TABLES = 4096;
    private static final Pattern TABLE_NAME = Pattern.compile(
            "table-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    record State(long checkpoint, List<String> tables) {}

    private Manifest() {}

    static boolean isTableName(String name) {
        return TABLE_NAME.matcher(name).matches();
    }

    static State load(Path directory) throws IOException {
        Path path = directory.resolve("MANIFEST");
        long size;
        try {
            size = Files.size(path);
        } catch (java.nio.file.NoSuchFileException absent) {
            return new State(0, List.of());
        }
        if (size < FIXED_BYTES || size > FIXED_BYTES + (long) MAX_TABLES * FILE_NAME_BYTES) {
            throw new IOException("Invalid manifest length");
        }
        ByteBuffer payload = DiskFiles.checkedPayload(ByteBuffer.wrap(Files.readAllBytes(path)), "manifest");
        int magic = payload.getInt();
        long checkpoint = payload.getLong();
        int count = payload.getInt();
        if (magic != MAGIC || checkpoint < 0 || count < 0 || count > MAX_TABLES
                || payload.remaining() != count * FILE_NAME_BYTES) {
            throw new IOException("Invalid manifest contents");
        }
        var names = new ArrayList<String>(count);
        var seen = new HashSet<String>();
        for (int index = 0; index < count; index++) {
            String name = RecordCodec.decodeText(payload, FILE_NAME_BYTES);
            if (!isTableName(name) || !seen.add(name)) {
                throw new IOException("Invalid SSTable name in manifest");
            }
            names.add(name);
        }
        return new State(checkpoint, List.copyOf(names));
    }

    static void store(Path directory, long checkpoint, List<SsTable> tables) throws IOException {
        if (tables.size() > MAX_TABLES) {
            throw new IOException("Manifest has too many SSTables");
        }
        ByteBuffer bytes = ByteBuffer.allocate(FIXED_BYTES + tables.size() * FILE_NAME_BYTES);
        bytes.putInt(MAGIC).putLong(checkpoint).putInt(tables.size());
        for (SsTable table : tables) {
            bytes.put(table.name().getBytes(StandardCharsets.US_ASCII));
        }
        bytes.putInt(DiskFiles.checksum(bytes.duplicate().flip())).flip();
        Path temporary = directory.resolve("MANIFEST.tmp");
        try (FileChannel file = FileChannel.open(temporary, CREATE, TRUNCATE_EXISTING, WRITE)) {
            DiskFiles.write(file, bytes);
            file.force(true);
        }
        DiskFiles.publish(temporary, directory.resolve("MANIFEST"));
    }
}
