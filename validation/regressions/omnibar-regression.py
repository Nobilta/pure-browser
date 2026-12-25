#!/usr/bin/env python3
"""Touch an English QWERTY soft keyboard while address suggestions and editor actions are visible."""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--section', choices=('all', 'home-qr'), default='all')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    installed = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', installed).split()[0], 'checks': []}
    original = {name: ux.adb('shell', 'settings', 'get', 'system', name)
                for name in ('accelerometer_rotation', 'user_rotation')}
    old_ime = ux.adb('shell', 'settings', 'get', 'secure', 'show_ime_with_hard_keyboard')
    camera = 'android.permission.CAMERA'
    camera_state = re.search(r'^\s*android\.permission\.CAMERA: granted=(true|false)\b',
                             ux.adb('shell', 'dumpsys', 'package', args.package), re.MULTILINE)
    assert camera_state, 'Cannot determine the original camera permission'
    granted_for_test = False

    def windows():
        return ux.window_nodes()

    def wait(condition, timeout=12):
        deadline = time.monotonic() + timeout
        while True:
            root, _ = windows()
            value = condition(root)
            if value is not None and value is not False:
                return value
            assert time.monotonic() < deadline, 'Editor/keyboard condition not met'
            time.sleep(.2)

    def editor(root):
        return next((n for n in root.iter('node') if n.get('class') == 'android.widget.EditText'
                     and n.get('focused') == 'true' and ux.visible(n)), None)

    def expect_text(text):
        return wait(lambda root: (n := editor(root)) is not None and n.get('text') == text and n)

    def soft_key(label):
        node = wait(lambda root: next((n for n in root.iter('node') if ux.visible(n)
                    and n.get('clickable') == 'true' and n.get('content-desc', '').lower() == label.lower()
                    and 'inputmethod' in n.get('resource-id', '')), None))
        ux.tap_node(node)

    def set_text(text):
        raw = ux.set_text(text)
        assert 'Text entered' in raw
        expect_text(text)

    def clear():
        node = wait(lambda root: ux.match(root, 'Clear'))
        ux.tap_node(node)
        expect_text('')

    def suggestion(root):
        candidates = []
        for n in root.iter('node'):
            if not ux.visible(n) or n.get('clickable') != 'true':
                continue
            descendants = list(n.iter('node'))
            fill = [child for child in descendants if child.get('content-desc', '').startswith(
                ('Fill address field:', '补全到输入框：', '補全至輸入欄：'))]
            urls = [child.get('text') for child in descendants if child.get('class') == 'android.widget.TextView'
                    and child.get('text', '').startswith('http://127.0.0.1:8875/browser-ux.html')]
            if len(fill) == len(urls) == 1:
                candidates.append((len(descendants), n, fill[0], urls[0]))
        return min(candidates, key=lambda item: item[0])[1:] if candidates else None

    def snapshot(name):
        ux.snapshot(args.output / name, state=windows())

    def record(name):
        result['checks'].append(name)
        print('PASS', name, flush=True)
        (args.output / 'result.json').write_text(json.dumps(result, indent=2), encoding="utf-8")

    def position(bottom):
        ux.open_settings('外观与操作')
        return ux.select_toolbar_position(bottom)

    def home_qr(bottom):
        labels = ux._translations[0]
        ux.expect(labels['omnibar_hint'])
        root, _ = ux.nodes()
        parents = {child: node for node in root.iter() for child in node}

        def action(node):
            while node.get('clickable') != 'true':
                node = parents[node]
            return node

        targets = [node for node in root.iter('node') if ux.visible(node)
                   and node.get('content-desc') in ux.resource_labels('qr_scan')]
        assert len(targets) == 1, 'Homepage must expose a single named QR action'
        search = action(ux.match(root, labels['omnibar_hint']))
        scanner = action(targets[0])
        assert ux.bounds(search)[2] <= ux.bounds(scanner)[0], 'Search and QR targets must be separate'
        snapshot('home-' + ('bottom' if bottom else 'top') + '-qr')
        ux.tap_node(scanner)
        ux.expect(labels['qr_pick_image'])
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.expect(labels['omnibar_hint'])
        assert ux.match(ux.nodes()[0], labels['qr_pick_image']) is None
        record(('bottom' if bottom else 'top') + ': one tap opens the QR scanner, Back restores homepage search')

    old_position = None
    try:
        if camera_state[1] == 'false':
            ux.adb('shell', 'pm', 'grant', args.package, camera)
            granted_for_test = True
        ux.adb('reverse', 'tcp:8875', 'tcp:8875')
        ux.adb('shell', 'settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '1')
        ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
        ux.launch('http://127.0.0.1:8875/browser-ux.html?case=omnibar-setup')
        for bottom in (False, True):
            previous = position(bottom)
            if old_position is None:
                old_position = previous
            label = 'bottom' if bottom else 'top'
            ux.launch('about:blank')
            home_qr(bottom)
            if args.section == 'home-qr':
                continue
            if not bottom:
                hint = '搜索或输入网址'
                ux.expect(hint)
                root, _ = ux.nodes()
                assert not any(n.get('class') == 'android.widget.EditText' for n in root.iter('node'))
                ux.tap(hint)
                expect_text('')
                root, _ = ux.nodes()
                assert not any(n.get('content-desc') in ux.resource_labels('home_quick_links') for n in root.iter('node'))
                soft_key('q')
                expect_text('q')
                assert ux.match(ux.nodes()[0], ux._translations[0]['cd_menu']) is None
                snapshot('home-top-editing')
                ux.adb('shell', 'input', 'keyevent', '4')
                wait(lambda root: not any('inputmethod' in n.get('resource-id', '') and ux.visible(n) for n in root.iter('node')))
                ux.adb('shell', 'input', 'keyevent', '4')
                ux.expect(hint)
                root, _ = ux.nodes()
                assert not any(n.get('class') == 'android.widget.EditText' for n in root.iter('node'))
                snapshot('home-top-restored')
                record('home: central entry opens top editor, hides shortcuts, types with real IME and returns to homepage')

            url = 'http://127.0.0.1:8875/browser-ux.html?case=omnibar-' + label + '-' + str(time.time_ns())
            ux.launch(url)
            ux.expect('Pure UX First Page')
            ux.tap('Edit address')
            expect_text(url)
            for index, letter in enumerate('qwe'):
                soft_key(letter)
                expect_text('qwe'[:index + 1])
            count = len(re.findall(r'Window #\d+ Window\{[^}\n]*' + re.escape(ux.PACKAGE) + r'/com\.purebrowser\.MainActivity',
                                  ux.adb('shell', 'dumpsys', 'window', 'windows')))
            assert count == 1, 'Suggestions created a second application window'
            snapshot(label + '-typing')
            record(label + ': real soft-key taps keep editor focus and commit each character with suggestions visible')
            clear()
            soft_key('a')
            expect_text('a')
            soft_key('Delete')
            expect_text('')
            record(label + ': clear and keyboard deletion keep the same editor active')

            set_text(url)
            row, fill, expected = wait(suggestion)
            ux.tap_node(fill)
            expect_text(expected)
            soft_key('z')
            expect_text(expected + 'z')
            clear()
            set_text(url)
            row, _, expected = wait(suggestion)
            ux.tap_node(row)
            ux.expect('Edit address')
            ux.tap('Edit address')
            expect_text(expected)
            record(label + ': suggestion fill retains the caret; selecting its row navigates and ends editing')

            clear()
            set_text('rotationdraft')
            ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '1')
            time.sleep(1.2)
            expect_text('rotationdraft')
            soft_key('x')
            expect_text('rotationdraftx')
            snapshot(label + '-landscape')
            ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
            time.sleep(1.2)
            expect_text('rotationdraftx')
            record(label + ': rotation with the IME open preserves draft and continued typing')

            target = url + '-go'
            set_text(target)
            soft_key('Go')
            ux.expect('Edit address')
            ux.tap('Edit address')
            expect_text(target)
            clear()
            # Tapping blank page space dismisses editing without navigating the page.
            root, _ = windows()
            overlay = ux.match(root, ux.resource_strings('values')['ui_finish_address_editing'])
            assert overlay is not None and overlay.get('clickable') == 'true', 'Page editing overlay is missing'
            ux.tap_node(overlay)
            ux.expect('Edit address')
            record(label + ': the real IME Go key navigates; an outside page tap cancels editing')
        result['passed'] = True
    except Exception as error:
        result['error'] = repr(error)
        snapshot('failure')
        raise
    finally:
        try:
            if result['passed'] and old_position is not None:
                position(old_position)
                ux.launch('http://127.0.0.1:8875/browser-ux.html?case=omnibar-complete')
            for name, value in original.items():
                ux.adb('shell', 'settings', 'delete' if value == 'null' else 'put', 'system', name,
                       *([] if value == 'null' else [value]))
            ux.adb('shell', 'settings', 'delete' if old_ime == 'null' else 'put', 'secure',
                   'show_ime_with_hard_keyboard', *([] if old_ime == 'null' else [old_ime]))
        finally:
            if granted_for_test:
                ux.adb('shell', 'pm', 'revoke', args.package, camera)
            (args.output / 'result.json').write_text(json.dumps(result, indent=2), encoding="utf-8")


if __name__ == '__main__':
    main()
