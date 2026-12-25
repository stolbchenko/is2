#!/usr/bin/env bash
# Общие настройки для терминалов Helios. Файл s3.env хранится вне репозитория.
umask 077
runtime=${IS1_RUNTIME_DIR:-"$HOME/is2-runtime"}
if [[ -f "$runtime/s3.env" ]]; then
    source "$runtime/s3.env"
fi
export WILDFLY_HOME=${WILDFLY_HOME:-"$HOME/wildfly-31.0.1.Final"}
export IS1_IMPORT_DEMO_DIR=${IS1_IMPORT_DEMO_DIR:-"$runtime/demo"}
export IS1_S3_ENDPOINT=${IS1_S3_ENDPOINT:-http://127.0.0.1:31024}
export IS1_S3_BUCKET=${IS1_S3_BUCKET:-is1-imports}
export AWS_REGION=${AWS_REGION:-us-east-1}
export PGHOST=${PGHOST:-pg} PGPORT=${PGPORT:-5432}
export PGUSER=${PGUSER:-${IS1_DB_USER:-$(id -un)}} PGDATABASE=${PGDATABASE:-studs}
api=${IS1_API:-http://127.0.0.1:16850/is1/api}
log=${IS1_SERVER_LOG:-"$WILDFLY_HOME/standalone/log/server.log"}

db_password() {
    if [[ -z ${PGPASSWORD:-} && -r "$HOME/.pgpass" ]]; then
        PGPASSWORD=$(awk -F: -v u="$PGUSER" -v h="$PGHOST" -v p="$PGPORT" -v d="$PGDATABASE" '
            ($1 == "*" || $1 == h) && ($2 == "*" || $2 == p) &&
            ($3 == "*" || $3 == d) && $4 == u { print $5; exit }' "$HOME/.pgpass")
    fi
    export PGPASSWORD
}

require_s3() {
    if [[ -z ${AWS_ACCESS_KEY_ID:-} || -z ${AWS_SECRET_ACCESS_KEY:-} ]]; then
        printf 'Задайте ключи S3 в окружении или в %s/s3.env\n' "$runtime" >&2
        return 1
    fi
    export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY
}
