#!/usr/bin/env python3
"""Actual edge gestures: held progress, cancellation, nested navigation, IME and reduced motion.

Requires the QA server, UI probe and a dedicated API 34+ emulator in gesture navigation.
Bounds and screenshots prove intermediate movement; they do not measure frame smoothness.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import time

spec = importlib.util.spec_from_file_location('ux', Path(__file__).parents[1] / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated QA emulator'
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    assert int(ux.adb('shell', 'getprop', 'ro.build.version.sdk')) >= 34
    assert ux.adb('shell', 'settings', 'get', 'secure', 'navigation_mode') == '2'
    args.output.mkdir(parents=True, exist_ok=True)
    labels = ux.resource_strings('values')
    original_locale = ux.adb('shell', 'cmd', 'locale', 'get-app-locales', args.package).split('[')[1].split(']')[0]
    original_scale = ux.adb('shell', 'settings', 'get', 'global', 'animator_duration_scale')
    width, height = map(int, ux.adb('shell', 'wm', 'size').split()[-1].split('x'))
    density = int(re.findall(r'\d+', ux.adb('shell', 'wm', 'density'))[-1]) / 160
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0],
              'checks': [], 'gestureBounds': []}

    def record(name):
        report['checks'].append(name); print('PASS', name, flush=True)

    def snapshot(name):
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))
        (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')

    def bounds(key):
        node = ux.match(ux.nodes()[0], labels.get(key, key))
        assert node is not None, 'Missing ' + key
        return ux.bounds(node)

    def back():
        ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.6)

    def motion(kind, x):
        ux.adb('shell', 'input', 'motionevent', kind, str(round(x)), str(round(height * .46)))

    def gesture(key, name, *, cancel, axis=0, right=False, moving=True):
        time.sleep(.5)  # Wait for the established entry/return transition before taking over.
        before = bounds(key)
        start = width - 1 if right else 1
        sign = -1 if right else 1
        motion('DOWN', start)
        try:
            for fraction in (.03, .07, .13, .22, .35):
                motion('MOVE', start + sign * width * fraction); time.sleep(.06)
            time.sleep(.2)
            during = bounds(key)
            delta = during[axis] - before[axis]
            report['gestureBounds'].append({'name': name, 'before': before, 'held': during, 'axis': axis,
                                           'cancelled': cancel, 'expectedMovement': moving})
            assert delta >= 3 * density if moving else abs(delta) <= 1, (name, before, during)
            snapshot(name + '-held')
        finally:
            motion('CANCEL' if cancel else 'UP', start + sign * width * .35)
        time.sleep(.8)
        if cancel:
            after = bounds(key)
            assert all(abs(a - b) <= 1 for a, b in zip(before, after)), (name, before, after)
        record(name)

    def settings():
        ux.menu_item(labels['menu_settings']); ux.expect('settings_root')

    try:
        ux.adb('reverse', 'tcp:8875', 'tcp:8875')
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', 'en')
        ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '1')
        ux.launch(); settings()
        gesture('menu_settings', 'settings-cancel-left', cancel=True)
        ux.tap(labels['settings_appearance_operation']); ux.expect('settings_detail')
        gesture('settings_appearance_operation', 'category-cancel-right', cancel=True, right=True)
        gesture('settings_appearance_operation', 'category-commit', cancel=False)
        ux.expect('settings_root')
        ux.tap('Passwords')
        if ux.match(ux.nodes()[0], labels['password_master_intro']) is not None:
            ux.tap('Skip')
        ux.expect(labels['password_search'])
        gesture('Passwords', 'passwords-cancel', cancel=True)
        gesture('Passwords', 'passwords-return-to-settings', cancel=False)
        ux.expect('settings_root')
        # Return through the same category twice; its previous gesture must not retain ownership.
        for _ in range(2):
            ux.tap(labels['settings_appearance_operation']); ux.expect('settings_detail')
            back(); ux.expect('settings_root')
        record('repeated local category returns keep the window usable')
        ux.tap(labels['settings_search']); time.sleep(.8)
        assert 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method')
        gesture('menu_settings', 'ime-priority', cancel=False, moving=False)
        ux.expect('settings_root')
        assert 'mInputShown=true' not in ux.adb('shell', 'dumpsys', 'input_method')
        gesture('menu_settings', 'settings-return-to-menu', cancel=False)
        ux.expect_menu()
        ux.tap(labels['menu_more_tools']); ux.expect(labels['menu_more_tools'])
        gesture('menu_more_tools', 'more-tools-cancel', cancel=True)
        ux.tap(labels['script_title']); ux.expect(labels['script_empty'])
        gesture('script_title', 'user-scripts-cancel', cancel=True)
        gesture('script_title', 'user-scripts-return-to-more-tools', cancel=False)
        ux.expect(labels['menu_more_tools'])
        gesture('menu_more_tools', 'more-tools-return-to-menu', cancel=False)
        ux.expect_menu(); back()
        # Reading owns an independent window; cancelling must retain it and its source page.
        ux.launch('http://127.0.0.1:8875/reader-fixture.html')
        ux.expect('Reader fixture'); ux.menu_item(labels['reader_mode']); ux.expect(labels['speech_title'])
        gesture('reader_mode', 'reader-cancel', cancel=True, axis=1)
        gesture('reader_mode', 'reader-commit-right', cancel=False, axis=1, right=True)
        ux.expect(labels['speech_title'], present=False)
        ux.expect('Reader fixture')
        record('reader returns to its source page only after commit')
        ux.menu_item(labels['bookmarks_title'])
        folder = 'Back-gesture-' + str(int(time.time()))
        ux.tap(labels['bookmarks_transfer']); ux.tap(labels['bookmarks_new_folder'])
        ux.tap(labels['bookmarks_folder_name']); ux.adb('shell', 'input', 'text', folder)
        ux.tap(labels['bookmark_save']); ux.expect(folder)
        ux.tap(folder); ux.expect(labels['bookmarks_empty'])
        gesture('bookmarks_title', 'bookmark-folder-cancel', cancel=True)
        ux.expect(labels['bookmarks_empty'])
        gesture('bookmarks_title', 'bookmark-folder-return', cancel=False)
        ux.expect(folder)
        x1, y1, x2, y2 = bounds(folder)
        x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
        ux.adb('shell', 'input', 'swipe', x, y, x, y, '700')
        ux.expect(labels['library_select_all'])
        gesture('bookmarks_title', 'bookmark-selection-cancel', cancel=True, moving=False)
        ux.expect(labels['library_select_all'])
        gesture('bookmarks_title', 'bookmark-selection-return', cancel=False, moving=False)
        ux.expect(labels['library_select_all'], present=False); ux.expect(folder)
        back(); ux.expect_menu(); back()
        # With system animation disabled, Back still commits but does not move the page.
        ux.adb('shell', 'settings', 'put', 'global', 'animator_duration_scale', '0')
        ux.adb('shell', 'am', 'force-stop', args.package); ux.launch(); settings()
        gesture('menu_settings', 'disabled-animation-cancel', cancel=True, moving=False)
        gesture('menu_settings', 'disabled-animation-commit', cancel=False, moving=False)
        ux.expect_menu(); back()
        report['passed'] = True
    except Exception:
        snapshot('failure')
        raise
    finally:
        ux.adb('shell', 'settings', *(['delete', 'global', 'animator_duration_scale'] if original_scale == 'null'
            else ['put', 'global', 'animator_duration_scale', original_scale]))
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package,
               *(['--locales', original_locale] if original_locale else []))
        ux.adb('shell', 'am', 'force-stop', args.package)
        (args.output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__': main()
