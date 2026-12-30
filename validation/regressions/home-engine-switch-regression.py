#!/usr/bin/env python3
"""Home search-engine badge click-to-switch regression (narrow, 200% font, landscape, dark mode).

Uses UIAutomator labels and persists verification through search_engines SharedPreferences.
Clears the Debug app's data before and after testing on a dedicated emulator.
"""
import argparse
import base64
from contextlib import contextmanager
import importlib.util
import json
from pathlib import Path
import re
import struct
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'validation/tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)

checks = []


def record(name):
    checks.append(name)
    print('PASS:', name, flush=True)


def badge_cds(engine_labels):
    if isinstance(engine_labels, str):
        engine_labels = [engine_labels]
    templates = ux.resource_labels('home_switch_search_engine')
    return {t.replace('%1$s', label) for t in templates for label in engine_labels}


def find_badge(root, engine_labels):
    cds = badge_cds(engine_labels)
    for n in root.iter('node'):
        if n.get('content-desc') in cds and n.get('resource-id') == 'home_engine_switch':
            return n
    for n in root.iter('node'):
        if n.get('content-desc') in cds:
            return n
    return None


def current_engine_id(pkg):
    raw = ux.adb('shell', 'run-as', pkg, 'cat', 'shared_prefs/search_engines.xml')
    root = ET.fromstring(raw)
    el = root.find("string[@name='current_engine_id']")
    return el.text if el is not None else None


