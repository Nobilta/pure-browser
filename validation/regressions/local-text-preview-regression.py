#!/usr/bin/env python3
"""Verify local previews, original-text switching and responsive controls on a dedicated emulator."""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--package', default='com.purebrowser')
parser.add_argument('--sender-package', help='Installed validation APK for a sender without document permissions')
parser.add_argument('--provider-package', help='Installed validation APK owning positive document fixtures; required on API 29')
parser.add_argument('--find-only', action='store_true', help='Validate find, preview switching and recreation without the other file formats')
parser.add_argument('--boundary-only', action='store_true', help='Only validate external document permissions and permitted text/HTML viewing')
parser.add_argument('--debug-webview', action='store_true', help='Read rendered text through debug WebView when Android accessibility snapshots omit descendants')
parser.add_argument('--output', type=Path, default=ROOT / 'results/local-text-preview')
args = parser.parse_args()
assert args.serial.startswith('emulator-'), 'Use a dedicated test emulator'
assert not args.debug_webview or args.package.endswith('.debug'), 'WebView inspection requires a debug build'
assert not (args.find_only and args.boundary_only), 'Choose one focused scenario'
assert not (args.provider_package and args.sender_package), 'Run owned provider fixtures and the unauthorized sender suite separately'
ux.ADB = ['adb', '-s', args.serial]
ux.PACKAGE = args.package
args.output.mkdir(parents=True, exist_ok=True)
shell_user = ['su', '2000'] if ux.adb('shell', 'id', '-u') == '0' else []
sdk = int(ux.adb('shell', 'getprop', 'ro.build.version.sdk'))
density = int(ux.adb('shell', 'wm', 'density').splitlines()[-1].rsplit(':', 1)[1]) / 160
compact_size = f'{round(320 * density)}x{round(732 * density)}'
assert sdk != 29 or args.provider_package, 'API 29 requires --provider-package: shell cannot delegate document grants'
assert not args.provider_package or shell_user, 'Provider fixture setup requires a rootable test emulator'
created = []
apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
result = {'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0], 'sdk': sdk,
          'documentGrantCaller': args.provider_package or 'shell', 'compactWidthDp': 320, 'checks': [], 'passed': False}


def record(message):
    result['checks'].append(message)
    print('PASS:', message, flush=True)


def contains(fragment):
    deadline = time.monotonic() + 12
    while True:
        # Keep the probe connected while WebView publishes its asynchronous text tree.
        if args.debug_webview:
            found = fragment in ux.webview_text()
        else:
            root, _ = ux.nodes(await_labels=[fragment], timeout_ms=2000)
            found = any(fragment in n.get('text', '') for n in root.iter('node') if ux.visible(n))
        if found:
            return
        assert time.monotonic() < deadline, 'Missing text: ' + fragment
        time.sleep(.2)


