#!/usr/bin/env python3
"""Validate embedded installation and automatic migration on a disposable QA emulator.

Install/seed a published old app first. This script upgrades it to the supplied bridge,
cancels one install, then completes the system installer and declines removal to verify data.
After comparing data, confirms removal and checks that the new browser stays open.
"""
import argparse
from contextlib import contextmanager
import hashlib
import importlib.util
import json
import re
import zipfile
from pathlib import Path
import sqlite3
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'validation/tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def preferences(package, name):
    text = ux.adb('shell', 'cat', f'/data/data/{package}/shared_prefs/{name}.xml')
    return {node.get('name'): node.text if node.tag == 'string' else node.get('value') for node in ET.fromstring(text)}


# Old switches the current version neither reads nor writes: a landscape video rotates by itself
# when it enters fullscreen and a speed change only applies to the video being played.
RETIRED_PREFERENCES = frozenset({'video_landscape', 'video_remember_speed'})


def check_migrated_preferences(before):
    """Every saved preference must reach the new app, reported by name when it does not.

    The target file is read once and every source key is compared, so a key the migration
    dropped cannot hide inside the intersection of both key sets. Only RETIRED_PREFERENCES may
    be absent; a retired key that is still written must keep its saved value, because nothing
    in the new version consumes it or rewrites it.

    One value legitimately changes. The old app kept the chosen speed after the user turned
    "remember playback speed" off and never applied it, so a saved video_remember_speed of
    exactly 'false' migrates as '1.0'. Every other switch state, including an absent one, still
    has to arrive unchanged, and a missing video_speed stays a failure.
    """
    after = preferences('com.purebrowser', 'browser_preferences')
    remembered_off = before.get('video_remember_speed') == 'false'
    for key, value in before.items():
        if key not in after:
            assert key in RETIRED_PREFERENCES, 'Migrated preference missing: ' + key
        else:
            expected = '1.0' if key == 'video_speed' and remembered_off else value
            assert after[key] == expected, 'Migrated preference changed: %s (%r -> %r)' % (key, expected, after[key])


def check_history_rows(before, after, active_url=None, visit_window=None):
    """Keep migrated identities and data, allowing the restored page's actual visit."""
    if active_url is None:
        assert before == after, 'history'
        return
    by_id = {row[0]: row for row in after}
    for old in before:
        restored = by_id.get(old[0])
        assert restored is not None and restored[2] == old[2], ('history identity', old)
        if old[2] == active_url and restored[4] > old[4]:
            assert visit_window[0] <= restored[3] <= visit_window[1], ('history visit time', restored)
        else:
            assert restored == old, ('history data', old, restored)


