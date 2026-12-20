#!/usr/bin/env python3
"""Check am instrument -w -r machine status; Android treats skips as nonfatal so verify every named case explicitly."""
import sys
from pathlib import Path

def passed_cases(text):
    finished = []
    bundle = {}
    codes = []
    for line in text.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: '):
            k, _, v = line[len('INSTRUMENTATION_STATUS: '):].partition('=')
            bundle[k] = v
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            code = int(line.rsplit(' ', 1)[-1])
            if code < 0:
                raise ValueError(f'failure/skip status: {code}')
            if code == 0:
                finished.append(bundle.get('class', '') + '#' + bundle.get('test', ''))
            bundle = {}
        elif line.startswith('INSTRUMENTATION_CODE: '):
            codes.append(int(line.rsplit(' ', 1)[-1]))
    if codes != [-1]:
        raise ValueError('incomplete instrumentation run')
    return sorted(finished)

if __name__ == '__main__':
    expected = sorted(sys.argv[2].split(','))
    try:
        actual = passed_cases(Path(sys.argv[1]).read_text())
        if actual != expected:
            raise ValueError('executed cases do not match selection')
    except ValueError as exc:
        sys.exit(f'FAIL: {exc}')
    print(f'{len(expected)} required device cases passed, none skipped.')
