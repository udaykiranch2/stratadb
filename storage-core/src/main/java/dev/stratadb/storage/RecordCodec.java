package dev.stratadb.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

final class RecordCodec {
    static final int MAX_KEY_BYTES = 1024;
    static final int MAX_VALUE_BYTES = 1024 * 1024;
    private static final int HEADER = Integer.BYTES * 2;
    private static final int FIELDS = Long.BYTES * 2 + 1 + Integer.BYTES * 2;
    private static final int MIN_BODY = FIELDS + 1 + Integer.BYTES;
    private static final int MAX_BODY = FIELDS + MAX_KEY_BYTES + MAX_VALUE_BYTES + Integer.BYTES;
    private static final byte PUT = 1;
    private static final byte DELETE = 2;

    record Decoded(Entry entry, long nextOffset) {}

    private RecordCodec() {}

    static byte[] keyBytes(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Key must not be blank");
        }
        return encodeText(key, MAX_KEY_BYTES);
    }

    static byte[] encodeText(String text, int limit) {
        if (text == null || text.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("Invalid UTF-8 text or length greater than " + limit + " bytes");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) {
            throw new IllegalArgumentException("UTF-8 length exceeds " + limit + " bytes");
        }
        return bytes;
    }

    static String decodeText(ByteBuffer buffer, int size) throws IOException {
        if (size < 0 || size > buffer.remaining()) {
            throw new IOException("Invalid text length in record");
        }
        ByteBuffer bytes = buffer.slice(buffer.position(), size);
        buffer.position(buffer.position() + size);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(bytes).toString();
        } catch (CharacterCodingException invalid) {
            throw new IOException("Invalid UTF-8 in record", invalid);
        }
    }

    static ByteBuffer encode(Entry entry, byte[] key, byte[] value) {
        int valueSize = value == null ? 0 : value.length;
        int length = FIELDS + key.length + valueSize + Integer.BYTES;
        ByteBuffer buffer = ByteBuffer.allocate(HEADER + length);
        buffer.putInt(length).putInt(~length).putLong(entry.sequence()).put((value == null) ? DELETE : PUT)
                .putLong(entry.expiresAtMillis()).putInt(key.length).putInt(valueSize).put(key);
        if (value != null) {
            buffer.put(value);
        }
        buffer.putInt(DiskFiles.checksum(buffer.slice(HEADER, length - Integer.BYTES)));
        return buffer.flip();
    }

    static Decoded read(FileChannel channel, long offset, long end) throws IOException {
        if (end - offset < HEADER) {
            throw new EOFException("Incomplete record header");
        }
        ByteBuffer header = DiskFiles.read(channel, offset, HEADER);
        int length = header.getInt();
        if (length < MIN_BODY || length > MAX_BODY || header.getInt() != ~length) {
            throw new IOException("Invalid record length at offset " + offset);
        }
        if (end - offset - HEADER < length) {
            throw new EOFException("Incomplete record body");
        }
        ByteBuffer payload = DiskFiles.checkedPayload(DiskFiles.read(channel, offset + HEADER, length),
                "record at offset " + offset);
        long sequence = payload.getLong();
        byte operation = payload.get();
        long expiry = payload.getLong();
        int keySize = payload.getInt();
        int valueSize = payload.getInt();
        if (sequence < 1 || expiry < 0 || (operation != PUT && operation != DELETE)
                || keySize < 1 || keySize > MAX_KEY_BYTES || valueSize < 0 || valueSize > MAX_VALUE_BYTES
                || payload.remaining() != keySize + valueSize || (operation == DELETE && (valueSize != 0 || expiry != 0))) {
            throw new IOException("Invalid record contents at offset " + offset);
        }
        String key = decodeText(payload, keySize);
        if (key.isBlank()) {
            throw new IOException("Blank key in record");
        }
        String value = operation == DELETE ? null : decodeText(payload, valueSize);
        return new Decoded(new Entry(sequence, key, value, expiry), offset + HEADER + length);
    }
}
