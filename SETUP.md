# Развёртывание ИС

## 1. WildFly 31

```bash
curl -LO https://github.com/wildfly/wildfly/releases/download/31.0.1.Final/wildfly-31.0.1.Final.zip
unzip wildfly-31.0.1.Final.zip -d ~/
export WILDFLY_HOME=~/wildfly-31.0.1.Final
```

## 2. JPA и L2-кэш

Приложение использует EclipseLink 4.0.2 и Infinispan из WildFly 31. Для одноузлового
запуска подходит профиль `standalone.xml`. Установите EclipseLink в модуль WildFly:

```bash
MODULE_DIR="$WILDFLY_HOME/modules/system/layers/base/org/eclipse/persistence/main"
curl -fL -o "$MODULE_DIR/eclipselink.jar" \
  https://repo.maven.apache.org/maven2/org/eclipse/persistence/eclipselink/4.0.2/eclipselink-4.0.2.jar
cp wildfly/eclipselink-module.xml "$MODULE_DIR/module.xml"
```

Адаптер EclipseLink для WildFly (`jipijapa-eclipselink-31.0.1.Final.jar`) уже находится в
этом модуле. Настройки хранения и команды переключения логирования приведены в
[отчёте по L2-кэшу](L2Cache.md).

## 3. Драйвер PostgreSQL для JMeter

Приложение получает драйвер из `is1-hikari.rar`. Для JMeter нужен отдельный JAR. Его
можно взять из архива после `gradle war`:

```bash
unzip -j build/libs/is1-hikari.rar 'postgresql-*.jar' -d build/jmeter
```

## 4. Локальная БД

```bash
docker compose up -d
```

Поднимает PostgreSQL с базой `studs` на порту хоста `55432` и применяет `src/main/resources/schema.sql`.
Сервис `s3` поднимает S3-совместимый SeaweedFS 4.58 на `127.0.0.1:9000` и создаёт
приватный бакет `is1-imports`. Объекты хранятся в отдельном Docker-томе.
Если PostgreSQL уже запущен, достаточно `docker compose up -d s3`.

