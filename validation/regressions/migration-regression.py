#!/usr/bin/env python3
"""First-use tips and real SAF backup/restore on a disposable project QA emulator.

Requires qa-server.py and setup-ui-probe.py. Clears the test package's data.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import shlex
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--package', default='com.purebrowser')
parser.add_argument('--section', choices=['all', 'onboarding', 'backup'], default='all')
parser.add_argument('--output', type=Path, default=ROOT / 'results/migration')
args = parser.parse_args()
assert args.serial.startswith('emulator-'), 'Use a disposable project QA emulator'
ux.ADB = ['adb', '-s', args.serial]
ux.PACKAGE = args.package
ux._onboarding_checked = True
args.output.mkdir(parents=True, exist_ok=True)
crypto_spec = importlib.util.spec_from_file_location('backup_crypto', ROOT / 'tools/backup-crypto.py')
crypto = importlib.util.module_from_spec(crypto_spec)
crypto_spec.loader.exec_module(crypto)
checks = []
files = []
directories = []
created_ports = []


def run_cleanup(steps):
    """Attempt every cleanup step independently and return the failures."""
    errors = []
    for name, step in steps:
        try:
            step()
        except Exception as error:  # noqa: BLE001 - later cleanups must still run
            errors.append({'step': name, 'error': repr(error)})
    return errors


def primary_error_active():
    error = sys.exc_info()[1]
    # A successful onboarding exit is still a successful run: cleanup failures must fail it.
    return error is not None and not (isinstance(error, SystemExit) and error.code in (None, 0))


def reverse_mapped(adb, port):
    endpoint = 'tcp:' + str(port)
    return any(line.split()[-2:] == [endpoint, endpoint] for line in adb('reverse', '--list').splitlines())


def created_resource_cleanup(adb, paths, directories):
    """Build independent removal steps for only the device resources acquired by this run."""
    def remove_directory(path):
        # DocumentsUI may already have removed the failed export. Accept only a
        # confirmed absence, not an inaccessible parent or a non-empty directory.
        try:
            adb('shell', 'rmdir', path)
        except subprocess.CalledProcessError:
            parent = shlex.quote(str(Path(path).parent))
            probe = f'[ -r {parent} ] && [ -x {parent} ] && [ ! -e {shlex.quote(path)} ] && echo absent'
            if adb('shell', 'sh', '-c', probe).strip() != 'absent':
                raise

    steps = []
    for kind, resources, remove in (('file', paths, lambda path: adb('shell', 'rm', '-f', path)),
                                    ('directory', directories, remove_directory)):
        for path in resources:
            steps.append((kind + ':' + path, lambda path=path, remove=remove: remove(path)))
            steps.append(('media-scan:' + path, lambda path=path: adb(
                'shell', 'content', 'call', '--uri', 'content://media', '--method', 'scan_file',
                '--arg', path.replace('/sdcard/', '/storage/emulated/0/'))))
    return steps


def register_device_file(path):
    """Reserve a previously absent path, then own whatever this run creates there."""
    command = 'if [ -e %s ]; then echo present; else echo absent; fi' % shlex.quote(path)
    state = ux.adb('shell', 'sh', '-c', command).strip()
    assert state == 'absent', 'Refusing to overwrite an existing device file: ' + path
    files.append(path)


def label(key):
    return ux._translations[0][key]


def tap(key):
    ux.tap(label(key), timeout=8)


def expect(key, present=True):
    ux.expect(label(key), present=present, timeout=12)


def record(text):
    checks.append(text)
    print('PASS:', text, flush=True)


def screenshot(name):
    ux.snapshot(args.output / name)


def set_text(text):
    root, _ = ux.nodes()
    field = next(n for n in root.iter('node') if n.get('class') == 'android.widget.EditText' and ux.visible(n))
    ux.tap_node(field)
    ux.set_text(text)


def secret_fields(value, confirm=False):
    for index in range(2 if confirm else 1):
        root, _ = ux.nodes()
        fields = [n for n in root.iter('node') if n.get('class') == 'android.widget.EditText' and ux.visible(n)]
        ux.tap_node(fields[index])
        ux.set_text(value)
    # Leave the IME open so the dialog action stays in place until the caller taps it.


def back():
    ux.adb('shell', 'input', 'keyevent', '4')
    time.sleep(.5)


def onboarding_external_actions():
    tap('welcome_import_settings')
    ux.open_downloads_directory()
    deadline = time.monotonic() + 10
    while 'documentsui' in ux.nodes()[1]:
        assert time.monotonic() < deadline, 'Document picker did not close'
        back()
    expect('welcome_title')
    tap('welcome_set_default')
    back()
    expect('welcome_title')
    assert args.package not in ux.adb('shell', 'cmd', 'role', 'get-role-holders', 'android.app.role.BROWSER')
    record('Cancelling configuration selection or the default-browser request keeps onboarding open')

    # A migrated completion flag and language change must not dismiss the current guide.
    payload = dict(format='pure-browser-settings', schemaVersion=2, appVersion='onboarding-test',
        exportedAt='2026-01-01T00:00:00Z', settings=dict(browser={'bottomAddressBar': False},
            home={}, search={}, downloads={}, filtering={}, sites=[]),
        migration=dict(library=dict(bookmark_folders=[], bookmarks=[], history=[]), shortcuts=[], scripts=[],
            reader=dict(size=18, lineHeight=1.7, paper='SYSTEM'),
            translation=dict(provider='MYMEMORY', target='en', source='auto', pageMode='COMPARE',
                azureKey='', azureRegion='', deeplKey='', libreEndpoint='', libreKey=''),
            tabs=dict(tabs=[], current=-1), downloads=[], filterPayloads={}, language='zh-Hant',
            hints=dict(welcome_seen=True, translation_seen=False, video_seen=False, password_manager_seen=False)))
    name = 'pure-onboarding-import.json'
    fixture = args.output / name
    fixture.write_text(json.dumps(crypto.encode(payload)), encoding='utf-8')
    device = '/sdcard/Download/' + name
    register_device_file(device)
    ux.adb('push', str(fixture), device)
    ux.adb('shell', 'content', 'call', '--uri', 'content://media', '--method', 'scan_file',
           '--arg', device.replace('/sdcard/', '/storage/emulated/0/'))
    tap('welcome_import_settings')
    ux.open_downloads_directory()
    ux.expect(name)
    root, _ = ux.nodes()
    row = next(n for n in root.iter('node') if n.get('resource-id', '').endswith('/item_root') and ux.match(n, name) is not None)
    ux.tap_node(row)
    expect('password_backup_open')
    secret_fields(crypto.PASSWORD)
    tap('ui_ok')
    expect('migration_replace_action')
    tap('migration_replace_action')
    deadline = time.monotonic() + 20
    while 'welcome_seen' not in subprocess.run(ux.ADB + ['shell', 'cat',
            '/data/data/' + args.package + '/shared_prefs/onboarding.xml'], capture_output=True, text=True, encoding="utf-8").stdout:
        assert time.monotonic() < deadline, 'Onboarding import did not complete'
        time.sleep(.2)
    expect('welcome_title')
    expect('welcome_next')
    time.sleep(1)
    expect('welcome_title')
    root, _ = ux.nodes()
    toggle = next(n for n in root.iter('node') if n.get('checkable') == 'true' and ux.match(n, label('bottom_address_bar')) is not None)
    assert toggle.get('checked') == 'false', 'Imported setting was not refreshed in quick setup'
    screenshot('welcome-imported')
    record('Encrypted import restores configuration and keeps the current guide through imported completion and language changes')


def create_export(name):
    ux.open_settings('备份与恢复')
    tap('settings_export')
    ux.expect(label('backup_select_title'), timeout=15)
    tap('backup_select_next')
    ux.expect('Save', timeout=15)
    ux.open_downloads_directory()
    ux.expect('Save')
    set_text(name)
    path = '/sdcard/Download/' + name
    register_device_file(path)
    ux.tap('Save')
    return path


def export(name):
    path = create_export(name)
    expect('password_backup_create')
    secret_fields(crypto.PASSWORD, confirm=True)
    tap('ui_ok')
    ux.expect(label('settings_exported'), timeout=30)
    tap('backup_done')
    payload = crypto.decode(json.loads(ux.adb('shell', 'cat', path)))
    back()
    back()
    return payload


def cancelled_exports():
    ux.launch('http://127.0.0.1:8875/browser-ux.html')
    ux.open_settings()
    tap('password_manager')
    root, _ = ux.nodes()
    if ux.match(root, label('onboarding_skip')) is not None:
        tap('onboarding_skip')
    tap('password_protection')
    secret_fields('qa-master', confirm=True)
    tap('ui_ok')
    expect('password_protected')
    for stage in ('unlock', 'password'):
        ux.launch('http://127.0.0.1:8875/browser-ux.html')
        path = create_export('pure-migration-cancel-' + stage + '.json')
        expect('password_unlock')
        if stage == 'password':
            secret_fields('qa-master')
            tap('ui_ok')
            expect('password_backup_create')
        tap('action_cancel')
        deadline = time.monotonic() + 5
        while subprocess.run(ux.ADB + ['shell', 'test', '-e', path]).returncode == 0:
            assert time.monotonic() < deadline, 'Cancelled ' + stage + ' left an empty export: ' + path
            time.sleep(.2)
        record('Cancelling export at ' + stage + ' removes the empty SAF document')
    ux.launch('http://127.0.0.1:8875/browser-ux.html')
    ux.open_settings()
    tap('password_manager')
    tap('password_protection')
    secret_fields('qa-master')
    tap('ui_ok')
    tap('password_remove_master')
    expect('password_protected', False)
    expect('password_protection')


def failed_export():
    ux.launch('http://127.0.0.1:8875/browser-ux.html')
    path = create_export('pure-migration-missing-export.json')
    expect('password_backup_create')
    # Make the selected external document unwritable before confirming the password.
    ux.adb('shell', 'rm', '-f', path)
    ux.adb('shell', 'mkdir', path)
    files.remove(path)
    directories.append(path)
    secret_fields(crypto.PASSWORD, confirm=True)
    tap('ui_ok')
    expect('settings_backup_failed')
    expect('password_backup_create', False)
    record('An unavailable export document reports failure and closes the unusable password dialog')


def restore(payload, name, invalid=False):
    path = args.output / name
    path.write_text(json.dumps(crypto.encode(payload), ensure_ascii=False), encoding='utf-8')
    device = '/sdcard/Download/' + name
    register_device_file(device)
    ux.adb('push', str(path), device)
    ux.adb('shell', 'content', 'call', '--uri', 'content://media', '--method', 'scan_file', '--arg', device.replace('/sdcard/', '/storage/emulated/0/'))
    ux.open_settings('备份与恢复')
    tap('settings_import')
    ux.open_downloads_directory()
    ux.expect(name, timeout=15)
    root, _ = ux.nodes()
    row = next(n for n in root.iter('node') if n.get('resource-id', '').endswith('/item_root')
               and ux.match(n, name) is not None)
    ux.tap_node(row)
    expect('password_backup_open')
    secret_fields(crypto.PASSWORD)
    tap('ui_ok')
    if invalid:
        expect('settings_import_invalid')
        expect('migration_replace_action', False)
        tap('action_cancel')
        back()
        back()
        return
    ux.expect(label('migration_replace_action'), timeout=30)
    expect('migration_replace_notice')
    screenshot('import-preview')
    tap('migration_replace_action')
    # Applying imported locale can recreate this Activity. Wait on durable, observable data.
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        source = subprocess.run(ux.ADB + ['shell', 'cat', '/data/data/' + args.package + '/shared_prefs/translation_settings.xml'],
                                capture_output=True, text=True, encoding="utf-8").stdout
        if payload['migration']['translation']['azureKey'] in source:
            break
        time.sleep(.3)
    else:
        raise AssertionError('Import did not finish')
    ux.launch('http://127.0.0.1:8875/browser-ux.html')


def download_entries():
    xml = ux.adb('shell', 'cat', '/data/data/' + args.package + '/shared_prefs/downloads.xml')
    return ux.download_records(xml)


def expect_completion_notification(present):
    # The durable record is visible before Android posts or removes its notification.
    deadline = time.monotonic() + 10
    while True:
        notices = ux.adb('shell', 'cmd', 'notification', 'list')
        if any(f'|{args.package}|' in line and '|completed_download|' in line
               for line in notices.splitlines()) == present:
            return
        assert time.monotonic() < deadline, f'Expected completion notification present={present}'
        time.sleep(.2)


def start_download(link, name, status):
    ux.launch('http://127.0.0.1:8875/download-management-fixture.html?case=migration')
    ux.tap(link)
    expect('download_confirm_title')
    set_text(name)
    back()  # IME
    tap('download_confirm_action')
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        entry = next((row for row in download_entries() if row['filename'] == name), None)
        if entry is not None and entry['status'] == status and entry['bytesDownloaded'] > 0:
            return entry
        time.sleep(.3)
    raise AssertionError('Download did not reach ' + status)


old_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
old_rotation = ux.adb('shell', 'settings', 'get', 'system', 'user_rotation')
was_root = ux.adb('shell', 'id', '-u').strip() == '0'
report = dict(package=args.package, checks=checks)
try:
    if not was_root:
        ux.adb('root')
        ux.adb('wait-for-device')
    for port in (8875, 8876):
        if not reverse_mapped(ux.adb, port):
            ux.adb('reverse', '--no-rebind', 'tcp:' + str(port), 'tcp:' + str(port))
            created_ports.append(port)
    if args.section != 'backup':
        ux.adb('shell', 'pm', 'clear', args.package)
        ux.launch('http://127.0.0.1:8875/browser-ux.html')
        expect('welcome_title', False)
        root, _ = ux.nodes()
        address = ux.match(root, label('ui_edit_address'))
        menu = ux.match(root, label('cd_menu'))
        assert address is not None and menu is not None and ux.bounds(address)[3] < ux.bounds(menu)[1], 'Fresh install must use a top address bar and bottom navigation'
        ux.launch()
        expect('welcome_title')
        expect('welcome_features')
        expect('welcome_quick_setup')
        expect('password_create_master', False)
        expect('welcome_import_settings')
        root, _ = ux.nodes()
        rows = [ux.match(root, label(key)) for key in ('bottom_address_bar', 'welcome_set_default', 'welcome_import_settings')]
        assert all(row is not None for row in rows)
        assert ux.bounds(rows[0])[1] < ux.bounds(rows[1])[1] < ux.bounds(rows[2])[1], 'Welcome setup actions must follow the address-bar switch, with import last'
        screenshot('welcome-setup')
        onboarding_external_actions()
        ux.adb('shell', 'wm', 'size', '640x1120')
        ux.adb('shell', 'wm', 'density', '320')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
        expect('welcome_next')
        screenshot('welcome-large-text')
        tap('welcome_next')
        expect('password_create_master')
        screenshot('welcome-password-large-text')
        tap('onboarding_skip')
        expect('welcome_title', False)
        ux.adb('shell', 'wm', 'size', 'reset')
        ux.adb('shell', 'wm', 'density', 'reset')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', old_font)
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.launch()
        expect('welcome_title', False)
        record('External first launch opens its URL; welcome appears on explicit launch and is not repeated')
        if args.section == 'onboarding':
            apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2]
            report['apkSha256'] = ux.adb('shell', 'sha256sum', apk).split()[0]
            sys.exit(0)

        ux.launch('http://127.0.0.1:8875/browser-ux.html')
        ux.menu_item(label('menu_translate'))
        expect('first_use_translation')
        screenshot('translation-hint')
        tap('first_use_got_it')
        back()
        ux.menu_item(label('menu_translate'))
        expect('first_use_translation', False)
        back()
        record('Page translation hint is dismissible and shown once')

        ux.launch('http://127.0.0.1:8875/player-fixture.html?case=migration-video')
        ux.tap('Play fullscreen', timeout=15)
        root, _ = ux.nodes()
        system_prompt = next((n for n in root.iter('node') if n.get('package') == 'com.android.systemui'
                              and n.get('text') == 'Got it'), None)
        if system_prompt is not None:
            ux.tap_node(system_prompt)
        expect('first_use_got_it')
        root, _ = ux.nodes()
        # The imported language is still applied here, so the rows must be matched against every
        # localization of their resources instead of the English text this script starts with.
        for key in ('first_use_video_brightness', 'first_use_video_volume', 'first_use_video_seek'):
            assert ux.match(root, label(key)) is not None, 'Video gesture guide row missing: ' + key
        # The hint must remain after normal player controls auto-hide.
        time.sleep(4)
        expect('first_use_got_it')
        screenshot('video-hint')
        assert ux.match(ux.nodes()[0], 'player_title') is None, 'Guide must hide underlying player controls'
        back()
        expect('first_use_got_it', False)
        expect('ui_exit_fullscreen')
        back()
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.launch('http://127.0.0.1:8875/player-fixture.html?case=migration-video-again')
        ux.tap('Play fullscreen', timeout=15)
        expect('ui_exit_fullscreen')
        expect('first_use_got_it', False)
        back()
        expect('ui_exit_fullscreen', False)
        # UI automation can retain the video's landscape rotation. Restore the entry
        # orientation before DocumentsUI, where landscape IME extraction hides Save.
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', old_rotation)
        record('Enhanced video hint remains readable after controls hide and is not repeated')

        ux.launch('http://127.0.0.1:8875/browser-ux.html')
    else:
        ux.launch('http://127.0.0.1:8875/browser-ux.html')
    baseline = export('pure-migration-base.json')
    assert baseline['schemaVersion'] == 3
    baseline['passwords']['entries'] = [dict(id='migration-password', origin='https://accounts.example.test', username='migrated-user', password='migrated-secret')]
    m = baseline['migration']
    m['library'] = {'bookmark_folders': [[17, 0, 'Migration folder', 2]],
                    'bookmarks': [[21, 'Migration bookmark', 'https://example.test/saved', None, 12345, 17, 9]],
                    'history': [[31, 'Migration visit', 'https://example.test/visited', 12345, 7]]}
    long_url = 'https://example.test/' + 'a' * 800
    m['library']['bookmarks'].append([22, long_url, long_url, None, 12346, 17, 10])
    m['library']['history'].append([32, long_url, long_url, 12346, 1])
    m['translation'].update(provider='AZURE', azureKey='migration-test-key-' + str(time.time_ns()), azureRegion='westus', target='ja',
                            libreEndpoint='https://')
    m['reader'].update(size=24, lineHeight=2, paper='WARM')
    m['downloads'] = [dict(filename='old-device.bin', url='https://example.test/file', private=False,
                           status='COMPLETED', bytes=64, total=64, timestamp=12345,
                           mime='application/octet-stream', directory='Downloads'),
                      dict(filename='page-file.bin', url='', private=False,
                           status='COMPLETED', bytes=64, total=64, timestamp=12344,
                           mime='application/octet-stream', directory='Downloads')]
    source = ('// ==UserScript==\n// @name Migration script\n// @namespace pure.validation\n'
              '// @match http://127.0.0.1/*\n// @grant GM_getValue\n// ==/UserScript==\n'
              'console.log(GM_getValue("saved"));')
    m['scripts'] = [dict(source=source, url=None, requires=[], enabled=True, values={'saved': 42}, resources={})]
    m['tabs'] = {'tabs': [{'id': 'migration-tab', 'url': 'http://127.0.0.1:8875/browser-ux.html#restored',
                         'title': 'Migrated tab', 'group': 'Migration'}], 'current': 0}
    baseline['settings']['home']['restoreLastSession'] = True
    ux.adb('shell', 'pm', 'grant', args.package, 'android.permission.POST_NOTIFICATIONS')
    completed_name = 'pure-migration-completed-' + str(time.time_ns()) + '.bin'
    completed_path = '/sdcard/Download/' + completed_name
    register_device_file(completed_path)
    completed = start_download('Quick file', completed_name, 'COMPLETED')
    assert completed['filename'] == completed_name
    completed_hash = ux.adb('shell', 'sha256sum', completed_path).split()[0]
    expect_completion_notification(True)
    partial = start_download('Slow file A', 'pure-migration-partial.bin', 'DOWNLOADING')
    ux.menu_item(label('menu_downloads'))
    ux.tap(ux.download_row_action('pause', partial['filename']))
    ux.expect(ux.download_row_action('resume', partial['filename']))
    partial_dir = '/data/data/' + args.package + '/no_backup/browser-downloads/' + str(partial['id'])
    assert ux.adb('shell', 'ls', partial_dir).strip()
    back()
    back()
    restore(baseline, 'pure-migration-restore.json')
    deadline = time.monotonic() + 10
    while subprocess.run(ux.ADB + ['shell', 'test', '-d', partial_dir]).returncode == 0:
        assert time.monotonic() < deadline, 'Replaced download temporary files were not removed'
        time.sleep(.2)
    assert ux.adb('shell', 'sha256sum', completed_path).split()[0] == completed_hash
    expect_completion_notification(False)
    record('Restoring records removes replaced partial downloads and notifications while retaining completed files')
    roundtrip = export('pure-migration-roundtrip.json')
    assert roundtrip['passwords'] == baseline['passwords']
    result = roundtrip['migration']
    assert result['library']['bookmark_folders'] == m['library']['bookmark_folders']
    assert result['library']['bookmarks'] == m['library']['bookmarks']
    assert all(row in result['library']['history'] for row in m['library']['history'])
    assert result['scripts'] == m['scripts']
    assert result['reader'] == m['reader']
    assert result['translation'] == m['translation']
    assert result['downloads'] == m['downloads']
    assert any(tab['id'] == 'migration-tab' and tab['group'] == 'Migration' for tab in result['tabs']['tabs'])
    ux.menu_item(label('menu_downloads'))
    expect('download_record_only')
    for row in m['downloads']:
        ux.expect(ux.download_row_action('retry', row['filename']), present=False)
        ux.expect(ux.download_row_action('resume', row['filename']), present=False)
    screenshot('download-record')
    ux.tap('page-file.bin')
    expect('download_details')
    expect('download_copy_source', False)
    expect('download_confirm_source', False)
    screenshot('page-file-record')
    record('Real SAF import/export preserves library identities, scripts, translation keys, reader style, tabs and inert download records')
    record('Long fallback titles and an unfinished translation endpoint survive backup and restore unchanged')
    back()
    back()
    back()
    invalid = json.loads(json.dumps(baseline))
    invalid['migration']['library']['bookmark_folders'][0][2] = ' \t '
    restore(invalid, 'pure-migration-invalid-folder.json', invalid=True)
    after_invalid = export('pure-migration-after-invalid.json')['migration']['library']
    assert after_invalid['bookmark_folders'] == m['library']['bookmark_folders']
    assert after_invalid['bookmarks'] == m['library']['bookmarks']
    record('A blank folder name is rejected before import and the existing bookmark library stays readable')

    html_name = 'pure-migration-unicode.html'
    html = args.output / html_name
    html.write_text('<DL><H3>' + '😀' * 65 + '</H3><DL><A HREF="https://example.test/emoji">Emoji bookmark</A></DL></DL>', encoding='utf-8')
    register_device_file('/sdcard/Download/' + html_name)
    ux.adb('push', str(html), files[-1])
    ux.adb('shell', 'content', 'call', '--uri', 'content://media', '--method', 'scan_file',
           '--arg', files[-1].replace('/sdcard/', '/storage/emulated/0/'))
    ux.menu_item(label('menu_bookmarks'))
    tap('bookmarks_transfer')
    tap('bookmarks_import')
    ux.open_downloads_directory()
    ux.expect(html_name, timeout=15)
    root, _ = ux.nodes()
    row = next(n for n in root.iter('node') if n.get('resource-id', '').endswith('/item_root')
               and ux.match(n, html_name) is not None)
    ux.tap_node(row)
    root, _ = ux.nodes(await_labels=[label('bookmarks_import')], timeout_ms=15000)
    choices = [n for n in root.iter('node') if ux.visible(n) and n.get('text') in ux.labels(label('bookmarks_import'))]
    ux.tap_node(max(choices, key=lambda n: ux.bounds(n)[1]))
    ux.tap('😀' * 64, timeout=15)
    ux.expect('Emoji bookmark')
    record('HTML bookmark import handles supplementary Unicode folder names without rejecting the file')
    cancelled_exports()
    failed_export()
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2]
    report['apkSha256'] = ux.adb('shell', 'sha256sum', apk).split()[0]
except Exception as error:
    report['error'] = repr(error)
    raise
finally:
    primary = primary_error_active()
    steps = [
        ('wm-size', lambda: ux.adb('shell', 'wm', 'size', 'reset')),
        ('wm-density', lambda: ux.adb('shell', 'wm', 'density', 'reset')),
        ('font-scale', lambda: ux.adb('shell', 'settings', 'put', 'system', 'font_scale', old_font)),
        ('user-rotation', lambda: ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', old_rotation)),
    ]
    steps += created_resource_cleanup(ux.adb, files, directories)
    steps += [('reverse:' + str(port), lambda port=port: ux.adb(
        'reverse', '--remove', 'tcp:' + str(port))) for port in created_ports]
    if not was_root:
        steps += [('unroot', lambda: ux.adb('unroot')),
                  ('wait-for-device', lambda: ux.adb('wait-for-device'))]
    cleanup_errors = run_cleanup(steps)
    if cleanup_errors:
        report['cleanupErrors'] = cleanup_errors
        print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
    try:
        (args.output / 'result.json').write_text(
            json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    except Exception as write_error:
        if not primary:
            raise
        print('RESULT WRITE FAILED:', repr(write_error), flush=True)
    if cleanup_errors and not primary:
        raise AssertionError('Cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))
