#!/usr/bin/env python3
"""Exercise real WebView translation against a local LibreTranslate stub on a dedicated emulator.

Debug packages use run-as; signed Release packages require an already rooted QA emulator.
"""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import shlex
import subprocess
import sys
import threading
import time
from urllib.parse import urlparse
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)
PORT = 8880


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug')
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    reports = {}; requests = []; delay = 0
    base = f'http://127.0.0.1:{PORT}'

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_): pass
        def reply(self, body, kind):
            self.send_response(200); self.send_header('Content-Type', kind)
            self.send_header('Content-Length', str(len(body))); self.end_headers()
            try: self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError): pass
        def do_GET(self):
            self.reply((ROOT / 'fixtures/translation-fixture.html').read_bytes(), 'text/html; charset=utf-8')
        def do_POST(self):
            data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            if urlparse(self.path).path == '/translate':
                request = {'text': data['q'], 'target': data['target'], 'started': time.time(), 'finished': False}
                requests.append(request)
                time.sleep(delay)
                self.reply(json.dumps({'translatedText': '译文: ' + data['q']}).encode(), 'application/json')
                request['finished'] = True
            else:
                reports[data['page']] = data
                self.send_response(204); self.end_headers()

    server = ThreadingHTTPServer(('127.0.0.1', PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    rooted = False
    app_dir = '/data/data/' + args.package
    prefs = ''
    app_prefix = []
    original = None
    launched = False
    reverse_created = False
    checks = []
    result = {'passed': False, 'checks': checks, 'requests': requests}

    def write_prefs(data):
        command = shlex.join(app_prefix + ['sh', '-c', 'umask 077; cat > ' + shlex.quote(prefs)])
        subprocess.run(ux.ADB + ['shell', command], input=data, check=True)
        if rooted:
            owner = ux.adb('shell', 'stat', '-c', '%u:%g', app_dir).strip()
            ux.adb('shell', 'chown', owner, prefs)
            ux.adb('shell', 'restorecon', prefs)

    def wait(condition, timeout=25):
        deadline = time.monotonic() + timeout
        while not condition():
            assert time.monotonic() < deadline, json.dumps(reports, ensure_ascii=False)
            time.sleep(.2)

    def translated(page, field, text):
        state = reports.get(page, {})
        return (state.get(field, '').startswith('译文: ') and text in state[field]) or any(
            '译文: ' in item and text in item for item in state.get('comparison', []))

    def record(name):
        checks.append(name); print('PASS:', name, flush=True)

    def page_control(page, label):
        # Fixed elements can retain stale accessibility bounds after browser chrome animates.
        # Use the fixture's current DOM geometry and inject a real touch inside the WebView.
        x1, y1, x2, y2 = ux.bounds(ux.web_view())
        if label == 'Scroll top':
            # The toolbar can still be moving when the last paragraph is translated.
            deadline = time.monotonic() + 20
            while True:
                time.sleep(.2)
                bounds = ux.bounds(ux.web_view())
                # Changes to the bottom toolbar don't affect a top-anchored button.
                if bounds[:3] == [x1, y1, x2]:
                    break
                assert time.monotonic() < deadline, 'WebView bounds did not settle after scrolling'
                x1, y1, x2, y2 = bounds
        state = reports[page]; rect = state['controls'][label]
        scale = (x2 - x1) / state['viewportWidth']
        x = x1 + (rect['x'] + rect['width'] / 2) * scale
        y = y1 + (rect['y'] + rect['height'] / 2) * scale
        assert x1 < x < x2 and y1 < y < y2
        ux.adb('shell', 'input', 'tap', str(round(x)), str(round(y)))

    def start():
        ux.menu_item(ux._translations[0]['menu_translate'])
        ux.tap(ux._translations[0]['translate_page'])

    def return_to_page(page):
        # A back press during a sheet transition can be consumed by that transition.
        for _ in range(6):
            root, _ = ux.nodes()
            if any(n.get('class') == 'android.webkit.WebView' and ux.visible(n) for n in root.iter('node')):
                ux.expect('Translation ' + page)
                return
            ux.adb('shell', 'input', 'keyevent', '4')
            time.sleep(.4)
        raise AssertionError('Settings did not close over ' + page)

    def snapshot(name):
        root, _ = ux.snapshot(args.output / name)
        return root

    def page_settings():
        ux.menu_item(ux._translations[0]['menu_translate'])

    def disabled(root, key):
        node = ux.match(root, ux._translations[0][key]); assert node is not None, key
        parents = {child: parent for parent in root.iter() for child in parent}
        while node is not None:
            if node.get('enabled') == 'false': return
            node = parents.get(node)
        raise AssertionError(key + ' must be disabled')

    def restore():
        root, _ = ux.nodes()
        stop = ux._translations[0]['translate_stop']
        ux.tap(stop if ux.match(root, stop) is not None else ux._translations[0]['translate_restore'])

    try:
        rooted = 'uid=0' in ux.adb('shell', 'id')
        prefs = (app_dir + '/' if rooted else '') + 'shared_prefs/translation_settings.xml'
        app_prefix = [] if rooted else ['run-as', args.package]
        if not rooted:
            ux.adb('shell', 'run-as', args.package, 'id')
        original = ux.snapshot_device_file(
            prefs, app_prefix, accessible_root=app_dir if rooted else '.')
        installed = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
        result['apkSha256'] = ux.adb('shell', 'sha256sum', installed).split()[0]
        launched = True
        ux.launch()  # Dismiss onboarding only after the original preferences are safe.
        reverse_created = ux.acquire_reverse(PORT)
        for mode in ['REPLACE', 'COMPARE']:
            ux.adb('shell', 'am', 'force-stop', args.package)
            values = ET.Element('map')
            for key, value in {'provider':'LIBRETRANSLATE', 'libre_endpoint':base, 'target':'zh-CN',
                               'source':'en', 'page_mode':mode}.items():
                ET.SubElement(values, 'string', name=key).text = value
            write_prefs(ET.tostring(values, encoding='utf-8', xml_declaration=True))
            mode_start = len(requests)
            page = mode + '-A'; other = mode + '-B'
            ux.launch(base + '/page?page=' + page)
            wait(lambda: reports.get(page, {}).get('ready') == 'complete')
            start(); wait(lambda: translated(page, 'first', 'first paragraph'))
            if mode == 'COMPARE': assert not reports[page]['first'].startswith('译文: ')
            record(mode + ': initial viewport translates with the expected DOM mode')
            page_settings()
            root = snapshot(mode + '-active-options')
            disabled(root, 'translate_target'); disabled(root, 'translate_mode_replace')
            return_to_page(page)
            ux.open_settings(ux._translations[0]['settings_search_language'])
            ux.tap(ux._translations[0]['translate_settings_title'])
            ux.tap(ux._translations[0]['translate_target']); ux.tap('日本語')
            return_to_page(page)
            record(mode + ': current page options are locked; global settings remain editable for new sessions')
            page_control(page, 'Add paragraph'); wait(lambda: translated(page, 'dynamic', 'newly inserted'))
            page_control(page, 'Change paragraph'); wait(lambda: translated(page, 'first', 'has changed'))
            assert all(request['target'] == 'zh' for request in requests[mode_start:] if 'newly inserted' in request['text']
                       or 'has changed' in request['text']), 'Active page adopted the new target'
            record(mode + ': inserted and changed paragraphs keep the original target')
            old_token = reports[page]['token']
            for index, suffix in enumerate(['&route=push', '&route=replace', '#same-document'], start=2):
                page_control(page, 'Change address')
                wait(lambda: reports[page]['url'].endswith(suffix))
                page_control(page, 'Add paragraph')
                wait(lambda: translated(page, 'dynamic', 'newly inserted paragraph ' + str(index)))
                assert reports[page]['token'] == old_token, 'Same-document address change reloaded the page'
            record(mode + ': pushState, replaceState and hash changes keep dynamic translation running')
            page_control(page, 'Scroll down')
            wait(lambda: reports[page]['scroll'] > 0 and translated(page, 'later', 'last paragraph'))
            page_control(page, 'Scroll top')
            wait(lambda: reports[page]['scroll'] < 1)
            record(mode + ': scrolling schedules offscreen paragraphs')
            restore(); wait(lambda: not reports[page]['first'].startswith('译文: ') and not reports[page]['comparison'])
            record(mode + ': restoring removes translated content')
            page_control(page, 'Scroll top'); wait(lambda: reports[page]['scroll'] < 1)

            page_settings(); ux.tap(ux._translations[0]['translate_target']); ux.tap('简体中文')
            return_to_page(page)
            delay = 3
            previous = len(requests); start(); wait(lambda: len(requests) > previous)
            pending = requests[previous]
            ux.adb('shell', 'input', 'keycombination', '113', '48')  # Ctrl+T
            ux.expect(ux._translations[0]['home_quick_links'], timeout=10)
            ux.launch(base + '/page?page=' + other)
            wait(lambda: reports.get(other, {}).get('ready') == 'complete' and pending['finished'])
            assert not reports[other]['first'].startswith('译文: ') and not reports[other]['comparison']
            ux.open_settings(ux._translations[0]['settings_search_language'])
            ux.tap(ux._translations[0]['translate_settings_title'])
            ux.tap(ux._translations[0]['translate_target']); ux.tap('日本語')
            return_to_page(other)
            delay = 0
            ux.adb('shell', 'input', 'keycombination', '113', '51')  # Ctrl+W returns to its opener/recent tab.
            ux.expect('Translation ' + page, timeout=10)
            wait(lambda: translated(page, 'first', 'has changed'))
            assert all(request['target'] == 'zh' for request in requests[previous:]), 'Resumed tab adopted another tab settings'
            record(mode + ': switching during a slow request preserves the source configuration')
            old_token = reports[page]['token']
            page_control(page, 'Next document')
            wait(lambda: reports[page]['token'] != old_token and reports[page]['ready'] == 'complete')
            assert not reports[page]['first'].startswith('译文: ') and not reports[page]['comparison']
            record(mode + ': navigation starts a document without the previous translation')
            previous = len(requests); start(); wait(lambda: len(requests) > previous)
            assert requests[previous]['target'] == 'ja', 'New session did not use the updated target'
            record(mode + ': new translation adopts the updated target')
        result['passed'] = True
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = []
        if launched:
            steps.extend([
                ('screenshot', lambda: (
                    (args.output / 'last-screen.xml').write_text(ux.nodes()[1], encoding='utf-8'),
                    (args.output / 'last-screen.png').write_bytes(
                        subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'])))),
                ('stop', lambda: ux.adb('shell', 'am', 'force-stop', args.package)),
                ('preferences', lambda: ux.restore_device_file(
                    original, write_prefs,
                    lambda: ux.adb('shell', *app_prefix, 'rm', '-f', prefs))),
            ])
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse', '--remove', f'tcp:{PORT}')))
        def stop_server():
            try:
                server.shutdown()
            finally:
                server.server_close()
        steps.append(('server', stop_server))
        cleanup_errors = ux.run_cleanup(steps)
        result['cleanupErrors'] = cleanup_errors
        if cleanup_errors:
            result['passed'] = False
            print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
        (args.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        if cleanup_errors and not primary:
            raise AssertionError('Resource cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__ == '__main__': main()
