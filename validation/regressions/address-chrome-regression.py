#!/usr/bin/env python3
"""Stable bottom address bar, outer progress and adaptive layout on a dedicated emulator."""
import argparse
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


def address_horizontal_geometry(window, density_dpi):
    """Return 18dp editor edges and full-width row edges in the measured app window."""
    assert len(window) == 4 and window[2] > window[0], 'Unexpected app window bounds: ' + repr(window)
    assert density_dpi > 0, 'Unexpected display density: ' + repr(density_dpi)
    inset = (18 * density_dpi + 80) // 160  # Dp.roundToPx(): nearest positive pixel.
    assert window[2] - window[0] > 2 * inset, 'App window is too narrow for the address editor'
    return (window[0] + inset, window[2] - inset), (window[0], window[2])


def app_window_bounds(root, node, package):
    parents = {child: parent for parent in root.iter('node') for child in parent}
    window = node
    while window in parents:
        window = parents[window]
    assert window.get('package') == package, 'Address field is not inside the expected app window'
    return ux.bounds(window)


def read_appop(ux, package):
    raw = ux.adb('shell', 'appops', 'get', package, 'REQUEST_INSTALL_PACKAGES')
    mode = re.search(r'(?im)^\s*(?:(?:REQUEST_INSTALL_PACKAGES|Default mode):\s*)?'
                     r'(allow|deny|ignore|default|foreground)\b', raw)
    if mode:
        return mode.group(1).lower()
    if raw.strip() == 'No operations.':
        return 'default'
    raise AssertionError('Cannot read REQUEST_INSTALL_PACKAGES mode: ' + raw)


def notification_granted(ux, package):
    dump = ux.adb('shell', 'pm', 'dump', package)
    match = re.search(r'android\.permission\.POST_NOTIFICATIONS:\s+granted=(true|false)', dump)
    return match.group(1) == 'true' if match else None


def restore_setting(ux, key, value):
    if value in (None, '', 'null'):
        ux.adb('shell', 'settings', 'delete', 'system', key)
    else:
        ux.adb('shell', 'settings', 'put', 'system', key, value)


def read_toolbar_bottom(ux, labels):
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch('about:blank')
    ux.open_settings(labels['settings_appearance_operation'])
    ux.tap(labels['toolbar_position'])
    root, _ = ux.nodes()
    bottom = next(n for n in root.iter('node') if n.get('checkable') == 'true'
                  and ux.match(n, labels['toolbar_bottom']) is not None).get('checked') == 'true'
    ux.adb('shell', 'input', 'keyevent', '4')
    return bottom


def restore_toolbar_bottom(ux, labels, bottom):
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch('about:blank')
    ux.open_settings(labels['settings_appearance_operation'])
    ux.tap(labels['toolbar_position'])
    root, _ = ux.nodes()
    current = next(n for n in root.iter('node') if n.get('checkable') == 'true'
                   and ux.match(n, labels['toolbar_bottom']) is not None).get('checked') == 'true'
    if current != bottom:
        ux.tap(labels['toolbar_bottom' if bottom else 'toolbar_top'])
    verified = read_toolbar_bottom(ux, labels)
    assert verified == bottom, 'Toolbar position was not restored'


