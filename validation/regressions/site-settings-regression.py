#!/usr/bin/env python3
"""Site settings rows, UA presets and persisted choices on a dedicated QA emulator."""
import argparse
import base64
import http.server
import importlib.util
import json
from pathlib import Path
import re
import sys
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)


def locale_override(output):
    match = re.search(r'\[([^]]*)\]', output)
    assert match is not None, 'Cannot read per-app locales: ' + output
    return match.group(1).strip()


def density_override(output):
    match = re.search(r'(?m)^Override density:\s*(\d+)\s*$', output)
    if match:
        return match.group(1)
    assert re.search(r'(?m)^Physical density:\s*\d+\s*$', output), 'Cannot read display density: ' + output
    return 'reset'


def run_cleanup(steps):
    errors = []
    for name, step in steps:
        try:
            step()
        except Exception as error:  # noqa: BLE001 - later restorations must still run
            errors.append({'step': name, 'error': repr(error)})
    return errors


def language_density_cleanup(adb, package, locale, density):
    return [
        ('wm-density', lambda: adb('shell', 'wm', 'density', density)),
        ('app-locales', lambda: adb('shell', 'cmd', 'locale', 'set-app-locales', package, '--user', '0',
                                  *(['--locales', locale] if locale else []))),
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated QA emulator'
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    original_labels = ux.resource_strings('values')
    labels = original_labels
    original_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    original_night = ux.adb('shell', 'cmd', 'uimode', 'night').split(':')[-1].strip()
    original_locale = locale_override(ux.adb('shell', 'cmd', 'locale', 'get-app-locales',
                                            args.package, '--user', '0'))
    original_density = density_override(ux.adb('shell', 'wm', 'density'))
    original_bottom = None
    checks = []; observed = []
    installed = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'checks': checks, 'apkSha256': ux.adb('shell', 'sha256sum', installed).split()[0]}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<!doctype html><meta name='viewport' content='width=device-width'><title>Site settings fixture</title><h1>Site settings fixture</h1><script>fetch('/state',{method:'POST',body:JSON.stringify({ua:navigator.userAgent,path:location.pathname})})</script>"
            self.send_response(200); self.send_header('Content-Type', 'text/html'); self.send_header('Cache-Control', 'no-store')
            self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
        def do_POST(self):
            data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            data['header'] = self.headers.get('User-Agent'); data['time'] = time.monotonic()
            observed.append(data); self.send_response(204); self.end_headers()
        def log_message(self, *_): pass

    server = http.server.ThreadingHTTPServer(('127.0.0.1', 8881), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = 'http://127.0.0.1:8881/'

    def visible_rows():
        for direction in (False, True):
            for _ in range(12):
                root, _ = ux.nodes()
                yield [n for n in root.iter('node') if ux.visible(n)]
                ux.swipe(root, direction)
        raise AssertionError('Site setting not reachable')

    def find(predicate):
        return next(n for rows in visible_rows() for n in rows if predicate(n))

    def option(key):
        # A tall button can be partly visible before its label enters the viewport.
        label = labels[key]
        for rows in visible_rows():
            text = next((n for n in rows if n.get('text') == label), None)
            button = next((n for n in rows if n.get('content-desc', '').startswith(label + ': ')), None)
            if text is None or button is None:
                continue
            a, b = ux.bounds(text), ux.bounds(button)
            assert a[2] <= b[0] and max(a[1], b[1]) < min(a[3], b[3]), (key, a, b)
            return button

    def toggle(key):
        return find(lambda n: n.get('checkable') == 'true' and ux.match(n, labels[key]) is not None)

    def select_option(key, label):
        ux.tap_node(option(key))
        # The underlying value button can expose the same text as a popup item.
        deadline = time.monotonic() + 10
        while True:
            root, _ = ux.nodes(await_labels=[label])
            choices = [n for n in root.iter('node') if n.get('checkable') == 'true' and ux.visible(n)]
            row = next((n for n in choices if ux.match(n, label) is not None), None)
            if row is not None:
                assert sum(n.get('checked') == 'true' for n in choices) == 1, label
                ux.tap_node(row)
                break
            assert time.monotonic() < deadline, 'Site option missing: ' + label
        ux.expect(labels['site_user_agent_dialog' if label == labels['site_user_agent_custom']
                         else 'site_save_reload'], timeout=10)

    def opened(standalone=False):
        if standalone:
            ux.tap(labels['ui_insecure_connection'])
            ux.tap(labels['site_settings'])
        else:
            ux.menu_item(labels['site_settings'])
        ux.expect(labels['site_save_reload'])

    def clear_site():
        ux.tap_node(find(lambda n: ux.match(n, labels['clear_this_site']) is n))
        ux.tap(labels['action_clear'])
        ux.expect(labels['site_save_reload'], present=False)

    def wait_for_page(since, path='/'):
        deadline = time.monotonic() + 15
        while not observed or observed[-1]['time'] < since or observed[-1]['path'] != path:
            assert time.monotonic() < deadline, 'Site settings fixture did not load ' + path
            time.sleep(.1)
        row = observed[-1]; assert row['ua'] == row['header'], row
        return row['ua']

    def save():
        since = time.monotonic(); ux.tap(labels['site_save_reload'])
        return wait_for_page(since)

    def snapshot(name):
        time.sleep(.3)
        ux.snapshot(args.output / name)

    def record(text): checks.append(text); print('PASS', text, flush=True)

    def address_position_picker():
        ux.open_settings(labels['settings_appearance_operation'])
        ux.tap(labels['toolbar_position'])
        deadline = time.monotonic() + 6
        while True:
            root, _ = ux.nodes(await_labels=[labels['toolbar_bottom']])
            bottom = next((n for n in root.iter('node') if n.get('checkable') == 'true'
                           and ux.match(n, labels['toolbar_bottom']) is not None), None)
            if bottom is not None:
                return bottom.get('checked') == 'true'
            assert time.monotonic() < deadline, 'Address bar position choices did not open'

    try:
        ux.adb('reverse', 'tcp:8881', 'tcp:8881')
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.launch()
        # The standalone site entry belongs to the top address bar. Preserve the
        # previous layout so this regression can follow a bottom-address run.
        original_bottom = address_position_picker()
        ux.tap(labels['toolbar_top'])
        ux.launch(base); ux.expect('Site settings fixture')
        opened(standalone=True); clear_site()
        ux.expect(labels['omnibar_hint'])
        assert not ux.menu_open(ux.nodes()[0])
        ux.launch(base); ux.expect('Site settings fixture')
        opened(); clear_site(); ux.expect_menu(); ux.close_menu()
        record('clearing site data closes standalone settings and returns menu settings to their parent')
        ux.launch(base); ux.expect('Site settings fixture')
        for name, marker in [('iOS', 'iPhone'), ('Windows', 'Windows NT'), ('Mac', 'Macintosh'), ('Linux', 'X11; Linux'), ('Firefox', 'Firefox/')]:
            opened(); select_option('site_user_agent', name)
            if name == 'iOS':
                row = toggle('menu_desktop_site')
                if row.get('checked') != 'true': ux.tap_node(row)
            agent = save(); assert marker in agent, agent
            opened(); assert name in option('site_user_agent').get('content-desc')
            ux.adb('shell', 'input', 'keyevent', '4')
        record('all five UA presets survive saving and match both request headers and navigator.userAgent')
        opened(); select_option('site_user_agent', labels['site_user_agent_custom'])
        ux.tap_node(next(n for n in ux.nodes()[0].iter('node') if n.get('class') == 'android.widget.EditText'))
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
               'com.purebrowser.validation.FastUiDump', 'setText', base64.b64encode(b'Pure QA/1.0').decode())
        ux.tap(labels['action_confirm']); assert save() == 'Pure QA/1.0'
        opened(); select_option('site_user_agent', labels['site_user_agent_default'])
        assert 'X11; Linux' in save()
        opened(); ux.tap_node(toggle('menu_desktop_site')); assert 'Mobile' in save()
        record('custom UA remains editable; default restores desktop/mobile selection')
        opened()
        def zoom_label(n):
            return n.get('text', '').endswith('%') and n.get('text', '')[:-1].isdigit()

        zoom = find(zoom_label)
        previous_zoom = int(zoom.get('text')[:-1])
        ux.tap_node(zoom)
        root, _ = ux.nodes()
        slider = next(n for n in root.iter('node') if n.get('class') == 'android.widget.SeekBar')
        x1, y1, x2, y2 = ux.bounds(slider)
        target = 2 if previous_zoom >= 150 else 3
        ux.adb('shell', 'input', 'tap', str(x1 + (x2 - x1) * target // 4), str((y1 + y2) // 2))
        ux.tap(labels['action_confirm']); save(); opened()
        saved_zoom = int(find(zoom_label).get('text')[:-1])
        assert saved_zoom > 100 and saved_zoom != previous_zoom, (previous_zoom, saved_zoom)
        record('text size opens from the trailing value and saves the adjusted zoom')
        for key in ('site_camera', 'site_microphone', 'site_location', 'site_protected_media'):
            option(key)
        select_option('site_camera', labels['site_block']); save()
        ux.adb('shell', 'am', 'force-stop', args.package); ux.launch(base); opened()
        assert labels['site_block'] in option('site_camera').get('content-desc')
        record('permission choices stay beside their labels and persist after restart')
        # Only the first panel belongs to the menu. Close its parent before
        # tapping the address bar's connection indicator in the layout checks.
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.expect_menu(); ux.close_menu()
        for locale, folder, scale, dark in [('en', 'values', '1', False), ('zh-Hans', 'values-zh', '1', False), ('zh-Hant', 'values-b+zh+Hant', '2', True)]:
            ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--user', '0', '--locales', locale)
            ux.adb('shell', 'settings', 'put', 'system', 'font_scale', scale)
            ux.adb('shell', 'cmd', 'uimode', 'night', 'yes' if dark else 'no')
            ux.adb('shell', 'wm', 'density', '480' if scale == '1' else '540')
            labels = ux.resource_strings(folder)
            # A new navigation invalidates the old site's sheet. Wait for this document.
            since = time.monotonic(); ux.launch(base + locale)
            wait_for_page(since, '/' + locale)
            opened(standalone=True); snapshot(locale + '-general')
            option('site_user_agent')
            snapshot(locale + '-ua-row')
            toggle('site_enhanced_playback'); snapshot(locale + '-display')
            option('site_camera'); snapshot(locale + '-permissions')
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.expect(labels['site_save_reload'], present=False)
        record('three languages and 320dp/200% dark layout retain horizontal rows and reachable controls')
        report['passed'] = True
    except Exception as error:
        report['error'] = repr(error)
        try:
            snapshot('failure')
        except Exception as snapshot_error:
            report['snapshotError'] = repr(snapshot_error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = [
            ('font-scale', lambda: ux.adb('shell', 'settings', 'put', 'system', 'font_scale', original_font)),
            ('night-mode', lambda: ux.adb('shell', 'cmd', 'uimode', 'night', original_night)),
        ]
        steps += language_density_cleanup(ux.adb, args.package, original_locale, original_density)
        if original_bottom is not None:
            labels = original_labels

            def restore_address_position():
                ux.launch('about:blank')
                address_position_picker()
                ux.tap(labels['toolbar_bottom' if original_bottom else 'toolbar_top'])
                ux.launch('about:blank')
            steps.append(('address-position', restore_address_position))
        steps += [
            ('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8881')),
            ('server-shutdown', server.shutdown),
            ('server-close', server.server_close),
        ]
        cleanup_errors = run_cleanup(steps)
        if cleanup_errors:
            report['passed'] = False
            report['cleanupErrors'] = cleanup_errors
        try:
            (args.output / 'report.json').write_text(
                json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if cleanup_errors and not primary:
            raise AssertionError('Cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__ == '__main__': main()
