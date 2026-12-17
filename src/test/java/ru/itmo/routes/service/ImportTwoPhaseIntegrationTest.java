package ru.itmo.routes.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import ru.itmo.routes.dto.Views.ImportView;
import ru.itmo.routes.error.ConflictException;
import ru.itmo.routes.error.ResourceNotFoundException;
import ru.itmo.routes.error.StorageUnavailableException;
import ru.itmo.routes.model.ImportRecord;
import ru.itmo.routes.repository.CoordinatesRepository;
import ru.itmo.routes.repository.ImportRepository;
import ru.itmo.routes.repository.LocationRepository;
import ru.itmo.routes.repository.RouteRepository;
import ru.itmo.routes.storage.ImportStorage;
import ru.itmo.routes.storage.ImportStorage.StoredFile;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:twophasetest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:h2-schema.sql",
        "spring.jpa.hibernate.ddl-auto=none"
})
class ImportTwoPhaseIntegrationTest {
    @TestConfiguration
    static class FakeStorageConfig {
        @Bean
        @Primary
        InMemoryFaultyStorage testImportStorage() {
            return new InMemoryFaultyStorage();
        }
    }

    static class InMemoryFaultyStorage implements ImportStorage {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final AtomicBoolean failOnPrepare = new AtomicBoolean(false);
        final AtomicBoolean failOnCommit = new AtomicBoolean(false);

        void reset() {
            objects.clear();
            failOnPrepare.set(false);
            failOnCommit.set(false);
        }

        long stagingCount() {
            return objects.keySet().stream().filter(k -> k.startsWith("staging/")).count();
        }

        long committedCount() {
            return objects.keySet().stream().filter(k -> k.startsWith("imports/")).count();
        }

        @Override
        public void prepare(String stagingKey, byte[] content, String fileName) {
            if (failOnPrepare.get()) {
                throw new StorageUnavailableException(new RuntimeException("Simulated MinIO down on prepare"));
            }
            objects.put(stagingKey, content.clone());
        }

        @Override
        public void commit(String stagingKey, String finalKey) {
            if (failOnCommit.get()) {
                throw new StorageUnavailableException(new RuntimeException("Simulated MinIO down on commit"));
            }
            byte[] data = objects.get(stagingKey);
            if (data == null) {
                throw new StorageUnavailableException(new RuntimeException("Missing staging object"));
            }
            objects.put(finalKey, data);
            objects.remove(stagingKey);
        }

        @Override
        public void rollback(String stagingKey, String finalKey) {
            if (stagingKey != null) objects.remove(stagingKey);
            if (finalKey != null) objects.remove(finalKey);
        }

        @Override
        public StoredFile load(String key, String fileName) {
            byte[] data = objects.get(key);
            if (data == null) {
                throw new ResourceNotFoundException("Файл операции импорта не найден в хранилище");
            }
            return new StoredFile(fileName, data);
        }

        @Override
        public int cleanupStaging() {
            int before = (int) stagingCount();
            objects.keySet().removeIf(k -> k.startsWith("staging/"));
            return before;
        }
    }

    @Autowired ImportService importService;
    @Autowired RouteRepository routeRepository;
    @Autowired CoordinatesRepository coordinatesRepository;
    @Autowired LocationRepository locationRepository;
    @Autowired ImportRepository importRepository;
    @Autowired ImportFaultSettings faultSettings;
    @Autowired InMemoryFaultyStorage storage;

    @BeforeEach
    void cleanUp() {
        faultSettings.setStage(ImportFailStage.NONE);
        storage.reset();
        routeRepository.deleteAll();
        locationRepository.deleteAll();
        coordinatesRepository.deleteAll();
        importRepository.deleteAll();
    }

