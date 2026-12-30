"""Pure offline checks for T01/T03-settings/T04/T06/T07 regression scripts and fixtures.

No Gradle, emulator, or adb device is used: tests use real strings.xml values, synthetic
accessibility trees, fake UI/device adapters and Node with stubbed IndexedDB/CacheStorage.
"""
import hashlib
import importlib.util
import json
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import threading
import time
import types
import unittest
from unittest.mock import patch, MagicMock
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
LOCALE_FOLDERS = ('values', 'values-zh', 'values-b+zh+Hant')


def load_script(relative, name):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'validation' / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


sm = load_script('regressions/system-media-regression.py', 'offline_system_media')
st = load_script('regressions/settings-regression.py', 'offline_settings')
pc = load_script('regressions/profile-cleanup-regression.py', 'offline_profile_cleanup')
mn = load_script('regressions/media-network-regression.py', 'offline_media_network')
img = load_script('regressions/image-search-regression.py', 'offline_image_search')
pb = load_script('regressions/partial-backup-regression.py', 'offline_partial_backup')
ux = st.ux


def xml_root(inner):
    return ET.fromstring(f'<hierarchy>{inner}</hierarchy>')


def node_xml(attrs, children=''):
    pairs = ' '.join(f'{key}="{value}"' for key, value in attrs.items())
    return f'<node {pairs}>{children}</node>'


def option_xml(label, selected=False, bounds='[40,200][1040,320]', extra_child=True):
    row = node_xml({'class': 'android.widget.RadioButton', 'selected': str(selected).lower(),
                    'checked': 'false', 'clickable': 'true', 'visible-to-user': 'true', 'bounds': bounds},
                   node_xml({'text': label, 'bounds': bounds, 'visible-to-user': 'true'}) if extra_child else '')
    return row


class TabCountTests(unittest.TestCase):
    def test_normal_and_private_labels_in_each_locale(self):
        for folder in LOCALE_FOLDERS:
            strings = ux.resource_strings(folder)
            for suffix in ('', ' · ' + strings['incognito_badge']):
                label = strings['tabs_count'].replace('%1$d', '3') + suffix
                tree = xml_root(node_xml({'content-desc': label, 'bounds': '[10,5][110,105]'}))
                with patch.object(ux, 'nodes', return_value=(tree, '')):
                    self.assertEqual(ux.tab_count(), 3)
                    self.assertEqual(ux.tab_count(expected=3), 3)
                    with self.assertRaises(AssertionError):
                        ux.tab_count(expected=4, timeout=0)


class SystemMediaBackgroundToggleTests(unittest.TestCase):
    def fake_device(self, folder, initial=True, respond_to_tap=True):
        strings = ux.resource_strings(folder)
        bg_label = strings['background_playback']
        other_label = strings['ui_enhanced_video_controls']
        state = {'checked': initial, 'reads_since_tap': 0, 'opened': 0, 'taps': 0}

        def build_root():
            decoy = node_xml({'checkable': 'true', 'checked': 'false', 'bounds': '[0,10][1080,90]',
                              'visible-to-user': 'true'},
                             node_xml({'text': other_label, 'bounds': '[40,20][900,80]', 'visible-to-user': 'true'}))
            row = node_xml({'checkable': 'true', 'checked': str(state['checked']).lower(),
                            'bounds': '[0,100][1080,220]', 'visible-to-user': 'true'},
                           node_xml({'text': bg_label, 'bounds': '[40,110][900,210]', 'visible-to-user': 'true'}))
            return xml_root(decoy + row), '<hierarchy/>'

        def nodes(**kwargs):
            if state['reads_since_tap'] > 0:
                state['reads_since_tap'] += 1
                if state['reads_since_tap'] >= 3 and respond_to_tap:
                    state['checked'] = not state['checked']
                    state['reads_since_tap'] = 0
            return build_root()

        def tap_node(row):
            state['taps'] += 1
            state['reads_since_tap'] = 1

        fake = types.SimpleNamespace(
            nodes=nodes, tap_node=tap_node,
            open_settings=lambda category=None: state.__setitem__('opened', state['opened'] + 1))
        return fake, state, bg_label

    def test_resource_label_lookup_and_readback_in_all_locales(self):
        for folder in LOCALE_FOLDERS:
            with self.subTest(locale=folder):
                fake, state, bg_label = self.fake_device(folder, initial=True)
                row = sm.background_toggle_row(fake.nodes()[0])
                self.assertEqual(row.get('checked'), 'true')
                self.assertNotEqual(sm.background_toggle_row(fake.nodes()[0]).get('bounds'), '[0,10][1080,90]')
                self.assertTrue(sm.set_background(fake, False, timeout=1))
                self.assertFalse(state['checked'])
                # Restore non-default original True via the same verified entry.
                self.assertTrue(sm.set_background(fake, True, timeout=1))
                self.assertTrue(state['checked'])
                self.assertGreaterEqual(state['opened'], 2)

    def test_missing_row_raises_assertion_never_stopiteration(self):
        strings = ux.resource_strings('values')
        root = xml_root(node_xml({'checkable': 'true', 'checked': 'false', 'bounds': '[0,10][1080,90]',
                                  'visible-to-user': 'true'},
                                 node_xml({'text': strings['ui_enhanced_video_controls'],
                                           'bounds': '[40,20][900,80]', 'visible-to-user': 'true'})))
        fake = types.SimpleNamespace(nodes=lambda: (root, ''), open_settings=lambda c=None: None,
                                     tap_node=lambda n: None)
        with self.assertRaises(AssertionError) as caught:
            sm.background_toggle_row(root)
        self.assertNotIsInstance(caught.exception, StopIteration)
        with self.assertRaises(AssertionError) as caught2:
            sm.set_background(fake, True, timeout=0.2)
        self.assertNotIsInstance(caught2.exception, StopIteration)

    def test_initial_read_and_change_use_the_same_open_settings_sheet(self):
        fake, state, _ = self.fake_device('values', initial=True)
        self.assertTrue(sm.read_background(fake))
        sm.set_background(fake, False, already_open=True, timeout=1)
        self.assertEqual(state['opened'], 1)
        self.assertFalse(state['checked'])

    def test_ignored_tap_fails_verified_readback(self):
        fake, state, _ = self.fake_device('values', initial=True, respond_to_tap=False)
        with self.assertRaisesRegex(AssertionError, 'background_playback did not reach'):
            sm.set_background(fake, False, timeout=0.2)
        self.assertTrue(state['checked'])
        self.assertEqual(state['opened'], 1, 'Retry the switch in place without opening another settings sheet')


