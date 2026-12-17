# Лабораторные работы № 1, № 2 и № 3
> Вариант 12028

Целиков Даниил
Тарасов Владислав

P3319

Приложение построено на Spring Boot 3: Spring MVC (REST API), Spring Data JPA (Hibernate 6),
пул соединений **Alibaba Druid**, L2 JPA Cache **Infinispan** с переключением логирования статистики
через **Spring AOP**, файловое хранилище **MinIO** с собственным координатором **двухфазного коммита (2PC)**,
Spring Security (сессии), Bean Validation и Flyway. Фронтенд — статические файлы из
`src/main/resources/static`.

## Сборка и запуск

Требуются JDK 17+, PostgreSQL и S3-совместимое хранилище MinIO. Maven устанавливать не обязательно,
если он есть в IDE. Все команды ниже выполняются из корня репозитория.

### 1. Запуск MinIO

Через Docker Compose (предварительно задайте секретный ключ MinIO не короче 8 символов):

```bash
export MINIO_ACCESS_KEY=routelab
export MINIO_SECRET_KEY='ваш-секретный-ключ-minio'
docker compose up -d minio
```

Либо отдельным бинарным файлом `minio` (релиз `RELEASE.2025-09-07T16-13-09Z` из GitHub Releases `minio/minio`):

```bash
export MINIO_ROOT_USER=routelab
export MINIO_ROOT_PASSWORD='ваш-секретный-ключ-minio'
minio server .minio-data --address "127.0.0.1:9000" --console-address "127.0.0.1:9001"
```

Консоль MinIO доступна по адресу <http://localhost:9001>, S3 API — <http://localhost:9000>. Бакет
(`route-imports` по умолчанию) создаётся приложением автоматически при первой операции импорта.

### 2. Настройка переменных окружения и запуск приложения

Значения по умолчанию указаны в `src/main/resources/application.yml`:

```bash
export DB_HOST=localhost
export DB_PORT=5432
export DB_NAME=routes
export DB_USER=routes
export DB_PASSWORD='ваш-пароль'
export DB_SCHEMA=public
export DB_SSLMODE=disable

export MINIO_ENDPOINT=http://localhost:9000
export MINIO_ACCESS_KEY=routelab
export MINIO_SECRET_KEY='ваш-секретный-ключ-minio'
export MINIO_BUCKET=route-imports
export APP_ADMINS=admin,teacher
```

Для удалённого сервера БД задайте соответствующий `DB_SSLMODE` (например, `verify-full` при
настроенных сертификатах). База и роль должны существовать; роль должна иметь права на создание
объектов в указанной схеме.

```bash
mvn clean verify
java -jar target/routes.jar
```

Приложение: <http://localhost:8080/routes/>. Порт можно изменить параметром `--server.port=8081`.
Миграции Flyway (`V1`–`V4`) применяются **автоматически при старте** приложения до инициализации JPA,
после чего Hibernate проверяет схему (`spring.jpa.hibernate.ddl-auto=validate`).

### 3. Остановка приложения и окружения после демонстрации

После завершения демонстрации остановите процесс Spring Boot (`Ctrl+C`), контейнер/процесс MinIO
и локальный сервер БД:

```bash
docker compose down
```

## Переход с существующей базы

Если таблицы уже созданы старым `db/schema.sql` без истории Flyway, сначала сделайте резервную
копию и один раз выполните:

```bash
mvn flyway:baseline -Dflyway.baselineVersion=1
mvn flyway:validate flyway:info
```

Применённые миграции не редактируйте: изменения схемы оформляются новыми файлами `V4__...`, `V5__...` и т. д.
Хеши паролей сохраняют формат PBKDF2.

## Пул соединений Druid и L2 JPA Cache (Infinispan + AOP)

- **Alibaba Druid** (`DataSourceConfig`, `spring.datasource.druid.*`) заменяет стандартный HikariCP
  (исключён из зависимостей). Настроены размеры пула (`initial-size=2`, `min-idle=2`, `max-active=20`),
  ограничение ожидания `max-wait=5000`, проверка соединений (`SELECT 1`, `test-on-borrow=true`,
  `test-while-idle=true`, `keep-alive=true`) и быстрый отказ `fail-fast=true` с фоновым переподключением.
