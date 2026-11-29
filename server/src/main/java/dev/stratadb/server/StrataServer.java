package dev.stratadb.server;

import dev.stratadb.protocol.Wire;
import dev.stratadb.protocol.Wire.Request;
import dev.stratadb.protocol.Wire.Response;
import dev.stratadb.protocol.Wire.Status;
import dev.stratadb.storage.PersistentKeyValueStore;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

public final class StrataServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(StrataServer.class.getName());

    private final PersistentKeyValueStore store;
    private final ServerSocketChannel listener;
    private final InetSocketAddress address;
    private final long ioDeadlineNanos;
    private final Semaphore permits;
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("stratadb-timeouts").daemon(true).factory());
    private final LongAdder requests = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder malformed = new LongAdder();
    private final LongAdder timeouts = new LongAdder();
    private final LongAdder storageErrors = new LongAdder();
    private final Thread acceptor;
    private volatile IOException acceptFailure;
    private volatile boolean closing;

    public static StrataServer start(PersistentKeyValueStore store, InetSocketAddress bind, int maxConnections,
                                     Duration ioDeadline) throws IOException {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(bind, "bind");
        if (maxConnections < 1 || maxConnections > 1024 || ioDeadline.isNegative() || ioDeadline.isZero()
                || ioDeadline.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException("Connections must be 1–1024 and I/O timeout must be >0 and <=10 minutes");
        }
        ServerSocketChannel listener = ServerSocketChannel.open();
        try {
            listener.bind(bind);
            var server = new StrataServer(store, listener, maxConnections, ioDeadline.toNanos());
            server.acceptor.start();
            return server;
        } catch (IOException | RuntimeException failure) {
            listener.close();
            throw failure;
        }
    }

    private StrataServer(PersistentKeyValueStore store, ServerSocketChannel listener, int maxConnections,
                         long ioDeadlineNanos) throws IOException {
        this.store = store;
        this.listener = listener;
        this.address = (InetSocketAddress) listener.getLocalAddress();
        this.ioDeadlineNanos = ioDeadlineNanos;
        this.permits = new Semaphore(maxConnections);
        this.acceptor = Thread.ofPlatform().name("stratadb-accept").unstarted(this::accept);
        long tick = Math.clamp(ioDeadlineNanos / 4, TimeUnit.MILLISECONDS.toNanos(1), TimeUnit.SECONDS.toNanos(1));
        watchdog.scheduleWithFixedDelay(this::expireConnections, tick, tick, TimeUnit.NANOSECONDS);
    }

    public InetSocketAddress address() {
        return address;
    }

    private void accept() {
        try {
            while (!closing) {
                SocketChannel socket = listener.accept();
                if (!permits.tryAcquire()) {
                    rejected.increment();
                    closeSocket(socket);
                    continue;
                }
                var connection = new Connection(socket);
                connections.add(connection);
                workers.execute(() -> handle(connection));
            }
        } catch (IOException failure) {
            if (!closing) {
                acceptFailure = failure;
            }
        }
    }

    private void handle(Connection connection) {
        try (SocketChannel socket = connection.socket) {
            socket.setOption(StandardSocketOptions.TCP_NODELAY, true);
            var input = new BufferedInputStream(Channels.newInputStream(socket));
            var output = Channels.newOutputStream(socket);
            while (!closing) {
                connection.expectIo();
                Response response;
                try {
                    Request request = Wire.readRequest(input);
                    connection.finishIo();
                    if (request == null) {
                        return;
                    }
                    requests.increment();
                    response = execute(request);
                } catch (Wire.InvalidRequest invalid) {
                    malformed.increment();
                    String detail = Objects.toString(invalid.getCause().getMessage(), invalid.getMessage());
                    response = new Response(invalid.requestId(), Status.BAD_REQUEST, detail);
                }
                connection.expectIo();
                Wire.writeResponse(output, response);
                connection.finishIo();
            }
        } catch (java.net.ProtocolException | java.io.EOFException invalid) {
            malformed.increment();
            LOG.log(DEBUG, "event=frame_rejected detail={0}", invalid.getMessage());
        } catch (IOException disconnected) {
            LOG.log(DEBUG, "event=connection_closed detail={0}", disconnected.getMessage());
        } finally {
            connections.remove(connection);
            permits.release();
        }
    }

    private Response execute(Request request) {
        long id = request.id();
        try {
            return switch (request.op()) {
                case PUT -> {
                    store.put(request.key(), request.value(), request.ttlMillis());
                    yield new Response(id, Status.OK, "");
                }
                case GET -> {
                    var result = store.get(request.key());
                    yield result.isPresent()
                            ? new Response(id, Status.OK, result.get()) : new Response(id, Status.NOT_FOUND, "");
                }
                case DELETE -> new Response(id, store.delete(request.key()) ? Status.OK : Status.NOT_FOUND, "");
                case PING -> new Response(id, Status.OK, "PONG");
                case STATS -> new Response(id, Status.OK, store.stats() + " " + networkStats());
            };
        } catch (IllegalArgumentException invalid) {
            return new Response(id, Status.BAD_REQUEST, invalid.getMessage());
        } catch (IOException failure) {
            storageErrors.increment();
            LOG.log(ERROR, "event=request_storage_error operation=" + request.op() + " request_id=" + id, failure);
            return new Response(id, Status.STORAGE_ERROR, "Storage operation failed. Check the server logs.");
        }
    }

    private String networkStats() {
        return String.format("Network[requests=%d, connections=%d, rejected=%d, malformed=%d, timeouts=%d, storageErrors=%d]",
                requests.sum(), connections.size(), rejected.sum(), malformed.sum(), timeouts.sum(), storageErrors.sum());
    }

    private void expireConnections() {
        long now = System.nanoTime();
        for (Connection connection : connections) {
            if (connection.expire(now)) {
                timeouts.increment();
            }
        }
    }

    public void awaitTermination() throws InterruptedException, IOException {
        acceptor.join();
        if (acceptFailure != null) {
            throw acceptFailure;
        }
    }

    private static void closeSocket(SocketChannel socket) {
        try {
            socket.close();
        } catch (IOException failure) {
            LOG.log(WARNING, "event=socket_close_failed", failure);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closing) {
            return;
        }
        closing = true;
        try (workers; watchdog) {
            try {
                listener.close();
            } finally {
                // Closing the listener first ensures no new connections can be submitted.
                boolean interrupted = false;
                while (acceptor.isAlive()) {
                    try {
                        acceptor.join();
                    } catch (InterruptedException stop) {
                        interrupted = true;
                    }
                }
                connections.forEach(connection -> closeSocket(connection.socket));
                watchdog.shutdownNow();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private final class Connection {
        private final SocketChannel socket;
        private long deadline;
        private boolean awaitingIo;

        Connection(SocketChannel socket) {
            this.socket = socket;
        }

        synchronized void expectIo() {
            deadline = System.nanoTime() + ioDeadlineNanos;
            awaitingIo = true;
        }

        synchronized void finishIo() {
            awaitingIo = false;
        }

        synchronized boolean expire(long now) {
            if (!awaitingIo || now - deadline < 0) {
                return false;
            }
            awaitingIo = false;
            closeSocket(socket);
            return true;
        }
    }
}
