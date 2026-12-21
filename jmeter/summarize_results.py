#!/usr/bin/env python3
"""Summarize CSV/XML JTL and fail on errors or an incomplete run. No tokens/bodies are copied."""
import argparse
import csv
import hashlib
import json
import re
from collections import Counter, defaultdict
from pathlib import Path
import xml.etree.ElementTree as ET


def samples(path):
    with path.open(encoding='utf-8-sig') as stream:
        first = stream.read(1)
    if first == '<':
        for _, node in ET.iterparse(path, events=('end',)):
            if node.tag not in ('httpSample', 'sample'):
                continue
            yield {
                'label': node.get('lb', ''), 'thread': node.get('tn', ''),
                'success': node.get('s') == 'true', 'http': node.tag == 'httpSample',
                'code': node.get('rc', ''), 'elapsed': int(node.get('t', '0')),
            }
            node.clear()
    else:
        with path.open(encoding='utf-8-sig', newline='') as stream:
            for row in csv.DictReader(stream):
                yield {
                    'label': row.get('label', ''), 'thread': row.get('threadName', ''),
                    'success': row.get('success') == 'true', 'http': None,
                    'code': row.get('responseCode', ''), 'elapsed': int(row.get('elapsed', '0')),
                }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jtl', type=Path)
    parser.add_argument('--plan', type=Path, default=Path('jmeter/is1-concurrency.jmx'))
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    counts = defaultdict(lambda: {'samples': 0, 'failed': 0, 'threads': set()})
    failures = Counter()
    total = failed = http = 0
    for row in samples(args.jtl):
        group = re.sub(r' \d+-\d+$', '', row['thread'])
        counts[group]['samples'] += 1
        counts[group]['threads'].add(row['thread'])
        total += 1
        http += int(row['http'] is True)
        if not row['success']:
            failed += 1
            counts[group]['failed'] += 1
            failures[(row['label'], row['code'])] += 1
    missing = []
    plan = ET.parse(args.plan).getroot()
    for node in plan.iter():
        if node.tag not in ('ThreadGroup', 'SetupThreadGroup', 'PostThreadGroup'):
            continue
        if node.get('enabled', 'true') != 'true':
            continue
        name = node.get('testname', '')
        expected = next((int(p.text) for p in node if p.get('name') == 'ThreadGroup.num_threads'), 1)
        observed = len(counts[name]['threads'])
        if observed != expected:
            missing.append({'group': name, 'expected_threads': expected, 'observed_threads': observed})
    report = {
        'passed': total > 0 and failed == 0 and not missing,
        'samples': total, 'failed_samples': failed,
        'http_samples': http if http else None,
        'plan_sha256': hashlib.sha256(args.plan.read_bytes()).hexdigest(),
        'incomplete_groups': missing,
        'groups': {name: {**data, 'threads': len(data['threads'])} for name, data in counts.items()},
        'failures': [{'label': label, 'code': code, 'count': count}
                     for (label, code), count in failures.items()],
    }
    text = json.dumps(report, ensure_ascii=False, indent=2) + '\n'
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text)
    print(f"samples={total}, errors={failed}, incomplete_groups={len(missing)}, passed={report['passed']}")
    for item in report['failures']:
        print(f"  {item['count']} × {item['label']} (HTTP {item['code']})")
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
