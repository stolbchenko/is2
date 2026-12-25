#!/usr/bin/env python3
"""Force a PostgreSQL prepare failure and a serialization retry on an isolated import test deployment."""

import argparse
import json
import os
import re
import secrets
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from xml.etree import ElementTree
from time import monotonic, sleep

from check_import_storage import upload


def sql(statement):
    return subprocess.check_output(
        ['psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-c', statement], text=True).strip()


def object_request(method, key, output, data=None):
    cmd = ['curl', '-sS', '--max-time', '10', '--aws-sigv4',
           'aws:amz:' + os.environ.get('AWS_REGION', 'us-east-1') + ':s3',
           '--user', os.environ['AWS_ACCESS_KEY_ID'] + ':' + os.environ['AWS_SECRET_ACCESS_KEY'],
           '-X', method, '-o', str(output), '-w', '%{http_code}']
    if data is not None:
        cmd.extend(['--data-binary', '@-'])
    url = os.environ['IS1_S3_ENDPOINT'].rstrip('/') + '/' + os.environ['IS1_S3_BUCKET'] + '/' + key
    result = subprocess.run(cmd + [url], input=data, capture_output=True, check=True)
    return int(result.stdout)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_url')
    parser.add_argument('server_log', type=Path)
    args = parser.parse_args()
    token = os.environ['IS1_TEST_OWNER_TOKEN']
    run = secrets.token_hex(5)
    fixture = 'tx_' + run
    reject, retry, hold = (fixture + suffix for suffix in ('_reject.json', '_retry.json', '_hold.json'))
    body = json.dumps([{'name': fixture, 'coordinates': {'x': '45', 'y': '1'},
                        'location': {'x': str(int(run, 16)), 'y': '2', 'z': '1'},
                        'height': '170', 'hairColor': 'BLACK'}]).encode()
    sql(f"""
        CREATE SEQUENCE {fixture}_attempt;
        CREATE FUNCTION {fixture}() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF NEW.file_name = '{reject}' THEN
                RAISE EXCEPTION 'test commit rejection';
            ELSIF NEW.file_name = '{hold}' THEN
                PERFORM pg_sleep(8);
            ELSIF nextval('{fixture}_attempt') = 1 THEN
                RAISE EXCEPTION 'test serialization retry' USING ERRCODE = '40001';
            END IF;
            RETURN NEW;
        END $$;
        CREATE CONSTRAINT TRIGGER {fixture} AFTER INSERT ON import_operation
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
            WHEN (NEW.status = 'SUCCESS' AND NEW.file_name IN ('{reject}', '{retry}', '{hold}'))
            EXECUTE FUNCTION {fixture}();
    """)
    totals = """SELECT (SELECT count(*) FROM person), (SELECT count(*) FROM coordinates),
                       (SELECT count(*) FROM location), (SELECT count(*) FROM person_change)"""
    try:
        with TemporaryDirectory() as tmp:
            output = Path(tmp) / 'object'
            before = sql(totals)
            start = args.server_log.stat().st_size
            upload(args.base_url, token, reject, body, 400)
            assert sql(totals) == before
            assert sql(f"SELECT status, storage_key IS NULL FROM import_operation WHERE file_name='{reject}'") == 'FAILED|t'
            with args.server_log.open('rb') as log:
                log.seek(start)
                keys = re.findall(r'S3 \| Файл сохранён \| бакет=\S+ \| ключ=(imports/[0-9a-f-]+)', log.read().decode())
            assert len(keys) == 1, keys
            assert object_request('GET', keys[0], output) == 404
            assert sql(f"SELECT count(*) FROM pending_import_file WHERE storage_key='{keys[0]}'") == '0'
            print('PostgreSQL rejected PREPARE after S3 PUT: rows rolled back, S3 object removed.')

            start = args.server_log.stat().st_size
            upload(args.base_url, token, retry, body, 200)
            with args.server_log.open('rb') as log:
                log.seek(start)
                retry_log = log.read().decode()
            assert retry_log.count('S3 | Файл сохранён') == 1
            assert sql(f"SELECT last_value FROM {fixture}_attempt") == '2'
            assert sql(f"SELECT count(*) FROM person WHERE name='{fixture}'") == '1'
            key = sql(f"SELECT storage_key FROM import_operation WHERE file_name='{retry}' AND status='SUCCESS'")
            retry_line = re.search(r'2PC \| Повтор \| ключ=' + re.escape(key)
                                   + r' \| requestId=([0-9a-f-]+) \| SQLState=40001 \| попытка=2', retry_log)
            assert retry_line, retry_log
            context = f"ключ={key} | requestId={retry_line.group(1)}"
            assert f'2PC | Фаза 1 PREPARE | {context} | попытка=1' in retry_log
            assert f'2PC | Фаза 1 PREPARE | {context} | попытка=2' in retry_log
            operation_id = sql(f"SELECT id FROM import_operation WHERE storage_key='{key}'")
            assert f'2PC | Решение COMMIT зафиксировано | {context} | operationId={operation_id}' in retry_log
            assert 'operationId=' not in retry_log[:retry_log.index('2PC | Решение COMMIT зафиксировано')]
            assert object_request('GET', key, output) == 200 and output.read_bytes() == body
            assert sql(f"SELECT count(*) FROM pending_import_file WHERE storage_key='{key}'") == '0'
            assert object_request('GET', key + '?tagging', output) == 200
            assert 'COMMITTED' in [element.text for element in ElementTree.parse(output).iter()]
            print('Serialization retry: one committed Person, one history entry and original bytes in S3.')

            # Observe phase 1 through a separate SQL session while the deferred trigger holds the transaction.
            hold_name = fixture + '_held'
            held_body = json.dumps([{'name': hold_name, 'coordinates': {'x': '46', 'y': '1'},
                                     'location': {'x': str(int(run, 16)), 'y': '3', 'z': '1'},
                                     'height': '170', 'hairColor': 'BLACK'}]).encode()
            start = args.server_log.stat().st_size
            with ThreadPoolExecutor(max_workers=1) as executor:
                future = executor.submit(upload, args.base_url, token, hold, held_body, 200)
                limit = monotonic() + 6
                held_key = None
                while held_key is None:
                    with args.server_log.open('rb') as log:
                        log.seek(start)
                        match = re.search(r'S3 \| Файл сохранён \| бакет=\S+ \| ключ=(imports/[0-9a-f-]+)', log.read().decode())
                    if match:
                        held_key = match.group(1)
                    else:
                        assert monotonic() < limit, 'Prepare did not reach S3'
                        sleep(0.1)
                assert sql(f"SELECT decision FROM pending_import_file WHERE storage_key='{held_key}'") == 'PREPARING'
                assert sql(f"SELECT count(*) FROM person WHERE name='{hold_name}'") == '0'
                assert sql(f"SELECT count(*) FROM import_operation WHERE file_name='{hold}'") == '0'
                assert object_request('GET', held_key + '?tagging', output) == 200
                assert 'PREPARED' in [element.text for element in ElementTree.parse(output).iter()]
                assert future.result()['imported'] == 1
            assert sql(f"SELECT count(*) FROM person WHERE name='{hold_name}'") == '1'
            assert object_request('GET', held_key, output) == 200 and output.read_bytes() == held_body
            assert object_request('GET', held_key + '?tagging', output) == 200
            assert 'COMMITTED' in [element.text for element in ElementTree.parse(output).iter()]
            print('Observed PREPARED before SQL commit, then COMMITTED with visible Person and original file.')

            # State left if the process dies after PUT but before the SQL commit.
            orphan = 'imports/test-recovery-' + run
            assert object_request('PUT', orphan, output, body) == 200
            sql(f"INSERT INTO pending_import_file(storage_key, created_at) VALUES ('{orphan}', now() - interval '6 minutes')")
            # Emulate losing phase 2 after the database already decided COMMIT.
            tag_xml = b'<Tagging xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><TagSet><Tag><Key>import-state</Key><Value>PREPARED</Value></Tag></TagSet></Tagging>'
            assert object_request('PUT', key + '?tagging', output, tag_xml) == 200
            sql(f"INSERT INTO pending_import_file(storage_key, decision) VALUES ('{key}', 'COMMIT')")
            deadline = monotonic() + 85
            while sql(f"SELECT count(*) FROM pending_import_file WHERE storage_key IN ('{orphan}', '{key}')") != '0':
                assert monotonic() < deadline, 'Recovery did not clear the abandoned reservation'
                sleep(1)
            assert object_request('GET', orphan, output) == 404
            assert object_request('GET', key, output) == 200 and output.read_bytes() == body
            assert object_request('GET', key + '?tagging', output) == 200
            assert 'COMMITTED' in [element.text for element in ElementTree.parse(output).iter()]
            print('Recovery timer finalized COMMIT and ABORT, preserving only committed object.')
    finally:
        sql(f'DROP TRIGGER {fixture} ON import_operation; DROP FUNCTION {fixture}(); DROP SEQUENCE {fixture}_attempt;')


if __name__ == '__main__':
    main()
