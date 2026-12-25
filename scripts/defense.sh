#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/lab-env.sh"
token_file="$runtime/defense.token"
demo="$IS1_IMPORT_DEMO_DIR"
key_pattern='^imports/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

usage() {
    cat <<'HELP'
bash scripts/defense.sh <команда>
  configure-s3                   Сохранить ключи действующего бакета в s3.env
  status                         Сайт, БД, S3 и журнал восстановления
  pool                           HikariCP и активные сессии PostgreSQL
  logs [all|pool|cache|import]   Наблюдение за журналом WildFly
  login USER | logout            Вход администратора, удаление локального токена
  cache on|off|status            Управление логированием L2
  cache demo HOT_ID COLD_ID      Прогрев и параллельное чтение двух карточек
  files [DIR]                    Создать пять JSON для импорта через сайт
  upload FILE                    Отправить JSON через API, вывести результат и HTTP
  counts | history               Количество строк и последние операции
  snapshot | rollback [KEY]      Сохранить счётчики и проверить откат последнего импорта
  runtime-error                  Исключение после успешной записи в S3
  pause-after-prepare            Пауза до 60 секунд после записи в S3
  release [KEY] | cancel         Освободить паузу или снять ожидающую команду
  check [last|active|ID|KEY]     История, решение, объект S3 и его тег
  trace ID                       Найти все сообщения импорта по номеру операции
  verify ID [FILE]               Сверить скачивание через API с S3 и исходным файлом
HELP
}

configure_s3() {
    local access secret
    mkdir -p "$runtime"
    [[ ! -e "$runtime/s3.env" ]] || fail "Уже существует $runtime/s3.env"
    read -rs -p 'AWS_ACCESS_KEY_ID: ' access
    echo
    read -rs -p 'AWS_SECRET_ACCESS_KEY: ' secret
    echo
    [[ -n "$access" && -n "$secret" ]] || fail 'Нужны оба ключа.'
    (set -C; printf 'export AWS_ACCESS_KEY_ID=%q\nexport AWS_SECRET_ACCESS_KEY=%q\n' "$access" "$secret" > "$runtime/s3.env")
    printf 'Сохранено в %s/s3.env\n' "$runtime"
}

db() {
    db_password
    PGCONNECT_TIMEOUT=4 psql -X -w -v ON_ERROR_STOP=1 -P pager=off "$@"
}