def seekbar_xml(value_text, bounds, content_desc=None):
    desc = value_text if content_desc is None else content_desc
    return node_xml({'class': 'android.widget.SeekBar', 'text': '', 'content-desc': desc,
                     'bounds': bounds, 'visible-to-user': 'true'})


class SettingsSliderOfflineTests(unittest.TestCase):
    def test_formatted_resource_labels_match_three_locales(self):
        for folder in LOCALE_FOLDERS:
            strings = ux.resource_strings(folder)
            for value in (1, 7, 16):
                text = strings['ui_connections_818c76'].replace('%1$d', str(value))
                root = xml_root(node_xml({'text': text, 'content-desc': text,
                                          'bounds': '[0,0][900,80]', 'visible-to-user': 'true'}))
                expected = st.format_resource('ui_connections_818c76', value)
                self.assertIsNotNone(ux.match(root, expected), (folder, value))
                self.assertEqual(st.parse_resource_value(text, 'ui_connections_818c76'), value)
                wrong_value = 16 if value != 16 else 15
                self.assertIsNone(ux.match(root, st.format_resource('ui_connections_818c76', wrong_value)))

    def download_tree(self, strings, thread_value, concurrency_value=3, desc_on_seekbar=True):
        conc = strings['download_concurrent'].replace('%1$d', str(concurrency_value))
        seg = strings['ui_connections_818c76'].replace('%1$d', str(thread_value))
        inner = (
            seekbar_xml(conc, '[64,200][1016,260]') +
            node_xml({'text': seg, 'bounds': '[64,1400][600,1450]', 'visible-to-user': 'true'}) +
            seekbar_xml(seg, '[64,1460][1016,1520]', content_desc=seg if desc_on_seekbar else '') +
            # A trailing unrelated slider catches the old "last visible SeekBar" heuristic.
            seekbar_xml('Unrelated slider', '[64,1700][1016,1760]')
        )
        return xml_root(inner)

    def test_find_slider_by_label_not_last_or_concurrency(self):
        for folder in LOCALE_FOLDERS:
            strings = ux.resource_strings(folder)
            root = self.download_tree(strings, 7)
            seg = st.find_slider_for(root, 'ui_connections_818c76')
            self.assertEqual(st.slider_value(seg, 'ui_connections_818c76'), 7)
            self.assertEqual(ux.bounds(seg), [64, 1460, 1016, 1520])
            conc = st.find_slider_for(root, 'download_concurrent')
            self.assertEqual(st.slider_value(conc, 'download_concurrent'), 3)
            # Fallback when SeekBar itself carries no content-desc.
            fallback_root = self.download_tree(strings, 11, desc_on_seekbar=False)
            # Label still carries text inside the shared container -> finds segment SeekBar.
            found = st.find_slider_for(fallback_root, 'ui_connections_818c76')
            self.assertEqual(ux.bounds(found), [64, 1460, 1016, 1520])
            self.assertEqual(st.slider_value(found, 'ui_connections_818c76', fallback_root), 11)
        with self.assertRaises(AssertionError):
            st.find_slider_for(xml_root(seekbar_xml('Other', '[0,0][500,80]')), 'ui_connections_818c76')

    def fake_slider_environment(self, folder, initial=7, width=1000, x1=40, track_inset_ratio=0.02):
        strings = ux.resource_strings(folder)
        model = {'value': initial, 'commands': [], 'restarts': 0}

        # Discrete slider with track horizontal inset: legacy 6%/94% taps land on 2 and 15.
        track_pad = width * track_inset_ratio

        def value_for_x(x):
            span = width - 2 * track_pad
            ratio = (x - x1 - track_pad) / span
            ratio = max(0.0, min(1.0, ratio))
            return 1 + int(round(ratio * 15))

        def make_root():
            return self.download_tree(strings, model['value'])

        def adb(*args):
            model['commands'].append(args)
            if args[:3] == ('shell', 'input', 'swipe'):
                ex = int(args[5])
                # Touch down starts a drag on the slider; release x determines value for this model.
                model['value'] = value_for_x(ex)
            elif args[:3] == ('shell', 'input', 'tap'):
                model['value'] = value_for_x(int(args[3]))
            elif args[:3] == ('shell', 'input', 'keyevent'):
                code = str(args[3])
                if code == '21':
                    model['value'] = max(1, model['value'] - 1)
                elif code == '22':
                    model['value'] = min(16, model['value'] + 1)
            return ''

        patchers = [
            # The fake adb updates the slider before returning. Read the new tree immediately.
            patch.object(st, 'time', wraps=time, sleep=lambda seconds: None),
            patch.object(st.ux, 'nodes', side_effect=lambda **kw: (make_root(), '<hierarchy/>')),
            patch.object(st.ux, 'adb', side_effect=adb),
            patch.object(st.ux, 'swipe', return_value=None),
            patch.object(st, 'restart', side_effect=lambda: model.__setitem__('restarts', model['restarts'] + 1)),
            patch.object(st.ux, 'open_settings', return_value=None),
            patch.object(st, 'screenshot', return_value=None),
        ]
        for p in patchers:
            self.addCleanup(p.stop)
            p.start()
        return model, value_for_x

    def test_six_percent_assumption_broken_but_set_slider_reaches_exact_endpoints(self):
        model, value_for_x = self.fake_slider_environment('values-b+zh+Hant', initial=7)
        x1, x2 = 40, 1040
        legacy_min = value_for_x(int(x1 + (x2 - x1) * 0.06))
        legacy_max = value_for_x(int(x1 + (x2 - x1) * 0.94))
        self.assertEqual((legacy_min, legacy_max), (2, 15))

        st.set_slider_value('ui_connections_818c76', 1, 1, 16)
        self.assertEqual(model['value'], 1)
        st.set_slider_value('ui_connections_818c76', 16, 1, 16)
        self.assertEqual(model['value'], 16)
        st.set_slider_value('ui_connections_818c76', 7, 1, 16)
        self.assertEqual(model['value'], 7)

    def test_finish_download_preferences_verifies_persistence_and_restores_original(self):
        for initial in (1, 7, 16):
            model, _ = self.fake_slider_environment('values-zh', initial=initial)
            st.checks = []
            st.initial_thread_count = initial
            reset_calls = []
            with patch.object(st, 'reset_download_limits', side_effect=lambda: reset_calls.append(True)), \
                 patch.object(st, 'record', side_effect=lambda msg: None):
                st.finish_download_preferences()
            self.assertEqual(reset_calls, [True])
            self.assertEqual(model['restarts'], 1, 'must restart once to verify persistence')
            self.assertEqual(model['value'], initial, 'original value restored after restart check')
            # Verify the intermediate persisted value was 16 before the restore.
            # Re-run with an injected restart verification to observe label at restart time.
            seen_after_restart = []

            def fake_expect(label, *args, **kwargs):
                if st.format_resource('ui_connections_818c76', 16) == label and model2['restarts'] >= 1:
                    seen_after_restart.append(model2['value'])

            model2, _ = self.fake_slider_environment('values', initial=5)
            st.initial_thread_count = 5
            with patch.object(st, 'reset_download_limits', return_value=None), \
                 patch.object(st, 'record', return_value=None), \
                 patch.object(st.ux, 'expect', side_effect=fake_expect):
                st.finish_download_preferences()
            self.assertIn(16, seen_after_restart)
            self.assertEqual(model2['value'], 5)

    def test_finish_download_preferences_restores_original_on_failure(self):
        model, _ = self.fake_slider_environment('values', initial=11)
        st.initial_thread_count = 11
        with patch.object(st, 'reset_download_limits', return_value=None), \
             patch.object(st, 'record', return_value=None), \
             patch.object(st, 'screenshot', side_effect=AssertionError('screenshot boom')):
            with self.assertRaisesRegex(AssertionError, 'screenshot boom'):
                st.finish_download_preferences()
        self.assertEqual(model['value'], 11, 'original restored even when scenario fails')


