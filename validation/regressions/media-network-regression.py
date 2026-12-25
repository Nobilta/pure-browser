#!/usr/bin/env python3
"""Exercise selected media authentication, certificate decisions and failed seeks on an emulator."""
import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys
import threading
import time
from urllib.parse import parse_qs, urlparse

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from tools.fixture_server import fixture_server, reverse_fixture_port
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
PORT, TLS_PORT = 8881, 8882
BASE = f'http://127.0.0.1:{PORT}'
# WebView 145 retries a refused byte range for over 30 seconds before raising MEDIA_ERR_NETWORK.
RANGE_ERROR_TIMEOUT = 60


def first_telemetry_sample(telemetry, case, sample):
    return next((s for s in list(telemetry)
                 if s.get('case') == case and s.get('sample') == sample), None)


def latest_telemetry_sample(telemetry, case, sample):
    return next((s for s in reversed(list(telemetry))
                 if s.get('case') == case and s.get('sample') == sample), None)


def wait_for_telemetry(telemetry, case, sample, timeout=10, predicate=None, since=None, description='first sample'):
    """Bounded wait for telemetry tagged with this scenario's case and probe sample id."""
    deadline = time.monotonic() + timeout
    latest = None
    while True:
        rows = [s for s in list(telemetry)
                if s.get('case') == case and s.get('sample') == sample
                and (since is None or s.get('receivedAt', 0) >= since)]
        latest = rows[-1] if rows else None
        if rows:
            if predicate is None:
                return rows[0]
            matched = next((s for s in rows if predicate(s)), None)
            if matched is not None:
                return matched
        if time.monotonic() >= deadline:
            raise AssertionError(
                f'Media telemetry timeout ({description}): case={case} sample={sample} last={latest}')
        time.sleep(.2)


def media_error_or_stopped(sample):
    """After a failed Range response the video must report a media error or a non-playing state."""
    return bool(sample.get('video')) and (
        sample.get('error') in (1, 2, 3, 4) or sample.get('playing') is False)


def check_failed_seek(requests, telemetry, case, sample, document, timeout=RANGE_ERROR_TIMEOUT):
    deadline = time.monotonic() + min(10, timeout)
    while True:
        failed_at = next((e['respondedAt'] for e in list(requests)
                          if e.get('case') == case and e.get('path') == '/media.mp4' and e.get('range')
                          and e.get('status') == 403 and 'respondedAt' in e), None)
        if failed_at is not None:
            break
        assert time.monotonic() < deadline, 'Seek did not receive a failing Range response'
        time.sleep(.2)
    state = wait_for_telemetry(telemetry, case, sample, timeout=timeout, since=failed_at,
                               predicate=media_error_or_stopped, description='post-range-failure state')
    assert state['document'] == document and state['url'] == BASE + '/media.mp4?case=' + case, state
    # Play opens the media URL in a child tab. Check the active document before Back
    # returns to the separate fixture tab that supplied the candidate.
    ux.web_view()
    ux.expect('Unable to open this page', present=False)
    ux.adb('shell', 'input', 'keyevent', '4')
    ux.expect('Network media fixture', present=True, timeout=6)
    return state


def wait_for_auth_prompt(telemetry, case, sample, dialog_open, timeout=15):
    """Handle both dialog-before-sample and sample-before-dialog, never StopIteration.

    `dialog_open` is a zero-argument callable returning whether the auth dialog is visible.
    Returns (before_login_sample, dialog_before_sample_bool).
    """
    deadline = time.monotonic() + timeout
    dialog_before_sample = None
    while True:
        is_open = dialog_open()
        sample_row = first_telemetry_sample(telemetry, case, sample)
        if is_open and dialog_before_sample is None:
            dialog_before_sample = sample_row is None
        if is_open and sample_row is not None:
            return latest_telemetry_sample(telemetry, case, sample), dialog_before_sample
        if time.monotonic() >= deadline:
            raise AssertionError(f'Authentication prompt/sample timeout: case={case} sample={sample} '
                                 f'dialogOpen={is_open} sampleRow={sample_row}')
        time.sleep(.2)


