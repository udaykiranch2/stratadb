package dev.stratadb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

class InMemoryKeyValueStoreTest {
    @Test
    void agreesWithAReferenceMapAcrossMixedOperations() {
        var store = new InMemoryKeyValueStore();
        var reference = new HashMap<String, String>();
        var random = new Random(42);

        for (int index = 0; index < 2_000; index++) {
            String key = "key-" + random.nextInt(40);
            switch (random.nextInt(3)) {
                case 0 -> {
                    String value = "value-" + index;
                    store.put(key, value);
                    reference.put(key, value);
                }
                case 1 -> assertEquals(Optional.ofNullable(reference.get(key)), store.get(key));
                case 2 -> assertEquals(reference.remove(key) != null, store.delete(key));
            }
        }

        for (int index = 0; index < 40; index++) {
            String key = "key-" + index;
            assertEquals(Optional.ofNullable(reference.get(key)), store.get(key));
        }
    }

    @Test
    void rejectsBlankKeys() {
        var store = new InMemoryKeyValueStore();

        assertThrows(IllegalArgumentException.class, () -> store.put(" ", "value"));
        assertThrows(IllegalArgumentException.class, () -> store.get(""));
        assertThrows(IllegalArgumentException.class, () -> store.delete("\t"));
    }
}
