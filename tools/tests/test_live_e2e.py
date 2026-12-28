import http.client
import io
import json
from pathlib import Path
import runpy
import threading
import unittest
from unittest.mock import patch

live = runpy.run_path(str(Path(__file__).parents[1] / 'e2e/live.py'))


class LiveTest(unittest.TestCase):
    def setUp(self):
        self.request = {'model': 'deepseek-flash', 'stream': True, 'messages': [
            {'role': 'system', 'content': 'local-only'}, {'role': 'user', 'content': live['QUESTION']},
        ], 'tools': ['local-only'], 'max_tokens': 10000}

    def test_input_and_budget(self):
        body = live['payload'](self.request)
        self.assertNotIn('local-only', json.dumps(body))
        self.assertEqual(body['max_tokens'], 64)
        self.assertEqual(body['thinking'], {'type': 'disabled'})
        for bad in [{'stream': False}, {'model': 'other'}, {'messages': [{'role': 'user', 'content': 'other'}]}]:
            with self.assertRaises(ValueError):
                live['payload'](self.request | bad)

    def post(self, server):
        client = http.client.HTTPConnection(*server.server_address, timeout=3)
        try:
            client.request('POST', '/v1/chat/completions', json.dumps(self.request))
            response = client.getresponse()
            return response.status, response.read()
        finally:
            client.close()

    @patch('http.client.HTTPSConnection')
    def test_only_one_call_and_verified_usage(self, https):
        sse = (b'data: {"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":4}}\n\n'
               b'data: [DONE]\n\n')
        upstream = https.return_value
        response = upstream.getresponse.return_value
        response.status = 200
        response.headers.get_content_type.return_value = 'text/event-stream'
        response.__iter__.return_value = io.BytesIO(sse)
        with live['HTTPServer'](('127.0.0.1', 0), live['Relay']) as server:
            server.key = 'fixture'
            server.state = {'attempts': 0, 'received': 0, 'ui': True, 'stored': [20, 4]}
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                self.assertEqual(self.post(server), (200, sse))
                self.assertTrue(live['passed'](server.state))
                for bad in [{'tokens': [20, 5]}, {'stored': [20, 65], 'tokens': [20, 65]}, {'done': False}, {'ui': False}]:
                    self.assertFalse(live['passed'](server.state | bad))
                self.assertEqual(self.post(server)[0], 400)
                self.assertFalse(live['passed'](server.state))
                https.assert_called_once_with('api.deepseek.com', timeout=45)
                upstream.request.assert_called_once()
                self.assertNotIn('fixture', json.dumps(server.state))
            finally:
                server.shutdown()
                thread.join()

    def test_rerun_rejected_even_with_key(self):
        with patch.dict('os.environ', {'GITHUB_RUN_ATTEMPT': '2', 'GITHUB_EVENT_NAME': 'workflow_dispatch',
                                       'E2E_DEEPSEEK_API_KEY': 'fixture'}):
            with self.assertRaises(SystemExit):
                live['main']()
