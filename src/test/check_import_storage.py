#!/usr/bin/env python3
"""Exercise multipart import and S3 downloads through a deployed test application."""

import argparse
import json
import os
import re
import secrets
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import unquote
from urllib.request import Request, urlopen


def request(base, token, method, path, body=None, content_type=None, expected=200, timeout=20):
    headers = {'Authorization': f'Bearer {token}'} if token else {}
    if content_type:
        headers['Content-Type'] = content_type
    try:
        response = urlopen(Request(base + path, data=body, headers=headers, method=method), timeout=timeout)
    except HTTPError as error:
        response = error
    with response:
        content = response.read()
        allowed = expected if isinstance(expected, tuple) else (expected,)
        assert response.status in allowed, f'{method} {path}: {response.status}, {content!r}'
        return content, response.headers


def upload(base, token, filename, content, expected, timeout=20):
    boundary = secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            'Content-Type: application/json\r\n\r\n').encode() + content + f'\r\n--{boundary}--\r\n'.encode()
    response, _ = request(base, token, 'POST', '/persons/import', body,
                          f'multipart/form-data; boundary={boundary}', expected, timeout)
    return json.loads(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_url', help='For example http://localhost:8080/is1/api')
    parser.add_argument('--server-log', type=Path, help='WildFly log on a dedicated, idle test server')
    args = parser.parse_args()
    base = args.base_url.rstrip('/')
    owner = os.environ['IS1_TEST_OWNER_TOKEN']
    outsider = os.environ['IS1_TEST_USER_TOKEN']
    admin = os.environ['IS1_TEST_ADMIN_TOKEN']
    run = secrets.token_hex(4)
    filename = f'import-{run}.json'
    valid = json.dumps([{
        'name': f'S3 fixture {run}',
        'coordinates': {'x': '45', 'y': '1'},
        'hairColor': 'BLACK',
        'location': {'x': str(int(run, 16)), 'y': '1', 'z': '1'},
        'height': '170',
    }], indent=2).replace('\n', '\r\n').encode() + b'\r\n'
    invalid = b'{"unfinished":\r\n'
    log_start = args.server_log.stat().st_size if args.server_log else 0

    ok = upload(base, owner, filename, valid, 200)
    assert ok['imported'] == 1
    failure = upload(base, owner, filename, invalid, 400)
    assert failure['errors']

    raw, _ = request(base, owner, 'GET', '/imports?size=100')
    rows = {op['status']: op for op in json.loads(raw)['items'] if op['fileName'] == filename}
    assert rows['SUCCESS']['id'] == ok['operationId']
    assert rows['FAILED']['addedCount'] is None
    assert not rows['FAILED']['fileAvailable']
    request(base, owner, 'GET', f"/imports/{rows['FAILED']['id']}/file", expected=404)
    assert rows['SUCCESS']['fileAvailable']
    assert 'storageKey' not in rows['SUCCESS']
    path = f"/imports/{rows['SUCCESS']['id']}/file"
    for token in (owner, admin):
        content, headers = request(base, token, 'GET', path)
        assert content == valid
        assert headers.get_content_type() == 'application/octet-stream'
        assert unquote(headers['Content-Disposition'].split("filename*=UTF-8''")[-1]) == filename
    request(base, outsider, 'GET', path, expected=404)
    request(base, None, 'GET', path, expected=401)
    if args.server_log:
        with args.server_log.open('rb') as log:
            log.seek(log_start)
            lines = log.read().decode()
        pattern = (r'S3 \| Файл (сохранён|прочитан) \| бакет=([^ |]+) \| '
                   r'ключ=(imports/[0-9a-f-]+)(?: \| requestId=[0-9a-f-]+)?'
                   r'(?: \| operationId=\d+)? \| байт=(\d+)')
        events = re.findall(pattern, lines)
        writes = [event[1:] for event in events if event[0] == 'сохранён']
        reads = [event[1:] for event in events if event[0] == 'прочитан']
        assert [int(size) for _, _, size in writes] == [len(valid)], events
        assert reads == [writes[0], writes[0]], events
        starts = re.findall(r'IMPORT \| Начало \| requestId=([0-9a-f-]+) \| userId=(\d+) \| файл='
                            + re.escape(filename), lines)
        assert len(starts) == 2 and starts[0][0] != starts[1][0], starts
        assert starts[0][1] == starts[1][1], starts
        key = writes[0][1]
        success = f"ключ={key} | requestId={starts[0][0]}"
        committed = f"{success} | operationId={ok['operationId']}"
        assert f'2PC | Фаза 1 PREPARE | {success} | попытка=1' in lines
        assert f'2PC | Решение COMMIT зафиксировано | {committed}' in lines
        assert f'Фаза COMMIT подтверждена | бакет={writes[0][0]} | {committed}' in lines
        assert f"статус=FAILED | requestId={starts[1][0]} | operationId={rows['FAILED']['id']}" in lines
        assert lines.count(f"ключ={key} | operationId={ok['operationId']} | байт={len(valid)}") == 2
    print('S3 import verified: original bytes, failed import, same names, owner/admin access and private downloads.')


if __name__ == '__main__':
    main()
