"""No account needed. Run as a script for the full socket + official JVM adapter rehearsal."""
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'context-c031'))
import blind
import channel
import transport


def simulate(lane, number):
    if lane == 'flash':
        return dict(id=f'chat{number}', model='deepseek-v4.1-flash', object='chat.completion', created=1,
                    choices=[dict(index=0, finish_reason='stop', message=dict(role='assistant', content='OK'))],
                    usage=dict(prompt_tokens=3600, completion_tokens=2, total_tokens=3602,
                               prompt_cache_hit_tokens=512, prompt_cache_miss_tokens=3088))
    return dict(id=f'resp_{number}', model='gpt-6.3-astra', status='completed', object='response',
                output=[dict(type='reasoning', id=f'rs_{number}', encrypted_content='blob', summary=[]),
                        dict(type='message', role='assistant', status='completed',
                             content=[dict(type='output_text', text='OK')])],
                usage=dict(input_tokens=3700, output_tokens=90, total_tokens=3790,
                           input_tokens_details=dict(cached_tokens=256), output_tokens_details=dict(reasoning_tokens=88)))


def rehearse(lanes, *, timing=False):
    with tempfile.TemporaryDirectory(dir=blind.ROOT / 'build') as tmp:
        root = Path(tmp)
        for lane in lanes:
            safe = root / (lane + '-safe')
            private = root / lane
            if lane == 'probe':
                private.mkdir()
            else:
                raw = blind.snapshot(private)
                blind.require(blind.sha256(raw) == blind.PUBLIC)
                (private / 'snapshot.json').write_bytes(raw)
            sent = []

            def fake(wire, timeout):
                assert 0 < timeout <= 600
                if lane == 'probe':
                    assert not sent and b'CompactReads' not in wire and b'Kotlin' not in wire
                sent.append(len(wire))
                return 200, json.dumps(simulate(lane, len(sent))).encode()

            try:
                rows = transport.run(private, safe, lane, fake, timing=timing)
            except Exception:
                print(lane, 'rehearsal failed, requests:', len(sent), flush=True)
                raise
            blind.require(len(sent) == (1 if lane == 'probe' else 6))
            blind.require(all(row['changedFiles'] == 0 and row['modelSteps'] == 3 for row in rows))
            if timing:
                blind.require([r['arm'] for r in rows] == ['F', 'F96_FIRST'])
                blind.require(all(not r['heldSteps'] for r in rows))
                with unittest.TestCase().assertRaises(ValueError):
                    transport.reconcile(private, safe, lane)
            if rows:
                (private / f"trial{rows[-1]['trial']}/report.json").unlink()
                with unittest.TestCase().assertRaises(FileNotFoundError):
                    transport.reconcile(private, safe, lane, timing=timing)
                blind.require(transport.reconcile(private, safe, lane, partial=True, timing=timing) == rows[:1])
            print(lane, 'offline posts:', len(sent), 'rows:', len(rows), flush=True)


def stalled_control():
    # One fully metered but unadopted response ends F, then EDGE starts clean in the same worker.
    with tempfile.TemporaryDirectory(dir=blind.ROOT / 'build') as tmp:
        private = Path(tmp) / 'flash'
        safe = Path(tmp) / 'safe'
        raw = blind.snapshot(private)
        (private / 'snapshot.json').write_bytes(raw)
        posts = []

        def stuck(wire, timeout):
            posts.append(len(wire))
            n = len(posts)
            item = simulate('flash', n)
            if n <= 6:
                calls = [dict(type='function', id=f'local-{n}-{i}', function=dict(name='workspace_search',
                         arguments=json.dumps(dict(query=f'private-test-{i}')))) for i in range(3)]
                item['choices'] = [dict(index=0, finish_reason='tool_calls',
                                        message=dict(role='assistant', content=None, tool_calls=calls))]
            if n in (5, 6):
                blind.require(b'Repeated read-only group skipped' in wire and f'[notice {n - 4}]'.encode() in wire)
            if n > 6:
                blind.require(b'private-test-' not in wire and b'Repeated read-only group skipped' not in wire)
            return 200, json.dumps(item).encode()

        stopped, completed = transport.run(private, safe, 'flash', stuck)
        blind.require(len(posts) == 9 and stopped['reason'] == 'REPEAT_PERIOD_1' and stopped['adopted'] == 5)
        blind.require(stopped['input'] == 21600 and stopped['pending'] and not (private/'trial1/changes.json').exists())
        blind.require(completed['status'] == 'submitted' and completed['attribution'] == 'missing_control')
        blind.require(not any(b'private-test-' in p.read_bytes() for p in safe.iterdir()))
        last = json.loads((safe / '1-progress.jsonl').read_text().splitlines()[-1])
        blind.require(last['phase'] == 'TURN_FAILED' and last['checkedHint'] == 2 and last['hintOnWire'])
        print('loop guard: 5 adopted, 1 rejected, next trial submitted unpaired', flush=True)


