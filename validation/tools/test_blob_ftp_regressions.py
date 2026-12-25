"""Host checks for child-frame readiness and bounded FTP/HLS fixture ownership."""
from contextlib import redirect_stderr
import importlib.util
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, call, patch

VALIDATION = Path(__file__).resolve().parents[1]


def load(relative):
    spec = importlib.util.spec_from_file_location(Path(relative).stem.replace('-', '_') + '_lifecycle_tests',
                                                  VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


class BlobReadinessTests(unittest.TestCase):
    def test_both_child_operations_wait_for_script_and_listener_readiness(self):
        module = load('regressions/blob-download-regression.py')
        with patch.object(module.ux, 'expect') as expect:
            module.wait_for_child_frame()
        self.assertEqual(expect.call_args_list, [
            call('Child iframe saves own Blob', timeout=15),
            call('child-frame-ready', timeout=15),
        ])

    def test_ready_marker_follows_builder_and_click_listener_installation(self):
        source = (VALIDATION / 'fixtures/blob-download-child.html').read_text(encoding='utf-8')
        builder = source.index('window.buildChildBlob = function')
        listener = source.index("document.getElementById('child-go').addEventListener")
        ready = source.index("textContent = 'child-frame-ready'")
        self.assertLess(builder, listener)
        self.assertLess(listener, ready)


class FtpFixtureLifecycleTests(unittest.TestCase):
    def setUp(self):
        self.module = load('regressions/ftp-hls-regression.py')

    def test_startup_timeout_does_not_call_readline_and_preserves_output_evidence(self):
        process = Mock()
        process.poll.return_value = None
        process.stdout = Mock()
        lines = ['FTP on 2121\n']
        with patch.object(self.module.time, 'monotonic', side_effect=[0, 11]), \
                patch.object(self.module.time, 'sleep') as sleep:
            with self.assertRaisesRegex(AssertionError, 'FTP on 2121'):
                self.module.wait_for_fixture(process, lines)
        process.stdout.readline.assert_not_called()
        sleep.assert_not_called()

    def test_reader_collects_lines_until_eof(self):
        lines = []
        self.module.collect_fixture_output(io.StringIO('FTP on\nHTTP on\n'), lines)
        self.assertEqual(lines, ['FTP on\n', 'HTTP on\n'])

    def test_process_timeout_escalates_to_kill(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.side_effect = [subprocess.TimeoutExpired(['fixture'], 5), None]
        self.module.stop_fixture_process(process)
        process.terminate.assert_called_once_with()
        process.kill.assert_called_once_with()
        self.assertEqual(process.wait.call_count, 2)

    def test_unstarted_reader_still_closes_the_process_pipe(self):
        process = Mock()
        process.stdout.closed = False
        reader = Mock()
        reader.ident = None
        self.module.stop_fixture_reader(process, reader)
        reader.join.assert_not_called()
        process.stdout.close.assert_called_once_with()

    def test_reader_is_closed_and_rejoined_if_it_outlives_the_process(self):
        process = Mock()
        stream = Mock()
        stream.closed = False

        def close():
            stream.closed = True

        stream.close.side_effect = close
        process.stdout = stream
        reader = Mock()
        reader.is_alive.side_effect = [True, False]
        self.module.stop_fixture_reader(process, reader)
        self.assertEqual(reader.join.call_args_list, [call(timeout=2), call(timeout=2)])
        stream.close.assert_called_once_with()

    def test_primary_error_survives_two_independent_evidence_write_failures(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            (output / 'fixture-server.log').mkdir()
            (output / 'result.json').mkdir()
            process = Mock()
            process.pid = 123
            process.poll.return_value = 0
            process.stdout = Mock()
            reader = Mock()

            argv = ['ftp-hls-regression.py', '--serial', 'emulator-5554',
                    '--output', directory]
            with patch.object(self.module.subprocess, 'Popen', return_value=process), \
                    patch.object(self.module.threading, 'Thread', return_value=reader), \
                    patch.object(self.module, 'wait_for_fixture',
                                 side_effect=AssertionError('primary failure')), \
                    patch.object(self.module, 'stop_fixture_process'), \
                    patch.object(self.module, 'stop_fixture_reader'), \
                    patch.object(self.module.ux, 'nodes', side_effect=RuntimeError('no UI')), \
                    patch.object(sys, 'argv', argv), redirect_stderr(io.StringIO()) as errors:
                with self.assertRaisesRegex(AssertionError, 'primary failure'):
                    self.module.main()
            self.assertEqual(errors.getvalue().count('EVIDENCE WRITE FAILED'), 2)

    def test_cleanup_runs_each_step_after_failures_and_preserves_primary_error(self):
        import json
        with tempfile.TemporaryDirectory() as directory:
            process = Mock()
            process.pid = 456
            process.poll.return_value = None
            process.terminate.side_effect = RuntimeError('terminate failed')
            process.stdout = Mock()
            process.stdout.closed = False
            reader = Mock()
            reader.ident = 1
            reader.is_alive.return_value = False

            argv = ['ftp-hls-regression.py', '--serial', 'emulator-5554', '--output', directory]
            with patch.object(self.module.subprocess, 'Popen', return_value=process), \
                    patch.object(self.module.threading, 'Thread', return_value=reader), \
                    patch.object(self.module, 'wait_for_fixture'), \
                    patch.object(self.module.ux, 'acquire_reverse', side_effect=[True, False, True]), \
                    patch.object(self.module.ux, 'launch', side_effect=AssertionError('page launch failed')), \
                    patch.object(self.module.ux, 'nodes', side_effect=RuntimeError('no UI')), \
                    patch.object(self.module.ux, 'adb', side_effect=lambda *args: (
                        (_ for _ in ()).throw(RuntimeError('reverse 2121 remove failed'))
                        if args == ('reverse', '--remove', 'tcp:2121') else '')):
                with self.assertRaisesRegex(AssertionError, 'page launch failed'):
                    with patch.object(sys, 'argv', argv), redirect_stderr(io.StringIO()):
                        self.module.main()

            process.stdout.close.assert_called()
            report = json.loads((Path(directory) / 'result.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertIn('page launch failed', report['error'])
            self.assertEqual([item['step'] for item in report['cleanupErrors']],
                             ['fixture-process', 'reverse:2121'])
            self.assertIn('terminate failed', report['cleanupErrors'][0]['error'])
            self.assertIn('reverse 2121 remove failed', report['cleanupErrors'][1]['error'])


if __name__ == '__main__':
    unittest.main()
