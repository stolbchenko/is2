#!/usr/bin/env python3
"""Exercise L2 through WildFly using a dedicated, uncached Person fixture."""

import argparse
import json
import os
import re
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def request(base, token, method, path, body=None, expected=200):
    headers = {'Authorization': f'Bearer {token}', 'Accept': 'application/json'}
    if body is not None:
        headers['Content-Type'] = 'application/json'
    data = None if body is None else json.dumps(body).encode()
    try:
        response = urlopen(Request(base + path, data=data, headers=headers, method=method), timeout=10)
    except HTTPError as error:
        response = error
    with response:
        payload = response.read()
        assert response.status == expected, f'{method} {path}: {response.status}, {payload!r}'
        return json.loads(payload) if payload else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_url', help='For example http://localhost:8080/is1/api')
    parser.add_argument('person_id', type=int, help='Dedicated fixture ID. This test updates and deletes it.')
    parser.add_argument('server_log', type=Path)
    args = parser.parse_args()
    base = args.base_url.rstrip('/')
    admin = os.environ['IS1_TEST_ADMIN_TOKEN']
    user = os.environ['IS1_TEST_USER_TOKEN']
    statistics = '/cache/statistics'
    person = f'/persons/{args.person_id}'

    def call(method, path, body=None, expected=200):
        return request(base, admin, method, path, body, expected)

    log_start = args.server_log.stat().st_size
    marker = 'JPA L2 cache | Infinispan/Person | PersonResource.byId |'

    def log_entries():
        with args.server_log.open('rb') as log:
            log.seek(log_start)
            return [line for line in log.read().decode().splitlines() if marker in line]

    def check_entry(line, previous, current):
        counts = re.search(r'за интервал hits=([+]\d+), misses=([+]\d+) \| всего hits=(\d+), misses=(\d+)$', line)
        assert counts, line
        assert tuple(map(int, counts.groups())) == (
            current['hits'] - previous['hits'], current['misses'] - previous['misses'],
            current['hits'], current['misses']), line

    before = call('GET', statistics)
    request(base, user, 'GET', statistics, expected=403)
    request(base, user, 'PUT', statistics, {'loggingEnabled': True}, expected=403)
    call('PUT', statistics, {}, expected=400)
    try:
        assert call('PUT', statistics, {'loggingEnabled': True})['loggingEnabled']
        original = call('GET', person)
        cold = call('GET', statistics)
        assert cold['misses'] > before['misses'], (before, cold)
        entries = log_entries()
        assert len(entries) == 1, entries
        check_entry(entries[0], before, cold)

        assert call('GET', person) == original
        warm = call('GET', statistics)
        assert warm['hits'] > cold['hits'], (cold, warm)
        assert warm['misses'] == cold['misses'], (cold, warm)
        entries = log_entries()
        assert len(entries) == 2, entries
        check_entry(entries[1], cold, warm)

        assert not call('PUT', statistics, {'loggingEnabled': False})['loggingEnabled']
        call('GET', person)
        quiet = call('GET', statistics)
        assert quiet['hits'] > warm['hits'], (warm, quiet)
        assert log_entries() == entries

        update = {key: original[key] for key in ('name', 'eyeColor', 'hairColor', 'nationality', 'version')}
        update.update(coordinatesId=original['coordinates']['id'], locationId=original['location']['id'],
                      height='182' if original['height'] != '182' else '183')
        changed = call('PUT', person, update)
        assert changed['version'] == original['version'] + 1
        assert call('GET', person) == changed
        call('PUT', person, update, expected=409)
        call('DELETE', f"{person}?version={changed['version']}", expected=204)
        call('GET', person, expected=404)
    finally:
        call('PUT', statistics, {'loggingEnabled': before['loggingEnabled']})
    print(f"L2 cache verified: cold misses {cold['misses'] - before['misses']}, "
          f"subsequent hits {quiet['hits'] - cold['hits']}, two CDI entries matched counters; "
          "authorization, update, stale version and deletion verified.")


if __name__ == '__main__':
    main()
