"""Offline checks for T03 cleanup scope, T08 localized dialog detection and T12 menu assertions.

All device interactions are mocked or backed by in-memory fake state; nothing here invokes adb,
an emulator, Gradle or external network endpoints. Loopback HTTP is used only with the real
in-process qa-server handler to exercise FILTER_MODE restoration over its actual HTTP contract.
"""
from contextlib import ExitStack, nullcontext, redirect_stderr, redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest.mock import Mock, patch
import urllib.parse
import xml.etree.ElementTree as ET

VALIDATION = Path(__file__).resolve().parents[1]
ROOT = VALIDATION.parent


REAL_POPEN = subprocess.Popen


def guarded_popen(args, *pos, **kwargs):
    cmd = args if isinstance(args, (list, tuple)) else []
    for item in cmd:
        if isinstance(item, str) and Path(item).name == 'adb':
            raise AssertionError('Offline test attempted to spawn real adb: ' + repr(cmd))
    return REAL_POPEN(args, *pos, **kwargs)


class NoRealAdbMixin:
    def setUp(self):
        patcher = patch.object(subprocess, 'Popen', guarded_popen)
        patcher.start()
        self.addCleanup(patcher.stop)
        if hasattr(super(), 'setUp'):
            super().setUp()




def load(relative, name=None):
    spec = importlib.util.spec_from_file_location(
        name or Path(relative).stem.replace('-', '_') + '_t03_tests', VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


def xml_tree(*texts, extra=''):
    body = ''.join('<node text="%s" bounds="[0,0][300,80]"/>' % text for text in texts)
    return ET.fromstring('<hierarchy>%s%s</hierarchy>' % (body, extra))




class FakeUx:
    """Minimal ux stand-in wrapping the real run_cleanup and string resources."""

    def __init__(self, real_ux, adb):
        self.real = real_ux
        self.adb = adb
        self.ADB = ['adb', '-s', 'emulator-test']
        self.PACKAGE = 'com.purebrowser'
        self.run_cleanup = real_ux.run_cleanup
        self.resource_labels = real_ux.resource_labels
        self.resource_strings = real_ux.resource_strings
        self.labels = real_ux.labels
        self.match = real_ux.match
        self.visible = real_ux.visible
        self.download_row_action = real_ux.download_row_action
        self._translations = real_ux._translations
        self.reverse_table = set()

    def reverse_mapped(self, port):
        return int(port) in self.reverse_table


def fake_adb_state(*, night='yes', appop='allow', notifications=True, settings=None, failures=None):
    """Build a stateful fake ux.adb recording calls and supporting common read-backs."""
    settings = dict(settings or {'accelerometer_rotation': '0', 'user_rotation': '2', 'font_scale': '1.35'})
    state = {'night': night, 'appop': appop, 'notifications': notifications, 'settings': settings}
    calls = []
    failures = dict(failures or {})

    def adb(*args):
        calls.append(args)
        for prefix, error in failures.items():
            if tuple(args[:len(prefix)]) == prefix:
                raise error
        if args[:3] == ('shell', 'cmd', 'uimode') and len(args) == 5:
            state['night'] = args[4]
            return ''
        if args[:3] == ('shell', 'cmd', 'uimode') and len(args) == 4:
            return 'Night mode: ' + state['night']
        if args[:3] == ('shell', 'appops', 'set'):
            state['appop'] = args[5]
            return ''
        if args[:3] == ('shell', 'appops', 'get'):
            return state['appop']
        if args[:3] == ('shell', 'pm', 'grant'):
            state['notifications'] = True
            return ''
        if args[:3] == ('shell', 'pm', 'revoke'):
            state['notifications'] = False
            return ''
        if args[:2] == ('shell', 'pm') and args[2] == 'dump':
            return 'android.permission.POST_NOTIFICATIONS: granted=' + str(state['notifications']).lower()
        if args[:3] == ('shell', 'settings', 'get') and len(args) == 5:
            return state['settings'].get(args[4], 'null')
        if args[:3] == ('shell', 'settings', 'put'):
            state['settings'][args[4]] = args[5]
            return ''
        if args[:3] == ('shell', 'settings', 'delete'):
            state['settings'][args[4]] = 'null'
            return ''
        if args[:2] == ('shell', 'getprop'):
            return '37' if args[2] == 'ro.build.version.sdk' else '1'
        if args[:3] == ('shell', 'pm', 'path'):
            return 'package:/data/app/base.apk'
        if args[:2] == ('shell', 'sha256sum'):
            return 'abc /data/app/base.apk'
        if args[:2] == ('reverse', '--list'):
            return '\n'.join(f'host tcp:{p} tcp:{p}' for p in sorted(state.get('reverse', set())))
        if args[:2] == ('reverse', '--no-rebind'):
            state.setdefault('reverse', set()).add(int(args[2].split(':')[1]))
            return ''
        if args[:2] == ('reverse', '--remove'):
            state.setdefault('reverse', set()).discard(int(args[2].split(':')[1]))
            return ''
        return ''

    adb.state = state
    adb.calls = calls
    return adb


class EmulatorUxRestoreTests(NoRealAdbMixin, unittest.TestCase):
    def setUp(self):
        self.ux = load('tools/emulator-ux.py', 'emulator_ux_session_restore_test')

    def test_address_position_waits_for_both_radio_rows_before_tapping(self):
        for strings in self.ux._translations:
            with self.subTest(top=strings['toolbar_top']):
                top, bottom = strings['toolbar_top'], strings['toolbar_bottom']
                summary = xml_tree(top, strings['toolbar_position'])
                picker = xml_tree(extra=(
                    f'<node bounds="[0,0][100,40]" checkable="true" checked="true" text="{top}"/>'
                    f'<node bounds="[0,40][100,80]" checkable="true" checked="false">'
                    f'<node bounds="[0,40][80,80]" text="{bottom}"/></node>'))
                detail = xml_tree(bottom, extra='<node resource-id="settings_detail" bounds="[0,0][100,100]"/>')
                with patch.object(self.ux, 'tap'), patch.object(self.ux, 'tap_node') as tap_node, \
                        patch.object(self.ux, 'nodes', side_effect=[(tree, '') for tree in
                            (summary, picker, detail, detail)]):
                    self.assertFalse(self.ux.select_toolbar_position(True))
                tap_node.assert_called_once_with(picker[1])

    def run_regress(self, initial_checked, fail_at=None, fail_restore=False):
        checked = {'value': initial_checked, 'in_settings': False, 'restore_seen_in_test': [], 'exited': False}

        def make_nodes(*args, **kwargs):
            picker = '<node text="documentsui" bounds="[0,0][100,40]"/>' if checked.get('picker') else ''
            xml = ('<hierarchy><node checkable="true" text="启动时恢复上次网页" checked="%s" '
                   'bounds="[0,0][100,40]"/><node class="android.webkit.WebView" '
                   'bounds="[0,0][1080,1800]"/>%s</hierarchy>' % (str(checked['value']).lower(), picker))
            return ET.fromstring(xml), xml

        def adb(*args):
            if args[1:3] == ('dumpsys', 'activity') and args[3] == 'activities':
                return 'topResumedActivity=com.purebrowser/.MainActivity t123'
            if args[1:3] == ('dumpsys', 'activity') and args[3] == 'recents':
                return '' if checked['exited'] else 'TaskRecord{abc #123 u0}'
            return '37' if args[:3] == ('shell', 'getprop', 'ro.build.version.sdk') else ''

        settings_calls = {'count': 0}

        def open_settings(_category=None):
            settings_calls['count'] += 1
            if fail_restore and settings_calls['count'] >= 2:
                raise RuntimeError('settings reopen failed')
            checked['in_settings'] = True

        def tap(label, *args, **kwargs):
            if label == '启动时恢复上次网页':
                checked['value'] = not checked['value']

        def tap_resource(name, *args, **kwargs):
            if name == 'cd_back' and checked['in_settings']:
                checked['in_settings'] = False

        def inspect(name=None):
            checked['restore_seen_in_test'].append((name, checked['value']))

        def menu_item(label):
            if label == '退出浏览器':
                checked['exited'] = True
            if label == '导入书签' or label == '书签':
                checked['picker'] = True

        def tap_fixture(*args, **kwargs):
            if fail_at == 'gesture':
                raise RuntimeError('popup gesture failed')
            return {'x': 1}

        with ExitStack() as stack:
            for name, mock in [
                ('adb', adb), ('launch', Mock()), ('nodes', make_nodes),
                ('configure_scroll_toolbar', Mock(return_value=(False, False))),
                ('tap', tap), ('expect', Mock()), ('open_settings', open_settings),
                ('tap_resource', tap_resource), ('tap_fixture', tap_fixture),
                ('inspect', inspect), ('menu_item', menu_item),
            ]:
                stack.enter_context(patch.object(self.ux, name, mock))
            stack.enter_context(patch.object(self.ux.time, 'sleep'))
            with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
                Path(tmp, 'results').mkdir()
                stack.enter_context(patch.object(self.ux, 'ROOT', Path(tmp)))
                self.ux.regress()
        return checked

    def test_regress_restores_disabled_entry_state_on_success(self):
        checked = self.run_regress(False)
        self.assertFalse(checked['value'])
        self.assertTrue(any(name.endswith('-restored') and val for name, val in checked['restore_seen_in_test']))

    def test_regress_restores_enabled_entry_state_on_success(self):
        checked = self.run_regress(True)
        self.assertTrue(checked['value'])
        self.assertTrue(any(name.endswith('-restored') and val for name, val in checked['restore_seen_in_test']))

    def test_regress_restores_switch_without_masking_primary_error(self):
        self.ux = load('tools/emulator-ux.py', 'emulator_ux_regress_fail_test')
        for initial in (False, True):
            with self.subTest(initial=initial):
                checked = {'value': initial, 'in_settings': False}

                def make_nodes(*args, **kwargs):
                    xml = ('<hierarchy><node checkable="true" text="启动时恢复上次网页" checked="%s" '
                           'bounds="[0,0][100,40]"/><node class="android.webkit.WebView" '
                           'bounds="[0,0][1080,1800]"/></hierarchy>' % str(checked['value']).lower())
                    return ET.fromstring(xml), xml

                def open_settings(_category=None):
                    checked['in_settings'] = True

                def tap(label, *args, **kwargs):
                    if label == '启动时恢复上次网页':
                        checked['value'] = not checked['value']

                def tap_resource(name, *args, **kwargs):
                    if name == 'cd_back' and checked['in_settings']:
                        checked['in_settings'] = False

                with ExitStack() as stack, tempfile.TemporaryDirectory() as tmp:
                    for name, mock in [
                        ('adb', Mock(return_value='37')), ('launch', Mock()), ('nodes', make_nodes),
                        ('configure_scroll_toolbar', Mock(return_value=(False, False))),
                        ('tap', tap), ('expect', Mock()), ('open_settings', open_settings),
                        ('tap_resource', tap_resource), ('menu_item', Mock()), ('inspect', Mock()),
                        ('tap_fixture', Mock(side_effect=RuntimeError('popup gesture failed'))),
                    ]:
                        stack.enter_context(patch.object(self.ux, name, mock))
                    stack.enter_context(patch.object(self.ux.time, 'sleep'))
                    stack.enter_context(patch.object(self.ux, 'ROOT', Path(tmp)))
                    with self.assertRaisesRegex(RuntimeError, 'popup gesture failed'):
                        self.ux.regress()
                self.assertEqual(checked['value'], initial)

    def test_regress_switch_restore_failure_fails_when_no_primary(self):
        for initial in (False, True):
            with self.subTest(initial=initial):
                with self.assertRaisesRegex(RuntimeError, 'settings reopen failed'):
                    self.run_regress(initial, fail_restore=True)

    def test_restore_normal_session_leaves_private_and_checks_cold_start(self):
        ux = self.ux
        private = {'active': True}
        menu_root = Mock()
        with patch.object(ux, 'adb'), patch.object(ux, 'launch'), \
                patch.object(ux, 'tap_resource'), patch.object(ux, 'expect_menu', return_value=menu_root), \
                patch.object(ux, 'close_menu'), patch.object(ux, 'time', SimpleClock()), \
                patch.object(ux, 'match', side_effect=lambda root, label: object()
                             if (label in ux.resource_labels('menu_incognito_exit_short')) == private['active']
                             and label in (ux.resource_labels('menu_incognito_exit_short')
                                           | ux.resource_labels('menu_incognito_short')) else None), \
                patch.object(ux, 'menu_item', side_effect=lambda label: private.update(active=False)):
            ux.restore_normal_session('com.purebrowser.debug')
        self.assertFalse(private['active'])

        with patch.object(ux, 'adb'), patch.object(ux, 'launch'), \
                patch.object(ux, 'tap_resource'), patch.object(ux, 'expect_menu', return_value=menu_root), \
                patch.object(ux, 'close_menu'), patch.object(ux, 'match', return_value=None):
            # Normal entry row is also missing: positive confirmation must fail.
            with self.assertRaisesRegex(AssertionError, 'normal browsing'):
                ux.restore_normal_session('com.purebrowser.debug')


class SimpleClock:
    def sleep(self, _seconds):
        return None


class VirtualClock:
    def __init__(self):
        self.now = 100.0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += max(seconds, 0.001)


class PasswordIsolationT08Tests(NoRealAdbMixin, unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.stdout = io.StringIO()
        self.stack.enter_context(redirect_stdout(self.stdout))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load('regressions/password-isolation-regression.py', 'password_t08_test')
        self.real_ux = load('tools/emulator-ux.py', 'password_t08_real_ux')

    def ux_for_tree(self, tree, nodes_calls=None):
        return types.SimpleNamespace(
            nodes=lambda: (tree, ''),
            visible=self.real_ux.visible,
            resource_labels=self.real_ux.resource_labels,
        )

    def test_dialog_open_matches_all_three_locales_for_both_resources(self):
        for folder in ('values', 'values-zh', 'values-b+zh+Hant'):
            strings = self.real_ux.resource_strings(folder)
            for key in ('password_fill', 'password_confirm_fill'):
                with self.subTest(folder=folder, key=key):
                    root = ET.fromstring('<hierarchy><node text="%s" bounds="[0,0][300,80]"/></hierarchy>'
                                         % strings[key])
                    self.assertTrue(self.module.dialog_open(self.ux_for_tree(root), timeout=0))

    def test_dialog_open_ignores_hidden_nodes_and_fixture_fixed_text(self):
        hidden = ET.fromstring(
            '<hierarchy><node text="Fill password" visible-to-user="false" bounds="[0,0][300,80]"/>'
            '</hierarchy>')
        self.assertFalse(self.module.dialog_open(self.ux_for_tree(hidden), timeout=0))
        fixture = xml_tree('Password lab', 'Username', 'Password', 'Confirm password', 'Sign in',
                           'Inspect form', 'Password only / password matches / input events 1')
        self.assertFalse(self.module.dialog_open(self.ux_for_tree(fixture), timeout=0))

    def run_main_branch(self, folder, direct_branch):
        strings = self.real_ux.resource_strings(folder)
        module = self.module
        en = self.real_ux._translations[0]
        port = 18978
        host = '127.0.0.1'
        state = {'url': '', 'user': '', 'pass': '', 'events': 0, 'result': '', 'dialog': None,
                 'origin': None, 'page_texts': [], 'focus': None, 'device_root': False, 'cert': False,
                 'reverse': set()}
        command_lines = []

        def adb(*args, **kwargs):
            command_lines.append(args)
            if args[:2] == ('shell', 'getprop') and args[2] == 'ro.kernel.qemu':
                return '1'
            if args[:2] == ('shell', 'getprop') and args[2] == 'ro.build.version.sdk':
                return '37'
            if args[:2] == ('shell', 'getprop') and args[2] == 'ro.product.model':
                return 'Emulator'
            if args == ('shell', 'id'):
                return 'uid=0(root)' if state['device_root'] else 'uid=2000(shell)'
            if args[0] == 'root':
                state['device_root'] = True
                return 'restarting adbd as root'
            if args[0] == 'unroot':
                state['device_root'] = False
                return 'restarting adbd as non root'
            if args[0] in ('wait-for-device',):
                return ''
            if args[:2] == ('reverse', '--list'):
                return '\n'.join('host tcp:%d tcp:%d' % (p, p) for p in sorted(state['reverse']))
            if args[:2] == ('reverse', '--no-rebind'):
                state['reverse'].add(int(args[2].split(':')[1]))
                return ''
            if args[:2] == ('reverse', '--remove'):
                state['reverse'].discard(int(args[2].split(':')[1]))
                return ''
            if args[:2] == ('shell', 'sh'):
                return 'present' if state['cert'] else 'absent'
            if args[0] == 'push':
                state['cert'] = True
                return '1 file pushed'
            if args[:2] == ('shell', 'rm'):
                state['cert'] = False
                return ''
            if args[:3] == ('shell', 'pm', 'list'):
                return 'package:com.purebrowser.debug.test'
            if args[:3] == ('shell', 'am', 'instrument'):
                return ('frameReplies=true' if direct_branch else 'frameReplies=false') + ' webview=1.0'
            if args[:2] == ('shell', 'dumpsys'):
                return ''
            if args[:3] == ('shell', 'pm', 'path'):
                return 'package:/data/app/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return 'abc /data/app/base.apk'
            return ''

        def snapshot_nodes():
            parts = []
            for text in state['page_texts']:
                parts.append('<node text="%s" bounds="[0,0][300,80]"/>' % text)
            for field in ('user', 'pass'):
                parts.append('<node class="android.widget.EditText" resource-id="%s" text="" '
                             'bounds="[0,0][300,80]"/>' % field)
            if state['result']:
                parts.append('<node text="%s" bounds="[0,0][300,80]"/>' % state['result'])
            if state['dialog']:
                parts.append('<node text="%s" bounds="[0,0][300,80]"/>' % state['dialog'])
                if state['origin']:
                    parts.append('<node text="%s" bounds="[0,0][300,80]"/>' % state['origin'])
                parts.append('<node text="iso-user" bounds="[0,0][300,80]"/>')
            raw = '<hierarchy>%s</hierarchy>' % ''.join(parts)
            return ET.fromstring(raw), raw

        def launch(url=None):
            url = url or ''
            state['url'] = url
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
            state.update(user='', **{'pass': ''}, events=0, result='', dialog=None, origin=None)
            mode = query.get('mode', ['login'])[0]
            if mode == 'password':
                state['page_texts'] = ['Password', 'Sign in', 'Inspect form']
            elif mode == 'dynamic':
                state['page_texts'] = ['Show login']
            else:
                state['page_texts'] = ['Username', 'Password', 'Sign in', 'Inspect form']

        def result_fragment():
            user = state['user']
            password = state['pass']
            expected = 'iso-password' if 'expected=iso-password' in state['url'] else 'iso-secret'
            user_part = user if user else 'Password only' if 'mode=password' in state['url'] else ''
            matched = password == expected and bool(password)
            return '%s / %s / input events %d' % (
                user_part, 'password matches' if matched else 'password differs', state['events'])

        def fill_both():
            state.update(user='iso-user', **{'pass': 'iso-secret'}, events=2)

        def tap(label, timeout=None):
            if label == 'Inspect form':
                state['result'] = result_fragment()
            elif label == 'Username':
                if direct_branch:
                    fill_both()
                else:
                    state['dialog'] = strings['password_fill']
                    state['origin'] = 'https://%s:%d' % (host, port)
            elif label == 'Password':
                if 'https://localhost:' in state['url']:
                    state['dialog'] = strings['password_confirm_fill']
                    state['origin'] = 'https://localhost:%d' % port
                elif direct_branch:
                    fill_both()
                else:
                    state['dialog'] = strings['password_fill']
                    state['origin'] = 'https://%s:%d' % (host, port)
            elif label == 'Show login':
                state['page_texts'] = ['Username', 'Password', 'Sign in', 'Inspect form']
            elif label == 'Sign in':
                state['dialog'] = en['password_save_question']
            elif label == en['bookmark_save']:
                state['dialog'] = None
            elif label == en['action_cancel']:
                state['dialog'] = None
            elif label == 'iso-user':
                fill_both()
                state['dialog'] = None
            elif label == en['password_fill']:
                state['pass'] = 'iso-password'
                state['events'] = 1
                state['dialog'] = None
            elif label in ('Username', 'Password'):
                pass

        def tap_node(node):
            state['focus'] = node.get('resource-id')

        def set_text(value):
            if state['focus'] == 'user':
                state['user'] = value
            else:
                state['pass'] = value

        def expect(label, present=True, timeout=None):
            found = self.real_ux.match(snapshot_nodes()[0], label) is not None
            assert found == present, (label, present)

        fake_ux = types.SimpleNamespace(
            ADB=['adb', '-s', 'emulator-5554'], PACKAGE='com.purebrowser.debug', _onboarding_checked=True,
            _translations=self.real_ux._translations, adb=adb, resource_labels=self.real_ux.resource_labels,
            run_cleanup=self.real_ux.run_cleanup, visible=self.real_ux.visible, match=self.real_ux.match,
            launch=launch, nodes=lambda: snapshot_nodes(), tap=tap, tap_node=tap_node, set_text=set_text,
            expect=expect, snapshot=lambda *a, **k: None,
        )
        server = Mock()
        context = Mock()
        context.wrap_socket.return_value = Mock()

        clock = VirtualClock()
        with ExitStack() as stack, tempfile.TemporaryDirectory() as tmp:
            stack.enter_context(patch.object(module, 'ux', fake_ux))
            stack.enter_context(patch.object(module.time, 'sleep', clock.sleep))
            stack.enter_context(patch.object(module.time, 'monotonic', clock.monotonic))
            stack.enter_context(patch.object(module.subprocess, 'run',
                                             return_value=subprocess.CompletedProcess([], 0)))
            stack.enter_context(patch.object(module.subprocess, 'check_output', return_value='abc123\n'))
            stack.enter_context(patch.object(module, 'localhost_ca_certificate',
                                             return_value=nullcontext((Path('ca'), Path('crt'), Path('key')))))
            stack.enter_context(patch.object(module, 'ThreadingHTTPServer', return_value=server))
            stack.enter_context(patch.object(module.threading, 'Thread', return_value=Mock()))
            stack.enter_context(patch.object(module.ssl, 'SSLContext', return_value=context))
            module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                         '--output', tmp, '--port', str(port)])
            report = json.loads((Path(tmp) / 'result.json').read_text(encoding='utf-8'))
        self.assertTrue(report['passed'], report)
        self.assertEqual(report['evidence']['cleanup']['unconfirmed'], [])
        self.assertEqual(report['evidence']['directFill'],
                         {'username': direct_branch, 'password': direct_branch})
        if direct_branch:
            self.assertEqual(report['evidence']['p1']['verdict'], 'passed')
        else:
            self.assertIn('device-untested', report['evidence']['p1']['verdict'])

    def test_main_direct_fill_branch_en_and_zh(self):
        self.run_main_branch('values', True)
        self.run_main_branch('values-zh', True)

    def test_main_confirmation_branch_three_locales(self):
        for folder in ('values', 'values-zh', 'values-b+zh+Hant'):
            with self.subTest(folder=folder):
                self.run_main_branch(folder, False)

    def test_unconfirmed_rotation_exit_fails_report_and_main(self):
        device_root = {'root': False, 'cert': False, 'reverse': set()}

        def adb(*args, **kwargs):
            if args[:2] == ('shell', 'id'):
                return 'uid=0(root)' if device_root['root'] else 'uid=2000(shell)'
            if args[0] == 'root':
                device_root['root'] = True
                return 'restarting as root'
            if args[0] == 'unroot':
                device_root['root'] = False
                return 'restarting as shell'
            if args[:2] == ('reverse', '--list'):
                return ''
            if args[:2] == ('shell', 'sh'):
                return 'present' if device_root['cert'] else 'absent'
            if args[0] == 'push':
                device_root['cert'] = True
            if args[:2] == ('shell', 'rm'):
                device_root['cert'] = False
            # Rotation restore fails silently (settings write ignored, read-back unchanged).
            if args[:3] == ('shell', 'settings', 'get') and args[4] == 'accelerometer_rotation':
                return '0' if 'put_accel' not in device_root else '0'
            return ''

        guard = self.module.ResourceGuard(adb, 8878)
        guard.original_rotation['accelerometer_rotation'] = '1'
        with patch.object(self.module.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)):
            cleanup = guard.cleanup()
        self.assertIn('accelerometer_rotation', cleanup['unconfirmed'])


