#!/usr/bin/env python3
"""Check sheet exit lifecycle, repeated reopen and zero-animation dismissal.

The UI helpers wait for settled states, so these cycles do not claim to reverse a moving sheet.
Real mid-entrance/mid-exit reversal and frame continuity are covered by MotionInstrumentation
(suite motion), which triggers the reversal only after observing an in-flight position and speed.

Requires the app to be installed and the UI probe pushed (validation/tools/setup-ui-probe.py).
"""
import argparse
import importlib.util
import json
import re
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    # Start from the browser itself: the stage is run by the suite registry, which does not
    # promise that the app is foregrounded when it begins.
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch()
    installed = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', installed).split()[0],
              'checks': []}

    def check(name, ok, detail):
        result['checks'].append({'name': name, 'passed': bool(ok), 'detail': detail})
        print(('PASS' if ok else 'FAIL'), name, '|', detail, flush=True)
        return ok

    def sheet_present():
        root, _ = ux.window_nodes()
        node = ux.match(root, 'browser_menu')
        return node is not None and ux.visible(node)

    def open_menu():
        ux.tap_resource('cd_menu')

    def settle(expected, timeout=6):
        """Wait until the sheet's presence stops changing, then report it."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if sheet_present() is expected:
                return True
            time.sleep(0.3)
        return sheet_present() is expected

    def close_menu_if_open():
        if sheet_present():
            ux.close_menu()
            settle(False)

    def window_ids():
        windows = ux.adb('shell', 'dumpsys', 'window', 'windows')
        return set(re.findall(r'Window #\d+ Window\{(\w+) [^}\n]*' + re.escape(ux.PACKAGE)
                              + r'/com\.purebrowser\.MainActivity', windows))

    def wait_picker_closed(picker_windows, parent_windows):
        # The parent retains the selected "Bottom" label. Track the actual picker window,
        # and require its parent to survive, instead of waiting for shared text to disappear.
        deadline = time.monotonic() + 10
        while True:
            current = window_ids()
            assert parent_windows <= current, 'Closing the picker removed its parent window'
            if not picker_windows.intersection(current):
                return
            assert time.monotonic() < deadline, 'Closed picker retained its window'
            time.sleep(.1)

    # These are complete close/reopen cycles. A closing Dialog still owns touch input, so
    # tapping the browser toolbar cannot reopen it mid-exit; the instrumentation drives its host.
    reopened = []
    for attempt in range(3):
        close_menu_if_open()
        open_menu()
        if not settle(True):
            reopened.append(f'attempt {attempt + 1}: sheet never appeared')
        ux.close_menu()
        if not settle(False):
            reopened.append(f'attempt {attempt + 1}: sheet remained after closing')
    check('repeated open and close leaves no stranded sheet', not reopened,
          '; '.join(reopened) if reopened else '3 complete open/close cycles')

    open_menu()
    root = ux.expect_menu()
    usable = ux.match(root, 'browser_menu') is not None and any(
        ux.visible(n) and n.get('text') for n in root.iter('node'))
    check('the reopened sheet has readable content', usable,
          'content present after complete close/reopen cycles' if usable else 'content missing')
    ux.close_menu()
    left = settle(False)
    check('the reopened sheet still closes', left,
          'closed normally' if left else 'sheet refused to close')

    # Independently opened sheets must stay mounted until their own exit completes too.
    # Slow only the exit so a UI hierarchy sample can distinguish a transition from unmounting.
    original_scale = ux.adb('shell', 'settings', 'get', 'global', 'animator_duration_scale')
    try:
        for method in ('header', 'scrim', 'system-back'):
            ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '1')
            ux.menu_item('Settings')
            ux.tap(next(iter(ux.resource_labels('settings_appearance_operation'))))
            baseline_windows = window_ids()
            ux.tap(next(iter(ux.resource_labels('toolbar_position'))))
            ux.expect(next(iter(ux.resource_labels('toolbar_bottom'))))
            time.sleep(.6)
            picker_windows = window_ids() - baseline_windows
            assert len(picker_windows) == 1, 'Picker did not open its own window'
            root, _ = ux.nodes()
            # UI hierarchy acquisition starts a helper VM. Leave enough slowed exit time
            # for that measurement; normal-speed interruption is checked by instrumentation.
            ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '20')
            time.sleep(.2)
            if method == 'header':
                button = next(n for n in root.iter('node') if ux.visible(n)
                              and n.get('content-desc') in ux.resource_labels('cd_back'))
                x1, y1, x2, y2 = ux.bounds(button)
                ux.adb('shell', 'input', 'tap', str((x1+x2)//2), str((y1+y2)//2))
            elif method == 'scrim':
                _, top, right, _ = ux.stable_display_bounds(root)
                ux.adb('shell', 'input', 'tap', str(right//2), str(top+2))
            else:
                ux.adb('shell', 'input', 'keyevent', '4')
            # The last option moves below the screen before the sheet finishes leaving.
            # Check the still-visible header and its separate window, not that clipped row.
            # The parent settings page also has this label, so require the extra window too.
            retained = (ux.match(ux.nodes()[0], next(iter(ux.resource_labels('toolbar_position')))) is not None
                        and picker_windows <= window_ids())
            check('independent sheet animates ' + method, retained,
                  'content remains during slowed exit' if retained else 'content unmounted immediately')
            wait_picker_closed(picker_windows, baseline_windows)
            ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '1')
            # Category -> settings root -> menu; close_menu only handles the final menu.
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.expect('settings_root')
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.expect_menu()
            ux.close_menu()
        ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '0')
        ux.menu_item('Settings')
        ux.tap(next(iter(ux.resource_labels('settings_appearance_operation'))))
        baseline_windows = window_ids()
        ux.tap(next(iter(ux.resource_labels('toolbar_position'))))
        picker_windows = window_ids() - baseline_windows
        assert len(picker_windows) == 1, 'Picker did not open its own window'
        ux.tap_resource('cd_back')
        wait_picker_closed(picker_windows, baseline_windows)
        check('independent sheet closes with animations disabled', True, 'no stranded window')
    finally:
        if original_scale == 'null':
            ux.adb('shell', 'settings', 'delete', 'global', 'animator_duration_scale')
        else:
            ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', original_scale)

    result['passed'] = all(item['passed'] for item in result['checks'])
    (args.output / 'motion-interruption.json').write_text(
        json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
    print('RESULT:', 'PASS' if result['passed'] else 'FAIL', flush=True)
    raise SystemExit(0 if result['passed'] else 1)


if __name__ == '__main__':
    main()
