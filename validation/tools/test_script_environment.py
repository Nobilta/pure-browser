"""Pure-host checks for B32 script validation, restoration and measured geometry."""
import ast
from contextlib import closing, redirect_stderr
import importlib.util
import io
from pathlib import Path
import sqlite3
import tempfile
import types
import unittest
from unittest.mock import Mock
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
DOWNLOAD = ROOT / 'validation/regressions/download-regression.py'
STARTUP = ROOT / 'validation/benchmarks/benchmark-startup.py'
TABS = ROOT / 'validation/benchmarks/benchmark-tabs.py'
ADDRESS = ROOT / 'validation/regressions/address-chrome-regression.py'
EXTERNAL = ROOT / 'validation/regressions/external-downloader-regression.py'
HOME = ROOT / 'validation/regressions/home-engine-switch-regression.py'
WEBDAV = ROOT / 'validation/regressions/webdav-sync-regression.py'


def load_script(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_function(path, name):
    tree = ast.parse(path.read_text(encoding='utf-8'), filename=str(path))
    definition = next(node for node in tree.body
                      if isinstance(node, ast.FunctionDef) and node.name == name)
    module = types.ModuleType(path.stem + '_function')
    exec(compile(ast.Module(body=[definition], type_ignores=[]), str(path), 'exec'), module.__dict__)
    return getattr(module, name)


DOWNLOAD_VALIDATOR = load_function(DOWNLOAD, 'require_dedicated_emulator')
STARTUP_MODULE = load_script(STARTUP, 'pure_b32_startup_validation')
ADDRESS_MODULE = load_script(ADDRESS, 'pure_b32_address_geometry')


class DeviceValidationTests(unittest.TestCase):
    def test_non_emulator_serial_is_rejected_without_reading_the_device(self):
        for validator in (DOWNLOAD_VALIDATOR, STARTUP_MODULE.require_dedicated_emulator):
            with self.subTest(validator=validator.__module__):
                adb = Mock()
                with self.assertRaisesRegex(AssertionError, 'dedicated emulator'):
                    validator('RZ8-real-device', adb)
                adb.assert_not_called()

    def test_emulator_serial_also_requires_the_qemu_device_property(self):
        for validator in (DOWNLOAD_VALIDATOR, STARTUP_MODULE.require_dedicated_emulator):
            with self.subTest(validator=validator.__module__, qemu='0'):
                adb = Mock(return_value='0')
                with self.assertRaisesRegex(AssertionError, 'dedicated emulator'):
                    validator('emulator-5554', adb)
                adb.assert_called_once_with('shell', 'getprop', 'ro.kernel.qemu')
            with self.subTest(validator=validator.__module__, qemu='1'):
                validator('emulator-5554', Mock(return_value='1\n'))

    def test_download_entry_has_no_device_or_file_write_before_validation(self):
        tree = ast.parse(DOWNLOAD.read_text(encoding='utf-8'))
        validation = next(index for index, statement in enumerate(tree.body)
                          if isinstance(statement, ast.Expr)
                          and isinstance(statement.value, ast.Call)
                          and isinstance(statement.value.func, ast.Name)
                          and statement.value.func.id == 'require_dedicated_emulator')
        for statement in tree.body[:validation]:
            for node in ast.walk(statement):
                if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
                    continue
                self.assertNotEqual(node.func.attr, 'adb', 'Device call precedes emulator validation')
                self.assertNotIn(node.func.attr, ('write_text', 'write_bytes'),
                                 'File write precedes emulator validation')


class DebugSessionTests(unittest.TestCase):
    package = 'com.purebrowser.debug'
    serial = 'emulator-5554'

    def setUp(self):
        self.module = load_script(EXTERNAL, 'pure_external_' + self._testMethodName)
        self.ux = self.module.ux

    def test_rejects_wrong_device_or_package_before_mutating_anything(self):
        self.ux.adb = Mock()
        for serial, package in [('real-phone', self.package), ('emulator-abc', self.package),
                                (self.serial, 'com.purebrowser')]:
            with self.assertRaisesRegex(ValueError, 'dedicated emulator'):
                with self.ux.debug_app_session(serial, package, 8895):
                    self.fail('validation did not reject the device')
        self.ux.adb.assert_not_called()
        for outputs, error in [(['0'], ValueError), (['1', 'not debuggable'], RuntimeError)]:
            self.ux.adb = Mock(side_effect=outputs)
            with self.assertRaises(error):
                with self.ux.debug_app_session(self.serial, self.package, 8895):
                    self.fail('validation did not reject the device')
            self.assertEqual(self.ux.adb.call_count, len(outputs))

    def test_clear_data_and_release_only_the_mapping_created_by_this_run(self):
        for mapped in (True, False):
            with self.subTest(mapped=mapped):
                def adb(*args):
                    return {('shell', 'getprop', 'ro.kernel.qemu'): '1',
                            ('shell', 'run-as', self.package, 'id', '-u'): '10234',
                            ('shell', 'getprop', 'ro.build.version.sdk'): '37',
                            ('reverse', '--list'): 'host tcp:8895 tcp:8895' if mapped else '',
                            ('shell', 'pm', 'clear', self.package): 'Success'}.get(args, '')
                self.ux.adb = Mock(side_effect=adb)
                with self.assertRaisesRegex(AssertionError, 'scenario failed'):
                    with self.ux.debug_app_session(self.serial, self.package, 8895) as sdk:
                        self.assertEqual(sdk, '37')
                        raise AssertionError('scenario failed')
                calls = [item.args for item in self.ux.adb.call_args_list]
                self.assertEqual(calls.count(('shell', 'pm', 'clear', self.package)), 2)
                self.assertEqual(('reverse', '--no-rebind', 'tcp:8895', 'tcp:8895') in calls, not mapped)
                self.assertEqual(('reverse', '--remove', 'tcp:8895') in calls, not mapped)

    def test_chooser_start_before_or_without_the_marker_is_not_evidence(self):
        line = 'ActivityTaskManager: START u0 {act=android.intent.action.CHOOSER}'
        marker = 'PureChooser-123'
        self.assertFalse(self.module.chooser_started(line, marker))
        self.assertFalse(self.module.chooser_started(line + '\n' + marker, marker))
        self.assertTrue(self.module.chooser_started(marker + '\n' + line, marker))

    def test_original_display_overrides_and_missing_settings_are_restored_on_failure(self):
        home = load_script(HOME, 'pure_home_restore')

        def adb(*args):
            if args == ('shell', 'wm', 'size', '900x1600'):
                raise RuntimeError('size restore failed')
            return {('shell', 'wm', 'size'): 'Physical size: 800x1200\nOverride size: 900x1600',
                    ('shell', 'wm', 'density'): 'Physical density: 320\nOverride density: 440',
                    ('shell', 'cmd', 'uimode', 'night'): 'Night mode: auto',
                    ('shell', 'settings', 'get', 'system', 'font_scale'): '1.25',
                    ('shell', 'settings', 'get', 'system', 'user_rotation'): '3',
                    ('shell', 'settings', 'get', 'system', 'accelerometer_rotation'): 'null'}.get(args, '')
        home.ux.adb = Mock(side_effect=adb)
        with redirect_stderr(io.StringIO()) as log, self.assertRaisesRegex(AssertionError, 'scenario failed'):
            with home.display_session():
                raise AssertionError('scenario failed')
        self.assertIn('size restore failed', log.getvalue())
        home.ux.adb.assert_any_call('shell', 'wm', 'density', '440')
        home.ux.adb.assert_any_call('shell', 'cmd', 'uimode', 'night', 'auto')
        home.ux.adb.assert_any_call('shell', 'settings', 'put', 'system', 'font_scale', '1.25')
        home.ux.adb.assert_any_call('shell', 'settings', 'put', 'system', 'user_rotation', '3')
        home.ux.adb.assert_any_call('shell', 'settings', 'delete', 'system', 'accelerometer_rotation')
        with self.assertRaisesRegex(RuntimeError, 'size restore failed'):
            with home.display_session():
                pass

    def test_restore_waits_for_the_dump_containing_a_button(self):
        wait = load_function(WEBDAV, 'wait_until')
        clock = Mock()
        clock.monotonic.side_effect = [0, 0, 1]
        wait.__globals__['time'] = clock
        button = ET.Element('node')
        self.assertEqual(wait(Mock(side_effect=[[], [button]])), [button])
        clock.sleep.assert_called_once()

    def test_cloud_sheet_entry_from_home_and_backup_settings(self):
        open_sheet = load_function(WEBDAV, 'open_cloud_sheet')
        for in_backup in (False, True):
            with self.subTest(in_backup=in_backup):
                ux = Mock()
                ux.nodes.return_value = (ET.Element('hierarchy'), '')
                ux.match.return_value = None
                tap = Mock()
                expect = Mock()
                def find_label(root, key):
                    return ET.Element('node') if in_backup and key == 'settings_export' else None
                open_sheet.__globals__.update(ux=ux, find_by_label=find_label, tap_res=tap, expect_res=expect)
                open_sheet()
                self.assertEqual([c.args[0] for c in tap.call_args_list],
                                 ['cloud_sync_title'] if in_backup else ['settings_backup_restore', 'cloud_sync_title'])
                self.assertEqual(ux.menu_item.call_count, int(not in_backup))
                expect.assert_called_once_with('webdav_server_section')

    def test_cloud_control_below_2280_on_a_tall_display_is_tappable(self):
        tap = load_function(WEBDAV, 'tap_res')
        node = ET.Element('node', clickable='true')
        ux = Mock()
        ux.nodes.return_value = (node, '')
        ux.bounds.return_value = (100, 2400, 300, 2500)
        ux.stable_display_bounds.return_value = (0, 80, 1440, 3120)
        clock = Mock()
        clock.monotonic.return_value = 0
        tap.__globals__.update(ux=ux, time=clock, find_by_label=lambda *args: node, _area=lambda n: 20000)
        tap('cloud_auto')
        ux.adb.assert_called_once_with('shell', 'input', 'tap', '200', '2450')
        ux.swipe.assert_not_called()

    def test_bookmark_snapshot_sees_committed_wal_and_propagates_read_errors(self):
        # Import the SQLite helper alone so host-only checks need no optional crypto package.
        pull = load_function(WEBDAV, 'pull_bookmark_rows')
        pull.__globals__.update(ux=self.ux, Path=Path, sqlite3=sqlite3, tempfile=tempfile)
        with tempfile.TemporaryDirectory() as tmp, closing(sqlite3.connect(Path(tmp) / 'browser.db')) as db:
            db.execute('CREATE TABLE bookmarks(title TEXT, url TEXT)')
            db.execute('PRAGMA journal_mode=WAL')
            db.execute("INSERT INTO bookmarks VALUES ('new', 'https://sync.example/new')")
            db.commit()
            def read(path, prefix):
                self.assertEqual(prefix, ('run-as', self.package))
                return self.ux.DeviceFileSnapshot(True, (Path(tmp) / Path(path).name).read_bytes())
            self.ux.snapshot_device_file = Mock(side_effect=read)
            self.assertEqual(pull(self.package), [('new', 'https://sync.example/new')])
            self.ux.snapshot_device_file.assert_any_call('databases/browser.db-shm', prefix=('run-as', self.package))
            self.ux.snapshot_device_file.side_effect = [read('browser.db', ('run-as', self.package)),
                                                        RuntimeError('WAL read failed')]
            with self.assertRaisesRegex(RuntimeError, 'WAL read failed'):
                pull(self.package)


class FakeDevice:
    def __init__(self, helpers, original, mapped=False):
        self.helpers = helpers
        self.original = original
        self.mapped = mapped
        self.calls = []
        self.pushes = []
        self.fail_snapshot = False
        self.fail_stat = False
        self.fail_reverse_list = False
        self.fail_remove = False
        helpers.adb = self
        helpers.snapshot_device_file = self.snapshot

    def snapshot(self, path, prefix=(), accessible_root=None):
        if self.fail_snapshot:
            raise RuntimeError('preference read failed')
        return self.helpers.DeviceFileSnapshot(self.original is not None, self.original)

    def __call__(self, *args):
        self.calls.append(args)
        if args[:3] == ('shell', 'getprop', 'ro.kernel.qemu'):
            return '1'
        if args[:3] == ('shell', 'id', '-u'):
            return '0'
        if args[:4] == ('shell', 'stat', '-c', '%u:%g'):
            if self.fail_stat:
                raise RuntimeError('stat read failed')
            return '10123:10123'
        if args[:2] == ('reverse', '--list'):
            if self.fail_reverse_list:
                raise RuntimeError('reverse read failed')
            return 'host tcp:8875 tcp:8875' if self.mapped else ''
        if args[:2] == ('reverse', '--no-rebind'):
            self.assert_not_mapped(args)
            self.mapped = True
            return ''
        if args[:2] == ('reverse', '--remove'):
            if self.fail_remove:
                raise RuntimeError('reverse remove failed')
            self.mapped = False
            return ''
        if args[0] == 'push':
            self.pushes.append(Path(args[1]).read_bytes())
            return '1 file pushed'
        return ''

    def assert_not_mapped(self, args):
        if self.mapped:
            raise AssertionError('Attempted to rebind an existing mapping: ' + repr(args))

    def mutations(self):
        shell_writes = {'am', 'mkdir', 'chown', 'chmod', 'restorecon', 'rm', 'settings'}
        return [args for args in self.calls if args[0] == 'push'
                or args[:2] in (('reverse', '--no-rebind'), ('reverse', '--remove'))
                or (args[0] == 'shell' and len(args) > 1 and args[1] in shell_writes)]


class StartupEnvironmentTests(unittest.TestCase):
    ORIGINAL = (b"<map><string name='homepage_mode'>FIXED_URL</string>"
                b"<boolean name='restore_last_session' value='true'/>"
                b"<string name='keep'>original</string></map>")

    def setUp(self):
        self.module = load_script(STARTUP, 'pure_b32_startup_' + self._testMethodName)

    def environment(self, device):
        self.module.require_dedicated_emulator('emulator-5554', device)
        return self.module.StartupEnvironment(self.module.ux, 'com.purebrowser.debug')

    def test_preexisting_reverse_is_preserved_and_original_bytes_are_restored(self):
        device = FakeDevice(self.module.ux, self.ORIGINAL, mapped=True)
        environment = self.environment(device)
        environment.start()
        self.assertFalse(environment.reverse_created)
        self.assertNotIn(('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875'), device.calls)
        fixture = ET.fromstring(device.pushes[0])
        self.assertEqual(fixture.find("string[@name='homepage_mode']").text, 'NAVIGATION')
        self.assertEqual(fixture.find("boolean[@name='restore_last_session']").get('value'), 'false')
        self.assertEqual(fixture.find("string[@name='keep']").text, 'original')
        self.assertEqual(environment.restore(), [])
        self.assertEqual(device.pushes[-1], self.ORIGINAL)
        self.assertTrue(device.mapped)
        self.assertFalse(any(call[:2] == ('reverse', '--remove') for call in device.calls))

    def test_created_reverse_is_removed_and_original_preferences_are_restored(self):
        device = FakeDevice(self.module.ux, self.ORIGINAL)
        environment = self.environment(device)
        environment.start()
        self.assertTrue(environment.reverse_created)
        self.assertTrue(device.mapped)
        self.assertEqual(environment.restore(), [])
        self.assertFalse(device.mapped)
        self.assertEqual(device.pushes[-1], self.ORIGINAL)
        self.assertEqual([call for call in device.calls if call[:2] == ('reverse', '--remove')],
                         [('reverse', '--remove', 'tcp:8875')])

    def test_original_state_read_failures_stop_before_every_write(self):
        for failure in ('snapshot', 'stat', 'reverse'):
            with self.subTest(failure=failure):
                device = FakeDevice(self.module.ux, self.ORIGINAL)
                device.fail_snapshot = failure == 'snapshot'
                device.fail_stat = failure == 'stat'
                device.fail_reverse_list = failure == 'reverse'
                environment = self.environment(device)
                with self.assertRaisesRegex(RuntimeError, 'read failed'):
                    environment.start()
                self.assertEqual(device.mutations(), [])
                self.assertEqual(environment.restore(), [])

    def test_invalid_original_preferences_stop_before_every_write(self):
        device = FakeDevice(self.module.ux, b'')
        environment = self.environment(device)
        with self.assertRaises(ET.ParseError):
            environment.start()
        self.assertEqual(device.mutations(), [])

    def test_reverse_cleanup_failure_does_not_skip_preference_restoration(self):
        device = FakeDevice(self.module.ux, self.ORIGINAL)
        environment = self.environment(device)
        environment.start()
        device.fail_remove = True
        errors = environment.restore()
        self.assertEqual([error['step'] for error in errors], ['reverse'])
        self.assertEqual(device.pushes[-1], self.ORIGINAL)
        self.assertTrue(device.mapped)

    def test_tabs_benchmark_reuses_the_guarded_environment(self):
        tree = ast.parse(TABS.read_text(encoding='utf-8'), filename=str(TABS))
        aliases = {}
        for node in tree.body:
            if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
                value = node.value
                if isinstance(value, ast.Attribute) and isinstance(value.value, ast.Name):
                    aliases[node.targets[0].id] = (value.value.id, value.attr)
        self.assertEqual(aliases.get('StartupEnvironment'), ('benchmark_startup', 'StartupEnvironment'))
        self.assertEqual(aliases.get('require_dedicated_emulator'),
                         ('benchmark_startup', 'require_dedicated_emulator'))
        start_calls = [node for node in ast.walk(tree)
                       if isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
                       and node.func.id == 'require_dedicated_emulator']
        self.assertTrue(start_calls, 'Entry must call require_dedicated_emulator')
        entry_try = next(node for node in tree.body if isinstance(node, ast.Try))
        self.assertTrue(any(isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                            and node.func.attr == 'start' for statement in entry_try.body for node in ast.walk(statement)))
        self.assertTrue(any(isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                            and node.func.attr == 'restore' for handler in entry_try.finalbody for node in ast.walk(handler)))


class AddressGeometryTests(unittest.TestCase):
    def test_geometry_uses_measured_window_pixels_and_current_density(self):
        geometry = ADDRESS_MODULE.address_horizontal_geometry
        self.assertEqual(geometry([0, 0, 1080, 2400], 480), ((54, 1026), (0, 1080)))
        self.assertEqual(geometry([100, 0, 820, 1600], 320), ((136, 784), (100, 820)))
        self.assertEqual(geometry([0, 0, 1200, 2000], 440), ((50, 1150), (0, 1200)))
        self.assertEqual(geometry([0, 0, 400, 800], 200), ((23, 377), (0, 400)))

    def test_window_is_the_field_ancestor_not_the_first_systemui_window(self):
        root = ET.fromstring('''<hierarchy>
          <node package="com.android.systemui" bounds="[0,0][1080,136]"/>
          <node package="com.purebrowser" bounds="[100,200][820,1800]">
            <node><node resource-id="address" bounds="[136,300][500,400]"/></node>
          </node>
        </hierarchy>''')
        field = root.find(".//node[@resource-id='address']")
        self.assertEqual(ADDRESS_MODULE.app_window_bounds(root, field, 'com.purebrowser'),
                         [100, 200, 820, 1800])
        with self.assertRaisesRegex(AssertionError, 'expected app window'):
            ADDRESS_MODULE.app_window_bounds(root, field, 'com.other')

    def test_geometry_rejects_unexpected_window_or_density(self):
        geometry = ADDRESS_MODULE.address_horizontal_geometry
        with self.assertRaisesRegex(AssertionError, 'window bounds'):
            geometry([0, 0], 480)
        with self.assertRaisesRegex(AssertionError, 'density'):
            geometry([0, 0, 1080, 2400], 0)
        with self.assertRaisesRegex(AssertionError, 'too narrow'):
            geometry([0, 0, 100, 2400], 480)


class AddressCleanupTests(unittest.TestCase):
    def test_appop_keeps_recorded_mode_when_android_appends_access_history(self):
        for output, expected in (
            ('REQUEST_INSTALL_PACKAGES: allow; time=+1h12m ago', 'allow'),
            ('REQUEST_INSTALL_PACKAGES: deny; rejectTime=+1s ago', 'deny'),
            ('No operations.\nDefault mode: default', 'default'),
        ):
            ux = types.SimpleNamespace(adb=Mock(return_value=output))
            self.assertEqual(ADDRESS_MODULE.read_appop(ux, 'com.purebrowser'), expected)
        with self.assertRaisesRegex(AssertionError, 'REQUEST_INSTALL_PACKAGES'):
            ADDRESS_MODULE.read_appop(types.SimpleNamespace(adb=Mock(return_value='unavailable')), 'com.purebrowser')

    def test_cleanup_restores_non_default_night_and_appop_after_earlier_step_failure(self):
        module = ADDRESS_MODULE
        state = {'font': '1.3', 'size': '900x1600', 'density': '440', 'night': 'auto', 'appop': 'deny',
                 'notifications': None, 'sdk': 34, 'bottom': None}
        labels = module.ux.resource_strings('values')
        night_value = 'yes'
        calls = []

        def adb(*args):
            calls.append(args)
            if args == ('shell', 'wm', 'size', '900x1600'):
                raise RuntimeError('size restore failed')
            if args == ('shell', 'cmd', 'uimode', 'night', 'auto'):
                nonlocal night_value
                night_value = 'auto'
            if args == ('shell', 'cmd', 'uimode', 'night'):
                return 'Night mode: ' + night_value
            if args[:4] == ('shell', 'appops', 'get'):
                return 'default'
            return ''

        ux = types.SimpleNamespace(PACKAGE='com.purebrowser', ADB=['adb', '-s', 'emulator-5554'], adb=adb,
                                   run_cleanup=module.ux.run_cleanup, reverse_mapped=Mock(return_value=False))
        errors, unconfirmed = module.cleanup_run(ux, labels, state, True, None)
        self.assertEqual([item['step'] for item in errors], ['wm-size'])
        self.assertEqual(night_value, 'auto')
        self.assertIn(('shell', 'appops', 'set', 'com.purebrowser', 'REQUEST_INSTALL_PACKAGES', 'deny'), calls)
        self.assertIn(('reverse', '--remove', 'tcp:8879'), calls)
        # AppOp read-back says 'default' while the entry value was 'deny': unconfirmed must surface it.
        self.assertIn('appop-install', unconfirmed)


if __name__ == '__main__':
    unittest.main()
