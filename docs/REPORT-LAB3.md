# ИС «Маршруты» · Лабораторная работа № 3

**ИТМО · Информационные системы · Вариант 12028**

Целиков Даниил, Тарасов Владислав · P3319

17 декабря 2026 г.

## Содержание

1. [Текст задания и сводка выполнения](#1-текст-задания-и-сводка-выполнения)
2. [Настройка пула соединений Alibaba Druid](#2-настройка-пула-соединений-alibaba-druid)
3. [Кэширование второго уровня Infinispan и AOP-логирование статистики](#3-кэширование-второго-уровня-infinispan-и-aop-логирование-статистики)
4. [Файловое хранилище MinIO и двухфазный коммит (2PC)](#4-файловое-хранилище-minio-и-двухфазный-коммит-2pc)
5. [Параллельные запросы пользователей и нагрузочное тестирование JMeter](#5-параллельные-запросы-пользователей-и-нагрузочное-тестирование-jmeter)
6. [UML-диаграммы пакетов и классов](#6-uml-диаграммы-пакетов-и-классов)
7. [Исходный код системы и порядок запуска/остановки окружения](#7-исходный-код-системы-и-порядок-запускаостановки-окружения)
8. [Выводы по работе](#8-выводы-по-работе)

---

## 1. Текст задания и сводка выполнения

Доработать информационную систему из лабораторной работы № 2 следующим образом:

- Осуществить подключение к базе данных через Connection Pool **Druid** и описать в отчёте параметры конфигурации, которые использовались для настройки пула соединений.
- Добавить **L2 JPA Cache** на базе **Infinispan**, реализовать в приложении возможность включения и отключения логирования статистики об использовании L2 JPA Cache (`cache hits`, `cache misses`) при помощи **Spring AOP**, а также описать в отчёте параметры конфигурации L2-кэша и их влияние на уровень хранения.
- Самостоятельно поднять и настроить S3-совместимое файловое хранилище **MinIO**, реализовать сохранение загруженных на сервер файлов импорта в MinIO и обеспечить их скачивание из таблицы с логом импорта.
- Реализовать сохранение файлов в файловом хранилище транзакционно по отношению к операциям вставки объектов в БД при импорте с помощью собственной реализации **двухфазного коммита (2PC)** на уровне бизнес-логики приложения.
- Подтвердить корректность распределённой транзакции при отказе файлового хранилища (БД работает), при отказе БД (файловое хранилище работает) и при выбросе `RuntimeException` в бизнес-логике сервера между запросами в разные источники данных.
- Подтвердить корректность работы распределённой транзакции в условиях параллельных запросов от нескольких пользователей (сценарий Apache JMeter из ЛР2 должен продолжать корректно отрабатывать), привести в отчёте примеры конкурентных ситуаций и способы их обработки, а после завершения демонстрации остановить приложение и все запущенные элементы окружения.

| Требование задания | Реализация и результат проверки |
|---|---|
| Пул соединений Druid | Исключён `HikariCP`, подключён `com.alibaba:druid:1.2.24` (`DataSourceConfig`). Проверены параметры пула, таймауты и автопереподключение после перезапуска PostgreSQL. |
| L2 JPA Cache Infinispan | Подключён `infinispan-hibernate-cache-v62` (`15.2.1.Final`), режим `ENABLE_SELECTIVE`, регионы `routes`, `coordinates`, `locations` в `infinispan.xml` (`READ_WRITE`). Строка глобальной блокировки `State` и журнал `ImportRecord` исключены из L2-кэша. |
| Переключение логирования L2 через Spring AOP | Аспект `L2CacheLoggingAspect` (`@Order(HIGHEST_PRECEDENCE)`) оборачивает сервисный слой и транзакции, логируя `cache hits`, `cache misses` и `puts` только при активном флаге в `L2CacheStatsService`. Переключается администратором через `PUT /api/cache/logging` и кнопку в веб-интерфейсе. |
| Хранение и скачивание файлов в MinIO | Сервер MinIO (`RELEASE.2025-09-07T16-13-09Z`), бакет `route-imports`, колонки `file_name` и `file_key` в миграции `V4__add_import_file_columns.sql` с `CHECK`-ограничением. Скачивание доступно в колонке «Файл» таблицы истории (`GET /api/imports/{id}/file`) с проверкой владельца и роли `ADMIN`. |
| Двухфазный коммит (2PC) и отказы | Координатор `TwoPhaseCommitCoordinator` управляет участниками `MinIO` (`staging/` -> `imports/`) и `PostgreSQL` (`flush()` -> `COMMIT`). Проверены отказ MinIO (`503`), отказ PostgreSQL (`503`) и `RuntimeException` между запросами (`500`): утечек маршрутов и файлов нет. |
| Параллельная нагрузка JMeter | План `jmeter/routes-concurrency.jmx` (расширенный параллельным скачиванием файлов из MinIO и проверкой отсутствия файлов у откатившихся операций) прошёл без ошибок на 10 пользователях (226 сэмплов, 0 ошибок) и 20 пользователях (376 сэмплов, 0 ошибок). Количество файлов в MinIO `imports/` строго совпало с числом успешных импортов в БД (`50 == 50`), в `staging/` — `0` объектов. |
| Остановка окружения | По завершении проверки остановлены Spring Boot, сервер MinIO и тестовый кластер PostgreSQL; освобождение портов проверено автоматически. |

## 2. Настройка пула соединений Alibaba Druid

Стандартный пул `HikariCP` исключён из транзитивных зависимостей `spring-boot-starter-data-jpa` (подтверждено модульным тестом `hikariCpIsExcludedFromClasspath`), а в классе `DataSourceConfig` зарегистрирован бин `com.alibaba.druid.pool.DruidDataSource`, связываемый с префиксом `spring.datasource.druid` из `application.yml`. Дополнительно в `ServiceErrors` добавлено распознавание специфичных исключений пула Druid (`GetConnectionTimeoutException`, `DataSourceClosedException`, `DataSourceDisableException`) с преобразованием в HTTP `503` без раскрытия внутренних деталей JDBC.

| Параметр `spring.datasource.druid` | Значение | Назначение и влияние на работу приложения |
|---|---|---|
| `initial-size` | `2` | Число физических JDBC-соединений, создаваемых при инициализации пула при первом обращении (миграции Flyway и старт JPA). Устраняет задержку холодного старта первых запросов. |
| `min-idle` | `2` | Минимальное число готовых простаивающих соединений, постоянно поддерживаемых в пуле при малой нагрузке. |
| `max-active` | `20` | Верхний предел одновременно выданных активных соединений. Рассчитан на конкурентную нагрузку до 20 параллельных потоков JMeter без перегрузки `max_connections` PostgreSQL. |
| `max-wait` | `5000` (5 с) | Максимальное время ожидания свободного соединения из пула. По умолчанию в Druid равно `-1` (бесконечное ожидание), поэтому явный лимит 5 с критичен для предсказуемого завершения запроса и быстрого отката MinIO при перегрузке или сбое БД. |
| `connect-timeout` | `3000` (3 с) | Таймаут установления TCP/JDBC-соединения с сервером PostgreSQL. |
| `socket-timeout` | `15000` (15 с) | Максимальное время ожидания ответа сокета при выполнении SQL-запроса; защищает пул от зависших сетевых сеансов. |
| `validation-query` | `SELECT 1` | Лёгкий проверочный запрос для определения работоспособности соединения перед выдачей и в фоновом режиме. |
| `validation-query-timeout` | `2` (2 с) | Ограничение времени выполнения `SELECT 1`, позволяющее быстро отбраковать разорванное соединение. |
| `test-on-borrow` | `true` | Проверка соединения перед выдачей потоку бизнес-логики. Гарантирует, что при внезапной остановке PostgreSQL пул не выдаст «мёртвый» сокет в середину двухфазного коммита. |
| `test-while-idle` | `true` | Фоновая проверка простаивающих соединений потоком вытеснения, если соединение не использовалось дольше периода проверки. |
| `test-on-return` | `false` | Отключение лишнего `SELECT 1` при возврате соединения в пул для снижения накладных расходов на коротких транзакциях. |
| `keep-alive` | `true` | Периодическая проверка живучести соединений в пределах `min-idle`, предотвращающая их тихое закрытие со стороны ОС или межсетевого экрана. |
| `time-between-eviction-runs-millis` | `60000` (1 мин) | Интервал запуска фонового потока `DestroyConnectionThread`, закрывающего избыточные простаивающие соединения и проверяющего `keep-alive`. |
| `min-evictable-idle-time-millis` | `300000` (5 мин) | Минимальное время простоя соединения сверх `min-idle`, после которого оно может быть закрыто пулом. |
| `max-evictable-idle-time-millis` | `900000` (15 мин) | Предельное время простоя любого соединения до принудительного переоткрытия. |
| `pool-prepared-statements` | `false` | Отключение клиентского пула `PSCache` внутри Druid: драйвер PostgreSQL (`pgjdbc`) самостоятельно кэширует серверные `PreparedStatement` на уровне соединения (`prepareThreshold`). |
| `connection-error-retry-attempts` | `0` | Отказ от лишних синхронных повторов при недоступной СУБД, чтобы координатор 2PC немедленно переходил к фазе отката в MinIO. |
| `time-between-connect-error-millis` | `2000` (2 с) | Пауза между фоновыми попытками потока `CreateConnectionThread` восстановить связь с СУБД после аварии. |
| `fail-fast` | `true` | Мгновенный выброс исключения при вызове `getConnection()`, пока СУБД числится недоступной, с автоматическим сбросом флага ошибки и восстановлением работы без перезапуска приложения сразу после подъёма PostgreSQL. |

## 3. Кэширование второго уровня Infinispan и AOP-логирование статистики

В качестве провайдера L2 JPA Cache подключён модуль `org.infinispan:infinispan-hibernate-cache-v62` (`15.2.1.Final`), совместимый с Hibernate ORM `6.6.15.Final`. Конфигурация разделена на свойства JPA/Hibernate в `application.yml` и параметры контейнера `RouteLabCacheManager` в `src/main/resources/infinispan.xml`.

| Параметр конфигурации L2-кэша | Значение | Влияние на уровень хранения и согласованность данных |
|---|---|---|
| `jakarta.persistence.sharedCache.mode` | `ENABLE_SELECTIVE` | В памяти L2-кэша размещаются **только** сущности с явной аннотацией `@Cacheable` (`Route`, `Coordinates`, `Location`). Служебная однострочная таблица `State` (`SELECT ... FOR UPDATE`), журнал `ImportRecord` и таблица аккаунтов `Account` гарантированно не попадают в кэш, поэтому глобальная пессимистическая блокировка записи всегда обращается напрямую к PostgreSQL. |
| `hibernate.cache.region.factory_class` | `InfinispanRegionFactory` | Инициализирует встроенный (embedded) контейнер Infinispan внутри JVM приложения и связывает жизненный цикл регионов кэша с `SessionFactory` Hibernate. |
| `CacheConcurrencyStrategy` (`@Cache`) | `READ_WRITE` | При изменении или удалении сущности до `COMMIT` транзакции БД регион Infinispan помечает ключ мягкой блокировкой (`SoftLock`). Параллельные читатели в окне между `COMMIT` в PostgreSQL и `afterTransactionCompletion` видят `SoftLock`, трактуют его как промах (`cache miss`) и читают актуальную строку из БД вместо устаревшей версии из памяти. |
| Тип кэша `<local-cache>` | `routes`, `coordinates`, `locations` | Выделяет независимые именованные регионы хранения внутри JVM без сетевого транспорта JGroups. Изоляция регионов не позволяет массовому импорту маршрутов вытеснить из памяти часто переиспользуемые справочники локаций и координат. |
| `<encoding media-type="..."/>` | `application/x-java-object` | Хранит состояния сущностей (`CacheEntry` Hibernate) в виде обычных десериализованных Java-объектов по ссылкам без затрат CPU и памяти на бинарную сериализацию/маршалинг при каждом чтении. |
| `<memory storage="HEAP"/>` | `HEAP` | Размещает контейнеры данных непосредственно в управляемой куче JVM (в отличие от `OFF_HEAP` в нативной памяти), минимизируя задержку точечного чтения по первичному ключу (`findById` и ленивые связи `@ManyToOne`). |
| `<memory max-count="..." when-full="REMOVE"/>` | `routes: 2000`, `coordinates: 1000`, `locations: 1000` | Жёстко ограничивает ёмкость каждого региона по числу записей в ОЗУ. При заполнении контейнера политика `REMOVE` синхронно вытесняет наименее востребованные записи по алгоритму TinyLFU (без сброса на диск / passivation), защищая JVM от `OutOfMemoryError`. |
| `<expiration lifespan="..." max-idle="..." interval="15000"/>` | `routes`: `300 с / 120 с`; справочники: `600 с / 300 с` | Определяет временные границы хранения: `lifespan` задаёт предельное время жизни записи с момента помещения в регион, `max-idle` удаляет невостребованные записи при отсутствии обращений, а `interval=15000` запускает фоновую очистку истёкших ключей каждые 15 секунд. Справочникам задано удвоенное время удержания, так как на них ссылаются многие маршруты. |
| `<locking isolation="READ_COMMITTED" concurrency-level="32" acquire-timeout="10000"/>` | `READ_COMMITTED` | Настраивает сегментированный пул неблокирующих/коротких блокировок контейнера памяти Infinispan для параллельных потоков чтения и обновления записей кэша без взаимной блокировки при конкурентных запросах. |
| `hibernate.generate_statistics` и `hibernate.session.events.log` | `true` / `false` | Включает сбор точных счётчиков `secondLevelCacheHitCount`, `secondLevelCacheMissCount` и `secondLevelCachePutCount` внутри `SessionFactory`, но отключает безусловный вывод метрик каждой сессии встроенным слушателем Hibernate, передавая управление логированием исключительно AOP-аспекту. |

Для управления логированием статистики без перезапуска приложения реализованы сервис `L2CacheStatsService`, контроллер `CacheController` (`GET /api/cache/logging`, `PUT /api/cache/logging`) и Spring AOP-аспект `L2CacheLoggingAspect`:

- Аспект помечен `@Order(Ordered.HIGHEST_PRECEDENCE)` и перехватывает публичные методы `RouteService`, `ReferenceService`, `OperationService` и `ImportService` снаружи транзакционного прокси `@Transactional`. Благодаря этому снимок счётчиков `after` снимается **после** фиксации транзакции, корректно учитывая `puts` стратегии `READ_WRITE`.
- При выключенном флаге аспект сразу вызывает `joinPoint.proceed()` без записи в лог. При включённом флаге фиксируется как суммарная статистика с момента старта, так и дельта конкретного вызова, например:
  `L2 JPA Cache [RouteService.get]: cache hits=3 (+3), cache misses=3 (+0), puts=3 (+0)`.

## 4. Файловое хранилище MinIO и двухфазный коммит (2PC)

Поскольку S3-совместимое хранилище MinIO не поддерживает XA-транзакции, атомарность сохранения объектов в PostgreSQL и исходного JSON-файла в бакете `route-imports` реализована собственным координатором двухфазного коммита `TwoPhaseCommitCoordinator` на уровне бизнес-логики приложения (`ImportService.executeTwoPhaseImport`).

![Последовательность двухфазного коммита при импорте маршрутов](screens/lab3-2pc-flow.png)

_Рисунок 1 — Протокол двухфазного коммита (2PC) между MinIO и PostgreSQL._

Протокол выполняется для каждой прошедшей синтаксическую и доменную валидацию операции импорта с уникальным идентификатором транзакции `txId` (`UUID`):

1. **Фаза 1a** (`StorageParticipant.prepare`) — клиент `MinioImportStorage` проверяет наличие бакета `route-imports`, загружает байты файла во временный ключ `staging/<txId>.json` и подтверждает запись вызовом `statObject`. Сетевой обмен с S3 выполняется до открытия транзакции БД и не удерживает соединения из пула Druid.
2. **Фаза 1b** (`DatabaseParticipant.prepare`) — программно открывается транзакция PostgreSQL (`PROPAGATION_REQUIRES_NEW`, `ISOLATION_READ_COMMITTED`), вызывается `WriteCoordinator.changed()` (`SELECT ... FROM rl_state WHERE id = 1 FOR UPDATE`), проверяются программные ограничения уникальности `UniquenessRules`, сохраняются координаты, локации, маршруты и строка `ImportRecord(SUCCESS, fileName, "imports/<txId>.json")` с принудительным вызовом `saveAndFlush()`. На этом этапе все SQL-команды и ограничения `CHECK` уже проверены СУБД, но транзакция остаётся незафиксированной.
3. **Фаза 2** (`Commit`) — если оба участника успешно подготовлены и между ними не возникло ошибки бизнес-логики, `StorageParticipant.commit` атомарно копирует объект на стороне MinIO из `staging/<txId>.json` в постоянный ключ `imports/<txId>.json` и удаляет `staging`-объект, после чего `DatabaseParticipant.commit` фиксирует транзакцию PostgreSQL (`transactions.commit(txStatus)`).
4. **Фаза отката и компенсации** (`Rollback`) — любое исключение на Фазе 1, между запросами к источникам данных или на Фазе 2 запускает обратный обход участников: незавершённая транзакция PostgreSQL откатывается (`transactions.rollback(txStatus)`), а `StorageParticipant.rollback` удаляет `staging/<txId>.json` (и компенсирующе удаляет `imports/<txId>.json`, если сбой произошёл после промоушена объекта в S3 перед завершением `COMMIT` в БД). После отката основная операция записывает строку `FAILED` (`file_key = NULL`) в отдельной транзакции `REQUIRES_NEW` (если СУБД доступна). Дополнительно при старте приложения компонент `StagingCleanupInitializer` очищает префикс `staging/` на случай аварийного завершения процесса JVM (`SIGKILL`).

На уровне схемы БД миграция `V4__add_import_file_columns.sql` добавляет ограничение `rl_import_file_chk`: непустой `file_key` допустим только при `status = 'SUCCESS'` и заполненном `file_name`, что исключает появление битых ссылок на скачивание у неуспешных операций.

Результаты натурных испытаний трёх аварийных сценариев на живых процессах PostgreSQL 17.4 и MinIO `RELEASE.2025-09-07T16-13-09Z`:

| Аварийный сценарий | Условия проверки на стенде | Наблюдаемый результат |
|---|---|---|
| 1. Отказ файлового хранилища (БД продолжает работать) | Процесс `minio.exe` остановлен, PostgreSQL и Spring Boot работают, отправлен `POST /routes/api/imports` с валидным файлом. | За 2 с получен ответ `503` (`«Файловое хранилище временно недоступно»`). В `rl_route` добавлено `0` записей; в `rl_import` сохранена запись `FAILED` с `file_key = NULL`. После запуска MinIO следующий импорт завершился с `201` без перезапуска приложения. |
| 2. Отказ БД (файловое хранилище продолжает работать) | Кластер PostgreSQL остановлен (`pg_ctl stop -m fast`), MinIO и Spring Boot работают, отправлен валидный файл импорта. | Фаза 1a записала `staging/<txId>.json` в MinIO; Фаза 1b получила отказ пула Druid; координатор 2PC выполнил `storage.rollback()` и удалил `staging`-файл. Клиент получил `503` (`«Нет соединения с базой данных. Повторите запрос позже.»`), в бакете MinIO осталось `0` новых объектов. После `pg_ctl start` пул Druid автоматически восстановил соединения. |
| 3. Ошибка в бизнес-логике сервера между запросами в разные источники данных | Оба сервиса работают; проверены точки выброса `IllegalStateException` `AFTER_DB_PREPARE` (после `PUT staging` в MinIO и `INSERT + flush` в PostgreSQL) и `AFTER_STORAGE_COMMIT` (после `COPY` в `imports/` перед `COMMIT` БД). | В обоих режимах клиент получил `500` (`«Ошибка сервера. Повторите запрос позже.»`). Сброшенные в буфер СУБД маршруты полностью откатились (`count(rl_route)` не изменился), объекты из `staging/` и `imports/` удалены из MinIO (`0` утечек), в `rl_import` зафиксирована строка `FAILED`. |

## 5. Параллельные запросы пользователей и нагрузочное тестирование JMeter

При одновременной работе нескольких пользователей в распределённой системе возникают следующие характерные конкурентные ситуации, учтённые в архитектуре приложения:

1. **Одновременный импорт файлов с совпадающими названиями маршрутов, локаций или координатами** (в том числе загрузка идентичного файла несколькими пользователями одновременно). Поскольку ограничения уникальности проверяются программно в `UniquenessRules` без `UNIQUE`-индексов в схеме БД, параллельная проверка без синхронизации привела бы к аномалии несогласованной записи (write skew) и появлению дубликатов, а также к сохранению лишних файлов в MinIO. В нашей реализации потоки параллельно загружают свои файлы в независимые ключи `staging/<uuid>.json`, после чего на Фазе 1b сериализуются на `SELECT ... FROM rl_state WHERE id = 1 FOR UPDATE` (`WriteCoordinator`). Первый поток проходит проверку, переносит файл в `imports/` и фиксирует БД (`201 Created`); остальные потоки сразу после освобождения блокировки на уровне `READ COMMITTED` видят зафиксированные данные, получают `409 Conflict`, откатывают транзакцию БД и удаляют свои `staging/<uuid>.json` из MinIO.
2. **Конкуренция медленных загрузок файлов с обычными CRUD-запросами за пул соединений БД и глобальную блокировку**. Если захватывать соединение Druid и блокировку `rl_state` до передачи файла по сети в S3, параллельные импорты исчерпают `max-active` пула и заблокируют редактирование маршрутов. Вынесение загрузки `staging/` в MinIO перед открытием транзакции БД сокращает время удержания соединения Druid и блокировки `rl_state` до нескольких миллисекунд локальных SQL-операций и серверного `CopyObject`.
3. **Конкурентное изменение и удаление одного маршрута** (`PUT/PUT`, `DELETE/DELETE`, `PUT/DELETE`) **при включённом L2-кэше Infinispan**. Два пользователя открывают одну карточку (версия `v`) и одновременно отправляют модифицирующие запросы. После сериализации через `WriteCoordinator` первый запрос обновляет версию до `v + 1` (либо удаляет маршрут) и на этапе `flush()` устанавливает `SoftLock` в регионе `routes` Infinispan. Второй поток при проверке `Checks.version` гарантированно получает актуальное состояние (даже если проснулся до завершения `afterTransactionCompletion` первого потока) и завершается с `409 Conflict` или `404 Not Found` без перезаписи чужих изменений и без рассинхронизации L2-кэша с БД.
4. **Параллельное чтение страниц реестра во время массового импорта**. Методы `RouteService.list`, `RouteService.get`, `OperationService.between`, `OperationService.contains` и подсчёта использования справочников выполняются в `REPEATABLE READ`, поэтому пара запросов `COUNT(*)` и выборка страницы видят единый согласованный снимок PostgreSQL, а повторные обращения по ID обслуживаются из регионов Infinispan.
5. **Параллельное скачивание файлов и просмотр истории разными ролями**. Скачивание `GET /api/imports/{id}/file` не захватывает блокировку записи `rl_state`, проверяет принадлежность записи текущему пользователю или наличие роли `ROLE_ADMIN` и потоково читает неизменяемый объект `imports/<uuid>.json` из MinIO.

![Вкладка импорта со скачиванием файла и включённым логом L2-кэша (пользователь)](screens/lab3-import-user.png)

_Рисунок 2 — История импорта обычного пользователя: скачивание файла из MinIO и индикатор L2-кэша._

![История импорта всех пользователей в учётной записи администратора](screens/lab3-import-admin.png)

_Рисунок 3 — История импорта администратора после параллельных нагрузочных сценариев._

Сводка экспериментальной проверки на стенде (JDK 21.0.10, Spring Boot 3.5.0, Alibaba Druid 1.2.24, Infinispan 15.2.1.Final, PostgreSQL 17.4, MinIO `RELEASE.2025-09-07T16-13-09Z`, Apache JMeter 5.6.3):

| Проверка | Результат |
|---|---|
| Сборка и тесты `mvn clean verify` | 69 тестов, 0 ошибок (конфигурация Druid, SQLState, L2 Infinispan + AOP, S3-клиент MinIO, все стадии 2PC, стартовые администраторы, все 9 JSON-наборов `samples/imports/` и веб-слой). |
| `python jmeter/concurrency_check.py` | 27/27 проверок `ALL OK`: гонки уникальности и идентичных импортов с проверкой файла победителя в MinIO, гонки двух администраторов, скачивание файлов, запрет чужих файлов (`404`), защита `PUT /cache/logging` ролью `ADMIN` (`403`), рост `cache hits` L2-кэша. |
| Apache JMeter (`routes-concurrency.jmx`), 10 пользователей | 226 сэмплов, 0 ошибок (`67.1 req/s`, среднее время ответа `74 мс`, включая параллельное скачивание файлов из MinIO и проверку `404` для откатившихся импортов). Протокол: `jmeter/results/lab3-10.jtl`. |
| Apache JMeter (`routes-concurrency.jmx`), 20 пользователей | 376 сэмплов, 0 ошибок (`107.5 req/s`, среднее время ответа `84 мс`). Протокол: `jmeter/results/lab3-20.jtl`. |
| Сверка согласованности PostgreSQL и MinIO после нагрузки | В `rl_import` со статусом `SUCCESS` — `50` записей, со статусом `FAILED` и непустым `file_key` — `0`; в бакете MinIO `imports/` — ровно `50` объектов, в `staging/` — `0` объектов. |
| Проверка готовых JSON-наборов (`samples/imports/01..09`) и UI в Chromium | Все 5 валидных JSON-файлов (`34` маршрута суммарно) загружаются и побайтово скачиваются из MinIO; 2 файла конфликтов уникальности дают атомарный откат `409`; 2 файла ошибок валидации/синтаксиса отклоняются с `400`; проверено переключение AOP-логирования L2-кэша в браузере. |

## 6. UML-диаграммы пакетов и классов

Архитектура приложения разделена на изолированные пакеты веб-слоя (`api`), безопасности (`security`), управления L2-кэшем и AOP (`cache`), бизнес-логики и координации двухфазного коммита (`service`), интеграции с S3-хранилищем (`storage`), доступа к данным (`repository`), доменной модели (`model`), DTO (`dto`), конфигурации инфраструктуры (`config`), обработки ошибок (`error`) и валидации (`validation`).

![UML-диаграмма пакетов разработанного приложения](screens/lab3-uml-packages.png)

_Рисунок 4 — UML-диаграмма пакетов приложения ИС «Маршруты»._

```mermaid
flowchart TB
    API["ru.itmo.routes.api"] --> SEC["ru.itmo.routes.security"]
    API --> CACHE["ru.itmo.routes.cache"]
    API --> SRV["ru.itmo.routes.service"]
    API --> DTO["ru.itmo.routes.dto"]
    CACHE -. "@Around AOP" .-> SRV
    SRV --> STG["ru.itmo.routes.storage"]
    SRV --> REP["ru.itmo.routes.repository"]
    SRV --> ERR["ru.itmo.routes.error / validation"]
    REP --> MDL["ru.itmo.routes.model"]
    CFG["ru.itmo.routes.config"] --> EXT["Druid / Infinispan / MinIO / PostgreSQL"]
    STG --> EXT
    REP --> EXT
```

На диаграмме классов ниже отражены ключевые компоненты лабораторной работы № 3: контроллеры импорта и кэша, сервис и AOP-аспект логирования статистики L2 JPA Cache, сервис импорта с координатором и интерфейсом участников двухфазного коммита, хранилище MinIO, конфигурационные классы Druid и MinIO, а также кэшируемые в Infinispan сущности предметной области и исключённые из кэша таблицы состояния и истории.

![UML-диаграмма классов разработанного приложения](screens/lab3-uml-classes.png)

_Рисунок 5 — UML-диаграмма классов подсистем пула соединений, L2-кэша, MinIO и двухфазного коммита._

```mermaid
classDiagram
    class ImportController {
        +history(current, before) List~ImportView~
        +upload(file, current) ResponseEntity~ImportView~
        +download(id, current) ResponseEntity~byte[]~
    }
    class CacheController {
        +status() CacheStatsView
        +update(input) CacheStatsView
    }
    class L2CacheLoggingAspect {
        +logCacheStatistics(joinPoint) Object
    }
    class L2CacheStatsService {
        +isLoggingEnabled() boolean
        +setLoggingEnabled(enabled) CacheStatsView
        +snapshot() Snapshot
        +status() CacheStatsView
    }
    class ImportService {
        +run(username, fileName, content) ImportView
        +history(username, all, before) List~ImportView~
        +download(id, username, all) StoredFile
    }
    class TwoPhaseCommitCoordinator {
        +execute(participants, afterAllPrepared) void
    }
    class TwoPhaseParticipant {
        <<interface>>
        +name() String
        +prepare() void
        +commit() void
        +rollback() void
    }
    class ImportStorage {
        <<interface>>
        +prepare(stagingKey, content, fileName) void
        +commit(stagingKey, finalKey) void
        +rollback(stagingKey, finalKey) void
        +load(key, fileName) StoredFile
        +cleanupStaging() int
    }
    class MinioImportStorage
    class DataSourceConfig {
        +dataSource(properties) DruidDataSource
    }
    class Route {
        <<@Cacheable routes>>
    }
    class Coordinates {
        <<@Cacheable coordinates>>
    }
    class Location {
        <<@Cacheable locations>>
    }
    class ImportRecord
    class State

    ImportController --> ImportService
    CacheController --> L2CacheStatsService
    L2CacheLoggingAspect --> L2CacheStatsService
    ImportService --> TwoPhaseCommitCoordinator
    TwoPhaseCommitCoordinator ..> TwoPhaseParticipant
    ImportService --> ImportStorage
    MinioImportStorage ..|> ImportStorage
    ImportService ..> ImportRecord
    ImportService ..> Route
    Route --> Coordinates
    Route --> Location
```

## 7. Исходный код системы и порядок запуска/остановки окружения

Репозиторий с полным исходным кодом проекта: [https://github.com/Mafteroid0/IS-LAB-1](https://github.com/Mafteroid0/IS-LAB-1).

Ключевые файлы, добавленные и обновлённые в рамках лабораторной работы № 3:

- `src/main/java/ru/itmo/routes/config/DataSourceConfig.java` и `src/main/resources/application.yml` — конфигурация пула соединений `DruidDataSource`, JPA/Hibernate и MinIO;
- `src/main/resources/infinispan.xml` — конфигурация контейнера и локальных регионов L2-кэша Infinispan (`routes`, `coordinates`, `locations`);
- `src/main/java/ru/itmo/routes/cache/L2CacheLoggingAspect.java`, `L2CacheStatsService.java` и `src/main/java/ru/itmo/routes/api/CacheController.java` — управление и AOP-перехват логирования `cache hits` / `cache misses`;
- `src/main/java/ru/itmo/routes/service/TwoPhaseCommitCoordinator.java`, `TwoPhaseParticipant.java`, `ImportFaultSettings.java`, `ImportService.java` — координатор двухфазного коммита на уровне бизнес-логики;
- `src/main/java/ru/itmo/routes/storage/ImportStorage.java`, `MinioImportStorage.java`, `StagingCleanupInitializer.java` и `src/main/java/ru/itmo/routes/config/MinioConfig.java` — двухфазная работа с объектами в MinIO и очистка незавершённых `staging/` объектов;
- `src/main/resources/db/migration/V4__add_import_file_columns.sql` — расширение таблицы `rl_import` метаданными файла и ограничением целостности `rl_import_file_chk`;
- `src/main/resources/static/index.html`, `app.js`, `api.js`, `styles.css` — скачивание файлов из истории импорта и переключатель логирования статистики L2-кэша;
- `Dockerfile`, `docker-compose.yml` и `AdminBootstrapInitializer.java` — полный контейнеризованный стенд (`postgres`, `minio`, `app`) с преднастроенным окружением и профилем `test` (`jmeter`);
- `samples/imports/` и `jmeter/run-load-test.ps1` — готовый набор из 9 демонстрационных JSON-файлов для всех штатных и аварийных сценариев защиты и скрипт автоматического прогона нагрузочных тестов.

Фрагмент координатора двухфазного коммита (`TwoPhaseCommitCoordinator.java`):

```java
public void execute(List<TwoPhaseParticipant> participants, Runnable afterAllPrepared) {
    int touchedOnPrepare = 0;
    try {
        for (TwoPhaseParticipant participant : participants) {
            touchedOnPrepare++;
            participant.prepare();
        }
        if (afterAllPrepared != null) {
            afterAllPrepared.run();
        }
    } catch (Throwable failure) {
        rollback(participants, touchedOnPrepare - 1);
        throw failure;
    }

    try {
        for (TwoPhaseParticipant participant : participants) {
            participant.commit();
        }
    } catch (Throwable failure) {
        rollback(participants, participants.size() - 1);
        throw failure;
    }
}
```

Фрагмент AOP-аспекта логирования статистики L2 JPA Cache (`L2CacheLoggingAspect.java`):

```java
@Around("execution(public * ru.itmo.routes.service.RouteService.*(..))"
        + " || execution(public * ru.itmo.routes.service.ReferenceService.*(..))"
        + " || execution(public * ru.itmo.routes.service.OperationService.*(..))"
        + " || execution(public * ru.itmo.routes.service.ImportService.*(..))")
public Object logCacheStatistics(ProceedingJoinPoint joinPoint) throws Throwable {
    if (!cacheStats.isLoggingEnabled()) {
        return joinPoint.proceed();
    }
    Snapshot before = cacheStats.snapshot();
    try {
        return joinPoint.proceed();
    } finally {
        Snapshot after = cacheStats.snapshot();
        LOG.info("L2 JPA Cache [{}.{}]: cache hits={} (+{}), cache misses={} (+{}), puts={} (+{})",
                joinPoint.getSignature().getDeclaringType().getSimpleName(),
                joinPoint.getSignature().getName(),
                after.hits(), Math.max(0L, after.hits() - before.hits()),
                after.misses(), Math.max(0L, after.misses() - before.misses()),
                after.puts(), Math.max(0L, after.puts() - before.puts()));
    }
}
```

Запуск полного стенда, прогон нагрузочного сценария JMeter и полная остановка всех компонентов окружения после демонстрации:

```powershell
# Подъём PostgreSQL 17, MinIO и приложения со всеми переменными окружения:
docker compose up -d --build

# Запуск сценария Apache JMeter (20 пользователей) и API-проверок внутри сети стенда:
$env:JMETER_USERS = '20'; docker compose --profile test run --rm jmeter; Remove-Item Env:JMETER_USERS

# Либо локальный прогон с хоста Windows (автоматически скачивает JMeter 5.6.3 при отсутствии в PATH):
.\jmeter\run-load-test.ps1 -Users 20

# Полная остановка приложения и всех элементов окружения после демонстрации:
docker compose down
```

## 8. Выводы по работе

В ходе выполнения лабораторной работы № 3 информационная система управления маршрутами переведена на пул соединений **Alibaba Druid**, оснащена кэшем второго уровня **Infinispan** с управляемым через **Spring AOP** логированием статистики и интегрирована с файловым хранилищем **MinIO** посредством собственного координатора **двухфазного коммита (2PC)**.

Экспериментальная проверка подтвердила три ключевых архитектурных свойства разработанного решения:

1. Настройка конечных таймаутов ожидания (`max-wait=5000`), проверки соединений при выдаче (`test-on-borrow=true`) и быстрого отказа с фоновым переподключением (`fail-fast=true`) в пуле Druid позволяет системе оперативно распознавать отказ СУБД для своевременного отката внешних ресурсов и автоматически восстанавливать работоспособность после перезапуска PostgreSQL без перезапуска приложения.
2. Выборочное кэширование второго уровня (`ENABLE_SELECTIVE`) в сочетании со стратегией `READ_WRITE` и разделением регионов хранения Infinispan (`routes`, `coordinates`, `locations`) устраняет повторные SQL-запросы при чтении карточек маршрутов и связанных справочников, сохраняя строгую корректность пессимистической сериализации на исключённой из кэша таблице `rl_state`. Оборачивание транзакционных прокси аспектом с высшим приоритетом (`Ordered.HIGHEST_PRECEDENCE`) обеспечивает точный учёт попаданий, промахов и пост-транзакционных записей в L2-кэш без накладных расходов при отключённом логировании.
3. Двухфазная схема сохранения файлов (`staging/<txId>.json` -> `imports/<txId>.json`) с выносом сетевой загрузки S3 перед захватом блокировки БД и компенсирующим откатом сохраняет полную атомарность между PostgreSQL и MinIO как при отказах любого из хранилищ и сбоях бизнес-логики между запросами, так и при параллельной работе 20 пользователей в Apache JMeter (0 ошибок, 100%-е совпадение зафиксированных записей истории БД и объектов в бакете MinIO).