class FeaturesFilterModeTests(NoRealAdbMixin, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from http.server import ThreadingHTTPServer
        cls.qa = load('fixtures/qa-server.py', 'qa_server_real_for_filter_tests')
        cls.server = ThreadingHTTPServer(('127.0.0.1', 0), cls.qa.Handler)
        cls.port = cls.server.server_address[1]
        cls.base = f'http://127.0.0.1:{cls.port}/'
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=3)

    def setUp(self):
        self.module = load('regressions/features-regression.py', 'features_t03_test')
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.ux = load('tools/emulator-ux.py', 'features_t03_ux')
        self.adb = fake_adb_state(
            night='auto',
            settings={'accelerometer_rotation': '0', 'user_rotation': '3', 'font_scale': '1.4'})
        self.sensor = {'value': '1.0:2.0:9.5'}
        real_adb = self.adb

        def adb(*args):
            if args[:3] == ('emu', 'sensor', 'get'):
                return 'acceleration = ' + self.sensor['value']
            if args[:3] == ('emu', 'sensor', 'set'):
                self.sensor['value'] = args[4]
                return ''
            if args[:2] == ('reverse', '--list'):
                return ''
            if args[:2] == ('reverse', '--no-rebind'):
                return ''
            return real_adb(*args)

        self.ux.adb = adb
        self.ux.ADB = ['adb', '-s', 'emulator-test']
        self.ux.PACKAGE = 'com.purebrowser'
        self.ux.reverse_mapped = Mock(return_value=False)
        self.stack.enter_context(patch.object(self.ux, 'acquire_reverse', return_value=True))

    def make_regression(self, section, tmp):
        with patch.object(self.module.ux, 'ADB', ['adb', '-s', 'emulator-test']):
            test = self.module.Regression('emulator-test', section, Path(tmp))
        test.base = self.base
        test.ux = self.ux
        return test

    def test_read_filter_mode_reads_real_qa_server_modes(self):
        for mode in ('valid', 'updated', 'invalid', 'offline'):
            with self.subTest(mode=mode):
                self.qa.FILTER_MODE = mode
                self.assertEqual(self.module.read_filter_mode(self.base), mode)

    def test_unreadable_filter_mode_does_not_overwrite_qa_server_state(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(self.module, 'ux', self.ux), \
                patch.object(self.module, 'read_filter_mode', return_value=None):
            test = self.make_regression('filters', tmp)
            test.filters = Mock()
            test.filter_mode = Mock()
            with self.assertRaisesRegex(AssertionError, 'FILTER_MODE'):
                test.run()
            test.filters.assert_not_called()
            test.filter_mode.assert_not_called()

    def test_filter_mode_restored_to_entry_offline_after_mid_run_failure(self):
        self.qa.FILTER_MODE = 'offline'
        with tempfile.TemporaryDirectory() as tmp, patch.object(self.module, 'ux', self.ux):
            test = self.make_regression('filters', tmp)
            def scenario():
                self.qa.FILTER_MODE = 'invalid'
                raise RuntimeError('mid-filter scenario exploded')
            test.filters = scenario
            with self.assertRaisesRegex(RuntimeError, 'mid-filter scenario exploded'):
                test.run()
            test.save(str('mid-filter scenario exploded'))
            report = json.loads((Path(tmp) / f'api37-features-filters.json').read_text(encoding='utf-8'))
        self.assertEqual(self.qa.FILTER_MODE, 'offline')
        self.assertFalse(report['passed'])
        self.assertIn('mid-filter scenario exploded', report['error'])
        self.assertEqual(self.adb.state['settings']['accelerometer_rotation'], '0')
        self.assertEqual(self.adb.state['settings']['user_rotation'], '3')
        self.assertEqual(self.adb.state['settings']['font_scale'], '1.4')
        self.assertEqual(self.sensor['value'], '1.0:2.0:9.5')

    def test_filter_mode_restored_to_valid_after_offline_and_success_runs(self):
        self.qa.FILTER_MODE = 'offline'
        for iteration in range(2):
            with self.subTest(iteration=iteration), tempfile.TemporaryDirectory() as tmp, \
                    patch.object(self.module, 'ux', self.ux):
                self.qa.FILTER_MODE = 'invalid' if iteration else 'offline'
                test = self.make_regression('filters', tmp)

                def scenario():
                    for mode in ('invalid', 'offline', 'updated'):
                        test.filter_mode(mode)
                    return None

                test.filters = scenario
                test.run()
                test.save()
                report = json.loads((Path(tmp) / 'api37-features-filters.json').read_text(encoding='utf-8'))
                self.assertTrue(report['passed'], report)
                self.assertEqual(report['cleanupErrors'], [])
                self.assertEqual(report['unconfirmed'], [])
                self.assertEqual(self.qa.FILTER_MODE, 'invalid' if iteration else 'offline')

    def test_filter_restore_failure_raises_and_marks_unconfirmed_without_primary(self):
        self.qa.FILTER_MODE = 'valid'
        with tempfile.TemporaryDirectory() as tmp, patch.object(self.module, 'ux', self.ux):
            test = self.make_regression('filters', tmp)
            test.filters = lambda: None
            real_filter_mode = test.filter_mode

            def flaky_filter_mode(value):
                if value == 'valid':
                    raise RuntimeError('qa-server filter mode POST failed')
                return real_filter_mode(value)

            test.filter_mode = flaky_filter_mode
            with self.assertRaisesRegex(AssertionError, 'cleanup failed or unconfirmed'):
                test.run()
            test.save('none')  # main() would pass str(AssertionError(...)) and mark error
            report = json.loads((Path(tmp) / 'api37-features-filters.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertIn('filter-mode', report['unconfirmed'])
            self.assertEqual([item['step'] for item in report['cleanupErrors']], ['filter-mode'])


class LifecycleMenuT12Tests(NoRealAdbMixin, unittest.TestCase):
    def setUp(self):
        self.module = load('regressions/lifecycle-boundaries-regression.py', 'lifecycle_menu_t12')
        self.ux = load('tools/emulator-ux.py', 'lifecycle_menu_ux')
        self.strings = self.ux.resource_strings('values')

    def tree(self, extra=''):
        parts = []
        for key in ('menu_settings', 'menu_site_adblock'):
            parts.append('<node text="%s" bounds="[0,0][200,60]"/>' % self.strings[key])
        return ET.fromstring('<hierarchy>%s%s</hierarchy>' % (''.join(parts), extra))

    def run_menu(self, root):
        ux = types.SimpleNamespace(
            tap_resource=Mock(), expect_menu=Mock(return_value=root),
            resource_labels=self.ux.resource_labels, match=self.ux.match,
            close_menu=Mock())
        self.module.verify_window_menu_removed(ux)
        ux.tap_resource.assert_called_once_with('cd_menu')
        ux.expect_menu.assert_called_once()
        ux.close_menu.assert_called_once()

    def test_fullscreen_cleanup_restores_and_reads_back_the_original_rotation(self):
        rotation = {'user_rotation': '1', 'accelerometer_rotation': '0'}

        def adb(_shell, _settings, operation, _system, key, *args):
            if operation == 'get':
                return rotation[key]
            if operation == 'put':
                rotation[key] = args[0]

        for key, original in [('user_rotation', '0'), ('accelerometer_rotation', '1')]:
            self.module.restore_rotation(adb, key, original)
            self.assertEqual(original, rotation[key])
        with self.assertRaisesRegex(AssertionError, 'user_rotation'):
            self.module.restore_rotation(Mock(return_value='1'), 'user_rotation', '0')

    def test_menu_sheet_with_positive_rows_and_no_window_row_passes(self):
        self.run_menu(self.tree())

    def test_scrollable_menu_checks_the_footer_and_rejects_removed_entry_after_scroll(self):
        first = xml_tree(self.strings['menu_site_adblock'], extra='<node scrollable="true"/>')
        for removed_entry in (False, True):
            with self.subTest(removed_entry=removed_entry):
                footer = xml_tree(self.strings['menu_settings'], *(['Open other window'] if removed_entry else []))
                ux = types.SimpleNamespace(
                    tap_resource=Mock(), expect_menu=Mock(side_effect=[first, footer]), swipe=Mock(),
                    resource_labels=self.ux.resource_labels, match=self.ux.match, close_menu=Mock())
                with self.assertRaisesRegex(AssertionError, 'Removed window entry') if removed_entry else nullcontext():
                    self.module.verify_window_menu_removed(ux)
                ux.swipe.assert_called_once_with(first, downward=False)
                self.assertEqual(ux.close_menu.called, not removed_entry)

    def test_menu_sheet_missing_fails_before_negative_check(self):
        ux = types.SimpleNamespace(tap_resource=Mock(),
                                   expect_menu=Mock(side_effect=AssertionError('Browser menu sheet is missing')),
                                   close_menu=Mock())
        with self.assertRaisesRegex(AssertionError, 'menu sheet is missing'):
            self.module.verify_window_menu_removed(ux)
        ux.close_menu.assert_not_called()

    def test_open_other_window_present_fails(self):
        with self.assertRaisesRegex(AssertionError, 'Removed window entry'):
            self.run_menu(self.tree('<node text="Open other window" bounds="[0,0][200,60]"/>'))

    def test_missing_positive_row_fails_even_without_window_entry(self):
        root = xml_tree(self.strings['menu_settings'])
        with self.assertRaisesRegex(AssertionError, 'Browser menu row missing'):
            self.run_menu(root)


class ReverseFakeAdb:
    """Stateful fake adb handling reverse table and device settings."""

    def __init__(self, **state):
        self.mapped = set(state.pop('mapped', ()))
        self.state = state
        self.calls = []
        self.fail_remove = set()

    def __call__(self, *args):
        self.calls.append(args)
        if args[:2] == ('reverse', '--list'):
            return '\n'.join('host tcp:%d tcp:%d' % (p, p) for p in sorted(self.mapped))
        if args[:2] == ('reverse', '--no-rebind'):
            self.mapped.add(int(args[2].split(':')[1]))
            return ''
        if args[:2] == ('reverse', '--remove'):
            port = int(args[2].split(':')[1])
            if port in self.fail_remove:
                raise RuntimeError('reverse remove tcp:%d failed' % port)
            self.mapped.discard(port)
            return ''
        return ''


class ScriptResourcesEntryTests(NoRealAdbMixin, unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.module = load('regressions/script-resources-regression.py', 'script_resources_entry_t03')
        self.real_ux = self.module.ux
        self.fake = ReverseFakeAdb()

        def adb(*args):
            result = self.fake(*args)
            if args[:3] == ('shell', 'getprop', 'ro.build.version.sdk'):
                return '37'
            if args[:3] == ('shell', 'pm', 'path'):
                return 'package:/data/app/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return 'abc /data/app/base.apk'
            return result

        for name, value in [('adb', adb), ('open_settings', Mock()), ('tap', Mock()), ('expect', Mock()),
                            ('launch', Mock()), ('swipe', Mock())]:
            self.stack.enter_context(patch.object(self.real_ux, name, value))
        self.nodes_root = ET.fromstring('<hierarchy/>')
        self.stack.enter_context(patch.object(self.real_ux, 'nodes', return_value=(self.nodes_root, '<hierarchy/>')))
        self.stack.enter_context(patch.object(self.real_ux, 'menu_item', Mock()))
        self.stack.enter_context(patch.object(self.real_ux, 'tap_resource', Mock()))
        self.normal_session = self.stack.enter_context(patch.object(self.real_ux, 'restore_normal_session', Mock()))
        self.stack.enter_context(patch.object(self.module.subprocess, 'check_output', return_value=b'png'))

        outer = self

        class FakeRegression:
            fail_on_page = None
            page_count = 0

            def __init__(self, serial, section):
                self.case = 'res-' + str(self.page_count)
                self.apk_hash = 'abc'
                self.checks = []

            def record(self, msg, **kw):
                self.checks.append(msg)

            def page(self, extra=''):
                type(self).page_count += 1
                if type(self).fail_on_page and type(self).page_count == type(self).fail_on_page:
                    raise RuntimeError('private fixture never loaded')

            def wait(self, predicate, timeout=15):
                return {'resourceBytes': 80, 'browserVersion': '1.0'}

            def delete_script(self, name):
                pass

        self.fake_regression = FakeRegression
        self.stack.enter_context(patch.object(module_target(self.module), 'Regression', FakeRegression))

    def run_once(self, out):
        self.module.main(['--serial', 'emulator-test', '--package', 'com.purebrowser.debug',
                          '--output', str(out)])
        return json.loads((out / 'result.json').read_text(encoding='utf-8'))

    def test_two_consecutive_successful_runs_and_preexisting_reverse_preserved(self):
        with tempfile.TemporaryDirectory() as tmp:
            for i in range(2):
                report = self.run_once(Path(tmp) / f'r{i}')
                self.assertTrue(report['passed'], report)
                self.assertEqual(report['cleanupErrors'], [])
                self.assertEqual(report['unconfirmed'], [])
                self.assertEqual(self.fake.mapped, set())
            # A pre-existing mapping on entry is never removed.
            self.fake.mapped.add(8875)
            self.fake.mapped.add(9999)
            report = self.run_once(Path(tmp) / 'r-pre')
            self.assertTrue(report['passed'], report)
            self.assertEqual(self.fake.mapped, {8875, 9999})
        self.assertTrue(self.normal_session.called)

    def test_mid_run_private_failure_preserves_primary_and_restores_normal(self):
        self.fake_regression.fail_on_page = 4
        self.fake_regression.page_count = 0
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(RuntimeError, 'private fixture never loaded'):
                self.run_once(Path(tmp))
            report = json.loads((Path(tmp) / 'result.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertIn('private fixture never loaded', report['error'])
            self.assertEqual(report['cleanupErrors'], [])
            self.assertEqual(self.fake.mapped, set())
            self.assertTrue((Path(tmp) / 'last-screen.png').exists())
            self.assertTrue((Path(tmp) / 'last-screen.xml').exists())
        self.normal_session.assert_called()

    def test_cleanup_failure_with_primary_keeps_primary_exception(self):
        self.fake_regression.fail_on_page = 2
        self.fake_regression.page_count = 0
        self.normal_session.side_effect = RuntimeError('normal cold start failed')
        self.fake.fail_remove.add(8875)
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(RuntimeError, 'private fixture never loaded'):
                self.run_once(Path(tmp))
            report = json.loads((Path(tmp) / 'result.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertEqual(len(report['cleanupErrors']), 2)
            self.assertIn('normal-mode', report['unconfirmed'])
            self.assertIn('reverse tcp:8875', report['unconfirmed'])

    def test_cleanup_failure_without_primary_raises_and_subprocess_exits_nonzero(self):
        out_dir = Path(tempfile.mkdtemp(prefix='t03-resources-exit-'))
        self.addCleanup(__import__('shutil').rmtree, out_dir, True)
        script_path = VALIDATION / 'regressions/script-resources-regression.py'
        code = """
import sys, types
import importlib.util
import xml.etree.ElementTree as ET
spec = importlib.util.spec_from_file_location('sr', %r)
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
ux = m.ux
ux.ADB = ['adb', '-s', 'emulator-test']
def adb(*args):
    if args[:2] == ('reverse', '--list'):
        return ''
    if args[:2] == ('reverse', '--no-rebind'):
        return ''
    if args[:2] == ('reverse', '--remove'):
        return ''
    if args[:3] == ('shell', 'getprop', 'ro.build.version.sdk'):
        return '37'
    if args[:3] == ('shell', 'pm', 'path'):
        return 'package:/data/app/base.apk'
    if args[:2] == ('shell', 'sha256sum'):
        return 'abc /data/app/base.apk'
    return ''
ux.adb = adb
ux.open_settings = lambda *a, **k: None
ux.tap = lambda *a, **k: None
ux.expect = lambda *a, **k: None
ux.menu_item = lambda *a, **k: None
ux.launch = lambda *a, **k: None
ux.swipe = lambda *a, **k: None
ux.nodes = lambda *a, **k: (ET.fromstring('<hierarchy/>'), '<hierarchy/>')
ux.restore_normal_session = lambda pkg=None: (_ for _ in ()).throw(RuntimeError('still private'))
m.subprocess.check_output = lambda *a, **k: b'png'
class R:
    def __init__(self, *a):
        self.case = 'c'; self.apk_hash = 'abc'; self.checks = []
    def record(self, *a, **k): pass
    def page(self, *a): pass
    def wait(self, *a, **k): return {'resourceBytes': 1, 'browserVersion': '1'}
    def delete_script(self, n): pass
m.features.Regression = R
m.main(['--serial', 'emulator-test', '--output', %r])
""" % (str(script_path), str(out_dir))
        completed = subprocess.run([sys.executable, '-c', code], capture_output=True, text=True,
                                   encoding='utf-8', timeout=30)
        self.assertNotEqual(completed.returncode, 0)
        self.assertIn('AssertionError', completed.stderr)
        report = json.loads((out_dir / 'result.json').read_text(encoding='utf-8'))
        self.assertFalse(report['passed'])
        self.assertTrue(report['unconfirmed'])
        self.assertIn('normal-mode', report['unconfirmed'])


def module_target(module):
    return module.features


class OtherScriptCleanupTests(NoRealAdbMixin, unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(redirect_stdout(io.StringIO()))
        self.stack.enter_context(redirect_stderr(io.StringIO()))
        self.ux = load('tools/emulator-ux.py', 'other_scripts_real_ux')
        self.tmp = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))

    def load_script(self, name):
        return load(f'regressions/{name}-regression.py', name.replace('-', '_') + '_other')

    def test_security_cleanup_independent_after_normal_mode_and_reverse_failures(self):
        module = self.load_script('security')
        fake = ReverseFakeAdb(mapped={8877})
        fake.fail_remove.add(8877)
        ux = types.SimpleNamespace(adb=fake, run_cleanup=self.ux.run_cleanup,
                                   reverse_mapped=self.ux.reverse_mapped)
        # reverse_mapped uses ux module global adb; patch it on real ux for verification.
        with patch.object(self.ux, 'adb', fake):
            ux.restore_normal_session = Mock(side_effect=RuntimeError('still private'))
            server = Mock()
            errors, unconfirmed = module.cleanup_run(ux, 'com.purebrowser', server, True, 8877)
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        self.assertEqual({item['step'] for item in errors}, {'normal-cold-start', 'reverse'})
        self.assertIn('normal-mode', unconfirmed)
        self.assertIn('reverse tcp:8877', unconfirmed)

    def test_async_cleanup_independent_when_exit_incognito_fails(self):
        module = self.load_script('async-page-ownership')
        fake = ReverseFakeAdb(mapped={19001})
        ux = types.SimpleNamespace(adb=fake, run_cleanup=self.ux.run_cleanup,
                                   reverse_mapped=lambda port: port in fake.mapped,
                                   restore_normal_session=Mock(side_effect=RuntimeError('exit private failed')),
                                   menu_item=Mock(), expect=Mock(), tap=Mock(),
                                   download_row_action=self.ux.download_row_action,
                                   resource_labels=self.ux.resource_labels, match=self.ux.match,
                                   nodes=Mock(return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')))
        remove_script = Mock()
        server = Mock()
        errors, unconfirmed = module.cleanup_run(
            ux, 'com.purebrowser', 19001, 'async-owner-t03.txt', server, True, remove_script, True, True, 'Async script')
        remove_script.assert_called_once()
        server.shutdown.assert_called_once()
        server.server_close.assert_called_once()
        self.assertEqual([item['step'] for item in errors], ['normal-cold-start'])
        self.assertEqual(unconfirmed, ['normal-mode'])
        self.assertIn(('shell', 'rm', '-f', '/sdcard/Download/async-owner-t03.txt'), fake.calls)
        self.assertIn(('reverse', '--remove', 'tcp:19001'), fake.calls)
        self.assertIn(('shell', 'input', 'keyevent', '4'), fake.calls)
        self.assertNotIn(19001, fake.mapped)

        # Pre-existing reverse is never removed.
        fake.calls.clear()
        module.cleanup_run(ux, 'com.purebrowser', 19001, 'async-owner-t03.txt', Mock(), False, Mock(), False)
        self.assertFalse(any(call[:2] == ('reverse', '--remove') for call in fake.calls))

    def test_compact_ui_main_two_runs_non_default_and_mid_failure_preserves_primary(self):
        module = self.load_script('compact-ui')
        settings = {'accelerometer_rotation': '0', 'user_rotation': '2', 'font_scale': '1.3'}
        sensor = {'value': '0.5:9.8:0.0'}
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:3] == ('emu', 'sensor', 'get'):
                return 'acceleration = ' + sensor['value']
            if args[:3] == ('emu', 'sensor', 'set'):
                sensor['value'] = args[4]
                return ''
            if args[:3] == ('shell', 'settings', 'get'):
                return settings.get(args[4], 'null')
            if args[:3] == ('shell', 'settings', 'put'):
                settings[args[4]] = args[5]
                return ''
            if args[:3] == ('shell', 'settings', 'delete'):
                settings[args[4]] = 'null'
                return ''
            if args[:3] == ('shell', 'pm', 'path'):
                return 'package:/data/app/base.apk'
            if args[:2] == ('shell', 'sha256sum'):
                return 'abc /data/app/base.apk'
            if args[1:4] == ('cmd', 'locale', 'get-app-locales'):
                return 'App locales: [zh-TW]'
            if args[:2] == ('shell', 'wm'):
                if args[2] == 'size' and len(args) == 3:
                    return 'Physical size: 1080x2400\nOverride size: 900x1600'
                if args[2] == 'density' and len(args) == 3:
                    return 'Physical density: 480\nOverride density: 440'
            return ''

        ux = types.SimpleNamespace(adb=adb, ADB=['adb', '-s', 'emulator-test'], PACKAGE='com.purebrowser',
                                   run_cleanup=self.ux.run_cleanup,
                                   acquire_reverse=Mock(return_value=False),
                                   reverse_mapped=lambda port: False)
        with ExitStack() as stack, tempfile.TemporaryDirectory() as tmp:
            stack.enter_context(patch.object(module, 'ux', ux))
            stack.enter_context(patch.object(module.video, 'sensor_value',
                                             lambda out: out.partition('=')[2].strip() or None))
            stack.enter_context(patch.object(module, 'check_downloads'))
            player = stack.enter_context(patch.object(module, 'check_player'))
            for i in range(2):
                out = Path(tmp) / f'run-{i}'
                module.main(['--serial', 'emulator-test', '--package', 'com.purebrowser.debug',
                             '--output', str(out), '--section', 'player'])
                report = json.loads((out / 'result.json').read_text(encoding='utf-8'))
                self.assertTrue(report['passed'], report)
                self.assertEqual(settings, {'accelerometer_rotation': '0', 'user_rotation': '2', 'font_scale': '1.3'})
                self.assertEqual(sensor['value'], '0.5:9.8:0.0')
            player.side_effect = RuntimeError('title wrapped at 320dp')
            out = Path(tmp) / 'run-fail'
            with self.assertRaisesRegex(RuntimeError, 'title wrapped at 320dp'):
                module.main(['--serial', 'emulator-test', '--package', 'com.purebrowser.debug',
                             '--output', str(out), '--section', 'player'])
            report = json.loads((out / 'result.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertIn('title wrapped at 320dp', report['error'])
            self.assertEqual(settings['user_rotation'], '2')

    def test_download_opening_cleanup_restores_non_default_values_and_only_own_downloads(self):
        module = self.load_script('download-opening')
        state = {'appop': 'allow', 'notifications': False, 'night': 'no', 'settings': {}}
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:3] == ('shell', 'appops', 'set'):
                state['appop'] = args[5]
                return ''
            if args[:3] == ('shell', 'appops', 'get'):
                return state['appop']
            if args[:3] == ('shell', 'pm', 'grant'):
                state['notifications'] = True
                return ''
            if args[:3] == ('shell', 'pm', 'revoke'):
                state['notifications'] = False
                return ''
            if args[:2] == ('shell', 'pm') and args[2] == 'dump':
                return 'android.permission.POST_NOTIFICATIONS: granted=' + str(state['notifications']).lower()
            if args[:3] == ('shell', 'cmd', 'uimode') and len(args) == 5:
                state['night'] = args[4]
                return ''
            if args[:3] == ('shell', 'cmd', 'uimode'):
                return 'Night mode: ' + state['night']
            return ''

        ux = types.SimpleNamespace(adb=adb, PACKAGE='com.purebrowser', run_cleanup=self.ux.run_cleanup,
                                   resource_labels=self.ux.resource_labels, launch=Mock(),
                                   menu_item=Mock(), expect=Mock(), tap=Mock(),
                                   download_row_action=lambda action, name: action + ':' + name,
                                   nodes=Mock(return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')),
                                   match=lambda root, label: None,
                                   reverse_mapped=lambda port: False)
        labels = self.ux.resource_labels('toolbar_bottom') and self.ux.resource_strings('values')
        created = {'pure-open-t03abc-image.png', 'pure-open-t03abc-cold-image.png'}
        original = {'appop': 'deny', 'notifications': True, 'night': 'yes', 'bottom': True}
        with patch.object(module.address_chrome, 'restore_toolbar_bottom') as toolbar:
            errors, unconfirmed = module.cleanup_run(ux, 34, original, created, True, labels)
        self.assertEqual(errors, [])
        self.assertEqual(unconfirmed, [])
        self.assertEqual(state['appop'], 'deny')
        self.assertTrue(state['notifications'])
        self.assertEqual(state['night'], 'yes')
        toolbar.assert_called_once_with(ux, labels, True)
        rm_files = [c[-1] for c in calls if c[:3] == ('shell', 'rm', '-f')]
        self.assertEqual(set(rm_files), {'/sdcard/Download/' + n for n in created})

    def test_download_opening_first_step_fails_and_record_failures_reported_unconfirmed(self):
        module = self.load_script('download-opening')
        calls = []
        def adb(*args):
            calls.append(args)
            if args == ('shell', 'am', 'force-stop', 'com.purebrowser'):
                raise RuntimeError('force-stop failed')
            if args[:3] == ('shell', 'appops', 'set'):
                raise RuntimeError('appops restore failed')
            return ''
        ux = types.SimpleNamespace(adb=adb, PACKAGE='com.purebrowser', run_cleanup=self.ux.run_cleanup,
                                   resource_labels=self.ux.resource_labels, launch=Mock(),
                                   menu_item=Mock(side_effect=RuntimeError('menu missing')), expect=Mock(),
                                   tap=Mock(), download_row_action=lambda a, n: n,
                                   nodes=Mock(return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')),
                                   match=lambda r, l: object(), reverse_mapped=lambda p: False)
        with patch.object(module.address_chrome, 'restore_toolbar_bottom'):
            errors, unconfirmed = module.cleanup_run(
                ux, 33, {'appop': 'deny', 'notifications': True, 'night': 'auto', 'bottom': False},
                {'only-one.bin'}, True, {'toolbar_bottom': 'Bottom'})
        steps = [item['step'] for item in errors]
        self.assertEqual(steps, ['force-stop', 'appop-install', 'download-records'])
        self.assertIn(('shell', 'rm', '-f', '/sdcard/Download/only-one.bin'), calls)
        self.assertIn('appop-install', unconfirmed)
        self.assertIn('download-record:only-one.bin', unconfirmed)

    def test_address_chrome_toolbar_bottom_restored_to_non_default_true(self):
        module = self.load_script('address-chrome')
        current = {'bottom': False}
        labels = {'settings_appearance_operation': '外观', 'toolbar_position': '位置',
                  'toolbar_bottom': '底部', 'toolbar_top': '顶部'}

        def open_settings(_category=None):
            return None

        def tap(label):
            if label == '底部':
                current['bottom'] = True
            elif label == '顶部':
                current['bottom'] = False

        tree_root = ET.fromstring('<hierarchy><node checkable="true" text="底部"/></hierarchy>')

        def match(root, label):
            if label == '底部':
                node = next(root.iter('node'))
                node.set('checked', 'true' if current['bottom'] else 'false')
                return node
            return None

        ux = types.SimpleNamespace(adb=Mock(), launch=Mock(), open_settings=open_settings, tap=tap,
                                   PACKAGE='com.purebrowser',
                                   match=match, nodes=lambda: (tree_root, ''))
        module.restore_toolbar_bottom(ux, labels, True)
        self.assertTrue(current['bottom'])

    def test_video_seek_cleanup_verifies_fullscreen_exit_and_reports_unconfirmed(self):
        module = self.load_script('video-seek')
        state = {'fullscreen': True}
        settings = {'accelerometer_rotation': '0', 'user_rotation': '3'}

        def adb(*args):
            if args[:3] == ('shell', 'input', 'keyevent') and state.get('keyevent_works', True):
                state['fullscreen'] = False
                return ''
            if args[:5] == ('shell', 'settings', 'get', 'system', 'user_rotation'):
                return settings['user_rotation'] if state.get('rotation_ok', True) else '0'
            if args[:3] == ('shell', 'settings', 'put'):
                settings[args[4]] = args[5]
                return ''
            if args[:3] == ('shell', 'settings', 'get'):
                return settings.get(args[4], 'null')
            return ''

        ux = types.SimpleNamespace(adb=adb, run_cleanup=self.ux.run_cleanup,
                                   reverse_mapped=lambda p: False)

        class TestObj:
            def events(self):
                return [{'fullscreen': state['fullscreen']}]
            def wait(self, predicate, timeout=8):
                if not predicate({'fullscreen': state['fullscreen']}):
                    raise AssertionError('fullscreen still active')
                return {'fullscreen': state['fullscreen']}

        # First run: clean exit, values restored.
        errors, unconfirmed = module.cleanup_run(
            ux, {'accelerometer_rotation': '0', 'user_rotation': '3'}, None, False, TestObj())
        self.assertFalse(state['fullscreen'])
        self.assertEqual((errors, unconfirmed), ([], []))

        # Now both fullscreen exit and rotation restore fail verification.
        state.update(fullscreen=True, keyevent_works=False, rotation_ok=False)
        errors, unconfirmed = module.cleanup_run(
            ux, {'accelerometer_rotation': '0', 'user_rotation': '3'}, None, False, TestObj())
        self.assertTrue(errors)
        self.assertIn('fullscreen', unconfirmed)
        self.assertIn('user_rotation', unconfirmed)

        # Missing telemetry is not evidence of a successful return to inline mode.
        state.update(rotation_ok=True)
        for latest in ([], [{}], [{'fullscreen': None}]):
            with self.subTest(latest=latest):
                errors, unconfirmed = module.cleanup_run(
                    ux, settings.copy(), None, False, types.SimpleNamespace(events=lambda: latest))
                self.assertEqual([error['step'] for error in errors], ['exit-fullscreen'])
                self.assertEqual(unconfirmed, ['fullscreen'])

    def test_userscript_services_screenshot_failure_still_deletes_script_and_cleans_rest(self):
        module = self.load_script('userscript-services')
        fake = ReverseFakeAdb()
        ux = types.SimpleNamespace(adb=fake, run_cleanup=self.ux.run_cleanup,
                                   nodes=Mock(return_value=(ET.fromstring('<hierarchy/>'), '<hierarchy/>')),
                                   open_settings=Mock(), reverse_mapped=lambda p: False)
        order = []
        server = Mock()
        server.shutdown.side_effect = lambda: order.append('server-shutdown')
        server.server_close.side_effect = lambda: order.append('server-close')
        r = Mock()
        r.page.side_effect = lambda: order.append('r.page')
        r.delete_script.side_effect = lambda name: order.append('delete-script')
        worker = Mock()
        worker.join.side_effect = lambda timeout=3: order.append('worker-join')

        with patch.object(module.subprocess, 'check_output', side_effect=RuntimeError('screencap failed')):
            errors, unconfirmed = module.cleanup_run(
                ux, 'com.purebrowser', self.tmp, r, server, worker, 19002, True, True, True)
        self.assertEqual([item['step'] for item in errors], ['screenshot'])
        self.assertIn('delete-script', order)
        self.assertIn('server-shutdown', order)
        self.assertIn('server-close', order)
        self.assertIn('worker-join', order)
        self.assertTrue((self.tmp / 'last-screen.xml').exists())
        self.assertFalse(unconfirmed)

    def test_reader_speech_first_cleanup_step_fails_and_restores_all_settings(self):
        module = self.load_script('reader-speech')
        settings = {'font_scale': '1.0', 'airplane_mode_on': '0', 'wifi_on': '1', 'mobile_data': '1'}
        enabled_engines = []
        calls = []

        def adb(*args):
            calls.append(args)
            if args[:4] == ('shell', 'cmd', 'connectivity', 'airplane-mode'):
                settings['airplane_mode_on'] = '1' if args[4] == 'enable' else '0'
            elif args[:3] == ('shell', 'svc', 'wifi'):
                settings['wifi_on'] = '1' if args[3] == 'enable' else '0'
            elif args[:3] == ('shell', 'svc', 'data'):
                settings['mobile_data'] = '1' if args[3] == 'enable' else '0'
            elif args[:3] == ('shell', 'pm', 'enable'):
                enabled_engines.append(args[5])
            elif args[:3] == ('shell', 'settings', 'put'):
                settings[args[4]] = args[5]
            elif args[:3] == ('shell', 'settings', 'get'):
                return settings.get(args[4], 'null')
            return ''

        ux = types.SimpleNamespace(adb=adb, ADB=['adb', '-s', 'emulator-test'],
                                   run_cleanup=self.ux.run_cleanup,
                                   restore_normal_session=Mock(), reverse_mapped=lambda p: False)
        original_write_text = Path.write_text

        def selective_write(path, data, *a, **kw):
            if path.name == 'last-screen.xml':
                raise OSError('disk full on dump')
            return original_write_text(path, data, *a, **kw)

        state = {'disabled_engines': ['tts.one', 'tts.two'], 'original_locale': 'zh-TW',
                 'airplane': '1', 'wifi': '0', 'mobile': '0', 'font': '1.4',
                 'overrides': {'size': '720x1280', 'density': '440'}}
        with patch.object(Path, 'write_text', selective_write), \
                patch.object(module.subprocess, 'check_output', return_value=b'png'):
            errors, unconfirmed = module.cleanup_run(ux, 'com.purebrowser', self.tmp, state, True)
        self.assertEqual([item['step'] for item in errors], ['ui-dump'])
        self.assertEqual(enabled_engines, ['tts.one', 'tts.two'])
        self.assertEqual(settings['font_scale'], '1.4')
        self.assertEqual(settings['airplane_mode_on'], '1')
        self.assertEqual(settings['wifi_on'], '0')
        self.assertIn(('shell', 'cmd', 'locale', 'set-app-locales', 'com.purebrowser', '--locales', 'zh-TW'), calls)
        self.assertIn(('shell', 'wm', 'size', '720x1280'), calls)
        self.assertIn(('shell', 'wm', 'density', '440'), calls)
        self.assertEqual(unconfirmed, [])
        self.assertTrue((self.tmp / 'last-screen.png').exists())

    def test_password_isolation_main_cleanup_unconfirmed_raises_and_writes_passed_false(self):
        module = self.load_script('password-isolation')
        # Exercise main() with an early primary failure plus an unconfirmed cleanup state:
        # primary exception must be raised unchanged and report JSON must mark passed=False.
        fake = ReverseFakeAdb()
        def adb(*args):
            if args[:2] == ('shell', 'getprop'):
                return '1' if args[2] == 'ro.kernel.qemu' else '37'
            if args[:2] == ('shell', 'id'):
                return 'uid=0(root)'
            if args[:3] == ('shell', 'pm', 'list'):
                return ''
            if args[:2] == ('shell', 'sh'):
                return 'absent'
            return fake(*args)
        ux = types.SimpleNamespace(adb=adb, ADB=['adb', '-s', 'emulator-5554'], PACKAGE='com.purebrowser.debug',
                                   _onboarding_checked=False, _translations=self.ux._translations,
                                   run_cleanup=self.ux.run_cleanup, snapshot=Mock(),
                                   launch=Mock(side_effect=RuntimeError('early scenario stop')))
        with patch.object(module, 'ux', ux), patch.object(module.time, 'sleep'), \
                patch.object(module, 'ResourceGuard') as guard_cls:
            guard = Mock()
            guard.original_root = True
            guard.certificate_exists.return_value = False
            guard.acquire_reverse.return_value = False
            guard.cleanup.return_value = {
                'errors': [{'step': 'reverse', 'error': 'boom'}], 'post': {}, 'unconfirmed': ['reverse tcp:8878']}
            guard_cls.return_value = guard
            out = self.tmp / 'pw-main'
            with self.assertRaisesRegex(RuntimeError, 'early scenario stop'):
                module.main(['--serial', 'emulator-5554', '--package', 'com.purebrowser.debug',
                             '--output', str(out)])
            report = json.loads((out / 'result.json').read_text(encoding='utf-8'))
            self.assertFalse(report['passed'])
            self.assertEqual(report['evidence']['cleanup']['unconfirmed'], ['reverse tcp:8878'])


if __name__ == '__main__':
    unittest.main()
