#!/usr/bin/env python3
"""External downloader device regression (ADM/1DM-style handoff) with a mock receiver Activity.

Requires Debug APK (com.purebrowser.debug) and androidTest APK (com.purebrowser.debug.test, hosting
MockDownloadActivity) plus UI probe. Mock posts received Intent fields to 127.0.0.1:8895 via adb reverse.
Clears the Debug app's data before and after testing on a dedicated emulator.
"""
import argparse
import base64
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import re
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'validation/tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)

DEFAULT_PKG = 'com.purebrowser.debug'
MOCK_PKG = 'com.purebrowser.debug.test'
MOCK_ACTIVITY = 'com.purebrowser.validation.MockDownloadActivity'
PORT = 8895
BASE = f'http://127.0.0.1:{PORT}'
checks = []
received = []
received_lock = threading.Lock()
missing_target_served = threading.Event()


def _matches_label(text, key):
    if text is None:
        return False
    for template in ux.resource_labels(key):
        if text == template:
            return True
        if '%' in template:
            pattern = '.+?'.join(re.escape(p) for p in re.split(r'%\d+\$[sdif]', template))
            if re.fullmatch(pattern, text):
                return True
    return False


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path.startswith('/page'):
            body = ('<html><head><meta name="viewport" content="width=device-width">'
                    '<style>a{display:block;padding:20px}</style></head><body>'
                    '<a href="/dl/file.zip" download="file.zip">Download zip</a>'
                    '<a href="/send/file.zip" download="file.zip">Send zip</a>'
                    '<a id="bloblink" download="blob.txt" href="#">BLOB_TRIGGER_LABEL</a><script>'
                    "document.cookie='sid=cookie123; path=/';"
                    "const b=new Blob(['blob-bytes'],{type:'text/plain'});"
                    "document.getElementById('bloblink').href=URL.createObjectURL(b);"
                    '</script></body></html>').encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'text/html')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        data = b'PK\x03\x04fixture-payload-bytes' * 64
        self.send_response(200)
        self.send_header('Content-Type', 'application/octet-stream')
        self.send_header('Content-Disposition', 'attachment; filename="file.zip"')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        if self.path.endswith('?missing=1'):
            missing_target_served.set()

    def do_POST(self):
        if self.path == '/__external-download':
            length = int(self.headers.get('Content-Length') or 0)
            payload = json.loads(self.rfile.read(length).decode('utf-8'))
            with received_lock:
                received.append(payload)
            self.send_response(200)
            self.send_header('Content-Length', '2')
            self.end_headers()
            self.wfile.write(b'ok')
            return
        self.send_response(404)
        self.end_headers()


def record(name):
    checks.append(name)
    print('PASS:', name, flush=True)


def stop_app(pkg):
    ux.adb('shell', 'am', 'force-stop', pkg)


def launch_app(pkg):
    ux.adb('shell', 'am', 'start', '-W', '-n', f'{pkg}/com.purebrowser.MainActivity')


def seed_download_prefs(pkg, **overrides):
    vals = {
        'destination_mode': 'SYSTEM_DOWNLOADS',
        'thread_count': 4,
        'unmetered_only': False,
        'max_concurrent_downloads': 3,
        'speed_limit_kib': 0,
        'external_mode': 'INTERNAL',
        'external_package': '',
        'external_activity': '',
        'external_pass_cookies': False,
    }
    vals.update(overrides)
    lines = ["<?xml version='1.0' encoding='utf-8' standalone='yes' ?>", '<map>']
    for k, v in vals.items():
        if isinstance(v, bool):
            lines.append(f'<boolean name="{k}" value="{str(v).lower()}" />')
        elif isinstance(v, int):
            lines.append(f'<int name="{k}" value="{v}" />')
        else:
            esc = str(v).replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
            lines.append(f'<string name="{k}">{esc}</string>')
    lines.append('</map>')
    b64 = base64.b64encode('\n'.join(lines).encode('utf-8')).decode('ascii')
    full = f'/data/data/{pkg}/shared_prefs/download_settings.xml'
    stop_app(pkg)
    ux.adb('shell', 'run-as', pkg, 'sh', '-c', f'echo {b64} | base64 -d > {full}.tmp && chmod 660 {full}.tmp && mv {full}.tmp {full}')
    launch_app(pkg)
    time.sleep(1.8)


