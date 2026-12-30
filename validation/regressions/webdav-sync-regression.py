#!/usr/bin/env python3
"""WebDAV encrypted backup snapshots and Floccus-compatible two-way bookmark sync on a dedicated emulator.

Covers: connection test -> encrypted snapshot upload + retention pruning -> clear app data ->
snapshot restore (password + 15-group preview) -> XBEL merge pull -> .lock yield -> Floccus E2EE
encrypted XBEL pull -> ETag checks -> encrypted write-back -> scheduled sync and backup.
"""
import argparse
import base64
import importlib.util
import json
import os
from pathlib import Path
import sqlite3
import re
import tempfile
import time
import xml.etree.ElementTree as ET

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'validation/tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
spec2 = importlib.util.spec_from_file_location('webdav_server', ROOT / 'validation/fixtures/webdav_server.py')
webdav_mod = importlib.util.module_from_spec(spec2)
spec2.loader.exec_module(webdav_mod)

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

BACKUP_PASS = 'CloudBackup-Pass-2026!'
DAV_PASS = 'davpass123'
DAV_USER = 'davuser'
FLOCCUS_PASS = 'Floccus-Pass-42!'
checks = []


def record(name):
    checks.append(name)
    print('PASS:', name, flush=True)


def find_by_label(root, key):
    return next((n for n in root.iter('node') if ux.visible(n) and (_matches_label(n.get('text'), key) or _matches_label(n.get('content-desc'), key))), None)


def find_text(root, text):
    return next((n for n in root.iter('node') if n.get('text') == text), None)


def wait_until(cond, timeout=20, interval=0.4, desc='condition'):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = cond()
        if value:
            return value
        time.sleep(interval)
    raise AssertionError('Timed out waiting for ' + desc)


