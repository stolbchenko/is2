#!/usr/bin/env python3
"""Exercise all three lab-defense failures against a dedicated deployed application."""
import argparse
import json
import os
import re
import secrets
import shlex
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from time import monotonic, sleep
from xml.etree import ElementTree

from check_import_storage import request, upload
from check_import_transaction import object_request, sql


def wait_for(predicate, seconds, description):
    deadline = monotonic() + seconds
    while monotonic() < deadline:
        if result := predicate():
            return result
        sleep(0.25)
    raise AssertionError(f'Timed out: {description}')


def command(value):
    subprocess.run(shlex.split(value), check=True)


def log_after(path, offset):
    with path.open('rb') as log:
        log.seek(offset)
        return log.read().decode()


def imported_key(path, offset):
    matches = re.findall(r'2PC \| Фаза 1 PREPARE \| ключ=(imports/[0-9a-f-]+)', log_after(path, offset))
    assert len(set(matches)) == 1, matches
    return matches[0]


def fixture(label):
    suffix = secrets.token_hex(5)
    name = f'demo-{label}-{suffix}'
    rows = [{'name': f'{name}-{index}', 'coordinates': {'x': '45', 'y': '1'},
             'location': {'x': str(int(suffix, 16)), 'y': str(index), 'z': '1'},
             'height': '170', 'hairColor': 'BLACK'} for index in (1, 2)]
    return name + '.json', json.dumps(rows).encode()


def totals():
    return sql("""SELECT (SELECT count(*) FROM person), (SELECT count(*) FROM coordinates),
                         (SELECT count(*) FROM location), (SELECT count(*) FROM person_change)""")


def failed_history(filename):
    assert sql(f"SELECT status, storage_key IS NULL FROM import_operation WHERE file_name='{filename}'") == 'FAILED|t'


def no_success(filename):
    assert sql(f"SELECT count(*) FROM import_operation WHERE file_name='{filename}' AND status='SUCCESS'") == '0'


def finished(key):
    return sql(f"SELECT count(*) FROM pending_import_file WHERE storage_key='{key}'") == '0'