s3() {
    require_s3
    local credentials="$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY"
    credentials=${credentials//\\/\\\\}
    credentials=${credentials//\"/\\\"}
    printf 'user = "%s"\n' "$credentials" |
        curl -sS --max-time 10 --config - --aws-sigv4 "aws:amz:$AWS_REGION:s3" "$@"
}

auth() {
    local token=${IS1_TEST_ADMIN_TOKEN:-${ADMIN_TOKEN:-}}
    if [[ -z "$token" && -s "$token_file" ]]; then
        token=$(cat "$token_file")
    fi
    [[ "$token" =~ ^[a-zA-Z0-9._-]+$ ]] || fail 'Выполните login USER или задайте IS1_TEST_ADMIN_TOKEN.'
    printf 'header = "Authorization: Bearer %s"\n' "$token" |
        curl -fsS --max-time 20 --config - "$@"
}

login() {
    local username=$1 password token
    [[ -n "$username" ]] || fail 'Укажите имя администратора.'
    read -rs -p 'Пароль приложения: ' password
    echo
    username=${username//\\/\\\\}
    username=${username//\"/\\\"}
    password=${password//\\/\\\\}
    password=${password//\"/\\\"}
    token=$(printf '{"username":"%s","password":"%s"}' "$username" "$password" |
        curl -fsS --max-time 15 -H 'Content-Type: application/json' --data-binary @- "$api/auth/login" |
        sed -nE 's/.*"token"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p')
    [[ -n "$token" ]] || fail 'Токен не получен.'
    IS1_TEST_ADMIN_TOKEN="$token" auth "$api/cache/statistics" >/dev/null
    mkdir -p "$runtime"
    printf '%s\n' "$token" > "$token_file"
    chmod 600 "$token_file"
    echo 'Вход администратора подтверждён.'
}

number() {
    [[ "$1" =~ ^[1-9][0-9]{0,9}$ ]] || fail 'Ожидается положительный числовой ID.'
}

cache() {
    case $1 in
        on|off)
            local enabled=false
            [[ $1 == on ]] && enabled=true
            auth -X PUT -H 'Content-Type: application/json' \
                -d "{\"loggingEnabled\":$enabled}" "$api/cache/statistics"
            ;;
        status) auth "$api/cache/statistics" ;;
        demo)
            local hot=${2:-} cold=${3:-} first second offset previous
            number "$hot"
            number "$cold"
            [[ "$hot" != "$cold" ]] || fail 'Укажите две разные карточки.'
            [[ -r "$log" ]] || fail "Журнал недоступен: $log"
            previous=$(auth "$api/cache/statistics")
            saved_state=off
            if [[ "$previous" == *'"loggingEnabled":true'* ]]; then saved_state=on; fi
            trap 'cache "$saved_state" >/dev/null' EXIT
            cache on
            offset=$(wc -l < "$log")
            auth "$api/persons/$hot" -o /dev/null
            auth "$api/persons/$hot" -o /dev/null & first=$!
            auth "$api/persons/$cold" -o /dev/null & second=$!
            wait "$first"
            wait "$second"
            local lines
            lines=$(tail -n "+$((offset + 1))" "$log" | grep -E "JPA L2 cache .*personId=($hot|$cold) ")
            printf '%s\n' "$lines"
            printf '%s\n' "$lines" | grep -Eq "cache [|] Person [|].*personId=$hot .*за вызов hits=[1-9]" || fail 'Нет попадания для прогретой карточки.'
            printf '%s\n' "$lines" | grep -Eq "cache [|] Person [|].*personId=$cold .*за вызов hits=0, misses=[1-9]" || fail 'Выберите карточку, которую ещё не открывали.'
            cache off
            offset=$(wc -l < "$log")
            auth "$api/persons/$hot" -o /dev/null
            cache status
            echo
            if tail -n "+$((offset + 1))" "$log" | grep -E "JPA L2 cache .*personId=$hot "; then
                fail 'Логирование осталось включённым.'
            fi
            echo 'Проверено: hit, miss и отсутствие записей после отключения.'
            return
            ;;
        *) fail 'Используйте cache on, off, status или demo HOT_ID COLD_ID.' ;;
    esac
    echo
}

files() {
    local dir=${1:-"$HOME/is2-defense"} run x i=0 scenario name
    mkdir -p "$dir"
    run="$(date +%s)-$(openssl rand -hex 4)"
    x=$((16#${run##*-}))
    for scenario in ok s3-down db-down runtime-error after; do
        i=$((i + 2))
        name="$scenario-$run"
        cat > "$dir/$name.json" <<JSON
[
  {"name":"$name-1","coordinates":{"x":45,"y":10},"location":{"x":$x,"y":$i,"z":1},"height":170,"hairColor":"BLACK"},
  {"name":"$name-2","coordinates":{"x":46,"y":20},"location":{"x":$x,"y":$((i + 1)),"z":1},"height":180,"hairColor":"BLUE"}
]
JSON
        printf '%s/%s.json\n' "$dir" "$name"
    done
}

pool() {
    if [[ -r "$log" ]]; then
        grep -E 'IS1-PostgreSQL|Is1HikariDS' "$log" | tail -10 || true
    fi
    db -c "SELECT pid,application_name,state FROM pg_stat_activity
           WHERE usename=current_user AND datname=current_database()
           AND application_name='IS1-HikariCP' ORDER BY pid"
}

counts() {
    db "$@" -c "SELECT (SELECT count(*) FROM person) AS persons,
           (SELECT count(*) FROM coordinates) AS coordinates,
           (SELECT count(*) FROM location) AS locations,
           (SELECT count(*) FROM person_change) AS changes"
}

snapshot() {
    mkdir -p "$runtime"
    counts
    counts -qAt > "$runtime/before"
    printf 'Снимок сохранён. После отказа выполните rollback.\n'
}

rollback() {
    local key before after code
    [[ -s "$runtime/before" ]] || fail 'Перед импортом выполните snapshot.'
    key=$(resolve_key "$1")
    check "$key" code
    before=$(cat "$runtime/before")
    after=$(counts -qAt)
    printf 'person|coordinates|location|person_change\nДо:    %s\nПосле: %s\n' "$before" "$after"
    [[ "$before" == "$after" ]] || fail 'Число строк изменилось.'
    [[ $(db -qAt -c "SELECT count(*) FROM pending_import_file WHERE storage_key='$key'") == 0 ]] ||
        fail 'Восстановление ещё идёт. Повторите rollback после завершения.'
    [[ $(db -qAt -c "SELECT count(*) FROM import_operation WHERE storage_key='$key'") == 0 ]] ||
        fail 'Ключ связан с операцией в истории.'
    grep -F "ключ=$key" "$log" | grep -F 'Фаза 2 завершена | решение=ABORT' >/dev/null ||
        fail 'В журнале нет подтверждения ABORT.'
    [[ "$code" == 404 ]] || fail 'Файл ещё доступен в S3.'
    echo 'Откат подтверждён: ABORT, счётчики совпадают, файл отсутствует, очередь по ключу пуста.'
}

history() {
    db -c "SELECT id,file_name,status,added_count,storage_key FROM import_operation ORDER BY id DESC LIMIT 5"
}

active_key() {
    local markers=("$demo"/active-*)
    [[ ${#markers[@]} == 1 && -f "${markers[0]}" ]] || fail 'Нужна ровно одна активная пауза. Укажите ключ явно.'
    printf 'imports/%s\n' "${markers[0]##*/active-}"
}

arm() {
    [[ -d "$demo" ]] || fail "Сначала запустите WildFly с IS1_IMPORT_DEMO_DIR=$demo"
    [[ ! -e "$demo/next" ]] || fail 'Команда уже ожидает следующего импорта. Используйте cancel.'
    local marker
    for marker in "$demo"/active-* "$demo"/claimed-*; do
        [[ ! -e "$marker" ]] || fail 'Другая демонстрация ещё выполняется.'
    done
    snapshot
    (set -C; printf '%s\n' "$1" > "$demo/next") || fail 'Команда уже установлена.'
    printf 'Следующий корректный импорт: %s\n' "$1"
}

trace() {
    number "$1"
    local request_id
    request_id=$(sed -nE "s/.*requestId=([0-9a-f-]+).* \\| operationId=$1([[:space:]]|$).*/\\1/p" "$log" | tail -1)
    [[ -n "$request_id" ]] || fail "В текущем журнале нет requestId операции $1."
    grep -F "requestId=$request_id" "$log"
}

resolve_key() {
    local value=$1 key
    case "$value" in
        active) key=$(active_key) ;;
        last)
            key=$(sed -nE 's#.*2PC \| Фаза 1 PREPARE \| ключ=(imports/[0-9a-f-]+).*#\1#p' "$log" | tail -1)
            ;;
        imports/*) key=$value ;;
        *)
            number "$value"
            key=$(db -qAt -c "SELECT storage_key FROM import_operation WHERE id=$value")
            if [[ -z "$key" && -r "$log" ]]; then
                key=$(sed -nE "s#.*ключ=(imports/[0-9a-f-]+).* \\| operationId=$value([[:space:]]|$).*#\\1#p" "$log" | tail -1)
            fi
            ;;
    esac
    [[ "$key" =~ $key_pattern ]] || fail 'Ключ не найден. Укажите imports/UUID из журнала.'
    printf '%s\n' "$key"
}

check() {
    local key url http_code
    key=$(resolve_key "$1")
    url="$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$key"
    printf 'Ключ: %s\n' "$key"
    counts
    db -c "SELECT decision,created_at,ready_at FROM pending_import_file WHERE storage_key='$key'"
    history
    if [[ -r "$log" ]]; then
        grep -F "ключ=$key" "$log" | tail -12 || true
    fi
    http_code=$(s3 -o /dev/null -w '%{http_code}' "$url") || fail 'S3 недоступен.'
    if [[ -n ${2:-} ]]; then printf -v "$2" '%s' "$http_code"; fi
    printf 'S3 GET HTTP %s\n' "$http_code"
    case "$http_code" in
        200) s3 -f "$url?tagging"; echo ;;
        404) echo 'Объект отсутствует в бакете.' ;;
        *) fail "Не удалось проверить S3. HTTP $http_code" ;;
    esac
}

verify() {
    local key
    number "$1"
    key=$(db -qAt -c "SELECT storage_key FROM import_operation WHERE id=$1 AND status='SUCCESS'")
    [[ "$key" =~ $key_pattern ]] || fail 'Для этого номера нет успешного импорта с файлом.'
    tmp=$(mktemp -d "${TMPDIR:-/tmp}/is2-verify.XXXXXX")
    trap 'rm -f "$tmp/api" "$tmp/s3"; rmdir "$tmp"' EXIT
    auth "$api/imports/$1/file" -o "$tmp/api"
    s3 -f "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$key" -o "$tmp/s3"
    cmp "$tmp/api" "$tmp/s3"
    printf 'Операция %s | API и S3 совпадают побайтно | байт=%s\n' "$1" "$(wc -c < "$tmp/api" | tr -d ' ')"
    if [[ -n ${2:-} ]]; then
        cmp "$2" "$tmp/api"
        echo 'Исходный JSON совпадает со скачанным файлом.'
    fi
    s3 -f "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET/$key?tagging" | grep -F '<Value>COMMITTED</Value>'
    echo
}

command=${1:-help}
case "$command" in
    help|-h|--help) usage ;;
    configure-s3) configure_s3 ;;
    files) files "${2:-}" ;;
    upload)
        [[ -f ${2:-} ]] || fail 'Укажите файл JSON.'
        auth --no-fail -F "file=@$2" -w '\nHTTP %{http_code}\n' "$api/persons/import"
        ;;
    login) login "${2:-}" ;;
    logout) rm -f "$token_file" ;;
    status)
        result=0
        curl -fsS --max-time 5 -o /dev/null -w 'WildFly HTTP %{http_code}\n' "${api%/api}/" || result=1
        db -c 'SELECT current_user,current_database(),1 AS db_ok' -c 'SELECT storage_key,decision,ready_at FROM pending_import_file ORDER BY created_at' || result=1
        s3 -f -o /dev/null -w 'S3 ListObjects HTTP %{http_code}\n' "$IS1_S3_ENDPOINT/$IS1_S3_BUCKET?list-type=2" || result=1
        exit "$result"
        ;;
    pool) pool ;;
    counts) counts ;;
    snapshot) snapshot ;;
    rollback) rollback "${2:-last}" ;;
    history) history ;;
    logs)
        case ${2:-all} in
            pool) filter='IS1-PostgreSQL|Is1HikariDS' ;;
            cache) filter='JPA L2 cache' ;;
            import) filter='IMPORT [|]|2PC|S3 [|]' ;;
            all) filter='IS1-PostgreSQL|Is1HikariDS|JPA L2 cache|IMPORT [|]|2PC|S3 [|]' ;;
            *) fail 'Используйте logs all, pool, cache или import.' ;;
        esac
        tail -n 0 -F "$log" | awk -v pattern="$filter" '$0 ~ pattern { print; fflush() }'
        ;;
    cache) cache "${2:-status}" "${3:-}" "${4:-}" ;;
    runtime-error|pause-after-prepare) arm "$command" ;;
    cancel) rm -f "$demo/next" ;;
    release)
        key=$(resolve_key "${2:-active}")
        marker="$demo/active-${key#imports/}"
        [[ -f "$marker" ]] || fail 'Пауза уже завершена или ключ неверен.'
        rm "$marker"
        printf 'Пауза снята | ключ=%s\n' "$key"
        ;;
    check) check "${2:-last}" ;;
    trace) trace "${2:-}" ;;
    verify) verify "${2:-}" "${3:-}" ;;
    *) usage >&2; exit 2 ;;
esac
