package dev.stratadb.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dev.stratadb.storage.StorageOptions.Durability.ASYNC;
import static dev.stratadb.storage.StorageOptions.Durability.SYNC;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.jupiter.api.Assertions.*;

class PersistentKeyValueStoreTest {
    @TempDir Path directory;
    private final StorageOptions small = new StorageOptions(2_000, 3, ASYNC);

    @Test
    void agreesWithReferenceMapAcrossFlushesCompactionAndRestarts() throws Exception {
        var model = new HashMap<String, String>();
        var random = new Random(72);
        for (int cycle = 0; cycle < 3; cycle++) {
            try (var store = PersistentKeyValueStore.open(directory, small)) {
                for (int index = 0; index < 650; index++) {
                    String key = "key-" + random.nextInt(150) + "📚";
                    switch (random.nextInt(3)) {
                        case 0 -> {
                            String value = index % 7 == 0 ? "" : "value-" + cycle + "-" + index;
                            store.put(key, value);
                            model.put(key, value);
                        }
                        case 1 -> assertEquals(Optional.ofNullable(model.get(key)), store.get(key));
                        case 2 -> assertEquals(model.remove(key) != null, store.delete(key));
                    }
                }
                assertTrue(store.stats().flushes() > 0);
                verifyModel(store, model);
            }
        }
        try (var store = PersistentKeyValueStore.open(directory, small)) {
            verifyModel(store, model);
        }
    }

    private void verifyModel(PersistentKeyValueStore store, HashMap<String, String> model) throws IOException {
        for (int index = 0; index < 150; index++) {
            String key = "key-" + index + "📚";
            assertEquals(Optional.ofNullable(model.get(key)), store.get(key), key);
        }
    }

