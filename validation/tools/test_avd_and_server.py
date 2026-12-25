"""Offline checks for AVD early-exit diagnostics and optional media fixture 404s."""
import argparse
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[2]


def load_script(relative):
    path = ROOT / relative
    spec = importlib.util.spec_from_file_location(path.stem.replace('-', '_'), path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ManageAvdEarlyExitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load_script('validation/tools/manage-avd.py')

    @staticmethod
    def _write_exec(path, content):
        path.write_text(content, encoding='utf-8')
        path.chmod(0o755)

    def _start_args(self):
        return argparse.Namespace(name='TestAvd', serial='emulator-5554', timeout=300)

    def test_immediate_exit_while_waiting_for_adb_fails_fast_with_log_tail(self):
        module = self.module
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            emulator = root / 'emulator'
            adb = root / 'adb'
            self._write_exec(
                emulator,
                '#!/usr/bin/env bash\n'
                'if [[ "${1:-}" == "-list-avds" ]]; then echo TestAvd; exit 0; fi\n'
                'for i in $(seq 1 1500); do echo "boot line $i 0123456789abcdef0123456789abcdef"; done\n'
                'echo "FATAL: immediate emulator failure" >&2\n'
                'exit 7\n',
            )
            self._write_exec(
                adb,
                '#!/usr/bin/env bash\n'
                'if [[ "$1" == "devices" ]]; then printf "List of devices attached\\n\\n"; exit 0; fi\n'
                'if [[ "$3" == "wait-for-device" ]]; then sleep 30; exit 0; fi\n'
                'echo 0\n',
            )
            existing_logs = set(Path(tempfile.gettempdir()).glob('manage-avd-*.log'))
            started = time.monotonic()
            with patch.object(module, 'require', side_effect=lambda name: root / name), \
                    patch.object(module, 'sdk_root', return_value=root):
                with self.assertRaises(SystemExit) as ctx:
                    module.start(self._start_args())
            elapsed = time.monotonic() - started

            self.assertLess(elapsed, 15, f'early exit waited {elapsed:.1f}s (adb wait was 30s / boot timeout 300s)')
            message = str(ctx.exception)
            self.assertIn('exited early with code 7', message)
            self.assertIn('Emulator log tail:', message)
            self.assertIn('FATAL: immediate emulator failure', message)
            tail_section = message.split('Emulator log tail:\n', 1)[1]
            self.assertLessEqual(len(tail_section.encode('utf-8')), 8192)
            self.assertNotIn('boot line 1 ', tail_section)
            self.assertEqual(set(Path(tempfile.gettempdir()).glob('manage-avd-*.log')), existing_logs)

    def test_exit_during_boot_poll_fails_fast_with_log_tail(self):
        module = self.module
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            emulator = root / 'emulator'
            adb = root / 'adb'
            self._write_exec(
                emulator,
                '#!/usr/bin/env bash\n'
                'if [[ "${1:-}" == "-list-avds" ]]; then echo TestAvd; exit 0; fi\n'
                'sleep 0.2\n'
                'echo "late boot crash marker" >&2\n'
                'exit 5\n',
            )
            self._write_exec(
                adb,
                '#!/usr/bin/env bash\n'
                'if [[ "$1" == "devices" ]]; then printf "List of devices attached\\n\\n"; exit 0; fi\n'
                'if [[ "$3" == "wait-for-device" ]]; then exit 0; fi\n'
                'echo 0\n',
            )
            started = time.monotonic()
            with patch.object(module, 'require', side_effect=lambda name: root / name), \
                    patch.object(module, 'sdk_root', return_value=root):
                with self.assertRaises(SystemExit) as ctx:
                    module.start(self._start_args())
            elapsed = time.monotonic() - started

            self.assertLess(elapsed, 20)
            message = str(ctx.exception)
            self.assertIn('exited early with code 5', message)
            self.assertIn('late boot crash marker', message)

    def test_boot_timeout_still_applies_for_live_nonbooting_process(self):
        module = self.module
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            adb = root / 'adb'
            self._write_exec(
                adb,
                '#!/usr/bin/env bash\n'
                'if [[ "$3" == "wait-for-device" ]]; then exit 0; fi\n'
                'echo 0\n',
            )
            sleeper = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(15)'])
            try:
                started = time.monotonic()
                with patch.object(module, 'require', return_value=adb):
                    with self.assertRaisesRegex(SystemExit, 'did not finish booting within 1s'):
                        module.wait_for_boot('emulator-5554', 1, sleeper)
                self.assertLess(time.monotonic() - started, 5)
            finally:
                sleeper.kill()
                sleeper.wait(timeout=5)


class QaServerMediaFixtureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load_script('validation/fixtures/qa-server.py')
        cls.server = cls.module.ThreadingHTTPServer(('127.0.0.1', 0), cls.module.Handler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=5)

    def _get_media(self, name, case='avdofflinetest'):
        url = f'http://127.0.0.1:{self.server.server_port}/cast-referer/{name}.mp4?case={case}'
        request = Request(url, headers={
            'Referer': f'http://127.0.0.1:8875/cast-referrer-fixture.html?case={case}',
            'Cookie': f'cast_session={case}',
        })
        return urlopen(request, timeout=5)

    def test_missing_large_fixture_returns_clear_404_and_default_still_serves(self):
        with tempfile.TemporaryDirectory() as tmp:
            fixtures = Path(tmp) / 'fixtures'
            results = Path(tmp) / 'results'
            fixtures.mkdir()
            results.mkdir()
            default_bytes = b'default-player-sample-bytes'
            (fixtures / 'player-sample.mp4').write_bytes(default_bytes)
            (results / 'boundary.mp4').write_bytes(b'existing-boundary-bytes')

            with patch.object(self.module, 'ROOT', fixtures):
                with self.assertRaises(HTTPError) as ctx:
                    self._get_media('large')
                self.assertEqual(ctx.exception.code, 404)
                body = ctx.exception.read().decode('utf-8', errors='replace')
                self.assertIn('Missing media fixture large.mp4', body)
                self.assertIn('create-large-media-fixtures.py', body)
                self.assertNotIn('Traceback', body)

                with self._get_media('final') as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(response.read(), default_bytes)

                with self._get_media('boundary') as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(response.read(), b'existing-boundary-bytes')


if __name__ == '__main__':
    unittest.main()
