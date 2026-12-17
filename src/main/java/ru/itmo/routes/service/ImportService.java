package ru.itmo.routes.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.itmo.routes.dto.Requests.CoordinatesInput;
import ru.itmo.routes.dto.Requests.LocationInput;
import ru.itmo.routes.dto.Requests.RouteImport;
import ru.itmo.routes.dto.Views.ImportView;
import ru.itmo.routes.error.*;
import ru.itmo.routes.model.*;
import ru.itmo.routes.repository.*;
import ru.itmo.routes.storage.ImportStorage;
import ru.itmo.routes.storage.ImportStorage.StoredFile;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Массовый импорт маршрутов из JSON-массива с транзакционным сохранением исходного файла в MinIO.
 * Сохранение объектов в PostgreSQL и файла в S3-хранилище координируется двухфазным коммитом (2PC)
 * на уровне бизнес-логики: при отказе БД, отказе файлового хранилища или ошибке бизнес-логики
 * изменения откатываются в обоих источниках данных.
 */
@Service
public class ImportService {
    public static final int MAX_RECORDS = 1000;
    private static final int MAX_ERRORS = 20;
    private static final int MAX_MESSAGE = 1000;
    private static final int MAX_FILENAME = 200;
    private static final String DEFAULT_FILENAME = "import.json";
    private static final String INTERNAL = "Внутренняя ошибка сервера";
    private static final Logger LOG = Logger.getLogger(ImportService.class.getName());

    private final ObjectMapper mapper;
    private final Validator validator;
    private final PlatformTransactionManager transactions;
    private final DefaultTransactionDefinition readCommittedDef;
    private final TransactionTemplate separate;
    private final RouteRepository routes;
    private final CoordinatesRepository coordinates;
    private final LocationRepository locations;
    private final ImportRepository history;
    private final WriteCoordinator changes;
    private final UniquenessRules rules;
    private final ImportStorage storage;
    private final TwoPhaseCommitCoordinator coordinator;
    private final ImportFaultSettings faultSettings;

