"""Fail closed on missing phases, stale evidence or an extra request."""

import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


PHASES = ('chat', 'restart', 'disconnect', 'gateway', 'reopen')


def check(root, sha, version='faults'):
    # Device runs always use the current contract. Only the collector selects a
    # historical contract, based on the run's SHA, never on missing phases.
    if version not in ('users', 'history', 'faults', 'originals', 'originals_9'):
        raise ValueError('Unsupported smoke report version')
    phases = PHASES if version == 'faults' else ('chat', 'restart')
    if version in ('originals', 'originals_9'):
        phases = PHASES + ('supplement', 'verify')
    result = (root / 'result.txt').read_text().splitlines()
    if result != [f'sha={sha}', f'phase={phases[-1]}', 'status=0']:
        raise ValueError('Wrong commit or incomplete smoke')
    steps = (root / 'steps.txt').read_text().splitlines()
    if [s for s in steps if s.startswith('passed ')] != [f'passed {phase}' for phase in phases]:
        raise ValueError('Missing phase confirmation')
    actual = [json.loads(row) for row in (root / 'requests.jsonl').read_text().splitlines()]
    history = ['user:First101', 'assistant:ReplyFirst101', 'user:Hold202', 'assistant:Partial202',
               'user:Edited303', 'assistant:ReplyEdited303', 'user:Last404']
    expected = [{'history': history[:n], 'valid': True} for n in (1, 3, 5, 7)]
    if version == 'users':
        users = [text.removeprefix('user:') for text in history[::2]]
        expected = [{'users': users[:n], 'valid': True} for n in range(1, 5)]
    elif version in ('faults', 'originals', 'originals_9'):
        expected = [{'phase': 'chat', **row} for row in expected]
        dropped = history + ['assistant:ReplyLast404', 'user:Drop505']
        expected.append({'phase': 'disconnect', 'history': dropped, 'valid': True})
        expected.append({'phase': 'gateway', 'history': dropped + ['assistant:Broken505', 'user:Gateway502'], 'valid': True})
    if version in ('originals', 'originals_9'):
        markers = [line.split()[1] for line in steps if line.startswith('originals ')]
        if len(markers) != 2 or markers[0] != markers[1] or len(set(markers[0].split(':'))) != 4:
            raise ValueError('Missing or changed original identities')
        tool = expected[-1]['history'] + ['user:Check606', 'assistant:Reading606', 'tool:clock606',
                                          'user:Limit616', 'assistant:Answer606', 'user:Queue707']
        expected += [{'phase': 'supplement', 'history': tool[:n], 'valid': True} for n in (-5, -2, None)]
        if version == 'originals':
            if 'followup verified' not in steps:
                raise ValueError('Missing reopened follow-up confirmation')
            expected.append({'phase': 'verify', 'history': tool + ['assistant:Done707', 'user:Follow808'], 'valid': True})
    if actual != expected:
        raise ValueError('Unexpected request history')
    for phase in ('paused', *phases):
        if not (root / f'{phase}.png').read_bytes().startswith(b'\x89PNG\r\n\x1a\n'):
            raise ValueError(f'Invalid screenshot: {phase}')
        tree = ET.parse(root / f'{phase}.xml')
        if tree.find('.//node') is None:
            raise ValueError(f'Empty UI tree: {phase}')
        # Inspect the saved English AVD evidence too. Incomplete output is not an error card.
        if (version in ('faults', 'originals', 'originals_9') and phase not in ('disconnect', 'gateway')
                and tree.find('.//node[@content-desc="Dismiss error"]') is not None):
            raise ValueError(f'Unexpected error card: {phase}')


if __name__ == '__main__':
    version = sys.argv[3] if len(sys.argv) == 4 else 'faults'
    check(Path(sys.argv[1]), sys.argv[2], version)
    if version == 'originals':
        print('PASS: isolated v2, seven phases, ten requests, tool + supplement, distinct queue, cold reopen + follow-up without auto-replay')
    elif version == 'originals_9':
        print('PASS: legacy isolated v2 (originals_9), seven phases, nine requests, tool + supplement, distinct queue, cold reopen')
    elif version == 'faults':
        print('PASS: chat, stop, queue edit/resume, partial disconnect, HTTP 502, six requests, cold reopen')
    else:
        print(f'PASS: legacy smoke ({version}), four requests and restart only; no fault or error-card checks')