    private static byte[] payload(String routeName, float x, String locName) {
        String json = """
                [{"name":"%s","coordinates":{"x":%s,"y":10.5},
                  "to":{"name":"%s","x":1,"y":2,"z":3},"distance":12.5,"rating":4}]
                """.formatted(routeName, x, locName);
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void commitsBothDatabaseAndFileStorageAndAllowsDownload() {
        byte[] content = payload("Маршрут 2PC-OK", 10.5f, "Локация 2PC-OK");
        ImportView view = importService.run("alice", "batch-1.json", content);

        assertEquals(ImportRecord.SUCCESS, view.status());
        assertEquals(1, view.added());
        assertEquals("batch-1.json", view.fileName());
        assertTrue(view.fileAvailable());
        assertEquals(1, routeRepository.count());
        assertEquals(0, storage.stagingCount());
        assertEquals(1, storage.committedCount());

        StoredFile downloaded = importService.download(Long.parseLong(view.id()), "alice", false);
        assertEquals("batch-1.json", downloaded.fileName());
        assertArrayEquals(content, downloaded.content());
    }

    @Test
    void rollsBackDatabaseWhenStorageFailsOnPrepareOrCommit() {
        storage.failOnPrepare.set(true);
        assertThrows(StorageUnavailableException.class,
                () -> importService.run("alice", "fail-prep.json", payload("R-Prep", 11.5f, "L-Prep")));
        assertEquals(0, routeRepository.count());
        assertEquals(0, coordinatesRepository.count());
        assertEquals(0, locationRepository.count());
        assertEquals(0, storage.objects.size());

        storage.reset();
        storage.failOnCommit.set(true);
        assertThrows(StorageUnavailableException.class,
                () -> importService.run("alice", "fail-commit.json", payload("R-Commit", 12.5f, "L-Commit")));
        assertEquals(0, routeRepository.count());
        assertEquals(0, coordinatesRepository.count());
        assertEquals(0, locationRepository.count());
        assertEquals(0, storage.objects.size());

        var records = importService.history("alice", false, Long.MAX_VALUE);
        assertEquals(2, records.size());
        assertTrue(records.stream().allMatch(r -> ImportRecord.FAILED.equals(r.status()) && !r.fileAvailable()));
    }

    @Test
    void rollsBackStorageWhenDatabaseRejectsSecondRecord() {
        String conflictJson = """
                [
                  {"name":"DupRoute","coordinates":{"x":21.5,"y":22.5},"to":{"name":"LocA","x":1,"y":2,"z":3},"distance":10,"rating":5},
                  {"name":"duproute","coordinates":{"x":23.5,"y":24.5},"to":{"name":"LocB","x":4,"y":5,"z":6},"distance":10,"rating":5}
                ]
                """;
        assertThrows(ConflictException.class,
                () -> importService.run("alice", "dup.json", conflictJson.getBytes(StandardCharsets.UTF_8)));

        assertEquals(0, routeRepository.count());
        assertEquals(0, coordinatesRepository.count());
        assertEquals(0, locationRepository.count());
        assertEquals(0, storage.objects.size());

        var records = importService.history("alice", false, Long.MAX_VALUE);
        assertEquals(1, records.size());
        assertEquals(ImportRecord.FAILED, records.get(0).status());
        assertFalse(records.get(0).fileAvailable());
    }

    @Test
    void rollsBackBothSourcesWhenRuntimeExceptionOccursBetweenDataSourceRequests() {
        for (ImportFailStage stage : new ImportFailStage[]{
                ImportFailStage.AFTER_STORAGE_PREPARE,
                ImportFailStage.AFTER_DB_PREPARE,
                ImportFailStage.AFTER_STORAGE_COMMIT}) {
            faultSettings.setStage(stage);
            assertThrows(IllegalStateException.class, () -> importService.run(
                    "alice", "fault-" + stage + ".json",
                    payload("Route-" + stage, 30.5f, "Loc-" + stage)),
                    "Expected failure at stage " + stage);

            assertEquals(0, routeRepository.count(), "DB routes leaked at " + stage);
            assertEquals(0, coordinatesRepository.count(), "DB coordinates leaked at " + stage);
            assertEquals(0, locationRepository.count(), "DB locations leaked at " + stage);
            assertEquals(0, storage.stagingCount(), "MinIO staging leaked at " + stage);
            assertEquals(0, storage.committedCount(), "MinIO committed file leaked at " + stage);
        }

        var history = importService.history("alice", false, Long.MAX_VALUE);
        assertEquals(3, history.size());
        assertTrue(history.stream().allMatch(r -> ImportRecord.FAILED.equals(r.status()) && !r.fileAvailable()));
    }
}
