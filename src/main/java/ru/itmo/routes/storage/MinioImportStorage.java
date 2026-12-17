package ru.itmo.routes.storage;

import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.Item;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ru.itmo.routes.config.MinioProperties;
import ru.itmo.routes.error.ResourceNotFoundException;
import ru.itmo.routes.error.StorageUnavailableException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * S3-совместимое хранилище файлов импорта на базе MinIO с поддержкой двухфазного коммита:
 * фаза подготовки записывает объект в префикс {@code staging/} и подтверждает его наличие,
 * фаза фиксации переносит объект в {@code imports/}, а откат удаляет временные и компенсируемые ключи.
 */
@Component
public class MinioImportStorage implements ImportStorage {
    static final Duration STAGING_TTL = Duration.ofMinutes(10);
    private static final Logger LOG = LoggerFactory.getLogger(MinioImportStorage.class);

    private final MinioClient client;
    private final String bucket;
    private final AtomicBoolean bucketVerified = new AtomicBoolean(false);

    public MinioImportStorage(MinioClient client, MinioProperties properties) {
        this.client = client;
        this.bucket = properties.getBucket();
    }

    @Override
    public void prepare(String stagingKey, byte[] content, String fileName) {
        try {
            ensureBucket();
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(stagingKey)
                    .stream(new ByteArrayInputStream(content), content.length, -1)
                    .contentType("application/json")
                    .userMetadata(Map.of("original-filename", asciiSafeMetadata(fileName)))
                    .build());
            client.statObject(StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(stagingKey)
                    .build());
        } catch (Exception error) {
            bucketVerified.set(false);
            throw new StorageUnavailableException(error);
        }
    }

    @Override
    public void commit(String stagingKey, String finalKey) {
        try {
            client.copyObject(CopyObjectArgs.builder()
                    .bucket(bucket)
                    .object(finalKey)
                    .source(CopySource.builder().bucket(bucket).object(stagingKey).build())
                    .build());
        } catch (Exception error) {
            bucketVerified.set(false);
            throw new StorageUnavailableException(error);
        }
        removeQuietly(stagingKey);
    }

    @Override
    public void rollback(String stagingKey, String finalKey) {
        if (stagingKey != null) {
            removeQuietly(stagingKey);
        }
        if (finalKey != null) {
            removeQuietly(finalKey);
        }
    }

    @Override
    public StoredFile load(String key, String fileName) {
        try (InputStream stream = client.getObject(GetObjectArgs.builder()
                .bucket(bucket)
                .object(key)
                .build())) {
            return new StoredFile(fileName == null || fileName.isBlank() ? "import.json" : fileName,
                    stream.readAllBytes());
        } catch (ErrorResponseException error) {
            String code = error.errorResponse() != null ? error.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchBucket".equals(code) || "NoSuchObject".equals(code)) {
                throw new ResourceNotFoundException("Файл операции импорта не найден в хранилище");
            }
            bucketVerified.set(false);
            throw new StorageUnavailableException(error);
        } catch (Exception error) {
            bucketVerified.set(false);
            throw new StorageUnavailableException(error);
        }
    }

    @Override
    public int cleanupStaging() {
        int removed = 0;
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                return 0;
            }
            Instant cutoff = Instant.now().minus(STAGING_TTL);
            Iterable<Result<Item>> results = client.listObjects(ListObjectsArgs.builder()
                    .bucket(bucket)
                    .prefix("staging/")
                    .recursive(true)
                    .build());
            for (Result<Item> result : results) {
                Item item = result.get();
                if (item.lastModified() != null && !item.lastModified().toInstant().isBefore(cutoff)) {
                    continue;
                }
                client.removeObject(RemoveObjectArgs.builder()
                        .bucket(bucket)
                        .object(item.objectName())
                        .build());
                removed++;
            }
        } catch (Exception error) {
            LOG.debug("Пропущена очистка staging-объектов MinIO при старте: хранилище недоступно", error);
        }
        return removed;
    }

    private void ensureBucket() throws Exception {
        if (bucketVerified.get()) {
            return;
        }
        synchronized (this) {
            if (bucketVerified.get()) {
                return;
            }
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
            bucketVerified.set(true);
        }
    }

    private void removeQuietly(String objectKey) {
        try {
            client.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (Exception error) {
            LOG.warn("Не удалось удалить объект {} из бакета {} при откате/очистке", objectKey, bucket, error);
        }
    }

    private static String asciiSafeMetadata(String value) {
        if (value == null || value.isBlank()) {
            return "import.json";
        }
        StringBuilder clean = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            clean.append(ch >= 32 && ch <= 126 ? ch : '_');
        }
        return clean.toString();
    }
}
