#!/usr/bin/env python3
"""Keep long menu identities and 48dp quick actions together on a dedicated emulator."""
import argparse
import html
import http.server
import importlib.util
import json
from pathlib import Path
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    original_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale').strip()
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0], 'checks': []}
    title = ['Short title']

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = ("<!doctype html><meta charset='utf-8'><meta name='viewport' content='width=device-width'>"
                    '<title>' + html.escape(title[0]) + '</title><h1>Menu summary fixture</h1>').encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    port = server.server_port
    try:
        ux.adb('reverse', f'tcp:{port}', f'tcp:{port}')
        ux.launch()
        ux.adb('shell', 'wm', 'density', '320')
        for width, scale, dark in ((320, 1, False), (360, 1, False), (390, 1.1, False),
                                   (412, 1, False), (320, 2, True)):
            ux.adb('shell', 'wm', 'size', f'{width*2}x1800')
            ux.adb('shell', 'settings', 'put', 'system', 'font_scale', str(scale))
            ux.adb('shell', 'cmd', 'uimode', 'night', 'yes' if dark else 'no')
            for host in ('localhost', 'menu-summary-long-hostname.localhost'):
                baseline = None
                for long in (False, True):
                    title[0] = ('很长的网页标题 Long webpage title with spaces ' * 12).strip() if long else '网页标题 Title'
                    ux.launch(f'http://{host}:{port}/?case={time.time_ns()}')
                    ux.expect('Menu summary fixture')
                    ux.tap_resource('cd_menu')
                    root = ux.expect_menu()
                    time.sleep(.4)
                    root, _ = ux.snapshot(args.output / f'{width}-{scale}-{host}-{long}')
                    parents = {child: parent for parent in root.iter() for child in parent}
                    def action(key):
                        node = next(n for n in root.iter('node') if n.get('content-desc') in ux.resource_labels(key))
                        while node.get('clickable') != 'true':
                            node = parents[node]
                        return ux.bounds(node)
                    text = ux.bounds(next(n for n in root.iter('node') if n.get('text') == title[0]))
                    domain = ux.bounds(next(n for n in root.iter('node') if n.get('text') == host))
                    actions = [action(key) for key in ('menu_add_bookmark', 'menu_share_page', 'menu_page_qr')]
                    for x1, y1, x2, y2 in actions:
                        assert x2-x1 >= 96 and y2-y1 >= 96 and 0 <= x1 < x2 <= width*2, actions
                        assert y1 < text[3] and y2 > text[1], 'Quick action moved below title'
                    assert text[2] <= actions[0][0] and domain[2] <= actions[0][0], 'Text overlaps quick actions'
                    if width == 320 and long and host != 'localhost':
                        # The fixture has no site icon. Its long title and host should recover
                        # the space previously used by the decorative globe at this width.
                        assert text[2] - text[0] >= 2 * 100 and domain[2] - domain[0] >= 2 * 85, (
                            'Narrow summary has too little room for the site identity', text, domain)
                    geometry = {'titleHeight': text[3]-text[1], 'hostHeight': domain[3]-domain[1],
                                'titleTop': text[1], 'actions': actions}
                    if baseline is None:
                        baseline = geometry
                    else:
                        assert geometry == baseline, ('Long title changed summary geometry', baseline, geometry)
                    ux.adb('shell', 'input', 'keyevent', '4')
                row = {'widthDp': width, 'fontScale': scale, 'dark': dark, 'host': host, **baseline}
                report['checks'].append(row)
                print('PASS', json.dumps(row), flush=True)
        report['passed'] = True
    finally:
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.adb('shell', 'wm', 'size', 'reset')
        ux.adb('shell', 'wm', 'density', 'reset')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', original_font)
        ux.adb('shell', 'cmd', 'uimode', 'night', 'auto')
        ux.adb('reverse', '--remove', f'tcp:{port}')
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)
        (args.output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