@contextmanager
def offline():
    wifi = ux.adb('shell', 'settings', 'get', 'global', 'wifi_on').strip()
    data = ux.adb('shell', 'settings', 'get', 'global', 'mobile_data').strip()
    try:
        ux.adb('shell', 'svc', 'wifi', 'disable')
        ux.adb('shell', 'svc', 'data', 'disable')
        yield
    finally:
        ux.adb('shell', 'svc', 'wifi', 'enable' if wifi in ('1', '2') else 'disable')
        ux.adb('shell', 'svc', 'data', 'disable' if data == '0' else 'enable')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--bridge', type=Path, required=True)
    parser.add_argument('--output', type=Path, default=ROOT / 'validation/results/package-migration')
    parser.add_argument('--direct-open', action='store_true',
                        help='Launch the embedded APK directly instead of continuing from the installer')
    targets = parser.add_mutually_exclusive_group()
    targets.add_argument('--manual-target', type=Path, help='Install the public release before opening the bridge')
    targets.add_argument('--upgrade-target', type=Path, help='Upgrade the migrated receiver to the public release')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a disposable QA emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux._onboarding_checked = True
    args.output.mkdir(parents=True, exist_ok=True)
    checks = []

    def record(message):
        checks.append(message)
        print('PASS:', message, flush=True)

    def tap_exact(label):
        root, _ = ux.nodes()
        ux.tap_node(next(n for n in root.iter("node") if n.get("text") == label and ux.visible(n)))

    def capture(name):
        (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))

    def launcher(package):
        intent = ['-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER']
        component = ux.adb('shell', 'cmd', 'package', 'resolve-activity', '--brief', *intent, '-p', package).splitlines()[-1]
        return [*intent, '-n', component]

    def check_browser_launch(name):
        package = 'com.purebrowser'
        entry = launcher(package)
        assert entry[-1] == package + '/.MainActivity', entry
        ux.adb('shell', 'am', 'force-stop', package)
        since = ux.adb('shell', 'date', '+%s.%3N').strip()
        result = ux.adb('shell', 'am', 'start', '-W', *entry)
        assert 'Activity: com.purebrowser/.MainActivity' in result, result
        ux.nodes()
        events = ux.adb('logcat', '-b', 'events', '-d', '-T', since)
        assert 'com.purebrowser/.MainActivity' in events and 'PackageMigrationActivity' not in events, events[-1000:]
        capture(name)
        record(name + ': the launcher opens MainActivity directly')

    # A fresh install must work with the published old app still present.
    assert 'package:com.purebrowser' not in ux.adb('shell', 'pm', 'list', 'packages', 'com.purebrowser').splitlines()
    import tempfile
    with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(args.bridge) as archive:
        apk = archive.extract('assets/new-browser.apk', temp)
        ux.adb('install', apk)
        check_browser_launch('fresh-launch')
        ux.adb('uninstall', 'com.purebrowser')

    source_version = re.search(r'versionName=(\S+)', ux.adb('shell', 'dumpsys', 'package', 'com.mybrowser'))[1]
    ux.adb('shell', 'am', 'force-stop', 'com.mybrowser')
    before_tabs = preferences('com.mybrowser', 'normal_tabs')
    before_preferences = preferences('com.mybrowser', 'browser_preferences')
    ux.adb('pull', '/data/data/com.mybrowser/databases/browser.db', str(args.output / 'before.db'))
    for suffix in ('-wal', '-shm'):
        subprocess.run(ux.ADB + ['pull', '/data/data/com.mybrowser/databases/browser.db' + suffix,
            str(args.output / ('before.db' + suffix))], capture_output=True)
    def check_restored_data(active_tab_open=False, visit_started_at=None):
        check_migrated_preferences(before_preferences)
        after_tabs = preferences('com.purebrowser', 'normal_tabs')
        expected_tabs = json.loads(before_tabs['tabs'])
        active = int(before_tabs['current'])
        active_url = None
        if active_tab_open and expected_tabs:
            if active >= 0:
                active_url = expected_tabs[active]['url']
        if active_tab_open and preferences('com.purebrowser', 'browser_settings').get('restore_last_session') != 'true':
            # The restored window owns these tabs. Session persistence is disabled.
            assert 'tabs' not in after_tabs
            label = ux._translations[0]['tabs_count'].replace('%1$d', str(max(1, len(expected_tabs))))
            for _ in range(3):
                if ux.match(ux.nodes()[0], label) is not None:
                    break
                ux.adb('shell', 'input', 'keyevent', '4')
                time.sleep(.5)
            ux.expect(label)
            if active_url:
                ux.tap(ux._translations[0]['ui_edit_address'])
                ux.expect(active_url)
            capture('manual-live-tabs')
        else:
            restored_tabs = json.loads(after_tabs['tabs'])
            if active_url:
                # The live WebView can replace the title as the restored URL loads.
                expected_tabs[active].pop('title', None)
                restored_tabs[active].pop('title', None)
            assert restored_tabs == expected_tabs
            assert after_tabs['current'] == before_tabs['current']
        ux.adb('pull', '/data/data/com.purebrowser/databases/browser.db', str(args.output / 'after.db'))
        # Pull WAL too when SQLite has not checkpointed yet.
        for suffix in ('-wal', '-shm'):
            subprocess.run(ux.ADB + ['pull', '/data/data/com.purebrowser/databases/browser.db' + suffix,
                str(args.output / ('after.db' + suffix))], capture_output=True)
        with sqlite3.connect(args.output / 'before.db') as before, sqlite3.connect(args.output / 'after.db') as after:
            for table, columns in [('bookmarks', 'title,url,folder_id,position'),
                                   ('bookmark_folders', 'id,parent_id,title,position'),
                                   ('history', 'id,title,url,visit_time,visit_count')]:
                query = f'SELECT {columns} FROM {table} ORDER BY id'
                old_rows, new_rows = before.execute(query).fetchall(), after.execute(query).fetchall()
                if active_tab_open and table == 'history':
                    # Revisiting an existing URL updates its row instead of appending a tuple.
                    check_history_rows(old_rows, new_rows, active_url,
                        (visit_started_at, int(ux.adb('shell', 'date', '+%s%3N'))))
                else:
                    assert old_rows == new_rows, table
        record('Bookmarks, folders, history, tabs and saved browser preferences match the old app')

    def check_public_release():
        version = re.search(r'versionName=(\S+)', ux.adb('shell', 'dumpsys', 'package', 'com.purebrowser'))[1]
        assert tuple(map(int, version.split('.'))) >= (1, 0, 0)
        component = 'com.purebrowser/.migration.PackageMigrationActivity'
        assert 'No activity found' in ux.adb('shell', 'cmd', 'package', 'resolve-activity', '--brief', '-n', component)
        return version

    if args.manual_target:
        ux.adb('install', str(args.manual_target.resolve()))
        version = check_public_release()
        ux.adb('install', '-r', str(args.bridge.resolve()))
        ux.adb('shell', 'am', 'start', '-W', *launcher('com.mybrowser'))
        ux.expect(ux._translations[0]['package_migration_save'])
        ux.tap(ux._translations[0]['package_migration_save'])
        ux.expect(ux._translations[0]['backup_select_title'], timeout=15)
        ux.tap(ux._translations[0]['backup_select_next'])
        ux.expect('Save')
        ux.open_downloads_directory()
        name = 'pure-bridge-manual-' + str(time.time_ns()) + '.json'
        device_path = '/sdcard/Download/' + name

        def set_field(index, value):
            root, _ = ux.nodes()
            fields = [n for n in root.iter('node') if n.get('class') == 'android.widget.EditText' and ux.visible(n)]
            ux.tap_node(fields[index])
            ux.set_text(value)

        def password(confirm):
            for index in range(2 if confirm else 1):
                set_field(index, 'qa-manual-restore')
            # SecretDialog keeps its actions above the keyboard. Dismissing the IME
            # just before the tap moves OK while the probe is resolving its bounds.
            ux.tap(ux._translations[0]['ui_ok'])

        try:
            set_field(0, name)
            ux.tap('Save')
            ux.expect(ux._translations[0]['password_backup_create'])
            password(True)
            # The bridge's manual save uses the ordinary export result; its own report only
            # appears once that dialog is dismissed.
            ux.expect(ux._translations[0]['settings_exported'], timeout=25)
            ux.expect(ux._translations[0]['backup_view_file'])
            ux.expect(ux._translations[0]['backup_show_details'])
            ux.expect(ux._translations[0]['backup_done'])
            ux.tap(ux._translations[0]['backup_done'], wait_for=ux._translations[0]['settings_exported'],
                   present=False, timeout=15)
            ux.expect(ux._translations[0]['package_migration_saved'].replace('%1$s', name), timeout=25)
            capture('manual-exported')
            export = json.loads(ux.adb('shell', 'cat', device_path))
            assert export['format'] == 'pure-browser-encrypted-backup' and 'migration' not in export
            spec = importlib.util.spec_from_file_location('backup_crypto', ROOT / 'validation/tools/backup-crypto.py')
            crypto = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(crypto)
            crypto.PASSWORD = 'qa-manual-restore'
            snapshot = crypto.decode(export)['migration']['tabs']
            assert snapshot['tabs'] == json.loads(before_tabs['tabs'])
            assert snapshot['current'] == int(before_tabs['current'])
            assert 'Uninstall' not in ux.nodes()[1]
            record('Higher installed version offers a user-selected encrypted file and reports its name')
            # The public target was freshly installed above. Wait for its first composition
            # instead of relying on the launch helper's single optional onboarding check.
            ux.launch()
            skip = ux._translations[0]['onboarding_skip_all']
            ux.tap(skip, timeout=15, wait_for=skip, present=False)
            ux.expect(skip, present=False, timeout=15)
            # A fresh install opens the quick-links home, which has no address bar to edit:
            # ui_edit_address only exists once a page owns the toolbar. The home heading is
            # what proves the browser itself is on screen before Settings is opened.
            ux.expect(ux._translations[0]['home_quick_links'], timeout=15)
            ux.open_settings('备份与恢复')
            ux.tap(ux._translations[0]['settings_import'])
            ux.choose_download_document(name)
            ux.expect(ux._translations[0]['password_backup_open'])
            password(False)
            ux.expect(ux._translations[0]['migration_replace_action'], timeout=60)
            capture('manual-preview')
            visit_started_at = int(ux.adb('shell', 'date', '+%s%3N'))
            ux.tap(ux._translations[0]['migration_replace_action'])
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                try:
                    tabs = preferences('com.purebrowser', 'normal_tabs')
                    if 'generation' in tabs and 'tabs' not in tabs:
                        break
                    restored = json.loads(tabs.get('tabs', '[]'))
                    if [t['id'] for t in restored] == [t['id'] for t in snapshot['tabs']]:
                        break
                except (subprocess.CalledProcessError, ET.ParseError):
                    pass
                time.sleep(.25)
            check_restored_data(active_tab_open=True, visit_started_at=visit_started_at)
            assert 'package:com.mybrowser' in ux.adb('shell', 'pm', 'list', 'packages', 'com.mybrowser')
            record('Later ordinary browser restores through Settings and keeps the old browser installed')
            (args.output / 'result.json').write_text(json.dumps(dict(sourceVersion=source_version,
                targetVersion=version, targetSha256=hashlib.sha256(args.manual_target.read_bytes()).hexdigest(),
                bridgeSha256=hashlib.sha256(args.bridge.read_bytes()).hexdigest(), checks=checks), indent=2) + '\n', encoding='utf-8')
        finally:
            ux.adb('shell', 'rm', '-f', device_path)
        return

    ux.adb('install', '-r', str(args.bridge.resolve()))
    ux.adb('shell', 'appops', 'set', 'com.mybrowser', 'REQUEST_INSTALL_PACKAGES', 'allow')
    ux.adb('shell', 'am', 'start', '-W', *launcher('com.mybrowser'))
    ux.expect('Install new app', timeout=60)
    capture('bridge-ready')
    record('Published old app upgraded in place and prepared encrypted migration data')

    denied = subprocess.run(ux.ADB + ['shell', 'su', '2000', 'content', 'call', '--uri', 'content://com.mybrowser.migration/backup',
        '--method', 'pending'], text=True, encoding="utf-8", capture_output=True)
    assert 'Permission Denial' in denied.stdout + denied.stderr or 'SecurityException' in denied.stdout + denied.stderr or 'Untrusted migration caller' in denied.stdout + denied.stderr
    record('Unsigned shell caller cannot access the migration provider')

    ux.tap('Install new app')
    ux.expect('Cancel', timeout=20)
    ux.tap('Cancel')
    ux.expect('Install new app', timeout=20)
    assert preferences('com.mybrowser', 'package_migration').get('secret')
    record('Cancelling the system install keeps the prepared data and a working continue action')

    def install_directly():
        # Keep the prepared backup, without an installer callback to open the receiver.
        ux.adb('shell', 'am', 'force-stop', 'com.mybrowser')
        with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(args.bridge) as archive:
            ux.adb('install', archive.extract('assets/new-browser.apk', temp))
        ux.adb('shell', 'am', 'start', '-W', *launcher('com.purebrowser'))

    def retry_damaged_transfer():
        backup_path = '/data/data/com.mybrowser/no_backup/package-migration.json'
        backup_uid = ux.adb('shell', 'stat', '-c', '%u', '/data/user/0/com.mybrowser')
        backup_context = ux.adb('shell', 'ls', '-dZ', '/data/user/0/com.mybrowser').split()[0]
        def push_backup(file):
            ux.adb('push', str(file), backup_path)
            ux.adb('shell', 'chown', backup_uid + ':' + backup_uid, backup_path)
            ux.adb('shell', 'chcon', backup_context, backup_path)
        saved_backup = args.output / 'prepared-backup.json'
        ux.adb('pull', backup_path, str(saved_backup))
        corrupt = args.output / 'corrupt-backup.json'
        corrupt.write_text('{}', encoding='utf-8')
        push_backup(corrupt)
        ux.tap('Install new app')
        ux.expect('Install', timeout=20)
        capture('second-install')
        tap_exact('Install')
        ux.expect('Try again', timeout=60)
        text = ux.nodes()[1]
        assert 'Keep the old app' in text and 'Remove old app' in text
        assert 'No data was imported.' in text and 'Without another backup' in text and 'Uninstall' not in text
        assert preferences('com.mybrowser', 'package_migration').get('secret')
        capture('migration-failed-safely')
        record('Damaged transfer data fails before import and does not request old-app removal')
        push_backup(saved_backup)
        ux.tap('Try again')
    def wait_for_uninstall():
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            root, text = ux.nodes()
            if 'Uninstall' in text:
                return
            if any(n.get('text') == 'Open' for n in root.iter('node')):
                tap_exact('Open')
            time.sleep(.25)
        raise AssertionError('Migration did not request uninstall')

    with offline():
        if args.direct_open:
            install_directly()
        else:
            retry_damaged_transfer()
        wait_for_uninstall()
    capture('migration-complete')
    root, text = ux.nodes()
    if 'Uninstall' in text:
        ux.tap('Cancel')
    ux.expect('Open browser', timeout=15)
    assert preferences('com.mybrowser', 'package_migration').get('delivered') == 'true'
    assert 'secret' not in preferences('com.mybrowser', 'package_migration')
    assert 'imported' in preferences('com.purebrowser', 'package_migration')
    if args.direct_open:
        record('Opening the new app directly discovers the prepared backup and completes migration offline')
    else:
        record('Offline embedded installation and automatic restore request removal only after success')

    check_restored_data()
    # Relaunch the bridge after a successful handoff, when the target is already installed.
    cached_apk = '/data/data/com.mybrowser/cache/updates/migration-new.apk'
    ux.adb('shell', 'rm', '-f', cached_apk)
    ux.adb('shell', 'am', 'force-stop', 'com.mybrowser')
    ux.adb('shell', 'am', 'start', '-W', *launcher('com.mybrowser'))
    ux.expect('Open browser', timeout=20)
    assert subprocess.run(ux.ADB + ['shell', 'test', '-e', cached_apk]).returncode == 1
    record('Reopening the bridge resumes the completed handoff without extracting another APK')
    ux.tap('Remove old app')
    ux.expect('Uninstall', timeout=15)
    tap_exact('Uninstall')
    deadline = time.monotonic() + 15
    while 'package:com.mybrowser' in ux.adb('shell', 'pm', 'list', 'packages', 'com.mybrowser'):
        assert time.monotonic() < deadline, 'Old package was not removed'
        time.sleep(.2)
    deadline = time.monotonic() + 15
    while True:
        activities = ux.adb('shell', 'dumpsys', 'activity', 'activities')
        if any('com.purebrowser/.MainActivity' in line and ('topResumedActivity' in line or 'mResumedActivity' in line)
               for line in activities.splitlines()):
            break
        assert time.monotonic() < deadline, 'Successful uninstall did not return to the new browser'
        time.sleep(.2)
    record('Confirmed removal of the old package automatically enters the new browser in its own task')
    time.sleep(.5)
    capture('new-browser')
    check_browser_launch('migrated-launch')
    if args.upgrade_target:
        assert 'versionName=0.99.0' in ux.adb('shell', 'dumpsys', 'package', 'com.purebrowser')
        ux.adb('install', '-r', str(args.upgrade_target.resolve()))
        version = check_public_release()
        check_browser_launch('public-launch')
        check_migrated_preferences(before_preferences)
        record('Upgraded 0.99.0 to ' + version + ' with preferences intact and no receiver')
    with zipfile.ZipFile(args.bridge) as archive:
        embedded_hash = hashlib.sha256(archive.read('assets/new-browser.apk')).hexdigest()
    (args.output / 'result.json').write_text(json.dumps(dict(
        sourceVersion=source_version, embeddedApkSha256=embedded_hash,
        bridgeSha256=hashlib.sha256(args.bridge.read_bytes()).hexdigest(), checks=checks), indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
