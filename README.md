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

## Быстрый запуск всего стенда через Docker Compose (рекомендуется для защиты)

В `docker-compose.yml` и `Dockerfile` уже прописаны и согласованы все переменные окружения для
PostgreSQL 17, MinIO и приложения, включая стартовые учётные записи администраторов
(`boss` и `labadmin` с паролем `password123`). Ручная настройка `env`-переменных не требуется:

```powershell
docker compose up -d --build
```

После запуска доступны (только на `127.0.0.1`):

- Приложение ИС «Маршруты»: <http://localhost:8080/routes/> (администратор: `boss` / `password123`, обычных пользователей можно зарегистрировать на экране входа);
- Веб-консоль MinIO: <http://localhost:9001> (`routelab` / `routelab_s3_pass`, бакет `route-imports`);
- S3 API MinIO: <http://localhost:9000>;
- PostgreSQL стенда: `localhost:5433` (база `routes`, пользователь `routes`, пароль `routelab_db_pass`; порт `5433` выбран, чтобы не конфликтовать с локальной службой PostgreSQL на `5432`).

### Команды для демонстрации сценариев на защите

Для всех сценариев импорта в репозитории подготовлен набор готовых непересекающихся JSON-файлов в каталоге
[samples/imports/](samples/imports/README.md) (`01-valid-basic.json` … `09-invalid-strict-json-400.json`).

1. **Штатный импорт, скачивание из MinIO и откаты валидации/уникальности**:
   - загрузите `samples/imports/01-valid-basic.json` (3 маршрута, HTTP `201`) и `samples/imports/02-valid-bulk-25.json` (25 маршрутов, HTTP `201`), скачайте исходные файлы кнопкой **«Скачать»** в таблице истории;
   - загрузите `samples/imports/06-rollback-duplicate-route-409.json` (`409`, откат дубликата маршрута), `samples/imports/07-rollback-location-conflict-409.json` (`409`, конфликт параметров локации) и `samples/imports/08-invalid-domain-constraints-400.json` (`400`, ошибки Bean Validation) — ни в БД, ни в MinIO объекты не создаются.
2. **Логирование статистики L2 JPA Cache (Infinispan + Spring AOP)**:
   - войдите под администратором (`boss` / `password123`), нажмите кнопку `Лог L2-кэша: выкл` в верхней панели и откройте любой маршрут дважды;
   - посмотрите логи контейнера приложения:
     ```powershell
     docker compose logs -f app
     ```
3. **Отказ файлового хранилища (БД продолжает работать)**:
   ```powershell
   docker compose stop minio
   # Загрузите samples/imports/03-fault-minio-down.json -> HTTP 503, 0 маршрутов в БД, строка FAILED в истории
   docker compose start minio
   # Повторно загрузите samples/imports/03-fault-minio-down.json -> HTTP 201 (added = 2)
   ```
4. **Отказ БД (файловое хранилище продолжает работать)**:
   ```powershell
   docker compose stop postgres
   # Загрузите samples/imports/04-fault-postgres-down.json -> HTTP 503, staging-файл в MinIO удаляется автоматически
   docker compose start postgres
   # Повторно загрузите samples/imports/04-fault-postgres-down.json -> HTTP 201 (added = 2)
   ```
5. **Ошибка в бизнес-логике сервера (`RuntimeException` между запросами в разные источники данных)**:
   ```powershell
   $env:APP_IMPORT_FAIL_STAGE = 'AFTER_DB_PREPARE'
   docker compose up -d app
   # Загрузите samples/imports/05-fault-runtime-exception.json -> HTTP 500, полный откат и в PostgreSQL, и в MinIO
   Remove-Item Env:APP_IMPORT_FAIL_STAGE
   docker compose up -d app
   # Повторно загрузите samples/imports/05-fault-runtime-exception.json -> HTTP 201 (added = 2)
   ```
6. **Нагрузочное тестирование Apache JMeter (параллельные пользователи + 2PC + скачивание из MinIO)**:
   ```powershell
   # Запуск прямо в Docker-сети стенда (без установки JMeter на хост):
   docker compose --profile test run --rm jmeter
   # Или на 20 параллельных пользователей:
   $env:JMETER_USERS = '20'; docker compose --profile test run --rm jmeter; Remove-Item Env:JMETER_USERS
   ```
   При локальном запуске на Windows также доступен скрипт `.\jmeter\run-load-test.ps1 -Users 10` (автоматически скачивает Apache JMeter 5.6.3 в `.tools/`, если он не установлен в `PATH`, и формирует HTML-отчёт).
7. **Полная остановка приложения и всех элементов окружения после демонстрации**:
   ```powershell
   docker compose down
   ```

## Локальная сборка и запуск без контейнера приложения

Если требуется запускать JAR напрямую из IDE или терминала поверх контейнеров БД и MinIO:

```powershell
docker compose up -d postgres minio
mvn clean verify
$env:DB_PORT = '5433'
$env:DB_PASSWORD = 'routelab_db_pass'
$env:MINIO_SECRET_KEY = 'routelab_s3_pass'
$env:APP_ADMINS = 'boss,labadmin'
$env:APP_ADMIN_PASSWORD = 'password123'
java -jar target/routes.jar
```

Миграции Flyway (`V1`–`V4`) применяются **автоматически при старте** приложения до инициализации JPA,
после чего Hibernate проверяет схему (`spring.jpa.hibernate.ddl-auto=validate`).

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

Загруженные файлы успешных импортов доступны для скачивания из таблицы истории импорта (колонка «Файл»)
и через `GET /api/imports/{id}/file`. Обычный пользователь видит и скачивает только свои файлы,
администратор — файлы всех пользователей.

## Нагрузочное тестирование и отчёты

- Готовые JSON-файлы для ручного импорта и демонстрации аварийных сценариев: [samples/imports/README.md](samples/imports/README.md).
- Инструкция по запуску Apache JMeter и проверочного скрипта: [jmeter/README.md](jmeter/README.md).
- Отчёт по ЛР2: [docs/REPORT.md](docs/REPORT.md), [Word](<docs/Лабораторная работа № 2 — ИС «Маршруты».docx>), [PDF](<docs/Лабораторная работа № 2 — ИС «Маршруты».pdf>).
- Отчёт по ЛР3: [docs/REPORT-LAB3.md](docs/REPORT-LAB3.md), [Word](<docs/Лабораторная работа № 3 — ИС «Маршруты».docx>), [PDF](<docs/Лабораторная работа № 3 — ИС «Маршруты».pdf>).

## Обработка ошибок и модульные тесты

```bash
mvn test
mvn clean verify
```

69 автоматических тестов проверяют веб-слой, валидацию, безопасность, автосоздание стартовых администраторов,
обработку SQLState и исключений пула Druid, работу L2 JPA Cache Infinispan с переключением AOP-логирования,
S3-клиент MinIO, все готовые JSON-примеры `samples/imports/` и откат двухфазного коммита при сбоях хранилища, БД и бизнес-логики.
