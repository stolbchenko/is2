#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export IS1_RUNTIME_DIR=${IS1_RUNTIME_DIR:-"$HOME/.is2-helios"}
export PGHOST=${PGHOST:-127.0.0.1} PGPORT=${PGPORT:-15432} PGUSER=${PGUSER:-s467604}
export IS1_S3_ENDPOINT=${IS1_S3_ENDPOINT:-http://127.0.0.1:19000}
export PYTHONDONTWRITEBYTECODE=1
source scripts/lab-env.sh
require_s3
db_password
if [[ -z "$PGPASSWORD" ]]; then
    read -rs -p 'Пароль PostgreSQL: ' PGPASSWORD
    echo
fi
for tool in jmeter psql python3 unzip; do
    command -v "$tool" >/dev/null || { echo "Требуется $tool" >&2; exit 1; }
done
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/is2-jmeter.XXXXXX")
echo "Результаты: $run_dir"
trap 'rm -f "$run_dir/db.properties"' EXIT
unzip -j build/libs/is1-hikari.rar 'postgresql-*.jar' -d "$run_dir" >/dev/null
driver=("$run_dir"/postgresql-*.jar)
python3 src/test/check_jmeter_imports.py --snapshot "$run_dir/before.json"
printf 'dbPassword=%s\n' "${PGPASSWORD//\\/\\\\}" > "$run_dir/db.properties"
jmeter -n -t jmeter/is1-concurrency.jmx \
    -Jhost="${IS1_HTTP_HOST:-127.0.0.1}" -Jport="${IS1_HTTP_PORT:-16850}" \
    -JdbUrl="jdbc:postgresql://$PGHOST:$PGPORT/$PGDATABASE" -JdbUser="$PGUSER" \
    -q "$run_dir/db.properties" -Juser.classpath="${driver[0]}" \
    -JthinkMin=30 -JthinkRange=70 -Djava.io.tmpdir="$run_dir" \
    -l "$run_dir/results.jtl" -j "$run_dir/jmeter.log"
python3 jmeter/summarize_results.py "$run_dir/results.jtl"
python3 src/test/check_jmeter_imports.py --jmeter-log "$run_dir/jmeter.log" --before "$run_dir/before.json"
