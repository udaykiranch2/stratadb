package dev.stratadb.storage;

record Entry(long sequence, String key, String value, long expiresAtMillis) {
    boolean visibleAt(long now) {
        return value != null && (expiresAtMillis == 0 || expiresAtMillis > now);
    }
}
