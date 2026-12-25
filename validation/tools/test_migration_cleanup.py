"""Host-only checks for migration cleanup and backup schema assertions."""
from contextlib import nullcontext, redirect_stderr, redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import call, patch

VALIDATION = Path(__file__).resolve().parents[1]


def load(relative, name):
    spec = importlib.util.spec_from_file_location(name, VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class SiteSettingsEnvironmentTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load('regressions/site-settings-regression.py', 'site_settings_environment_test')

    def test_locale_override_preserves_tags_and_empty_state(self):
        self.assertEqual(self.module.locale_override('App locales: [zh-Hant,en]\n'), 'zh-Hant,en')
        self.assertEqual(self.module.locale_override('App locales: []\n'), '')
        with self.assertRaisesRegex(AssertionError, 'Cannot read per-app locales'):
            self.module.locale_override('unknown response')

    def test_density_override_distinguishes_override_from_physical_density(self):
        self.assertEqual(self.module.density_override(
            'Physical density: 480\nOverride density: 540\n'), '540')
        self.assertEqual(self.module.density_override('Physical density: 480\n'), 'reset')
        with self.assertRaisesRegex(AssertionError, 'Cannot read display density'):
            self.module.density_override('unknown response')

    def test_density_failure_does_not_skip_exact_locale_restoration(self):
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:3] == ('shell', 'wm', 'density'):
                raise RuntimeError('density restore failed')
            return ''

        errors = self.module.run_cleanup(self.module.language_density_cleanup(
            adb, 'com.purebrowser', 'zh-Hant,en', '540'))
        self.assertEqual([item['step'] for item in errors], ['wm-density'])
        self.assertIn(('shell', 'wm', 'density', '540'), calls)
        self.assertIn(('shell', 'cmd', 'locale', 'set-app-locales', 'com.purebrowser',
                       '--user', '0', '--locales', 'zh-Hant,en'), calls)
        calls.clear()
        self.module.run_cleanup(self.module.language_density_cleanup(
            adb, 'com.purebrowser', '', 'reset'))
        self.assertIn(('shell', 'cmd', 'locale', 'set-app-locales', 'com.purebrowser',
                       '--user', '0'), calls)


class MigrationCleanupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)

    def run_until_primary_failure(self, existing_ports=(), fail_result_write=False):
        output = Path(tempfile.mkdtemp(dir=self.temp.name))
        calls = []

        def check_output(command, **_kwargs):
            args = tuple(command[3:])
            calls.append(args)
            joined = ' '.join(args)
            replies = {
                'shell settings get system font_scale': '1.25\n',
                'shell settings get system user_rotation': '2\n',
                'shell id -u': '2000\n',
                'reverse --list': '\n'.join(
                    'host tcp:{0} tcp:{0}'.format(port) for port in existing_ports) + '\n',
            }
            if joined in replies:
                return replies[joined]
            if joined == 'shell pm clear com.purebrowser':
                raise AssertionError('functional failure')
            if joined == 'shell wm size reset':
                raise RuntimeError('cleanup size failed')
            return ''

        def run(command, **_kwargs):
            return subprocess.CompletedProcess(command, 0, stdout='', stderr='')

        spec = importlib.util.spec_from_file_location(
            'migration_cleanup_test_' + str(len(calls)), VALIDATION / 'regressions/migration-regression.py')
        module = importlib.util.module_from_spec(spec)
        argv = ['migration-regression.py', '--serial', 'emulator-test', '--output', str(output)]
        write_failure = (patch.object(Path, 'write_text', side_effect=OSError('result write failed'))
                         if fail_result_write else nullcontext())
        with patch.object(sys, 'argv', argv), \
                patch.object(subprocess, 'check_output', side_effect=check_output), \
                patch.object(subprocess, 'run', side_effect=run), write_failure, \
                redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            with self.assertRaisesRegex(AssertionError, 'functional failure'):
                spec.loader.exec_module(module)
        report = (None if fail_result_write else
                  json.loads((output / 'result.json').read_text(encoding='utf-8')))
        return module, calls, report

    def test_primary_error_survives_cleanup_failure_and_result_is_written(self):
        _module, calls, report = self.run_until_primary_failure()
        joined = [' '.join(args) for args in calls]
        self.assertIn("AssertionError('functional failure')", report['error'])
        self.assertEqual([item['step'] for item in report['cleanupErrors']], ['wm-size'])
        self.assertIn('cleanup size failed', report['cleanupErrors'][0]['error'])
        for expected in (
                'shell wm density reset',
                'shell settings put system font_scale 1.25',
                'shell settings put system user_rotation 2',
                'reverse --remove tcp:8875',
                'reverse --remove tcp:8876',
                'unroot',
                'wait-for-device'):
            self.assertIn(expected, joined)

    def test_primary_error_survives_result_write_failure(self):
        _module, calls, report = self.run_until_primary_failure(fail_result_write=True)
        self.assertIsNone(report)
        self.assertIn(('reverse', '--remove', 'tcp:8875'), calls)
        self.assertIn(('unroot',), calls)

    def test_successful_system_exit_does_not_hide_cleanup_failure(self):
        module, _calls, _report = self.run_until_primary_failure()

        def classify(error=None):
            try:
                if error is not None:
                    raise error
            except BaseException:
                return module.primary_error_active()
            return module.primary_error_active()

        self.assertFalse(classify())
        self.assertFalse(classify(SystemExit()))
        self.assertFalse(classify(SystemExit(0)))
        self.assertTrue(classify(SystemExit(2)))
        self.assertTrue(classify(AssertionError('functional failure')))

    def test_file_registration_refuses_preexisting_path(self):
        module, _calls, _report = self.run_until_primary_failure()
        module.files.clear()
        with patch.object(module.ux, 'adb', return_value='present'):
            with self.assertRaisesRegex(AssertionError, 'Refusing to overwrite'):
                module.register_device_file('/sdcard/Download/existing.json')
        self.assertEqual(module.files, [])
        with patch.object(module.ux, 'adb', return_value='absent'):
            module.register_device_file('/sdcard/Download/new.json')
        self.assertEqual(module.files, ['/sdcard/Download/new.json'])

    def test_missing_export_directory_only_passes_with_confirmed_absence(self):
        module, _calls, _report = self.run_until_primary_failure()
        directory = '/sdcard/Download/failed export'
        for probe in ('absent', '', 'error'):
            with self.subTest(probe=probe):
                def adb(*args):
                    if args[1] == 'rmdir' or (args[1] == 'sh' and probe == 'error'):
                        raise subprocess.CalledProcessError(1, args)
                    if args[1] == 'sh':
                        self.assertIn("[ ! -e '/sdcard/Download/failed export' ]", args[-1])
                        return probe

                steps = module.created_resource_cleanup(adb, [], [directory])
                failures = module.run_cleanup(steps)
                self.assertEqual([item['step'] for item in failures],
                                 [] if probe == 'absent' else ['directory:' + directory])

    def test_failed_export_registers_its_replacement_directory_before_password_entry(self):
        module, _calls, _report = self.run_until_primary_failure()
        path = '/sdcard/Download/pure-migration-missing-export.json'
        with patch.object(module, 'ux') as ux, patch.object(module, 'set_text'), \
                patch.object(module, 'secret_fields', side_effect=RuntimeError('password entry failed')):
            ux.adb.return_value = 'absent'
            with self.assertRaisesRegex(RuntimeError, 'password entry failed'):
                module.failed_export()
            self.assertEqual(ux.adb.call_args_list[-2:], [
                call('shell', 'rm', '-f', path), call('shell', 'mkdir', path)])
            self.assertNotIn(path, module.files)
            self.assertEqual(module.directories, [path])
            ux.adb.reset_mock()
            steps = module.created_resource_cleanup(ux.adb, module.files, module.directories)
            self.assertEqual(module.run_cleanup(steps), [])
            self.assertEqual(ux.adb.call_args_list, [
                call('shell', 'rmdir', path),
                call('shell', 'content', 'call', '--uri', 'content://media', '--method', 'scan_file',
                     '--arg', '/storage/emulated/0/Download/pure-migration-missing-export.json'),
            ])

    def test_file_and_empty_directory_cleanup_is_independent_and_scoped(self):
        module, _calls, _report = self.run_until_primary_failure()
        calls = []

        def adb(*args):
            calls.append(args)
            if args == ('shell', 'rm', '-f', '/sdcard/Download/first.json'):
                raise RuntimeError('remove failed')
            return ''

        steps = module.created_resource_cleanup(
            adb,
            ['/sdcard/Download/first.json', '/sdcard/Download/second.json'],
            ['/sdcard/Download/empty-export'])
        errors = module.run_cleanup(steps)
        self.assertEqual([item['step'] for item in errors],
                         ['file:/sdcard/Download/first.json'])
        self.assertIn(('shell', 'rm', '-f', '/sdcard/Download/second.json'), calls)
        self.assertIn(('shell', 'rmdir', '/sdcard/Download/empty-export'), calls)
        self.assertNotIn(('shell', 'rm', '-f', '/sdcard/Download/empty-export'), calls)
        scans = [args for args in calls if args[:3] == ('shell', 'content', 'call')]
        self.assertEqual(len(scans), 3)
        self.assertFalse(any('preexisting' in arg for args in calls for arg in args))

    def test_preexisting_reverse_mapping_is_not_rebound_or_removed(self):
        _module, calls, _report = self.run_until_primary_failure(existing_ports=(8876,))
        self.assertIn(('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875'), calls)
        self.assertNotIn(('reverse', '--no-rebind', 'tcp:8876', 'tcp:8876'), calls)
        self.assertIn(('reverse', '--remove', 'tcp:8875'), calls)
        self.assertNotIn(('reverse', '--remove', 'tcp:8876'), calls)


class PartialBackupManifestTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load('regressions/partial-backup-regression.py', 'partial_backup_manifest_test')

    def test_missing_created_directory_is_already_clean(self):
        with patch.object(self.module.subprocess, 'run',
                          return_value=subprocess.CompletedProcess([], 1)), \
                patch.object(self.module.ux, 'adb') as adb:
            self.module.remove_created_directory('/sdcard/Download/already-removed')
        adb.assert_not_called()

    def test_complete_schema_three_control_has_no_missing_manifest(self):
        self.assertEqual(self.module.assert_backup_manifest({'schemaVersion': 3}, 3), [])
        with self.assertRaises(AssertionError):
            self.module.assert_backup_manifest({'schemaVersion': 4, 'missingGroups': ['webSearch']}, 3)
        with self.assertRaises(AssertionError):
            self.module.assert_backup_manifest({'schemaVersion': 3, 'missingGroups': []}, 3)

    def test_schema_four_distinguishes_unselected_and_selected_failed_groups(self):
        payload = {'schemaVersion': 4, 'missingGroups': ['passwords', 'webSearch']}
        self.assertEqual(self.module.assert_backup_manifest(
            payload, 4, ['passwords', 'webSearch']), ['passwords', 'webSearch'])
        with self.assertRaises(AssertionError):
            self.module.assert_backup_manifest(payload, 4, ['webSearch'])
        with self.assertRaises(AssertionError):
            self.module.assert_backup_manifest(payload, 3)
        with self.assertRaises(AssertionError):
            self.module.assert_backup_manifest({'schemaVersion': 4, 'missingGroups': []}, 4)


if __name__ == '__main__':
    unittest.main()