Для запуска без Docker установите [SeaweedFS 4.58](https://github.com/seaweedfs/seaweedfs/releases/tag/4.58), поместите исполняемый файл `weed` в PATH и выполните из корня проекта:

```bash
mkdir -p s3-data.local
AWS_ACCESS_KEY_ID=is1local AWS_SECRET_ACCESS_KEY=is1local-storage-password S3_BUCKET=is1-imports \
  weed mini -dir=./s3-data.local -ip=127.0.0.1 -ip.bind=127.0.0.1 -s3.port=9000
```

Хранилище использует тот же локальный адрес и бакет, что и сервис Compose. Данные этого варианта сохраняются в каталоге `s3-data.local`.

## 5. Datasource и секреты

Перед запуском WildFly задайте параметры подключения и секрет JWT. Ниже используются
учётные данные локальной базы из `docker-compose.yml`.

```bash
export IS1_DB_JDBC_URL=jdbc:postgresql://localhost:55432/studs
export IS1_DB_USER=is1
export IS1_DB_PASSWORD=is1pass
export IS1_JWT_SECRET=$(openssl rand -hex 32)
export IS1_S3_ENDPOINT=http://127.0.0.1:9000
export IS1_S3_BUCKET=is1-imports
export AWS_REGION=us-east-1
export AWS_ACCESS_KEY_ID=is1local
export AWS_SECRET_ACCESS_KEY=is1local-storage-password

$WILDFLY_HOME/bin/standalone.sh
```

Datasource `java:jboss/datasources/Is1HikariDS` регистрируется при развёртывании `is1-hikari.rar`.
Параметры пула описаны в [отчёте](Readme.md).

Указанные ключи предназначены для локального SeaweedFS. При замене ключей передайте одинаковые
`AWS_ACCESS_KEY_ID` и `AWS_SECRET_ACCESS_KEY` Docker Compose и WildFly. Для Amazon S3 уберите
`IS1_S3_ENDPOINT`, задайте имя существующего приватного бакета и его регион. SDK использует
стандартную цепочку учётных данных AWS. Для другого S3-совместимого сервиса задайте его URL
в `IS1_S3_ENDPOINT`. Для MinIO укажите URL его S3 API, а бакет создайте заранее. Приложению нужен
доступ `s3:PutObject`, `s3:GetObject`, `s3:DeleteObject` и `s3:PutObjectTagging` к `imports/*`.
Для физического удаления при откате используйте выделенный приватный бакет без версионирования
и Object Lock, как в локальном развёртывании.

### Транзакция импорта

До обновления приложения повторно примените `src/main/resources/schema.sql`, чтобы создать или
обновить журнал координатора `pending_import_file`. Реализация собственного двухфазного коммита,
поведение при сбоях и сценарии защиты описаны в [TwoPhaseCommit.md](TwoPhaseCommit.md).

### Журнал S3

Откройте журнал WildFly, загрузите файл и нажмите «Скачать» в строке истории импорта.

```bash
tail -n 0 -f "$WILDFLY_HOME/standalone/log/server.log" | grep -E 'IMPORT \||2PC|S3 \|'
```

На уровне `INFO` сообщение «Файл сохранён» подтверждает подготовку файла в S3. «Фаза COMMIT подтверждена» означает установку тега `COMMITTED` после фиксации решения в БД. «Файл прочитан» означает, что приложение получило байты из хранилища. Обе строки содержат бакет, ключ объекта и число байтов. Ключ совпадает с `import_operation.storage_key` и позволяет сопоставить события даже у файлов с одинаковыми именами. Статус обработки самого JSON виден в таблице истории.

На уровне `WARNING` сообщение «Файл отсутствует» соответствует ответу приложения `404`. При сбое записи или чтения приложение возвращает `503`. Журнал указывает операцию и код ответа S3 либо тип ошибки клиента, например `ConnectException`. В сообщения приложения попадают только технические сведения об операции.

## 6. Сборка и деплой

```bash
gradle war
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --command='deploy build/libs/is1-hikari.rar --force'
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --command='deploy build/libs/is1.war --force'
```

Приложение доступно на <http://localhost:8080/is1/>.

## 7. Роли и история импорта

Все зарегистрированные пользователи получают роль `USER` и в истории импорта видят
только свои операции и могут изменять и удалять только свои объекты. Администратор (`ADMIN`) видит
операции всех пользователей и может изменять и удалять любые объекты.
Через API роль не выдаётся — только в БД. Администраторов может быть **сколько угодно**: роль хранится
у каждого пользователя отдельно, никаких ограничений на число администраторов нет. Пользователь должен
сначала зарегистрироваться на сайте. Сервер читает роль из БД при каждом запросе, поэтому изменение действует сразу, без перезапуска
сервера и повторного входа; в уже открытой вкладке кнопки обновятся после обновления страницы.

Подключение к БД: локально `docker exec -it is1-postgres psql -U is1 -d studs`, на кафедральном сервере
`psql -h pg -U s467604 -d studs`.

```sql
-- назначить администратора (можно повторить для любого числа пользователей)
UPDATE app_user SET role = 'ADMIN' WHERE username = 'имя_пользователя';

-- назначить сразу нескольких
UPDATE app_user SET role = 'ADMIN' WHERE username IN ('admin1', 'admin2', 'admin3');

-- снять роль
UPDATE app_user SET role = 'USER' WHERE username = 'имя_пользователя';

-- посмотреть всех пользователей и их роли
SELECT id, username, role FROM app_user ORDER BY id;

-- только администраторы
SELECT id, username FROM app_user WHERE role = 'ADMIN' ORDER BY id;
```

Если команда вернула `UPDATE 0`, такого пользователя нет (проверь имя, оно чувствительно к регистру).
Приложение не защищает «последнего администратора»: если снять роль у всех, вернуть её можно только
такой же командой в БД.

Администратор также может изменять и удалять любые объекты и откатывать объект к версии из журнала
изменений (вкладка «История изменений» в окне объекта).

`schema.sql` можно применять повторно: если БД создана до появления ролей, истории и оптимистической
блокировки, он добавит колонки `app_user.role`, `person.version` (существующим объектам — версия 1) и таблицу
`import_operation`, не трогая данные. До обновления приложения примените схему повторно.
Она добавит `import_operation.storage_key` для скачивания файлов и таблицу `pending_import_file` для восстановления импорта.

```bash
docker exec -i is1-postgres psql -U is1 -d studs < src/main/resources/schema.sql
```

## 8. Нагрузочный сценарий (JMeter)

Сценарий одновременной работы нескольких пользователей и обоснование уровней изоляции
транзакций — в [`jmeter/README.md`](jmeter/README.md). Сверка результатов параллельного импорта с S3 и сценарий защиты — в [Concurrent2PC.md](Concurrent2PC.md).

```bash
jmeter -n -t jmeter/is1-concurrency.jmx \
    -Juser.classpath="$PWD/build/jmeter/postgresql-42.7.14.jar" \
    -JdbPassword=is1pass \
    -l results.jtl
python3 jmeter/summarize_results.py results.jtl
```

Сценарий сам назначает роль ADMIN двум пользователям через JDBC, поэтому нужен драйвер PostgreSQL
(`-Juser.classpath`, копировать его в JMeter не нужно) и доступ к БД: по умолчанию
`jdbc:postgresql://localhost:55432/studs`, пользователь `is1`; другие — `-JdbUrl=… -JdbUser=… -JdbPassword=…`.

## 9. Разработка фронтенда

```bash
cd src/main/frontend
npm run dev
```

Vite поднимает дев-сервер и проксирует `/is1/api` и `/is1/ws` на WildFly.

## 10. Сдача на кафедральный сервер

На кафедральном сервере задайте `IS1_DB_JDBC_URL=jdbc:postgresql://pg:5432/studs`
и передайте `IS1_DB_USER` и `IS1_DB_PASSWORD` для выданной учётной записи.

Если разворачиваете и проверяете локально, `pg` извне сети кафедры недоступен —
тогда пробрасываем порт туннелем и явно подменяем хост на `localhost`:

```bash
ssh -L 5432:pg:5432 s467604@helios.cs.ifmo.ru
```

```bash
export IS1_DB_JDBC_URL=jdbc:postgresql://localhost:5432/studs
export IS1_DB_USER=s467604
export IS1_DB_PASSWORD='<пароль от helios>'
```

Схему применить вручную:

```bash
psql -h pg -U s467604 -d studs -f src/main/resources/schema.sql
```