def run(serial, cases):
    assert serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', serial]
    assert ux.adb('shell', 'getprop', 'ro.kernel.qemu') == '1'
    apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'serial': serial, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0],
              'webView': ux.adb('shell', 'dumpsys', 'webviewupdate'), 'checks': [], 'requests': [],
              'testSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), 'error': None}
    armed, failed_ranges, renewed, telemetry = set(), {}, set(), []
    media = ROOT / 'results/large.mp4'
    assert media.exists(), 'Run create-large-media-fixtures.py first'
    # The sparse file has all playable samples at its end. Keep the second half
    # out of WebView's buffer until we request a seek into it.
    fail_from = media.stat().st_size - (ROOT / 'fixtures/player-sample.mp4').stat().st_size // 2

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_): pass

        def do_POST(self):
            parsed = urlparse(self.path)
            if parsed.path != '/state': self.send_error(404); return
            count = int(self.headers.get('Content-Length', '0'))
            assert count <= 8192
            payload = json.loads(self.rfile.read(count))
            payload['case'] = parse_qs(parsed.query).get('case', [''])[0]
            payload['receivedAt'] = time.time()
            telemetry.append(payload)
            self.send_response(204); self.end_headers()

        def do_GET(self):
            parsed = urlparse(self.path)
            case = parse_qs(parsed.query).get('case', [''])[0]
            if parsed.path == '/watch':
                body = ('<!doctype html><meta name="viewport" content="width=device-width">'
                        '<meta name="referrer" content="unsafe-url"><h1>Network media fixture</h1>'
                        '<button onclick="fetch(\'/media.mp4?case=' + case + '\')">Detect media</button>'
                        '<button onclick="location.href=\'/cookie-start?case=' + case + '\'">Native redirect</button>').encode()
                self.send_response(200); self.send_header('Content-Type', 'text/html')
                if case.startswith('cookies-'):
                    self.send_header('Set-Cookie', 'return_strict=1; SameSite=Strict; Path=/')
                    self.send_header('Set-Cookie', 'return_lax=1; SameSite=Lax; Path=/')
                self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body); return
            ref = self.headers.get('Referer', '')
            rng = self.headers.get('Range', '')
            authorization = self.headers.get('Authorization', '')
            authenticated = authorization == 'Basic ' + base64.b64encode(b'test:renewed' if case in renewed else b'test:pure').decode()
            event = {'case': case, 'receivedAt': time.time(), 'referer': ref, 'range': rng, 'authenticated': authenticated,
                     'host': self.headers.get('Host', ''),
                     'tls': self.server.server_port == TLS_PORT, 'armed': case in armed,
                     'path': parsed.path, 'cookie': self.headers.get('Cookie', ''), 'hasAuthorization': bool(authorization)}
            result['requests'].append(event)
            if parsed.path == '/cookie-start' or (case.startswith('cookies-') and parsed.path == '/media.mp4' and case in armed):
                self.send_response(302); self.send_header('Location', f'http://localhost:{PORT}/cookie-hop?case=' + case)
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if parsed.path == '/cookie-hop':
                self.send_response(302); self.send_header('Location', BASE + '/cookie-final.mp4?case=' + case)
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if parsed.path == '/cookie-final.mp4':
                allowed = 'return_strict=1' in event['cookie'] and 'return_lax=1' in event['cookie']
                event['status'] = 200 if allowed else 403
                body = b'<h1>Cookie returned</h1>' if allowed else b'<h1>Cookie lost</h1>'
                self.send_response(event['status']); self.send_header('Content-Type', 'text/html')
                self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body); return
            if parsed.path != '/media.mp4': self.send_error(404); return
            if case not in armed:
                self.send_response(200); self.send_header('Content-Type', 'video/mp4')
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if case.startswith('tls-') and not event['tls']:
                self.send_response(302)
                self.send_header('Location', f'https://localhost:{TLS_PORT}/media.mp4?case=' + case)
                self.send_header('Referrer-Policy', 'unsafe-url')
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if case.startswith('auth-redirect-') and event['host'].startswith('127.0.0.1:'):
                self.send_response(302)
                self.send_header('Location', f'http://localhost:{PORT}/media.mp4?case=' + case)
                self.send_header('Referrer-Policy', 'unsafe-url')
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if (case.startswith('auth-') or case in renewed) and not authenticated:
                event['status'] = 401
                self.send_response(401); self.send_header('WWW-Authenticate', 'Basic realm="Network media"')
                self.send_header('Content-Length', '0'); self.end_headers(); return
            if ref != BASE + '/watch?case=' + case:
                event['status'] = 403
                self.send_error(403, 'Original source required'); return
            size = media.stat().st_size
            match = re.fullmatch(r'bytes=(\d+)-(\d*)', rng)
            start, end = (int(match[1]), min(int(match[2]) if match[2] else size - 1, size - 1)) if match else (0, size - 1)
            if case in failed_ranges and match and start >= fail_from:
                if not failed_ranges[case].wait(60):
                    return
                event['status'] = 403
                self.send_error(403, 'Seek failed')
                event['respondedAt'] = time.time()
                return
            if match: end = min(end, start + 64 * 1024 - 1)
            event['status'] = 206 if match else 200
            self.send_response(event['status']); self.send_header('Content-Type', 'video/mp4')
            self.send_header('Content-Length', str(end-start+1)); self.send_header('Cache-Control', 'no-store')
            self.send_header('Accept-Ranges', 'bytes')
            if match: self.send_header('Content-Range', f'bytes {start}-{end}/{size}')
            self.end_headers()
            try:
                with media.open('rb') as source:
                    source.seek(start); remaining = end-start+1
                    while remaining:
                        block = source.read(min(65536, remaining))
                        if not block: break
                        self.wfile.write(block); self.wfile.flush(); remaining -= len(block)
                        if not match: time.sleep(.01)
            except (BrokenPipeError, ConnectionResetError): pass

    def set_text(value, resource):
        labels = ux.resource_labels(resource)
        def field():
            return next(n for n in ux.nodes()[0].iter('node') if ux.visible(n)
                        and n.get('class') == 'android.widget.EditText'
                        and any(child.get('content-desc') in labels for child in n.iter()))
        # The console has both a search box and a command field. Select by its
        # accessible label so telemetry code is actually executed, not searched for.
        ux.tap_node(field())
        deadline = time.monotonic() + 4
        while True:
            if field().get('focused') == 'true': break
            assert time.monotonic() < deadline, 'Input did not receive focus'
            time.sleep(.1)
        receipt = ux.set_text(value)
        assert 'Text entered' in receipt, receipt
        if resource == 'ui_enter_a_javascript_command':
            assert field().get('text') == value, 'Console command was not entered'


    # Submit while the keyboard is stable; hiding it first moves the dialog during
    # coordinate-based input. Wait for the prompt to close before probing playback.
    def probe(case, seek=False, expect_playing=True, reset=False, login=False):
        ux.tap('Menu'); ux.expect_menu(); time.sleep(.5)
        ux.menu_item('More tools'); ux.expect('Developer tools'); time.sleep(.4)
        ux.tap('Developer tools'); ux.expect('Console'); time.sleep(.4); ux.tap('Console')
        sample = str(time.time_ns())
        samples = (RANGE_ERROR_TIMEOUT + 10) * 2 if seek and case in failed_ranges else 60
        script = "(()=>{window.__networkDocument??=String(Math.random());const v=document.querySelector('video');" + ('v?.load();' if reset else '') + (
            'if(v&&Number.isFinite(v.duration))v.currentTime=v.duration*.85;' if seek else '') + \
            "v?.play().catch(()=>{});let n=0;const t=setInterval(()=>{fetch('/state?case=' + " + json.dumps(case) + \
            ",{method:'POST',body:JSON.stringify({sample:" + json.dumps(sample) + \
            ",document:window.__networkDocument,url:location.href,video:!!v,ready:v?.readyState,playing:v?.paused===false,position:v?.currentTime,error:v?.error?.code})});if(++n>=" + str(samples) + ")clearInterval(t)},500)})()"
        set_text(script, 'ui_enter_a_javascript_command')
        if seek and case in failed_ranges:
            failed_ranges[case].set()
        ux.tap('Run')
        dialog_before_sample = None
        before_login = None
        if login:
            # Cover both dialog-first and first-sample-first orderings without StopIteration.
            before_login, dialog_before_sample = wait_for_auth_prompt(
                telemetry, case, sample, lambda: ux.match(ux.nodes()[0], 'Authentication required') is not None,
                timeout=15)
            set_text('test', 'ui_username'); set_text('renewed', 'ui_password')
            ux.tap('Sign in', wait_for='Authentication required', present=False)
        else:
            wait_for_telemetry(telemetry, case, sample, timeout=10, description='first sample of scenario')
        deadline = time.monotonic() + 15
        state = None
        while True:
            state = latest_telemetry_sample(telemetry, case, sample)
            if state and (not expect_playing or state.get('playing') and state.get('ready', 0) >= 3 and state.get('position', 0) > .2): break
            assert time.monotonic() < deadline, {'state': state, 'requests': result['requests'][-10:]}
            time.sleep(.2)
        if login:
            assert state['document'] == before_login['document'], 'Authentication replaced the document'
            assert state['position'] >= before_login['position'] - .5, (before_login, state)
        for _ in range(6):
            if ux.match(ux.nodes()[0], 'Edit address') is not None: break
            ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.3)
        ux.expect('Edit address')
        if login:
            state = dict(state, dialogBeforeSample=dialog_before_sample)
        return state

    fixtures = ExitStack()
    try:
        for port in ([PORT, TLS_PORT] if 'tls' in cases else [PORT]):
            fixtures.enter_context(fixture_server(port, Handler, tls=port == TLS_PORT))
            fixtures.enter_context(reverse_fixture_port(ux.adb, port))
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        # Wait for the browser before delivering a VIEW intent. A navigation homepage
        # has its own search field and hides the address bar; Menu exists in both
        # homepage and restored-page layouts. Startup failures still clean up servers.
        ux.launch(); ux.expect('Menu', timeout=10); time.sleep(1)
        prompted = set()
        for name in cases:
            case = name + '-' + str(time.time_ns())
            if name == 'range':
                failed_ranges[case] = threading.Event()
            ux.launch(BASE + '/watch?case=' + case); ux.expect('Network media fixture')
            if name == 'cookies':
                ux.tap('Native redirect'); ux.expect('Cookie returned')
                ux.launch(BASE + '/watch?case=' + case); ux.expect('Network media fixture')
            ux.tap('Detect media'); time.sleep(.3)
            ux.menu_item('Cast'); ux.expect('Choose media to cast'); armed.add(case)
            labels = base64.b64encode(json.dumps(sorted(ux.resource_labels('cast_play'))).encode()).decode()
            receipt = ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
                             'com.purebrowser.validation.FastUiDump', 'tapInRow', ' · media.mp4', labels)
            assert 'Tapped row action' in receipt, receipt
            if name.startswith('auth') and name not in prompted:
                prompted.add(name)
                ux.expect('Authentication required'); set_text('test', 'ui_username'); set_text('pure', 'ui_password')
                ux.tap('Sign in', wait_for='Authentication required', present=False)
            elif name == 'tls' and name not in prompted:
                prompted.add(name)
                ux.expect('SSL certificate verification failed'); ux.tap('Continue anyway (unsafe)')
            if name == 'cookies':
                ux.expect('Cookie returned', timeout=15)
                returns = [e for e in result['requests'] if e['case'] == case and e['path'] == '/cookie-final.mp4']
                assert {e['armed'] for e in returns if e['status'] == 200} == {False, True}, returns
                hops = [e for e in result['requests'] if e['case'] == case and e['path'] == '/cookie-hop']
                assert len(hops) >= 2 and all('return_' not in e['cookie'] for e in hops), hops
                result['checks'].append({'case': name, 'nativeAndIntercepted': True})
                print('PASS:', name, flush=True)
                continue
            state = probe(case)
            if name == 'reauth':
                renewed.add(case)
                start = len(result['requests'])
                after = probe(case, reset=True, login=True)
                assert after['document'] == state['document'], 'Authentication reloaded the media document'
                requests = [e for e in result['requests'][start:] if e['case'] == case]
                assert any(e.get('status') == 401 and e['range'] for e in requests), requests
                assert any(e.get('status') == 206 and e['authenticated'] for e in requests), requests
                assert all(e['range'] for e in requests), 'Authentication made a new document request'
                result['checks'].append({'case': name, 'before': state, 'after': after})
                print('PASS:', name, flush=True)
                continue
            initial_document = state['document']
            state = probe(case, seek=True, expect_playing=name != 'range')
            if name == 'range':
                assert state.get('video'), state
                state = check_failed_seek(result['requests'], telemetry, case, state['sample'], initial_document)
            else:
                requests = [e for e in result['requests'] if e['case'] == case and e['armed']]
                assert any(e['range'] and e.get('status') == 206 for e in requests), requests
                assert not any(e.get('status') == 403 for e in requests), requests
            result['checks'].append({'case': name, 'state': state})
            print('PASS:', name, flush=True)
    except Exception as error:
        result['error'] = repr(error); raise
    finally:
        for gate in failed_ranges.values():
            gate.set()
        try:
            (ROOT / ('results/media-network-' + serial + '.json')).write_text(json.dumps(result, indent=2), encoding='utf-8')
        finally:
            fixtures.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--cases', nargs='+', choices=['auth', 'auth-redirect', 'reauth', 'tls', 'range', 'cookies'], default=['auth', 'auth', 'auth-redirect', 'reauth', 'tls', 'tls', 'range', 'cookies'])
    args = parser.parse_args()
    run(args.serial, args.cases)
