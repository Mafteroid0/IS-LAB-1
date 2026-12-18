package ru.itmo.routes.storage;

import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import okhttp3.Headers;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import ru.itmo.routes.config.MinioProperties;
import ru.itmo.routes.error.ResourceNotFoundException;
import ru.itmo.routes.error.StorageUnavailableException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MinioImportStorageTest {
    private MinioClient client;
    private MinioImportStorage storage;

    @BeforeEach
    void setUp() {
        client = mock(MinioClient.class);
        MinioProperties props = new MinioProperties();
        props.setBucket("route-imports");
        storage = new MinioImportStorage(client, props);
    }

    @Test
    void prepareCreatesMissingBucketStoresStagingWithAsciiSafeMetadataAndVerifiesObject() throws Exception {
        when(client.bucketExists(any(BucketExistsArgs.class))).thenReturn(false);

        storage.prepare("staging/tx1.json", "[{}]".getBytes(StandardCharsets.UTF_8), "маршруты-1.json");
        storage.prepare("staging/tx2.json", "[{}]".getBytes(StandardCharsets.UTF_8), "routes-2.json");

        // Повторный вызов использует кэшированный флаг bucketVerified без лишних bucketExists/makeBucket
        verify(client, times(1)).bucketExists(any(BucketExistsArgs.class));
        verify(client, times(1)).makeBucket(any(MakeBucketArgs.class));

        ArgumentCaptor<PutObjectArgs> putCaptor = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(client, times(2)).putObject(putCaptor.capture());
        var metaValues = putCaptor.getAllValues().get(0).userMetadata().values();
        assertFalse(metaValues.isEmpty());
        assertTrue(metaValues.stream().allMatch(v -> v.chars().allMatch(c -> c >= 32 && c <= 126)),
                "S3 header metadata must be pure ASCII: " + metaValues);
        verify(client, times(2)).statObject(any(StatObjectArgs.class));
    }

    @Test
    void prepareResetsBucketCacheAndTranslatesFailureToStorageUnavailable() throws Exception {
        when(client.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        when(client.putObject(any(PutObjectArgs.class))).thenThrow(new IOException("S3 write broken"));

        assertThrows(StorageUnavailableException.class,
                () -> storage.prepare("staging/tx.json", "[]".getBytes(StandardCharsets.UTF_8), "r.json"));

        // После сбоя флаг bucketVerified сброшен, следующая попытка заново проверит бакет
        doReturn(mock(ObjectWriteResponse.class)).when(client).putObject(any(PutObjectArgs.class));
        storage.prepare("staging/tx2.json", "[]".getBytes(StandardCharsets.UTF_8), "r.json");
        verify(client, times(2)).bucketExists(any(BucketExistsArgs.class));
    }

    @Test
    void commitCopiesStagingToFinalAndRemovesStagingKey() throws Exception {
        storage.commit("staging/tx1.json", "imports/tx1.json");

        ArgumentCaptor<CopyObjectArgs> copyCaptor = ArgumentCaptor.forClass(CopyObjectArgs.class);
        verify(client).copyObject(copyCaptor.capture());
        assertEquals("imports/tx1.json", copyCaptor.getValue().object());
        assertEquals("staging/tx1.json", copyCaptor.getValue().source().object());

        ArgumentCaptor<RemoveObjectArgs> removeCaptor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client).removeObject(removeCaptor.capture());
        assertEquals("staging/tx1.json", removeCaptor.getValue().object());
    }

    @Test
    void rollbackDeletesBothStagingAndCompensatedFinalKey() throws Exception {
        storage.rollback("staging/tx1.json", "imports/tx1.json");
        ArgumentCaptor<RemoveObjectArgs> captor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client, times(2)).removeObject(captor.capture());
        assertEquals(List.of("staging/tx1.json", "imports/tx1.json"),
                captor.getAllValues().stream().map(RemoveObjectArgs::object).toList());
    }

    @Test
    void loadReturnsStoredBytesAndMapsMissingKeyTo404AndNetworkErrorsTo503() throws Exception {
        byte[] body = "[{\"name\":\"A\"}]".getBytes(StandardCharsets.UTF_8);
        GetObjectResponse stream = new GetObjectResponse(
                Headers.of(), "route-imports", "", "imports/tx1.json", new ByteArrayInputStream(body));
        when(client.getObject(any(GetObjectArgs.class))).thenReturn(stream);

        ImportStorage.StoredFile loaded = storage.load("imports/tx1.json", "batch.json");
        assertEquals("batch.json", loaded.fileName());
        assertArrayEquals(body, loaded.content());

        ErrorResponse noSuchKey = new ErrorResponse("NoSuchKey", "Not found", "route-imports",
                "imports/missing.json", "req-1", "host-1", "region-1");
        Response raw404 = new Response.Builder()
                .request(new Request.Builder().url("http://localhost:9000/route-imports/imports/missing.json").build())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .build();
        when(client.getObject(any(GetObjectArgs.class)))
                .thenThrow(new ErrorResponseException(noSuchKey, raw404, null));
        assertThrows(ResourceNotFoundException.class, () -> storage.load("imports/missing.json", "missing.json"));

        when(client.getObject(any(GetObjectArgs.class))).thenThrow(new IOException("socket closed"));
        assertThrows(StorageUnavailableException.class, () -> storage.load("imports/tx1.json", "batch.json"));
    }

    @Test
    void cleanupStagingRemovesOnlyExpiredObjectsAndPreservesInFlightUploads() throws Exception {
        when(client.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        Item stale = mock(Item.class);
        when(stale.objectName()).thenReturn("staging/stale.json");
        when(stale.lastModified()).thenReturn(ZonedDateTime.now().minusMinutes(25));

        Item fresh = mock(Item.class);
        when(fresh.objectName()).thenReturn("staging/active.json");
        when(fresh.lastModified()).thenReturn(ZonedDateTime.now().minusSeconds(10));

        when(client.listObjects(any(ListObjectsArgs.class)))
                .thenReturn(List.of(new Result<>(stale), new Result<>(fresh)));

        int removed = storage.cleanupStaging();
        assertEquals(1, removed);
        ArgumentCaptor<RemoveObjectArgs> removeCaptor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client, times(1)).removeObject(removeCaptor.capture());
        assertEquals("staging/stale.json", removeCaptor.getValue().object());
    }
}
