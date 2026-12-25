# Защита распределённой транзакции

Все действия выполняются на отдельной лабораторной БД и бакете с остановкой сервисов через Docker Compose. Для нативного SeaweedFS и PostgreSQL можно использовать команды запуска и остановки этих процессов из [SETUP.md](SETUP.md).

## Подготовка стенда

1. Запустите PostgreSQL и S3, примените актуальную схему БД, соберите WAR и RAR по инструкции из [SETUP.md](SETUP.md).
2. Перед запуском WildFly, вместе с остальными переменными окружения, задайте режим демонстрации:

   ```bash
   export IS1_IMPORT_DEMO_DIR="$PWD/2pc-demo.local"
   mkdir -p "$IS1_IMPORT_DEMO_DIR"
   chmod 700 "$IS1_IMPORT_DEMO_DIR"
   export IS1_IMPORT_DEMO_RECOVERY_SECONDS=20
   ```

   Без первой переменной демонстрационные команды выключены. Каталог должен быть доступен только оператору стенда. В обычном режиме таймер ждёт 300 секунд до начала очистки неопределённой подготовки, затем проверяет журнал каждые 15 секунд. В режиме демонстрации интервал ожидания сокращён до 20 секунд.
3. Откройте второй терминал с журналом WildFly:

   ```bash
   tail -n 0 -f "$WILDFLY_HOME/standalone/log/server.log" | grep -E 'IMPORT \||2PC|S3 \|'
   ```

4. Войдите в приложение. Для команд HTTP ниже используйте JWT пользователя в переменной `IS1_TEST_OWNER_TOKEN`. Перед каждым сценарием берите отдельный корректный JSON с уникальными значениями имени и локации. Удобно приготовить файлы заранее:

   ```bash
   python3 - <<'PY'
   import json, secrets
   from pathlib import Path
   for label in ('control', 's3-down', 'db-down', 'runtime'):
       suffix = secrets.token_hex(5)
       data = [
           {'name': f'demo-{label}-{suffix}-{i}', 'coordinates': {'x': '45', 'y': '1'},
            'location': {'x': str(int(suffix, 16)), 'y': str(i), 'z': '1'},
            'height': '170', 'hairColor': 'BLACK'}
           for i in (1, 2)
       ]
       Path(f'{label}.json').write_text(json.dumps(data))
   PY
   ```

Установите функции для проверки в терминале, из которого будете выполнять команды. Для S3 используйте переменные с локальными учётными данными из SETUP.md.

```bash
api=http://localhost:8080/is1/api
upload() {
  curl -sS -w '\nHTTP %{http_code}\n' \
    -H "Authorization: Bearer $IS1_TEST_OWNER_TOKEN" \
    -F "file=@$1" "$api/persons/import"
}
db() {
  docker compose exec -T postgres psql -U is1 -d studs -c "$1"
}
counts() {
  db "SELECT (SELECT count(*) FROM person) AS person,
             (SELECT count(*) FROM coordinates) AS coordinates,
             (SELECT count(*) FROM location) AS location,
             (SELECT count(*) FROM person_change) AS changes"
}
s3_status() {
  curl -sS -o /dev/null -w 'HTTP S3 %{http_code}\n' \
    --aws-sigv4 "aws:amz:${AWS_REGION:-us-east-1}:s3" \
    --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
    "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$1"
}
s3_tag() {
  curl -fsS --aws-sigv4 "aws:amz:${AWS_REGION:-us-east-1}:s3" \
    --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
    "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$1?tagging"
}
```

Сначала `upload control.json`. Покажите две строки в списке Person, успешную историю и скачивание исходного файла. Запомните результат `counts`. Во время дальнейших сценариев значения должны оставаться такими же. Ключ контрольного файла можно получить запросом:

```sql
SELECT file_name, status, storage_key FROM import_operation WHERE file_name = 'control.json';
```

## 1. Отказ файлового хранилища при работающей БД

1. Остановите только S3. Запрос к PostgreSQL должен продолжать отвечать.

   ```bash
   docker compose stop -t 2 s3
   db 'SELECT 1'
   upload s3-down.json
   counts
   db "SELECT file_name, status, storage_key FROM import_operation WHERE file_name='s3-down.json'"
   ```

2. Покажите HTTP 503, сообщение об ошибке S3, решение ABORT и прежние количества строк. В истории есть FAILED без ключа файла.
3. В журнале скопируйте UUID-ключ этой попытки `imports/…`. Верните S3 в строй:

   ```bash
   docker compose start s3
   s3_status 'imports/UUID_ПОПЫТКИ'
   db "SELECT storage_key, decision FROM pending_import_file"
   ```

   Несостоявшийся файл должен давать HTTP 404. После очередного прохода восстановления запись ABORT исчезнет. Контрольный файл по-прежнему скачивается.

## 2. Отказ БД после успешной подготовки файла S3

Этот сценарий показывает наиболее важный момент — объект в S3 уже существует, решение COMMIT ещё не принято.

1. В терминале с переменными окружения создайте одноразовую команду паузы и запустите импорт:

   ```bash
   printf '%s\n' pause-after-prepare > "$IS1_IMPORT_DEMO_DIR/next"
   upload db-down.json
   ```

