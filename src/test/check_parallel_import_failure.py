#!/usr/bin/env python3
"""Ten users upload different data under the same filename; one fails after S3 PREPARE."""
import argparse
import json
import os
import re
import secrets
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier

from check_import_storage import request, upload
from check_import_transaction import object_request, sql
from check_jmeter_imports import list_keys, rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_url')
    parser.add_argument('server_log', type=Path)
    args = parser.parse_args()
    base = args.base_url.rstrip('/')
    directory = Path(os.environ['IS1_IMPORT_DEMO_DIR'])
    assert directory.is_dir() and not (directory / 'next').exists()
    assert not list(directory.glob('active-*'))
    run = secrets.token_hex(5)
    filename = f'parallel-{run}.json'
    users = {}
    for i in range(10):
        username = f'parallel_{run}_{i}'
        credentials = json.dumps({'username': username, 'password': 'ParallelTest_2026'}).encode()
        raw, _ = request(base, None, 'POST', '/auth/register', credentials, 'application/json')
        token = json.loads(raw)['token']
        data = [{'name': f'{username}_{j}', 'coordinates': {'x': '45', 'y': '1'},
                 'location': {'x': str(int(run, 16)), 'y': str(2 * i + j), 'z': '1'},
                 'height': '170', 'hairColor': 'BLACK'} for j in (1, 2)]
        users[username] = token, json.dumps(data).encode()

    barrier = Barrier(len(users))

    def submit(username):
        token, content = users[username]
        barrier.wait(timeout=15)
        return username, upload(base, token, filename, content, (200, 400), 60)

    with TemporaryDirectory() as tmp:
        output = Path(tmp) / 'object'
        previous = list_keys(output)
        offset = args.server_log.stat().st_size
        command = directory / 'command.tmp'
        command.write_text('runtime-error', encoding='utf-8')
        command.rename(directory / 'next')
        try:
            with ThreadPoolExecutor(max_workers=10) as executor:
                responses = dict(executor.map(submit, users))
        finally:
            (directory / 'next').unlink(missing_ok=True)

        operations = rows(f"""
            SELECT o.id, o.status, o.added_count, o.storage_key, u.username, u.id AS user_id
            FROM import_operation o JOIN app_user u ON o.user_id = u.id
            WHERE o.file_name = '{filename}'
        """)
        assert len(operations) == 10 and {op['username'] for op in operations} == set(users)
        successful = [op for op in operations if op['status'] == 'SUCCESS']
        failed = [op for op in operations if op['status'] == 'FAILED']
        assert len(successful) == 9 and len(failed) == 1, operations
        rejected = failed[0]
        assert rejected['storage_key'] is None and rejected['added_count'] is None
        assert 'RuntimeException' in str(responses[rejected['username']])
        failed_token, _ = users[rejected['username']]
        request(base, failed_token, 'GET', f"/imports/{rejected['id']}/file", expected=404)

        expected_people = {}
        committed_keys = set()
        for op in successful:
            owner = op['username']
            token, content = users[owner]
            key = op['storage_key']
            assert op['added_count'] == 2 and responses[owner]['operationId'] == op['id']
            assert key and key not in committed_keys
            committed_keys.add(key)
            downloaded, headers = request(base, token, 'GET', f"/imports/{op['id']}/file")
            assert downloaded == content and filename in headers['Content-Disposition']
            request(base, failed_token, 'GET', f"/imports/{op['id']}/file", expected=404)
            assert object_request('GET', key, output) == 200 and output.read_bytes() == content
            expected_people.update({record['name']: owner for record in json.loads(content)})
        people = rows(f"""
            SELECT p.name, u.username, (SELECT count(*) FROM person_change c
                WHERE c.person_id=p.id AND c.action='CREATED' AND c.actor_id=p.owner_id) AS created_entries
            FROM person p JOIN app_user u ON u.id=p.owner_id WHERE u.username LIKE 'parallel_{run}_%'
        """)
        assert len(people) == 18 and all(p['created_entries'] == 1 for p in people)
        assert {p['name']: p['username'] for p in people} == expected_people
        assert list_keys(output) == previous | committed_keys and not previous.intersection(committed_keys)
        assert sql('SELECT count(*) FROM pending_import_file') == '0'
        with args.server_log.open('rb') as log:
            log.seek(offset)
            text = log.read().decode()
        fault_keys = re.findall(r'2PC DEMO \| RuntimeException после PREPARE S3 \| ключ=(imports/[0-9a-f-]+)', text)
        assert len(fault_keys) == 1
        assert object_request('GET', fault_keys[0], output) == 404
        assert 'решение=ABORT | ключ=' + fault_keys[0] in text
        starts = re.findall(r'IMPORT \| Начало \| requestId=([0-9a-f-]+) \| userId=(\d+) \| файл='
                            + re.escape(filename), text)
        assert len(starts) == len(users) and len({request_id for request_id, _ in starts}) == len(users)
        request_ids = {int(user_id): request_id for request_id, user_id in starts}
        for operation in operations:
            request_id = request_ids[operation['user_id']]
            key = operation['storage_key'] or fault_keys[0]
            context = f"ключ={key} | requestId={request_id}"
            assert f'2PC | Фаза 1 PREPARE | {context} | попытка=1' in text
            event = ('2PC | Решение COMMIT зафиксировано' if operation['status'] == 'SUCCESS'
                     else 'IMPORT | История зафиксирована | статус=FAILED')
            assert f"{event} | {context} | operationId={operation['id']}" in text
        print('All ten request IDs matched the correct owner, S3 key and committed history entry.')
        print('10 concurrent users, same filename: 9 SUCCESS, 1 injected RuntimeException / FAILED.')
        print('18 persons and creation events, 9 exact original archives, foreign downloads rejected.')
        print('Aborted object absent, previous S3 objects preserved, no extra objects or pending decisions.')


if __name__ == '__main__':
    main()