def wait_badge(pkg, engine_labels, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        n = find_badge(root, engine_labels)
        if n is not None:
            return n
        time.sleep(0.3)
    raise AssertionError('Home engine badge missing for ' + str(engine_labels))


def launch(pkg):
    ux.adb('shell', 'am', 'start', '-W', '-n', f'{pkg}/com.purebrowser.MainActivity')


def tap_menu_option(label_texts, timeout=10):
    wanted = {label_texts} if isinstance(label_texts, str) else set(label_texts)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        node = next((n for n in root.iter('node') if n.get('text') in wanted), None)
        if node is not None:
            ux.tap_node(node)
            return
        time.sleep(0.3)
    raise AssertionError('Menu option missing: ' + str(wanted))


@contextmanager
def display_session():
    def wm_override(key):
        output = ux.adb('shell', 'wm', key)
        match = re.search(rf'(?m)^Override {key}:\s*(\S+)', output)
        if match:
            return match.group(1)
        if f'Physical {key}:' not in output or 'Override' in output:
            raise RuntimeError('Cannot read display ' + key + ': ' + output)
        return 'reset'

    size = wm_override('size')
    density = wm_override('density')
    night = re.search(r'Night mode:\s*(\w+)', ux.adb('shell', 'cmd', 'uimode', 'night'))
    if not night or night[1] not in ('auto', 'yes', 'no', 'custom', 'custom_schedule', 'custom_bedtime'):
        raise RuntimeError('Cannot restore current night mode')
    settings = {key: ux.adb('shell', 'settings', 'get', 'system', key)
                for key in ('font_scale', 'user_rotation', 'accelerometer_rotation')}
    if not all(settings.values()):
        raise RuntimeError('Cannot read current font and rotation settings')

    def restore(key):
        if settings[key] == 'null':
            ux.adb('shell', 'settings', 'delete', 'system', key)
        else:
            ux.adb('shell', 'settings', 'put', 'system', key, settings[key])

    try:
        ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
        yield
    finally:
        ux.finish_cleanup([
            ('wm-size', lambda: ux.adb('shell', 'wm', 'size', size)),
            ('wm-density', lambda: ux.adb('shell', 'wm', 'density', density)),
            ('night', lambda: ux.adb('shell', 'cmd', 'uimode', 'night', night[1])),
            *((key, lambda key=key: restore(key)) for key in settings),
        ])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug', choices=['com.purebrowser.debug'])
    parser.add_argument('--output', default='')
    args = parser.parse_args()
    pkg = args.package
    with ux.debug_app_session(args.serial, pkg) as sdk, display_session():
        out_dir = Path(args.output) if args.output else ROOT / 'validation/results' / f'api{sdk}-home-engine-switch'
        out_dir.mkdir(parents=True, exist_ok=True)
        launch(pkg)
        ux.adb('shell', 'am', 'force-stop', pkg)
        b64 = base64.b64encode(("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                                "<map><boolean name='welcome_seen' value='true' /></map>\n").encode()).decode()
        full = f'/data/data/{pkg}/shared_prefs/onboarding.xml'
        ux.adb('shell', 'run-as', pkg, 'sh', '-c', f'echo {b64} | base64 -d > {full}.tmp && mv {full}.tmp {full}')
        ux.adb('shell', 'wm', 'size', 'reset')
        ux.adb('shell', 'wm', 'density', 'reset')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
        ux.adb('shell', 'cmd', 'uimode', 'night', 'no')
        launch(pkg)
        time.sleep(3.0)

        # 1. Normal portrait: tap badge -> dropdown lists built-in engines -> switch persists.
        # Bing display name is literal "Bing" (SearchEngine.displayName for bing returns name).
        b = wait_badge(pkg, 'Bing')
        ux.tap_node(b)
        time.sleep(1.2)
        tap_menu_option('DuckDuckGo')
        time.sleep(1.0)
        assert current_engine_id(pkg) == 'duckduckgo', current_engine_id(pkg)
        wait_badge(pkg, 'DuckDuckGo')
        ux.snapshot(str(out_dir / 'normal-switch'))
        record('Home badge click opens engine menu and selecting DuckDuckGo updates badge and persists engine id')

        launch(pkg)
        time.sleep(2.0)
        b = wait_badge(pkg, 'DuckDuckGo')
        ux.tap_node(b)
        time.sleep(0.8)
        baidu_labels = ux.resource_labels('ui_baidu')
        metaso_labels = ux.resource_labels('search_metaso')
        for expected in (baidu_labels, ['Google'], ['Bing'], ['DuckDuckGo'], metaso_labels):
            found = any(n.get('text') in expected for n in ux.nodes()[0].iter('node'))
            assert found, f'menu missing built-in engine {expected}'
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.expect('Google', present=False)
        wait_badge(pkg, 'DuckDuckGo')
        record('Engine dropdown lists all built-in engines and dismisses on Back')

        # 2. Narrow 320dp width + 200% font scale.
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
        ux.adb('shell', 'wm', 'density', '320')  # 2x scale
        ux.adb('shell', 'wm', 'size', '640x1280')  # 320dp x 640dp
        ux.adb('shell', 'am', 'force-stop', pkg)
        launch(pkg)
        time.sleep(3.0)
        b = wait_badge(pkg, 'DuckDuckGo')
        x1, y1, x2, y2 = ux.bounds(b)
        screen_w, screen_h = 640, 1280
        assert 0 <= x1 < x2 <= screen_w and y2 <= screen_h and (x2 - x1) > 0, (x1, y1, x2, y2)
        ux.tap_node(b)
        time.sleep(1.0)
        tap_menu_option(baidu_labels)
        time.sleep(1.0)
        assert current_engine_id(pkg) == 'baidu'
        _, png = ux.snapshot(str(out_dir / 'narrow-200pct'))
        assert struct.unpack_from('>II', png, 16) == (640, 1280), 'Narrow display size did not apply'
        record('Narrow 320dp and 200% font: engine badge fits within viewport and switches to Baidu')

        # 3. Landscape short height + dark mode.
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.3')
        ux.adb('shell', 'wm', 'size', '720x1280')
        ux.adb('shell', 'wm', 'density', '320')
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '1')
        ux.adb('shell', 'cmd', 'uimode', 'night', 'yes')
        ux.adb('shell', 'am', 'force-stop', pkg)
        launch(pkg)
        time.sleep(3.0)
        b = wait_badge(pkg, baidu_labels)
        ux.tap_node(b)
        time.sleep(1.0)
        tap_menu_option('Google')
        time.sleep(1.0)
        assert current_engine_id(pkg) == 'google'
        _, png = ux.snapshot(str(out_dir / 'landscape-dark'))
        assert struct.unpack_from('>II', png, 16) == (1280, 720), 'Landscape rotation did not apply'
        record('Landscape dark mode: engine dropdown opens, switches to Google and persists')

    result = {'passed': True, 'checks': checks, 'package': pkg, 'serial': args.serial}
    (out_dir / 'result.json').write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
    print('RESULT_DIR:', out_dir, flush=True)


if __name__ == '__main__':
    main()