class SettingsT03CleanupTests(unittest.TestCase):
    def test_non_default_rate_and_concurrency_are_independently_restored(self):
        for folder in LOCALE_FOLDERS:
            strings = ux.resource_strings(folder)
            for label, value in ((strings['download_speed_unlimited'], 0), ('513 KB/s', 513), ('2 MB/s', 2048)):
                root = xml_root(node_xml({'text': label, 'bounds': '[0,0][500,80]'}))
                self.assertEqual(st.read_download_speed(root), (value, label))
        with patch.object(st, 'initial_limits', (5, (2048, '2 MB/s'))), \
                patch.object(st, 'ensure_download_settings'), patch.object(st, 'speed_row'), \
                patch.object(st.ux, 'tap_node'), patch.object(st, 'set_limit') as set_limit, \
                patch.object(st.ux, 'expect', side_effect=AssertionError('speed mismatch')) as expect, \
                patch.object(st, 'set_slider_value') as set_slider:
            with self.assertRaisesRegex(AssertionError, 'speed mismatch'):
                st.reset_download_limits()
            set_limit.assert_called_once_with(2048)
            expect.assert_called_once_with('2 MB/s')
            set_slider.assert_called_once_with('download_concurrent', 5, 1, 5)

    def test_cleanup_steps_independent_when_first_and_middle_steps_fail(self):
        calls = []
        deleted = []
        fake_root = xml_root(node_xml({'text': 'QA Script', 'bounds': '[0,0][500,80]', 'visible-to-user': 'true'}))

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            def adb(*args):
                calls.append(args)
                if args == ('shell', 'settings', 'put', 'system', 'font_scale', '1.25'):
                    raise RuntimeError('font_scale write failed')
                return ''

            delete_action = ET.Element('node', {'text': 'Delete', 'bounds': '[0,0][20,20]'})
            steps_original = {'font_scale': '1.25', 'user_rotation': '3', 'accelerometer_rotation': 'null'}
            st.created_scripts[:] = ['QA Script']
            self.addCleanup(st.created_scripts.clear)
            with patch.object(st.subprocess, 'check_output', side_effect=RuntimeError('screencap failed')), \
                 patch.object(st.ux, 'adb', side_effect=adb), \
                 patch.object(st.ux, 'nodes', return_value=(fake_root, '<hierarchy><node text="QA Script"/></hierarchy>')), \
                 patch.object(st.ux, 'open_settings', side_effect=lambda c: calls.append(('open', c))), \
                 patch.object(st, 'scroll_to', return_value=None), \
                 patch.object(st.ux, 'match', side_effect=lambda r, label: delete_action), \
                 patch.object(st.ux, 'tap_node', side_effect=lambda n: deleted.append('tap')), \
                 patch.object(st.ux, 'confirm_dialog', side_effect=lambda label: deleted.append('confirm')), \
                 patch.object(st, 'set_slider_value', side_effect=lambda *a: calls.append(('thread', a))):
                steps = st.settings_cleanup_steps(steps_original, True, out, '37', 'downloads', 9)
                errors = st.ux.run_cleanup(steps)

            failed_steps = {e['step'] for e in errors}
            self.assertEqual(failed_steps, {'screenshot', 'system-setting:font_scale'})
            # UI dump ran after the screenshot failed.
            self.assertTrue(list(out.glob('*-last-screen.xml')))
            # Script deletion ran despite screenshot failure, and later steps ran after font_scale failure.
            self.assertIn('confirm', deleted)
            self.assertTrue(any(isinstance(c, tuple) and c[0] == 'thread' for c in calls))
            self.assertIn(('shell', 'settings', 'put', 'system', 'user_rotation', '3'), calls)
            self.assertIn(('shell', 'settings', 'delete', 'system', 'accelerometer_rotation'), calls)
            self.assertIn(('reverse', '--remove', 'tcp:8875'), calls)
            self.assertTrue(calls.index(('shell', 'settings', 'put', 'system', 'user_rotation', '3')) >
                            calls.index(('shell', 'settings', 'put', 'system', 'font_scale', '1.25')))

    def run_main_with_fakes(self, tmp, section, layout_side_effect=None, nodes_side_effect=None,
                            check_output_side_effect=None):
        settings_values = {'font_scale': '1.25', 'user_rotation': '3', 'accelerometer_rotation': 'null'}
        adb_calls = []

        def adb(*args):
            adb_calls.append(args)
            if args[:3] == ('shell', 'getprop', 'ro.build.version.sdk'):
                return '37'
            if args[:3] == ('shell', 'settings', 'get'):
                return settings_values[args[4]]
            if args[:2] == ('shell', 'pm') and 'path' in args:
                return 'package:/data/app/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return 'abcd  /data/app/base.apk'
            return ''

        mocks = {name: MagicMock() for name in (
            'navigation_checks', 'pull_refresh_checks', 'prepare_download_limits', 'rate_limit_check',
            'finish_download_preferences', 'reset_download_limits', 'layout_checks')}
        if layout_side_effect is not None:
            mocks['layout_checks'].side_effect = layout_side_effect
        patches = [
            patch.object(st, 'ROOT', Path(tmp)),
            patch.object(st.ux, 'adb', side_effect=adb),
            patch.object(st.ux, 'reverse_mapped', return_value=False),
            patch.object(st.ux, 'nodes', side_effect=nodes_side_effect) if nodes_side_effect
            else patch.object(st.ux, 'nodes', return_value=(ET.Element('hierarchy'), '<hierarchy/>')),
            patch.object(st.subprocess, 'check_output', side_effect=check_output_side_effect) if check_output_side_effect
            else patch.object(st.subprocess, 'check_output', return_value=b'png-bytes'),
            patch.multiple(st, **mocks),
        ]
        with ExitStackContext(patches):
            outcome = None
            try:
                st.main(['--serial', 'emulator-test', '--package', 'com.purebrowser.debug', '--section', section])
            except BaseException as error:
                outcome = error
        report_path = Path(tmp) / 'results' / ('api37-settings-' + section + '.json')
        report = json.loads(report_path.read_text(encoding='utf-8'))
        return outcome, report, adb_calls

    def test_main_preserves_primary_failure_and_reports_cleanup_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            def nodes_fail(*args, **kwargs):
                raise AssertionError('uiautomator broken')

            outcome, report, calls = self.run_main_with_fakes(
                tmp, 'layout', layout_side_effect=ValueError('primary scenario failure'),
                nodes_side_effect=nodes_fail)
            self.assertIsInstance(outcome, ValueError)
            self.assertIn('primary scenario failure', str(outcome))
            self.assertFalse(report['passed'])
            self.assertIn('primary scenario failure', report['error'])
            self.assertIn('ui-dump', {e['step'] for e in report['cleanupErrors']})
            # Non-default originals restored.
            self.assertIn(('shell', 'settings', 'put', 'system', 'font_scale', '1.25'), calls)
            self.assertIn(('shell', 'settings', 'put', 'system', 'user_rotation', '3'), calls)
            self.assertIn(('shell', 'settings', 'delete', 'system', 'accelerometer_rotation'), calls)

    def test_main_cleanup_failure_alone_fails_passed_and_exit(self):
        with tempfile.TemporaryDirectory() as tmp:
            def nodes_fail(*args, **kwargs):
                raise AssertionError('dump failed')

            outcome, report, _ = self.run_main_with_fakes(tmp, 'layout', nodes_side_effect=nodes_fail)
            self.assertIsInstance(outcome, AssertionError)
            self.assertIn('Settings cleanup failed', str(outcome))
            self.assertFalse(report['passed'])
            self.assertNotIn('error', report, 'cleanup-only failure must not masquerade as scenario error')
            self.assertEqual(report['cleanupErrors'][0]['step'], 'ui-dump')

    def test_main_passes_only_when_scenario_and_cleanup_all_succeed_twice(self):
        with tempfile.TemporaryDirectory() as tmp:
            for _ in range(2):
                outcome, report, _ = self.run_main_with_fakes(tmp, 'layout')
                self.assertIsNone(outcome)
                self.assertTrue(report['passed'])
                self.assertEqual(report['cleanupErrors'], [])


