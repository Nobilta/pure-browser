"""Offline checks for suite-state integrity and resume environment identity."""
from contextlib import ExitStack, redirect_stderr, redirect_stdout
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import Mock, patch

VALIDATION = Path(__file__).resolve().parents[1]
WEB_VIEW = '''Current WebView Update Service state
  Current WebView package (name, version): (com.google.android.webview, 145.0.7632.218)
  Number of relros started: 1
'''


def load_runner():
    spec = importlib.util.spec_from_file_location('run_regressions_state_tests',
                                                  VALIDATION / 'run-regressions.py')
    module = importlib.util.module_from_spec(spec)
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


class AtomicStateTests(unittest.TestCase):
    def test_replace_uses_a_temporary_file_in_the_state_directory(self):
        module = load_runner()
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / 'suite.json'
            target.write_text('{"old": true}\n', encoding='utf-8')
            real_replace = os.replace
            replacements = []

            def replace(source, destination):
                replacements.append((Path(source), Path(destination)))
                real_replace(source, destination)

            with patch.object(module.os, 'replace', side_effect=replace):
                module.atomic_write_json(target, {'new': [1, 2]})

            self.assertEqual(json.loads(target.read_text(encoding='utf-8')), {'new': [1, 2]})
            self.assertEqual(len(replacements), 1)
            source, destination = replacements[0]
            self.assertEqual(source.parent, target.parent)
            self.assertEqual(destination, target)
            self.assertEqual(list(target.parent.glob('*.tmp')), [])

    def test_failed_replace_preserves_the_previous_state_and_removes_temporary_data(self):
        module = load_runner()
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / 'suite.json'
            target.write_text('original\n', encoding='utf-8')
            with patch.object(module.os, 'replace', side_effect=OSError('replace failed')):
                with self.assertRaisesRegex(OSError, 'replace failed'):
                    module.atomic_write_json(target, {'new': True})
            self.assertEqual(target.read_text(encoding='utf-8'), 'original\n')
            self.assertEqual(list(target.parent.glob('*.tmp')), [])


class StageExceptionCleanupTests(unittest.TestCase):
    @unittest.skipIf(os.name == 'nt', 'POSIX stage process groups')
    def test_wait_exception_uses_the_existing_interrupt_then_kill_group_path(self):
        module = load_runner()
        process = Mock()
        process.pid = 4321
        process.wait.side_effect = [RuntimeError('wait failed'), 0, 0]
        with patch.object(module.subprocess, 'Popen', return_value=process), \
                patch.object(module.os, 'killpg') as killpg:
            with self.assertRaisesRegex(RuntimeError, 'wait failed'):
                module.run_stage(['stage'], env={}, output=io.StringIO(), timeout=1)
        process.send_signal.assert_called_once_with(module.signal.SIGINT)
        killpg.assert_called_once_with(4321, module.signal.SIGKILL)
        self.assertEqual(process.wait.call_count, 3)


class RunnerStateTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.output = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load_runner()
        self.stack.enter_context(patch.object(self.module, 'OUT', self.output))
        self.apk = self.output / 'test.apk'
        self.apk.write_bytes(b'test APK')
        self.digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.web_view = WEB_VIEW
        self.end_hash = self.digest
        self.final_hash_error = None
        self.hash_reads = 0
        self.check_output = self.stack.enter_context(patch.object(
            self.module.subprocess, 'check_output', side_effect=self.device))
        self.run_stage = self.stack.enter_context(patch.object(self.module, 'run_stage', return_value=0))

    def device(self, command, **kwargs):
        tail = command[3:]
        if tail[:2] == ['shell', 'sha256sum']:
            self.hash_reads += 1
            if self.hash_reads > 1 and self.final_hash_error is not None:
                raise self.final_hash_error
            digest = self.digest if self.hash_reads == 1 else self.end_hash
            return digest + ' /data/app/base.apk'
        replies = {
            ('shell', 'getprop', 'ro.build.version.sdk'): '37',
            ('shell', 'getprop', 'ro.build.version.release'): '17',
            ('shell', 'dumpsys', 'webviewupdate'): self.web_view,
            ('emu', 'avd', 'name'): 'Test_AVD\nOK',
        }
        if tail[:3] == ['shell', 'pm', 'path']:
            return 'package:/data/app/base.apk'
        return replies.get(tuple(tail), '')

    def invoke(self, label='case', stages=('omnibar',), extra=(), serial='emulator-test'):
        argv = ['runner', '--serial', serial, '--apk', str(self.apk),
                '--label', label, '--stages', *stages, *extra]
        with patch.object(sys, 'argv', argv):
            return self.module.main()

    def report(self, label='case'):
        path = self.output / ('api37-' + label + '-suite.json')
        return json.loads(path.read_text(encoding='utf-8'))

    def test_nonpositive_cycles_fail_before_any_device_call(self):
        for value in ('0', '-2'):
            with self.subTest(value=value):
                self.check_output.reset_mock()
                with self.assertRaises(SystemExit) as error:
                    self.invoke(extra=('--cycles', value))
                self.assertEqual(error.exception.code, 2)
                self.check_output.assert_not_called()

    def test_first_failure_still_records_the_matching_end_artifact(self):
        self.run_stage.return_value = 7
        with self.assertRaises(SystemExit) as error:
            self.invoke()
        self.assertEqual(error.exception.code, 7)
        report = self.report()
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['error'], 'omnibar')
        self.assertEqual(report['endApkSha256'], self.digest)
        self.assertTrue(report['endApkMatchesStart'])
        self.assertIsNone(report['endApkReadError'])

    def test_keep_going_records_the_end_artifact_after_all_failures_are_known(self):
        self.run_stage.side_effect = [3, 0]
        with self.assertRaises(SystemExit) as error:
            self.invoke(stages=('omnibar', 'resident'), extra=('--keep-going',))
        self.assertEqual(error.exception.code, 1)
        self.assertEqual(self.run_stage.call_count, 2)
        report = self.report()
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['error'], 'omnibar')
        self.assertEqual(report['endApkSha256'], self.digest)
        self.assertTrue(report['endApkMatchesStart'])

    def test_final_read_failure_is_recorded_without_replacing_a_stage_exception(self):
        self.run_stage.side_effect = AssertionError('stage exploded')
        self.final_hash_error = RuntimeError('ending hash unavailable')
        with self.assertRaisesRegex(AssertionError, 'stage exploded'):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['error'], 'AssertionError: stage exploded')
        self.assertIsNone(report['endApkSha256'])
        self.assertIsNone(report['endApkMatchesStart'])
        self.assertIn('ending hash unavailable', report['endApkReadError'])

    def test_state_write_failures_do_not_replace_the_stage_exception(self):
        self.run_stage.side_effect = AssertionError('stage exploded')
        real_write = self.module.atomic_write_json
        writes = 0

        def failing_write(path, value):
            nonlocal writes
            writes += 1
            if writes >= 3:
                raise OSError('state write failed')
            real_write(path, value)

        with patch.object(self.module, 'atomic_write_json', side_effect=failing_write):
            with self.assertRaisesRegex(AssertionError, 'stage exploded'):
                self.invoke()
        self.assertEqual(writes, 4)  # Both exceptional state saves were attempted.

    def test_interrupt_records_the_end_artifact_and_propagates(self):
        self.run_stage.side_effect = KeyboardInterrupt()
        with self.assertRaises(KeyboardInterrupt):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'interrupted')
        self.assertEqual(report['activeStage'], 'omnibar')
        self.assertEqual(report['endApkSha256'], self.digest)
        self.assertTrue(report['endApkMatchesStart'])

    def test_interrupt_read_failure_does_not_replace_keyboard_interrupt(self):
        self.run_stage.side_effect = KeyboardInterrupt()
        self.final_hash_error = RuntimeError('ending hash unavailable')
        with self.assertRaises(KeyboardInterrupt):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'interrupted')
        self.assertIsNone(report['endApkMatchesStart'])
        self.assertIn('ending hash unavailable', report['endApkReadError'])

    def test_final_read_interrupt_is_recorded_without_a_completed_status(self):
        self.final_hash_error = KeyboardInterrupt()
        with self.assertRaises(KeyboardInterrupt):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'interrupted')
        self.assertNotIn('completedAt', report)
        self.assertIsNone(report['endApkSha256'])
        self.assertIn('KeyboardInterrupt', report['endApkReadError'])

    def test_final_read_failure_fails_an_otherwise_successful_suite(self):
        self.final_hash_error = RuntimeError('ending hash unavailable')
        with self.assertRaisesRegex(RuntimeError, 'ending hash unavailable'):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'failed')
        self.assertNotIn('completedAt', report)
        self.assertIn('ending hash unavailable', report['endApkReadError'])

    def test_changed_end_artifact_is_recorded_and_rejected(self):
        self.end_hash = 'f' * 64
        with self.assertRaisesRegex(AssertionError, 'Installed APK changed during regression'):
            self.invoke()
        report = self.report()
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['endApkSha256'], self.end_hash)
        self.assertFalse(report['endApkMatchesStart'])
        self.assertNotIn('completedAt', report)

    def test_resume_rejects_a_previous_end_artifact_mismatch_or_read_failure(self):
        cases = ('changed', 'unreadable')
        for label in cases:
            with self.subTest(label=label):
                self.hash_reads = 0
                self.end_hash = 'f' * 64 if label == 'changed' else self.digest
                self.final_hash_error = (None if label == 'changed'
                                         else RuntimeError('ending hash unavailable'))
                with self.assertRaises((AssertionError, RuntimeError)):
                    self.invoke(label='resume-integrity-' + label)
                previous = self.report('resume-integrity-' + label)
                self.assertFalse(previous['endApkMatchesStart'] is True)

                self.hash_reads = 0
                self.end_hash = self.digest
                self.final_hash_error = None
                self.run_stage.reset_mock()
                with self.assertRaisesRegex(AssertionError, 'end-of-run APK verification'):
                    self.invoke(label='resume-integrity-' + label, extra=('--resume',))
                self.run_stage.assert_not_called()
                self.assertFalse(self.report('resume-integrity-' + label)['endApkMatchesStart'] is True)

    def test_empty_shard_is_rejected_instead_of_recorded_completed(self):
        with self.assertRaises(SystemExit) as error:
            self.invoke(stages=('omnibar',), extra=('--shard', '2/2'))
        self.assertEqual(error.exception.code, 2)
        self.assertFalse((self.output / 'api37-case-suite.json').exists())

    def test_resume_records_the_current_and_previous_serial_for_the_same_avd(self):
        self.run_stage.side_effect = [3, 0]
        with self.assertRaises(SystemExit):
            self.invoke(serial='emulator-5554')
        self.invoke(serial='emulator-5556', extra=('--resume',))
        report = self.report()
        self.assertEqual(report['serial'], 'emulator-5556')
        self.assertEqual(report['previousEnvironments'][-1]['serial'], 'emulator-5554')
        self.assertEqual(report['previousEnvironments'][-1]['sdk'], '37')
        self.assertEqual(self.run_stage.call_args.kwargs['env']['ANDROID_SERIAL'], report['serial'])
        self.assertEqual(report['priorAttempts'][0]['exitCode'], 3)

    def test_resume_rejects_a_different_sdk_or_android_release_before_reusing_stages(self):
        self.invoke()
        self.run_stage.reset_mock()
        path = self.output / 'api37-case-suite.json'
        previous = self.report()
        for field, changed in (
            ('sdk', dict(previous, sdk='36')),
            ('android', dict(previous, device=dict(previous['device'], android='16'))),
        ):
            with self.subTest(field=field):
                before = json.dumps(changed)
                path.write_text(before, encoding='utf-8')
                with self.assertRaisesRegex(AssertionError, 'different Android'):
                    self.invoke(extra=('--resume',))
                self.assertEqual(path.read_text(encoding='utf-8'), before)
                self.run_stage.assert_not_called()

    def test_resume_checks_stable_webview_identity_and_preserves_the_old_environment(self):
        self.invoke(label='webview-resume')
        path = self.output / 'api37-webview-resume-suite.json'
        first = json.loads(path.read_text(encoding='utf-8'))
        old_device = first['device']
        # Existing suite files only have the raw dump; resume derives the stable identity from it.
        del first['device']['webViewProvider']
        path.write_text(json.dumps(first), encoding='utf-8')
        self.run_stage.reset_mock()

        self.invoke(label='webview-resume', extra=('--resume',))
        resumed = self.report('webview-resume')
        self.run_stage.assert_not_called()
        self.assertEqual(resumed['previousEnvironments'][-1]['device'], old_device)
        self.assertEqual(resumed['device']['webViewProvider'],
                         {'package': 'com.google.android.webview', 'version': '145.0.7632.218'})

        self.web_view = WEB_VIEW.replace('Number of relros started: 1', 'Number of relros started: 99')
        self.invoke(label='webview-resume', extra=('--resume',))
        self.assertEqual(self.report('webview-resume')['status'], 'completed')
        self.run_stage.assert_not_called()

        before = path.read_text(encoding='utf-8')
        stable = self.web_view
        changes = {
            'package': stable.replace('com.google.android.webview', 'com.android.chrome'),
            'version': stable.replace('145.0.7632.218', '146.0.0.0'),
        }
        for field, changed in changes.items():
            with self.subTest(changed=field):
                self.web_view = changed
                with self.assertRaisesRegex(AssertionError, 'different WebView package or version'):
                    self.invoke(label='webview-resume', extra=('--resume',))
                self.assertEqual(path.read_text(encoding='utf-8'), before)
                self.run_stage.assert_not_called()

    def test_relro_counters_do_not_change_the_stable_webview_identity(self):
        changed = WEB_VIEW.replace('Number of relros started: 1', 'Number of relros started: 99')
        self.assertEqual(self.module.web_view_provider(WEB_VIEW),
                         self.module.web_view_provider(changed))