    @Test
    void indexesEveryKeyAcrossSparseBlocksAndRejectsAbsentKeys() throws Exception {
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            for (int index = 0; index < 180; index++) {
                store.put("%04d".formatted(2 * index), "v" + index);
            }
            store.flush();
        }
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            for (int index = 0; index < 360; index++) {
                Optional<String> expected = index % 2 == 0 ? Optional.of("v" + index / 2) : Optional.empty();
                assertEquals(expected, store.get("%04d".formatted(index)));
            }
        }
    }

    @Test
    void trimsOnlyAnIncompleteWalTailAndRecoversLaterWrites() throws Exception {
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            store.put("one", "survives");
            store.put("two", "deleted");
            assertTrue(store.delete("two"));
            assertThrows(IOException.class, () -> PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT));
        }
        Files.write(directory.resolve("WAL"), ByteBuffer.allocate(11).putInt(80).putInt(~80).put(new byte[3]).array(),
                APPEND);
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            assertEquals(11, store.stats().truncatedWalBytes());
            assertEquals(3, store.stats().replayedRecords());
            assertEquals(Optional.of("survives"), store.get("one"));
            assertEquals(Optional.empty(), store.get("two"));
            store.put("three", "new");
        }
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            assertEquals(Optional.of("new"), store.get("three"));
            assertEquals(0, store.stats().truncatedWalBytes());
        }
    }

    @Test
    void refusesACorruptCompleteWalRecordAndDoesNotTruncateIt() throws Exception {
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            store.put("key", "value");
        }
        Path wal = directory.resolve("WAL");
        byte[] bytes = Files.readAllBytes(wal);
        bytes[bytes.length - 1] ^= 1;
        Files.write(wal, bytes);
        assertThrows(IOException.class, () -> PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT));
        assertArrayEquals(bytes, Files.readAllBytes(wal));
    }

    @Test
    void rejectsCorruptWalLengthInsteadOfMistakingItForATornTail() throws Exception {
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            store.put("key", "value");
        }
        Path wal = directory.resolve("WAL");
        byte[] bytes = Files.readAllBytes(wal);
        bytes[2] ^= 1; // Appears to extend beyond EOF, but no longer matches the length complement.
        Files.write(wal, bytes);
        assertThrows(IOException.class, () -> PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT));
        assertArrayEquals(bytes, Files.readAllBytes(wal));
    }

    @Test
    void detectsTableRecordCorruptionOnRead() throws Exception {
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            store.put("key", "value");
            store.flush();
        }
        Path table = directory.resolve(Manifest.load(directory).tables().getFirst());
        try (var file = FileChannel.open(table, WRITE)) {
            file.write(ByteBuffer.wrap(new byte[] {0}), 16);
        }
        try (var store = PersistentKeyValueStore.open(directory, StorageOptions.DEFAULT)) {
            assertThrows(IOException.class, () -> store.get("key"));
        }
    }

    @Test
    void flushPublicationIsRecoverableBeforeAndAfterManifestReplacement() throws Exception {
        for (var failStage : new PersistentKeyValueStore.Stage[] {
                PersistentKeyValueStore.Stage.FLUSH_TABLE, PersistentKeyValueStore.Stage.FLUSH_MANIFEST }) {
            Path path = directory.resolve(failStage.name());
            try (var store = PersistentKeyValueStore.open(path, new StorageOptions(500, 4, SYNC),
                    Clock.systemUTC(), stage -> {
                        if (stage == failStage) {
                            throw new IOException("simulated write failure");
                        }
                    })) {
                store.put("acknowledged", "first");
                assertThrows(IOException.class, () -> store.flush());
                assertFalse(store.stats().writable());
                assertThrows(IOException.class, () -> store.put("blocked", "x"));
            }
            try (var store = PersistentKeyValueStore.open(path, StorageOptions.DEFAULT)) {
                assertEquals(Optional.of("first"), store.get("acknowledged"));
                assertEquals(Optional.empty(), store.get("blocked"));
                assertEquals(1, store.stats().sequence());
                store.put("next", "works");
                assertEquals(2, store.stats().sequence());
            }
        }
    }

    @Test
    void compactionPublicationRecoversBothManifestVersions() throws Exception {
        var settings = new StorageOptions(1, 2, SYNC);
        for (var failStage : new PersistentKeyValueStore.Stage[] {
                PersistentKeyValueStore.Stage.COMPACTION_TABLE, PersistentKeyValueStore.Stage.COMPACTION_MANIFEST }) {
            Path path = directory.resolve(failStage.name());
            try (var store = PersistentKeyValueStore.open(path, settings, Clock.systemUTC(), stage -> {
                if (stage == failStage) {
                    throw new IOException("simulated compaction interruption");
                }
            })) {
                store.put("some-key", "former");
                assertTrue(store.delete("some-key"));
                await(store, stats -> stats.compactionFailures() == 1);
                assertEquals(failStage == PersistentKeyValueStore.Stage.COMPACTION_TABLE, store.stats().writable());
            }
            try (var store = PersistentKeyValueStore.open(path, settings)) {
                assertEquals(Optional.empty(), store.get("some-key"));
                assertEquals(2, store.stats().checkpoint());
            }
        }
    }

    @Test
    void recoversAfterProcessHaltAtEachTableAndManifestPublicationBoundary() throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (var boundary : PersistentKeyValueStore.Stage.values()) {
            Path data = directory.resolve(boundary.name());
            Path log = directory.resolve(boundary.name() + ".log");
            Process child = new ProcessBuilder(java, "-cp", classpath, PublicationCrash.class.getName(),
                    data.toString(), boundary.name()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Process did not reach " + boundary);
                assertEquals(77, child.exitValue(), () -> readLog(log));
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(10, TimeUnit.SECONDS);
                }
            }
            try (var store = PersistentKeyValueStore.open(data, StorageOptions.DEFAULT)) {
                assertEquals(Optional.of("acknowledged"), store.get("keep"));
                assertEquals(Optional.empty(), store.get("remove"));
                assertTrue(store.stats().writable());
            }
        }
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException failure) {
            return failure.toString();
        }
    }

    public static class PublicationCrash {
        public static void main(String[] args) throws Exception {
            var boundary = PersistentKeyValueStore.Stage.valueOf(args[1]);
            try (var store = PersistentKeyValueStore.open(Path.of(args[0]), new StorageOptions(4096, 2, SYNC),
                    Clock.systemUTC(), stage -> {
                        if (stage == boundary) {
                            Runtime.getRuntime().halt(77);
                        }
                    })) {
                store.put("keep", "acknowledged");
                store.put("remove", "former");
                if (boundary == PersistentKeyValueStore.Stage.COMPACTION_TABLE
                        || boundary == PersistentKeyValueStore.Stage.COMPACTION_MANIFEST) {
                    store.flush();
                }
                store.delete("remove");
                store.put("extra", "since then");
                store.flush();
                Thread.sleep(14_000);
            }
        }
    }

    @Test
    void nonOldestCompactionRetainsDeletesAndExpiredVersionsMaskOlderValues() throws Exception {
        var settings = new StorageOptions(1, 2, ASYNC);
        var clock = new AdjustableClock();
        try (var store = PersistentKeyValueStore.open(directory, settings, clock, stage -> {})) {
            store.put("deleted", "old".repeat(300));
            store.delete("deleted");
            store.put("other", "value"); // Compacts with the small tombstone table only.
            await(store, stats -> stats.compactions() > 0);
            assertEquals(2, store.stats().sstables());
            assertEquals(Optional.empty(), store.get("deleted"));
            store.put("expiring", "old".repeat(300));
            store.put("expiring", "new", 50);
            assertEquals(Optional.of("new"), store.get("expiring"));
            clock.now += 51;
            assertEquals(Optional.empty(), store.get("expiring"));
        }
        try (var store = PersistentKeyValueStore.open(directory, settings, clock, stage -> {})) {
            assertEquals(Optional.empty(), store.get("deleted"));
            assertEquals(Optional.empty(), store.get("expiring"));
        }
    }

    private static void await(PersistentKeyValueStore store, Predicate<PersistentKeyValueStore.Stats> done)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.test(store.stats()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(done.test(store.stats()), () -> "Compaction did not reach expected state");
    }

    private static final class AdjustableClock extends Clock {
        long now = 20_000;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
    }
}