def shot(name):
    (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')
    (args.output / (name + '.png')).write_bytes(subprocess.check_output(
        ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20))


def back():
    ux.adb('shell', 'input', 'keyevent', '4')
    time.sleep(.4)


def open_file(extension, content, mime, action='VIEW', encoding='utf-8', name=None):
    name = name or 'pure-preview-regression.' + extension
    local = args.output / name
    local.write_bytes(content.encode(encoding))
    directory = '/data/user/0/' + args.provider_package + '/files/document-fixtures' if args.provider_package else '/sdcard/Download'
    ux.adb('shell', 'mkdir', '-p', directory)
    path = directory + '/' + name
    created.append((local, path))
    ux.adb('push', str(local), path)
    uri = ('content://com.purebrowser.validation.documents/' + name if args.provider_package else
           'content://com.android.externalstorage.documents/document/primary%3ADownload%2F' + name)
    activity = 'MainActivity' if mime == 'text/html' or action == 'SEND' else 'text.PlainTextActivity'
    if args.provider_package:
        owner = ux.adb('shell', 'stat', '-c', '%u:%g', '/data/user/0/' + args.provider_package)
        ux.adb('shell', 'chown', owner, directory, path)
        ux.adb('shell', 'restorecon', '-R', directory)
        ux.adb('shell', 'am', 'start', '-W', '-f', '0x10008000', '-n', args.provider_package + '/com.purebrowser.validation.DocumentSenderActivity',
               '--es', 'target', ux.PACKAGE, '--es', 'activity', activity, '--es', 'uri', uri,
               '--es', 'mime', mime, '--es', 'action', action, '--ez', 'grant', 'true')
        time.sleep(.5)
        return
    cmd = ['am', 'start', '--user', '0', '-W', '-n', ux.PACKAGE + '/com.purebrowser.' + activity,
           '-a', 'android.intent.action.' + action, '-t', mime, '--grant-read-uri-permission']
    # am does not migrate EXTRA_STREAM into ClipData like an Android sender does.
    # Carry the same URI in data so ActivityManager grants real access to the recipient.
    cmd += ['-d', uri]
    if action == 'SEND':
        cmd += ['--eu', 'android.intent.extra.STREAM', uri]
    ux.adb('shell', *shell_user, *cmd)
    time.sleep(.5)


def viewer_option(key):
    ux.tap_resource('dev_more')
    ux.tap_node(ux.popup_option(ux._translations[0][key]))


def toggle():
    viewer_option('text_show_original')


def source():
    ux.menu_item('More tools')
    ux.tap('View source')
    ux.expect(ux._translations[0]['dev_more'])


def find_text(value, expected):
    root, _ = ux.nodes()
    field = next((n for n in root.iter('node') if ux.visible(n)
                  and n.get('class') == 'android.widget.EditText'), None)
    if field is None:
        ux.tap_resource('ui_find_in_page')
        field = next(n for n in ux.nodes()[0].iter('node') if ux.visible(n)
                     and n.get('class') == 'android.widget.EditText')
    ux.tap_node(field)
    ux.set_text(value)
    ux.expect(expected)


def controls_fit():
    root, _ = ux.nodes()
    width = max(ux.bounds(n)[2] for n in root.iter('node'))
    for key in ('ui_find_in_page', 'dev_more'):
        labels = ux.resource_labels(key)
        node = next(n for n in root.iter('node') if ux.visible(n) and n.get('content-desc') in labels)
        x1, y1, x2, y2 = ux.bounds(node)
        assert 0 <= x1 < x2 <= width and y2 > y1, (key, ux.bounds(node))


try:
    ux.adb('shell', 'wm', 'size', 'reset')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
    ux.adb('shell', 'cmd', 'uimode', 'night', 'no')
    ux.launch()  # Complete the welcome dialog before opening standalone text activities.
    # The receiver can read its own provider. A sender without permission must
    # not use an exported Activity to turn those bytes into a visible document.
    if not args.find_only and ux.adb('shell', 'id', '-u') == '0':
        cache = '/data/user/0/' + ux.PACKAGE + '/cache/updates'
        internal = cache + '/incoming-document-boundary.html'
        owner = ux.adb('shell', 'stat', '-c', '%u:%g', '/data/user/0/' + ux.PACKAGE)
        ux.adb('shell', 'mkdir', '-p', cache)
        subprocess.run(ux.ADB + ['shell', 'cat > ' + internal], input=b'<h1>PRIVATE DOCUMENT MUST NOT DISPLAY</h1>', check=True)
        ux.adb('shell', 'chown', owner, cache, internal)
        ux.adb('shell', 'restorecon', '-R', cache)
        try:
            open_file('html', '<h1>DOCUMENT BOUNDARY SAFE PAGE</h1>', 'text/html', name='pure-boundary-safe.html')
            contains('DOCUMENT BOUNDARY SAFE PAGE')
            uri = 'content://' + ux.PACKAGE + '.updates/updates/incoming-document-boundary.html'
            for activity, mime in [('text.PlainTextActivity', 'text/plain'), ('MainActivity', 'text/html')]:
                ux.adb('shell', *shell_user, 'am', 'start', '-W', '-n', ux.PACKAGE + '/com.purebrowser.' + activity,
                       '-a', 'android.intent.action.VIEW', '-t', mime, '-d', uri)
                ux.expect(ux._translations[0]['plain_text_open_failed']) if activity != 'MainActivity' else contains('DOCUMENT BOUNDARY SAFE PAGE')
                assert 'PRIVATE DOCUMENT MUST NOT DISPLAY' not in (ux.webview_text() if args.debug_webview else ux.nodes()[1])
                shot('blocked-document-' + activity)
                if activity != 'MainActivity': back()
            record('External intents cannot read the app-owned provider through text or HTML entry points')
        finally:
            ux.adb('shell', 'rm', '-f', internal)
    elif not args.find_only:
        result.setdefault('notTested', []).append('App-owned provider spoofing needs a rootable disposable emulator')
    if args.sender_package:
        # MainActivity keeps a legitimate read grant. A different UID then tries
        # to open the same URI without owning it, on both cold and onNewIntent paths.
        private_name = 'pure-sender-private.html'
        open_file('html', '<h1>GRANTED TO BROWSER ONLY</h1>', 'text/html', name=private_name)
        ux.expect('GRANTED TO BROWSER ONLY')
        uri = 'content://com.android.externalstorage.documents/document/primary%3ADownload%2F' + private_name
        open_file('html', '<h1>DOCUMENT BOUNDARY SAFE PAGE</h1>', 'text/html', name='pure-sender-safe.html')
        contains('DOCUMENT BOUNDARY SAFE PAGE')
        for decoy in (False, True):
            for activity in ('text.PlainTextActivity', 'MainActivity'):
                ux.adb('shell', 'am', 'start', '-W', '-n', args.sender_package + '/com.purebrowser.validation.DocumentSenderActivity',
                       '--es', 'target', ux.PACKAGE, '--es', 'activity', activity, '--es', 'uri', uri,
                       '--es', 'action', 'SEND' if decoy else 'VIEW', '--ez', 'decoy', str(decoy).lower())
                if activity != 'MainActivity':
                    ux.expect(ux._translations[0]['plain_text_open_failed'])
                else:
                    if not decoy and 'com.google.android.documentsui' in ux.nodes()[1]:
                        back()
                    contains('DOCUMENT BOUNDARY SAFE PAGE')
                assert 'GRANTED TO BROWSER ONLY' not in (ux.webview_text() if args.debug_webview and activity == 'MainActivity' else ux.nodes()[1])
                shot('separate-uid-' + activity + ('-decoy' if decoy else ''))
                if activity != 'MainActivity': back()
        record('A separate UID cannot borrow recipient read permission through initialCaller or currentCaller')
    if args.boundary_only:
        if args.provider_package:
            # Exercise the pre-API 35 transport check with a real provider grant.
            # The sender owns both documents, but grants only the decoy in this SEND;
            # an EXTRA_STREAM absent from data/ClipData must not borrow the read flag.
            private_name = 'pure-provider-stream.html'
            open_file('html', '<h1>STREAM OUTSIDE GRANTED CLIP</h1>', 'text/html', name=private_name)
            contains('STREAM OUTSIDE GRANTED CLIP')
            open_file('html', '<h1>DOCUMENT BOUNDARY SAFE PAGE</h1>', 'text/html', name='pure-provider-safe.html')
            contains('DOCUMENT BOUNDARY SAFE PAGE')
            uri = 'content://com.purebrowser.validation.documents/' + private_name
            for activity in ('text.PlainTextActivity', 'MainActivity'):
                ux.adb('shell', 'am', 'start', '-W', '-n', args.provider_package + '/com.purebrowser.validation.DocumentSenderActivity',
                       '--es', 'target', ux.PACKAGE, '--es', 'activity', activity, '--es', 'uri', uri,
                       '--es', 'action', 'SEND', '--ez', 'grant', 'true', '--ez', 'decoy', 'true')
                ux.expect(ux._translations[0]['plain_text_open_failed']) if activity != 'MainActivity' else contains('DOCUMENT BOUNDARY SAFE PAGE')
                assert 'STREAM OUTSIDE GRANTED CLIP' not in ux.nodes()[1]
                shot('mismatched-clip-' + activity)
                if activity != 'MainActivity': back()
            record('SEND rejects an EXTRA_STREAM absent from the granted data and ClipData')
        open_file('txt', 'PERMITTED TEXT DOCUMENT', 'text/plain')
        contains('PERMITTED TEXT DOCUMENT')
        back()
        open_file('txt', 'PERMITTED FORWARDED TEXT', 'text/plain', action='SEND')
        contains('PERMITTED FORWARDED TEXT')
        back()
        open_file('html', '<h1>PERMITTED HTML DOCUMENT</h1>', 'text/html')
        ux.expect('PERMITTED HTML DOCUMENT')
        record('Real sender URI grants still open text and executable local HTML documents')
        result['passed'] = True
        raise SystemExit(0)
    if not args.find_only:
        markdown = '# Markdown 中文 😀\n\n- **重点**\n\n| 名称 | 值 |\n| --- | --- |\n| 项目 | 42 |\n\n```html\n<b>代码</b>\n```\n\n<script>alert("INERT")</script>'
        open_file('md', markdown, 'text/plain')
        contains('Markdown 中文 😀')
        contains('重点')
        contains('42')
        shot('markdown-light')
        toggle()
        contains('# Markdown 中文 😀')
        shot('markdown-original')
        toggle()
        contains('42')
        record('Markdown headings, list, table, escaped code/HTML and raw/preview round trip')
        back()

    open_file('md', '# needle\n\nneedle in **bold**\n\n' + '\n\n'.join('line %d' % i for i in range(80)) + '\n\nneedle at end', 'text/plain')
    find_text('needle', '1/3')
    ux.tap_resource('ui_next')
    ux.expect('2/3')
    ux.tap_resource('ui_previous')
    ux.expect('1/3')
    ux.tap_resource('ui_previous')
    ux.expect('3/3')
    shot('find-last-match')
    toggle()
    ux.expect('1/3')
    find_text('**bold**', '1/1')
    toggle()
    ux.expect(ux._translations[0]['ui_find_no_results'])
    find_text('needle', '1/3')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
    ux.adb('shell', 'wm', 'size', compact_size)
    ux.expect('1/3', timeout=12)
    viewport = ux.bounds(ux.web_view())
    assert viewport[3] - viewport[1] >= 48 * density, ('No usable document viewport with IME', viewport)
    shot('find-320dp-200percent-ime')
    ux.tap_resource('ui_close')
    ux.expect('1/3', present=False)
    ux.expect('pure-preview-regression.md')
    record('Text find counts, next/previous/wrap, raw/preview re-search, no match, and recreation at 320dp/200%')
    back()
    ux.adb('shell', 'wm', 'size', 'reset')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')

    if args.find_only:
        result['passed'] = True
        raise SystemExit(0)

    csv = 'name,note,empty\r\n"中文,😀","needle\nline ""quoted""",\r\nsecond,needle,last'
    open_file('csv', csv, 'text/csv')
    contains('中文,😀')
    contains('line "quoted"')
    shot('csv-table')
    find_text('needle', '1/2')
    ux.tap_resource('ui_next')
    ux.expect('2/2')
    ux.tap_resource('ui_close')
    toggle()
    contains(csv.replace('\r\n', '\n'))
    toggle()
    contains('中文,😀')
    record('CSV quoted commas, escaped quotes, embedded newline, empty cells, find and original round trip')
    back()

    open_file('tsv', 'name\tnote\n中文\t"tab\tinside"\n', 'text/tab-separated-values')
    contains('tab')
    shot('tsv-table')
    toggle()
    contains('name\tnote')
    record('TSV renders as a table and keeps original tabs')
    back()

    open_file('csv', 'a,"unfinished', 'text/csv')
    ux.expect('The table format is invalid. Showing the original text.')
    contains('a,"unfinished')
    record('Malformed CSV reports its format and preserves original text')
    back()

    dense = ',' * 50000 + 'FINAL_SENTINEL'
    open_file('csv', dense, 'text/csv')
    ux.expect('The table is too large to preview. Showing the complete original text.')
    find_text('FINAL_SENTINEL', '1/1')
    ux.tap_resource('ui_close')
    toggle()
    find_text('FINAL_SENTINEL', '1/1')
    ux.tap_resource('ui_close')
    record('Dense CSV falls back to complete original, including searchable final content')
    back()

    for ext, mime, body in [
        ('yaml', 'application/yaml', 'name: "中文 # literal"\ndescription: It\'s fine\nmessage: He said \'hello\nenabled: true\nport: 8080 # comment\n'),
        ('toml', 'application/toml', '[server]\nname = "中文 # literal"\nport = 8080 # comment\n'),
        ('ini', 'text/x-ini', '[server]\n; comment\nname=中文\nauthor=O\'Reilly\nport=8080\n'),
        ('properties', 'text/x-properties', '! comment\nname=中文\nauthor=O\'Reilly\nquote=\'literal\nport:8080\n'),
    ]:
        open_file(ext, body, mime)
        contains('中文')
        shot(ext + '-highlighted')
        toggle()
        contains(body.rstrip('\n'))
        toggle()
        contains('中文')
        record(ext + ' highlights and preserves original text')
        back()

    open_file('yaml', '#' + 'a' * 999998 + '😀BUDGET_END', 'application/yaml')
    find_text('😀BUDGET_END', '1/1')
    ux.tap_resource('ui_close')
    shot('yaml-budget-unicode')
    toggle()
    find_text('😀BUDGET_END', '1/1')
    ux.tap_resource('ui_close')
    record('A supplementary character at the highlight budget stays intact in preview and original')
    back()

    original = '{"big":123456789012345678901234567890,"name":"中文😀","ok":true,"empty":null}'
    # A cold SEND also loads MainActivity's page before forwarding to the viewer.
    # Its later page commit must not capture a thumbnail from the hidden window.
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    open_file('json', original, 'application/json', action='SEND')
    contains('123456789012345678901234567890')
    shot('json-light')
    ux.expect('Copy', present=False)
    toggle()
    contains(original)
    shot('json-original')
    toggle()
    contains('123456789012345678901234567890')
    record('Cold JSON SEND, formatting, precise large number, original text and no separate copy button')
    back()

    xml = '<?xml version="1.0"?>\n<root name="中文😀">\n  <!-- comment -->\n  <item enabled="true">value &amp; text</item>\n</root>'
    open_file('xml', xml, 'application/xml')
    contains('root name=')
    shot('xml-light')
    toggle()
    contains(xml)
    toggle()
    ux.adb('shell', 'cmd', 'uimode', 'night', 'yes')
    contains('root name=')
    shot('xml-dark')
    toggle()
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
    ux.adb('shell', 'wm', 'size', compact_size)
    ux.expect(ux._translations[0]['dev_more'], timeout=10)
    controls_fit()
    shot('xml-original-320dp-200percent')
    toggle()
    contains('root name=')
    shot('xml-preview-320dp-200percent')
    record('XML highlighting, original preservation, dark theme, recreation and 320dp/200% actions')
    back()
    ux.adb('shell', 'wm', 'size', 'reset')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
    ux.adb('shell', 'cmd', 'uimode', 'night', 'no')

    long_markdown = '# Long file name\n\n**Preview available**'
    open_file('md', long_markdown, 'text/plain', name='pure-preview-' + 'a' * 120 + '.md')
    ux.expect('Preview available')
    toggle()
    contains(long_markdown)
    record('Long generic-text filename retains its Markdown extension for preview detection')
    back()

    for label, invalid in [('syntax', '{"a":1,}'), ('unicode', r'{"name":"\uZZZZ"}')]:
        open_file('json', invalid, 'application/json')
        ux.expect('Invalid JSON. Showing the original text.', timeout=10)
        contains(invalid)
        shot('json-invalid-' + label)
        toggle()
        contains(invalid)
        toggle()
        ux.expect('Invalid JSON. Showing the original text.')
        record('Malformed JSON (' + label + ') shows original text and survives preview switching')
        back()

    encoding_html = '<meta name=description content="example charset=gbk"><meta data-charset=gbk charset=utf-16><h1>编码声明 中文 😀</h1>'
    open_file('html', encoding_html, 'text/html')
    contains('编码声明 中文 😀')
    source()
    contains('charset=gbk')
    back()
    contains('编码声明 中文 😀')
    record('HTML source matches rendered Chinese/emoji with non-encoding attributes and a UTF-16 meta label')

    html = '<meta charset=gb18030><meta name="viewport" content="width=device-width, initial-scale=1"><h1>本地 HTML 中文</h1><button onclick="this.textContent=\'COUNT 1\'">COUNT 0</button><textarea aria-label="Clipboard"></textarea>'
    open_file('html', html, 'text/html', encoding='gb18030')
    contains('本地 HTML 中文')
    ux.tap('COUNT 0')
    contains('COUNT 1')
    ux.tap_node(next(n for n in ux.nodes()[0].iter('node')
                     if ux.visible(n) and n.get('class') == 'android.widget.EditText'))
    ux.adb('shell', 'input', 'text', 'FORMVALUE')
    back()
    shot('html-rendered')
    source()
    contains('COUNT 0')
    find_text('COUNT', '1/2')
    ux.tap_resource('ui_next')
    ux.expect('2/2')
    ux.tap_resource('ui_close')
    shot('html-original')
    back()
    contains('COUNT 1')
    contains('FORMVALUE')
    record('HTML source is decoded from original bytes; return preserves script/form state; form input stays intact')

    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
    ux.adb('shell', 'wm', 'size', compact_size)
    # MainActivity restores the document on a font-configuration change. Set state
    # after that recreation, then verify that source/preview itself preserves it.
    contains('COUNT 0')
    ux.tap('COUNT 0')
    contains('COUNT 1')
    source()
    controls_fit()
    shot('html-original-320dp-200percent')
    back()
    contains('COUNT 1')
    record('HTML source action and return work at 320dp/200%')
    ux.tap('Homepage')
    ux.expect('Show original', present=False)
    record('Source action disappears after leaving the local document')
    result['passed'] = True
finally:
    shot('final')
    (args.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    ux.adb('shell', 'wm', 'size', 'reset')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
    ux.adb('shell', 'cmd', 'uimode', 'night', 'no')
    for local, path in created:
        ux.adb('shell', 'rm', '-f', path)
        local.unlink(missing_ok=True)
