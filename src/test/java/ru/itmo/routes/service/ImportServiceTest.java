package ru.itmo.routes.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import ru.itmo.routes.error.ImportRejectedException;
import ru.itmo.routes.error.InvalidInputException;
import ru.itmo.routes.error.ResourceNotFoundException;
import ru.itmo.routes.error.StorageUnavailableException;
import ru.itmo.routes.model.ImportRecord;
import ru.itmo.routes.repository.*;
import ru.itmo.routes.storage.ImportStorage;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ImportServiceTest {
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private PlatformTransactionManager transactions;
    private RouteRepository routes;
    private ImportRepository history;
    private WriteCoordinator changes;
    private ImportStorage storage;
    private ImportFaultSettings faultSettings;
    private ImportService service;

    @BeforeEach
    void setUp() {
        transactions = mock(PlatformTransactionManager.class);
        routes = mock(RouteRepository.class);
        history = mock(ImportRepository.class);
        changes = mock(WriteCoordinator.class);
        storage = mock(ImportStorage.class);
        faultSettings = new ImportFaultSettings(ImportFailStage.NONE);
        service = new ImportService(new ObjectMapper(), validator, transactions, routes,
                mock(CoordinatesRepository.class), mock(LocationRepository.class), history, changes,
                mock(UniquenessRules.class), storage, new TwoPhaseCommitCoordinator(), faultSettings);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private ImportRecord savedFailure() {
        ArgumentCaptor<ImportRecord> captor = ArgumentCaptor.forClass(ImportRecord.class);
        verify(history).save(captor.capture());
        return captor.getValue();
    }

    @Test
    void brokenJsonIsRejectedAndRecordedAsFailedWithoutTouchingDataOrStorage() {
        assertThrows(InvalidInputException.class, () -> service.run("alice", "bad.json", bytes("[{")));
        ImportRecord record = savedFailure();
        assertEquals(ImportRecord.FAILED, record.getStatus());
        assertEquals("alice", record.getUsername());
        assertEquals("bad.json", record.getFileName());
        assertNull(record.getFileKey());
        assertNull(record.getAddedCount());
        verifyNoInteractions(changes, storage);
        verify(routes, never()).saveAndFlush(any());
    }

    @Test
    void unknownFieldsAndEmptyArrayAreRejected() {
        assertThrows(InvalidInputException.class, () -> service.run("alice", bytes("[{\"surprise\":1}]")));
        assertThrows(InvalidInputException.class, () -> service.run("alice", bytes("[]")));
        verify(routes, never()).saveAndFlush(any());
        verifyNoInteractions(storage);
    }

    @Test
    void nullDocumentAndLossyJsonCoercionsAreRejectedWithoutWritingData() {
        String record = """
                [{"name":"x","coordinates":{"x":1,"y":2},
                  "to":{"name":"B","x":1,"y":2,"z":1},"distance":5,"rating":1}]
                """;
        for (String invalid : new String[]{"null", "", record.replace("\"z\":1", "\"z\":1.5"),
                record.replace("\"rating\":1", "\"rating\":\"1\""),
                record.replace("\"rating\":1", "\"rating\":1,\"rating\":2"),
                record.replace("\"name\":\"x\"", "\"name\":123")}) {
            assertThrows(InvalidInputException.class, () -> service.run("alice", bytes(invalid)), invalid);
        }
        verify(history, times(6)).save(any());
        verifyNoInteractions(changes, routes, storage);
    }

    @Test
    void domainConstraintsAreCheckedForEveryRecordIncludingNestedObjects() {
        String file = "[{\"name\":\" \",\"coordinates\":{\"x\":1,\"y\":2},\"to\":{\"x\":1,\"y\":1,\"z\":1,\"name\":\"B\"},"
                + "\"distance\":0.5,\"rating\":-1},{\"name\":\"ok\",\"coordinates\":{\"x\":1},\"to\":{\"x\":1,\"y\":1,\"z\":1,\"name\":\" \"},"
                + "\"distance\":5,\"rating\":1}]";
        ImportRejectedException error = assertThrows(ImportRejectedException.class, () -> service.run("bob", bytes(file)));
        assertTrue(error.fields().containsKey("запись 1: name"), error.fields().toString());
        assertTrue(error.fields().containsKey("запись 1: distance"));
        assertTrue(error.fields().containsKey("запись 1: rating"));
        assertTrue(error.fields().containsKey("запись 2: coordinates.y"));
        assertTrue(error.fields().containsKey("запись 2: to.name"));
        assertEquals(ImportRecord.FAILED, savedFailure().getStatus());
        verify(routes, never()).saveAndFlush(any());
        verifyNoInteractions(changes, storage);
    }

    @Test
    void nullRecordIsReportedAndRequiredNestedObjectsAreMandatory() {
        ImportRejectedException error = assertThrows(ImportRejectedException.class,
                () -> service.run("bob", bytes("[null,{\"name\":\"x\",\"distance\":5,\"rating\":1}]")));
        assertEquals("Запись пуста", error.fields().get("запись 1"));
        assertTrue(error.fields().containsKey("запись 2: coordinates"));
        assertTrue(error.fields().containsKey("запись 2: to"));
        verifyNoInteractions(storage);
    }

    @Test
    void storageFailureOnPrepareAbortsBeforeTouchingDatabaseAndRecordsFailure() {
        String valid = "[{\"name\":\"ok\",\"coordinates\":{\"x\":1,\"y\":2},"
                + "\"to\":{\"name\":\"B\",\"x\":1,\"y\":2,\"z\":1},\"distance\":5,\"rating\":1}]";
        doThrow(new StorageUnavailableException(new RuntimeException("MinIO connection refused")))
                .when(storage).prepare(any(), any(), any());

        assertThrows(StorageUnavailableException.class, () -> service.run("alice", "routes.json", bytes(valid)));

        ImportRecord failed = savedFailure();
        assertEquals(ImportRecord.FAILED, failed.getStatus());
        assertEquals("Файловое хранилище временно недоступно", failed.getMessage());
        assertNull(failed.getFileKey());
        verifyNoInteractions(changes);
        verify(routes, never()).saveAndFlush(any());
    }

    @Test
    void sanitizesUntrustedOriginalFileNames() {
        assertEquals("routes.json", ImportService.sanitizeFileName("../../etc/routes.json"));
        assertEquals("маршруты.json", ImportService.sanitizeFileName("C:\\Temp\\маршруты.json"));
        assertEquals("clean.json", ImportService.sanitizeFileName("clean\r\n.json"));
        assertEquals("import.json", ImportService.sanitizeFileName("   "));
        assertEquals("import.json", ImportService.sanitizeFileName(".."));
        assertEquals("import.json", ImportService.sanitizeFileName(null));
    }

    @Test
    void enforcesOwnershipAndAdminScopeWhenDownloadingStoredFiles() {
        ImportRecord record = ImportRecord.success("alice", 2, "routes.json", "imports/key.json");
        when(history.findById(10L)).thenReturn(Optional.of(record));
        when(storage.load("imports/key.json", "routes.json"))
                .thenReturn(new ImportStorage.StoredFile("routes.json", bytes("[]")));

        assertEquals("routes.json", service.download(10L, "alice", false).fileName());
        assertEquals("routes.json", service.download(10L, "boss", true).fileName());
        assertThrows(ResourceNotFoundException.class, () -> service.download(10L, "mallory", false));
    }
}
