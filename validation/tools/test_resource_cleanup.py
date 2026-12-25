"""Host checks for device-test cleanup: independent attempts, preserved errors, idempotence."""
from contextlib import ExitStack, redirect_stderr, redirect_stdout
import ast
import importlib.util
import io
import json
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import types
import unittest
from unittest.mock import Mock, call, patch
import xml.etree.ElementTree as ET

VALIDATION = Path(__file__).resolve().parents[1]


def load(relative, name=None):
    spec = importlib.util.spec_from_file_location(name or Path(relative).stem.replace('-', '_'), VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


class ReverseState:
    """Fake adb reverse table; can fail the remove of one port."""

    def __init__(self, *ports, fail_remove=(), fail_reverse_add=False):
        self.mapped = set(ports)
        self.fail_remove = set(fail_remove)
        self.fail_reverse_add = fail_reverse_add
        self.calls = []

    def __call__(self, *args, **kwargs):
        self.calls.append(args)
        if args[:2] == ('reverse', '--list'):
            return '\n'.join(f'host tcp:{port} tcp:{port}' for port in sorted(self.mapped))
        if args[:2] == ('reverse', '--no-rebind'):
            if self.fail_reverse_add:
                raise RuntimeError('reverse --no-rebind failed')
            port = int(args[2].split(':')[1])
            self.mapped.add(port)
            return ''
        if args[:2] == ('reverse', '--remove'):
            port = int(args[2].split(':')[1])
            if port in self.fail_remove:
                raise RuntimeError(f'reverse --remove tcp:{port} failed')
            self.mapped.discard(port)
            return ''
        raise AssertionError('unexpected adb call: ' + repr(args))


class FakeDevice:
    """Minimal emulator: adbd root state, certificate store, reverse table and app install."""

    def __init__(self, *, root=False, existing=(), reverse_ports=(), fail_remove=(),
                 allow_root=True, cert_exists=None, qemu=True, apk_installed=True):
        self.root = root
        self.allow_root = allow_root
        self.qemu = qemu
        self.cert_exists = cert_exists
        self.cert_path = None
        self.cert_present = False
        self.reverse = ReverseState(*reverse_ports, fail_remove=fail_remove)
        self.apk_installed = apk_installed
        self.calls = []

    def __call__(self, *args, **kwargs):
        self.calls.append(args)
        if args[0] == 'root':
            if not self.allow_root:
                return 'adbd cannot run as root in production builds'
            self.root = True
            return 'restarting adbd as root'
        if args[0] == 'unroot':
            self.root = False
            return 'restarting adbd as non root'
        if args[0] == 'wait-for-device':
            return ''
        if args[0] == 'push':
            self.cert_path = args[2]
            self.cert_present = True
            return '1 file pushed'
        if args[0] == 'reverse':
            return self.reverse(*args)
        if args[:2] == ('shell', 'id'):
            return 'uid=0(root) gid=0(root) groups=0(root)' if self.root else 'uid=2000(shell) gid=2000(shell)'
        if args[:3] == ('shell', 'getprop', 'ro.kernel.qemu'):
            return '1' if self.qemu else '0'
        if args[:3] == ('shell', 'getprop', 'ro.build.version.sdk'):
            return '37'
        if args[:3] == ('shell', 'getprop', 'ro.product.model'):
            return 'Emulator'
        if args[:2] == ('shell', 'sh') and args[2] == '-c':
            command = args[3]
            if command.startswith('if [ -e '):
                path = command.split('if [ -e ', 1)[1].split(' ]', 1)[0].strip("'")
                present = path.endswith('.0') and (self.cert_present if self.cert_exists is None else True)
                return 'present' if present else 'absent'
        if args[:3] == ('shell', 'pm', 'path'):
            return 'package:/data/app/base.apk' if self.apk_installed else ''
        if args[:2] == ('shell', 'sha256sum'):
            return 'abc /data/app/base.apk'
        if args[:3] == ('shell', 'mkdir', '-p'):
            return ''
        if args[:2] == ('shell', 'rm'):
            if self.cert_path and args[-1] == self.cert_path:
                self.cert_present = False
            return ''
        if args[:3] == ('shell', 'am', 'instrument'):
            return 'frameReplies=true webview=1.0'
        if args[0] == 'shell' and args[1] in ('chmod', 'chown', 'pm'):
            return ''
        return ''


class PasswordIsolationCleanupTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.output = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stdout = io.StringIO()
        self.stack.enter_context(redirect_stdout(self.stdout))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load('regressions/password-isolation-regression.py')
        self.stack.enter_context(patch.object(self.module.time, 'sleep'))
        self.stack.enter_context(patch.object(self.module, 'CA_DIR', '/data/misc/user/0/cacerts-added'))

    def guard_for(self, device, port=8878):
        return self.module.ResourceGuard(device, port)

    def test_cleanup_attempts_every_resource_after_reverse_remove_failure(self):
        device = FakeDevice(root=False)
        guard = self.guard_for(device)
        guard.prepare_adbd()
        self.assertTrue(guard.root_requested)
        server = Mock()
        guard.own_server(server)
        guard.acquire_reverse()
        guard.prepare_certificate('digest')
        guard.install_certificate('ca.crt')
        real_reverse = device.reverse

        def failing_reverse(*args):
            if args[1] == '--remove':
                raise RuntimeError('reverse --remove failed')
            return real_reverse(*args)

        device.reverse = failing_reverse
        cleanup = guard.cleanup()
        self.assertEqual([item['step'] for item in cleanup['errors']], ['reverse'])
        self.assertIn('reverse --remove failed', cleanup['errors'][0]['error'])
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        self.assertFalse(device.cert_present)  # certificate removal still ran
        self.assertFalse(device.root)  # adbd was restored even though reverse removal failed
        self.assertEqual(cleanup['post']['reverse'], True)  # mapped state confirms the failed removal
        self.assertEqual(cleanup['unconfirmed'], ['reverse tcp:8878'])

    def test_primary_error_is_preserved_and_cleanup_failure_is_reported(self):
        device = FakeDevice(root=False)
        module = self.module
        self.stack.enter_context(patch.object(module.ux, 'adb', device))
        self.stack.enter_context(patch.object(module.ux, 'ADB', ['adb', '-s', 'emulator-5554']))
        self.stack.enter_context(patch.object(module.ux, 'launch'))
        self.stack.enter_context(patch.object(module.ux, 'snapshot'))
        # Fail the first UI wait (the primary failure) and the reverse removal (a cleanup failure).
        self.stack.enter_context(patch.object(module.ux, 'nodes', side_effect=AssertionError('page never appeared')))
        real_reverse = device.reverse

        def failing_reverse(*args):
            if args[1] == '--remove':
                raise RuntimeError('reverse --remove failed')
            return real_reverse(*args)

        device.reverse = failing_reverse
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', 0))
            free_port = str(probe.getsockname()[1])
        with self.assertRaisesRegex(AssertionError, 'page never appeared'):
            module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                         '--output', str(self.output), '--port', free_port])
        report = json.loads((self.output / 'result.json').read_text(encoding='utf-8'))
        cleanup = report['evidence']['cleanup']
        self.assertEqual([item['step'] for item in cleanup['errors']], ['reverse'])
        self.assertFalse(device.cert_present)
        self.assertFalse(device.root)
        self.assertIn('CLEANUP FAILED', self.stdout.getvalue())

    def test_successful_run_cleans_only_created_resources(self):
        device = FakeDevice(root=False)
        guard = self.guard_for(device)
        guard.prepare_adbd()
        guard.acquire_reverse()
        guard.prepare_certificate('digest')
        guard.install_certificate('ca.crt')
        cleanup = guard.cleanup()
        self.assertEqual(cleanup, {'errors': [], 'post': {'reverse': False, 'certificate': False, 'adbdRoot': False},
                                   'unconfirmed': []})
        self.assertEqual(device.reverse.mapped, set())
        self.assertFalse(device.cert_present)

    def test_second_run_keeps_preexisting_mapping_and_certificate(self):
        device = FakeDevice(root=True, reverse_ports=(8878,), cert_exists=True)
        guard = self.guard_for(device)
        guard.prepare_adbd()
        self.assertFalse(guard.root_requested)
        self.assertTrue(guard.acquire_reverse())
        self.assertFalse(guard.reverse_created)
        with self.assertRaisesRegex(AssertionError, 'Refusing to overwrite existing certificate'):
            guard.prepare_certificate('digest')
        self.assertFalse(any(call[0] == 'push' for call in device.calls))
        cleanup = guard.cleanup()
        self.assertEqual(cleanup['errors'], [])
        self.assertEqual(cleanup['unconfirmed'], [])
        self.assertIn(8878, device.reverse.mapped)
        self.assertNotIn(('reverse', '--remove', 'tcp:8878'), device.reverse.calls)
        self.assertEqual(device.root, True)
        self.assertFalse(any(call[0] == 'unroot' for call in device.calls))

    def test_existing_certificate_is_not_overwritten_through_main(self):
        device = FakeDevice(root=False)
        module = self.module
        self.stack.enter_context(patch.object(module.ux, 'adb', device))
        self.stack.enter_context(patch.object(module.ux, 'ADB', ['adb', '-s', 'emulator-5554']))
        self.stack.enter_context(patch.object(module.ux, 'launch'))
        original = module.device_path_exists
        with patch.object(module, 'device_path_exists',
                          side_effect=lambda adb, path: True if path.endswith('.0') else original(adb, path)):
            with self.assertRaisesRegex(AssertionError, 'Refusing to overwrite existing certificate'):
                module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                             '--output', str(self.output)])
        self.assertFalse(any(call[0] == 'push' for call in device.calls))
        self.assertFalse(any(call[:2] == ('shell', 'rm') and call[-1].endswith('.0') for call in device.calls))
        self.assertEqual(device.reverse.mapped, set())
        self.assertFalse(device.root)
        report = json.loads((self.output / 'result.json').read_text(encoding='utf-8'))
        self.assertEqual(report['evidence']['cleanup']['errors'], [])
        self.assertTrue(report['evidence']['initialState']['certificate']['existing'])

    def test_rejects_non_emulator_serial_before_touching_device(self):
        device = FakeDevice()
        with patch.object(self.module.ux, 'adb', device):
            with self.assertRaisesRegex(AssertionError, 'dedicated emulator'):
                self.module.main(['--serial', 'R58M123', '--package', 'com.purebrowser.debug',
                                  '--output', str(self.output)])
        self.assertEqual(device.calls, [])

    def test_rejects_emulator_without_qemu_flag(self):
        device = FakeDevice(qemu=False)
        with patch.object(self.module.ux, 'adb', device):
            with self.assertRaisesRegex(AssertionError, 'dedicated emulator'):
                self.module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                                  '--output', str(self.output)])
        self.assertFalse(any(call[0] == 'root' for call in device.calls))

    def test_refuses_when_adb_root_is_unavailable(self):
        device = FakeDevice(allow_root=False, root=False)
        with patch.object(self.module.ux, 'adb', device):
            with self.assertRaisesRegex(AssertionError, 'adb root'):
                self.module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                                  '--output', str(self.output)])
        self.assertFalse(device.root)
        report = json.loads((self.output / 'result.json').read_text(encoding='utf-8'))
        self.assertEqual(report['evidence']['cleanup']['errors'], [])

    def test_cleanup_helpers_attempt_every_step(self):
        seen = []
        errors = self.module.run_cleanup([
            ('first', lambda: (_ for _ in ()).throw(RuntimeError('boom'))),
            ('second', lambda: seen.append('second')),
            ('third', lambda: seen.append('third')),
        ])
        self.assertEqual(seen, ['second', 'third'])
        self.assertEqual(errors[0]['step'], 'first')
        self.assertIn('boom', errors[0]['error'])

    def test_reverse_mapping_parser_uses_endpoint_pair(self):
        adb = Mock(return_value='host tcp:8878 tcp:8878\nother tcp:8878 tcp:8879')
        self.assertTrue(self.module.reverse_mapped(adb, 8878))
        adb = Mock(return_value='host tcp:8877 tcp:8877')
        self.assertFalse(self.module.reverse_mapped(adb, 8878))

    def test_logs_do_not_contain_fixture_password(self):
        device = FakeDevice(root=True)
        guard = self.guard_for(device)
        guard.prepare_adbd()
        guard.acquire_reverse()
        guard.prepare_certificate('digest')
        guard.install_certificate('ca.crt')
        guard.cleanup()
        dumped = repr(device.calls) + self.stdout.getvalue()
        self.assertNotIn('iso-secret', dumped)
        self.assertNotIn('iso-password', dumped)


class PreferenceSnapshotSafetyTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.temp = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stdout = io.StringIO()
        self.stack.enter_context(redirect_stdout(self.stdout))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.ux = load('tools/emulator-ux.py', 'ux_preference_safety')

    def completed(self, returncode=0, stdout=b'', stderr=b''):
        return subprocess.CompletedProcess([], returncode, stdout=stdout, stderr=stderr)

    def test_zero_byte_original_is_a_successful_read_and_is_restored_as_bytes(self):
        run = Mock(side_effect=[self.completed(stdout=b'present'), self.completed(stdout=b'')])
        self.stack.enter_context(patch.object(self.ux.subprocess, 'run', run))
        snapshot = self.ux.snapshot_device_file('/data/user/0/pkg/shared_prefs/settings.xml')
        self.assertEqual(snapshot, self.ux.DeviceFileSnapshot(True, b''))
        write, remove = Mock(), Mock()
        self.ux.restore_device_file(snapshot, write, remove)
        write.assert_called_once_with(b'')
        remove.assert_not_called()

    def test_confirmed_absence_does_not_attempt_cat_and_restores_by_removing(self):
        run = Mock(return_value=self.completed(stdout=b'absent'))
        self.stack.enter_context(patch.object(self.ux.subprocess, 'run', run))
        snapshot = self.ux.snapshot_device_file(
            'shared_prefs/settings.xml', ['run-as', 'pkg'], accessible_root='.')
        self.assertEqual(snapshot, self.ux.DeviceFileSnapshot(False, None))
        self.assertEqual(run.call_count, 1)
        write, remove = Mock(), Mock()
        self.ux.restore_device_file(snapshot, write, remove)
        write.assert_not_called()
        remove.assert_called_once_with()

    def test_cat_failure_is_not_an_absent_file(self):
        def device(command, **kwargs):
            if command[-1].startswith('sh -c '):
                return self.completed(stdout=b'present')
            if 'exec-out' in command:
                # exec-out can report success even when the device command failed.
                return self.completed(stdout=b'permission denied')
            self.assertEqual(command, self.ux.ADB + ['shell', '-T', 'cat /data/user/0/pkg/shared_prefs/settings.xml'])
            return self.completed(returncode=1, stderr=b'permission denied')

        run = Mock(side_effect=device)
        self.stack.enter_context(patch.object(self.ux.subprocess, 'run', run))
        with self.assertRaisesRegex(RuntimeError, 'permission denied'):
            self.ux.snapshot_device_file('/data/user/0/pkg/shared_prefs/settings.xml')

    def test_snapshot_read_preserves_bytes_under_run_as(self):
        data = b'<map>\r\n</map>\n'
        run = Mock(side_effect=[self.completed(stdout=b'present'), self.completed(stdout=data)])
        self.stack.enter_context(patch.object(self.ux.subprocess, 'run', run))
        snapshot = self.ux.snapshot_device_file('shared_prefs/my file.xml', ['run-as', 'pkg'], accessible_root='.')
        self.assertEqual(snapshot.data, data)
        run.assert_called_with(self.ux.ADB + ['shell', '-T', "run-as pkg cat 'shared_prefs/my file.xml'"],
                               capture_output=True, timeout=30)

    def test_shared_cleanup_runs_later_steps_after_failures(self):
        seen = []
        errors = self.ux.run_cleanup([
            ('one', lambda: (_ for _ in ()).throw(RuntimeError('one failed'))),
            ('two', lambda: seen.append('two')),
            ('three', lambda: (_ for _ in ()).throw(RuntimeError('three failed'))),
            ('four', lambda: seen.append('four')),
        ])
        self.assertEqual(seen, ['two', 'four'])
        self.assertEqual([item['step'] for item in errors], ['one', 'three'])

    def test_site_storage_read_failure_stops_before_any_device_write(self):
        module = load('regressions/site-storage-regression.py')
        calls = []

        def adb(*args):
            calls.append(args)
            if args == ('shell', 'id', '-u'):
                return '0'
            if args == ('shell', 'id'):
                return 'uid=0(root)'
            return ''

        self.stack.enter_context(patch.object(module, 'ROOT', self.temp))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        reverse = self.stack.enter_context(patch.object(module.ux, 'acquire_reverse'))
        launch = self.stack.enter_context(patch.object(module.ux, 'launch'))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('preference read failed')))
        self.stack.enter_context(patch.object(sys, 'argv', ['site-storage-regression.py', '--serial', 'emulator-test']))
        with self.assertRaisesRegex(RuntimeError, 'preference read failed'):
            module.main()
        self.assertEqual(calls, [('shell', 'id', '-u'), ('shell', 'id')])
        reverse.assert_not_called()
        launch.assert_not_called()
        report = json.loads((self.temp / 'results/site-storage/result.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('preference read failed', report['error'])
        self.assertEqual(report['cleanupErrors'], [])

    def test_update_read_failure_stops_before_prefs_or_display_writes(self):
        module = load('regressions/update-launch-regression.py')
        calls = []

        def adb(*args):
            calls.append(args)
            if args == ('shell', 'cmd', 'uimode', 'night'):
                return 'Night mode: auto'
            if args == ('shell', 'id'):
                return 'uid=0(root)'
            return ''

        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('update prefs unreadable')))
        self.stack.enter_context(patch.object(module.subprocess, 'check_output', return_value=b'png'))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'update-launch-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, 'update prefs unreadable'):
            module.main()
        self.assertEqual(calls, [('shell', 'cmd', 'uimode', 'night'), ('shell', 'id')])
        report = json.loads((self.temp / 'result.json').read_text(encoding='utf-8'))
        self.assertIn('update prefs unreadable', report['error'])
        self.assertFalse(report['passed'])

    def test_reader_read_failure_still_stops_owned_server_without_touching_device_state(self):
        module = load('regressions/reader-screen-regression.py')
        calls = []

        def adb(*args):
            calls.append(args)
            if args == ('shell', 'id', '-u'):
                return '0'
            if args == ('shell', 'id'):
                return 'uid=0(root)'
            if args[:4] == ('shell', 'cmd', 'locale', 'get-app-locales'):
                return 'Locales for package are [zh-TW]'
            return ''

        server = Mock()
        self.stack.enter_context(patch.object(module, 'ThreadingHTTPServer', return_value=server))
        self.stack.enter_context(patch.object(module.threading, 'Thread'))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        reverse = self.stack.enter_context(patch.object(module.ux, 'acquire_reverse'))
        launch = self.stack.enter_context(patch.object(module.ux, 'launch'))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('reader prefs unreadable')))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'reader-screen-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, 'reader prefs unreadable'):
            module.main()
        self.assertEqual(calls, [
            ('shell', 'id', '-u'), ('shell', 'id'),
            ('shell', 'cmd', 'locale', 'get-app-locales', 'com.purebrowser.debug'),
        ])
        reverse.assert_not_called()
        launch.assert_not_called()
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        report = json.loads((self.temp / 'report.json').read_text(encoding='utf-8'))
        self.assertIn('reader prefs unreadable', report['error'])
        self.assertFalse(report['passed'])

    def test_session_state_read_failure_stops_before_force_stop_or_reverse(self):
        module = load('regressions/session-state-regression.py')
        adb = Mock(side_effect=lambda *args: '0' if args == ('shell', 'id', '-u')
                   else '1' if args == ('shell', 'settings', 'get', 'system', 'font_scale') else '')
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('session prefs unreadable')))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'session-state-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, 'session prefs unreadable'):
            module.main()
        self.assertFalse(any(call.args[:2] == ('shell', 'am') and call.args[2:3] == ('force-stop',)
                             for call in adb.call_args_list))
        self.assertFalse(any(call.args[:2] == ('reverse', '--no-rebind') for call in adb.call_args_list))

    def test_update_sources_read_failure_is_reported_without_device_state_writes(self):
        module = load('regressions/update-sources-regression.py')
        adb = Mock(side_effect=lambda *args: '0' if args == ('shell', 'id', '-u') else '')
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('update prefs unreadable')))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'update-sources-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, 'update prefs unreadable'):
            module.main()
        self.assertFalse(any(call.args[:2] == ('shell', 'am') and call.args[2:3] == ('force-stop',)
                             for call in adb.call_args_list))
        self.assertFalse(any(call.args[:2] == ('shell', 'rm') for call in adb.call_args_list))
        report = json.loads((self.temp / 'result.json').read_text(encoding='utf-8'))
        self.assertIn('update prefs unreadable', report['error'])
        self.assertFalse(report['passed'])

    def test_cosmetic_flash_read_failure_does_not_remove_unreadable_fixture(self):
        module = load('regressions/cosmetic-flash-regression.py')
        adb = Mock(side_effect=lambda *args: {
            ('shell', 'getprop', 'sys.boot_completed'): '1',
            ('shell', 'getprop', 'ro.kernel.qemu'): '1',
            ('shell', 'id', '-u'): '0',
            ('shell', 'getprop', 'ro.build.version.sdk'): '37',
        }.get(args, ''))
        self.stack.enter_context(patch.object(module, 'ROOT', self.temp))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'acquire_reverse', return_value=False))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('fixture unreadable')))
        with self.assertRaisesRegex(RuntimeError, 'fixture unreadable'):
            module.run(types.SimpleNamespace(serial='emulator-test', package='com.purebrowser',
                                             expect_flash=False))
        self.assertFalse(any(call.args[:2] == ('shell', 'rm') for call in adb.call_args_list))
        self.assertFalse(any(call.args[:2] == ('reverse', '--remove') for call in adb.call_args_list))
        report = next((self.temp / 'results').glob('cosmetic-flash-emulator-test.json'))
        self.assertIn('fixture unreadable', json.loads(report.read_text(encoding='utf-8'))['error'])

    def test_bookmark_drag_removes_only_a_reverse_mapping_it_created(self):
        module = load('regressions/bookmark-drag-regression.py')
        for created in (False, True):
            with self.subTest(created=created):
                adb = Mock(side_effect=lambda *args: {
                    ('shell', 'getprop', 'ro.kernel.qemu'): '1',
                    ('shell', 'id', '-u'): '0',
                    ('shell', 'pm', 'path', 'com.purebrowser'): 'package:/data/app/base.apk',
                    ('shell', 'sha256sum', '/data/app/base.apk'): 'abc /data/app/base.apk',
                    ('shell', 'getprop', 'ro.build.version.sdk'): '37',
                }.get(args, ''))
                with patch.object(module, 'ROOT', self.temp), \
                        patch.object(module.ux, 'adb', adb), \
                        patch.object(module.ux, 'acquire_reverse', return_value=created), \
                        patch.object(module.ux, 'launch', side_effect=RuntimeError('stop after setup')):
                    with self.assertRaisesRegex(RuntimeError, 'stop after setup'):
                        module.run('emulator-test', 'com.purebrowser')
                removed = any(call.args == ('reverse', '--remove', 'tcp:8875')
                              for call in adb.call_args_list)
                self.assertEqual(removed, created)

    def test_lifecycle_boundary_removes_only_a_reverse_mapping_it_created(self):
        module = load('regressions/lifecycle-boundaries-regression.py')
        for created in (False, True):
            with self.subTest(created=created):
                adb = Mock(side_effect=lambda *args: {
                    ('shell', 'cmd', 'uimode', 'night'): 'Night mode: yes',
                    ('shell', 'settings', 'get', 'system', 'font_scale'): '1.0',
                    ('shell', 'getprop', 'ro.build.version.sdk'): '37',
                    ('shell', 'pm', 'path', 'com.purebrowser'): 'package:/data/app/base.apk',
                    ('shell', 'sha256sum', '/data/app/base.apk'): 'abc /data/app/base.apk',
                }.get(args, ''))
                self.stack.enter_context(patch.object(module.ux, 'adb', adb))
                self.stack.enter_context(patch.object(module.ux, 'acquire_reverse', return_value=created))
                self.stack.enter_context(patch.object(module.ux, 'launch', side_effect=RuntimeError('stop after setup')))
                self.stack.enter_context(patch.object(module.ux, 'nodes',
                    return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')))
                self.stack.enter_context(patch.object(module.subprocess, 'check_output', return_value=b'png'))
                self.stack.enter_context(patch.object(sys, 'argv', [
                    'lifecycle-boundaries-regression.py', '--serial', 'emulator-test',
                    '--section', 'media', '--output', str(self.temp / ('life-' + str(created)))]))
                with self.assertRaisesRegex(RuntimeError, 'stop after setup'):
                    module.main()
                removed = any(call.args == ('reverse', '--remove', 'tcp:8875')
                              for call in adb.call_args_list)
                self.assertEqual(removed, created)
                adb.reset_mock()

    def test_home_shortcut_fixture_reservation_refuses_preexisting_download_files(self):
        path = VALIDATION / 'regressions/home-shortcut-regression.py'
        tree = ast.parse(path.read_text(encoding='utf-8'), filename=str(path))
        helper = next(node for node in tree.body if isinstance(node, ast.FunctionDef)
                      and node.name == 'reserve_device_fixture')
        namespace = {'ux': types.SimpleNamespace(snapshot_device_file=Mock(
            return_value=self.ux.DeviceFileSnapshot(True, b'original')))}
        exec(compile(ast.Module(body=[helper], type_ignores=[]), str(path), 'exec'), namespace)
        with self.assertRaisesRegex(AssertionError, 'Refusing to overwrite an existing fixture file'):
            namespace['reserve_device_fixture']('/sdcard/Download/shortcut-editor-fixture.png')
        namespace['ux'].snapshot_device_file.assert_called_once_with(
            '/sdcard/Download/shortcut-editor-fixture.png', accessible_root='/sdcard/Download')

    def reader_until_failure(self, browser, *, fail_reverse):
        module = load('regressions/reader-screen-regression.py')
        calls = []

        def adb(*args):
            calls.append(args)
            replies = {
                ('shell', 'id', '-u'): '0',
                ('shell', 'id'): 'uid=0(root)',
                ('shell', 'settings', 'get', 'system', 'font_scale'): '1.4',
                ('shell', 'wm', 'size'): 'Physical size: 1080x1920\nOverride size: 900x1600',
                ('shell', 'wm', 'density'): 'Physical density: 480\nOverride density: 280',
                ('shell', 'cmd', 'uimode', 'night'): 'Night mode: auto',
            }
            if args[:4] == ('shell', 'cmd', 'locale', 'get-app-locales'):
                return 'Locales for package are [zh-TW]'
            if args[:4] == ('shell', 'stat', '-c', '%u'):
                return '10001'
            if args[:3] == ('shell', 'pm', 'path'):
                return 'package:/data/app/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return 'abc /data/app/base.apk'
            if args == ('shell', 'settings', 'put', 'system', 'font_scale', '1.4'):
                raise RuntimeError('font restore failed')
            return replies.get(args, '')

        server = Mock()
        self.stack.enter_context(patch.object(module, 'ThreadingHTTPServer', return_value=server))
        self.stack.enter_context(patch.object(module.threading, 'Thread'))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'launch', side_effect=[None, RuntimeError('article launch failed')]))
        self.stack.enter_context(patch.object(
            module.ux, 'nodes', return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')))
        self.stack.enter_context(patch.object(module.subprocess, 'check_output', return_value=b'png'))
        failure = 'reverse setup failed' if fail_reverse else 'article launch failed'
        self.stack.enter_context(patch.object(module.ux, 'acquire_reverse', return_value=False,
                                              side_effect=RuntimeError(failure) if fail_reverse else None))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=[
                                                  self.ux.DeviceFileSnapshot(True, b'<map/>'),
                                                  self.ux.DeviceFileSnapshot(browser is not None, browser),
                                                  self.ux.DeviceFileSnapshot(True, b''),
                                              ]))
        writes = []
        self.stack.enter_context(patch.object(
            module.subprocess, 'run',
            side_effect=lambda *args, **kwargs: writes.append((args, kwargs)) or self.completed()))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'reader-screen-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, failure):
            module.main()
        self.assertIn(('shell', 'wm', 'size', '900x1600'), calls)
        self.assertIn(('shell', 'wm', 'density', '280'), calls)
        self.assertIn(('shell', 'cmd', 'uimode', 'night', 'auto'), calls)
        self.assertIn(('shell', 'cmd', 'locale', 'set-app-locales', 'com.purebrowser.debug',
                       '--locales', 'zh-TW'), calls)
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        report = json.loads((self.temp / 'report.json').read_text(encoding='utf-8'))
        self.assertIn(failure, report['error'])
        self.assertEqual([item['step'] for item in report['cleanupErrors']], ['font-scale'])
        self.assertFalse(report['passed'])
        return calls, [kwargs['input'] for _, kwargs in writes]

    def test_reader_cleanup_restores_actual_display_values_after_another_cleanup_fails(self):
        calls, writes = self.reader_until_failure(None, fail_reverse=True)
        self.assertEqual(writes, [b'<map/>', b''])
        self.assertIn(('shell', 'rm', '-f',
                       '/data/user/0/com.purebrowser.debug/shared_prefs/browser_preferences.xml'), calls)

    def test_reader_default_section_edits_a_copy_and_restores_browser_preferences(self):
        saved = b'<map><boolean name="bottom_address_bar" value="true"/><string name="other">keep</string></map>'
        for original in (saved, None, b''):
            with self.subTest(original=original):
                calls, writes = self.reader_until_failure(original, fail_reverse=False)
                browser = ET.fromstring(writes[0])
                self.assertEqual([item.get('value') for item in browser.findall("*[@name='bottom_address_bar']")],
                                 ['false'])
                self.assertEqual(browser.findtext("*[@name='other']"), 'keep' if original else None)
                self.assertEqual(writes[2:], [b'<map/>'] + ([] if original is None else [original]) + [b''])
                remove = ('shell', 'rm', '-f',
                          '/data/user/0/com.purebrowser.debug/shared_prefs/browser_preferences.xml')
                self.assertEqual(remove in calls, original is None)

    def test_translation_read_failure_still_stops_owned_server_before_launch_or_reverse(self):
        module = load('regressions/translation-regression.py')
        calls = []

        def adb(*args):
            calls.append(args)
            return 'uid=0(root)' if args == ('shell', 'id') else ''

        server = Mock()
        self.stack.enter_context(patch.object(module, 'ThreadingHTTPServer', return_value=server))
        self.stack.enter_context(patch.object(module.threading, 'Thread'))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        reverse = self.stack.enter_context(patch.object(module.ux, 'acquire_reverse'))
        launch = self.stack.enter_context(patch.object(module.ux, 'launch'))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              side_effect=RuntimeError('translation prefs unreadable')))
        self.stack.enter_context(patch.object(sys, 'argv', [
            'translation-regression.py', '--serial', 'emulator-test', '--output', str(self.temp)]))
        with self.assertRaisesRegex(RuntimeError, 'translation prefs unreadable'):
            module.main()
        self.assertEqual(calls, [('shell', 'id')])
        reverse.assert_not_called()
        launch.assert_not_called()
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        report = json.loads((self.temp / 'result.json').read_text(encoding='utf-8'))
        self.assertIn('translation prefs unreadable', report['error'])
        self.assertFalse(report['passed'])

    def test_home_shortcut_read_failure_stops_before_reverse_or_preference_writes(self):
        copied = self.temp / 'validation/regressions/home-shortcut-regression.py'
        copied.parent.mkdir(parents=True)
        copied.write_text((VALIDATION / 'regressions/home-shortcut-regression.py').read_text(encoding='utf-8'),
                          encoding='utf-8')
        calls = []

        def adb(*args):
            calls.append(args)
            replies = {
                ('shell', 'getprop', 'ro.kernel.qemu'): '1',
                ('shell', 'id', '-u'): '0',
                ('shell', 'getprop', 'ro.build.version.sdk'): '37',
                ('shell', 'id'): 'uid=0(root)',
            }
            return replies.get(args, '')

        fake_ux = types.ModuleType('ux')
        fake_ux.PACKAGE = 'com.purebrowser'
        fake_ux.ADB = []
        fake_ux.adb = adb
        fake_ux.snapshot_device_file = Mock(side_effect=RuntimeError('home prefs unreadable'))
        fake_ux.acquire_reverse = Mock()
        fake_ux.run_cleanup = self.ux.run_cleanup

        class Loader:
            def create_module(self, _spec):
                return fake_ux

            def exec_module(self, _module):
                pass

        real_spec = importlib.util.spec_from_file_location

        def select_spec(name, location):
            if name == 'ux':
                return importlib.util.spec_from_loader(name, Loader())
            return real_spec(name, location)

        spec = importlib.util.spec_from_file_location('home_shortcut_safety_test', copied)
        module = importlib.util.module_from_spec(spec)
        with patch.object(importlib.util, 'spec_from_file_location', side_effect=select_spec), \
                patch.object(sys, 'argv', ['home-shortcut-regression.py', '--serial', 'emulator-test']):
            with self.assertRaisesRegex(RuntimeError, 'home prefs unreadable'):
                spec.loader.exec_module(module)
        self.assertEqual(calls, [
            ('shell', 'getprop', 'ro.kernel.qemu'), ('shell', 'id', '-u'),
            ('shell', 'getprop', 'ro.build.version.sdk'), ('shell', 'id'),
        ])
        fake_ux.acquire_reverse.assert_not_called()
        report = json.loads((self.temp / 'validation/results/api37-home-shortcut.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('home prefs unreadable', report['error'])
        self.assertEqual(report['cleanupErrors'], [])

    def test_site_storage_cleanup_is_independent_and_preserves_primary_failure(self):
        module = load('regressions/site-storage-regression.py')
        calls = []
        pushes = 0

        def adb(*args):
            nonlocal pushes
            calls.append(args)
            if args == ('shell', 'id', '-u'):
                return '0'
            if args == ('shell', 'id'):
                return 'uid=0(root)'
            if args and args[0] == 'push':
                pushes += 1
                if pushes == 1:
                    raise AssertionError('functional write failed')
                raise RuntimeError('preference restore failed')
            if args[:2] == ('reverse', '--remove'):
                raise RuntimeError('reverse cleanup failed')
            return ''

        self.stack.enter_context(patch.object(module, 'ROOT', self.temp))
        self.stack.enter_context(patch.object(module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(module.ux, 'snapshot_device_file',
                                              return_value=self.ux.DeviceFileSnapshot(True, b'original')))
        self.stack.enter_context(patch.object(module.ux, 'acquire_reverse', return_value=True))
        snapshot = self.stack.enter_context(patch.object(module.ux, 'snapshot'))
        launch = self.stack.enter_context(patch.object(module.ux, 'launch'))
        self.stack.enter_context(patch.object(sys, 'argv', ['site-storage-regression.py', '--serial', 'emulator-test']))
        with self.assertRaisesRegex(AssertionError, 'functional write failed'):
            module.main()
        self.assertEqual(pushes, 2)  # the restore is attempted after the first fixture write fails
        snapshot.assert_called_once()
        launch.assert_called_once_with()
        self.assertIn(('reverse', '--remove', 'tcp:8875'), calls)
        report = json.loads((self.temp / 'results/site-storage/result.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('functional write failed', report['error'])
        self.assertEqual([item['step'] for item in report['cleanupErrors']], ['preferences', 'reverse'])
        self.assertIn('preference restore failed', report['cleanupErrors'][0]['error'])
        self.assertNotIn('preference restore failed', report['error'])


class SiteFilterCleanupTests(unittest.TestCase):
    def test_failure_on_second_origin_restores_only_the_original_site_before_global_settings(self):
        script = load('regressions/site-filter-regression.py')
        original = 'http://127.0.0.1:8875/'
        test = Mock(base=original, checks=[], apk_hash='fixture')
        test.named_switch.return_value = [{'checked': 'true'}]
        order = []
        test.set_switch.side_effect = lambda name, value: order.append((name, value))
        def wait_for_page(_):
            if test.base != original:
                raise RuntimeError('second origin failed')
        test.wait.side_effect = wait_for_page
        ux = Mock(run_cleanup=script.ux.run_cleanup)
        ux.adb.return_value = 'reset'
        ux.resource_strings.return_value = {key: key for key in script.ux.resource_strings('values')}
        ux.nodes.side_effect = [
            (ET.fromstring(f'<root><node checkable="true" checked="{checked}"/></root>'), None)
            for checked in ('true', 'false')
        ]
        ux.tap_node.side_effect = lambda row: order.append((test.base, row.get('checked')))
        with tempfile.TemporaryDirectory() as output, patch.object(script, 'ux', ux), \
                patch.object(script.features, 'Regression', return_value=test), \
                patch.object(script.time, 'sleep'), \
                patch.object(sys, 'argv', ['site-filter', '--serial', 'emulator-5554', '--output', output]):
            with self.assertRaisesRegex(RuntimeError, 'second origin failed'):
                script.main()
            result = json.loads((Path(output) / 'report.json').read_text(encoding='utf-8'))
        self.assertEqual([], result['cleanupErrors'])
        self.assertFalse(result['passed'])
        self.assertEqual([(original, 'true'), (original, 'false')], [step for step in order if step[0] == original])
        self.assertEqual(('ui_ad_filtering', True), order[-1])


class ProfileCleanupTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.output = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stdout = io.StringIO()
        self.stack.enter_context(redirect_stdout(self.stdout))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load('regressions/profile-cleanup-regression.py')
        self.stack.enter_context(patch.object(self.module.ux, 'nodes', return_value=(ET.fromstring('<hierarchy/>'), '')))
        self.stack.enter_context(patch.object(self.module.ux, 'resource_labels', return_value=set()))

    def test_reverse_remove_failure_is_independent_of_primary_failure(self):
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:2] == ('reverse', '--list'):
                return ''
            if args[:2] == ('reverse', '--remove'):
                raise RuntimeError('reverse --remove failed')
            if args[:3] == ('shell', 'logcat', '-b'):
                return ''
            return ''

        self.stack.enter_context(patch.object(self.module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(self.module.ux, 'launch', side_effect=AssertionError('storage wrong')))
        with self.assertRaisesRegex(AssertionError, 'storage wrong'):
            self.module.main(['--serial', 'emulator-test', '--output', str(self.output)])
        self.assertIn(('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875'), calls)
        self.assertIn(('reverse', '--remove', 'tcp:8875'), calls)
        errors = json.loads((self.output / 'cleanup-errors.json').read_text(encoding='utf-8'))
        self.assertEqual(errors[0]['step'], 'reverse')
        self.assertIn('reverse --remove failed', errors[0]['error'])
        self.assertIn('CLEANUP FAILED', self.stdout.getvalue())

    def test_preexisting_mapping_is_not_removed_and_repeated_run_is_idempotent(self):
        for _ in range(2):
            calls = []

            def adb(*args):
                calls.append(args)
                if args[:2] == ('reverse', '--list'):
                    return 'host tcp:8875 tcp:8875'
                if args[:3] == ('shell', 'logcat', '-b'):
                    return ''
                return ''

            with patch.object(self.module.ux, 'adb', adb), \
                    patch.object(self.module.ux, 'launch', side_effect=SystemExit(0)):
                with self.assertRaises(SystemExit):
                    self.module.main(['--serial', 'emulator-test', '--output', str(self.output)])
            self.assertFalse(any(call[:2] == ('reverse', '--remove') for call in calls))
            self.assertFalse(any(call[:2] == ('reverse', '--no-rebind') for call in calls))

    def test_cleanup_failure_without_primary_error_is_raised(self):
        def adb(*args):
            if args[:2] == ('reverse', '--list'):
                return ''
            if args[:2] == ('reverse', '--remove'):
                raise RuntimeError('remove failed')
            return ''

        self.stack.enter_context(patch.object(self.module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(self.module.ux, 'launch', side_effect=SystemExit(0)))
        with self.assertRaisesRegex(AssertionError, 'Cleanup failed'):
            self.module.main(['--serial', 'emulator-test', '--output', str(self.output)])

    def test_assertion_abort_still_removes_created_mapping(self):
        calls = []

        def adb(*args):
            calls.append(args)
            return ''

        self.stack.enter_context(patch.object(self.module.ux, 'adb', adb))
        self.stack.enter_context(patch.object(self.module.ux, 'launch', side_effect=AssertionError('aborted')))
        with self.assertRaisesRegex(AssertionError, 'aborted'):
            self.module.main(['--serial', 'emulator-test', '--output', str(self.output)])
        self.assertEqual([call for call in calls if call[:2] == ('reverse', '--remove')],
                         [('reverse', '--remove', 'tcp:8875')])
        self.assertFalse((self.output / 'cleanup-errors.json').exists())


class VideoCleanupTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.module = load('regressions/video-regression.py')
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))

    def make_test(self, adb):
        self.stack.enter_context(patch.object(self.module.ux, 'adb', adb))
        test = self.module.Regression.__new__(self.module.Regression)
        test.cleanup_errors = []
        return test

    def test_restore_attempts_every_setting_and_created_reverse_independently(self):
        calls = []
        adb = Mock(side_effect=lambda *args: calls.append(args) or '')
        test = self.make_test(adb)
        environment = {'settings': {'accelerometer_rotation': '0', 'user_rotation': 'null'},
                       'acceleration': '0.0:9.8:0.0', 'volume': 5, 'reverse': [8875]}
        test.restore_environment(environment, [8876])
        self.assertIn(('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0'), calls)
        self.assertIn(('shell', 'settings', 'delete', 'system', 'user_rotation'), calls)
        self.assertIn(('emu', 'sensor', 'set', 'acceleration', '0.0:9.8:0.0'), calls)
        self.assertIn(('shell', 'cmd', 'media_session', 'volume', '--stream', '3', '--set', '5'), calls)
        self.assertIn(('reverse', '--remove', 'tcp:8876'), calls)
        self.assertNotIn(('reverse', '--remove', 'tcp:8875'), calls)

    def test_remove_failure_does_not_skip_sensor_or_setting_restore(self):
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:2] == ('reverse', '--remove'):
                raise RuntimeError('remove failed')
            return ''

        test = self.make_test(adb)
        environment = {'settings': {'accelerometer_rotation': '1', 'user_rotation': '0'},
                       'acceleration': '0:9.8:0', 'volume': 3, 'reverse': []}
        errors = test.restore_environment(environment, [8875, 8876])
        self.assertEqual([error['step'] for error in errors], ['reverse:8875', 'reverse:8876'])
        self.assertIn(('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '1'), calls)
        self.assertIn(('emu', 'sensor', 'set', 'acceleration', '0:9.8:0'), calls)

    def test_apply_does_not_rebind_preexisting_mapping(self):
        adb = Mock(side_effect=lambda *args: 'host tcp:8875 tcp:8875' if args[:2] == ('reverse', '--list') else '')
        test = self.make_test(adb)
        self.stack.enter_context(patch.object(self.module.time, 'sleep'))
        created = []
        test.apply_environment({'settings': {}, 'acceleration': None, 'volume': 3, 'reverse': [8875]}, created)
        self.assertEqual(created, [8876])
        adb.assert_any_call('reverse', '--no-rebind', 'tcp:8876', 'tcp:8876')
        self.assertNotIn(call('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875'), adb.call_args_list)

    def test_sensor_value_rejects_freeform_output(self):
        self.assertEqual(self.module.sensor_value('acceleration = 3.0:9.81:-0.5'), '3.0:9.81:-0.5')
        self.assertEqual(self.module.sensor_value('acceleration = 3.0:9.81:-0.5\r\nOK'), '3.0:9.81:-0.5')
        self.assertIsNone(self.module.sensor_value('acceleration = unknown'))


class GestureDismissTests(unittest.TestCase):
    def setUp(self):
        self.module = load('regressions/gesture-dismiss-regression.py')

    def test_failed_gesture_still_releases_the_press(self):
        events = []
        with self.assertRaisesRegex(RuntimeError, 'sheet query failed'):
            with self.module.held_gesture(lambda kind, x, y: events.append((kind, x, y)), 10, 20) as gesture:
                gesture.move(120)
                raise RuntimeError('sheet query failed')
        self.assertEqual(events, [('DOWN', 10, 20), ('MOVE', 10, 120), ('UP', 10, 120)])

    def test_release_is_sent_at_most_once(self):
        events = []
        with self.module.held_gesture(lambda kind, x, y: events.append((kind, x, y)), 10, 20) as gesture:
            gesture.release()
            gesture.release()
        self.assertEqual([event[0] for event in events], ['DOWN', 'UP'])

    def run_gesture_stage(self, short_drag_settles, *, long_drag_dismisses=True):
        import json
        with tempfile.TemporaryDirectory() as output:
            module = load('regressions/gesture-dismiss-regression.py')
            state = {'present': True, 'top': 1000, 'dragging': False, 'start_y': 0}
            events = []

            def adb(*args):
                if args[:4] == ('shell', 'input', 'motionevent', 'DOWN'):
                    state['dragging'] = True
                    state['start_y'] = int(args[5])
                elif args[:4] == ('shell', 'input', 'motionevent', 'MOVE') and state['dragging']:
                    state['top'] = 1000 + max(0, int(args[5]) - state['start_y'] - 24)
                elif args[:4] == ('shell', 'input', 'motionevent', 'UP') and state['dragging']:
                    state['dragging'] = False
                    travel = state['top'] - 1000
                    # The 1,000px sheet settles to the nearest anchor after a held release.
                    if travel > 500 and long_drag_dismisses:
                        state['present'] = False
                    elif 160 < travel < 500 and not short_drag_settles:
                        state['present'] = False
                    else:
                        state['top'] = 1000
                if args[:3] == ('shell', 'pm', 'path'):
                    return 'package:/data/app/base.apk'
                if args[:2] == ('shell', 'sha256sum'):
                    return 'abc /data/app/base.apk'
                return ''

            def window_nodes():
                root = ET.Element('hierarchy')
                if state['present']:
                    top = state['top']
                    surface = ET.SubElement(root, 'node', bounds=f'[0,{top - 80}][1000,1920]')
                    ET.SubElement(surface, 'node', {'resource-id': 'browser_menu',
                                                    'bounds': f'[0,{top}][1000,1800]'})
                return root, ''

            def close_menu():
                events.append('close')
                state['present'] = False

            def open_menu(_name):
                events.append('open')
                state.update(present=True, top=1000)

            with patch.object(module.ux, 'adb', adb), \
                    patch.object(module.ux, 'launch'), \
                    patch.object(module.ux, 'window_nodes', window_nodes), \
                    patch.object(module.ux, 'close_menu', close_menu), \
                    patch.object(module.ux, 'tap_resource', side_effect=open_menu), \
                    patch.object(module.ux, 'expect_menu', side_effect=lambda: open_menu('menu')), \
                    patch.object(module.time, 'sleep'), \
                    patch.object(sys, 'argv', ['gesture-dismiss-regression.py', '--serial', 'emulator-test',
                                               '--output', output]):
                with redirect_stdout(io.StringIO()):
                    with self.assertRaises(SystemExit) as exit_info:
                        module.main()
            report = json.loads(Path(output).joinpath('gesture-dismiss.json').read_text(encoding='utf-8'))
            return exit_info.exception.code, events, report

    def test_long_drag_must_dismiss_the_sheet(self):
        code, _, report = self.run_gesture_stage(True, long_drag_dismisses=False)
        self.assertEqual(code, 1)
        self.assertFalse(report['passed'])
        self.assertEqual([check['name'] for check in report['checks'] if not check['passed']],
                         ['a long pull dismisses the sheet'])

    def test_short_drag_only_closes_sheet_when_still_present(self):
        code, events, report = self.run_gesture_stage(True)
        self.assertEqual(code, 0)
        self.assertTrue(report['passed'])
        self.assertEqual(events[-2:], ['open', 'close'])

        code, events, report = self.run_gesture_stage(False)
        self.assertEqual(code, 1)
        self.assertFalse(report['passed'])
        # A failed rebound leaves the sheet absent: Back/close must not be issued for it.
        self.assertEqual(events[-1], 'open')
        self.assertNotIn('close', events[-2:])


if __name__ == '__main__':
    unittest.main()
