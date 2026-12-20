#!/usr/bin/env python3
"""Check all unit XML and enforce the project's required regression suites; never accept all-skipped green."""
import runpy
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

rootdir = Path(__file__).resolve().parents[2]
required = set(runpy.run_path(str(rootdir / 'tools/quality/regression.py'))['SUITES'])
observed = set()
total = passed = 0
for f in Path(sys.argv[1]).rglob('TEST-*.xml'):
    suite = ET.parse(f).getroot()
    name = suite.get('name', '').rsplit('.', 1)[-1]
    cases = list(suite.iter('testcase'))
    if name in required:
        if name in observed or not cases or any(c.find('skipped') is not None for c in cases):
            sys.exit('FAIL: missing, repeated or skipped mandatory suite: ' + name)
        observed.add(name)
    for c in cases:
        total += 1
        if c.find('failure') is not None or c.find('error') is not None:
            sys.exit('FAIL: a testcase failed')
        passed += c.find('skipped') is None
missing = required - observed
if not required or not passed or missing:
    sys.exit('FAIL: missing required unit/screenshot results: ' + ', '.join(sorted(missing)))
print(f'{passed}/{total} passing cases; all {len(required)} mandatory suites present, none skipped in those suites.')
