"""Host checks for device-test scoping, failure reporting and environment restoration."""
import base64
from contextlib import ExitStack, closing, redirect_stderr, redirect_stdout
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import struct
import subprocess
import sqlite3
import sys
import tempfile
import time
import unittest
from unittest.mock import Mock, patch
import xml.etree.ElementTree as ET

VALIDATION = Path(__file__).resolve().parents[1]


def load(relative):
    spec = importlib.util.spec_from_file_location(Path(relative).stem.replace('-', '_'), VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    # The runner imports its existing tools package relative to validation/.
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


class MigrationHistoryTests(unittest.TestCase):
    def test_restored_active_visit_updates_an_existing_row(self):
        migration = load('regressions/package-migration-regression.py')
        before = [(7, 'Saved title', 'https://active.test/', 3000, 4),
                  (9, 'Other title', 'https://other.test/', 1000, 2)]
        with closing(sqlite3.connect(':memory:')) as db:
            db.execute('CREATE TABLE history(id INTEGER, title TEXT, url TEXT, visit_time INTEGER, visit_count INTEGER)')
            db.executemany('INSERT INTO history VALUES(?,?,?,?,?)', before)
            # HistoryManager updates the same row, including a saved timestamp in the future.
            db.execute('UPDATE history SET title=?, visit_time=?, visit_count=visit_count+1 WHERE url=?',
                       ('Loaded title', 2000, 'https://active.test/'))
            after = db.execute('SELECT * FROM history ORDER BY id').fetchall()
        self.assertFalse(set(before).issubset(after))  # The previous assertion rejected a normal visit.
        migration.check_history_rows(before, after, 'https://active.test/', (1900, 2100))
        migration.check_history_rows(before, before, 'https://active.test/', (1900, 2100))
        for changed in (
            after[1:],  # Lost active history.
            [(8, *after[0][1:]), after[1]],  # Replaced identity.
            [after[0], (9, 'Changed other title', *after[1][2:])],
            [(7, 'Changed without a visit', *before[0][2:]), before[1]],
            [(7, 'Loaded title', 'https://active.test/', 1800, 5), before[1]],
            [(7, 'Loaded title', 'https://active.test/', 2000, 3), before[1]],
        ):
            with self.subTest(rows=changed), self.assertRaises(AssertionError):
                migration.check_history_rows(before, changed, 'https://active.test/', (1900, 2100))
        with self.assertRaises(AssertionError):
            migration.check_history_rows(before, after)


class MigrationPreferenceTests(unittest.TestCase):
    """Old-app preferences must all survive the migration, except the two retired switches."""

    def setUp(self):
        self.module = load('regressions/package-migration-regression.py')
        self.before = {'theme': 'DARK', 'video_speed': '1.5', 'video_controls': 'true',
                       'video_landscape': 'true', 'video_remember_speed': 'true'}

    def compare(self, after, before=None):
        with patch.object(self.module, 'preferences', return_value=after) as read:
            self.module.check_migrated_preferences(self.before if before is None else before)
        # One read of the target file serves the whole comparison.
        read.assert_called_once_with('com.purebrowser', 'browser_preferences')

    def restored(self, before=None):
        source = self.before if before is None else before
        return {key: value for key, value in source.items() if key not in self.module.RETIRED_PREFERENCES}

    def test_retired_switches_may_be_absent(self):
        self.assertEqual(self.module.RETIRED_PREFERENCES, {'video_landscape', 'video_remember_speed'})
        self.compare(self.restored())
        # Keeping them is equally fine, as long as the saved value is untouched.
        self.compare(dict(self.before))

    def test_a_lost_preference_names_itself(self):
        for key in ('video_speed', 'theme'):
            with self.subTest(key=key), self.assertRaisesRegex(AssertionError, 'Migrated preference missing: ' + key):
                self.compare({name: value for name, value in self.restored().items() if name != key})

    def test_a_rewritten_preference_names_itself(self):
        for key, value in (('video_speed', '2.0'), ('theme', 'LIGHT'), ('video_controls', 'false')):
            with self.subTest(key=key), self.assertRaisesRegex(AssertionError, 'Migrated preference changed: ' + key):
                self.compare(dict(self.restored(), **{key: value}))
        # A retired key that is still written must not be rewritten either.
        with self.assertRaisesRegex(AssertionError, 'Migrated preference changed: video_landscape'):
            self.compare(dict(self.before, video_landscape='false'))

    def test_an_explicitly_off_switch_migrates_the_saved_speed_as_normal(self):
        # The old app kept the chosen speed after the user switched remembering off and never
        # applied it, so the migrated value is the normal one.
        before = dict(self.before, video_remember_speed='false')
        migrated = dict(self.restored(before), video_speed='1.0')
        self.compare(migrated, before)
        self.compare(dict(before, video_speed='1.0'), before)
        # A speed that still arrives as the switched-off value, or a lost speed, is a failure.
        with self.assertRaisesRegex(AssertionError, 'Migrated preference changed: video_speed'):
            self.compare(self.restored(before), before)
        with self.assertRaisesRegex(AssertionError, 'Migrated preference missing: video_speed'):
            self.compare({key: value for key, value in migrated.items() if key != 'video_speed'}, before)
        # The switch itself and every other preference are untouched by that mapping.
        with self.assertRaisesRegex(AssertionError, 'Migrated preference changed: theme'):
            self.compare(dict(migrated, theme='LIGHT'), before)
        with self.assertRaisesRegex(AssertionError, 'Migrated preference changed: video_remember_speed'):
            self.compare(dict(before, video_speed='1.0', video_remember_speed='true'), before)

    def test_only_an_explicit_false_switch_maps_the_speed(self):
        # An absent switch, a switch the old app wrote as something else, or a switch that is on
        # all leave the saved speed exactly where it was.
        for before in (self.restored(self.before), dict(self.before, video_remember_speed='False'),
                       dict(self.before, video_remember_speed='0')):
            with self.subTest(before=before):
                self.compare(dict(before), before)
                with self.assertRaisesRegex(AssertionError, 'Migrated preference changed: video_speed'):
                    self.compare(dict(before, video_speed='1.0'), before)


class SelectionTests(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.output = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.device = Mock(side_effect=self.device_reply)

    def device_reply(self, *command):
        replies = {
            ('shell', 'getprop', 'ro.build.version.sdk'): '37',
            ('shell', 'getprop', 'ro.build.version.release'): '17',
            ('shell', 'dumpsys', 'webviewupdate'):
                'Current WebView package (name, version): (com.google.android.webview, 145.0.7632.218)',
            ('shell', 'wm', 'size'): 'Physical size: 1080x1920\nOverride size: 900x1600',
            ('shell', 'wm', 'density'): 'Physical density: 480\nOverride density: 320',
            ('shell', 'cmd', 'uimode', 'night'): 'Night mode: auto',
            ('shell', 'settings', 'get', 'system', 'font_scale'): '1.3',
            ('shell', 'settings', 'get', 'system', 'user_rotation'): '3',
            ('shell', 'settings', 'get', 'system', 'accelerometer_rotation'): 'null',
            ('emu', 'sensor', 'get', 'acceleration'): 'acceleration = 1.0:9.5:0.2\nOK',
        }
        if command in replies:
            return replies[command]
        if command[:4] == ('shell', 'cmd', 'locale', 'get-app-locales'):
            return 'Locales for package are [zh-TW]'
        if command[:3] == ('shell', 'pm', 'path'):
            return 'package:/data/app/base.apk'
        if command[:2] == ('shell', 'sha256sum'):
            return 'abc /data/app/base.apk'
        return ''

    def prepare(self, relative, methods):
        module = load(relative)
        self.stack.enter_context(patch.object(module, 'ROOT', self.output))
        self.stack.enter_context(patch.object(module.ux, 'adb', self.device))
        mocks = {name: self.stack.enter_context(patch.object(module, name)) for name in methods}
        return module, mocks

    def assert_rotation_restored(self):
        self.device.assert_any_call('shell', 'settings', 'put', 'system', 'user_rotation', '3')
        self.device.assert_any_call('shell', 'settings', 'delete', 'system', 'accelerometer_rotation')

    def stub_settings_cleanup_io(self, module):
        # settings_cleanup_steps saves final evidence before restoring settings; stub only
        # the screenshot bytes and hierarchy read, keeping run_cleanup and restoration real.
        self.stack.enter_context(patch.object(module.subprocess, 'check_output', return_value=b'\0' * 24))
        self.stack.enter_context(patch.object(module.ux, 'nodes',
                                              return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')))

    def test_settings_sections_do_not_start_unrelated_checks(self):
        names = ('navigation_checks', 'pull_refresh_checks', 'prepare_download_limits', 'rate_limit_check',
                 'finish_download_preferences', 'reset_download_limits', 'layout_checks')
        module, checks = self.prepare('regressions/settings-regression.py', names)
        self.stub_settings_cleanup_io(module)
        expected = {
            'navigation': {'navigation_checks', 'pull_refresh_checks'},
            'downloads': {'prepare_download_limits', 'finish_download_preferences'},
            'rate-limit': {'prepare_download_limits', 'rate_limit_check', 'reset_download_limits'},
            'layout': {'layout_checks'},
            'all': set(names) - {'reset_download_limits'},
        }
        for section, called in expected.items():
            with self.subTest(section=section):
                for mock in checks.values():
                    mock.reset_mock()
                module.main(['--serial', 'emulator-test', '--package', 'com.purebrowser.debug', '--section', section])
                self.assertEqual({name for name, mock in checks.items() if mock.called}, called)
                self.assertEqual(module.ux.PACKAGE, 'com.purebrowser.debug')
                self.assert_rotation_restored()
                suffix = '' if section == 'all' else '-' + section
                report = json.loads((self.output / 'results' / ('api37-settings' + suffix + '.json')).read_text(encoding='utf-8'))
                self.assertTrue(report['passed'])
                self.assertEqual(report['section'], section)

    def test_settings_failure_restores_limits_and_reports_failure(self):
        module, checks = self.prepare('regressions/settings-regression.py',
                                      ('prepare_download_limits', 'rate_limit_check', 'reset_download_limits'))
        self.stub_settings_cleanup_io(module)
        checks['rate_limit_check'].side_effect = AssertionError('wrong downloaded bytes')
        with self.assertRaisesRegex(AssertionError, 'wrong downloaded bytes'):
            module.main(['--serial', 'emulator-test', '--section', 'rate-limit'])
        checks['prepare_download_limits'].assert_called_once()
        checks['reset_download_limits'].assert_called_once()
        self.assert_rotation_restored()
        self.device.assert_any_call('shell', 'settings', 'put', 'system', 'font_scale', '1.3')
        report = json.loads((self.output / 'results/api37-settings-rate-limit.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('wrong downloaded bytes', report['error'])

    def test_settings_cleanup_cannot_replace_a_failed_transfer(self):
        module, checks = self.prepare('regressions/settings-regression.py',
                                      ('prepare_download_limits', 'rate_limit_check', 'reset_download_limits'))
        self.stub_settings_cleanup_io(module)
        checks['rate_limit_check'].side_effect = AssertionError('wrong downloaded bytes')
        checks['reset_download_limits'].side_effect = RuntimeError('speed reset failed')
        with self.assertRaisesRegex(AssertionError, 'wrong downloaded bytes'):
            module.main(['--serial', 'emulator-test', '--section', 'rate-limit'])
        self.assert_rotation_restored()
        report = json.loads((self.output / 'results/api37-settings-rate-limit.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('wrong downloaded bytes', report['error'])
        self.assertIn('speed reset failed', str(report['cleanupErrors']))

    def test_compact_scope_and_matrix_are_recorded(self):
        module, checks = self.prepare('regressions/compact-ui-regression.py', ('check_downloads', 'check_player'))
        variants = [
            ([], True, [[320, 1], [320, 2], [360, 1], [360, 2], [400, 1], [400, 2], [720, 1]]),
            (['--section', 'player', '--matrix', 'representative'], False, [[360, 1], [320, 2], [720, 1]]),
            (['--section', 'player', '--case', '400:2', '--case', '400:2'], False, [[400, 2]]),
            (['--section', 'downloads'], True, []),
        ]
        for options, downloads, cases in variants:
            with self.subTest(options=options):
                for mock in checks.values():
                    mock.reset_mock()
                module.main(['--serial', 'emulator-test', '--output', str(self.output),
                             '--package', 'com.purebrowser.debug', *options])
                self.assertEqual(checks['check_downloads'].called, downloads)
                self.assertEqual(checks['check_player'].called, bool(cases))
                report = json.loads((self.output / 'result.json').read_text(encoding='utf-8'))
                self.assertEqual(report['playerCases'], cases)
                self.assertEqual(report['package'], 'com.purebrowser.debug')
                self.assertTrue(report['passed'])

    def test_compact_failure_restores_original_display_and_locale(self):
        module, checks = self.prepare('regressions/compact-ui-regression.py', ('check_downloads', 'check_player'))
        checks['check_player'].side_effect = AssertionError('clipped player')
        with self.assertRaisesRegex(AssertionError, 'clipped player'):
            module.main(['--serial', 'emulator-test', '--output', str(self.output), '--section', 'player'])
        checks['check_downloads'].assert_not_called()
        self.assert_rotation_restored()
        self.device.assert_any_call('shell', 'wm', 'size', '900x1600')
        self.device.assert_any_call('shell', 'cmd', 'locale', 'set-app-locales', 'com.purebrowser', '--locales', 'zh-TW')
        report = json.loads((self.output / 'result.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('clipped player', report['error'])

    def test_download_fixture_is_cleaned_when_preparation_fails(self):
        module, checks = self.prepare('regressions/compact-ui-regression.py',
                                      ('prepare_download', 'remove_download', 'configure'))
        checks['prepare_download'].side_effect = AssertionError('download failed')
        with self.assertRaisesRegex(AssertionError, 'download failed'):
            module.check_downloads(None, 2, Mock(), Mock())
        key = checks['prepare_download'].call_args.args[0]
        checks['remove_download'].assert_called_once_with('pure-open-' + key + '-image.png')

    def test_fixture_waits_for_its_own_completed_record(self):
        module, _ = self.prepare('regressions/compact-ui-regression.py', ())
        pending = ET.fromstring('''<hierarchy><node clickable="true">
          <node text="unrelated.png" bounds="[0,0][100,48]"/><node text="Completed · 1 KB"/>
          </node><node clickable="true">
          <node text="pure-open-test-image.png" bounds="[0,48][100,96]"/>
          <node text="Saving"/></node></hierarchy>''')
        completed = ET.fromstring(ET.tostring(pending).decode().replace('Saving', 'Completed · 1 KB'))
        with patch.object(module.ux, 'nodes', side_effect=[(pending, ''), (pending, ''), (completed, '')]) as nodes, \
                patch.object(module.ux, 'launch'), patch.object(module.ux, 'tap'), \
                patch.object(module.ux, 'expect'), patch.object(module.ux, 'menu_item'), \
                patch.object(module.time, 'sleep'):
            module.prepare_download('test')
        self.assertEqual(nodes.call_count, 3)

    def test_invalid_matrix_is_rejected_before_touching_device(self):
        module, _ = self.prepare('regressions/compact-ui-regression.py', ())
        for options in (['--case', '123:2'], ['--case', '320:2', '--matrix', 'full'],
                        ['--section', 'downloads', '--case', '320:2']):
            with self.subTest(options=options), self.assertRaises(SystemExit) as error:
                module.main(['--serial', 'emulator-test', '--output', str(self.output), *options])
            self.assertEqual(error.exception.code, 2)
        self.device.assert_not_called()

    def test_devtools_search_does_not_run_full_or_dom_scenarios(self):
        module, checks = self.prepare('regressions/developer-tools-regression.py',
                                      ('compact_layout_checks', 'full_checks', 'dom_move_check', 'lock_lifecycle_checks'))
        module.main(['--serial', 'emulator-test', '--search-only'])
        checks['compact_layout_checks'].assert_called_once_with(search_only=True)
        for name in ('full_checks', 'dom_move_check', 'lock_lifecycle_checks'):
            checks[name].assert_not_called()
        report = json.loads((self.output / 'results/api37-devtools-search.json').read_text(encoding='utf-8'))
        self.assertEqual(report['scope'], 'search')
        self.assertTrue(report['passed'])
        self.assert_rotation_restored()

    def test_devtools_storage_search_requires_focus_keyboard_and_stable_bounds(self):
        module, checks = self.prepare('regressions/developer-tools-regression.py', ('back', 'record'))
        module.stem = self.output / 'devtools'
        original = '[42,441][634,567]'

        def editor(bounds, focused):
            field = ET.Element('node', {'class': 'android.widget.EditText', 'bounds': bounds, 'focused': focused})
            ET.SubElement(field, 'node', {'content-desc': 'Search names or values'})
            return field, ''

        self.device.side_effect = None
        with patch.object(module.time, 'sleep'), patch.object(module.ux, 'nodes', return_value=editor(original, 'false')), \
                patch.object(module.ux, 'snapshot') as snapshot:
            for bounds, focus, ime, error in (
                    ('[42,259][634,385]', 'true', 'true', 'moved or resized'),
                    (original, 'false', 'true', 'did not receive focus'),
                    (original, 'true', 'false', 'keyboard missing')):
                with self.subTest(error=error), self.assertRaisesRegex(AssertionError, error):
                    self.device.return_value = 'mInputShown=' + ime
                    snapshot.return_value = editor(bounds, focus)
                    module.storage_search_focus_check()
            checks['record'].assert_not_called()
            self.device.return_value = 'mInputShown=true'
            snapshot.return_value = editor(original, 'true')
            module.storage_search_focus_check()
            checks['back'].assert_called_once()
            checks['record'].assert_called_once()

    def test_devtools_failed_layout_restores_nondefault_environment(self):
        module, checks = self.prepare('regressions/developer-tools-regression.py',
                                      ('orient', 'open_devtools', 'snapshot'))
        self.stack.enter_context(patch.object(module.ux, 'launch'))
        checks['open_devtools'].side_effect = AssertionError('panel missing')
        with self.assertRaisesRegex(AssertionError, 'panel missing'):
            module.main(['--serial', 'emulator-test', '--search-only'])
        for key, value in (('size', '900x1600'), ('density', '320')):
            self.device.assert_any_call('shell', 'wm', key, value)
        self.device.assert_any_call('shell', 'cmd', 'uimode', 'night', 'auto')
        self.assert_rotation_restored()
        report = json.loads((self.output / 'results/api37-devtools-search.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertEqual(report['error'], 'panel missing')

    def test_player_inspects_the_selected_package_when_both_are_installed(self):
        module = load('regressions/video-regression.py')
        dump = '''Window #0 Window{debug-token u0 com.purebrowser.debug/com.purebrowser.MainActivity}
          package=com.purebrowser.debug appop=NONE
        Window #1 Window{release-token u0 com.purebrowser/com.purebrowser.MainActivity}
          package=com.purebrowser appop=NONE
        Window #2 Window{system-token u0 system}
        '''
        test = module.Regression.__new__(module.Regression)
        with patch.object(module.ux, 'adb', return_value=dump):
            for package, token in (('com.purebrowser.debug', 'debug-token'), ('com.purebrowser', 'release-token')):
                with self.subTest(package=package), patch.object(module.ux, 'PACKAGE', package):
                    self.assertEqual(test.player_windows(), [token])
                    self.assertTrue(test.app_window().startswith('package=' + package + ' '))

    def prepare_runner(self):
        module = load('run-regressions.py')
        self.stack.enter_context(patch.object(module, 'OUT', self.output))
        apk = self.output / 'test.apk'
        apk.write_bytes(b'test APK')
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()

        def device(command, **kwargs):
            tail = command[3:]
            if tail[:2] == ['shell', 'sha256sum']:
                return digest + ' /data/app/base.apk'
            if tail == ['emu', 'avd', 'name']:
                return 'Test_AVD\nOK'
            return self.device_reply(*tail)

        self.stack.enter_context(patch.object(module.subprocess, 'check_output', side_effect=device))
        run = self.stack.enter_context(patch.object(module, 'run_stage', return_value=0))
        return module, apk, run

    def test_runner_fast_full_and_compact_scopes(self):
        module, apk, run = self.prepare_runner()
        for scope in ('fast', 'full', 'compact-ui'):
            with self.subTest(scope=scope):
                run.reset_mock()
                options = ['--stages', scope] if scope == 'compact-ui' else ['--profile', scope]
                with patch.object(sys, 'argv', ['runner', '--serial', 'emulator-test', '--apk', str(apk),
                                               '--label', scope, *options]):
                    module.main()
                report = json.loads((self.output / ('api37-' + scope + '-suite.json')).read_text(encoding='utf-8'))
                selected = report['selectedStages']
                commands = [call.args[0] for call in run.call_args_list]
                settings = [cmd for cmd in commands if Path(cmd[1]).name == 'settings-regression.py']
                if scope == 'fast':
                    self.assertEqual(set(selected), {'omnibar', 'resident', 'settings-navigation'})
                    self.assertEqual(settings[0][2:4], ['--section', 'navigation'])
                elif scope == 'full':
                    self.assertIn('ftp-hls', selected)
                    self.assertIn('compact-ui', selected)
                    self.assertIn('settings', selected)
                    self.assertIn('developer-tools', selected)
                    self.assertIn('developer-tools-network', selected)
                    self.assertNotIn('settings-navigation', selected)
                    self.assertEqual(len(settings), 1)
                    self.assertNotIn('--section', settings[0])
                    devtools = [cmd for cmd in commands if Path(cmd[1]).name == 'developer-tools-regression.py']
                    network_only = [cmd for cmd in devtools if '--network-only' in cmd]
                    self.assertEqual(len(devtools), 2)
                    self.assertEqual(len(network_only), 1)
                    self.assertEqual(network_only[0][2:], ['--network-only', '--serial', 'emulator-test'])
                else:
                    self.assertEqual(selected, ['compact-ui'])
                    self.assertEqual(len(commands), 1)

    def test_runner_devtools_stage_selection_separates_layout_and_network_only(self):
        module, apk, run = self.prepare_runner()
        for label, stage in (('devtools-layout', 'developer-tools'),
                             ('devtools-network', 'developer-tools-network')):
            with self.subTest(stage=stage):
                run.reset_mock()
                with patch.object(sys, 'argv', ['runner', '--serial', 'emulator-test', '--apk', str(apk),
                                               '--label', label, '--stages', stage]):
                    module.main()
                report = json.loads((self.output / f'api37-{label}-suite.json').read_text(encoding='utf-8'))
                self.assertEqual(report['selectedStages'], [stage])
                self.assertEqual(run.call_count, 1)
                command = run.call_args_list[0].args[0]
                self.assertEqual(Path(command[1]).name, 'developer-tools-regression.py')
                self.assertEqual('--network-only' in command, stage == 'developer-tools-network')

    def test_runner_resume_requires_same_effective_cycles(self):
        module, apk, run = self.prepare_runner()
        cases = [
            (['menu-navigation'], ['--cycles', '1'], ['--cycles', '100'], {'menu-navigation': 1}, False),
            (['settings-back'], ['--cycles', '1'], ['--cycles', '100'], {'settings-back': 1}, False),
            (['menu-navigation'], [], ['--cycles', '4'], {'menu-navigation': 4}, True),
            (['settings-back'], [], ['--cycles', '2'], {'settings-back': 2}, True),
            (['menu-navigation', 'settings-back'], [], ['--cycles', '4'],
             {'menu-navigation': 4, 'settings-back': 2}, False),
            (['omnibar'], ['--cycles', '1'], ['--cycles', '100'], {}, True),
        ]
        for index, (stages, first, resumed, cycles, reusable) in enumerate(cases):
            with self.subTest(stages=stages, first=first, resumed=resumed):
                label = 'resume-' + str(index)
                argv = ['runner', '--serial', 'emulator-test', '--apk', str(apk),
                        '--label', label, '--stages', *stages]
                with patch.object(sys, 'argv', argv + first):
                    module.main()
                summary = self.output / ('api37-' + label + '-suite.json')
                before = summary.read_text(encoding='utf-8')
                self.assertEqual(json.loads(before)['executionConfig'], {'cycles': cycles})
                run.reset_mock()
                with patch.object(sys, 'argv', argv + ['--resume', *resumed]):
                    if reusable:
                        module.main()
                        self.assertEqual(json.loads(summary.read_text(encoding='utf-8'))['status'], 'completed')
                    else:
                        with self.assertRaisesRegex(AssertionError, 'different execution configuration'):
                            module.main()
                        self.assertEqual(summary.read_text(encoding='utf-8'), before)
                run.assert_not_called()


class DevToolsNetworkTests(unittest.TestCase):
    """Exercise real network_checks() and main() against a simulated UI boundary."""

    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.output = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load('regressions/developer-tools-regression.py')
        self.stack.enter_context(patch.object(self.module, 'ROOT', self.output))
        self.stack.enter_context(patch.object(self.module.time, 'sleep'))
        self.labels = self.module.ux.resource_strings('values')
        self.master_label = self.labels['ui_ad_filtering']
        self.original_filtering = False
        self.subscriptions = []
        self.removed = []
        self.switch_history = []
        self.actions = []
        self.pending_name = None
        self.delete_target = None
        self.marker_count = 1
        self.fail_scenario = False
        self.fail_delete = False
        self.fail_add = False
        self.browser_open = False

        ux = self.module.ux
        self.stack.enter_context(patch.object(ux, 'adb', side_effect=self.fake_adb))
        self.stack.enter_context(patch.object(ux, 'nodes', return_value=(self.tree(), '')))
        self.stack.enter_context(patch.object(ux, 'tap', side_effect=self.fake_tap))
        self.stack.enter_context(patch.object(ux, 'tap_node'))
        self.stack.enter_context(patch.object(ux, 'set_text'))
        self.stack.enter_context(patch.object(ux, 'swipe'))
        self.stack.enter_context(patch.object(ux, 'expect'))
        self.stack.enter_context(patch.object(ux, 'match', side_effect=lambda root, label: next(root.iter('node'))))
        self.stack.enter_context(patch.object(ux, 'menu_item'))
        self.stack.enter_context(patch.object(ux, 'launch', side_effect=self.fake_launch))
        self.stack.enter_context(patch.object(ux, 'snapshot',
                                              return_value=(None, b'\0' * 16 + struct.pack('>II', 1080, 1920))))
        self.stack.enter_context(patch.object(self.module.subprocess, 'check_output',
                                             return_value=b'\0' * 16 + struct.pack('>II', 1080, 1920)))
        self.stack.enter_context(patch.object(self.module, 'urlopen', side_effect=self.fake_urlopen))

        outer = self

        class FakeRegression:
            base = 'http://127.0.0.1:8875/'

            def filter_settings(self):
                outer.assertTrue(outer.browser_open, 'filter settings require an active browser window')
                outer.browser_open = False
                outer.assert_filter_page_calls = getattr(outer, 'assert_filter_page_calls', 0) + 1

            def filter_idle(self, *args, **kwargs):
                return None

            def back(self):
                return None

            def card(self, label):
                if label == outer.master_label:
                    return ET.Element('node')
                if label in outer.subscriptions:
                    return ET.Element('node')
                raise AssertionError('Card missing: ' + label)

            def named_switch(self, card, label):
                checked = 'true' if outer.original_filtering else 'false'
                return ET.Element('node', checked=checked), ET.Element('node')

            def set_switch(self, label, checked, wait_for_filter=False):
                assert label == outer.master_label
                outer.switch_history.append((checked, wait_for_filter))
                outer.actions.append(('switch', checked))
                outer.original_filtering = checked

            def input(self, index, text):
                if index == 0:
                    outer.pending_name = text

            def card_action(self, label, action):
                if outer.fail_delete:
                    raise AssertionError('delete action failed')
                outer.delete_target = label

            def confirm_delete(self):
                if outer.delete_target in outer.subscriptions:
                    outer.subscriptions.remove(outer.delete_target)
                    outer.removed.append(outer.delete_target)
                    outer.actions.append(('remove', outer.delete_target))
                outer.delete_target = None

        real_sfl = self.module.importlib.util.spec_from_file_location

        def wrapped_sfl(name, *args, **kwargs):
            spec = real_sfl(name, *args, **kwargs)
            if name == 'features':
                original_exec = spec.loader.exec_module

                def exec_module(mod):
                    original_exec(mod)
                    mod.Regression = lambda *a, **k: FakeRegression()

                spec.loader = Mock(exec_module=exec_module)
            return spec

        self.stack.enter_context(patch.object(self.module.importlib.util, 'spec_from_file_location',
                                             side_effect=wrapped_sfl))

    def tree(self):
        search_cd = next(iter(self.module.ux.resource_labels('dev_network_search')))
        console_cd = next(iter(self.module.ux.resource_labels('ui_enter_a_javascript_command')))
        bounds = 'bounds="[0,0][200,100]"'
        return ET.fromstring(f'''<hierarchy>
          <node class="android.widget.EditText" content-desc="{console_cd}" text="" focused="false" {bounds}/>
          <node class="android.widget.EditText" content-desc="{search_cd}" text="" {bounds}/>
          <node clickable="true" {bounds}><node text="__state POST Page script" {bounds}/></node>
          <node clickable="true" {bounds}><node text="__state GET Page script" {bounds}/></node>
          <node text="DETAILS_READY" {bounds}/>
          <node text="X-Detail-4" {bounds}/>
          <node text="VISIBLE_REQUEST_BODY_" {bounds}/>
          <node text="Response body" {bounds}/>
          <node text="||127.0.0.1:8875/filter-marker.js" {bounds}/>
          <node text="filter-marker.js" {bounds}/>
        </hierarchy>''')

    def fake_adb(self, *args):
        if args[:3] == ('shell', 'am', 'force-stop'):
            self.browser_open = False
        if args[:2] == ('shell', 'dumpsys') and 'displays' in args:
            return 'mUserRotationMode=USER_ROTATION_LOCKED'
        if 'sha256sum' in args:
            return 'a' * 64 + '  /data/app/base.apk'
        if 'pm' in args:
            return 'package:/data/app/base.apk'
        if 'getprop' in args:
            return '37'
        if args[:3] == ('shell', 'settings', 'get'):
            return '3' if args[-1] == 'user_rotation' else 'null'
        if 'setText' in args:
            command = base64.b64decode(args[-1]).decode('utf-8')
            for node in self.module.ux.nodes()[0].iter('node'):
                if node.get('class') == 'android.widget.EditText' and command and node.get('text') != command:
                    if node.get('content-desc') != next(iter(self.module.ux.resource_labels('dev_network_search'))):
                        node.set('text', command)
                        node.set('focused', 'true')
            return ''
        return ''

    def fake_tap(self, label, **kwargs):
        if label == self.labels['ui_add']:
            if self.fail_add:
                raise AssertionError('add subscription failed')
            if self.pending_name and self.pending_name not in self.subscriptions:
                self.subscriptions.append(self.pending_name)

    def fake_launch(self, url=None, **kwargs):
        self.browser_open = True
        if self.fail_scenario and url and 'case=network-block' in url:
            raise AssertionError('network scenario failed')
        if url and 'case=network-block' in url and getattr(self, 'leak_marker', False):
            self.marker_count += 1

    def fake_urlopen(self, url, **kwargs):
        payload = json.dumps([{'kind': 'marker'} for _ in range(self.marker_count)]).encode('utf-8')
        response = Mock()
        response.read.return_value = payload
        return response

    def run_network(self):
        self.module.main(['--serial', 'emulator-test', '--network-only'])
        path = self.output / 'results' / 'api37-devtools-network.json'
        return json.loads(path.read_text(encoding='utf-8'))

    def run_case(self, original_filtering):
        self.original_filtering_before = original_filtering
        self.original_filtering = original_filtering
        return self.run_network()

    def test_network_only_restores_both_initial_master_switch_states(self):
        for original in (False, True):
            with self.subTest(original=original):
                self.original_filtering = original
                self.subscriptions.clear()
                self.removed.clear()
                self.switch_history.clear()
                self.actions.clear()
                report = self.run_case(original)
                self.assertTrue(report['passed'], report['error'])
                self.assertEqual(report['scope'], 'network')
                self.assertEqual(self.original_filtering, original)
                self.assertEqual(self.subscriptions, [])
                self.assertEqual(len(self.removed), 1)
                self.assertEqual(self.switch_history[0], (True, False))
                self.assertEqual(self.switch_history[-1], (original, True))
                self.assertEqual(self.actions[-2][0], 'remove')
                self.assertEqual(self.actions[-1], ('switch', original))
                self.assertEqual(report['cleanupErrors'], [])
                self.module.ux.expect.assert_any_call('http://127.0.0.1:8875/filter-marker.js')
                self.device_rotation_restored()

    def device_rotation_restored(self):
        calls = [call for call in self.module.ux.adb.call_args_list]
        self.assertTrue(any(call.args[:5] == ('shell', 'settings', 'put', 'system', 'user_rotation') and call.args[5] == '3'
                            for call in calls))
        self.assertTrue(any(call.args == ('shell', 'settings', 'delete', 'system', 'accelerometer_rotation')
                            for call in calls))

    def test_network_only_restores_master_switch_when_scenario_fails(self):
        self.original_filtering = False
        self.fail_scenario = True
        with self.assertRaisesRegex(AssertionError, 'network scenario failed'):
            self.run_case(False)
        self.assertEqual(self.original_filtering, False)
        self.assertEqual(self.subscriptions, [])
        report = json.loads((self.output / 'results/api37-devtools-network.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertEqual(report['cleanupErrors'], [])

    def test_failed_rotation_restore_still_releases_mapping_and_reports_failure(self):
        def failing_adb(*args):
            if args[:5] == ('shell', 'settings', 'delete', 'system', 'accelerometer_rotation'):
                raise RuntimeError('rotation write failed')
            return self.fake_adb(*args)

        self.module.ux.adb.side_effect = failing_adb
        with self.assertRaisesRegex(AssertionError, 'rotation write failed'):
            self.run_case(False)
        self.device_rotation_restored()
        self.module.ux.adb.assert_any_call('reverse', '--remove', 'tcp:8875')
        report = json.loads((self.output / 'results/api37-devtools-network.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('rotation write failed', str(report['cleanupErrors']))

    def test_network_only_restores_master_switch_when_subscription_add_fails(self):
        self.fail_add = True
        with self.assertRaisesRegex(AssertionError, 'add subscription failed'):
            self.run_case(False)
        self.assertEqual(self.original_filtering, False)
        self.assertEqual(self.subscriptions, [])
        report = json.loads((self.output / 'results/api37-devtools-network.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])

    def test_cleanup_failure_does_not_skip_master_switch_restore_and_fails_report(self):
        self.fail_delete = True
        with self.assertRaisesRegex(AssertionError, 'Filter cleanup failed'):
            self.run_case(True)
        self.assertEqual(self.original_filtering, True)
        report = json.loads((self.output / 'results/api37-devtools-network.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertEqual([entry['step'] for entry in report['cleanupErrors']], ['remove-subscription'])

    def test_cleanup_failure_preserves_primary_scenario_error(self):
        self.fail_scenario = True
        self.fail_delete = True
        with self.assertRaisesRegex(AssertionError, 'network scenario failed'):
            self.run_case(False)
        self.assertEqual(self.original_filtering, False)
        report = json.loads((self.output / 'results/api37-devtools-network.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertIn('network scenario failed', report['error'])
        self.assertEqual(len(report['cleanupErrors']), 1)

    def test_blocked_reason_assertion_rejects_marker_reaching_network(self):
        self.leak_marker = True
        with self.assertRaisesRegex(AssertionError, 'reached the network server'):
            self.run_case(False)
        self.assertEqual(self.original_filtering, False)
        self.assertEqual(self.subscriptions, [])

    def test_devtools_default_entry_keeps_full_and_layout_flow_separate_from_network(self):
        module = self.module
        with patch.object(module, 'full_checks') as full, patch.object(module, 'network_checks') as net:
            module.main(['--serial', 'emulator-test'])
        full.assert_called_once_with()
        net.assert_not_called()
        report = json.loads((self.output / 'results/api37-devtools.json').read_text(encoding='utf-8'))
        self.assertEqual(report['scope'], 'all')
        self.assertTrue(report['passed'])


@unittest.skipIf(os.name == 'nt', 'POSIX process-group cleanup; Windows retains its existing timeout path')
class StageCleanupTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.module = load('run-regressions.py')
        self.stage = self.root / 'stage.py'
        self.stage_pidfile = self.root / 'stage.pid'
        self.pidfile = self.root / 'child.pid'
        self.cleaned = self.root / 'cleaned'
        self.stage.write_text('''import os, signal, subprocess, sys, time
from pathlib import Path
Path(sys.argv[1]).with_name('stage.pid').write_text(str(os.getpid()))
if sys.argv[3] == 'ignore':
    signal.signal(signal.SIGINT, signal.SIG_IGN)
child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'])
try:
    Path(sys.argv[1]).write_text(str(child.pid))
    if sys.argv[3] == 'killed':
        os.kill(os.getpid(), signal.SIGKILL)
    time.sleep(60)
finally:
    child.terminate()
    child.wait(timeout=5)
    Path(sys.argv[2]).write_text('cleaned')
''', encoding='utf-8')
        self.addCleanup(self.remove_child)

    def command(self, mode='cleanup'):
        return [sys.executable, str(self.stage), str(self.pidfile), str(self.cleaned), mode]

    def remove_child(self):
        if self.stage_pidfile.exists():
            try:
                os.killpg(int(self.stage_pidfile.read_text(encoding='utf-8')), signal.SIGKILL)
            except ProcessLookupError:
                pass
        if self.pidfile.exists():
            try:
                os.kill(int(self.pidfile.read_text(encoding='utf-8')), signal.SIGKILL)
            except ProcessLookupError:
                pass

    def assert_child_stopped(self):
        pid = self.pidfile.read_text(encoding='utf-8').strip()
        deadline = time.monotonic() + 3
        while True:
            state = subprocess.run(['ps', '-p', pid, '-o', 'stat='],
                                   capture_output=True, text=True, encoding='utf-8', check=False).stdout.strip()
            # A killed orphan may briefly remain a zombie until the host reaps it.
            if not state or state.startswith('Z'):
                return
            self.assertLess(time.monotonic(), deadline, 'Stage descendant is still running')
            time.sleep(.02)

    def test_timeout_runs_stage_finally_and_stops_fixture(self):
        with (self.root / 'stage.log').open('w') as output:
            code = self.module.run_stage(self.command(), env=os.environ, output=output, timeout=.5)
        self.assertEqual(code, -1)
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assert_child_stopped()

    def test_timeout_kills_the_group_when_stage_ignores_interrupt(self):
        with (self.root / 'stage.log').open('w') as output:
            code = self.module.run_stage(self.command('ignore'), env=os.environ, output=output,
                                         timeout=.5, cleanup_timeout=.1)
        self.assertEqual(code, -1)
        self.assertFalse(self.cleaned.exists())
        self.assert_child_stopped()

    def test_killed_stage_returns_its_signal_and_leaves_no_live_fixture(self):
        with (self.root / 'stage.log').open('w') as output:
            code = self.module.run_stage(self.command('killed'), env=os.environ, output=output, timeout=5)
        self.assertEqual(code, -signal.SIGKILL)
        self.assertFalse(self.cleaned.exists())
        self.assert_child_stopped()

    def test_user_interrupt_runs_finally_before_propagating(self):
        bootstrap = '''import importlib.util, os, sys
sys.path.insert(0, os.path.dirname(sys.argv[1]))
spec = importlib.util.spec_from_file_location('runner', sys.argv[1])
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)
runner.run_stage(sys.argv[2:], env=os.environ, output=sys.stdout, timeout=60)
'''
        with (self.root / 'runner.log').open('w') as output:
            runner = subprocess.Popen([sys.executable, '-c', bootstrap,
                str(VALIDATION / 'run-regressions.py'), *self.command()],
                stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
            try:
                deadline = time.monotonic() + 5
                while not self.pidfile.exists():
                    self.assertIsNone(runner.poll())
                    self.assertLess(time.monotonic(), deadline, 'Stage did not start')
                    time.sleep(.02)
                runner.send_signal(signal.SIGINT)
                self.assertNotEqual(runner.wait(timeout=5), 0)
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait()
        self.assertEqual(self.cleaned.read_text(encoding='utf-8'), 'cleaned')
        self.assert_child_stopped()


class TapWaitTests(unittest.TestCase):
    def test_condition_wait_on_fast_and_fallback_clicks(self):
        ux = load('tools/emulator-ux.py')
        node = ET.fromstring('<node bounds="[0,0][48,48]"/>')
        for fast in (True, False):
            with self.subTest(fast=fast), patch.object(ux, 'tap_now', return_value=fast) as tap, \
                    patch.object(ux, 'nodes', return_value=(node, '')), \
                    patch.object(ux, 'match', return_value=node), patch.object(ux, 'adb') as adb, \
                    patch.object(ux, 'expect') as expect, patch.object(ux.time, 'sleep') as sleep:
                ux.tap('Open', wait_for='Dialog', present=False)
                tap.assert_called_once_with('Open')
                self.assertEqual(adb.call_count, 0 if fast else 1)
                expect.assert_called_once_with('Dialog', present=False, timeout=4)
                sleep.assert_not_called()

    def test_failed_postcondition_is_not_retried_or_ignored(self):
        ux = load('tools/emulator-ux.py')
        with patch.object(ux, 'tap_now', return_value=True) as tap, \
                patch.object(ux, 'expect', side_effect=AssertionError('no dialog')):
            with self.assertRaisesRegex(AssertionError, 'no dialog'):
                ux.tap('Open', wait_for='Dialog')
            tap.assert_called_once()

    def test_existing_call_keeps_settling_delay(self):
        ux = load('tools/emulator-ux.py')
        with patch.object(ux, 'tap_now', return_value=True), \
                patch.object(ux, 'expect') as expect, patch.object(ux.time, 'sleep') as sleep:
            ux.tap('Open')
            expect.assert_not_called()
            sleep.assert_called_once_with(.5)


if __name__ == '__main__':
    unittest.main()
