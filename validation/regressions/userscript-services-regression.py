#!/usr/bin/env python3
"""Installed APK: native script HTTP, permission dialogs, storage events, menus and clipboard.

Run qa-server.py first. Only installs/deletes the named Pure services fixture.
"""
import argparse
import importlib.util
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
from pathlib import Path
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('features', ROOT / 'regressions/features-regression.py')
features = importlib.util.module_from_spec(spec)
spec.loader.exec_module(features)
ux = features.ux

SCRIPT_NAME = 'Pure services fixture'
SCRIPT_TITLE = ux._translations[0]['script_title']


def cleanup_run(ux, package, output, r, cookie_server, worker, cookie_port,
                main_reverse_created, cookie_reverse_created, installed):
    """Run UI dump, screenshot, script removal, server and reverse cleanup independently."""
    unconfirmed = []

    def delete_script():
        ux.adb('shell', 'am', 'force-stop', package)
        r.page()
        ux.open_settings(SCRIPT_TITLE)
        r.delete_script(SCRIPT_NAME)

    steps = [
        ('ui-dump', lambda: (output / 'last-screen.xml').write_text(ux.nodes()[1], encoding='utf-8')),
        ('screenshot', lambda: (output / 'last-screen.png').write_bytes(
            subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))),
        ('cookie-server-shutdown', cookie_server.shutdown),
        ('cookie-server-close', cookie_server.server_close),
        ('cookie-worker-join', lambda: worker.join(timeout=3)),
    ]
    if installed:
        steps.append(('delete-script', delete_script))
    if cookie_reverse_created:
        steps.append(('cookie-reverse', lambda: ux.adb('reverse', '--remove', 'tcp:' + str(cookie_port))))
    if main_reverse_created:
        steps.append(('main-reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8875')))
    cleanup_errors = ux.run_cleanup(steps)

    if any(item['step'] == 'delete-script' for item in cleanup_errors):
        unconfirmed.append('script:' + SCRIPT_NAME)
    for created, port in ((main_reverse_created, 8875), (cookie_reverse_created, cookie_port)):
        if created:
            try:
                if ux.reverse_mapped(port):
                    unconfirmed.append('reverse tcp:' + str(port))
            except Exception:
                unconfirmed.append('reverse tcp:' + str(port))
    return cleanup_errors, unconfirmed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.PACKAGE = args.package
    r = features.Regression(args.serial, 'services')
    r.output = args.output
    args.output.mkdir(parents=True, exist_ok=True)
    installed = False
    cookie_path = '/services-' + r.case + '/'

    class CookieRedirect(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, pattern, *values):
            print('Cookie fixture:', pattern % values, flush=True)

        def do_GET(self):
            if self.path == cookie_path + 'start':
                self.send_response(302)
                self.send_header('Set-Cookie', 'pure_services_contract=arrived; Path=' + cookie_path + '; Max-Age=60; SameSite=Lax')
                self.send_header('Location', cookie_path + 'end')
                self.send_header('Content-Length', '0'); self.end_headers()
            elif self.path == cookie_path + 'end':
                arrived = 'pure_services_contract=arrived' in [item.strip() for item in self.headers.get('Cookie', '').split(';')]
                body = json.dumps({'cookie': arrived}).encode()
                self.send_response(200)
                self.send_header('Set-Cookie', 'pure_services_contract=; Path=' + cookie_path + '; Max-Age=0')
                self.send_header('Content-Type', 'application/json'); self.send_header('Content-Length', str(len(body)))
                self.end_headers(); self.wfile.write(body)
            else:
                self.send_error(404)

    cookie_server = ThreadingHTTPServer(('127.0.0.1', 0), CookieRedirect)
    cookie_port = cookie_server.server_address[1]
    main_reverse_created = False
    cookie_reverse_created = False
    worker = threading.Thread(target=cookie_server.serve_forever, daemon=True); worker.start()
    observer_url = r.base + 'userscript-services-fixture.html?case=' + r.case + '&role=observer&cookiePort=' + str(cookie_port)
    writer_url = observer_url.replace('role=observer', 'role=writer')

    def page(url):
        r.since = time.time(); r.expected_url = url; ux.launch(url)

    def wait(predicate, timeout=15):
        def check(state):
            assert not state.get('error'), state['error']
            return predicate(state)
        return r.wait(check, timeout)

    result = {'passed': False, 'apkSha256': r.apk_hash, 'checks': r.checks, 'error': None}
    try:
        main_reverse_created = ux.acquire_reverse(8875)
        cookie_reverse_created = ux.acquire_reverse(cookie_port)
        page(observer_url)
        ux.open_settings(ux._translations[0]['script_title'])
        ux.tap(ux._translations[0]['script_paste'])
        r.enter_source((ROOT / 'fixtures/feature-services.user.js').read_text(encoding='utf-8'))
        r.back(); ux.tap(ux._translations[0]['script_preview'])
        root, _ = ux.nodes()
        replace_label = ux._translations[0]['script_replace']
        install_label = ux._translations[0]['script_install']
        ux.tap(replace_label if ux.match(root, replace_label) is not None else install_label)
        installed = True
        ux.tap(ux._translations[0]['script_paste'])
        fields = [node for node in ux.nodes()[0].iter('node') if node.get('class') == 'android.widget.EditText']
        assert len(fields) == 1 and not fields[0].get('text'), 'Successful install retained the code draft'
        replacement = (ROOT / 'fixtures/feature-services.user.js').read_text(encoding='utf-8') + '\n// Replacement validation\n'
        r.enter_source(replacement)
        r.back(); ux.tap(ux._translations[0]['script_preview'])
        ux.expect(ux._translations[0]['script_replace'])
        ux.tap(ux._translations[0]['script_replace'])
        ux.tap(ux._translations[0]['script_paste'])
        fields = [node for node in ux.nodes()[0].iter('node') if node.get('class') == 'android.widget.EditText']
        assert len(fields) == 1 and not fields[0].get('text'), 'Successful replacement retained the code draft'
        ux.tap(ux._translations[0]['cd_back'])
        r.record('Successful install and explicit replacement clear the source draft')
        page(observer_url)
        wait(lambda state: state.get('ready') == 'yes')
        observer_since = r.since
        ux.tap('Open writer tab')
        r.since = time.time() - 3; r.expected_url = writer_url
        writer = wait(lambda state: state.get('saved') == 'yes')
        assert writer['network'] == '汉字😀'
        assert writer['privatePortMessages'] == 0
        assert writer['redirectCookie'] == 'true', 'Redirect did not consume its preceding Set-Cookie'
        r.record('Signed APK receives private HTTP JSON, applies redirect cookies and acknowledges bulk values', response=writer['network'])
        r.expected_url = observer_url; r.since = observer_since
        wait(lambda state: state.get('remote') == 'yes')
        r.record('Resident opener receives value changes from a second real tab')
        r.expected_url = writer_url; r.since = time.time() - 3
        ux.tap('Request external host')
        ux.expect(ux._translations[0]['script_connection_title'])
        r.snapshot('services-deny-host')
        ux.tap(ux._translations[0]['action_cancel'])
        wait(lambda state: state.get('denied') == 'yes')
        ux.tap('Request external host')
        ux.expect(ux._translations[0]['script_connection_title'])
        ux.tap(ux._translations[0]['site_allow'])
        wait(lambda state: state.get('allowed') == '汉字😀')
        r.record('Undeclared host asks permission, denial rejects, and approval permits the request')
        ux.tap('Abort request')
        wait(lambda state: state.get('aborted') == 'abort')
        r.record('Promise request exposes working cancellation')
        ux.open_settings(ux._translations[0]['script_title']); ux.tap('Copy services result')
        wait(lambda state: state.get('clipboard') == 'yes')
        fields = [node for node in ux.nodes()[0].iter('node') if node.get('class') == 'android.widget.EditText' and ux.visible(node)]
        assert len(fields) == 1, 'Fixture clipboard editor missing or ambiguous'
        r.click(fields[0]); ux.adb('shell', 'input', 'keyevent', '279')
        wait(lambda state: state.get('clipboardText') == 'Pure services ' + r.case)
        r.back()
        r.record('Native script menu invokes the script and clipboard text pastes through the real editor')
        r.snapshot('services-result')
        ux.tap('Leave fixture')
        ux.open_settings(ux._translations[0]['script_title'])
        assert ux.match(ux.nodes()[0], 'Copy services result') is None, 'Old document retained its menu command'
        r.record('Navigating the document clears its script menu')
        r.delete_script(SCRIPT_NAME); installed = False
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup_errors, unconfirmed = cleanup_run(
            ux, args.package, args.output, r, cookie_server, worker, cookie_port,
            main_reverse_created, cookie_reverse_created, installed)
        result['cleanupErrors'] = cleanup_errors
        result['unconfirmed'] = unconfirmed
        result['passed'] = not primary and result['error'] is None and not cleanup_errors and not unconfirmed
        try:
            (args.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Userscript-services cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))


if __name__ == '__main__':
    main()
