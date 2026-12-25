#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/lab-env.sh"
mkdir -p "$runtime"
require_s3

case ${1:-} in
    s3)
        cd "${IS1_WEED_HOME:-$HOME/seaweedfs}"
        mkdir -p data
        export S3_BUCKET="$IS1_S3_BUCKET" GOMAXPROCS=${GOMAXPROCS:-2}
        export WEED_ADMIN_PASSWORD=${WEED_ADMIN_PASSWORD:-$AWS_SECRET_ACCESS_KEY}
        exec ./weed mini -dir=./data -ip=127.0.0.1 -ip.bind=127.0.0.1 \
            -master.port=31021 -volume.port=31022 -filer.port=31023 \
            -s3.port=31024 -admin.port=31025 -admin.port.legacy=0 \
            -admin.ui=false -webdav=false -mq.broker=false -vector=false \
            -s3.port.iceberg=0 -s3.port.lance=0 -master.telemetry=false \
            -master.volumeSizeLimitMB=64 -volume.max=8
        ;;
    wildfly)
        db_password
        export IS1_DB_USER="$PGUSER" IS1_DB_PASSWORD="${IS1_DB_PASSWORD:-${PGPASSWORD:-}}"
        : "${IS1_DB_PASSWORD:?Задайте PGPASSWORD или проверьте ~/.pgpass}"
        case ${2:-direct} in
            direct) export IS1_DB_JDBC_URL="jdbc:postgresql://$PGHOST:$PGPORT/$PGDATABASE" ;;
            relay) export IS1_DB_JDBC_URL="jdbc:postgresql://127.0.0.1:25432/$PGDATABASE" ;;
            *) echo 'Используйте wildfly direct или wildfly relay' >&2; exit 2 ;;
        esac
        if [[ -z ${IS1_JWT_SECRET:-} ]]; then
            if [[ ! -s "$runtime/jwt-secret" ]]; then
                openssl rand -hex 32 > "$runtime/jwt-secret"
            fi
            export IS1_JWT_SECRET=$(cat "$runtime/jwt-secret")
        fi
        mkdir -p "$IS1_IMPORT_DEMO_DIR"
        export IS1_IMPORT_DEMO_RECOVERY_SECONDS=${IS1_IMPORT_DEMO_RECOVERY_SECONDS:-20}
        export RUN_CONF=${RUN_CONF:-"$runtime/standalone-helios.conf"}
        if [[ ! -f "$RUN_CONF" ]]; then
            printf '%s\n' 'JAVA_OPTS="-Xms32m -Xmx192m -Xss512k -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=384m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Djava.net.preferIPv4Stack=true -Djava.awt.headless=true -Djboss.modules.system.pkgs=org.jboss.byteman"' > "$RUN_CONF"
        fi
        printf 'WildFly | JDBC=%s | каталог демонстрации=%s\n' "$IS1_DB_JDBC_URL" "$IS1_IMPORT_DEMO_DIR"
        shift
        if [[ $# -gt 0 ]]; then shift; fi
        exec bash "$WILDFLY_HOME/bin/standalone.sh" "$@"
        ;;
    *) echo 'Используйте start.sh s3 или start.sh wildfly [direct|relay]' >&2; exit 2 ;;
esac
