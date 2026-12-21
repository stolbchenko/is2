#!/usr/bin/env python3
"""Check JMeter's import histories, persons, audit records and actual S3 objects."""
import argparse
import json
import re
from collections import Counter
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import quote
from xml.etree import ElementTree

from check_import_transaction import object_request, sql


def list_keys(output):
    keys = set()
    token = None
    while True:
        query = '?list-type=2&prefix=imports%2F'
        if token:
            query += '&continuation-token=' + quote(token, safe='')
        assert object_request('GET', query, output) == 200
        root = ElementTree.parse(output).getroot()
        keys.update(item.text for item in root.findall('.//{*}Contents/{*}Key'))
        if root.findtext('{*}IsTruncated') != 'true':
            return keys
        token = root.findtext('{*}NextContinuationToken')
        assert token, 'Missing S3 continuation token'


def rows(statement):
    return json.loads(sql(f'SELECT COALESCE(json_agg(t), \'[]\'::json) FROM ({statement}) t'))


def expected_names(kind, run, thread, iteration):
    if kind == 'overlap':
        return {f'impc{run}', f'impu{run}_{thread}'}
    prefix = 'impok' if kind == 'crud' else 'retryok'
    return {f'{prefix}{run}_{thread}_{iteration}_a', f'{prefix}{run}_{thread}_{iteration}_b'}


def audit(run, before, output):
    history = rows(f"""
        SELECT o.id, o.file_name, o.status, o.added_count, o.storage_key, u.username
        FROM import_operation o JOIN app_user u ON u.id=o.user_id
        WHERE o.file_name LIKE 'is1-import-{run}-%'
        ORDER BY o.id
    """)
    assert len(history) == 30, history
    seen = set()
    counts = Counter()
    committed = {}
    expected_people = {}
    for operation in history:
        match = re.fullmatch(rf'is1-import-{run}-(crud|overlap|retry)-(\d+)-(\d+)\.json', operation['file_name'])
        assert match, operation
        kind, thread, iteration = match.groups()
        identity = kind, int(thread)
        assert identity not in seen and 1 <= int(thread) <= 10
        seen.add(identity)
        owner = f'user{run}_{thread}'
        assert operation['username'] == owner, operation
        status = operation['status']
        counts[kind, status] += 1
        if status == 'FAILED':
            assert kind == 'overlap' and operation['storage_key'] is None and operation['added_count'] is None
            continue
        assert status == 'SUCCESS' and operation['added_count'] == 2
        key = operation['storage_key']
        assert key and key.startswith('imports/') and key not in committed and key not in before
        expected = expected_names(kind, run, thread, iteration)
        assert object_request('GET', key, output) == 200
        data = json.loads(output.read_bytes())
        assert len(data) == 2 and {record['name'] for record in data} == expected
        assert object_request('GET', key + '?tagging', output) == 200
        tags = {tag.findtext('{*}Key'): tag.findtext('{*}Value')
                for tag in ElementTree.parse(output).getroot().findall('.//{*}Tag')}
        assert tags.get('import-state') == 'COMMITTED', (key, tags)
        committed[key] = operation
        assert not expected.intersection(expected_people)
        expected_people.update({name: owner for name in expected})

    assert counts == Counter({('crud', 'SUCCESS'): 10, ('overlap', 'SUCCESS'): 1,
                              ('overlap', 'FAILED'): 9, ('retry', 'SUCCESS'): 10}), counts
    persons = rows(f"""
        SELECT p.name, u.username,
          (SELECT count(*) FROM person_change c WHERE c.person_id=p.id AND c.action='CREATED'
             AND c.actor_id=p.owner_id) AS created_entries
        FROM person p JOIN app_user u ON u.id=p.owner_id
        WHERE p.name LIKE 'impc{run}%' OR p.name LIKE 'impu{run}%'
           OR p.name LIKE 'impok{run}%' OR p.name LIKE 'retryok{run}%'
    """)
    assert len(persons) == 42
    assert {row['name']: row['username'] for row in persons} == expected_people
    assert all(row['created_entries'] == 1 for row in persons)
    after = list_keys(output)
    assert before <= after, 'A pre-existing S3 key was lost'
    assert after - before == set(committed), (after - before - set(committed), set(committed) - after)
    assert sql('SELECT count(*) FROM pending_import_file') == '0', '2PC journal has unfinished decisions'

    print(f'Run {run}: 30 imports; SUCCESS=21, FAILED=9; 42 persons and 42 creation journal entries.')
    print('Group 4: overlap SUCCESS=1 / FAILED=9; independent imports SUCCESS=10.')
    print('S3: 21 new distinct objects, original names match PostgreSQL, all tags COMMITTED.')
    print('S3: no orphan objects, previous keys preserved; pending_import_file=0.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--snapshot', type=Path, help='Store current S3 import keys before JMeter')
    mode.add_argument('--jmeter-log', type=Path, help='JMeter log containing IS1_JMETER_RUN')
    parser.add_argument('--before', type=Path, help='Snapshot taken before this run')
    args = parser.parse_args()
    with TemporaryDirectory() as tmp:
        output = Path(tmp) / 'response'
        if args.snapshot:
            keys = sorted(list_keys(output))
            args.snapshot.write_text(json.dumps(keys))
            print(f'S3 snapshot: {len(keys)} existing import keys.')
        else:
            assert args.before, '--before is required to verify absence of extra S3 objects'
            before = set(json.loads(args.before.read_text()))
            matches = re.findall(r'IS1_JMETER_RUN=(\d+)', args.jmeter_log.read_text(encoding='utf-8'))
            assert len(set(matches)) == 1 and matches, 'Use a separate JMeter log for one run'
            audit(matches[0], before, output)


if __name__ == '__main__':
    main()
