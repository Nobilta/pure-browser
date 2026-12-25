"""Pure-host checks for B32 script validation, restoration and measured geometry."""
import ast
import importlib.util
from pathlib import Path
import types
import unittest
from unittest.mock import Mock
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
DOWNLOAD = ROOT / 'validation/regressions/download-regression.py'
STARTUP = ROOT / 'validation/benchmarks/benchmark-startup.py'
TABS = ROOT / 'validation/benchmarks/benchmark-tabs.py'
ADDRESS = ROOT / 'validation/regressions/address-chrome-regression.py'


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