class ExitStackContext:
    def __init__(self, patchers):
        self.patchers = patchers

    def __enter__(self):
        for p in self.patchers:
            p.__enter__()
        return self

    def __exit__(self, *exc):
        result = None
        for p in reversed(self.patchers):
            result = p.__exit__(*exc) or result
        return result


class ProfileCleanupT04Tests(unittest.TestCase):
    def test_interruption_waits_for_the_persistent_fixture_cookie(self):
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.execute('CREATE TABLE cookies(host_key, path, name, is_persistent)')
        db.executemany('INSERT INTO cookies VALUES (?,?,?,?)', [
            ('127.0.0.1', '/', 'pure_profile_test', 0),
            ('other.invalid', '/', 'pure_profile_test', 1),
            ('127.0.0.1', '/', 'other', 1),
        ])

        def query(*args):
            self.assertEqual(args[:3], ('shell', 'sqlite3', '-readonly'))
            return str(db.execute(args[-1]).fetchone()[0])

        def commit(_):
            db.execute("INSERT INTO cookies VALUES ('127.0.0.1', '/', 'pure_profile_test', 1)")

        with patch.object(pc.ux, 'adb', query), patch.object(pc.time, 'monotonic', side_effect=[0, 1, 46]), \
                patch.object(pc.time, 'sleep', side_effect=commit) as sleep:
            pc.wait_for_fixture_cookie('com.purebrowser')
            sleep.assert_called_once()

    def test_xml_marker_roundtrip_and_long_type(self):
        scope = {'types': ['COOKIES', 'HISTORY'], 'historyPeriod': 'HOUR'}
        xml_text = pc.exit_cleanup_xml(scope, 1777777777777)
        self.assertIn('<long name="requested_at" value="1777777777777" />', xml_text)
        parsed = pc.parse_exit_cleanup(xml_text)
        self.assertEqual(parsed, {'pending': True, 'scope': scope, 'requested_at': 1777777777777})
        legacy = pc.parse_exit_cleanup(pc.exit_cleanup_xml())
        self.assertEqual(legacy, {'pending': True, 'scope': None, 'requested_at': None})

    def test_fixture_scope_and_history_boundaries_match_kotlin_contract(self):
        cleaner = (ROOT / 'app/src/main/java/com/purebrowser/privacy/BrowsingDataCleaner.kt').read_text(encoding='utf-8')
        privacy = (ROOT / 'app/src/main/java/com/purebrowser/privacy/PrivacyMode.kt').read_text(encoding='utf-8')
        history = (ROOT / 'app/src/main/java/com/purebrowser/data/HistoryManager.kt').read_text(encoding='utf-8')
        for token in ('enum class ClearDataType { WEBSITE_DATA, COOKIES, HISTORY, PERMISSIONS }',
                      'HOUR(3_600_000)', 'put("types"', 'put("historyPeriod"'):
            self.assertIn(token, cleaner)
        for token in ('"exit_cleanup"', '"pending"', '"scope"', '"requested_at"', 'as? Long'):
            self.assertIn(token, privacy)
        # clearSince deletes visit_time BETWEEN since AND through inclusive of both endpoints.
        self.assertIn('visit_time BETWEEN ? AND ?', history)

    def tree_for(self, seq, done='Storage read complete', cookie='normal', local='normal', indexed='normal', cache='normal'):
        return xml_root(''.join(node_xml({'text': t, 'bounds': '[0,0][500,50]', 'visible-to-user': 'true'})
                                for t in (f'cookie: {cookie}', f'local: {local}', f'indexed: {indexed}',
                                          f'cache: {cache}', done, f'read-seq: {seq}')))

    def test_storage_read_rejects_previous_round_even_when_values_coincide(self):
        # Previous round happened to display the same 'empty' values; must not be accepted again.
        prev = self.tree_for(4, cookie='empty', local='empty', indexed='empty', cache='empty')
        self.assertIsNone(pc.storage_read_matches(prev, 4, 'empty'))
        # Click issued, sequence advanced, but IndexedDB/CacheStorage values not yet updated.
        mid = self.tree_for(5, done='Storage read complete', cookie='empty', local='empty', indexed='normal', cache='empty')
        self.assertIsNone(pc.storage_read_matches(mid, 4, 'empty'))
        # Same stale seq before click never matches.
        self.assertIsNone(pc.storage_read_matches(prev, 4, 'empty'))
        # Different current values that contradict previous coincidental expectation fail to match.
        changed = self.tree_for(5, cookie='empty', local='normal', indexed='normal', cache='normal')
        self.assertIsNone(pc.storage_read_matches(changed, 4, 'empty'))
        self.assertEqual(pc.storage_read_matches(changed, 4, {'cookie': 'empty', 'local': 'normal',
                                                              'indexed': 'normal', 'cache': 'normal'}),
                         (5, {'cookie': 'empty', 'local': 'normal', 'indexed': 'normal', 'cache': 'normal'}))

    def test_fixture_html_publishes_seq_only_after_both_stores_and_not_stale_overwrite(self):
        html_text = (ROOT / 'validation/fixtures/profile-fixture.html').read_text(encoding='utf-8')
        script_start = html_text.index('<script>') + len('<script>')
        script_end = html_text.index('</script>', script_start)
        source = html_text[script_start:script_end]

        harness = r"""
const source = process.argv[1];
const els = {};
for (const id of ['cookie','local','indexed','cache','done','seq']) els[id] = {textContent: ''};
let cookieJar = '', localVal = '', idbVal = null, cacheVal = null;
let idbDelays = [], cacheDelays = [];
const document = {
  getElementById: id => els[id],
  get cookie() { return cookieJar; },
  set cookie(v) { cookieJar = v; }
};
const localStorage = { getItem: () => localVal, setItem: (k, v) => { localVal = v; } };
class FakeResponse { constructor(body){ this.body = body; } async text(){ return this.body; } }
const sleep = ms => new Promise(r => setTimeout(r, ms));
globalThis.document = document;
globalThis.localStorage = localStorage;
globalThis.Response = FakeResponse;
globalThis.window = globalThis;
globalThis.indexedDB = { open: () => {
  const req = {};
  setTimeout(() => { if (req.onsuccess) req.onsuccess(); }, 0);
  req.result = {
    transaction: () => {
      const tx = { objectStore: () => ({
        get: () => { const v = idbVal; const d = idbDelays.length ? idbDelays.shift() : 0;
          setTimeout(() => tx.oncomplete && tx.oncomplete(), d); return {result: v}; },
        put: (v) => { const d = idbDelays.length ? idbDelays.shift() : 0;
          setTimeout(() => { idbVal = v; tx.oncomplete && tx.oncomplete(); }, d); return {}; }
      }) };
      return tx;
    },
    close: () => {}
  };
  return req;
}};
globalThis.caches = { open: async () => ({
  match: async () => { const v = cacheVal; const d = cacheDelays.length ? cacheDelays.shift() : 0;
    await sleep(d); return v === null ? undefined : new FakeResponse(v); },
  put: async (p, resp) => { cacheVal = await resp.text(); }
})};

(async () => {
  const assert = require('assert');
  idbVal = 'prev'; cacheVal = 'prev'; cookieJar = 'pure_profile_test=prev;path=/'; localVal = 'prev';
  eval(source);
  await sleep(150);
  assert.strictEqual(els.seq.textContent, 'read-seq: 1');
  assert.strictEqual(els.indexed.textContent, 'indexed: prev');

  // Round 2: CacheStorage returns quickly, IndexedDB slow. Nothing may be published together early.
  idbVal = 'new'; cacheVal = 'new'; cookieJar = 'pure_profile_test=new;path=/'; localVal = 'new';
  idbDelays.push(350); cacheDelays.push(40);
  const p2 = read();
  await sleep(120);
  assert.strictEqual(els.done.textContent, 'Reading', 'done text changed before IndexedDB returned');
  assert.strictEqual(els.cache.textContent, 'cache: prev', 'partial cache field published early');
  assert.strictEqual(els.indexed.textContent, 'indexed: prev', 'partial indexed field published early');
  assert.strictEqual(els.seq.textContent, 'read-seq: 1', 'sequence published before stores completed');
  await p2;
  assert.strictEqual(els.seq.textContent, 'read-seq: 2');
  for (const k of ['cookie','local','indexed','cache']) {
    assert.ok(els[k].textContent.endsWith(': new'), k + ' not updated: ' + els[k].textContent);
  }

  // Round 3 slower than Round 4: late Round 3 completion must not overwrite Round 4.
  idbVal = 'round3'; cacheVal = 'round3'; cookieJar = 'pure_profile_test=round3;path=/'; localVal = 'round3';
  idbDelays.push(400); cacheDelays.push(20);
  const p3 = read();
  await sleep(50);
  idbVal = 'round4'; cacheVal = 'round4'; cookieJar = 'pure_profile_test=round4;path=/'; localVal = 'round4';
  idbDelays.push(10); cacheDelays.push(10);
  const p4 = read();
  await sleep(120);
  assert.strictEqual(els.seq.textContent, 'read-seq: 4');
  await sleep(500);
  await Promise.all([p3, p4]);
  assert.strictEqual(els.seq.textContent, 'read-seq: 4', 'older slow read overwrote newer sequence');
  assert.strictEqual(els.indexed.textContent, 'indexed: round4', 'older slow read overwrote indexed value');
  assert.strictEqual(els.cache.textContent, 'cache: round4', 'older slow read overwrote cache value');
  // A pre-click read can finish first while the requested read is still in flight.
  cacheDelays.push(20, 100);
  const previous = read();
  const current = read();
  await previous;
  assert.strictEqual(els.done.textContent, 'Reading');
  assert.strictEqual(els.seq.textContent, 'read-seq: 4');
  await current;
  assert.strictEqual(els.seq.textContent, 'read-seq: 6');
  await writeStorage('normal');
  assert.match(cookieJar, /;\s*Max-Age=[1-9]\d*/i, 'cookie must survive the simulated cold start');
  console.log('FIXTURE-HARNESS-OK');
})().catch(error => { console.error(error); process.exit(1); });
"""
        completed = subprocess.run(['node', '-e', harness, source], capture_output=True, text=True,
                                   encoding='utf-8', timeout=20)
        self.assertEqual(completed.returncode, 0, completed.stderr + completed.stdout)
        self.assertIn('FIXTURE-HARNESS-OK', completed.stdout)


