package dev.stratadb.integration;

import dev.stratadb.client.StrataClient;
import dev.stratadb.protocol.Wire;
import dev.stratadb.protocol.Wire.Op;
import dev.stratadb.protocol.Wire.Request;
import dev.stratadb.protocol.Wire.Status;
import dev.stratadb.server.ServerMain;
import dev.stratadb.server.StrataServer;
import dev.stratadb.storage.PersistentKeyValueStore;
import dev.stratadb.storage.StorageOptions;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ServerTest {
    private static final String LOCAL = "127.0.0.1";
    private static final Pattern READY = Pattern.compile("event=server_ready host=\\S+ port=(\\d+)");
    @TempDir Path temporary;

    @Test
    void acknowledgedWritesAndDeletesSurviveForcibleProcessTermination() throws Exception {
        Path data = temporary.resolve("db");
        try (var process = ServerProcess.start(data, temporary.resolve("first.log"));
             var client = StrataClient.connect(LOCAL, process.port())) {
            client.put("retained", "acknowledged");
            client.put("deleted", "old");
            assertTrue(client.delete("deleted"));
            assertEquals("PONG", client.ping());
        }
        try (var process = ServerProcess.start(data, temporary.resolve("second.log"));
             var client = StrataClient.connect(LOCAL, process.port())) {
            assertEquals(Optional.of("acknowledged"), client.get("retained"));
            assertEquals(Optional.empty(), client.get("deleted"));
            assertTrue(client.stats().contains("replayedRecords=3"));
        }
    }

    @Test
    void acceptsSplitFramesAndKeepsConnectionAfterMalformedRequest() throws Exception {
        try (var store = PersistentKeyValueStore.open(temporary, StorageOptions.DEFAULT);
             var server = serve(store, 4, Duration.ofSeconds(4));
             var socket = connectRaw(server)) {
            var frame = new ByteArrayOutputStream();
            Wire.writeRequest(frame, new Request(41, Op.PING, null, null, 0));
            byte[] bytes = frame.toByteArray();
            var output = socket.getOutputStream();
            output.write(bytes, 0, 2);
            output.flush();
            Thread.sleep(25);
            output.write(bytes, 2, bytes.length - 2);
            output.flush();
            var input = socket.getInputStream();
            assertEquals(new Wire.Response(41, Status.OK, "PONG"), Wire.readResponse(input));
            // The PUT body is missing while the declared frame is otherwise complete.
            output.write(ByteBuffer.allocate(14).putInt(10).put((byte) 1).put((byte) 1).putLong(42).array());
            var invalid = Wire.readResponse(input);
            assertEquals(42, invalid.id());
            assertEquals(Status.BAD_REQUEST, invalid.status());
            Wire.writeRequest(output, new Request(43, Op.PING, null, null, 0));
            assertEquals(new Wire.Response(43, Status.OK, "PONG"), Wire.readResponse(input));
            output.write(ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array());
            assertClosed(socket);
        }
    }

    @Test
    void closesOverLimitConnectionsAndExpiresPartialFrames() throws Exception {
        try (var store = PersistentKeyValueStore.open(temporary, StorageOptions.DEFAULT);
             var server = serve(store, 1, Duration.ofSeconds(1));
             var idle = connectRaw(server)) {
            Wire.writeRequest(idle.getOutputStream(), new Request(1, Op.PING, null, null, 0));
            assertEquals(Status.OK, Wire.readResponse(idle.getInputStream()).status());
            idle.getOutputStream().write(0);
            try (var rejected = connectRaw(server)) {
                assertClosed(rejected);
            }
            assertClosed(idle);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                try (var admitted = StrataClient.connect(LOCAL, server.address().getPort())) {
                    assertTrue(admitted.stats().contains("timeouts=1"));
                    break;
                } catch (IOException releasingFirstSocket) {
                    if (System.nanoTime() >= deadline) {
                        throw releasingFirstSocket;
                    }
                    Thread.sleep(10);
                }
            }
        }
    }

    @Test
    void servesConcurrentReadersAndWritersDuringFlushAndCompaction() throws Exception {
        var settings = new StorageOptions(8_000, 3, StorageOptions.Durability.ASYNC);
        try (var store = PersistentKeyValueStore.open(temporary, settings);
             var server = serve(store, 16, Duration.ofSeconds(15));
             var workers = Executors.newFixedThreadPool(6)) {
            var jobs = new ArrayList<java.util.concurrent.Future<Void>>();
            for (int worker = 0; worker < 6; worker++) {
                int index = worker;
                jobs.add(workers.submit(() -> {
                    try (var client = StrataClient.connect(LOCAL, server.address().getPort())) {
                        for (int key = 0; key < 90; key++) {
                            String name = index + "-" + key;
                            client.put(name, "value");
                            assertEquals(Optional.of("value"), client.get(name));
                            if (key % 3 == 0) {
                                assertTrue(client.delete(name));
                            }
                            client.get(((index + 1) % 6) + "-" + key);
                        }
                    }
                    return null;
                }));
            }
            for (var job : jobs) {
                job.get(30, TimeUnit.SECONDS);
            }
            assertTrue(store.stats().flushes() > 0);
        }
        try (var store = PersistentKeyValueStore.open(temporary, settings)) {
            for (int worker = 0; worker < 6; worker++) {
                for (int key = 0; key < 90; key++) {
                    var expected = key % 3 == 0 ? Optional.empty() : Optional.of("value");
                    assertEquals(expected, store.get(worker + "-" + key));
                }
            }
        }
    }

    private static StrataServer serve(PersistentKeyValueStore store, int max, Duration timeout) throws IOException {
        return StrataServer.start(store, new InetSocketAddress(LOCAL, 0), max, timeout);
    }

    private static Socket connectRaw(StrataServer server) throws IOException {
        Socket socket = new Socket(LOCAL, server.address().getPort());
        socket.setSoTimeout(4_000);
        return socket;
    }

    private static void assertClosed(Socket socket) throws IOException {
        try {
            assertEquals(-1, socket.getInputStream().read());
        } catch (java.net.SocketException reset) {
            // Closing an oversized request can send a TCP reset.
        }
    }

    private record ServerProcess(Process process, int port) implements AutoCloseable {
        static ServerProcess start(Path data, Path log) throws Exception {
            boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
            String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            var builder = new ProcessBuilder(java, "-cp", classpath, ServerMain.class.getName())
                    .redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().keySet().removeIf(name -> name.startsWith("STRATADB_"));
            builder.environment().put("STRATADB_HOST", LOCAL);
            builder.environment().put("STRATADB_PORT", "0");
            builder.environment().put("STRATADB_DATA_DIR", data.toString());
            builder.environment().put("STRATADB_DURABILITY", "SYNC");
            Process process = builder.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                do {
                    var ready = READY.matcher(Files.readString(log));
                    if (ready.find()) {
                        return new ServerProcess(process, Integer.parseInt(ready.group(1)));
                    }
                    Thread.sleep(25);
                } while (process.isAlive() && System.nanoTime() < deadline);
                throw new IOException("Server did not start: " + Files.readString(log));
            } catch (Exception failure) {
                new ServerProcess(process, -1).close();
                throw failure;
            }
        }

        @Override
        public void close() throws InterruptedException {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Server process did not exit");
        }
    }
}