- **Infinispan L2 JPA Cache** (`infinispan.xml`, `InfinispanRegionFactory`, режим `ENABLE_SELECTIVE`)
  кэширует сущности `Route`, `Coordinates` и `Location` в отдельных локальных регионах (`READ_WRITE`)
  и исключает служебную строку глобальной блокировки `State` и таблицу истории `ImportRecord`.
- **Логирование статистики L2-кэша** (`L2CacheLoggingAspect`, `L2CacheStatsService`) включается и
  отключается администратором (`APP_ADMINS`) во время работы приложения без перезапуска:
  - кнопка `Лог L2-кэша: вкл/выкл (hits: ..., misses: ...)` в верхней панели веб-интерфейса;
  - API `GET /api/cache/logging` (чтение статуса и счётчиков) и `PUT /api/cache/logging` (изменение флага, роль `ADMIN`) с телом `{"enabled": true}`.

## Безопасность

`SecurityConfig` закрывает весь `/api/**`, кроме `POST /api/auth/login` и `POST /api/auth/register`;
без входа API отвечает `401` в формате `{"message": "...", "fields": {}}`. Сессия хранится в HTTP-only
cookie и пересоздаётся при входе. Запросы API, изменяющие данные, должны содержать заголовок
`X-Requested-With: RouteLab` (иначе `403`).

## Импорт маршрутов, хранение файлов в MinIO и двухфазный коммит (2PC)

Вкладка «Импорт» принимает JSON-файл (до 5 МБ, до 1000 записей) — массив маршрутов с вложенными объектами:

```json
[
  {
    "name": "Маршрут 1",
    "coordinates": { "x": 1.5, "y": 2.5 },
    "from": { "x": 0, "y": 0, "z": 0, "name": "Старт" },
    "to":   { "x": 5, "y": 5, "z": 1, "name": "Финиш" },
    "distance": 10.5,
    "rating": 4
  }
]
```

Сохранение объектов в PostgreSQL и исходного файла в MinIO объединено в распределённую транзакцию
под управлением собственного координатора двухфазного коммита (`TwoPhaseCommitCoordinator`):

1. **Фаза 1 (Prepare)**: файл записывается во временный ключ `staging/<txId>.json` в MinIO и проверяется
   через `statObject`, затем открывается транзакция PostgreSQL (`READ_COMMITTED`), захватывается глобальная
   блокировка записи `WriteCoordinator`, проверяются ограничения уникальности и выполняется `saveAndFlush`
   маршрутов и записи истории `SUCCESS`.
2. **Фаза 2 (Commit / Rollback)**: объект переносится в `imports/<txId>.json` (с удалением `staging/`),
   после чего фиксируется транзакция PostgreSQL. При отказе MinIO, отказе БД или выбросе `RuntimeException`
   между обращениями к источникам данных изменения откатываются в обоих хранилищах.

Для демонстрации сбоя бизнес-логики между запросами к разным источникам данных поддерживается переменная
окружения `APP_IMPORT_FAIL_STAGE` (`NONE` по умолчанию; режимы `AFTER_STORAGE_PREPARE`,
`AFTER_DB_PREPARE`, `AFTER_STORAGE_COMMIT`).

Загруженные файлы успешных импортов доступны для скачивания из таблицы истории импорта (колонка «Файл»)
и через `GET /api/imports/{id}/file`. Обычный пользователь видит и скачивает только свои файлы,
администратор (`APP_ADMINS=admin,teacher`) — файлы всех пользователей.

## Нагрузочное тестирование и отчёты

- Инструкция по запуску Apache JMeter и проверочного скрипта: [jmeter/README.md](jmeter/README.md).
- Отчёт по ЛР2: [docs/REPORT.md](docs/REPORT.md), [Word](<docs/Лабораторная работа № 2 — ИС «Маршруты».docx>), [PDF](<docs/Лабораторная работа № 2 — ИС «Маршруты».pdf>).
- Отчёт по ЛР3: [docs/REPORT-LAB3.md](docs/REPORT-LAB3.md), [Word](<docs/Лабораторная работа № 3 — ИС «Маршруты».docx>), [PDF](<docs/Лабораторная работа № 3 — ИС «Маршруты».pdf>).

## Обработка ошибок и модульные тесты

```bash
mvn test
mvn clean verify
```

67 автоматических тестов проверяют веб-слой, валидацию, безопасность, обработку SQLState и исключений
пула Druid, работу L2 JPA Cache Infinispan с переключением AOP-логирования, S3-клиент MinIO и откат
двухфазного коммита при сбоях хранилища, БД и бизнес-логики.