class MediaNetworkT06Tests(unittest.TestCase):
    def test_telemetry_waits_for_current_case_and_sample_id(self):
        case, sample = 'range-222', 'probe-current'
        telemetry = [
            {'case': 'range-111', 'sample': 'probe-previous-case', 'playing': True},
            {'case': case, 'sample': 'probe-previous-run-same-case', 'playing': True},
        ]
        with self.assertRaises(AssertionError) as caught:
            mn.wait_for_telemetry(telemetry, case, sample, timeout=0.25)
        self.assertIn('Media telemetry timeout', str(caught.exception))

        timer = threading.Timer(0.15, lambda: telemetry.append({
            'case': case, 'sample': sample, 'playing': False, 'receivedAt': time.time()}))
        timer.start()
        try:
            found = mn.wait_for_telemetry(telemetry, case, sample, timeout=3)
            self.assertEqual(found['sample'], sample)
            self.assertEqual(found['case'], case)
        finally:
            timer.cancel()

    def test_reauth_dialog_first_and_sample_first_branches(self):
        case, sample = 'reauth-99', 's-current'
        # Residual sample from an earlier scenario must not satisfy before_login.
        telemetry = [{'case': 'reauth-11', 'sample': 's-old', 'document': 'old-doc', 'position': 99}]
        timer = threading.Timer(0.35, lambda: telemetry.append({
            'case': case, 'sample': sample, 'document': 'cur-doc', 'position': 1.0, 'playing': False}))
        timer.start()
        try:
            before, dialog_first = mn.wait_for_auth_prompt(telemetry, case, sample, lambda: True, timeout=3)
            self.assertTrue(dialog_first, 'dialog arrived before current run sample')
            self.assertEqual(before['sample'], sample)
            self.assertEqual(before['document'], 'cur-doc')
        finally:
            timer.cancel()

        # Sample-first branch: sample already present, dialog appears on later poll.
        telemetry2 = [{'case': case, 'sample': sample, 'document': 'doc2', 'position': 2.0}]
        polls = {'n': 0}
        def dialog_later():
            polls['n'] += 1
            return polls['n'] >= 3
        before2, dialog_first2 = mn.wait_for_auth_prompt(telemetry2, case, sample, dialog_later, timeout=3)
        self.assertFalse(dialog_first2)
        self.assertEqual(before2['document'], 'doc2')

        with self.assertRaises(AssertionError) as caught:
            mn.wait_for_auth_prompt([], case, sample, lambda: False, timeout=0.25)
        self.assertNotIsInstance(caught.exception, StopIteration)

    def test_range_post_response_error_or_stopped_and_page_not_error(self):
        failed_at = time.time() + 100
        # Before response: still playing (old sample) then error -> since filter rejects old sample.
        telemetry = [
            {'case': 'r1', 'sample': 's1', 'video': True, 'playing': False, 'error': 4, 'receivedAt': failed_at - 5},
        ]
        with self.assertRaises(AssertionError):
            mn.wait_for_telemetry(telemetry, 'r1', 's1', timeout=0.25, since=failed_at,
                                  predicate=mn.media_error_or_stopped)
        telemetry.append({'case': 'r1', 'sample': 's1', 'video': True, 'playing': False, 'error': None,
                          'receivedAt': failed_at + 0.6})
        state = mn.wait_for_telemetry(telemetry, 'r1', 's1', timeout=1, since=failed_at,
                                      predicate=mn.media_error_or_stopped)
        self.assertEqual(state['receivedAt'], failed_at + 0.6)
        self.assertIsNone(state.get('error'))
        self.assertIs(state['playing'], False)
        self.assertFalse(mn.media_error_or_stopped({'video': True, 'playing': True, 'error': None}))
        self.assertTrue(mn.media_error_or_stopped({'video': True, 'playing': True, 'error': 4}))
        self.assertTrue(mn.media_error_or_stopped({'video': True, 'playing': False, 'error': None}))
        self.assertFalse(mn.media_error_or_stopped({'video': False, 'playing': False, 'error': 4}))
        # The range block keeps asserting no full-page error and checks fixture page still present.
        source = (ROOT / 'validation/regressions/media-network-regression.py').read_text(encoding='utf-8')
        self.assertIn("ux.expect('Unable to open this page', present=False)", source)
        self.assertIn("ux.expect('Network media fixture', present=True", source)
        self.assertIn("/state?case=", source)
        self.assertIn("event['respondedAt'] = time.time()", source)

    def test_range_requires_a_completed_failed_seek_on_the_active_media_document(self):
        case = 'range-123'
        failure = {'status': 403, 'case': case, 'path': '/media.mp4', 'range': 'bytes=42-',
                   'receivedAt': 1.0, 'respondedAt': 2.0}
        valid = {'case': case, 'sample': 's1', 'video': True, 'document': 'video-tab', 'playing': False,
                 'receivedAt': 2.5, 'url': mn.BASE + '/media.mp4?case=' + case}
        with patch.object(mn.ux, 'expect') as expect, patch.object(mn.ux, 'adb') as adb, \
                patch.object(mn.ux, 'web_view') as web_view:
            for invalid in (dict(failure, range=''), dict(failure, case='other'),
                            {k: v for k, v in failure.items() if k != 'respondedAt'}):
                with self.assertRaises(AssertionError):
                    mn.check_failed_seek([invalid], [valid], case, 's1', 'video-tab', timeout=0)
            for invalid in (dict(valid, receivedAt=1.5), dict(valid, url=mn.BASE + '/watch?case=' + case),
                            dict(valid, document='different'), dict(valid, playing=True)):
                with self.assertRaises(AssertionError):
                    mn.check_failed_seek([failure], [invalid], case, 's1', 'video-tab', timeout=0)
            adb.assert_not_called()
            self.assertEqual(mn.check_failed_seek([failure], [valid], case, 's1', 'video-tab'), valid)
            web_view.assert_called_once()
            expect.assert_any_call('Unable to open this page', present=False)
            adb.assert_called_once_with('shell', 'input', 'keyevent', '4')
            expect.assert_any_call('Network media fixture', present=True, timeout=6)