def database_ready(host=None, port=None):
    command = ['pg_isready', '-q']
    if host:
        command.extend(['-h', host])
    if port:
        command.extend(['-p', str(port)])
    return subprocess.run(command, capture_output=True).returncode == 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_url')
    parser.add_argument('server_log', type=Path)
    parser.add_argument('--db-stop', default='docker compose stop -t 2 postgres')
    parser.add_argument('--db-start', default='docker compose start postgres')
    parser.add_argument('--db-probe-host',
                        help='Application DB endpoint, if it differs from the direct SQL verification host')
    parser.add_argument('--db-probe-port', type=int,
                        help='Application DB endpoint port, e.g. 25432 for the Helios relay')
    parser.add_argument('--s3-stop', default='docker compose stop -t 2 s3')
    parser.add_argument('--s3-start', default='docker compose start s3')
    parser.add_argument('--recovery-timeout', type=int, default=65,
                        help='Use 340 for the ordinary 300-second grace period')
    args = parser.parse_args()
    base = args.base_url.rstrip('/')
    token = os.environ['IS1_TEST_OWNER_TOKEN']
    directory = Path(os.environ['IS1_IMPORT_DEMO_DIR'])
    assert directory.is_dir() and not (directory / 'next').exists()
    assert not list(directory.glob('active-*')), 'A previous demonstration is still paused'

    def arm(fault):
        temporary = directory / 'command.tmp'
        temporary.write_text(fault, encoding='utf-8')
        temporary.rename(directory / 'next')

    with TemporaryDirectory() as temporary:
        output = Path(temporary) / 'object'
        filename, body = fixture('control')
        operation = upload(base, token, filename, body, 200)
        assert operation['imported'] == 2
        control_key = sql(f"SELECT storage_key FROM import_operation WHERE file_name='{filename}'")
        assert object_request('GET', control_key, output) == 200 and output.read_bytes() == body
        control_body = body
        before = totals()
        print('CONTROL: 2 objects committed and original file downloaded.')

        # 1. Stop the actual S3 service while PostgreSQL remains accessible.
        filename, body = fixture('s3')
        offset = args.server_log.stat().st_size
        try:
            command(args.s3_stop)
            assert sql('SELECT 1') == '1'
            upload(base, token, filename, body, 503)
            assert totals() == before
            failed_history(filename)
            key = imported_key(args.server_log, offset)
            assert sql(f"SELECT decision FROM pending_import_file WHERE storage_key='{key}'") in ('ABORT', '')
            print(f'S3 DOWN: HTTP 503; PostgreSQL online; no new rows; key={key}')
        finally:
            command(args.s3_start)
        def s3_ready():
            try:
                return object_request('GET', control_key, output) == 200
            except subprocess.CalledProcessError:
                return False

        wait_for(s3_ready, 30, 'S3 restart')
        assert object_request('GET', key, output) == 404
        wait_for(lambda: finished(key), args.recovery_timeout, 'abort after S3 restart')

        # 2. Throw a real Java exception after S3 PREPARE and before the next database operation.
        filename, body = fixture('runtime')
        offset = args.server_log.stat().st_size
        arm('runtime-error')
        response = upload(base, token, filename, body, 400)
        assert 'RuntimeException' in str(response), response
        assert totals() == before
        failed_history(filename)
        key = imported_key(args.server_log, offset)
        log = log_after(args.server_log, offset)
        assert 'S3 | Файл сохранён' in log and '2PC DEMO | RuntimeException' in log
        assert 'решение=ABORT' in log
        request_id = re.search(r'2PC \| Фаза 1 PREPARE \| ключ=' + re.escape(key)
                               + r' \| requestId=([0-9a-f-]+)', log).group(1)
        context = f'ключ={key} | requestId={request_id}'
        failed_id = sql(f"SELECT id FROM import_operation WHERE file_name='{filename}' AND status='FAILED'")
        assert f'2PC | Решение ABORT | {context}' in log
        assert f'IMPORT | История зафиксирована | статус=FAILED | {context} | operationId={failed_id}' in log
        assert 'operationId=' not in log[:log.index('IMPORT | История зафиксирована')]
        assert object_request('GET', key, output) == 404 and finished(key)
        print(f'RUNTIME: exception after successful S3 PUT; PostgreSQL and S3 online; both rolled back; key={key}')

        # 3. Stop actual PostgreSQL when the S3 object has been prepared.
        filename, body = fixture('db')
        arm('pause-after-prepare')
        offset = args.server_log.stat().st_size
        with ThreadPoolExecutor(max_workers=1) as executor:
            future = executor.submit(upload, base, token, filename, body, 503, 90)
            active = wait_for(lambda: next(iter(directory.glob('active-*')), None),
                              15, 'pause after S3 PREPARE')
            key = 'imports/' + active.name.removeprefix('active-')
            try:
                assert sql(f"SELECT decision FROM pending_import_file WHERE storage_key='{key}'") == 'PREPARING'
                assert totals() == before
                assert object_request('GET', key, output) == 200 and output.read_bytes() == body
                assert object_request('GET', key + '?tagging', output) == 200
                assert 'PREPARED' in [item.text for item in ElementTree.parse(output).iter()]
                try:
                    command(args.db_stop)
                    assert not database_ready(args.db_probe_host, args.db_probe_port)
                    if args.db_probe_host or args.db_probe_port:
                        assert sql('SELECT 1') == '1', 'Direct SQL verification must remain available'
                    active.unlink()
                    response = future.result(timeout=75)
                    assert 'историю' in response['message'], response
                    log = log_after(args.server_log, offset)
                    assert f'Решение уточнит восстановление | ключ={key} | requestId=' in log
                    assert 'operationId=' not in log
                    assert object_request('GET', key, output) == 200 and output.read_bytes() == body
                    print(f'DB endpoint DOWN: HTTP 503; S3 online; prepared object retained until decision recovered; key={key}')
                finally:
                    command(args.db_start)
            finally:
                active.unlink(missing_ok=True)

        wait_for(lambda: database_ready(args.db_probe_host, args.db_probe_port), 30, 'DB endpoint restart')
        assert totals() == before
        no_success(filename)
        wait_for(lambda: finished(key), args.recovery_timeout, 'recovery after PostgreSQL restart')
        assert object_request('GET', key, output) == 404
        assert object_request('GET', control_key, output) == 200 and output.read_bytes() == control_body
        assert sql(f"SELECT status FROM import_operation WHERE storage_key='{control_key}'") == 'SUCCESS'

        # A fresh transaction also proves that the recovering connection pool is usable.
        filename, body = fixture('after')
        result = upload(base, token, filename, body, 200, 45)
        downloaded, _ = request(base, token, 'GET', f"/imports/{result['operationId']}/file")
        assert downloaded == body and result['imported'] == 2
        print('RECOVERY: aborted file removed; original committed file preserved; new import succeeded.')
        print('PASS: all three real failure scenarios.')


if __name__ == '__main__':
    main()
