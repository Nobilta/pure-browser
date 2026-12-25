#!/usr/bin/env python3
"""Large normal-session metadata stays outside Binder; restoration respects user preference."""
import argparse
import http.server
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Requires a dedicated rootable QA emulator'
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    assert ux.adb('shell', 'id', '-u') == '0', 'Start this QA emulator with adb root'
    args.output.mkdir(parents=True, exist_ok=True)
    app_data = '/data/data/' + args.package
    prefs = '/data/data/' + args.package + '/shared_prefs/'
    original_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    originals = {}
    for name in ('browser_settings', 'browser_preferences', 'normal_tabs'):
        path = prefs + name + '.xml'
        snapshot = ux.snapshot_device_file(path, accessible_root=app_data)
        if snapshot.exists:
            assert ET.fromstring(snapshot.data).tag == 'map', 'Invalid original preferences: ' + name
        originals[name] = snapshot
    uid = ux.adb('shell', 'stat', '-c', '%u', prefs)
    temporary = '/data/local/tmp/pure-session-state.xml'
    temporary_original = ux.snapshot_device_file(temporary, accessible_root='/data/local/tmp')
    labels = ux.resource_strings('values')
    checks = []
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'checks': checks, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0]}

    def write(name, data):
        with tempfile.NamedTemporaryFile() as file:
            file.write(data); file.flush()
            subprocess.run(ux.ADB + ['push', file.name, temporary], check=True, stdout=subprocess.DEVNULL)
        ux.adb('shell', 'cp', temporary, prefs + name + '.xml')
        ux.adb('shell', 'chown', uid + ':' + uid, prefs + name + '.xml')
        ux.adb('shell', 'chmod', '660', prefs + name + '.xml')
        ux.adb('shell', 'restorecon', prefs + name + '.xml')

    def write_temporary(data):
        with tempfile.NamedTemporaryFile() as file:
            file.write(data); file.flush()
            subprocess.run(ux.ADB + ['push', file.name, temporary], check=True, stdout=subprocess.DEVNULL)

    def count(expected):
        ux.expect(labels['tabs_count'].replace('%1$d', str(expected)), timeout=15)

    def record(text):
        checks.append(text); print('PASS', text, flush=True)

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<meta name='viewport' content='width=device-width'><title>Session boundary fixture</title><h1>Session boundary fixture</h1>"
            self.send_response(200); self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
        def log_message(self, *_): pass

    server = None
    server_thread = None
    reverse_created = False
    touched = False
    try:
        server = http.server.ThreadingHTTPServer(('127.0.0.1', 8880), Handler)
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        reverse_created = ux.acquire_reverse(8880)
        ux.adb('shell', 'am', 'force-stop', args.package)
        touched = True
        settings = ET.fromstring(originals['browser_settings'].data or b'<map/>')
        for item in list(settings):
            if item.get('name') == 'restore_last_session': settings.remove(item)
        ET.SubElement(settings, 'boolean', name='restore_last_session', value='true')
        write('browser_settings', ET.tostring(settings))
        preferences = ET.fromstring(originals['browser_preferences'].data or b'<map/>')
        for item in list(preferences):
            if item.get('name') in ('bottom_address_bar', 'incognito_enabled'): preferences.remove(item)
        ET.SubElement(preferences, 'boolean', name='bottom_address_bar', value='false')
        ET.SubElement(preferences, 'boolean', name='incognito_enabled', value='false')
        write('browser_preferences', ET.tostring(preferences))
        rows = []
        for i in range(32):
            prefix = 'http://127.0.0.1:8880/'; suffix = str(i)
            rows.append({'id': 'tab-' + str(i), 'url': prefix + '/' * (8192 - len(prefix) - len(suffix)) + suffix,
                         'title': '"' * 512, 'group': '\\' * 40})
        tabs = ET.Element('map'); ET.SubElement(tabs, 'string', name='tabs').text = json.dumps(rows)
        ET.SubElement(tabs, 'int', name='current', value='0')
        write('normal_tabs', ET.tostring(tabs))
        ux.launch(); count(32); ux.expect('Session boundary fixture', timeout=20)
        pid = ux.adb('shell', 'pidof', args.package)
        ux.adb('shell', 'input', 'keyevent', '3'); time.sleep(1)
        assert ux.adb('shell', 'pidof', args.package) == pid, 'Process died while saving large session'
        ux.launch(); count(32)
        record('32 fixture URLs and escaped metadata survive background Activity state saving')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.1'); count(32)
        assert ux.adb('shell', 'pidof', args.package) == pid
        record('configuration recreation retains all normal tabs in the same process')
        ux.adb('shell', 'am', 'force-stop', args.package); ux.launch(); count(32)
        record('enabled restore preference reloads all tabs after process restart')
        ux.open_settings(labels['settings_appearance_operation'])
        root, _ = ux.nodes()
        toggle = next(n for n in root.iter('node') if n.get('checkable') == 'true'
                      and ux.match(n, labels['ui_restore_pages_on_startup']) is not None)
        assert toggle.get('checked') == 'true'; ux.tap_node(toggle)
        for _ in range(3):
            if ux.match(ux.nodes()[0], labels['tabs_count'].replace('%1$d', '32')) is not None: break
            ux.adb('shell', 'input', 'keyevent', '4')
        count(32)
        pid = ux.adb('shell', 'pidof', args.package)
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0'); count(32)
        assert ux.adb('shell', 'pidof', args.package) == pid
        record('disabling disk restoration does not discard tabs on configuration recreation')
        ux.adb('shell', 'input', 'keyevent', '3'); time.sleep(1)
        ux.adb('shell', 'am', 'force-stop', args.package); ux.launch(); count(1)
        record('disabled restore preference starts fresh after process restart')
        report['passed'] = True
    except Exception as error:
        report['error'] = repr(error)
        try:
            (args.output / 'failure.xml').write_text(ux.nodes()[1], encoding='utf-8')
            (args.output / 'failure.png').write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))
        except Exception as evidence_error:
            report['failureEvidenceError'] = repr(evidence_error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = []
        if touched:
            steps.append(('stop', lambda: ux.adb('shell', 'am', 'force-stop', args.package)))
            for name, snapshot in originals.items():
                steps.append(('preferences:' + name, lambda name=name, snapshot=snapshot:
                    ux.restore_device_file(snapshot, lambda data: write(name, data),
                        lambda: ux.adb('shell', 'rm', '-f', prefs + name + '.xml'))))
            steps.append(('temporary', lambda: ux.restore_device_file(
                temporary_original, write_temporary, lambda: ux.adb('shell', 'rm', '-f', temporary))))
            steps.append(('font-scale', lambda: (
                ux.adb('shell', 'settings', 'delete', 'system', 'font_scale')
                if original_font == 'null' else
                ux.adb('shell', 'settings', 'put', 'system', 'font_scale', original_font))))
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8880')))
        if server is not None:
            steps.extend([('fixture-server', server.shutdown), ('fixture-server-close', server.server_close)])
            if server_thread is not None:
                steps.append(('fixture-thread', lambda: server_thread.join(timeout=2)))
        cleanup_errors = ux.run_cleanup(steps)
        if cleanup_errors:
            report['passed'] = False
            report['cleanupErrors'] = cleanup_errors
            print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
        try:
            (args.output / 'report.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
        except Exception:
            if not primary:
                raise
        if cleanup_errors and not primary:
            raise AssertionError('Session-state cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__ == '__main__': main()
