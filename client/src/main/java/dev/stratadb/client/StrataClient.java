package dev.stratadb.client;

import dev.stratadb.protocol.Wire;
import dev.stratadb.protocol.Wire.Op;
import dev.stratadb.protocol.Wire.Request;
import dev.stratadb.protocol.Wire.Response;
import dev.stratadb.protocol.Wire.Status;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Socket;
import java.time.Duration;
import java.util.Optional;

public final class StrataClient implements AutoCloseable {
    public static final class ServerException extends IOException {
        private final Status status;

        private ServerException(Status status, String message) {
            super(message);
            this.status = status;
        }

        public Status status() { return status; }
    }

    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private long nextId = 1;

    public static StrataClient connect(String host, int port) throws IOException {
        return connect(host, port, Duration.ofSeconds(10));
    }

    public static StrataClient connect(String host, int port, Duration timeout) throws IOException {
        int millis = Math.toIntExact(timeout.toMillis());
        if (millis < 1) {
            throw new IllegalArgumentException("Timeout must be at least one millisecond");
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), millis);
            socket.setSoTimeout(millis);
            socket.setTcpNoDelay(true);
            return new StrataClient(socket);
        } catch (IOException | RuntimeException failure) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private StrataClient(Socket socket) throws IOException {
        this.socket = socket;
        this.input = new BufferedInputStream(socket.getInputStream());
        this.output = socket.getOutputStream();
    }

    public void put(String key, String value) throws IOException {
        put(key, value, 0);
    }

    public void put(String key, String value, long ttlMillis) throws IOException {
        exchange(Op.PUT, key, value, ttlMillis);
    }

    public Optional<String> get(String key) throws IOException {
        Response response = exchange(Op.GET, key, null, 0);
        return response.status() == Status.OK ? Optional.of(response.message()) : Optional.empty();
    }

    public boolean delete(String key) throws IOException {
        return exchange(Op.DELETE, key, null, 0).status() == Status.OK;
    }

    public String ping() throws IOException {
        return exchange(Op.PING, null, null, 0).message();
    }

    public String stats() throws IOException {
        return exchange(Op.STATS, null, null, 0).message();
    }

    private synchronized Response exchange(Op op, String key, String value, long ttlMillis) throws IOException {
        long id = nextId++;
        Response response;
        try {
            Wire.writeRequest(output, new Request(id, op, key, value, ttlMillis));
            response = Wire.readResponse(input);
            if (response.id() != id) {
                throw new ProtocolException("Response request ID does not match");
            }
        } catch (IOException failure) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        if (response.status() == Status.OK || (response.status() == Status.NOT_FOUND
                && (op == Op.GET || op == Op.DELETE))) {
            return response;
        }
        throw new ServerException(response.status(), response.message());
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