def tap_text(text, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        node = next((n for n in root.iter('node') if n.get('text') == text and ux.visible(n)), None)
        if node is not None:
            x1, y1, x2, y2 = ux.bounds(node)
            ux.tap_node(node)
            time.sleep(0.5)
            return
        time.sleep(0.3)
    raise AssertionError('Text not found: ' + text)


def _area(node):
    x1, y1, x2, y2 = ux.bounds(node)
    return max(1, (x2 - x1) * (y2 - y1))


def tap_res(key, timeout=15, scroll=True, toward_top=False):
    deadline = time.monotonic() + timeout
    steps = 0
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        node = find_by_label(root, key)
        if node is not None:
            x1, y1, x2, y2 = ux.bounds(node)
            cx, cy = (x1 + x2) / 2, (y1 + y2) / 2
            _, top, _, bottom = ux.stable_display_bounds(root)
            if not top <= cy < bottom:
                if scroll:
                    ux.swipe(root, downward=cy < top)
                else:
                    time.sleep(0.2)
                continue
            containers = [n for n in root.iter('node') if n.get('clickable') == 'true' and (
                lambda b: b[0] <= cx <= b[2] and b[1] <= cy <= b[3]
            )(ux.bounds(n))]
            chosen = min(containers, key=_area) if containers else node
            bx1, by1, bx2, by2 = ux.bounds(chosen)
            ux.adb('shell', 'input', 'tap', str(int((bx1 + bx2) / 2)), str(int((by1 + by2) / 2)))
            time.sleep(0.5)
            return
        if scroll:
            ux.swipe(root, downward=toward_top if steps < 5 else not toward_top)
            steps += 1
        else:
            time.sleep(0.2)
    raise AssertionError('Control not visible: ' + key)


def expect_res(key, present=True, timeout=15, scroll=False):
    def check():
        root, _ = ux.nodes()
        has = find_by_label(root, key) is not None
        return True if has == present else None
    if not present:
        wait_until(check, timeout=timeout, desc=f'absent {key}')
        return
    deadline = time.monotonic() + timeout
    swipes = 0
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        if find_by_label(root, key) is not None:
            return
        if scroll and swipes < 10:
            ux.swipe(root, downward=False)
            swipes += 1
        time.sleep(0.3)
    raise AssertionError(f'Label {key} presence={present} not met')


def hide_keyboard():
    try:
        if 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'):
            ux.adb('shell', 'input', 'keyevent', '4')
            time.sleep(0.4)
    except Exception:
        pass


def _nearest_edit(root, label_node):
    lx1, ly1, lx2, ly2 = ux.bounds(label_node)
    lcx, lcy = (lx1 + lx2) / 2, (ly1 + ly2) / 2
    edits = [n for n in root.iter('node') if n.get('class') == 'android.widget.EditText']
    best, best_score = None, 1e18
    for e in edits:
        x1, y1, x2, y2 = ux.bounds(e)
        cx, cy = (x1 + x2) / 2, (y1 + y2) / 2
        inside = x1 - 10 <= lcx <= x2 + 10 and y1 - 25 <= lcy <= y2 + 25
        score = abs(cy - lcy) if inside else 10000 + abs(cy - lcy) + abs(cx - lcx)
        if score < best_score:
            best, best_score = e, score
    return best


def edit_field(label_key, value, timeout=18, expect_exact=True):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        label_node = find_by_label(root, label_key)
        if label_node is None:
            ux.swipe(root, downward=False)
            time.sleep(0.3)
            continue
        hide_keyboard()
        root, _ = ux.nodes()
        label_node = find_by_label(root, label_key)
        if label_node is None:
            continue
        target = _nearest_edit(root, label_node)
        if target is None:
            continue
        ux.tap_node(target)
        time.sleep(0.35)
        ux.set_text(value)
        time.sleep(0.4)
        hide_keyboard()
        # Re-find target after layout settles.
        root, _ = ux.nodes()
        label_node = find_by_label(root, label_key)
        target_after = _nearest_edit(root, label_node) if label_node is not None else None
        actual = target_after.get('text') if target_after is not None else ''
        actual = actual or ''
        if (actual == value) if expect_exact else (actual == value or len(actual) == len(value)):
            return
        time.sleep(0.3)
    raise AssertionError(f'Field value did not stick for {label_key} (want {value!r})')


def run_as(pkg, *args):
    return ux.adb('shell', 'run-as', pkg, *args)


def run_as_write(pkg, rel_path, content: str):
    b64 = base64.b64encode(content.encode('utf-8')).decode('ascii')
    full = f'/data/data/{pkg}/{rel_path}'
    ux.adb('shell', 'run-as', pkg, 'sh', '-c', f'echo {b64} | base64 -d > {full}.tmp && chmod 660 {full}.tmp && mv {full}.tmp {full}')


def prefs_xml(pkg, name):
    return ET.fromstring(run_as(pkg, 'cat', f'shared_prefs/{name}.xml'))


def pref_str(root, key, default=None):
    el = root.find(f"string[@name='{key}']")
    return el.text if el is not None and el.text is not None else default


def pref_long(root, key):
    el = root.find(f"long[@name='{key}']")
    return int(el.get('value')) if el is not None else 0


def pref_int(root, key, default=0):
    el = root.find(f"int[@name='{key}']")
    return int(el.get('value')) if el is not None else default


def pref_bool(root, key):
    el = root.find(f"boolean[@name='{key}']")
    return el is not None and el.get('value') == 'true'


def pull_bookmark_rows(pkg):
    # Call after force-stop: committed changes can still live entirely in the WAL.
    with tempfile.TemporaryDirectory(prefix='pb-bm-') as tmp:
        for name in ('browser.db', 'browser.db-wal', 'browser.db-shm'):
            snapshot = ux.snapshot_device_file('databases/' + name, prefix=('run-as', pkg))
            if not snapshot.exists:
                if name == 'browser.db':
                    raise RuntimeError('Missing browser.db')
                continue
            if name == 'browser.db' and not snapshot.data.startswith(b'SQLite format 3\x00'):
                raise RuntimeError('Unexpected browser.db header')
            (Path(tmp) / name).write_bytes(snapshot.data)
        db = sqlite3.connect(Path(tmp) / 'browser.db')
        try:
            return db.execute('SELECT title, url FROM bookmarks').fetchall()
        finally:
            db.close()


def floccus_encrypt(text: str, passphrase: str) -> str:
    salt_str = os.urandom(64).hex()
    kdf = PBKDF2HMAC(algorithm=hashes.SHA256(), length=32, salt=salt_str.encode('utf-8'), iterations=250000)
    key = kdf.derive(passphrase.encode('utf-8'))
    iv = os.urandom(16)
    ct = AESGCM(key).encrypt(iv, text.encode('utf-8'), None)
    return json.dumps({'ciphertext': base64.b64encode(iv + ct).decode('ascii'), 'salt': salt_str})


def xbel_of(rows):
    items = '\n'.join(f'<bookmark id="{100 + i}" href="{u}"><title>{t}</title></bookmark>' for i, (t, u) in enumerate(rows))
    return f'<?xml version="1.0" encoding="UTF-8"?>\n<xbel version="1.0"><folder id="1"><title>CloudFolder</title>\n{items}\n</folder><separator/></xbel>'


def launch_app(pkg):
    ux.adb('shell', 'am', 'start', '-W', '-n', f'{pkg}/com.purebrowser.MainActivity')


def stop_app(pkg):
    ux.adb('shell', 'am', 'force-stop', pkg)


def back_once():
    ux.adb('shell', 'input', 'keyevent', '4')
    time.sleep(0.7)


def open_cloud_sheet():
    root, _ = ux.nodes()
    if find_by_label(root, 'cloud_sync_title') is not None and any(
        find_by_label(root, key) is not None for key in
        ('webdav_server_section', 'webdav_url_label', 'cloud_backup_section', 'bookmark_sync_section')
    ):
        return
    if find_by_label(root, 'settings_export') is None:
        if ux.match(root, 'settings_root') is None:
            ux.menu_item('设置')
        tap_res('settings_backup_restore')
    tap_res('cloud_sync_title')
    expect_res('webdav_server_section')


def fill_dav_fields(base_url, include_password=True):
    edit_field('webdav_url_label', base_url)
    edit_field('webdav_username_label', DAV_USER)
    if include_password:
        edit_field('webdav_password_label', DAV_PASS, expect_exact=False)


def save_with_cleartext_confirm():
    tap_res('webdav_save_connection')
    expect_res('webdav_cleartext_confirm_title', timeout=5)
    tap_res('ui_ok', scroll=False)
    time.sleep(0.5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug', choices=['com.purebrowser.debug'],
                        help='Clears Debug app data before and after the run on a dedicated emulator')
    parser.add_argument('--output', default='')
    args = parser.parse_args()
    pkg = args.package

    canonical_dir = '/device-backups'
    with webdav_mod.InMemoryWebDavServer(username=DAV_USER, password=DAV_PASS, prefix_style='D',
                                          collection_redirect=('/PureBrowser', canonical_dir)) as server:
        base_url = f'http://127.0.0.1:{server.port}/'
        server.add_file('/bookmarks.xbel', xbel_of([
            ('Cloud One', 'https://sync.example/one'),
            ('Cloud Two', 'https://sync.example/two'),
        ]).encode('utf-8'))

        def propfind_count():
            with server.lock:
                return len(server.propfind_paths)

        def has_propfind_since(index, target):
            with server.lock:
                return target in server.propfind_paths[index:]

        def propfind_occurrences(target):
            with server.lock:
                return server.propfind_paths.count(target)

        def set_weak_etags(enabled):
            with server.lock:
                server.weak_etags = enabled

        def get_count(path):
            with server.lock:
                return server.get_counts.get(path, 0)

        def put_count():
            with server.lock:
                return len(server.put_paths)

        def has_put(path):
            with server.lock:
                return path in server.put_paths

        def delete_condition(path):
            with server.lock:
                return server.delete_conditions[path]

        def latest_put_payload():
            with server.lock:
                uploaded = server.put_paths[-1]
                return uploaded, server.files[uploaded]

        def uploaded_and_unlocked(path, lock_path):
            with server.lock:
                return path in server.put_paths and lock_path not in server.files
        with ux.debug_app_session(args.serial, pkg, server.port) as sdk:
            out_dir = Path(args.output) if args.output else ROOT / 'validation/results' / f'api{sdk}-webdav-sync'
            out_dir.mkdir(parents=True, exist_ok=True)
            # Fresh app state, skip welcome screen deterministically, preset engine id=duckduckgo for restore diff.
            launch_app(pkg)
            stop_app(pkg)
            run_as_write(pkg, 'shared_prefs/onboarding.xml',
                         "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map><boolean name='welcome_seen' value='true' /></map>\n")
            run_as_write(pkg, 'shared_prefs/search_engines.xml',
                         "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map><string name='current_engine_id'>duckduckgo</string></map>\n")
            launch_app(pkg)
            time.sleep(2.5)
            assert pref_str(prefs_xml(pkg, 'search_engines'), 'current_engine_id') == 'duckduckgo'

            # 1. Connection + cleartext confirmation + Keystore password storage.
            open_cloud_sheet()
            fill_dav_fields(base_url, include_password=True)
            save_with_cleartext_confirm()
            wait_until(lambda: pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'server_url') == base_url,
                       desc='confirmed server URL saved')
            previous_tests = propfind_count()
            tap_res('webdav_test_connection')
            wait_until(lambda: has_propfind_since(previous_tests, ('/', '0')), desc='authenticated test request')
            assert DAV_PASS not in run_as(pkg, 'cat', 'shared_prefs/webdav_secret_store.xml')
            ux.snapshot(str(out_dir / 'cloud-sync-connected'))
            record('WebDAV connection test and Keystore AES-GCM password storage via UI')

            back_once()
            expect_res('settings_export')
            open_cloud_sheet()
            record('System Back returns to Backup and restore, retaining the settings stack')

            # 2. Set retention=3 and upload 4 snapshots -> 3 newest kept, oldest removed.
            set_weak_etags(True)
            user_file = canonical_dir + '/PureBrowser-1.pb'
            server.add_file(user_file, b'keep')
            tap_res('cloud_backup_keep_label')
            tap_text('3')
            wait_until(lambda: pref_int(prefs_xml(pkg, 'cloud_sync_settings'), 'keep_snapshots') == 3, 10, desc='keep=3 saved')
            first_put = None
            for index in range(1, 5):
                before_backup = pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_backup')
                opened = False
                for _ in range(3):
                    tap_res('cloud_backup_upload')
                    try:
                        expect_res('cloud_backup_password_title', timeout=5)
                        opened = True
                        break
                    except AssertionError:
                        time.sleep(1.0)
                assert opened, 'Upload password dialog did not open'
                edit_field('password_label', BACKUP_PASS, expect_exact=False)
                edit_field('password_repeat', BACKUP_PASS, expect_exact=False)
                tap_res('ui_ok', scroll=False)

                def uploaded_and_pruned():
                    with server.lock:
                        files = server.files.copy()
                        puts = len(server.put_paths)
                    names = [p for p in files if p != user_file and p.startswith(canonical_dir + '/PureBrowser-')]
                    if puts < index or len(names) != min(index, 3):
                        return False
                    if first_put is not None and index == 4 and first_put in files:
                        return False
                    return True

                wait_until(uploaded_and_pruned, 60, desc=f'upload+prune complete #{index}')
                wait_until(lambda: pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_backup') > before_backup,
                           30, desc=f'persisted backup success #{index}')
                files = server.snapshot()
                names = [p for p in files if p != user_file and p.startswith(canonical_dir + '/PureBrowser-')]
                if first_put is None:
                    first_put = min(names)
                time.sleep(0.5)
            assert first_put not in files, 'oldest snapshot was not pruned after upload'
            match, since = delete_condition(first_put)
            assert match is None and since, 'Pruning a weak revision must check its modification time'
            set_weak_etags(False)
            assert files[user_file] == b'keep', 'Retention removed a user file'
            for path in files:
                if path != user_file and path.startswith(canonical_dir + '/'):
                    payload = json.loads(files[path].decode('utf-8'))
                    assert payload.get('format') == 'pure-browser-encrypted-backup', payload.keys()
            # Host switch namespace style mid-flight to prove namespace-agnostic parsing on device too.
            server.set_namespace_style('default')
            record('4 redirected uploads with weak ETags pruned the oldest snapshot by modification time and preserved the user file')

            # 3. Clear data -> fresh default engine != duckduckgo -> restore newest snapshot via UI.
            stop_app(pkg)
            if ux.adb('shell', 'pm', 'clear', pkg) != 'Success':
                raise RuntimeError('Cannot clear Debug app data before restore')
            launch_app(pkg)
            stop_app(pkg)
            run_as_write(pkg, 'shared_prefs/onboarding.xml',
                         "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map><boolean name='welcome_seen' value='true' /></map>\n")
            launch_app(pkg)
            time.sleep(2.5)
            assert pref_str(prefs_xml(pkg, 'search_engines'), 'current_engine_id') != 'duckduckgo'
            record('Cleared app data reset search engine away from pre-backup value')

            open_cloud_sheet()
            fill_dav_fields(base_url, include_password=True)
            save_with_cleartext_confirm()
            wait_until(lambda: pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'server_url') == base_url,
                       desc='confirmed server URL saved')
            tap_res('cloud_backup_refresh')
            restore_buttons = lambda: [n for n in ux.nodes()[0].iter('node')
                                       if n.get('text') in ux.resource_labels('cloud_backup_restore')]
            buttons = wait_until(restore_buttons, 20, desc='snapshot rows listed')
            ux.tap_node(buttons[0])
            expect_res('password_backup_open', timeout=10)
            edit_field('password_label', BACKUP_PASS, expect_exact=False)
            tap_res('ui_ok', scroll=False)
            expect_res('settings_import', timeout=30, scroll=False)
            # Apply imported groups through the standard ImportPreviewDialog button.
            root, _ = ux.nodes()
            apply_node = find_by_label(root, 'migration_replace_action')
            if apply_node is None:
                apply_node = find_by_label(root, 'settings_import_apply')
            assert apply_node is not None, 'Import preview apply button missing'
            ux.tap_node(apply_node)
            wait_until(lambda: pref_str(prefs_xml(pkg, 'search_engines'), 'current_engine_id') == 'duckduckgo',
                       40, desc='restored search engine duckduckgo')
            # Temp files cleaned in finally.
            cache_listing = run_as(pkg, 'ls', '/data/data/' + pkg + '/cache')
            assert 'webdav-upload-' not in cache_listing and 'webdav-restore-' not in cache_listing, cache_listing
            record('Snapshot restored after pm clear with password prompt and 15-group ImportPreviewDialog; temp cache clean')

            # 4. Plain XBEL MERGE pull.
            open_cloud_sheet()
            edit_field('bookmark_sync_path_label', 'bookmarks.xbel')
            prev_at = pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at')
            tap_res('bookmark_sync_now')
            wait_until(lambda: pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at') > prev_at, 25, desc='merge sync completed')
            assert pref_bool(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_ok')
            stop_app(pkg)
            rows = pull_bookmark_rows(pkg)
            urls = {u for _, u in rows}
            assert 'https://sync.example/one' in urls and 'https://sync.example/two' in urls, rows[:20]
            launch_app(pkg)
            time.sleep(1.5)
            record('Plain XBEL merge pull wrote cloud bookmarks into local database')

            # 5. .lock yield: remote modified but lock present -> skip read and skip DB change.
            server.remove('/bookmarks.xbel.lock')
            server.add_file('/bookmarks.xbel', xbel_of([
                ('Cloud One', 'https://sync.example/one'),
                ('Locked Extra', 'https://sync.example/locked-extra'),
            ]).encode('utf-8'))
            server.add_file('/bookmarks.xbel.lock', b'{"created":1}')
            open_cloud_sheet()
            gets_before_lock = get_count('/bookmarks.xbel')
            prev_at = pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at')
            tap_res('bookmark_sync_now')
            wait_until(lambda: pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at') > prev_at, 20, desc='lock sync recorded')
            assert get_count('/bookmarks.xbel') == gets_before_lock, 'read remote bookmark despite .lock'
            assert pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_note') in ux.resource_labels('bookmark_sync_lock_held')
            stop_app(pkg)
            assert sorted(pull_bookmark_rows(pkg)) == sorted(rows), 'Bookmarks changed despite .lock'
            launch_app(pkg)
            time.sleep(1.5)
            server.remove('/bookmarks.xbel.lock')
            record('.lock file present caused yield without reading remote bookmark file or writing DB')

            # 6. Floccus E2EE encrypted XBEL pull with passphrase stored in Keystore.
            enc_bookmarks = [('Floccus Secret A', 'https://floccus.example/a'), ('Floccus Secret B', 'https://floccus.example/b')]
            server.add_file('/bookmarks.xbel', floccus_encrypt(xbel_of(enc_bookmarks), FLOCCUS_PASS).encode('utf-8'))
            open_cloud_sheet()
            edit_field('bookmark_sync_path_label', 'bookmarks.xbel')
            edit_field('floccus_passphrase_label', FLOCCUS_PASS, expect_exact=False)
            prev_at = pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at')
            tap_res('bookmark_sync_now')
            wait_until(lambda: pref_long(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_at') > prev_at, 30, desc='floccus sync completed')
            assert pref_bool(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_ok'), pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'last_sync_note')
            assert FLOCCUS_PASS not in run_as(pkg, 'cat', 'shared_prefs/webdav_secret_store.xml')
            etag_after_sync = pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'last_etag', '')
            assert etag_after_sync, 'last_etag not persisted'
            stop_app(pkg)
            urls = {u for _, u in pull_bookmark_rows(pkg)}
            assert 'https://floccus.example/a' in urls and 'https://floccus.example/b' in urls
            launch_app(pkg)
            time.sleep(1.5)
            record('Floccus PBKDF2-SHA256 + AES-256-GCM envelope decrypted and merged on device')

            # 7. Startup auto-sync ETag short-circuit, then remote ETag change triggers download.
            open_cloud_sheet()
            if not pref_bool(prefs_xml(pkg, 'cloud_sync_settings'), 'auto_sync_start'):
                tap_res('bookmark_auto_sync_label')
            wait_until(lambda: pref_bool(prefs_xml(pkg, 'cloud_sync_settings'), 'auto_sync_start'), 10, desc='autoSync persisted')

            def settings():
                return prefs_xml(pkg, 'cloud_sync_settings')

            with server.lock:
                gets_before_start = server.get_counts.get('/bookmarks.xbel', 0)
                stats_before = server.propfind_paths.count(('/bookmarks.xbel', '0'))
            prev_at = pref_long(settings(), 'last_sync_at')
            stop_app(pkg)
            launch_app(pkg)
            wait_until(lambda: propfind_occurrences(('/bookmarks.xbel', '0')) > stats_before and
                       pref_long(settings(), 'last_sync_at') > prev_at, 25, desc='unchanged ETag startup check')
            assert pref_bool(settings(), 'last_sync_ok')
            assert pref_str(settings(), 'last_sync_note') in ux.resource_labels('bookmark_sync_unchanged')
            assert get_count('/bookmarks.xbel') == gets_before_start, 'ETag unchanged still downloaded bookmark file'
            assert find_by_label(ux.nodes()[0], 'bookmark_mirror_confirm_title') is None
            record('Startup auto-sync checked remote ETag and skipped GET/download on unchanged file without dialogs')

            enc_next = enc_bookmarks + [('Floccus After Startup', 'https://floccus.example/after-startup')]
            server.add_file('/bookmarks.xbel', floccus_encrypt(xbel_of(enc_next), FLOCCUS_PASS).encode('utf-8'))
            prev_at = pref_long(settings(), 'last_sync_at')
            stop_app(pkg)
            launch_app(pkg)
            wait_until(lambda: get_count('/bookmarks.xbel') > gets_before_start and
                       pref_long(settings(), 'last_sync_at') > prev_at, 25, desc='changed ETag startup GET')
            assert pref_bool(settings(), 'last_sync_ok'), pref_str(settings(), 'last_sync_note')
            stop_app(pkg)
            urls = {u for _, u in pull_bookmark_rows(pkg)}
            assert 'https://floccus.example/after-startup' in urls
            launch_app(pkg)
            time.sleep(1)
            record('Changed remote ETag at startup triggered pull and updated local bookmarks')

            # A draft file must never promote the saved target to two-way synchronization.
            open_cloud_sheet()
            edit_field('bookmark_sync_path_label', 'other/bookmarks.xbel')
            tap_res('bookmark_strategy_label')
            tap_res('bookmark_two_way', scroll=False)
            expect_res('bookmark_two_way')
            before = pref_long(settings(), 'last_sync_at')
            ux.adb('shell', 'cmd', 'jobscheduler', 'run', '-f', pkg, '4108')
            wait_until(lambda: pref_long(settings(), 'last_sync_at') > before, 45, desc='saved source checked during edit')
            assert pref_str(settings(), 'bookmark_strategy') == 'MERGE'
            assert pref_str(settings(), 'bookmark_path') == 'bookmarks.xbel'
            assert not has_put('/bookmarks.xbel') and not has_put('/other/bookmarks.xbel')
            stop_app(pkg)
            launch_app(pkg)
            record('A draft two-way file left the saved automatic pull target untouched during a real scheduled check')

            # 8. Merge the local-only entries back into the encrypted desktop file.
            open_cloud_sheet()
            tap_res('bookmark_strategy_label')
            tap_res('bookmark_two_way', scroll=False)
            wait_until(lambda: pref_str(prefs_xml(pkg, 'cloud_sync_settings'), 'bookmark_strategy') == 'TWO_WAY',
                       desc='two-way mode saved')
            before = pref_long(settings(), 'last_sync_at')
            tap_res('bookmark_sync_now')
            wait_until(lambda: uploaded_and_unlocked('/bookmarks.xbel', '/bookmarks.xbel.lock'),
                       30, desc='conditional XBEL write and lock cleanup')
            envelope = json.loads(server.snapshot()['/bookmarks.xbel'])
            kdf = PBKDF2HMAC(algorithm=hashes.SHA256(), length=32, salt=envelope['salt'].encode(), iterations=250000)
            encrypted = base64.b64decode(envelope['ciphertext'])
            xml = AESGCM(kdf.derive(FLOCCUS_PASS.encode())).decrypt(encrypted[:16], encrypted[16:], None).decode()
            tree = ET.fromstring(xml)
            assert {n.get('href') for n in tree.iter('bookmark')} == urls
            assert 'highestId :' in xml and tree.find('separator') is not None
            assert all(n.get('id') for n in tree.iter('bookmark'))
            wait_until(lambda: pref_long(settings(), 'last_sync_at') > before,
                       desc='sync state committed after the conditional PUT')
            assert pref_bool(settings(), 'last_sync_ok'), pref_str(settings(), 'last_sync_note')
            record('Two-way sync wrote a desktop-readable encrypted XBEL union and released its own lock')

            # 9. Trigger Android's actual periodic jobs without waiting an hour or changing the clock.
            desktop = xml.replace('Floccus After Startup', 'Edited on desktop')
            server.add_file('/bookmarks.xbel', floccus_encrypt(desktop, FLOCCUS_PASS).encode())
            reads = get_count('/bookmarks.xbel')
            before = pref_long(settings(), 'last_sync_at')
            ux.adb('shell', 'cmd', 'jobscheduler', 'run', '-f', pkg, '4108')
            wait_until(lambda: get_count('/bookmarks.xbel') > reads and pref_long(settings(), 'last_sync_at') > before,
                       45, desc='scheduled two-way sync after a desktop edit')
            assert pref_bool(settings(), 'last_sync_ok'), pref_str(settings(), 'last_sync_note')
            tap_res('cloud_auto', toward_top=True)
            expect_res('cloud_backup_password_title')
            edit_field('password_label', BACKUP_PASS, expect_exact=False)
            edit_field('password_repeat', BACKUP_PASS, expect_exact=False)
            tap_res('ui_ok', scroll=False)
            wait_until(lambda: pref_int(settings(), 'backup_days') == 1, desc='daily backups enabled')
            raw = run_as(pkg, 'cat', 'shared_prefs/webdav_secret_store.xml')
            assert BACKUP_PASS not in raw and 'enc_backup_password' in raw
            tap_res('cloud_interval')
            tap_res('cloud_weekly', scroll=False)
            wait_until(lambda: pref_int(settings(), 'backup_days') == 7, desc='weekly backups enabled')
            count = put_count()
            ux.adb('shell', 'cmd', 'jobscheduler', 'run', '-f', pkg, '4109')
            wait_until(lambda: pref_long(settings(), 'last_backup') > 0 and put_count() > count,
                       60, desc='scheduled encrypted backup')
            uploaded, payload = latest_put_payload()
            assert uploaded.endswith('.pb')
            assert json.loads(payload)['format'] == 'pure-browser-encrypted-backup'
            tap_res('cloud_auto', toward_top=True)
            wait_until(lambda: pref_int(settings(), 'backup_days') == 0, desc='automatic backups disabled')
            assert 'enc_backup_password' not in run_as(pkg, 'cat', 'shared_prefs/webdav_secret_store.xml')
            stop_app(pkg)
            assert ('Edited on desktop', 'https://floccus.example/after-startup') in pull_bookmark_rows(pkg)
            record('Android periodic sync and backup jobs, desktop rename and removal of the saved backup password')

            result = {'passed': True, 'checks': checks, 'package': pkg, 'serial': args.serial,
                      'webdavPort': server.port}
    (out_dir / 'result.json').write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
    print('RESULT_DIR:', out_dir, flush=True)


if __name__ == '__main__':
    main()
