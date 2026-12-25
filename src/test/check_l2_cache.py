#!/usr/bin/env python3
"""Exercise L2 through WildFly using a dedicated, uncached Person fixture."""

import argparse
import json
import os
import re
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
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
    parser.add_argument('--cold-person-id', type=int,
                        help='Second uncached fixture with its own coordinates and location for parallel reads')
    args = parser.parse_args()
    if args.cold_person_id == args.person_id:
        parser.error('The parallel read needs a different person ID')
    base = args.base_url.rstrip('/')
    admin = os.environ['IS1_TEST_ADMIN_TOKEN']
    user = os.environ['IS1_TEST_USER_TOKEN']
    statistics = '/cache/statistics'
    person = f'/persons/{args.person_id}'

    def call(method, path, body=None, expected=200):
        return request(base, admin, method, path, body, expected)

    log_start = args.server_log.stat().st_size
    entities = {'Person', 'Coordinates', 'Location'}
    marker = 'JPA L2 cache | '

    def log_entries():
        with args.server_log.open('rb') as log:
            log.seek(log_start)
            return [line for line in log.read().decode().splitlines()
                    if marker in line and ' | PersonResource.byId |' in line]

    def check_entries(lines, expected_ids, previous, current):
        assert len(lines) == len(entities) * len(expected_ids), lines
        calls = {}
        call_ids = {}
        for line in lines:
            match = re.search(r'JPA L2 cache \| (\w+) \| PersonResource.byId \| '
                              r'callId=([0-9a-f-]+) \| personId=(\d+) \| '
                              r'EclipseLink за вызов hits=(\d+), misses=(\d+) \| '
                              r'Infinispan всего hits=(\d+), misses=(\d+)$', line)
            assert match, line
            entity, call_id, person_id = match.groups()[:3]
            person_id = int(person_id)
            assert call_ids.setdefault(person_id, call_id) == call_id, line
            counts = calls.setdefault(person_id, {})
            assert entity not in counts, line
            hits, misses, total_hits, total_misses = map(int, match.groups()[3:])
            counts[entity] = (hits, misses)
            old = previous['entities'][entity]
            new = current['entities'][entity]
            assert old['hits'] <= total_hits <= new['hits'], line
            assert old['misses'] <= total_misses <= new['misses'], line
            if len(expected_ids) == 1:
                assert (total_hits, total_misses) == (new['hits'], new['misses']), line
        assert set(calls) == expected_ids and len(set(call_ids.values())) == len(expected_ids), calls
        for counts in calls.values():
            assert set(counts) == entities, counts
        return calls

    def check_parallel(previous):
        barrier = Barrier(2)

        def read(person_id):
            barrier.wait(timeout=5)
            return call('GET', f'/persons/{person_id}')

        with ThreadPoolExecutor(max_workers=2) as workers:
            results = list(workers.map(read, (args.person_id, args.cold_person_id)))
        assert results[0] == original and results[1]['id'] == args.cold_person_id
        current = call('GET', statistics)
        check_totals(current)
        calls = check_entries(log_entries()[len(entries):], {args.person_id, args.cold_person_id},
                              previous, current)
        hot_hits, hot_misses = calls[args.person_id]['Person']
        cold_hits, cold_misses = calls[args.cold_person_id]['Person']
        assert hot_hits > 0 and hot_misses == 0, calls
        assert cold_hits == 0 and cold_misses > 0, calls
        assert current['hits'] > previous['hits'] and current['misses'] > previous['misses']
        print(f"Parallel reads: Person {args.person_id} hits={hot_hits}, misses={hot_misses}; "
              f"Person {args.cold_person_id} hits={cold_hits}, misses={cold_misses}.")
        return current

    def check_totals(snapshot):
        assert set(snapshot['entities']) == entities, snapshot
        for counter in ('hits', 'misses'):
            assert snapshot[counter] == sum(row[counter] for row in snapshot['entities'].values()), snapshot

    before = call('GET', statistics)
    check_totals(before)
    request(base, user, 'GET', statistics, expected=403)
    request(base, user, 'PUT', statistics, {'loggingEnabled': True}, expected=403)
    call('PUT', statistics, {}, expected=400)
    try:
        assert call('PUT', statistics, {'loggingEnabled': True})['loggingEnabled']
        original = call('GET', person)
        cold = call('GET', statistics)
        check_totals(cold)
        for entity in entities:
            assert cold['entities'][entity]['misses'] > before['entities'][entity]['misses'], (before, cold)
        entries = log_entries()
        calls = check_entries(entries, {args.person_id}, before, cold)
        assert all(misses > 0 for hits, misses in calls[args.person_id].values()), calls

        assert call('GET', person) == original
        warm = call('GET', statistics)
        check_totals(warm)
        assert warm['entities']['Person']['hits'] > cold['entities']['Person']['hits'], (cold, warm)
        assert warm['misses'] == cold['misses'], (cold, warm)
        entries = log_entries()
        assert len(entries) == 2 * len(entities), entries
        calls = check_entries(entries[len(entities):], {args.person_id}, cold, warm)
        hits, misses = calls[args.person_id]['Person']
        assert hits > 0 and misses == 0, calls
        if args.cold_person_id is not None:
            warm = check_parallel(warm)
            entries = log_entries()

        assert not call('PUT', statistics, {'loggingEnabled': False})['loggingEnabled']
        call('GET', person)
        quiet = call('GET', statistics)
        check_totals(quiet)
        assert quiet['entities']['Person']['hits'] > warm['entities']['Person']['hits'], (warm, quiet)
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
          f"subsequent hits {quiet['hits'] - cold['hits']}, {len(entries)} CDI entries verified; "
          "authorization, update, stale version and deletion verified.")


if __name__ == '__main__':
    main()
