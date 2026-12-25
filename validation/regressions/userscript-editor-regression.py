#!/usr/bin/env python3
"""Edit installed full sources through real UI; verify persisted bytes, state and update URL."""
import argparse
import http.server
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('features', ROOT / 'validation/regressions/features-regression.py')
features = importlib.util.module_from_spec(spec)
spec.loader.exec_module(features)
ux = features.ux


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.PACKAGE = args.package
    r = features.Regression(args.serial, 'script-editor', args.output)
    strings = ux._translations[0]
    name = 'Pure editor ' + r.case
    header = ('// ==UserScript==\n// @name ' + name + '\n// @namespace pure.validation\n'
              '// @match https://example.com/*\n// @grant GM_getValue\n// @grant GM_setValue\n// ==/UserScript==\n')
    small = header + '// full source line\n' * 400 + "const ending = 'before';\n"
    large_name = name + ' large'
    large = header.replace(name, large_name) + '/*' + '汉😀\n' * 280_000 + "*/\nconst ending = 'before';\n"
    fixture = [small]
    next_download = threading.Event()
    next_name = name + ' next'
    preview_requests = []
    page_requests = []
    html = r.output / ('editor-' + r.case + '.html')
    device_html = '/sdcard/Download/' + html.name
    local_label = 'Local editor test ' + r.case
    link_label = 'External editor test ' + r.case

    def night_mode():
        return ux.adb('shell', 'cmd', 'uimode', 'night').split(':')[-1].strip()

    old_night = night_mode()

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def do_GET(self):
            content_type = 'application/javascript; charset=utf-8'
            if self.path == '/':
                content_type = 'text/html; charset=utf-8'
                body = b"""<meta name="viewport" content="width=device-width">
                    <a style="display:block;padding:26px" href="/editor.user.js">Open test script</a>
                    <script>fetch('/next').then(() => {
                        const link = document.createElement('a')
                        link.href = '/next.user.js'
                        document.body.appendChild(link)
                        link.click()
                    })</script>"""
                # Rebuilding the Activity also reloads this page. Trigger the request just once.
                if next_download.is_set():
                    body = body.partition(b'<script>')[0]
            elif self.path == '/external':
                page_requests.append(self.path)
                content_type = 'text/html; charset=utf-8'
                body = ('<p>' + link_label + '</p>').encode()
            elif self.path == '/next':
                if not next_download.wait(90):
                    self.send_error(408)
                    return
                body = b'ok'
            elif self.path == '/next.user.js':
                if self.headers.get('User-Agent') == 'PureBrowser':
                    preview_requests.append(self.path)
                body = header.replace(name, next_name).encode()
            else:
                body = fixture[0].encode()
            self.send_response(200)
            self.send_header('Content-Type', content_type)
            if self.path.endswith('.user.js') and 'Mozilla' in self.headers.get('User-Agent', ''):
                self.send_header('Content-Disposition', 'attachment; filename="' + self.path[1:] + '"')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    port = server.server_port
    url = f'http://127.0.0.1:{port}/editor.user.js'

    def manifest():
        return json.loads(ux.adb('shell', 'su', '0', 'cat', f'/data/user/0/{ux.PACKAGE}/files/userscripts/scripts.json'))

    def saved(source):
        rows = manifest()
        for row in rows:
            if row['source'] == source:
                assert row['url'] == url, 'Editing lost the update URL'
                return row
        header = source.partition('// ==/UserScript==')[0]
        actual = next((row['source'] for row in rows if row['source'].startswith(header)), None)
        assert actual is not None, 'Edited script missing from the saved manifest'
        raise AssertionError(f'Saved source differs: expected {len(source)} characters ending {source[-40:]!r}, '
                             f'got {len(actual)} ending {actual[-40:]!r}')

    def editor_field():
        deadline = time.monotonic() + 10
        while True:
            field = next((n for n in ux.nodes()[0].iter('node') if n.get('class') == 'android.widget.EditText'), None)
            if field is not None:
                return field
            assert time.monotonic() < deadline, 'Editor did not become visible'
            time.sleep(.2)

    def wait_large_editor(action):
        # During the native layout of 280,000 lines Android may report no active root.
        # Poll the window probe without disabling it for the remainder of this scenario.
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            try:
                root, _ = ux.window_nodes()
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                continue
            if ux.match(root, strings[action]) is not None and any(
                    n.get('class') == 'android.widget.EditText' and ux.visible(n)
                    for n in root.iter('node')):
                return
            time.sleep(.2)
        raise AssertionError('Large editor did not become interactive: ' + strings[action])

    def preview_action(label):
        previous = None
        deadline = time.monotonic() + 10
        while True:
            root, _ = ux.nodes()
            node = ux.match(root, label)
            bounds = ux.bounds(node) if node is not None and node.get('enabled') == 'true' else None
            if bounds is not None and bounds == previous:
                ux.tap(label)
                return
            assert time.monotonic() < deadline, 'Preview action did not settle: ' + label
            previous = bounds
            time.sleep(.3)

    def import_url():
        ux.tap(strings['script_import_url'])
        field = editor_field()
        ux.tap_node(field); ux.set_text(url); ux.tap(strings['script_review'])
        ux.expect(strings['script_source'])
        r.confirm_script_preview()

    def show_download():
        ux.adb('shell', 'am', 'start', '-W', '-n', ux.PACKAGE + '/com.purebrowser.MainActivity',
               '-a', 'com.purebrowser.SHOW_DOWNLOAD', '-f', '0x24000000', '--el', 'download_id', '-1')

    def recreate_pending(target):
        def window():
            # Local Activity is the Activity instance, unlike the task token reused on relaunch.
            dump = ux.adb('shell', 'dumpsys', 'activity', 'top')
            match = re.search(r'ACTIVITY ' + re.escape(ux.PACKAGE) +
                              r'/\S*MainActivity [^\n]*pid=(\d+).*?Local Activity ([0-9a-f]+) State:', dump, re.S)
            return match.groups() if match else None

        ux.expect(strings['script_keep_editing'], timeout=15)
        before = window()
        assert before, 'Missing MainActivity before recreation'
        next_mode = 'no' if night_mode() == 'yes' else 'yes'
        ux.adb('shell', 'cmd', 'uimode', 'night', next_mode)
        deadline = time.monotonic() + 15
        while True:
            after = window()
            if after and after != before:
                break
            assert time.monotonic() < deadline, 'Night mode did not recreate MainActivity'
            time.sleep(.2)
        assert after[0] == before[0], 'Browser process restarted'
        ux.expect(strings['script_keep_editing'], timeout=15)
        r.record('Recreated Activity still awaits the editor decision', target=target, before=before, after=after)

    def incoming_document(local):
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch()
        ux.open_settings('油猴脚本')
        ux.tap(strings['script_paste'])
        r.enter_source('document draft')
        if 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'):
            r.back()
        if local:
            html.write_text('<p>' + local_label + '</p>', encoding='utf-8')
            ux.adb('push', str(html), device_html)
            sender = ['su', '2000'] if ux.adb('shell', 'id', '-u') == '0' else []
            uri = 'content://com.android.externalstorage.documents/document/primary%3ADownload%2F' + html.name
            ux.adb('shell', *sender, 'am', 'start', '-W', '-n', ux.PACKAGE + '/com.purebrowser.MainActivity',
                   '-a', 'android.intent.action.VIEW', '-d', uri, '-t', 'text/html', '--grant-read-uri-permission')
        else:
            ux.launch(f'http://127.0.0.1:{port}/external')
        ux.expect(strings['script_keep_editing'])
        show_download()
        recreate_pending('local HTML' if local else 'external URL')
        if not local:
            assert not page_requests, 'External URL opened before discard'
        ux.tap(strings['script_discard_confirm'])
        ux.expect(local_label if local else link_label, timeout=15)
        if not local:
            assert page_requests == ['/external'], page_requests
        r.record('Discard opens the first document despite a later download', local=local)

    def incoming_script(from_settings):
        next_download.clear()
        preview_requests.clear()
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch(f'http://127.0.0.1:{port}/')
        ux.expect('Open test script', timeout=15)
        if from_settings:
            ux.open_settings('油猴脚本')
            ux.tap(strings['script_paste'])
        else:
            ux.tap('Open test script')
            ux.tap(strings['script_source'])
            ux.tap(strings['script_edit'])
        r.enter_source('keep this edit')
        if 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'):
            r.back()
        next_download.set()
        recreate_pending('web script')
        assert not preview_requests, 'The script preview loaded before discard'
        if from_settings:
            ux.tap(strings['script_keep_editing'])
            assert editor_field().get('text') == 'keep this edit'
            assert not preview_requests, 'Cancelled preview was loaded'
            show_download()
            ux.tap(strings['script_keep_editing'])
            assert editor_field().get('text') == 'keep this edit'
            r.record('Settings editor retains the text and still intercepts downloads after declining a web script')
        else:
            ux.tap(strings['script_discard_confirm'])
            ux.expect(next_name)
            assert preview_requests == ['/next.user.js'], preview_requests
            ux.tap(strings['action_cancel'])
            ux.tap(strings['script_paste'])
            assert not editor_field().get('text'), 'Discarded source returned in a new editor'
            r.record('A second web script needs explicit discard before replacing the first source')

    def swipe_source(upward, duration=500):
        # The native editor becomes accessible before the sheet finishes sliding in.
        bounds = ux.bounds(editor_field())
        deadline = time.monotonic() + 5
        while True:
            time.sleep(.2)
            current = ux.bounds(editor_field())
            if current == bounds:
                break
            assert time.monotonic() < deadline, 'Editor did not settle before scrolling'
            bounds = current
        x1, y1, x2, y2 = bounds
        start, end = (.8, .2) if upward else (.2, .8)
        ux.adb('shell', 'input', 'swipe', str((x1+x2)//2), str(int(y1+(y2-y1)*start)),
               str((x1+x2)//2), str(int(y1+(y2-y1)*end)), str(duration))
        time.sleep(.5)

    def mark_top_line(marker):
        # Insert at a visible line to measure the real reading position through the
        # public editor. Reading accessibility text alone always returns the full source.
        # A multi-key adb input can be truncated as the keyboard opens.
        field = editor_field()
        assert marker not in field.get('text', '')
        x1, y1, x2, y2 = ux.bounds(field)
        ux.adb('shell', 'input', 'tap', str(x1+(x2-x1)//10), str(y1+min((y2-y1)//4, (x2-x1)//15)))
        ux.adb('shell', 'input', 'keyevent', 'KEYCODE_' + marker.upper())
        text = editor_field().get('text', '')
        assert text.count(marker) == 1, 'Scroll position marker was not entered exactly once'
        return text[:text.index(marker)].count('\n')

    failure = None
    reverse_created = False
    try:
        reverse_created = ux.acquire_reverse(port)
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.adb('shell', 'cmd', 'uimode', 'night', 'no')
        ux.launch(); ux.open_settings('油猴脚本')
        import_url(); saved(small)
        r.set_switch(name, False)
        r.open_details(name)
        ux.expect(strings['ui_close'])
        assert ux.match(ux.nodes()[0], strings['script_source']) is None, 'Details repeats the card source action'
        r.snapshot('details')
        preview_action(strings['ui_close'])
        r.card_action(name, strings['script_source'])
        field = editor_field()
        assert field.get('text') == small, 'Source after the old 6,000-character limit is missing'
        assert ux.match(ux.nodes()[0], strings['script_edit']) is not None, 'Installed source must open read-only'
        assert ux.match(ux.nodes()[0], strings['script_preview']) is None
        assert ux.match(ux.nodes()[0], strings['ui_close']) is None
        ux.tap_node(field)
        ux.adb('shell', 'input', 'text', 'MUST_NOT_EDIT')
        assert editor_field().get('text') == small, 'Read-only source accepted keyboard input'
        assert 'mInputShown=true' not in ux.adb('shell', 'dumpsys', 'input_method'), 'Read-only source opened the keyboard'
        swipe_source(True, 650)
        r.snapshot('read-only-scroll')
        ux.tap(strings['script_edit'])
        read_line = mark_top_line('q')
        assert read_line > 8, 'Read-only scrolling or switching modes lost the reading position'
        r.back(); ux.tap(strings['cd_back'])
        ux.tap(strings['script_keep_editing'])
        restored_line = mark_top_line('w')
        assert abs(restored_line - read_line) <= 2, (read_line, restored_line)
        r.record('Keeping edits restores the source position', line=restored_line)
        r.back(); ux.tap(strings['cd_back'])
        ux.tap(strings['script_discard_confirm'])
        r.card_action(name, strings['script_source'])
        swipe_source(True, 100)
        ux.tap(strings['script_edit'])
        fling_line = mark_top_line('z')
        assert fling_line > read_line, f'Quick swipe stopped at line {fling_line}, slow drag reached {read_line}'
        r.record('Quick swipe travels farther than a slow drag of equal length', slow=read_line, fast=fling_line)
        r.enter_source(small)
        r.back()
        r.record('Source defaults to read-only, rejects input, scrolls and keeps its position when editing is enabled', read_line=read_line)
        field = editor_field()
        ux.tap_node(field)
        ux.adb('shell', 'input', 'keycombination', '113', '122')
        r.back()
        swipe_source(True); r.snapshot('touch-scroll-down')
        down_line = mark_top_line('k')
        assert down_line > 8, 'Touch scrolling snapped back to the cursor: ' + str(down_line)
        r.back(); swipe_source(False); r.snapshot('touch-scroll-up')
        up_line = mark_top_line('w')
        assert up_line < down_line, 'Reverse scrolling did not return toward the start'
        r.record('Source scrolls in both directions while highlighting updates', down_line=down_line, up_line=up_line)
        r.enter_source(small.replace("'before'", "'edited'"))
        ux.tap(strings['script_preview'])
        ux.expect(strings['script_continue_editing'])
        assert ux.match(ux.nodes()[0], strings['script_source']) is None, 'Review repeats Continue editing'
        preview_action(strings['script_continue_editing'])
        r.record('Details and editing review omit duplicate source actions; URL import retains source access')
        field = editor_field()
        assert field.get('text').endswith("'edited';\n"), 'Review/back discarded changes'
        ux.tap(strings['cd_back'])
        ux.tap(strings['script_keep_editing'])
        assert editor_field().get('text').endswith("'edited';\n")
        saved(small)
        r.record('Continue editing retains the change without modifying the installed script')
        ux.tap(strings['script_preview']); r.confirm_script_preview()
        edited = small.replace("'before'", "'edited'")
        assert saved(edited)['enabled'] is False, 'Replacement re-enabled a disabled script'
        r.record('Editing preserves disabled state and the original update URL')
        fixture[0] = large
        import_url(); saved(large)
        r.card_action(large_name, strings['script_source'])
        wait_large_editor('script_edit')
        ux.tap(strings['script_edit'])
        wait_large_editor('script_preview')
        field = editor_field()
        ux.tap_node(field)
        # Real hardware key events move to the end of the entire editable document.
        ux.adb('shell', 'input', 'keycombination', '113', '123')
        ux.adb('shell', 'input', 'text', '//edited_tail')
        r.back(); r.snapshot('large-tail')
        ux.tap(strings['script_preview']); r.confirm_script_preview()
        saved(large + '//edited_tail')
        r.record('Source above 1 MiB and 49,152 lines remains editable through its final character', bytes=len(large.encode()))
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch(); ux.open_settings('油猴脚本')
        assert saved(edited)['enabled'] is False
        saved(large + '//edited_tail')
        r.record('Both edited sources survive a process restart byte-for-byte')
        ux.tap(strings['script_paste'])
        r.enter_source('unsaved text')
        if 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'):
            r.back()
        r.back()
        ux.tap(strings['script_keep_editing'])
        for action in ('script_keep_editing', 'script_discard_confirm'):
            show_download()
            recreate_pending('download')
            ux.tap(strings[action])
            if action == 'script_keep_editing':
                assert editor_field().get('text') == 'unsaved text'
        ux.expect(strings['ui_download_manager'])
        r.record('Back and download intents respect unsaved edits; discarding opens downloads')
        fixture[0] = small
        incoming_document(local=False)
        incoming_document(local=True)
        incoming_script(from_settings=False)
        incoming_script(from_settings=True)
        assert saved(edited)['enabled'] is False
    except BaseException as error:
        failure = repr(error)
        r.cleanup_errors.extend(ux.run_cleanup([('snapshot', lambda: r.snapshot('editor-failure'))]))
        raise
    finally:
        next_download.set()

        def remove_scripts():
            ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
            ux.launch(); ux.open_settings('油猴脚本')
            for title in (name, large_name):
                if any('// @name ' + title + '\n' in row['source'] for row in manifest()):
                    r.delete_script(title)

        def restore_night():
            ux.adb('shell', 'cmd', 'uimode', 'night', old_night)
            if night_mode() != old_night:
                r.unconfirmed.append('night-mode')

        def remove_reverse():
            ux.adb('reverse', '--remove', f'tcp:{port}')
            if ux.reverse_mapped(port):
                r.unconfirmed.append('reverse tcp:' + str(port))

        steps = [('scripts', remove_scripts), ('night-mode', restore_night),
                 ('server', server.shutdown), ('close', server.server_close), ('thread', lambda: thread.join(timeout=3))]
        if html.exists():
            steps.append(('local HTML', lambda: ux.adb('shell', 'rm', '-f', device_html)))
            steps.append(('HTML fixture', html.unlink))
        if reverse_created:
            steps.append(('reverse', remove_reverse))
        r.cleanup_errors.extend(ux.run_cleanup(steps))
        r.save(failure)
        if not failure and (r.cleanup_errors or r.unconfirmed):
            raise AssertionError((r.cleanup_errors, r.unconfirmed))


if __name__ == '__main__':
    main()