    public ImportService(ObjectMapper mapper, Validator validator, PlatformTransactionManager transactions,
                         RouteRepository routes, CoordinatesRepository coordinates, LocationRepository locations,
                         ImportRepository history, WriteCoordinator changes, UniquenessRules rules,
                         ImportStorage storage, TwoPhaseCommitCoordinator coordinator,
                         ImportFaultSettings faultSettings) {
        this.mapper = mapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        this.mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        this.validator = validator;
        this.transactions = transactions;
        this.routes = routes;
        this.coordinates = coordinates;
        this.locations = locations;
        this.history = history;
        this.changes = changes;
        this.rules = rules;
        this.storage = storage;
        this.coordinator = coordinator;
        this.faultSettings = faultSettings;
        // READ COMMITTED: первая же команда транзакции БД берёт глобальную блокировку записи, и только после неё
        // выполняются проверки уникальности, поэтому они видят все зафиксированные изменения (см. WriteCoordinator).
        this.readCommittedDef = new DefaultTransactionDefinition();
        this.readCommittedDef.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readCommittedDef.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.separate = new TransactionTemplate(transactions);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ImportView run(String username, byte[] content) {
        return run(username, DEFAULT_FILENAME, content);
    }

    public ImportView run(String username, String originalFileName, byte[] content) {
        String safeFileName = sanitizeFileName(originalFileName);
        try {
            List<RouteImport> items = parse(content);
            check(items);
            return executeTwoPhaseImport(username, safeFileName, content, items);
        } catch (RuntimeException error) {
            recordFailure(username, safeFileName, error);
            throw error;
        }
    }

    public List<ImportView> history(String username, boolean all, long before) {
        List<ImportRecord> records = all ? history.findTop200ByIdLessThanOrderByIdDesc(before)
                : history.findTop200ByUsernameAndIdLessThanOrderByIdDesc(username, before);
        return records.stream().map(ImportView::of).toList();
    }

    public StoredFile download(long id, String username, boolean all) {
        ImportRecord record = history.findById(id)
                .filter(found -> all || found.getUsername().equals(username))
                .orElseThrow(() -> new ResourceNotFoundException("Операция импорта #" + id + " не найдена"));
        if (!record.hasFile()) {
            throw new ResourceNotFoundException("Файл для операции импорта #" + id + " отсутствует");
        }
        return storage.load(record.getFileKey(), record.getFileName());
    }

    private ImportView executeTwoPhaseImport(String username, String fileName, byte[] content,
                                             List<RouteImport> items) {
        String txId = UUID.randomUUID().toString();
        String stagingKey = "staging/" + txId + ".json";
        String finalKey = "imports/" + txId + ".json";
        AtomicReference<ImportView> createdView = new AtomicReference<>();

        TwoPhaseParticipant storageParticipant = new TwoPhaseParticipant() {
            private boolean prepared;
            private boolean promoted;

            @Override
            public String name() {
                return "MinIO(" + txId + ")";
            }

            @Override
            public void prepare() {
                prepared = true;
                storage.prepare(stagingKey, content, fileName);
                faultSettings.check(ImportFailStage.AFTER_STORAGE_PREPARE);
            }

            @Override
            public void commit() {
                storage.commit(stagingKey, finalKey);
                promoted = true;
                faultSettings.check(ImportFailStage.AFTER_STORAGE_COMMIT);
            }

            @Override
            public void rollback() {
                if (prepared || promoted) {
                    storage.rollback(stagingKey, promoted ? finalKey : null);
                }
            }
        };

        TwoPhaseParticipant databaseParticipant = new TwoPhaseParticipant() {
            private TransactionStatus txStatus;
            private boolean active;

            @Override
            public String name() {
                return "PostgreSQL(" + txId + ")";
            }

            @Override
            public void prepare() {
                txStatus = transactions.getTransaction(readCommittedDef);
                active = true;
                createdView.set(store(username, fileName, finalKey, items));
            }

            @Override
            public void commit() {
                active = false;
                transactions.commit(txStatus);
            }

            @Override
            public void rollback() {
                if (active && (txStatus == null || !txStatus.isCompleted())) {
                    active = false;
                    transactions.rollback(txStatus);
                }
            }
        };

        coordinator.execute(
                List.of(storageParticipant, databaseParticipant),
                () -> faultSettings.check(ImportFailStage.AFTER_DB_PREPARE));
        return createdView.get();
    }

    static String sanitizeFileName(String raw) {
        if (raw == null) {
            return DEFAULT_FILENAME;
        }
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        StringBuilder cleaned = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch >= 32 && ch != 127) {
                cleaned.append(ch);
            }
        }
        String trimmed = cleaned.toString().strip();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed)) {
            return DEFAULT_FILENAME;
        }
        if (trimmed.length() > MAX_FILENAME) {
            return trimmed.substring(trimmed.length() - MAX_FILENAME);
        }
        return trimmed;
    }

    private List<RouteImport> parse(byte[] content) {
        if (content.length == 0) throw new InvalidInputException("Выберите непустой файл");
        try {
            return mapper.readValue(content, new TypeReference<List<RouteImport>>() {
            });
        } catch (IOException | RuntimeException error) {
            throw new InvalidInputException("Файл не является корректным JSON-массивом маршрутов", error);
        }
    }

    private void check(List<RouteImport> items) {
        if (items == null || items.isEmpty()) throw new InvalidInputException("Файл не содержит ни одной записи");
        if (items.size() > MAX_RECORDS)
            throw new InvalidInputException("В файле больше " + MAX_RECORDS + " записей");
        Map<String, String> fields = new LinkedHashMap<>();
        for (int index = 0; index < items.size() && fields.size() < MAX_ERRORS; index++) {
            String prefix = "запись " + (index + 1);
            RouteImport item = items.get(index);
            if (item == null) {
                fields.put(prefix, "Запись пуста");
                continue;
            }
            for (ConstraintViolation<RouteImport> violation : validator.validate(item)) {
                if (fields.size() >= MAX_ERRORS) break;
                fields.putIfAbsent(prefix + ": " + violation.getPropertyPath(), violation.getMessage());
            }
        }
        if (!fields.isEmpty()) throw new ImportRejectedException("Импорт отклонён: исправьте данные в файле", fields);
    }

    private ImportView store(String username, String fileName, String fileKey, List<RouteImport> items) {
        changes.changed();
        int number = 0;
        for (RouteImport item : items) {
            number++;
            try {
                add(item);
            } catch (ConflictException error) {
                throw new ConflictException("Запись " + number + ": " + error.getMessage(), error);
            }
        }
        return ImportView.of(history.saveAndFlush(ImportRecord.success(username, items.size(), fileName, fileKey)));
    }

    private void add(RouteImport item) {
        rules.routeName(item.name, 0);
        Coordinates point = coordinatesFor(item.coordinates);
        Location from = item.from == null ? null : locationFor(item.from);
        Location to = locationFor(item.to);
        Route route = new Route();
        route.change(item.name, point, from, to, item.distance, item.rating);
        routes.saveAndFlush(route);
    }

    private Coordinates coordinatesFor(CoordinatesInput input) {
        List<Coordinates> same = rules.sameCoordinates(input.x, input.y);
        if (!same.isEmpty()) return same.get(0);
        return coordinates.saveAndFlush(new Coordinates(input.x, input.y));
    }

    private Location locationFor(LocationInput input) {
        List<Location> same = rules.sameLocations(input.name);
        if (same.isEmpty()) return locations.saveAndFlush(new Location(input.x, input.y, input.z, input.name));
        Location existing = same.get(0);
        if (existing.getX().floatValue() == input.x && existing.getY() == input.y && existing.getZ() == input.z)
            return existing;
        throw new ConflictException("Локация «" + input.name.strip() + "» уже существует с другими параметрами");
    }

    private void recordFailure(String username, String fileName, RuntimeException error) {
        Exception cause = ServiceErrors.translate(error);
        String message;
        if (cause instanceof BusinessException) {
            message = describe(cause);
        } else if (cause instanceof StorageUnavailableException) {
            LOG.log(Level.SEVERE, "Import failed: file storage unavailable", error);
            message = cause.getMessage();
        } else {
            LOG.log(Level.SEVERE, "Import failed", error);
            message = INTERNAL;
        }
        String saved = message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) : message;
        try {
            separate.executeWithoutResult(status -> history.save(ImportRecord.failed(username, fileName, saved)));
        } catch (RuntimeException historyError) {
            LOG.log(Level.SEVERE, "Import history was not saved", historyError);
        }
    }

    private static String describe(Exception cause) {
        if (cause instanceof ImportRejectedException rejected && !rejected.fields().isEmpty())
            return rejected.getMessage() + " — " + rejected.fields().entrySet().stream().limit(5)
                    .map(entry -> entry.getKey() + ": " + entry.getValue()).collect(Collectors.joining("; "));
        return cause.getMessage();
    }
}
