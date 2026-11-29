package dev.stratadb.server;

import dev.stratadb.storage.PersistentKeyValueStore;
import dev.stratadb.storage.StorageOptions;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

public final class ServerMain {
    private static final System.Logger LOG = System.getLogger(ServerMain.class.getName());

    private ServerMain() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 0) {
            throw new IllegalArgumentException("Configure the server with STRATADB_* environment variables (see README)");
        }
        var options = new StorageOptions(
                number("STRATADB_MEMTABLE_BYTES", StorageOptions.DEFAULT.memtableBytes()),
                Math.toIntExact(number("STRATADB_COMPACTION_THRESHOLD", StorageOptions.DEFAULT.compactionThreshold())),
                StorageOptions.Durability.valueOf(setting("STRATADB_DURABILITY", "SYNC").toUpperCase(Locale.ROOT)));
        int port = Math.toIntExact(number("STRATADB_PORT", 7075));
        var bind = new InetSocketAddress(setting("STRATADB_HOST", "127.0.0.1"), port);
        var data = Path.of(setting("STRATADB_DATA_DIR", ".local/data"));
        int connections = Math.toIntExact(number("STRATADB_MAX_CONNECTIONS", 64));
        var timeout = Duration.ofMillis(number("STRATADB_IO_TIMEOUT_MS", 30_000));

        try (var store = PersistentKeyValueStore.open(data, options);
             var server = StrataServer.start(store, bind, connections, timeout)) {
            Thread shutdown = new Thread(() -> shutdown(server, store), "stratadb-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                LOG.log(System.Logger.Level.INFO, "event=server_ready host={0} port={1} durability={2} data={3}",
                        server.address().getHostString(), Integer.toString(server.address().getPort()),
                        options.durability(), data.toAbsolutePath());
                server.awaitTermination();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException shuttingDown) {
                    // The hook is already running during JVM shutdown.
                }
            }
        }
    }

    private static void shutdown(StrataServer server, PersistentKeyValueStore store) {
        try (store; server) {
            // Close the listener and drain handlers before releasing the storage directory.
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.ERROR, "event=shutdown_failed", failure);
        }
    }

    private static String setting(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    private static long number(String name, long fallback) {
        return Long.parseLong(setting(name, Long.toString(fallback)));
    }
}