class ImageSearchAndPartialBackupT07Tests(unittest.TestCase):
    def test_image_search_keeps_existing_reverse_and_restores_locale_after_failures(self):
        def fake_adb(*args):
            if 'get-app-locales' in args:
                return '[zh-TW]'
            if 'path' in args:
                return 'package:/base.apk'
            if 'sha256sum' in args:
                return 'abc /base.apk'
            return ''

        for owned in (False, True):
            with self.subTest(owned=owned), tempfile.TemporaryDirectory() as output, \
                    patch.object(img, 'ThreadingHTTPServer') as server, patch.object(img.threading, 'Thread'), \
                    patch.object(img.ux, 'adb', side_effect=fake_adb) as adb, \
                    patch.object(img.ux, 'acquire_reverse', return_value=owned), \
                    patch.object(img.ux, 'nodes', side_effect=RuntimeError('dump failed')), \
                    patch.object(img.ux, 'launch', side_effect=RuntimeError('launch failed')):
                server.return_value.shutdown.side_effect = RuntimeError('shutdown failed')
                with self.assertRaisesRegex(RuntimeError, 'launch failed'):
                    img.main(['--serial', 'emulator-test', '--output', output])
                server.return_value.server_close.assert_called_once()
                calls = [call.args for call in adb.call_args_list]
                self.assertEqual(('reverse', '--remove', 'tcp:8881') in calls, owned)
                self.assertEqual(calls[-1][-2:], ('--locales', 'zh-TW'))
                report = json.loads((Path(output) / 'result.json').read_text(encoding='utf-8'))
                self.assertFalse(report['passed'])
                self.assertIn('launch failed', report['error'])
                self.assertIn('dump failed', report['snapshotErrors'][0]['error'])
                self.assertIn('shutdown failed', report['cleanupErrors'][0]['error'])

    def test_bing_selected_ui_state_scoped_to_image_group(self):
        for folder in LOCALE_FOLDERS:
            strings = ux.resource_strings(folder)
            web_title = strings['search_engine_web']
            image_title = strings['context_search_image']
            # Web Bing selected above image group must NOT satisfy image Bing selection.
            image_bing_selected = False
            for image_bing_selected in (False, True):
                inner = (
                    node_xml({'text': web_title, 'bounds': '[0,50][900,100]', 'visible-to-user': 'true'}) +
                    option_xml('Bing', selected=True, bounds='[0,120][1000,220]') +
                    option_xml('Yandex', selected=False, bounds='[0,230][1000,330]') +
                    node_xml({'text': image_title, 'bounds': '[0,500][900,550]', 'visible-to-user': 'true'}) +
                    option_xml('Bing', selected=image_bing_selected, bounds='[0,570][1000,670]') +
                    option_xml('Yandex', selected=not image_bing_selected, bounds='[0,680][1000,780]')
                )
                self.assertEqual(img.bing_selected_in_image_group(xml_root(inner)), image_bing_selected, folder)
            # Outer wrapper selected with Bing inside should not confuse leaf-most matching.
            outer = xml_root(
                node_xml({'text': image_title, 'bounds': '[0,500][900,550]', 'visible-to-user': 'true'}) +
                option_xml('Bing', selected=True, bounds='[0,570][1000,670]'))
            self.assertTrue(img.bing_selected_in_image_group(outer))
            web_only = xml_root(option_xml('Bing', selected=True))
            self.assertFalse(img.bing_selected_in_image_group(web_only))


class PartialBackupApkVerificationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        self.apk = self.dir / 'app-debug.apk'
        self.source_hash = 'a' * 64
        with zipfile.ZipFile(self.apk, 'w') as archive:
            archive.writestr('assets/build-source.json', json.dumps(
                {'schema': 1, 'sourceSha256': self.source_hash, 'abi': 'arm64-v8a'}))
        self.sha = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.meta = {'applicationId': 'com.purebrowser.debug', 'variantName': 'debug',
                     'elements': [{'outputFile': 'app-debug.apk', 'versionCode': 116, 'versionName': '1.0.0'}]}
        (self.dir / 'output-metadata.json').write_text(json.dumps(self.meta), encoding='utf-8')

    def fake_runner(self, package='com.purebrowser.debug', debuggable=True):
        def runner(aapt2, *args):
            if 'badging' in args:
                return (f"package: name='{package}' versionCode='116' versionName='1.0.0' "
                        "platformBuildVersionName='17'\nminSdkVersion:'29'\n")
            if 'xmltree' in args:
                flag = 'true' if debuggable else 'false'
                return (f'      E: application (line=91)\n'
                        f'        A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)={flag}\n')
            raise AssertionError('unexpected runner args: ' + repr(args))
        return runner

    def test_local_debug_apk_verification(self):
        with patch.object(pb.source, 'fingerprint', return_value=self.source_hash):
            info = pb.verify_local_debug_apk(self.apk, 'com.purebrowser.debug',
                                             runner=self.fake_runner(), aapt2='aapt2')
        self.assertEqual(info['sourceSha256'], self.source_hash)
        self.assertEqual(info['sha256'], self.sha)
        self.assertEqual(info['package'], 'com.purebrowser.debug')
        self.assertEqual(info['versionCode'], 116)

        with self.assertRaisesRegex(AssertionError, 'does not match --package'):
            pb.verify_local_debug_apk(self.apk, 'com.other.debug', runner=self.fake_runner(), aapt2='aapt2')
        with self.assertRaisesRegex(AssertionError, 'not a Debug build'):
            pb.verify_local_debug_apk(self.apk, 'com.purebrowser.debug',
                                      runner=self.fake_runner(debuggable=False), aapt2='aapt2')
        with self.assertRaisesRegex(AssertionError, 'does not match --package'):
            pb.verify_local_debug_apk(self.apk, 'com.purebrowser.debug',
                                      runner=self.fake_runner(package='com.purebrowser'), aapt2='aapt2')
        stale = dict(self.meta)
        stale['elements'] = [{'outputFile': 'app-debug.apk', 'versionCode': 115, 'versionName': '1.0.0'}]
        (self.dir / 'output-metadata.json').write_text(json.dumps(stale), encoding='utf-8')
        with self.assertRaisesRegex(AssertionError, 'output-metadata.json version'):
            pb.verify_local_debug_apk(self.apk, 'com.purebrowser.debug',
                                      runner=self.fake_runner(), aapt2='aapt2')
        with self.assertRaisesRegex(AssertionError, 'does not exist'):
            pb.verify_local_debug_apk(self.dir / 'missing.apk', 'com.purebrowser.debug',
                                      runner=self.fake_runner(), aapt2='aapt2')

    def run_main_until_clear(self, package='com.purebrowser.debug', device_sha=None, run_as_ok=True,
                            version_code=116, missing_apk_arg=False, apk_path=None, debuggable=True):
        calls = []

        def fake_adb(*args):
            calls.append(args)
            if args[0] == 'install':
                return 'Success'
            if args[:3] == ('shell', 'pm', 'path'):
                return 'package:/data/app/pkg/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return (device_sha or self.sha) + '  /data/app/pkg/base.apk'
            if args[:3] == ('shell', 'dumpsys', 'package'):
                return f'versionCode={version_code} minSdk=29 versionName=1.0.0'
            if args[:3] == ('shell', 'run-as', package) or (args and args[0] == 'shell' and args[1] == 'run-as'):
                if not run_as_ok:
                    raise subprocess.CalledProcessError(1, list(args))
                return 'uid=10123 gid=10123'
            if args[:3] == ('shell', 'pm', 'clear'):
                raise RuntimeError('REACHED_PM_CLEAR')
            return ''

        argv = ['--serial', 'emulator-test', '--package', package, '--output', str(self.dir / 'out')]
        target_apk = apk_path or self.apk
        if not missing_apk_arg:
            argv += ['--apk', str(target_apk)]
        with patch.object(pb.ux, 'adb', side_effect=fake_adb), \
             patch.object(pb.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)), \
             patch.object(pb, 'default_runner', self.fake_runner(debuggable=debuggable)), \
             patch.object(pb, 'find_aapt2', return_value='aapt2'), \
             patch.object(pb.source, 'fingerprint', return_value=self.source_hash):
            outcome = None
            try:
                pb.main(argv)
            except BaseException as error:
                outcome = error
        pm_clear_index = next((i for i, c in enumerate(calls) if c[:3] == ('shell', 'pm', 'clear')), None)
        install_calls = [c for c in calls if c[0] == 'install']
        return outcome, calls, pm_clear_index, install_calls

    def test_matching_debug_apk_reaches_pm_clear_after_all_checks(self):
        outcome, calls, clear_index, installs = self.run_main_until_clear()
        self.assertIsNotNone(outcome)
        self.assertEqual(str(outcome), 'REACHED_PM_CLEAR')
        self.assertEqual(installs, [('install', '-r', str(self.apk.resolve()))])
        self.assertIsNotNone(clear_index)
        # sha256sum, dumpsys and run-as all ran before pm clear.
        before = calls[:clear_index]
        self.assertTrue(any(c[:2] == ('shell', 'sha256sum') for c in before))
        self.assertTrue(any(c[:2] == ('shell', 'dumpsys') for c in before))
        self.assertTrue(any(c[:2] == ('shell', 'run-as') for c in before))

    def test_stale_installed_sha_fails_before_pm_clear(self):
        outcome, calls, clear_index, _ = self.run_main_until_clear(device_sha='0' * 64)
        self.assertIsInstance(outcome, AssertionError)
        self.assertIn('sha256 mismatch', str(outcome))
        self.assertIsNone(clear_index, 'pm clear must not run for mismatched installed SHA-256')

    def test_same_version_stale_or_unidentified_debug_apk_never_touches_device(self):
        self.source_hash = 'b' * 64
        for missing in (False, True):
            if missing:
                with zipfile.ZipFile(self.apk, 'w') as archive:
                    archive.writestr('classes.dex', b'fixture')
            with self.subTest(missing=missing):
                outcome, calls, clear_index, installs = self.run_main_until_clear()
                self.assertIsInstance(outcome, ValueError)
                self.assertIn('source', str(outcome))
                self.assertEqual(calls, [])
                self.assertEqual(installs, [])
                self.assertIsNone(clear_index)

    def test_non_debuggable_device_or_version_mismatch_fails_before_pm_clear(self):
        outcome, calls, clear_index, _ = self.run_main_until_clear(run_as_ok=False)
        self.assertIsInstance(outcome, subprocess.CalledProcessError)
        self.assertIsNone(clear_index)
        outcome2, calls2, clear_index2, _ = self.run_main_until_clear(version_code=999)
        self.assertIsInstance(outcome2, AssertionError)
        self.assertIsNone(clear_index2)

    def test_wrong_package_or_non_debug_apk_fails_before_install_and_clear(self):
        outcome, calls, clear_index, installs = self.run_main_until_clear(package='com.other.debug')
        self.assertIsInstance(outcome, AssertionError)
        self.assertIsNone(clear_index)
        self.assertEqual(installs, [], 'wrong local APK package must fail before adb install')
        self.assertEqual(calls, [])

        outcome2, calls2, clear_index2, installs2 = self.run_main_until_clear(debuggable=False)
        self.assertIsInstance(outcome2, AssertionError)
        self.assertIn('not a Debug build', str(outcome2))
        self.assertIsNone(clear_index2)
        self.assertEqual(installs2, [])
        self.assertEqual(calls2, [])

    def test_missing_apk_argument_errors_without_touching_device(self):
        outcome, calls, clear_index, _ = self.run_main_until_clear(missing_apk_arg=True)
        self.assertIsInstance(outcome, SystemExit)
        self.assertEqual(outcome.code, 2)
        self.assertEqual(calls, [])


if __name__ == '__main__':
    unittest.main()