def request():
    return dict(model='gpt-6.3-astra', stream=False, store=False, max_output_tokens=32768, reasoning={'effort': 'xhigh'},
                input=[dict(role='user', content='Do not call tools. Reply with just OK.')],
                tools=[dict(type='function', name=tool) for tool in transport.TOOLS])


class TransportTest(unittest.TestCase):
    env = dict(GITHUB_REPOSITORY='sakihado/rikkahub', GITHUB_REF='refs/heads/test/context-eval',
               GITHUB_ACTOR='sakihado', GITHUB_RUN_ATTEMPT='1', GITHUB_EVENT_NAME='workflow_dispatch',
               GITHUB_RUN_ID='712345', APPROVED='a' * 40, GITHUB_SHA='a' * 40,
               BATCH='C071D-C031-1', C031_LANE='flash')

    def test_diagnostic_is_flash_only(self):
        env = dict(self.env, BATCH='C071D-C031-2')
        self.assertEqual(channel.authorize(env)['version'], 'C071D-C031-2')
        for lane in ('probe', 'astra', 'check'):
            with self.assertRaises(ValueError):
                channel.authorize(dict(env, C031_LANE=lane))

    def test_astra_pair_only(self):
        env = dict(self.env, BATCH='C071D-C031-3', C031_LANE='astra')
        self.assertEqual(channel.authorize(env)['version'], 'C071D-C031-3')
        self.assertEqual(transport.INDICES['astra'], [3, 4])
        for lane in ('probe', 'flash', 'check'):
            with self.assertRaises(ValueError):
                channel.authorize(dict(env, C031_LANE=lane))
        for key, value in [('GITHUB_RUN_ATTEMPT', '2'), ('GITHUB_REF', 'refs/heads/main'), ('APPROVED', 'b' * 40)]:
            with self.assertRaises(ValueError):
                channel.authorize(dict(env, **{key: value}))

    def test_first_cut_timing(self):
        env = dict(self.env, BATCH='C071D-C031-4', C031_LANE='astra')
        self.assertEqual(channel.authorize(env)['version'], channel.TIMING)
        for lane in ('probe', 'flash', 'check'):
            with self.assertRaises(ValueError):
                channel.authorize(dict(env, C031_LANE=lane))
        self.assertEqual(blind.expected_arm(4, False), 'EDGE')
        self.assertEqual(blind.expected_arm(4, True), 'F96_FIRST')
        with tempfile.TemporaryDirectory() as tmp:
            def verify(rows, index=4):
                data = [dict(trial=index, plannedAttempt=n, phase='PREPARED', actual='F', qualified=True,
                             before=size, selectedCount=selected, firstCutHeld=held)
                        for n,(size,selected,held) in enumerate(rows,1)]
                (Path(tmp)/'progress.jsonl').write_text('\n'.join(map(json.dumps, data)))
                return transport.verify_timing(Path(tmp), index, len(data))
            hold = (70000, 0, True)
            cut = (97000, 10, False)
            later = (66000, 7, False)
            self.assertEqual(verify([hold, cut, later]), [1])
            self.assertEqual(verify([later], 3), [])
            for rows, index in [([hold],3), ([cut,hold],4), ([later],4), ([(97000,0,True)],4)]:
                with self.assertRaises(ValueError):
                    verify(rows, index)

    def test_gates(self):
        for lane in ('flash', 'astra'):
            ok = dict(self.env, C031_LANE=lane)
            identity = channel.authorize(ok)
            self.assertEqual(identity['lane'], lane)
            for key in self.env:
                bad = {**ok, key: {'GITHUB_REF': 'refs/heads/main', 'GITHUB_RUN_ATTEMPT': '2',
                                   'BATCH': 'C071D0-96'}.get(key, '')}
                with self.assertRaises(ValueError):
                    channel.authorize(bad)
        offline = dict(self.env, C031_LANE='check', BATCH='C031-check')
        self.assertEqual(channel.authorize(offline)['lane'], 'check')
        for action in ('probe', 'flash', 'astra'):
            with patch.dict(os.environ, offline, clear=True), patch.object(transport, 'post') as send:
                with self.assertRaises(ValueError):
                    channel.main(action)
                send.assert_not_called()

    def test_calibration_and_binding_not_cross_trial(self):
        identity = channel.authorize(self.env)
        binding = {k: identity[k] for k in ('sha', 'run')}
        good = [dict(trial=i, hidden=[2, 2, 4] if i == 0 else [0, 0, 0], compile=True, original=32,
                     image='same', binding=binding) for i in (-1, 0, 1)]
        channel.calibrated(good, identity, 'same')
        with self.assertRaises(ValueError):
            channel.calibrated(good, identity, 'other')
        with self.assertRaises(ValueError):
            channel.calibrated(good, dict(identity, run='wrong'), 'same')
        with self.assertRaises(ValueError):
            channel.calibrated(good[:-1], identity, 'same')
        report = dict(identity, rows=[dict(trial=3, changeDigest='first'), dict(trial=4, changeDigest='second')])
        self.assertEqual(blind.binding(report, 4)['input'], 'second')
        with self.assertRaises(ValueError):
            blind.binding(report, 1)

    def test_jvm_environment_and_timeout(self):
        with tempfile.TemporaryDirectory() as t, patch('subprocess.Popen') as start, \
                patch('socket.create_server') as server, patch.dict(os.environ, {'PATH': '/usr/bin', 'HOME': '/tmp',
                        'C031_KEY': 'dummy', 'GITHUB_TOKEN': 'not-real'}, clear=True):
            server.return_value.__enter__.return_value.accept.side_effect = TimeoutError
            with self.assertRaises(TimeoutError):
                transport.run(Path(t), Path(t) / 'safe', 'astra', lambda *args: self.fail('unexpected POST'))
            env = start.call_args.kwargs['env']
            self.assertNotIn('C031_KEY', env)
            self.assertNotIn('GITHUB_TOKEN', env)
            self.assertEqual(env['C031_WORKER'], 'astra')
            self.assertIn('--offline', start.call_args.args[0])

    def test_no_guessed_currency_or_free_missing_usage(self):
        reply = simulate('astra', 1)
        for cost, currency in ((None, None), (-1, 'USD'), (0, None), (1.25, 'unknown'), (True, 'CNY')):
            reply['usage'].update(cost=cost, currency=currency)
            self.assertIsNone(transport.bill('astra', reply)['charge'])
        reply['usage'].update(cost=0.017, currency='CNY')
        self.assertEqual(transport.bill('astra', reply)['charge'], dict(amount='0.017', currency='CNY'))

    def test_exact_route_no_redirect_or_extra_tool(self):
        wire = json.dumps(request()).encode()
        transport.guard('probe', wire)
        for key, val in dict(model='other', store=True, stream=True, max_output_tokens=40960, tools=[],
                             input=[dict(role='user', content='not the probe')], reasoning={'effort': 'high'},
                             previous_response_id='secret', background=True).items():
            with self.assertRaises(ValueError):
                transport.guard('probe', json.dumps(dict(request(), **{key: val})).encode())
        with patch('http.client.HTTPSConnection') as factory:
            conn = factory.return_value
            conn.getresponse.return_value.status = 302
            self.assertEqual((302, b''), transport.post('probe', 'fake-key', wire, 15))
            factory.assert_called_once_with('aihub.dog', timeout=15)
            conn.request.assert_called_once_with('POST', '/v1/responses', wire,
                                                {'Authorization': 'Bearer fake-key', 'Content-Type': 'application/json'})

    def test_no_second_probe_even_on_success(self):
        body = json.dumps(request()).encode()
        frame = b'\x00' + len(body).to_bytes(4, 'big') + body
        for response in [simulate('probe', 1), dict(simulate('probe', 1), status='incomplete'),
                         dict(simulate('probe', 1), model='other'), dict(simulate('probe', 1), usage={})]:
            with tempfile.TemporaryFile(mode='w+') as log, patch('socket.socket') as client:
                client.makefile.return_value = io.BytesIO(b'a' * 64 + frame * 2)
                seen = []

                def fake(wire, timeout):
                    seen.append(wire)
                    return 200, json.dumps(response).encode()

                with self.assertRaises(ValueError):
                    transport.serve(client, 'a' * 64, 'probe', log, fake)
                self.assertEqual(seen, [body])
                log.seek(0)
                events = log.read()
                self.assertNotIn('content', events)
                self.assertNotIn('blob', events)
                self.assertNotIn('other', events)


if __name__ == '__main__':
    rehearse(('probe', 'flash', 'astra'))
    if os.environ.get('BATCH') == channel.TIMING:
        rehearse(('astra',), timing=True)
    stalled_control()