def cleanup_run(ux, labels, state, reverse_created, server):
    """Restore display, night mode, toolbar, AppOp, notification and reverse independently."""
    package = ux.PACKAGE
    steps = [
        ('wm-size', lambda: ux.adb('shell', 'wm', 'size', state['size'])),
        ('wm-density', lambda: ux.adb('shell', 'wm', 'density', state['density'])),
        ('font-scale', lambda: restore_setting(ux, 'font_scale', state['font'])),
        ('night-mode', lambda: ux.adb('shell', 'cmd', 'uimode', 'night', state['night'])),
        ('force-stop', lambda: ux.adb('shell', 'am', 'force-stop', package)),
        ('appop-install', lambda: ux.adb('shell', 'appops', 'set', package, 'REQUEST_INSTALL_PACKAGES', state['appop'])),
    ]
    if state.get('notifications') is not None and state['sdk'] >= 33:
        steps.append(('notifications', lambda: ux.adb(
            'shell', 'pm', 'grant' if state['notifications'] else 'revoke', package,
            'android.permission.POST_NOTIFICATIONS')))
    if state.get('bottom') is not None:
        steps.append(('toolbar-position', lambda: restore_toolbar_bottom(ux, labels, state['bottom'])))
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8879')))
    if server is not None:
        steps.append(('server-shutdown', server.shutdown))
        steps.append(('server-close', server.server_close))
    cleanup_errors = ux.run_cleanup(steps)

    unconfirmed = []
    try:
        if ux.adb('shell', 'cmd', 'uimode', 'night').split(':')[-1].strip() != state['night']:
            unconfirmed.append('night-mode')
    except Exception:
        unconfirmed.append('night-mode')
    try:
        if read_appop(ux, package) != state['appop']:
            unconfirmed.append('appop-install')
    except Exception:
        unconfirmed.append('appop-install')
    failed_steps = {item['step'] for item in cleanup_errors}
    for name in ('toolbar-position', 'notifications', 'font-scale'):
        if name in failed_steps:
            unconfirmed.append(name)
    if reverse_created:
        try:
            if ux.reverse_mapped(8879):
                unconfirmed.append('reverse tcp:8879')
        except Exception:
            unconfirmed.append('reverse tcp:8879')
    return cleanup_errors, unconfirmed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    labels = ux.resource_strings('values')
    original_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    original_bottom = None
    checks = []
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0], 'checks': checks}
    sdk = int(ux.adb('shell', 'getprop', 'ro.build.version.sdk'))
    size_raw = ux.adb('shell', 'wm', 'size')
    density_raw = ux.adb('shell', 'wm', 'density')
    size_match = re.search(r'Override size: (\S+)', size_raw)
    density_match = re.search(r'Override density: (\S+)', density_raw)
    cleanup_state = {
        'font': original_font,
        'size': size_match.group(1) if size_match else 'reset',
        'density': density_match.group(1) if density_match else 'reset',
        'night': ux.adb('shell', 'cmd', 'uimode', 'night').split(':')[-1].strip(),
        'appop': read_appop(ux, args.package),
        'notifications': notification_granted(ux, args.package) if sdk >= 33 else None,
        'sdk': sdk,
        'bottom': None,
    }
    server = None
    reverse_created = False

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path.startswith('/hold'):
                # No response headers yet: keeps the browser's real loading progress visible.
                time.sleep(12)
                body = b''
            else:
                body = ("<!doctype html><meta name='viewport' content='width=device-width'><title>Address chrome fixture</title>"
                        "<body style='margin:0;background:#ddd'><h1>Address chrome fixture</h1>" +
                        ''.join('<p style="height:100px">Row %d</p>' % i for i in range(50))).encode()
            try:
                self.send_response(200); self.send_header('Content-Length', str(len(body)))
                self.send_header('Content-Type', 'text/html'); self.end_headers(); self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError): pass
        def log_message(self, *_): pass

    def snapshot(name):
        time.sleep(.4)
        root, _ = ux.snapshot(args.output / name)
        return root
    def record(text): checks.append(text); print('PASS', text, flush=True)
    def page():
        ux.launch('http://127.0.0.1:8879/page'); ux.expect('Address chrome fixture')
    def position(bottom):
        ux.open_settings(labels['settings_appearance_operation'])
        ux.tap(labels['toolbar_position']); ux.tap(labels['toolbar_bottom' if bottom else 'toolbar_top'])
        page()
    def scroll(up):
        x1, y1, x2, y2 = ux.bounds(ux.web_view())
        high, low = y1 + (y2-y1)//4, y1 + 3*(y2-y1)//4
        ux.adb('shell', 'input', 'swipe', str((x1+x2)//2), str(low if up else high),
               str((x1+x2)//2), str(high if up else low), '500')
    def address(root):
        node = ux.address_button(root)
        assert node is not None, 'Address button missing'
        return node
    def input_text(text):
        ux.set_text(text)
    try:
        reverse_created = ux.acquire_reverse(8879)
        server = http.server.ThreadingHTTPServer(('127.0.0.1', 8879), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        ux.adb('shell', 'wm', 'density', '480')
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.launch(); page()
        # The matrix ends in bottom-address mode; preserve the layout this run found so the next
        # stage on this reused emulator starts where it left off. Re-tapping the selected option
        # only closes the picker.
        ux.open_settings(labels['settings_appearance_operation'])
        ux.tap(labels['toolbar_position'])
        root, _ = ux.nodes()
        original_bottom = next(n for n in root.iter('node') if n.get('checkable') == 'true'
                               and ux.match(n, labels['toolbar_bottom']) is not None).get('checked') == 'true'
        cleanup_state['bottom'] = original_bottom
        ux.tap(labels['toolbar_bottom' if original_bottom else 'toolbar_top'])
        page()
        for bottom in (False, True):
            position(bottom)
            name = 'bottom' if bottom else 'top'
            root = snapshot(name + '-rest'); before = ux.bounds(address(root))
            # Both editors retain an 18dp inset; candidate rows use the full width.
            ux.tap_node(address(root))
            input_text('127.0.0.1:8879/page')
            root = snapshot(name + '-editing')
            finish = ux.match(root, labels['ui_finish_address_editing'])
            assert finish is not None and finish.get('clickable') == 'true', 'Address editor background has no named action'
            assert ux.match(root, labels['ui_search'].replace('%1$s', '127.0.0.1:8879/page')) is not None
            field = next(n for n in root.iter('node') if n.get('content-desc') == labels['ui_address_field'])
            parents = {child: parent for parent in root.iter() for child in parent}
            # The editable text node excludes Clear/Go; measure their shared input container.
            editor = field
            while ux.match(editor, labels['omnibar_visit']) is None: editor = parents[editor]
            window = app_window_bounds(root, field, args.package)
            densities = re.findall(r'(?m)^(?:Physical|Override) density:\s*(\d+)\s*$',
                                   ux.adb('shell', 'wm', 'density'))
            assert densities, 'Cannot read the current display density'
            expected_editor, expected_row = address_horizontal_geometry(window, int(densities[-1]))
            assert (ux.bounds(editor)[0], ux.bounds(editor)[2]) == expected_editor, (ux.bounds(editor), expected_editor)
            fill = next(n for n in root.iter('node') if n.get('content-desc', '').startswith(labels['suggestion_fill'].split('%1$s')[0]))
            row = parents[fill]
            while row.get('clickable') != 'true' or ux.bounds(row)[2] - ux.bounds(row)[0] < 500: row = parents[row]
            assert (ux.bounds(row)[0], ux.bounds(row)[2]) == expected_row, (ux.bounds(row), expected_row)
            ux.tap_node(fill)
            edited = next(n for n in ux.nodes()[0].iter('node') if n.get('class') == 'android.widget.EditText')
            assert edited.get('focused') == 'true' and '127.0.0.1' in edited.get('text', ''), edited.attrib
            ux.tap_resource('omnibar_visit'); ux.expect('Address chrome fixture')
            record(name + ' editor has 18dp margins and full-width suggestions; fill keeps editing; schemeless loopback loads over HTTP')
            ux.tap_node(address(ux.nodes()[0])); input_text('')
            ux.tap(labels['ui_finish_address_editing'])
            ux.expect(labels['ui_finish_address_editing'], present=False)
            ux.expect('Address chrome fixture')
            record(name + ' address editor background is named and exits editing in place')
            ux.launch('about:blank'); page()
            ux.tap_node(address(ux.nodes()[0])); input_text('Address chrome fixture')
            root = snapshot(name + '-history-suggestions')
            assert ux.match(root, labels['ui_search'].replace('%1$s', 'Address chrome fixture')) is None
            assert ux.match(root, 'http://127.0.0.1:8879/page') is not None
            assert not any(n.get('text', '').isdigit() for n in root.iter('node')), 'Visit-count badge remains visible'
            input_text('mailto:hello@example.com')
            root = snapshot(name + '-non-web-input')
            assert ux.match(root, labels['ui_search'].replace('%1$s', 'mailto:hello@example.com')) is None
            record(name + ' keywords and non-web schemes omit the redundant search action; history has no visit-count badge')
            input_text('127.0.0.1:8879/page')
            ux.tap_resource('omnibar_visit'); ux.expect('Address chrome fixture')
            if bottom:
                ux.tap_resource('cd_menu')
                root = ux.expect_menu()
                assert ux.match(root, labels['ui_ad_filtering']) is not None, 'Menu and settings use different ad filtering names'
                card = next(n for n in root.iter('node') if ux.visible(n) and n.get('clickable') == 'true'
                    and n.get('enabled') == 'true' and sum(c.get('class') == 'android.widget.TextView' and ux.visible(c) for c in n.iter('node')) >= 2)
                ux.tap_node(card)
            else: ux.tap(labels['ui_insecure_connection'])
            ux.expect(labels['site_settings']); ux.expect(labels['view_ssl_certificate'], present=False)
            snapshot(name + '-site-overview')
            ux.tap(labels['site_settings']); ux.expect('JavaScript'); snapshot(name + '-site-settings')
            record(name + ' site overview exposes settings without an empty HTTP certificate entry')
            page()
            if bottom:
                scroll(True); after = snapshot('bottom-scrolled')
                assert ux.bounds(address(after)) == before, 'Bottom address changed layout during scroll'
                scroll(False); assert ux.bounds(address(ux.nodes()[0])) == before
                record('bottom address remains present and stationary in both scroll directions after switching from top')
            ux.launch('http://127.0.0.1:8879/hold?' + name)
            root = snapshot(name + '-progress')
            progress = next(n for n in root.iter('node') if n.get('class') == 'android.widget.ProgressBar')
            bar = ux.bounds(progress); web = ux.bounds(ux.web_view())
            assert bar[0] == web[0] and bar[2] == web[2], (bar, web)
            record(name + ' progress spans the full page-facing bar width; screenshot records vertical edge')
            page()
        for scale in (1.0, 1.1):
            ux.adb('shell', 'settings', 'put', 'system', 'font_scale', str(scale))
            ux.launch('about:blank'); ux.tap_resource('cd_menu')
            root = snapshot('menu-font-' + str(scale))
            title = next(n for n in root.iter('node') if n.get('text') in ux.resource_labels('app_name'))
            action = next(n for n in root.iter('node') if n.get('content-desc') in ux.resource_labels('menu_add_bookmark'))
            ty1, ty2 = ux.bounds(title)[1::2]; ay1, ay2 = ux.bounds(action)[1::2]
            assert ay1 < ty2 + 40 and ay2 > ty1, (title.attrib, action.attrib)
            ux.adb('shell', 'input', 'keyevent', '4')
        record('short menu summary remains on one row at 100% and 110% font')
        for width, font, dark in ((320, 1, False), (359, 1, False), (360, 1, False),
                (390, 1, False), (412, 1, False), (599, 1, False), (600, 1, False),
                (360, 1.5, False), (360, 2, False), (320, 2, False), (360, 1, True)):
            ux.adb('shell', 'wm', 'density', '320'); ux.adb('shell', 'wm', 'size', str(width*2)+'x1600')
            ux.adb('shell', 'settings', 'put', 'system', 'font_scale', str(font))
            ux.adb('shell', 'cmd', 'uimode', 'night', 'yes' if dark else 'no')
            page(); root = snapshot('bottom-%s-%s-%s' % (width, font, dark))
            phone_row = 360 <= width < 600 and font <= 1.5
            for key in ('cd_forward', 'cd_home'):
                assert (ux.match(root, labels[key]) is not None) == (not phone_row), (width, font, key)
            parents = {child: parent for parent in root.iter() for child in parent}
            actions = [ux.match(root, labels[key]) for key in ('cd_back', 'cd_menu')]
            tabs_prefix, _, tabs_suffix = labels['tabs_count'].partition('%1$d')
            actions.append(next(n for n in root.iter('node')
                if n.get('content-desc', '').startswith(tabs_prefix)
                and n.get('content-desc', '').endswith(tabs_suffix)))
            for index, action in enumerate(actions):
                while action.get('clickable') != 'true': action = parents[action]
                actions[index] = action
            for action in actions:
                x1, y1, x2, y2 = ux.bounds(action)
                assert x2-x1 >= 96 and y2-y1 >= 96 and 0 <= x1 < x2 <= width*2, action.attrib
            # The painted capsule has no accessibility node. Its text action and
            # refresh target remain separate; exact capsule geometry is in CompactUiTest.
            ax1, ay1, ax2, ay2 = ux.bounds(address(root))
            refresh = ux.match(root, labels['cd_reload'])
            while refresh.get('clickable') != 'true': refresh = parents[refresh]
            rx1, ry1, rx2, ry2 = ux.bounds(refresh)
            bx1, by1, bx2, by2 = ux.bounds(actions[0])
            if phone_row:
                assert ay1 < by2 and ay2 > by1, 'Phone dock unexpectedly wrapped'
                assert ax1-bx2 >= 24 and rx2 == (width-116)*2, (ux.bounds(address(root)), ux.bounds(refresh))
            elif width < 360 or font > 1.5:
                assert rx2 == width*2-16 and by1-ay2 == 16, (ux.bounds(refresh), ux.bounds(actions[0]))
            else:
                assert ay1 < by2 and ay2 > by1, 'Wide dock unexpectedly wrapped'
            scroll(True); address(ux.nodes()[0])
            record('bottom address and navigation reachable at %s dp, font %s, dark %s' % (width, font, dark))
    except Exception as error:
        report['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup_errors, unconfirmed = cleanup_run(ux, labels, cleanup_state, reverse_created, server)
        report['cleanupErrors'] = cleanup_errors
        report['unconfirmed'] = unconfirmed
        report['passed'] = not primary and not cleanup_errors and not unconfirmed
        try:
            (args.output / 'report.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Address-chrome cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))


if __name__ == '__main__': main()
