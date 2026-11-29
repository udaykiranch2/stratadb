package dev.stratadb.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

public final class Wire {
    public static final int VERSION = 1;
    public static final int MAX_KEY_BYTES = 1024;
    public static final int MAX_VALUE_BYTES = 1024 * 1024;
    private static final int HEADER = 2 + Long.BYTES;
    public static final int MAX_FRAME = HEADER + Long.BYTES + Integer.BYTES * 2 + MAX_KEY_BYTES + MAX_VALUE_BYTES;

    public enum Op {
        PUT(1), GET(2), DELETE(3), PING(4), STATS(5);

        private final int code;

        Op(int code) { this.code = code; }

        static Op decode(int code) {
            for (Op op : values()) {
                if (op.code == code) {
                    return op;
                }
            }
            throw new IllegalArgumentException("Unknown operation");
        }
    }

    public enum Status {
        OK(0), NOT_FOUND(1), BAD_REQUEST(2), STORAGE_ERROR(3);

        private final int code;

        Status(int code) { this.code = code; }

        static Status decode(int code) {
            for (Status status : values()) {
                if (status.code == code) {
                    return status;
                }
            }
            throw new IllegalArgumentException("Unknown response status");
        }
    }

    public record Request(long id, Op op, String key, String value, long ttlMillis) {}

    public record Response(long id, Status status, String message) {}

    public static final class InvalidRequest extends IOException {
        private final long requestId;

        private InvalidRequest(long requestId, Throwable reason) {
            super("Malformed request", reason);
            this.requestId = requestId;
        }

        public long requestId() { return requestId; }
    }

    private record Frame(int version, int code, long id, ByteBuffer data) {}

    private Wire() {}

    public static Request readRequest(InputStream input) throws IOException {
        Frame frame = readFrame(input);
        if (frame == null) {
            return null;
        }
        try {
            validateVersion(frame);
            Op op = Op.decode(frame.code());
            ByteBuffer data = frame.data();
            String key = null;
            String value = null;
            long ttlMillis = 0;
            if (op == Op.PUT || op == Op.GET || op == Op.DELETE) {
                key = readText(data, MAX_KEY_BYTES);
                if (key.isBlank()) {
                    throw new IllegalArgumentException("Key must not be blank");
                }
            }
            if (op == Op.PUT) {
                ttlMillis = data.getLong();
                if (ttlMillis < 0) {
                    throw new IllegalArgumentException("TTL cannot be negative");
                }
                value = readText(data, MAX_VALUE_BYTES);
            }
            if (data.hasRemaining()) {
                throw new IllegalArgumentException("Unexpected request bytes");
            }
            return new Request(frame.id(), op, key, value, ttlMillis);
        } catch (CharacterCodingException | BufferUnderflowException | IllegalArgumentException malformed) {
            throw new InvalidRequest(frame.id(), malformed);
        }
    }

    public static Response readResponse(InputStream input) throws IOException {
        Frame frame = readFrame(input);
        if (frame == null) {
            throw new EOFException("Server closed the connection before sending a response");
        }
        try {
            validateVersion(frame);
            Status status = Status.decode(frame.code());
            String message = readText(frame.data(), MAX_VALUE_BYTES);
            if (frame.data().hasRemaining()) {
                throw new IllegalArgumentException("Unexpected response bytes");
            }
            return new Response(frame.id(), status, message);
        } catch (CharacterCodingException | BufferUnderflowException | IllegalArgumentException malformed) {
            throw new ProtocolException("Malformed response: " + malformed);
        }
    }

    private static void validateVersion(Frame frame) {
        if (frame.version() != VERSION) {
            throw new IllegalArgumentException("Unsupported protocol version");
        }
    }

    private static Frame readFrame(InputStream input) throws IOException {
        int first = input.read();
        if (first == -1) {
            return null;
        }
        byte[] rest = input.readNBytes(3);
        if (rest.length != 3) {
            throw new EOFException("Incomplete frame length");
        }
        int length = first << 24 | Byte.toUnsignedInt(rest[0]) << 16
                | Byte.toUnsignedInt(rest[1]) << 8 | Byte.toUnsignedInt(rest[2]);
        if (length < HEADER || length > MAX_FRAME) {
            throw new ProtocolException("Invalid frame length");
        }
        byte[] body = new byte[length];
        if (input.readNBytes(body, 0, length) != length) {
            throw new EOFException("Incomplete frame");
        }
        ByteBuffer data = ByteBuffer.wrap(body);
        return new Frame(Byte.toUnsignedInt(data.get()), Byte.toUnsignedInt(data.get()), data.getLong(), data);
    }

    public static void writeRequest(OutputStream output, Request request) throws IOException {
        Op op = request.op();
        byte[] key = null;
        byte[] value = null;
        int payload = 0;
        if (op == Op.PUT || op == Op.GET || op == Op.DELETE) {
            if (request.key() == null || request.key().isBlank()) {
                throw new IllegalArgumentException("Key must not be blank");
            }
            key = encodeText(request.key(), MAX_KEY_BYTES);
            payload += Integer.BYTES + key.length;
        }
        if (op == Op.PUT) {
            if (request.ttlMillis() < 0) {
                throw new IllegalArgumentException("TTL cannot be negative");
            }
            value = encodeText(request.value(), MAX_VALUE_BYTES);
            payload += Long.BYTES + Integer.BYTES + value.length;
        }
        ByteBuffer bytes = frame(op.code, request.id(), payload);
        if (key != null) {
            bytes.putInt(key.length).put(key);
        }
        if (value != null) {
            bytes.putLong(request.ttlMillis()).putInt(value.length).put(value);
        }
        output.write(bytes.array());
        output.flush();
    }

    public static void writeResponse(OutputStream output, Response response) throws IOException {
        byte[] text = encodeText(response.message(), MAX_VALUE_BYTES);
        ByteBuffer bytes = frame(response.status().code, response.id(), Integer.BYTES + text.length);
        bytes.putInt(text.length).put(text);
        output.write(bytes.array());
        output.flush();
    }

    private static ByteBuffer frame(int code, long id, int payloadSize) {
        return ByteBuffer.allocate(Integer.BYTES + HEADER + payloadSize)
                .putInt(HEADER + payloadSize).put((byte) VERSION).put((byte) code).putLong(id);
    }

    private static byte[] encodeText(String text, int limit) {
        if (text == null || text.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("Invalid UTF-8 text or length exceeds " + limit + " bytes");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) {
            throw new IllegalArgumentException("UTF-8 length exceeds " + limit + " bytes");
        }
        return bytes;
    }

    private static String readText(ByteBuffer input, int limit) throws CharacterCodingException {
        int length = input.getInt();
        if (length < 0 || length > limit || length > input.remaining()) {
            throw new IllegalArgumentException("Invalid text length");
        }
        ByteBuffer text = input.slice(input.position(), length);
        input.position(input.position() + length);
        return StandardCharsets.UTF_8.newDecoder().decode(text).toString();
    }
}
