"""Fail closed on missing phases, stale evidence or an extra request."""

import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


PHASES = ('chat', 'restart', 'disconnect', 'gateway', 'reopen')


def check(root, sha):
    result = (root / 'result.txt').read_text().splitlines()
    if result != [f'sha={sha}', 'phase=reopen', 'status=0']:
        raise ValueError('Wrong commit or incomplete smoke')
    steps = (root / 'steps.txt').read_text().splitlines()
    if [s for s in steps if s.startswith('passed ')] != [f'passed {phase}' for phase in PHASES]:
        raise ValueError('Missing phase confirmation')
    actual = [json.loads(row) for row in (root / 'requests.jsonl').read_text().splitlines()]
    history = ['user:First101', 'assistant:ReplyFirst101', 'user:Hold202', 'assistant:Partial202',
               'user:Edited303', 'assistant:ReplyEdited303', 'user:Last404']
    expected = [{'phase': 'chat', 'history': history[:n], 'valid': True} for n in (1, 3, 5, 7)]
    dropped = history + ['assistant:ReplyLast404', 'user:Drop505']
    expected.append({'phase': 'disconnect', 'history': dropped, 'valid': True})
    expected.append({'phase': 'gateway', 'history': dropped + ['assistant:Broken505', 'user:Gateway502'], 'valid': True})
    if actual != expected:
        raise ValueError('Unexpected request history')
    for phase in ('paused', *PHASES):
        if not (root / f'{phase}.png').read_bytes().startswith(b'\x89PNG\r\n\x1a\n'):
            raise ValueError(f'Invalid screenshot: {phase}')
        tree = ET.parse(root / f'{phase}.xml')
        if tree.find('.//node') is None:
            raise ValueError(f'Empty UI tree: {phase}')
        # Inspect the saved English AVD evidence too. Incomplete output is not an error card.
        if phase not in ('disconnect', 'gateway') and tree.find('.//node[@content-desc="Dismiss error"]') is not None:
            raise ValueError(f'Unexpected error card: {phase}')


if __name__ == '__main__':
    check(Path(sys.argv[1]), sys.argv[2])
    print('PASS: chat, stop, queue edit/resume, partial disconnect, HTTP 502, six requests, cold reopen')
