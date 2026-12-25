# Развёртывание ИС2 на Helios и защита лабораторной работы

Для уже установленного приложения используйте [сценарии защиты со скриптами](scripts/README.md). Там описаны запуск сервисов, проверки на сайте, три отказа и JMeter. Вариант со скриптами использует SSH-туннель для отказа БД и работает на Helios без Python.

Инструкция рассчитана на актуальные архивы в [репозитории IS2](https://github.com/stolbchenko/is2/tree/main/build/libs), WildFly 31.0.1.Final, Java 17 и S3-совместимый SeaweedFS 4.58. Код и оба архива уже собраны. Полный контрольный прогон проекта на тестовом стенде прошёл 252 Java-теста и 2142 шага JMeter.

На Helios приложению потребуется доступ к вашей БД `studs` с пользователем `s467604`. На существующей установке HikariCP уже подключался к кафедральной БД, SeaweedFS отвечал на порту 31024, а WildFly обслуживал приложение на порту 16850. Повторный запуск и полный прогон отказов и JMeter на Helios ещё требуют проверки из-за ранее наблюдавшихся ошибок Metaspace и создания потока JVM. Кафедральные материалы используют SSH на порту 2222 и PostgreSQL по имени `pg`. [Подключение SSH](https://se.ifmo.ru/~ninomt/info.html) · [Материалы кафедры по PostgreSQL](https://se.ifmo.ru/documents/10180/1708895/prog2-04-25_se.pdf/bab7ece0-10b8-ee5b-7ddf-4399fa39118d?t=1747809975265#page=15) · [WildFly 31 и Java 17](https://www.wildfly.org/news/2024/01/25/WildFly31-Released/)

## Профиль JVM для Helios

При запуске WildFly на Helios наблюдались `OutOfMemoryError: Metaspace` и `unable to create native thread`. Для повторной проверки подготовлен профиль с ограничением heap, размера стека потока и числа процессоров JVM. Если WildFly уже установлен в `~/wildfly-31.0.1.Final`, используйте этот каталог. Параметры существующей конфигурации сервера и текущие порты сохраняются. Перед перезапуском остановите предыдущий экземпляр WildFly в его терминале.

```bash
mkdir -p "$HOME/is2-runtime/demo"
cat > "$HOME/is2-runtime/standalone-helios.conf" <<'SH'
JAVA_OPTS="-Xms32m -Xmx192m -Xss512k -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=384m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Djava.net.preferIPv4Stack=true -Djava.awt.headless=true -Djboss.modules.system.pkgs=org.jboss.byteman"
SH
export RUN_CONF="$HOME/is2-runtime/standalone-helios.conf"
```

Затем задайте переменные подключения к БД и S3 из раздела 5, включая `IS1_IMPORT_DEMO_DIR` и `IS1_IMPORT_DEMO_RECOVERY_SECONDS`. Для демонстрации отказа БД запустите ретранслятор на порту 25432 до запуска WildFly. Пароль БД на текущей учётной записи можно получить из `~/.pgpass` без вывода в терминал.

```bash
export IS1_DB_PASSWORD="$(awk -F: '$4=="s467604" {print $5; exit}' "$HOME/.pgpass")"
bash "$HOME/wildfly-31.0.1.Final/bin/standalone.sh"
```

В начале вывода WildFly проверьте строку `JAVA_OPTS` и дождитесь HTTP 200 по адресу `http://127.0.0.1:16850/is1/`. Если SeaweedFS тоже требуется перезапустить, используйте прежний каталог данных `~/seaweedfs/data`, прежние S3-ключи и добавьте `export GOMAXPROCS=2` перед командой запуска `weed mini`.

На отдельном локальном стенде этот профиль прошёл три интеграционных сценария отказов и весь план JMeter. После нагрузки JVM использовала около 149 МиБ Metaspace. Фактические ограничения ресурсов Helios необходимо проверить отдельно.

## 1. Как будет устроен стенд

```text
Mac (браузер, JMeter, psql, curl)
             │ SSH на se.ifmo.ru:2222
             ├─ 16850 → Helios:16850 → WildFly
             ├─ 15432 → pg:5432     → PostgreSQL (прямая проверка)
             └─ 19000 → Helios:31024 → SeaweedFS S3

WildFly на Helios
             ├─ HikariCP → 127.0.0.1:25432 (ретранслятор) → pg:5432
             └─ S3 API → 127.0.0.1:31024
```

| Назначение | Порт на Helios | Порт на Mac |
| --- | ---: | ---: |
| Приложение WildFly (HTTP и WebSocket) | 16850 | 16850 |
| Management CLI WildFly | 18760 | — |
| Ретранслятор соединений приложения с БД | 25432 | — |
| Подключение к кафедральной БД | pg:5432 | 15432 |
| S3 API SeaweedFS | 31024 | 19000 |

WildFly использует offset 8770: `8080 + 8770 = 16850`, `9990 + 8770 = 18760`. Порты приведены как выбранный пример для вашей лабораторной установки. На общем сервере проверьте, что они свободны. [WildFly socket binding port offset](https://docs.wildfly.org/31/wildscribe/socket-binding-group/index.html)

Ретранслятор нужен для демонстрации отказа БД. Остановив его, вы разорвёте существующие соединения WildFly с PostgreSQL. Прямой туннель к `pg` будет работать для просмотра состояния БД. Таким образом можно воспроизвести недоступность БД для приложения без остановки общей кафедральной базы. Если преподаватель требует физической остановки PostgreSQL, используйте отдельный экземпляр PostgreSQL, который принадлежит вам, либо ранее проверенный локальный тестовый стенд из Defense2PC.md.

## 2. Подготовить файлы на Mac

Сначала определите ОС и архитектуру Helios.

```bash
ssh -p 2222 s467604@se.ifmo.ru
```

На Helios выполните:

```sh
uname -sm
java -version
command -v python3
command -v psql
command -v unzip
df -h "$HOME"
quota -v
```

На FreeBSD можно посмотреть занятые порты через `sockstat -4 -l`, на Linux — через `ss -ltn`. Включая дополнительные порты WildFly (например, HTTPS 17213) и SeaweedFS (31021–31025 и соответствующие gRPC-порты 41021–41025). При конфликтах выберите другой свободный диапазон и измените согласованные команды.

Далее, если исходная интерактивная оболочка Helios — csh/tcsh, перейдите в обычную POSIX-оболочку командой `sh`. Все удалённые команды ниже рассчитаны на sh или bash.

Вернитесь в терминал Mac. Из корня проекта отправьте актуальную сборку и исходники на Helios:

```bash
cd ~/IdeaProjects/IS2

ssh -p 2222 s467604@se.ifmo.ru \
  'mkdir -p "$HOME/is2-release" "$HOME/is2-runtime" "$HOME/is2-runtime/bin"'

git archive HEAD | ssh -p 2222 s467604@se.ifmo.ru \
  'tar -xf - -C "$HOME/is2-release"'

scp -P 2222 wildfly/helios-db-relay.py \
  's467604@se.ifmo.ru:~/is2-runtime/bin/'
```

Последняя команда помещает вспомогательный скрипт демонстрации недоступности БД в каталог запуска.

### Дистрибутивы

Если у вас ещё нет установленных на Helios WildFly указанной версии, EclipseLink и SeaweedFS, скачайте их на Mac. Следующая команда загрузки SeaweedFS рассчитана на результат `FreeBSD amd64` команды `uname -sm`. Для Linux x86_64 выберите `linux_amd64.tar.gz` из того же релиза.

```bash
mkdir -p "$HOME/.is2-helios/downloads"
cd "$HOME/.is2-helios/downloads"

curl -fL -O https://github.com/wildfly/wildfly/releases/download/31.0.1.Final/wildfly-31.0.1.Final.zip
curl -fL -o eclipselink.jar https://repo.maven.apache.org/maven2/org/eclipse/persistence/eclipselink/4.0.2/eclipselink-4.0.2.jar
curl -fL -O https://github.com/seaweedfs/seaweedfs/releases/download/4.58/freebsd_amd64.tar.gz
```

Официальные источники — [WildFly 31.0.1.Final](https://www.wildfly.org/news/2024/02/28/WildFly-31-0-1-is-released/), [SeaweedFS 4.58](https://github.com/seaweedfs/seaweedfs/releases/tag/4.58). Для FreeBSD amd64 в этом релизе указан SHA-256 `802eebdd63ea2bf480027de9ff9b1f3e5f02fec0b85973a8795fb7d111fcfe1c`. Команда проверки:

```bash
shasum -a 256 freebsd_amd64.tar.gz
```

Отправьте файлы:

```bash
scp -P 2222 wildfly-31.0.1.Final.zip eclipselink.jar freebsd_amd64.tar.gz \
  's467604@se.ifmo.ru:~/is2-runtime/'
```

### Учётные данные S3

Сгенерируйте ключи один раз на Mac, чтобы один и тот же приватный бакет был доступен приложению и проверкам.

```bash
mkdir -p "$HOME/.is2-helios"
chmod 700 "$HOME/.is2-helios"
if [ ! -f "$HOME/.is2-helios/s3.env" ]; then
  (umask 077
   printf 'export AWS_ACCESS_KEY_ID=is1-s467604\n'
   printf 'export AWS_SECRET_ACCESS_KEY=%s\n' "$(openssl rand -hex 32)"
   printf 'export AWS_REGION=us-east-1\n'
   printf 'export IS1_S3_BUCKET=is1-imports\n'
  ) > "$HOME/.is2-helios/s3.env"
fi
chmod 600 "$HOME/.is2-helios/s3.env"
scp -P 2222 "$HOME/.is2-helios/s3.env" \
  's467604@se.ifmo.ru:~/is2-runtime/s3.env'
```

При повторном развёртывании используйте ранее созданные `s3.env` и каталог данных S3. Если архивы уже хранятся в другом бакете, необходимо отдельно перенести его содержимое вместе с ключами.

## 3. Установить WildFly и SeaweedFS на Helios

Откройте сеанс SSH, при необходимости выполните `sh`, затем:

```sh
cd "$HOME/is2-runtime"
chmod 700 "$HOME/is2-runtime"
chmod 600 s3.env

unzip -q wildfly-31.0.1.Final.zip
tar -xzf freebsd_amd64.tar.gz -C "$HOME/is2-runtime/bin" weed
chmod +x "$HOME/is2-runtime/bin/weed"

export WILDFLY_HOME="$HOME/is2-runtime/wildfly-31.0.1.Final"
MODULE_DIR="$WILDFLY_HOME/modules/system/layers/base/org/eclipse/persistence/main"
cp eclipselink.jar "$MODULE_DIR/eclipselink.jar"
cp "$HOME/is2-release/wildfly/eclipselink-module.xml" "$MODULE_DIR/module.xml"

ls "$MODULE_DIR"
"$HOME/is2-runtime/bin/weed" version
java -version
```

Если Java 17 уже есть в `/usr/local/openjdk17`, но команда `java` использует другую версию, до запуска WildFly можно задать:

```sh
export JAVA_HOME=/usr/local/openjdk17
export PATH="$JAVA_HOME/bin:$PATH"
java -version
```

Проверьте фактический путь вашей установленной JDK. В каталоге модуля EclipseLink должны присутствовать `eclipselink.jar`, `module.xml` и поставляемый WildFly `jipijapa-eclipselink-31.0.1.Final.jar`.

## 4. Подготовить PostgreSQL

В отдельном сеансе Helios:

```sh
cd "$HOME/is2-release"
psql -h pg -p 5432 -U s467604 -d studs -W -c 'SELECT current_user, current_schema(), current_database()'
psql -h pg -p 5432 -U s467604 -d studs -W -v ON_ERROR_STOP=1 -f src/main/resources/schema.sql
```

Введите действующий пароль БД, когда попросит psql. Схема применяется повторно и добавляет необходимые таблицы/колонки, включая `pending_import_file` и `import_operation.storage_key`. Для сценариев защиты используйте уникальные тестовые записи.

## 5. Запустить три процесса на Helios

Откройте три отдельных SSH-сеанса (одинаковая команда входа: `ssh -p 2222 s467604@se.ifmo.ru`). В каждом выполните `sh`, если используете csh/tcsh. Оставьте процессы работающими в своих терминалах.

### Терминал S3

Один раз сохраните команду запуска в отдельный файл, чтобы её можно было повторить после отказа:

```sh
cat > "$HOME/is2-runtime/start-s3.sh" <<'SH'
#!/bin/sh
set -eu
cd "$HOME/is2-runtime"
umask 077
. ./s3.env
export S3_BUCKET="$IS1_S3_BUCKET"
export WEED_ADMIN_PASSWORD="$AWS_SECRET_ACCESS_KEY"
mkdir -p s3-data

exec ./bin/weed mini -dir=./s3-data \
  -ip=127.0.0.1 -ip.bind=127.0.0.1 \
  -master.port=31021 -volume.port=31022 -filer.port=31023 \
  -s3.port=31024 -admin.port=31025 -admin.port.legacy=0 \
  -master.volumeSizeLimitMB=64 -volume.max=8 -master.telemetry=false \
  -admin.ui=false -mq.broker=false -vector=false -webdav=false \
  -s3.port.iceberg=0 -s3.port.lance=0
SH
sh "$HOME/is2-runtime/start-s3.sh"
```

Дождитесь `S3 ready`. SeaweedFS создаёт бакет `is1-imports` на первом запуске с переданными ключами. Каталог `s3-data` сохраняет объекты между перезапусками. Дополнительные сервисы отключены, объём ограничен для лабораторных данных. [Официальная инструкция weed mini](https://github.com/seaweedfs/seaweedfs/wiki/Quick-Start-with-weed-mini)

### Терминал ретранслятора БД

```sh
python3 "$HOME/is2-runtime/bin/helios-db-relay.py" \
  --listen-port 25432 --upstream-host pg --upstream-port 5432
```

Должна появиться строка `DB relay: 127.0.0.1:25432 -> pg:5432`. Программа слушает только 127.0.0.1 и передаёт TCP-данные. Её остановка закрывает соединения приложения с БД.

### Терминал WildFly

```sh
cd "$HOME/is2-runtime"
umask 077
. ./s3.env

export WILDFLY_HOME="$HOME/is2-runtime/wildfly-31.0.1.Final"
export IS1_DB_JDBC_URL=jdbc:postgresql://127.0.0.1:25432/studs
export IS1_DB_USER=s467604
printf 'Пароль PostgreSQL: '
stty -echo
IFS= read -r IS1_DB_PASSWORD
stty echo
printf '\n'
export IS1_DB_PASSWORD

if [ ! -s jwt-secret ]; then
  openssl rand -hex 32 > jwt-secret
fi
export IS1_JWT_SECRET="$(cat jwt-secret)"
export IS1_S3_ENDPOINT=http://127.0.0.1:31024

export IS1_IMPORT_DEMO_DIR="$HOME/is2-runtime/demo"
mkdir -p "$IS1_IMPORT_DEMO_DIR"
chmod 700 "$IS1_IMPORT_DEMO_DIR"
export IS1_IMPORT_DEMO_RECOVERY_SECONDS=20

"$WILDFLY_HOME/bin/standalone.sh" -c standalone.xml \
  -b 127.0.0.1 -bmanagement 127.0.0.1 \
  -Djboss.socket.binding.port-offset=8770
```

Если требуется, перед этой командой задайте `JAVA_HOME` и `PATH` для установленной Java 17. Переменные S3 и пароль БД должны быть заданы до запуска сервера. JWT-секрет сохраняется между перезапусками. Демонстрационный режим включён только для защиты, обычный интервал восстановления составляет 300 секунд.

## 6. Развернуть оба архива

В новом SSH-сеансе Helios:

```sh
export WILDFLY_HOME="$HOME/is2-runtime/wildfly-31.0.1.Final"
cd "$HOME/is2-release"

"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller=127.0.0.1:18760 \
  --command="deploy $PWD/build/libs/is1-hikari.rar --force"

"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller=127.0.0.1:18760 \
  --command="deploy $PWD/build/libs/is1.war --force"

"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller=127.0.0.1:18760 \
  --command='deployment-info'

curl -fsS -o /dev/null -w 'HTTP %{http_code}\n' http://127.0.0.1:16850/is1/
```

RAR разворачивается первым и регистрирует `java:jboss/datasources/Is1HikariDS`. WAR использует этот datasource в EclipseLink. Оба развёртывания должны иметь статус OK, HTTP-ответ — 200. При обновлении существующего развёртывания сначала снимите старый WAR, затем старый RAR, и выполните команды деплоя в указанной последовательности.

На данном этапе можно открыть отдельный терминал для журнала:

```sh
tail -f "$HOME/is2-runtime/wildfly-31.0.1.Final/standalone/log/server.log" | \
  grep -E 'IS1-PostgreSQL|Is1HikariDS|JPA L2 cache|Infinispan|IMPORT \||2PC|S3 \|'
```

## 7. Пробросить порты на Mac

Откройте отдельный локальный терминал и оставьте SSH-туннель запущенным:

```bash
ssh -p 2222 -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 \
  -L 127.0.0.1:16850:127.0.0.1:16850 \
  -L 127.0.0.1:15432:pg:5432 \
  -L 127.0.0.1:19000:127.0.0.1:31024 \
  s467604@se.ifmo.ru
```

Откройте браузер на [http://localhost:16850/is1/](http://localhost:16850/is1/). WebSocket обновлений использует этот же HTTP-туннель. Отдельный туннель 15432 ведёт напрямую к PostgreSQL для SQL-проверок, а 19000 — к S3.

### Подготовить локальный терминал для защиты

В другом терминале Mac:

```bash
cd ~/IdeaProjects/IS2
. "$HOME/.is2-helios/s3.env"
export IS1_S3_ENDPOINT=http://127.0.0.1:19000
export PGHOST=127.0.0.1 PGPORT=15432 PGDATABASE=studs PGUSER=s467604

# Если psql установлен в /Library/PostgreSQL:
# export PATH="/Library/PostgreSQL/17/bin:$PATH"

printf 'Пароль PostgreSQL: '
stty -echo
IFS= read -r PGPASSWORD
stty echo
printf '\n'
export PGPASSWORD

psql -X -c 'SELECT current_user, current_database()'
curl -fsS --aws-sigv4 "aws:amz:$AWS_REGION:s3" \
  --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
  "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET?list-type=2"
```

Если локальный `psql` ещё не установлен, потребуется клиент PostgreSQL (например, Homebrew libpq). На S3-запрос должен прийти XML со списком ключей бакета. Публичный GET бакета без подписи должен быть отклонён.

## 8. Пользователи и тестовые файлы

В этом же терминале Mac создайте три отдельных тестовых аккаунта через API.

```bash
api=http://localhost:16850/is1/api
stamp=$(date +%s)
DEMO_PASSWORD=DefensePass2026
OWNER_USER="def_owner_$stamp"
OTHER_USER="def_other_$stamp"
ADMIN_USER="def_admin_$stamp"

register() {
  curl -fsS -X POST "$api/auth/register" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"$DEMO_PASSWORD\"}" | \
    python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])'
}

export IS1_TEST_OWNER_TOKEN="$(register "$OWNER_USER")"
export IS1_TEST_USER_TOKEN="$(register "$OTHER_USER")"
export IS1_TEST_ADMIN_TOKEN="$(register "$ADMIN_USER")"
export ADMIN_TOKEN="$IS1_TEST_ADMIN_TOKEN"

psql -X -v ON_ERROR_STOP=1 -v admin="$ADMIN_USER" <<'SQL'
UPDATE app_user SET role = 'ADMIN' WHERE username = :'admin';
SELECT username, role FROM app_user WHERE username = :'admin';
SQL
```

Роль считывается из БД при каждом запросе, поэтому повторное получение токена администратора не требуется. В браузере можно войти под именем `$OWNER_USER` и паролем `DefensePass2026`, затем сменить пользователя на `$ADMIN_USER` или `$OTHER_USER`.

Подготовьте уникальные JSON-файлы для демонстрации:

```bash
DEMO_FILES=$(mktemp -d "$HOME/helios-demo.XXXXXX")
python3 - "$DEMO_FILES" "$stamp" <<'PY'
import json, secrets, sys
from pathlib import Path
directory = Path(sys.argv[1])
stamp = sys.argv[2]
for label in ("control", "s3-down", "db-down", "runtime", "after"):
    random_id = secrets.token_hex(5)
    records = [
        {"name": f"helios-{label}-{random_id}-{i}", "coordinates": {"x": "45", "y": "1"},
         "location": {"x": str(int(random_id, 16)), "y": str(i), "z": "1"},
         "height": "170", "hairColor": "BLACK"}
        for i in (1, 2)
    ]
    (directory / f"{label}-{stamp}.json").write_text(json.dumps(records))
PY
echo "$DEMO_FILES"
```

Функции для следующих шагов в том же терминале:

```bash
upload() {
  curl -sS -w '\nHTTP %{http_code}\n' \
    -H "Authorization: Bearer $IS1_TEST_OWNER_TOKEN" \
    -F "file=@$DEMO_FILES/$1-$stamp.json" "$api/persons/import"
}
db() {
  psql -X -v ON_ERROR_STOP=1 -c "$1"
}
counts() {
  db "SELECT (SELECT count(*) FROM person) AS persons,
             (SELECT count(*) FROM coordinates) AS coordinates,
             (SELECT count(*) FROM location) AS locations,
             (SELECT count(*) FROM person_change) AS changes"
}
history() {
  db "SELECT id,file_name,status,added_count,storage_key FROM import_operation WHERE file_name='$1-$stamp.json' ORDER BY id"
}
s3_status() {
  curl -sS -o /dev/null -w 'HTTP S3 %{http_code}\n' \
    --aws-sigv4 "aws:amz:$AWS_REGION:s3" \
    --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
    "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$1"
}
s3_tags() {
  curl -fsS --aws-sigv4 "aws:amz:$AWS_REGION:s3" \
    --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
    "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$1?tagging"
}
```

## 9. Защита. HikariCP — пул соединений

Покажите преподавателю настройки в [Readme.md](Readme.md) и `src/hikariAdapter/java/itmo/is1/db/HikariPool.java`:

| Настройка | Значение |
| --- | --- |
| maximumPoolSize | 12 |
| minimumIdle | 2 |
| connectionTimeout | 5000 мс |
| validationTimeout | 2000 мс |
| idleTimeout | 300000 мс |
| maxLifetime | 1500000 мс |
| initializationFailTimeout | 5000 мс |

В журнале WildFly при запуске есть `IS1-PostgreSQL - Start completed` и сводка применённых настроек.

На Helios включите подробную статистику пула через CLI:

```sh
WILDFLY_HOME="$HOME/is2-runtime/wildfly-31.0.1.Final"
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller=127.0.0.1:18760 \
  --command='/subsystem=logging/logger=com.zaxxer.hikari.pool.HikariPool:add(level=DEBUG)'
```

Если категория уже существует:

```sh
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller=127.0.0.1:18760 \
  --command='/subsystem=logging/logger=com.zaxxer.hikari.pool.HikariPool:write-attribute(name=level,value=DEBUG)'
```

На Mac выполните:

```bash
db "SELECT pid, application_name, state FROM pg_stat_activity WHERE usename=current_user AND datname=current_database() AND application_name='IS1-HikariCP'"
db "SELECT count(*) FROM pg_stat_activity WHERE usename=current_user AND datname=current_database() AND application_name='IS1-HikariCP'"
```

Подождите ближайший проход HikariCP housekeeper (обычно до 30 секунд). Во время работы приложения или JMeter покажите строку `stats (total=…/12, idle=…, active=…, waiting=…)`. HikariCP ограничивает физические соединения. `active` включает соединения, выданные управляемым JDBC-обёрткам WildFly, поэтому величина не совпадает обязательно с числом HTTP-запросов.

## 10. Защита. L2 JPA Cache — EclipseLink и Infinispan

Покажите отчёт [L2Cache.md](L2Cache.md). Кэш общий для JPA-контекстов WildFly, хранит `Person`, `Coordinates` и `Location` в heap в локальном режиме. Лимит каждой карты EclipseLink — 1000 записей, время актуальности — 10 минут. CDI Interceptor пишет приращения и общие значения попаданий и промахов по каждому типу.

Для холодного чтения создайте отдельную тестовую карточку напрямую SQL, чтобы EclipseLink её ещё не читал и не кэшировал. Это специальная фикстура только для демонстрации L2.

```bash
TEST_PERSON_ID=$(psql -X -qAt -v ON_ERROR_STOP=1 -v owner="$OWNER_USER" -v stamp="$stamp" <<'SQL'
WITH c AS (INSERT INTO coordinates(x,y) VALUES(10,20) RETURNING id),
     l AS (INSERT INTO location(x,y,z) VALUES(-CAST(:stamp AS double precision),50,60) RETURNING id),
     p AS (
       INSERT INTO person(name,coordinates_id,creation_date,hair_color,location_id,height,owner_id)
       SELECT 'helios-cache-' || :stamp, c.id, now(), 'BLACK', l.id, 170, u.id
       FROM c,l,app_user u WHERE u.username=:'owner' RETURNING id
     )
SELECT id FROM p;
SQL
)
echo "$TEST_PERSON_ID"
```

В журнале на Helios наблюдайте `JPA L2 cache`. На Mac включите логирование и выполните два отдельных HTTP-запроса, не открывая предварительно общий список:

```bash
auth="Authorization: Bearer $ADMIN_TOKEN"
curl -fsS -X PUT "$api/cache/statistics" -H "$auth" \
  -H 'Content-Type: application/json' -d '{"loggingEnabled":true}'
curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
curl -fsS "$api/cache/statistics" -H "$auth"
```

Для каждого вызова появятся три строки с общим `callId` и ID карточки. В поле `EclipseLink за вызов` первое чтение покажет промахи по всем трём типам, повторное — попадание у `Person`. В поле `Infinispan всего` видны общие счётчики региона, которые API возвращает в `entities`. При повторном чтении карточки EclipseLink может использовать её связи без отдельного поиска ключей. Для демонстрации попаданий по координатам и локациям используйте дополнительные карточки с общими связями по [сценарию измерения](L2Cache.md#сравнение-числа-sql-запросов).

```text
JPA L2 cache | Person | PersonResource.byId | callId=6834b07b-… | personId=1 | EclipseLink за вызов hits=0, misses=2 | Infinispan всего hits=0, misses=3
JPA L2 cache | Person | PersonResource.byId | callId=dd684a6c-… | personId=1 | EclipseLink за вызов hits=1, misses=0 | Infinispan всего hits=1, misses=3
```

Для параллельной проверки подготовьте ещё одну непрочитанную карточку с собственными координатами и локацией. Укажите её ID в `COLD_PERSON_ID` и выполните оба запроса одновременно.

```bash
curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null &
curl -fsS "$api/persons/$COLD_PERSON_ID" -H "$auth" -o /dev/null &
wait
```

Для прогретой карточки ожидается попадание, для холодной — промах. Сверьте строки по `personId` и `callId`. Общие счётчики могут совпасть, если оба запроса завершили поиск ключей до записи журнала.

Теперь выключите журналирование и снова прочитайте карточку:

```bash
curl -fsS -X PUT "$api/cache/statistics" -H "$auth" \
  -H 'Content-Type: application/json' -d '{"loggingEnabled":false}'
curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
curl -fsS "$api/cache/statistics" -H "$auth"
```

Счётчик hits увеличится, новой строки CDI для чтения в журнале не будет. Обычный пользователь при попытке изменить настройку получает HTTP 403:

```bash
curl -sS -w '\nHTTP %{http_code}\n' -X PUT "$api/cache/statistics" \
  -H "Authorization: Bearer $IS1_TEST_USER_TOKEN" \
  -H 'Content-Type: application/json' -d '{"loggingEnabled":true}'
```

## 11. Защита. S3 и скачивание файлов

Войдите на сайте под владельцем `$OWNER_USER` (пароль `DefensePass2026`), загрузите через интерфейс файл `control-$stamp.json` из `$DEMO_FILES` либо выполните `upload control` в терминале. Импорт должен добавить два объекта. Откройте вкладку «История импорта» и скачайте файл из строки SUCCESS.

На Mac проверьте ключ и тег S3:

```bash
history control
CONTROL_KEY=$(psql -X -qAt -c "SELECT storage_key FROM import_operation WHERE file_name='control-$stamp.json' AND status='SUCCESS' ORDER BY id DESC LIMIT 1")
s3_status "$CONTROL_KEY"
s3_tags "$CONTROL_KEY"

curl -fsS --aws-sigv4 "aws:amz:$AWS_REGION:s3" \
  --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
  "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$CONTROL_KEY" -o "$DEMO_FILES/control-downloaded.json"
cmp "$DEMO_FILES/control-$stamp.json" "$DEMO_FILES/control-downloaded.json"
```

Ожидается HTTP 200 и тег `import-state=COMMITTED`. Команда cmp завершится без вывода при полном совпадении байтов.

В другом браузерном сеансе обычный пользователь `$OTHER_USER` видит только свои операции. Администратор `$ADMIN_USER` видит историю всех и может скачать файл. Автоматическую проверку можно дополнительно запустить с Mac:

```bash
python3 src/test/check_import_storage.py "$api"
```

## 12. Защита. Собственный двухфазный коммит и отказы

Покажите [TwoPhaseCommit.md](TwoPhaseCommit.md) и классы `ImportTwoPhaseCommit`, `PendingImportFiles`, `ImportFileStorage`, `ImportDecisionDelivery`, `ImportFileRecovery`. При корректном импорте наблюдается последовательность PREPARE → запись файла с тегом PREPARED → атомарная фиксация решения COMMIT в PostgreSQL вместе с данными → тег COMMITTED в S3.

На Mac запомните состояние до отказов:

```bash
counts
```

Каждая следующая поломка должна сохранять это количество Person, координат, локаций и записей журнала. После каждой проверки восстанавливайте сервис и дождитесь завершения ABORT. Отдельный контрольный файл должен оставаться доступен.

### 12.1. Отказ файлового хранилища

1. На Helios в терминале SeaweedFS нажмите Ctrl+C и дождитесь полной остановки.
2. На Mac выполните:

   ```bash
   db 'SELECT 1'
   upload s3-down
   counts
   history s3-down
   db 'SELECT storage_key,decision,ready_at FROM pending_import_file'
   ```

3. Покажите HTTP 503, прежнее число объектов, статус FAILED без ключа в истории и решение ABORT в журнале. БД продолжает отвечать.
4. На Helios повторно запустите S3:

   ```sh
   sh "$HOME/is2-runtime/start-s3.sh"
   ```

5. Скопируйте ключ неуспешной попытки из лога 2PC (например `imports/<UUID>`) и проверьте его через `s3_status`. Ожидается 404. После прохода восстановления запись ABORT исчезнет из `pending_import_file`. Проверьте прежний файл:

   ```bash
   s3_status "$CONTROL_KEY"
   db 'SELECT storage_key,decision FROM pending_import_file'
   ```

### 12.2. Недоступность PostgreSQL после успешной записи файла S3

1. В дополнительном управляющем SSH-сеансе Helios:

   ```sh
   printf '%s\n' pause-after-prepare > "$HOME/is2-runtime/demo/next"
   ```

2. На Mac запустите:

   ```bash
   upload db-down &
   IMPORT_JOB=$!
   ```

   Запрос запущен в фоне и будет ждать до 60 секунд. В журнале появится строка `2PC DEMO | Пауза после PREPARE S3` с ключом `imports/<UUID>` и маркером `active-<UUID>`.

3. В том же локальном терминале сверяйте состояние до коммита, пока запрос работает в фоне:

   ```bash
   db 'SELECT storage_key,decision FROM pending_import_file'
   counts
   s3_status 'imports/UUID_ИЗ_ЛОГА'
   s3_tags 'imports/UUID_ИЗ_ЛОГА'
   ```

   Ожидается PREPARING в БД, 200 и тег PREPARED в S3. Новые Person пока не видны.

4. На Helios нажмите Ctrl+C **в терминале ретранслятора БД**. Глобальный сервер `pg` продолжает работать, но соединения приложения с БД разорваны.

5. В управляющем сеансе Helios удалите ровно маркер текущего импорта (замените UUID):

   ```sh
   rm "$HOME/is2-runtime/demo/active-UUID_ИЗ_ЛОГА"
   ```

   В терминале Mac выполните `wait "$IMPORT_JOB"` и дождитесь HTTP 503. В S3 всё ещё существует подготовленный файл, пока координатор не установил окончательное решение. По прямому SQL-туннелю видно, что число объектов осталось прежним.

6. Снова включите ретранслятор на Helios:

   ```sh
   python3 "$HOME/is2-runtime/bin/helios-db-relay.py" \
     --listen-port 25432 --upstream-host pg --upstream-port 5432
   ```

7. Дождитесь сообщения о завершении ABORT (в демонстрационном режиме таймер проверяет журнал каждые 15 секунд, срок ожидания 20 секунд). На Mac:

   ```bash
   counts
   history db-down
   db 'SELECT storage_key,decision FROM pending_import_file'
   s3_status 'imports/UUID_ИЗ_ЛОГА'
   s3_status "$CONTROL_KEY"
   ```

   У отклонённой операции отсутствует SUCCESS и S3 возвращает 404. Контрольный файл — 200. История FAILED может отсутствовать, если приложение потеряло доступ к БД до записи этой строки. Физическое выключение PostgreSQL на изолированном стенде также ранее проверено в [Defense2PC.md](Defense2PC.md). На Helios показана потеря соединения приложения с БД.

### 12.3. RuntimeException при работающих S3 и БД

На Helios в управляющем SSH-сеансе:

```sh
printf '%s\n' runtime-error > "$HOME/is2-runtime/demo/next"
```

На Mac:

```bash
upload runtime
counts
history runtime
```

В журнале видны успешный PUT в S3, `2PC DEMO | RuntimeException после PREPARE S3`, решение ABORT и удаление файла. API возвращает HTTP 400, количества строк прежние, история содержит FAILED. Проверка S3 по ключу этой попытки даёт 404. Команда одноразовая, следующий импорт выполняется штатно:

```bash
upload after
history after
```

## 13. Защита. Параллельные импорты Apache JMeter

Подробный отчёт — [Concurrent2PC.md](Concurrent2PC.md). JMeter запускайте на Mac: HTTP, SQL и S3 уже проброшены. Включите Hikari DEBUG, убедитесь, что все три процесса Helios работают, журнал восстановления пуст и нет ожидающей команды демонстрации.

```bash
db 'SELECT storage_key,decision FROM pending_import_file'
cd ~/IdeaProjects/IS2
mkdir -p build/jmeter
unzip -o -j build/libs/is1-hikari.rar 'postgresql-*.jar' -d build/jmeter

run_dir="$(mktemp -d)"
python3 src/test/check_jmeter_imports.py --snapshot "$run_dir/before.json"

jmeter -n -t jmeter/is1-concurrency.jmx \
  -Jhost=127.0.0.1 -Jport=16850 \
  -JdbUrl=jdbc:postgresql://127.0.0.1:15432/studs \
  -JdbUser=s467604 -JdbPassword="$PGPASSWORD" \
  -Juser.classpath="$PWD/build/jmeter/postgresql-42.7.14.jar" \
  -JthinkMin=30 -JthinkRange=70 \
  -l "$run_dir/results.jtl" -j "$run_dir/jmeter.log"

python3 jmeter/summarize_results.py "$run_dir/results.jtl"
python3 src/test/check_jmeter_imports.py \
  --jmeter-log "$run_dir/jmeter.log" --before "$run_dir/before.json"
```

JMeter создаёт отдельные тестовые аккаунты и реальные объекты. На промежутке между снимком бакета и итоговой сверкой выполняйте только запросы плана JMeter. Предыдущие файлы допускаются, поскольку тест сравнивает набор ключей до и после прогона.

Покажите преподавателю группу 4 и результаты:

| Действие | Ожидаемый результат |
| --- | --- |
| 4.04 — 10 одновременных файлов с общим именем Person | 1 × HTTP 200, 9 × HTTP 400 |
| 4.05а — скачать файл первого импорта | 1 × HTTP 200, 9 × HTTP 404 |
| 4.07 — 10 одновременных независимых файлов | 10 × HTTP 200 |
| 4.08а — скачать файлы второго импорта | 10 × HTTP 200, байты совпадают |
| Полный прогон | 0 ошибок, 15 рабочих групп (2142 шага в контрольном прогоне) |
| PostgreSQL и S3 после плана | 30 операций, 21 SUCCESS, 9 FAILED, 42 Person, 21 новый S3-объект COMMITTED, незавершённых решений 0 |

HTTP 400 и 404 в первой серии являются ожидаемыми ответами. Если на загруженном общем сервере тест не успевает завершиться, изучите ошибки отчёта JMeter и журнал WildFly. Результаты реального тестового стенда зафиксированы в Concurrent2PC.md.

Для дополнительного случая с десятью одноимёнными файлами и RuntimeException в одном запросе предусмотрен `src/test/check_parallel_import_failure.py`. Этот скрипт должен выполняться на Helios (где доступен демонстрационный каталог), в каталоге `$HOME/is2-release`, с переменными среды:

```sh
cd "$HOME/is2-release"
. "$HOME/is2-runtime/s3.env"
export IS1_S3_ENDPOINT=http://127.0.0.1:31024
export IS1_IMPORT_DEMO_DIR="$HOME/is2-runtime/demo"
export PGHOST=pg PGPORT=5432 PGDATABASE=studs PGUSER=s467604
printf 'Пароль PostgreSQL: '
stty -echo
IFS= read -r PGPASSWORD
stty echo
printf '\n'
export PGPASSWORD

python3 -u src/test/check_parallel_import_failure.py http://127.0.0.1:16850/is1/api \
  "$HOME/is2-runtime/wildfly-31.0.1.Final/standalone/log/server.log"
```

Для этой проверки нужен curl с опцией `--aws-sigv4`. Ожидаются девять успешных импортов, один FAILED, 18 объектов и девять архивов. Если на Helios нет подходящего curl, достаточно полного JMeter и ручных сценариев защиты из раздела 12.

При необходимости можно также открыть JMeter в графическом режиме, загрузить `jmeter/is1-concurrency.jmx`, задать те же свойства запуска и показать названия групп и результаты HTTP-проверок. Итоговая группа 99 зависит от выполнения полного плана.

## 14. После защиты

Для отключения демонстрационного режима при следующем запуске WildFly не задавайте `IS1_IMPORT_DEMO_DIR` и `IS1_IMPORT_DEMO_RECOVERY_SECONDS`. Сервисы можно остановить Ctrl+C в соответствующих выделенных терминалах. Сначала остановите WildFly, затем ретранслятор и S3. Остановка SSH-туннеля завершает только подключение Mac.

При снятии приложения с развёртывания через CLI сначала используйте `undeploy is1.war`, затем `undeploy is1-hikari.rar`. Записи PostgreSQL и каталог данных S3 между запусками сохраняются.

### Что показать преподавателю в конце

- [Readme.md](Readme.md) — HikariCP, параметры и тесты пула.
- [L2Cache.md](L2Cache.md) — EclipseLink/Infinispan, CDI, cache hit и miss.
- [TwoPhaseCommit.md](TwoPhaseCommit.md) — две фазы и гарантии принятия решения.
- [Defense2PC.md](Defense2PC.md) — проверка трёх отказов.
- [Concurrent2PC.md](Concurrent2PC.md) — конкурентные импорты, JMeter и проверка S3.