@unittest.skipIf(os.name == 'nt', 'POSIX signal and process-group cleanup')
class SuiteSignalTests(unittest.TestCase):
    """Real runner -> stage child -> fixture grandchild processes, without a device."""

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.out = self.root / 'results'
        self.pids = self.root / 'pids'
        self.pids.mkdir()
        self.stage_log = self.root / 'stage.log'
        self.apk = self.root / 'test.apk'
        self.apk.write_bytes(b'signal-test-apk')
        self.digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()

        bin_dir = self.root / 'bin'
        bin_dir.mkdir()
        adb = bin_dir / 'adb'
        adb.write_text(f'''#!/usr/bin/env bash
set -eu
shift 2
case "$*" in
  "shell getprop ro.build.version.sdk") printf '37\\n' ;;
  "shell getprop ro.build.version.release") printf '17\\n' ;;
  "shell dumpsys webviewupdate") printf '%s\\n' 'Current WebView package (name, version): (com.google.android.webview, 145.0.7632.218)' ;;
  "emu avd name") printf 'Test_AVD\\nOK\\n' ;;
  "shell pm path com.purebrowser") printf 'package:/data/app/base.apk\\n' ;;
  "shell sha256sum /data/app/base.apk") printf '{self.digest}  /data/app/base.apk\\n' ;;
  *) printf 'unexpected adb: %s\\n' "$*" >&2; exit 1 ;;
esac
''', encoding='utf-8')
        adb.chmod(0o755)

        grandchild = self.root / 'grandchild.py'
        grandchild.write_text('''import os, signal, sys, time
from pathlib import Path
signal.signal(signal.SIGINT, signal.SIG_IGN)
Path(sys.argv[1]).write_text(str(os.getpid()), encoding='utf-8')
time.sleep(120)
''', encoding='utf-8')

        self.stage = self.root / 'stage_double.py'
        self.stage.write_text('''import os, signal, subprocess, sys, time
from pathlib import Path
mode, pid_dir, cleaned, grandchild_script = sys.argv[1:5]
pid_dir, cleaned = Path(pid_dir), Path(cleaned)
if mode == 'ignore':
    signal.signal(signal.SIGINT, signal.SIG_IGN)
child = subprocess.Popen([sys.executable, grandchild_script, str(pid_dir / 'grandchild.pid')],
                         start_new_session=False)
(pid_dir / 'stage.pid').write_text(str(os.getpid()), encoding='utf-8')
try:
    if mode == 'clean':
        time.sleep(0.2)
    elif mode == 'fail':
        time.sleep(0.2)
        sys.exit(7)
    else:
        time.sleep(120)
finally:
    if mode != 'ignore':
        child.terminate()
        try:
            child.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass
        cleaned.write_text('cleaned', encoding='utf-8')
''', encoding='utf-8')

        self.bootstrap = self.root / 'bootstrap.py'
        self.bootstrap.write_text('''import importlib.util, os, sys
from pathlib import Path
validation, out, stage_script = sys.argv[1:4]
sys.path.insert(0, validation)
spec = importlib.util.spec_from_file_location('suite_runner', os.path.join(validation, 'run-regressions.py'))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)
runner.OUT = Path(out)
real_run_stage = runner.run_stage

def run_double(command, *, env, output, timeout, cleanup_timeout=15):
    args = [sys.executable, stage_script, os.environ['DOUBLE_MODE'],
            os.environ['DOUBLE_PID_DIR'], os.environ['DOUBLE_CLEANED'], os.environ['DOUBLE_GRANDCHILD']]
    return real_run_stage(args, env=env, output=output,
                          timeout=float(os.environ.get('DOUBLE_TIMEOUT', '60')),
                          cleanup_timeout=float(os.environ.get('DOUBLE_CLEANUP_TIMEOUT', '15')))

runner.run_stage = run_double
sys.argv = ['run-regressions.py', '--serial', 'emulator-test', '--apk', os.environ['DOUBLE_APK'],
            '--label', 'signal-case', '--stages', 'omnibar']
runner.main()
''', encoding='utf-8')
        self.cleaned = self.root / 'cleaned'
        self.addCleanup(self.kill_leftovers)

    def kill_leftovers(self):
        for pid_file in self.pids.glob('*.pid'):
            try:
                pid = int(pid_file.read_text(encoding='utf-8').strip())
            except (ValueError, OSError):
                continue
            try:
                if pid_file.name == 'stage.pid':
                    os.killpg(pid, signal.SIGKILL)
                else:
                    os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    def launch(self, mode='hang', **extra):
        env = {**os.environ,
               'PATH': str(self.root / 'bin') + os.pathsep + os.environ.get('PATH', ''),
               'DOUBLE_MODE': mode, 'DOUBLE_PID_DIR': str(self.pids),
               'DOUBLE_CLEANED': str(self.cleaned),
               'DOUBLE_GRANDCHILD': str(self.root / 'grandchild.py'),
               'DOUBLE_APK': str(self.apk), **extra}
        runner = subprocess.Popen(
            [sys.executable, str(self.bootstrap), str(VALIDATION), str(self.out), str(self.stage)],
            cwd=str(VALIDATION.parent), env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            start_new_session=True)
        return runner

    def report(self):
        return json.loads((self.out / 'api37-signal-case-suite.json').read_text(encoding='utf-8'))

    def wait_for_running_stage(self, runner):
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            self.assertIsNone(runner.poll(), 'Runner exited before the stage started')
            if (self.pids / 'grandchild.pid').exists() and (self.out / 'api37-signal-case-suite.json').exists():
                report = self.report()
                if report.get('status') == 'running' and report.get('activeStage') == 'omnibar':
                    return
            time.sleep(.03)
        self.fail('Stage did not reach running state in time')

    @staticmethod
    def assert_process_gone(test, pid):
        deadline = time.monotonic() + 5
        while True:
            state = subprocess.run(['ps', '-p', str(pid), '-o', 'stat='],
                                   capture_output=True, text=True, encoding='utf-8', check=False).stdout.strip()
            if not state or state.startswith('Z'):
                return
            if time.monotonic() >= deadline:
                test.fail(f'Process {pid} is still alive ({state})')
            time.sleep(.05)

    def finish_runner(self, runner):
        try:
            output = runner.communicate(timeout=30)[0].decode('utf-8', 'replace')
        except subprocess.TimeoutExpired:
            os.killpg(runner.pid, signal.SIGKILL)
            runner.communicate()
            raise AssertionError('Runner did not exit within timeout')
        return runner.returncode, output

    def run_to_completion(self, mode, sig=None, **extra):
        runner = self.launch(mode, **extra)
        try:
            if sig is not None:
                self.wait_for_running_stage(runner)
                runner.send_signal(sig)
            code, output = self.finish_runner(runner)
        except BaseException:
            if runner.poll() is None:
                os.killpg(runner.pid, signal.SIGKILL)
                runner.wait()
            raise
        return code, output, self.report()

    def assert_grandchild_gone(self):
        self.assertTrue((self.pids / 'grandchild.pid').exists(), 'Grandchild PID was never recorded')
        pid = int((self.pids / 'grandchild.pid').read_text(encoding='utf-8').strip())
        self.assert_process_gone(self, pid)

    def test_normal_completion_records_completed_and_zero_exit(self):
        code, output, report = self.run_to_completion('clean')
        self.assertEqual(code, 0, output)
        self.assertEqual(report['status'], 'completed')
        self.assertEqual(report['stages'][0]['exitCode'], 0)
        self.assertTrue(report['endApkMatchesStart'])
        self.assert_grandchild_gone()

    def test_stage_failure_preserves_stage_exit_code_and_final_apk_check(self):
        code, output, report = self.run_to_completion('fail')
        self.assertEqual(code, 7, output)
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['stages'][0]['exitCode'], 7)
        self.assertTrue(report['endApkMatchesStart'])
        self.assert_grandchild_gone()

    def test_stage_timeout_runs_finally_kills_grandchild_and_records_failure(self):
        code, output, report = self.run_to_completion('hang', DOUBLE_TIMEOUT='0.5')
        self.assertEqual(code, 1, output)
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['stages'][0]['exitCode'], -1)
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assertTrue(report['endApkMatchesStart'])
        self.assert_grandchild_gone()

    def test_sigterm_runs_finally_and_exits_with_signal_conventional_code(self):
        code, output, report = self.run_to_completion('hang', sig=signal.SIGTERM)
        self.assertEqual(code, 143, output)
        self.assertEqual(report['status'], 'interrupted')
        self.assertNotEqual(report['status'], 'running')
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assertTrue(report['endApkMatchesStart'])
        self.assertIsNone(report['endApkReadError'])
        self.assert_grandchild_gone()

    def test_sighup_runs_finally_and_exits_with_signal_conventional_code(self):
        code, output, report = self.run_to_completion('hang', sig=signal.SIGHUP)
        self.assertEqual(code, 129, output)
        self.assertEqual(report['status'], 'interrupted')
        self.assertNotEqual(report['status'], 'running')
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assertTrue(report['endApkMatchesStart'])
        self.assertIsNone(report['endApkReadError'])
        self.assert_grandchild_gone()

    def test_sigint_runs_finally_and_propagates_keyboard_interrupt(self):
        code, output, report = self.run_to_completion('hang', sig=signal.SIGINT)
        # CPython exits with 1 (legacy KeyboardInterrupt path) or re-raises SIGINT (-2).
        self.assertIn(code, (1, -signal.SIGINT), output)
        self.assertEqual(report['status'], 'interrupted')
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assertTrue(report['endApkMatchesStart'])
        self.assert_grandchild_gone()

    def test_sigterm_escalates_to_group_sigkill_when_stage_ignores_sigint(self):
        code, output, report = self.run_to_completion(
            'ignore', sig=signal.SIGTERM, DOUBLE_CLEANUP_TIMEOUT='0.3')
        self.assertEqual(code, 143, output)
        self.assertEqual(report['status'], 'interrupted')
        self.assertFalse(self.cleaned.exists())
        self.assertTrue(report['endApkMatchesStart'])
        self.assert_grandchild_gone()


if __name__ == '__main__':
    unittest.main()
