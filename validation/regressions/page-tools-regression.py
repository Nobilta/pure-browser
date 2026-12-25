#!/usr/bin/env python3
"""Native offline archives on a dedicated Debug emulator."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import subprocess
import threading
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--package', default='com.purebrowser.debug')
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--layout-only', action='store_true')
args = parser.parse_args()
assert args.serial.startswith('emulator-') and args.package.endswith('.debug')
ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
args.output.mkdir(parents=True, exist_ok=True)
PORT = 8881
BASE = f'http://127.0.0.1:{PORT}'
hits = []
checks = []
result = {'passed': False, 'checks': checks}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_): pass
    def reply(self, body, mime):
        self.send_response(200); self.send_header('Content-Type', mime)
        self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        hits.append(self.path)
        if self.path.startswith('/reader'):
            self.reply((ROOT / 'fixtures/reader-fixture.html').read_bytes().replace(b'/fixture-image.png', b'/image.svg'), 'text/html; charset=utf-8')
        elif self.path.startswith('/image'):
            self.reply(b'<svg xmlns="http://www.w3.org/2000/svg" width="160" height="80"><rect width="160" height="80" fill="green"/></svg>', 'image/svg+xml')
        else:
            self.reply(('''<!doctype html><meta name="viewport" content="width=device-width"><title>Archive Article QA</title>
                <style>body{font:20px sans-serif;background:#fff;color:#123456}p{line-height:1.8}</style>
                <h1>Offline article</h1><p id="paragraph">This article should remain readable without a network connection.</p>
                <img id="photo" src="/image.svg"><p>End of saved article.</p><a href="/linked">Open original link</a>
                <script>window.pageToken=Math.random().toString(36);document.body.dataset.token=pageToken;</script>''').encode(), 'text/html; charset=utf-8')


server = ThreadingHTTPServer(('127.0.0.1', PORT), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()


def wait(condition, timeout=20):
    deadline = time.monotonic() + timeout
    while True:
        value = condition()
        if isinstance(value, ET.Element) or value: return value
        assert time.monotonic() < deadline, 'Condition timed out'
        time.sleep(.2)


def record(text):
    checks.append(text); print('PASS:', text, flush=True)


def tap(key):
    if key == 'cd_menu' and ux.menu_open(ux.nodes()[0]):
        return  # Returning from Downloads can leave its parent menu open.
    if key in ('menu_more_tools', 'menu_save_page'):
        ux.menu_item(ux._translations[0][key]); return
    ux.tap(ux._translations[0][key])
def back(): ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.4)


def evaluate(expression):
    pid = ux.adb('shell', 'pidof', args.package).strip()
    port = ux.adb('forward', 'tcp:0', 'localabstract:webview_devtools_remote_' + pid)
    try:
        raw = subprocess.check_output(['node', '--input-type=module', '-e', '''
const pages = await (await fetch('http://127.0.0.1:' + process.argv[1] + '/json')).json();
const visible = pages.filter(p => { const d = JSON.parse(p.description); return d.visible && d.attached; })
    .sort((a,b)=>JSON.parse(b.description).screenY-JSON.parse(a.description).screenY);
const results = [];
for (const page of visible) {
    const ws = new WebSocket(page.webSocketDebuggerUrl);
    const opened = await new Promise(r=>{ws.onopen=()=>r(true);ws.onclose=ws.onerror=()=>r(false)});
    if (!opened) continue; // A dismissed archive activity can disappear after target enumeration.
    const value = await new Promise(r=>{ws.onmessage=e=>{let x=JSON.parse(e.data);if(x.id===1)r(x.result?.result?.value)};
    ws.onclose=ws.onerror=()=>r(null);
    ws.send(JSON.stringify({id:1,method:'Runtime.evaluate',params:{
        expression:'({reader:!!document.getElementById("__pure_reader"),value:('+process.argv[2]+')})',returnByValue:true}}))});
    ws.close(); if(value) results.push(value);
}
const current = results.find(value=>value.reader) ?? results[0];
process.stdout.write(JSON.stringify(current?.value??null));
''', port, expression], text=True, encoding="utf-8", timeout=15)
        return json.loads(raw)
    finally: ux.adb('forward', '--remove', 'tcp:' + port)


def archive_action():
    reader = evaluate('!!document.getElementById("__pure_reader")')
    tap('cd_menu')
    if reader:
        ux.tap(ux._translations[0]['menu_save_page'])
    else:
        ux.expect_menu(); tap('menu_more_tools'); tap('menu_save_page')
    ux.expect(ux._translations[0]['download_confirm_title'])


def records():
    return ux.download_records(ux.adb('shell', 'run-as', args.package, 'cat', 'shared_prefs/downloads.xml'))


def shot(name):
    (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')
    (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))


def archive_record():
    existing = {r['id'] for r in records()}
    archive_action(); tap('download_confirm_action')
    return wait(lambda: next((r for r in records() if r['id'] not in existing and r['status'] == 'COMPLETED'), None))


try:
    installed = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    result['apkSha256'] = ux.adb('shell', 'sha256sum', installed).split()[0]
    ux.adb('shell', 'pm', 'clear', args.package)
    time.sleep(1)  # Package-data clearing finishes removing its old activity asynchronously.
    ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', 'en')
    ux.adb('reverse', f'tcp:{PORT}', f'tcp:{PORT}')
    if not args.layout_only:
        ux.launch(BASE + '/article')
        wait(lambda: evaluate('window.pageToken'))
        archive_action(); shot('save-confirmation'); tap('action_cancel')
        wait(lambda: not ux.adb('shell', 'run-as', args.package, 'find', 'cache/web-capture', '-name', 'page-*.mhtml').strip())
        record('Cancelling the save removes its temporary archive')
        archive_action(); tap('download_confirm_action')
        completed = wait(lambda: next((r for r in records() if r['status'] == 'COMPLETED'), None))
        result['record'] = completed
        # Remove the network forwarding, then open through the actual completed download row.
        ux.adb('reverse', '--remove', f'tcp:{PORT}')
        tap('cd_menu'); ux.expect_menu(); tap('menu_downloads')
        ux.tap(completed['filename'])
        wait(lambda: 'PageArchiveActivity' in ux.adb('shell', 'dumpsys', 'activity', 'activities'))
        wait(lambda: evaluate('document.getElementById("paragraph")?.textContent') is not None)
        content = evaluate('({text:document.body.innerText,image:document.getElementById("photo").naturalWidth,color:getComputedStyle(document.body).color,script:window.pageToken??null})')
        assert 'without a network connection' in content['text'], content
        assert content['image'] == 160 and content['color'] == 'rgb(18, 52, 86)', content
        assert content['script'] is None, content
        shot('offline-viewer')
        record('Completed download opens offline with text, image and CSS; saved scripts do not execute')
        prior = len(hits)
        time.sleep(.5); assert len(hits) == prior
        ux.adb('reverse', f'tcp:{PORT}', f'tcp:{PORT}')
        ux.tap('Open original link')
        wait(lambda: evaluate('location.pathname === "/linked" && document.readyState === "complete"'))
        record('A user-selected archive link opens as an ordinary browser page')
        ux.launch(BASE + '/reader'); ux.expect('Reader fixture')
        tap('cd_menu'); ux.expect_menu(); tap('reader_mode')
        wait(lambda: evaluate('!!document.getElementById("__pure_reader")'))
        reader = archive_record()
        back()  # Leave the independent reader before opening browser downloads.
        tap('cd_menu'); ux.expect_menu(); tap('menu_downloads'); ux.tap(reader['filename'])
        wait(lambda: evaluate('!!document.getElementById("__pure_reader")'))
        assert 'Reader final row stays visible' in evaluate('document.body.innerText')
        record('Saving reader mode retains the extracted article through the final paragraph')
        back(); back()
        tap('cd_menu'); ux.expect_menu(); tap('menu_incognito_short')
        ux.launch(BASE + '/private'); wait(lambda: evaluate('window.pageToken'))
        private = archive_record()
        tap('cd_menu'); ux.expect_menu(); tap('menu_incognito_exit_short')
        assert any(r['id'] == private['id'] and r['status'] == 'COMPLETED' for r in records())
        tap('cd_menu'); ux.expect_menu(); tap('menu_downloads'); ux.tap(private['filename'])
        wait(lambda: evaluate('document.getElementById("paragraph")?.textContent') is not None)
        record('Explicitly saved incognito archives remain readable after leaving incognito')
        back(); back()
    ux.adb('shell', 'wm', 'density', '540')  # 1080 px / 3.375 = 320 dp
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
    ux.adb('shell', 'cmd', 'uimode', 'night', 'yes')
    for language in ['en', 'zh-CN', 'zh-TW']:
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', language)
        ux.launch(BASE + '/layout'); wait(lambda: evaluate('window.pageToken'))
        archive_action(); shot('save-320-200-' + language); tap('action_cancel')
    record('Save confirmation remains usable at 320 dp / 200% font in three languages')
    result['passed'] = True
except Exception as error:
    result['error'] = repr(error)
    shot('failure')
    raise
finally:
    ux.adb('shell', 'wm', 'density', 'reset')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
    ux.adb('shell', 'cmd', 'uimode', 'night', 'no')
    ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', 'en')
    subprocess.run([*ux.ADB, 'reverse', '--remove', f'tcp:{PORT}'], check=False)
    server.shutdown(); server.server_close()
    (args.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
