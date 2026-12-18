package ru.itmo.routes.storage;

public interface ImportStorage {
    void prepare(String stagingKey, byte[] content, String fileName);

    void commit(String stagingKey, String finalKey);

    void rollback(String stagingKey, String finalKey);

    StoredFile load(String key, String fileName);

    int cleanupStaging();

    record StoredFile(String fileName, byte[] content) {
    }
}
