package dev.stratadb.storage;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class InMemoryKeyValueStore {
    private final ConcurrentMap<String, String> entries = new ConcurrentHashMap<>();

    public void put(String key, String value) {
        entries.put(validateKey(key), value);
    }

    public Optional<String> get(String key) {
        return Optional.ofNullable(entries.get(validateKey(key)));
    }

    public boolean delete(String key) {
        return entries.remove(validateKey(key)) != null;
    }

    private static String validateKey(String key) {
        if (Objects.requireNonNull(key, "key").isBlank()) {
            throw new IllegalArgumentException("Key must not be blank");
        }
        return key;
    }
}