def goto_url(pkg, url):
    ux.adb('shell', 'am', 'start', '-n', f'{pkg}/com.purebrowser.MainActivity', '-a', 'android.intent.action.VIEW', '-d', url)


def assert_headers(intent, referer=None, cookies=False):
    # Compare all header names and values, including omissions, in both receiving protocols.
    assert intent.get('extra_useragent'), intent
    expected = {'User-Agent': intent['extra_useragent']}
    if referer:
        assert intent.get('extra_referer') == referer, intent
        expected['Referer'] = referer
    else:
        assert 'extra_referer' not in intent, intent
    if cookies:
        assert 'sid=cookie123' in intent.get('extra_cookies', ''), intent
        expected['Cookie'] = intent['extra_cookies']
    else:
        assert 'extra_cookies' not in intent, intent
    pairs = intent.get('headers')
    assert isinstance(pairs, list) and len(pairs) == 2 * len(expected), intent
    assert dict(zip(pairs[::2], pairs[1::2])) == expected, intent


def find_label(root, key):
    return next((n for n in root.iter('node') if ux.visible(n) and
                 (_matches_label(n.get('text'), key) or _matches_label(n.get('content-desc'), key))), None)


def has_label(key):
    return find_label(ux.nodes()[0], key) is not None


def reveal_in_dialog(key):
    # In landscape the body can scroll independently of the fixed download buttons.
    for _ in range(6):
        root, _ = ux.nodes()
        if find_label(root, key) is not None:
            return
        body = next((n for n in root.iter('node') if n.get('scrollable') == 'true' and ux.visible(n)), None)
        if body is None:
            break
        left, top, right, bottom = ux.bounds(body)
        x = str((left + right) // 2)
        ux.adb('shell', 'input', 'swipe', x, str(bottom - 12), x, str(top + 12), '350')
        time.sleep(0.35)
    assert has_label(key), 'Dialog label missing: ' + key


def tap_label(key, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        node = find_label(root, key)
        if node is not None:
            ux.tap_node(node)
            return
        time.sleep(0.3)
    raise AssertionError('Label missing: ' + key)


def wait_for(pred, timeout=10, desc='condition'):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        val = pred()
        if val is not False and val is not None:
            return True
        time.sleep(0.25)
    raise AssertionError('Timed out: ' + desc)


def received_since(count):
    with received_lock:
        return received[count:]


def dismiss_dialog_cleanly():
    if has_label('download_confirm_title'):
        ux.adb('shell', 'input', 'keyevent', '4')
        time.sleep(0.8)
        if has_label('download_block_title'):
            tap_label('download_block_not_now')
            time.sleep(0.5)


def chooser_started(logs, marker):
    recent = logs.partition(marker)[2]
    return any('ActivityTaskManager: START' in line and 'act=android.intent.action.CHOOSER' in line
               for line in recent.splitlines())


def verify_chooser_launch(pkg, trigger):
    # The system may forward immediately. Check START after this action's marker, not a window.
    marker = f'PureChooser-{time.time_ns()}'
    ux.adb('shell', 'log', '-t', 'PureChooser', marker)
    trigger()
    wait_for(lambda: chooser_started(ux.adb('shell', 'logcat', '-d', 'PureChooser:V', 'ActivityTaskManager:I',
                                            '*:S'), marker),
             desc='ACTION_CHOOSER START for current action')
    launch_app(pkg)
    time.sleep(1.0)


@contextmanager
def fixture():
    with ThreadingHTTPServer(('127.0.0.1', PORT), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield
        finally:
            server.shutdown()
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default=DEFAULT_PKG, choices=[DEFAULT_PKG])
    parser.add_argument('--output', default='')
    args = parser.parse_args()
    pkg = args.package
    dl_url = BASE + '/dl/file.zip'
    dl_url2 = BASE + '/dl/second.bin'
    with fixture(), ux.debug_app_session(args.serial, pkg, PORT) as sdk:
        out_dir = Path(args.output) if args.output else ROOT / 'validation/results' / f'api{sdk}-external-downloader'
        out_dir.mkdir(parents=True, exist_ok=True)
        launch_app(pkg)
        stop_app(pkg)
        b64 = base64.b64encode(("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                                "<map><boolean name='welcome_seen' value='true' /></map>\n").encode()).decode()
        full = f'/data/data/{pkg}/shared_prefs/onboarding.xml'
        ux.adb('shell', 'run-as', pkg, 'sh', '-c', f'echo {b64} | base64 -d > {full}.tmp && mv {full}.tmp {full}')

        # 1. Direct SPECIFIC_APP launch with cookies on (protocol=AUTO, passHeaders=true, direct launch in normal mode).
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package=MOCK_PKG,
                            external_activity=MOCK_ACTIVITY, external_pass_cookies=True)
        page = BASE + '/page?cookie=on'
        goto_url(pkg, page)
        start_n = len(received)
        ux.tap('Download zip', timeout=12)
        wait_for(lambda: len(received_since(start_n)) >= 1, 12, desc='direct external intent received')
        time.sleep(1.0)
        assert not has_label('download_confirm_title'), 'Direct SPECIFIC_APP in normal mode must not show DownloadConfirmDialog'
        intent1 = received_since(start_n)[0]
        assert intent1['action'] == 'android.intent.action.VIEW' and intent1['data'] == dl_url, intent1
        assert intent1['type'] == '', f"ACTION_VIEW must not set octet-stream MIME: {intent1['type']}"
        assert intent1['pkg'] == MOCK_PKG
        assert intent1.get('com.android.extra.filename', '').startswith('file.zip'), intent1
        assert_headers(intent1, page, cookies=True)
        record('Direct VIEW sends filename, Referer, User-Agent and allowed cookies in both protocols')

        start_n = len(received)
        ux.tap('Download zip', timeout=12)
        wait_for(lambda: has_label('download_confirm_title'), desc='confirm same link after returning from receiver')
        assert not received_since(start_n), 'same document auto-launched the receiver twice'
        tap_label('download_with_external_app')
        wait_for(lambda: bool(received_since(start_n)), desc='confirmed external retry')
        retry = received_since(start_n)[0]
        assert retry['data'] == dl_url and retry['pkg'] == MOCK_PKG, retry
        assert_headers(retry, page, cookies=True)
        record('Same link after returning offers a manual retry instead of a second automatic launch')

        # 2. Direct SPECIFIC_APP with Cookie toggle OFF passes headers without cookies.
        start_n = len(received)
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package=MOCK_PKG,
                            external_activity=MOCK_ACTIVITY, external_pass_cookies=False)
        page = BASE + '/page?cookie=off'
        goto_url(pkg, page)
        ux.tap('Download zip', timeout=12)
        wait_for(lambda: len(received_since(start_n)) >= 1, 10, desc='direct external without cookies received')
        intent2 = received_since(start_n)[0]
        assert intent2['action'] == 'android.intent.action.VIEW' and intent2['data'] == dl_url, intent2
        assert_headers(intent2, page)
        record('Direct SPECIFIC_APP honors Cookie toggle off while passing URL and headers')

        # The package accepts VIEW only on /dl/. The second link must reach its SEND activity.
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package=MOCK_PKG)
        page = BASE + '/page?send=1'
        goto_url(pkg, page)
        start_n = len(received)
        ux.tap('Send zip', timeout=12)
        wait_for(lambda: bool(received_since(start_n)), desc='text/plain SEND after failed VIEW')
        sent = received_since(start_n)[0]
        assert sent['action'] == 'android.intent.action.SEND' and sent['type'] == 'text/plain', sent
        assert sent['pkg'] == MOCK_PKG and sent['android.intent.extra.TEXT'] == BASE + '/send/file.zip', sent
        assert_headers(sent, page)
        record('Package with no matching VIEW receives text/plain SEND and the download URL')

        # 3. blob: fallback.
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package=MOCK_PKG,
                            external_activity=MOCK_ACTIVITY)
        goto_url(pkg, BASE + '/page?blobcase=1')
        start_n = len(received)
        wait_for(lambda: any('BLOB_TRIGGER_LABEL' in (n.get('text') or '') for n in ux.nodes()[0].iter('node')),
                 12, desc='blob fixture link present')
        time.sleep(0.5)
        link = next((n for n in ux.nodes()[0].iter('node') if 'BLOB_TRIGGER_LABEL' in (n.get('text') or '')), None)
        ux.tap_node(link)
        wait_for(lambda: has_label('download_confirm_title'), 12, desc='blob download falls back to internal confirm')
        assert len(received_since(start_n)) == 0, 'blob: must never be handed to external downloader'
        record('blob: page file automatically falls back to built-in confirmation without external intent')
        dismiss_dialog_cleanly()

        # 4. Light external entry in INTERNAL mode opens system Chooser; CHOOSER mode direct launch too.
        seed_download_prefs(pkg, external_mode='INTERNAL')
        goto_url(pkg, dl_url2 + '?light=1')
        wait_for(lambda: has_label('download_confirm_title'), 10, desc='dialog for light entry')
        assert has_label('download_use_external'), 'light external entry missing when INTERNAL is default'
        verify_chooser_launch(pkg, lambda: tap_label('download_use_external'))
        record('Internal confirmation external action starts a new system chooser')

        seed_download_prefs(pkg, external_mode='CHOOSER')
        verify_chooser_launch(pkg, lambda: goto_url(pkg, dl_url2 + '?chooser=1'))
        record('CHOOSER mode directly opens system Chooser without browser double-confirmation')

        # 5. Missing target package reports the failed direct handoff.
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package='com.missing.uninstalled.downloader')
        missing_target_served.clear()
        goto_url(pkg, dl_url2 + '?missing=1')
        assert missing_target_served.wait(10), 'fixture did not serve the download'
        ux.expect(ux._translations[0]['external_downloader_unavailable_fallback'], timeout=10)
        assert not has_label('download_confirm_title'), 'failed direct handoff opened an internal confirmation'
        record('Missing target package reports failure and leaves no pending download dialog')

        # 6. Incognito no silent direct launch + confirmation dialog with secondary built-in + no Cookie extras.
        seed_download_prefs(pkg, external_mode='SPECIFIC_APP', external_package=MOCK_PKG,
                            external_activity=MOCK_ACTIVITY, external_pass_cookies=True)
        goto_url(pkg, BASE + '/page?normal=1')
        ux.expect('Download zip', timeout=12)
        ux.tap_resource('cd_menu', timeout=5)
        time.sleep(0.8)
        tap_label('menu_incognito_short', timeout=6)
        time.sleep(3.0)
        goto_url(pkg, BASE + '/page?private=1')
        start_n = len(received)
        ux.tap('Download zip', timeout=12)
        wait_for(lambda: has_label('download_confirm_title'), 10, desc='incognito must never direct-launch external')
        reveal_in_dialog('external_incognito_notice')
        ux.snapshot(str(out_dir / 'download-confirm-incognito'))
        reveal_in_dialog('download_with_builtin')
        assert not received_since(start_n), 'Incognito must not launch before user confirmation'
        tap_label('download_with_external_app')
        wait_for(lambda: len(received_since(start_n)) >= 1, 10, desc='incognito external intent received')
        inc_intent = received_since(start_n)[0]
        assert inc_intent['data'] == dl_url, inc_intent
        assert_headers(inc_intent)
        record('Incognito requires explicit confirmation and omits both Cookie and Referer')

    result = {'passed': True, 'checks': checks, 'package': pkg, 'serial': args.serial, 'mockIntents': len(received)}
    (out_dir / 'result.json').write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
    print('RESULT_DIR:', out_dir, flush=True)


if __name__ == '__main__':
    main()
