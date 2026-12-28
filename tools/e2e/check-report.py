"""Fail closed on missing phases, stale evidence or an extra request."""

import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def check(root, sha):
    result = (root / 'result.txt').read_text().splitlines()
    if result != [f'sha={sha}', 'phase=restart', 'status=0']:
        raise ValueError('Wrong commit or incomplete smoke')
    steps = (root / 'steps.txt').read_text().splitlines()
    if [s for s in steps if s.startswith('passed ')] != ['passed chat', 'passed restart']:
        raise ValueError('Missing phase confirmation')
    actual = [json.loads(row) for row in (root / 'requests.jsonl').read_text().splitlines()]
    history = ['user:First101', 'assistant:ReplyFirst101', 'user:Hold202', 'assistant:Partial202',
               'user:Edited303', 'assistant:ReplyEdited303', 'user:Last404']
    if actual != [{'history': history[:n], 'valid': True} for n in (1, 3, 5, 7)]:
        raise ValueError('Unexpected request history')
    for phase in ('paused', 'chat', 'restart'):
        if not (root / f'{phase}.png').read_bytes().startswith(b'\x89PNG\r\n\x1a\n'):
            raise ValueError(f'Invalid screenshot: {phase}')
        if ET.parse(root / f'{phase}.xml').find('.//node') is None:
            raise ValueError(f'Empty UI tree: {phase}')


if __name__ == '__main__':
    check(Path(sys.argv[1]), sys.argv[2])
    print('PASS: chat, stop, queue edit/resume, four requests, cold restart')
