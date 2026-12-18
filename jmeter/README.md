# Проверка конкурентных операций в Apache JMeter

План `routes-concurrency.jmx` использует HTTP Request, Cookie Manager, Synchronizing Timer и встроенный в JMeter Groovy. Проверено на Apache JMeter 5.6.3. Используйте отдельную тестовую базу (например, стенд из `docker-compose.yml`): план регистрирует пользователей, создаёт и удаляет маршруты, загружает и скачивает файлы импорта из MinIO, а часть тестовых данных и история остаются в БД.

## Способ 1. Запуск в Docker Compose одной командой (без установки JMeter на хост)

Если стенд поднят командой `docker compose up -d --build`, запустите нагрузочный профиль `test`:

```powershell
# 10 параллельных пользователей CRUD/импорта + check_results.py + concurrency_check.py:
docker compose --profile test run --rm jmeter

# 20 параллельных пользователей:
$env:JMETER_USERS = '20'
docker compose --profile test run --rm jmeter
Remove-Item Env:JMETER_USERS
```

Протокол `run.jtl` и интерактивный HTML-отчёт сохраняются на хост в `target/jmeter-docker/report/index.html`.

## Способ 2. Локальный запуск на Windows из корня проекта

Скрипт `run-load-test.ps1` использует установленный `jmeter.bat` из `PATH` или `JMETER_HOME`, а если JMeter не установлен — автоматически скачивает Apache JMeter 5.6.3 в `.tools/apache-jmeter-5.6.3`, запускает план, проверяет JTL через `check_results.py` и выполняет `concurrency_check.py`:

```powershell
.\jmeter\run-load-test.ps1 -Users 10
.\jmeter\run-load-test.ps1 -Users 20
```

Либо напрямую через CLI JMeter:

```powershell
jmeter -n -t jmeter/routes-concurrency.jmx -l target/lab3.jtl -j target/lab3-jmeter.log -Jhost=localhost -Jport=8080 -Jusers=10 -e -o target/jmeter-report
python jmeter/check_results.py target/lab3.jtl
```

Для каждого прямого запуска указывайте новый путь к JTL и новый либо пустой каталог HTML-отчёта (`target/jmeter-report/index.html`). В GUI можно открыть `routes-concurrency.jmx` и нажать Start. Параметры настраиваются через `-Jhost`, `-Jport`, `-Jusers` (от 2 до 100) и необязательный `-Jrun` (уникальный для БД токен из 1–20 латинских букв или цифр; по умолчанию генерируется заново). Путь приложения в плане — `/routes`.

## Состав проверок сценария

Группы запускаются последовательно. Внутри группы каждый поток регистрирует отдельного пользователя и получает собственный cookie. Группу CRUD и импорта выполняют `USERS` потоков (10 по умолчанию). В гонках участвуют 8 потоков, в смешанной гонке PUT/DELETE — 2. Таймер перед каждым конфликтующим действием синхронно выпускает потоки.

| Группа | Проверки |
|---|---|
| CRUD, импорт, MinIO и история | Создание, редактирование и удаление маршрутов. Согласованность `total` и последней страницы (`REPEATABLE READ`). Параллельный multipart-импорт трёх записей в PostgreSQL и MinIO (2PC). Дубликат во второй записи отклоняется (`409`), созданные первой записью маршрут, координаты, локация и файл откатываются. История содержит флаг `fileAvailable` и счётчик только у успешной операции. Каждый поток скачивает свой сохранённый JSON из MinIO (`GET /api/imports/{id}/file` -> `200`, точное совпадение содержимого) и проверяет отсутствие файла у откатившейся операции (`404`). |
| Гонки уникальности | Один `201` и семь `409` для пары координат, названия локации, названия маршрута и одинакового импортируемого файла (с проверкой `fileAvailable == true` у победителя). Повторное чтение подтверждает ровно один созданный объект каждого вида. |
| Гонки за маршрут | PUT/PUT даёт один `200` и семь `409`, версия увеличивается ровно на один. DELETE/DELETE даёт один `204`, последующий GET — `404`. Смешанная гонка с одинаковой исходной версией даёт PUT `200` + DELETE `409` либо PUT `404` + DELETE `204`. |

Ожидаемые отказы проходят assertions. Команда `check_results.py` проверяет столбец `success` и наличие финального проверочного сэмпла, возвращая ненулевой код при любом сбое.

Сохранённые протоколы прогонов ЛР2 на [10 пользователей](results/lab2-10.jtl) (206 сэмплов) и [20 пользователей](results/lab2-20.jtl) (336 сэмплов), а также расширенных прогонов ЛР3 (с пулом Druid, L2-кэшем Infinispan, двухфазным коммитом и параллельным скачиванием из MinIO) на [10 пользователей](results/lab3-10.jtl) (226 сэмплов) и [20 пользователей](results/lab3-20.jtl) (376 сэмплов) проверяются той же командой `python jmeter/check_results.py ...`.

## Дополнительная проверка API

На стенде из `docker-compose.yml` администраторы `boss` и `labadmin` (пароль `password123`) уже созданы автоматически. При ручном запуске на собственной БД убедитесь, что приложение запущено с `APP_ADMINS=boss,labadmin` и `APP_ADMIN_PASSWORD=password123`.

```powershell
$env:BASE_URL = 'http://localhost:8080/routes/api'
python jmeter/concurrency_check.py
```

Для ручной загрузки через веб-интерфейс используйте готовые JSON-наборы из [samples/imports/](../samples/imports/README.md). Подробный разбор результатов приведён в [отчёте ЛР2](../docs/REPORT.md) и [отчёте ЛР3](../docs/REPORT-LAB3.md).