2. В журнале появится строка `2PC DEMO | Пауза после PREPARE S3` с ключом и именем маркера `active-UUID`. Запрос импорта ожидает освобождения маркера до 60 секунд. В другом терминале заранее задайте тот же абсолютный путь `IS1_IMPORT_DEMO_DIR`, переменные S3 и функции `db`, `counts`, `s3_status` из раздела подготовки. Проверьте:

   ```bash
   db 'SELECT storage_key, decision FROM pending_import_file'
   counts
   s3_status 'imports/UUID_ПОПЫТКИ'
   s3_tag 'imports/UUID_ПОПЫТКИ'
   ```

   Журнал БД показывает PREPARING, S3 возвращает 200, строки Person ещё не видны. При запросе S3 `imports/UUID_ПОПЫТКИ?tagging` с AWS-подписью можно прочитать тег `import-state=PREPARED`.
3. Остановите PostgreSQL и освободите только маркер текущего импорта из журнала (подставьте фактический UUID):

   ```bash
   docker compose stop -t 2 postgres
   rm "$IS1_IMPORT_DEMO_DIR/active-UUID_ПОПЫТКИ"
   s3_status 'imports/UUID_ПОПЫТКИ'
   ```

   Дождитесь HTTP 503 в первом терминале. S3 продолжает отвечать 200. В этот момент файл защищён от удаления до выяснения решения координатора. История БД временно недоступна.
4. После ответа API снова запустите PostgreSQL:

   ```bash
   docker compose start postgres
   counts
   db "SELECT file_name,status,storage_key FROM import_operation WHERE file_name='db-down.json'"
   db 'SELECT storage_key,decision FROM pending_import_file'
   ```

   Количества строк прежние, SUCCESS у этого импорта отсутствует. Дождитесь сообщения `2PC | Фаза 2 завершена | решение=ABORT`. При настройке 20 секунд и работающем таймере восстановление обычно завершается за 20–35 секунд, с учётом времени недоступности БД. После этого снова проверьте `s3_status 'imports/UUID_ПОПЫТКИ'` — HTTP 404, а запись координатора удалена. Если БД была недоступна во время записи истории, отдельная запись FAILED может отсутствовать.

## 3. RuntimeException в бизнес-логике при работающих S3 и БД

1. Убедитесь, что оба сервиса запущены. Активируйте одноразовый сбой:

   ```bash
   printf '%s\n' runtime-error > "$IS1_IMPORT_DEMO_DIR/next"
   upload runtime.json
   counts
   db "SELECT file_name,status,storage_key FROM import_operation WHERE file_name='runtime.json'"
   ```

2. В журнале последовательно видны реальная успешная загрузка в S3, демонстрационная RuntimeException до следующего запроса к PostgreSQL, решение ABORT и удаление S3-объекта.
3. API возвращает ошибку, количества строк прежние, история содержит FAILED. По ключу из журнала `s3_status 'imports/UUID_ПОПЫТКИ'` возвращает 404. Команда из файла `next` потребляется один раз, последующий импорт может завершиться успешно.

## Автоматизированная демонстрация

На отдельном стенде с запущенным WildFly и тем же каталогом демонстрации можно выполнить все три сценария одним тестом. Скрипт сам останавливает и снова запускает соответствующие сервисы, сравнивает количества строк, проверяет решение, байты и теги S3. Задайте окружение для БД и S3 (см. SETUP.md):

```bash
export PGHOST=127.0.0.1 PGPORT=55432 PGDATABASE=studs PGUSER=is1 PGPASSWORD=is1pass
python3 -u src/test/check_import_failures.py http://localhost:8080/is1/api \
  "$WILDFLY_HOME/standalone/log/server.log"
```

Нужны `psql`, `pg_isready`, `curl`, Python 3 и JWT в `IS1_TEST_OWNER_TOKEN`. По умолчанию используются команды Docker Compose. Для нативных сервисов укажите `--db-stop`, `--db-start`, `--s3-stop`, `--s3-start` с конкретными командами вашего тестового стенда. Для обычного 300-секундного интервала используйте `--recovery-timeout 340`.

После защиты запустите WildFly без переменных `IS1_IMPORT_DEMO_DIR` и `IS1_IMPORT_DEMO_RECOVERY_SECONDS`, чтобы вернуть обычный режим.

## Подтверждённые результаты

Проверка выполнена на отдельных нативных процессах PostgreSQL 17.4, SeaweedFS 4.58 и WildFly 31.0.1.Final. Сервисы действительно останавливались и запускались снова.

| Сценарий | Наблюдаемый результат |
| --- | --- |
| Отказ S3 при доступной БД | HTTP 503, журнал зафиксировал ABORT и SocketException на стороне S3, строки четырёх таблиц не увеличились. После запуска хранилища файл отсутствовал и резервирование снято. |
| Отказ PostgreSQL между S3 PREPARE и коммитом БД | HTTP 503, S3 продолжал возвращать байты с тегом PREPARED. После запуска БД таймер завершил ABORT, S3 вернул 404. Контрольный файл остался доступен. |
| RuntimeException между действиями участников | HTTP 400, журнал показал успешный PUT, RuntimeException и ABORT. Число строк не увеличилось, S3 вернул 404. |
| Последующий нормальный импорт | HTTP 200, две записи зафиксированы, скачанные байты совпали с исходными. |

Полный прогон 247 Java-тестов с PostgreSQL прошёл без пропусков. Ещё четыре целевых теста сетевых RuntimeException при работе с S3 прошли отдельно. Повторно проверены L2-кэш, CDI, загрузка и скачивание файлов, 2PC, а также JMeter (2112 шагов, 0 ошибок). После снятия приложения и адаптера с развёртывания в БД осталось 0 сессий HikariCP.
