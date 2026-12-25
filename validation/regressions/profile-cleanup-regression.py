#!/usr/bin/env python3
"""Real UI Profile cleanup checks; works with a signed release, without CDP or a native test bridge."""
import argparse
import html
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def exit_cleanup_xml(scope=None, requested_at=None, pending=True):
    """Build SharedPreferences XML for exit_cleanup; scope None exercises the legacy marker."""
    rows = [f'    <boolean name="pending" value="{str(pending).lower()}" />']
    if scope is not None:
        encoded = html.escape(json.dumps(scope, separators=(',', ':')), quote=True)
        rows.append(f'    <string name="scope">{encoded}</string>')
    if requested_at is not None:
        rows.append(f'    <long name="requested_at" value="{int(requested_at)}" />')
    return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n" + "\n".join(rows) + "\n</map>\n"


def parse_exit_cleanup(xml_text):
    root = ET.fromstring(xml_text)
    boolean = root.find("boolean[@name='pending']")
    scope_node = root.find("string[@name='scope']")
    requested_node = root.find("long[@name='requested_at']")
    scope = json.loads(scope_node.text) if scope_node is not None and scope_node.text else None
    return {
        'pending': boolean is not None and boolean.get('value') == 'true',
        'scope': scope,
        'requested_at': int(requested_node.get('value')) if requested_node is not None else None,
    }


def published_sequence(root):
    for node in root.iter('node'):
        found = re.fullmatch(r'read-seq: (\d+)', (node.get('text') or '').strip())
        if found:
            return int(found.group(1))
    return 0


def storage_read_matches(root, before, expected):
    """Return (sequence, actual_fields) only for a post-click completed read matching expected."""
    texts = [n.get('text', '') for n in root.iter('node') if n.get('text')]
    seq = published_sequence(root)
    if seq <= before or 'Storage read complete' not in texts:
        return None
    actual = {key: next((t.split(': ', 1)[1] for t in texts if t.startswith(key + ': ')), None)
              for key in ('cookie', 'local', 'indexed', 'cache')}
    values = expected if isinstance(expected, dict) else dict.fromkeys(('cookie', 'local', 'indexed', 'cache'), expected)
    if actual != values:
        return None
    return seq, actual


def wait_for_fixture_cookie(package):
    # A JS read sees an in-memory cookie before WebView commits it. Killing the app
    # then would both fake cookie deletion and break the HISTORY-only control.
    path = f'/data/user/0/{package}/app_webview/Default/Cookies'
    query = ("SELECT EXISTS(SELECT 1 FROM cookies WHERE host_key='127.0.0.1' "
             "AND path='/' AND name='pure_profile_test' AND is_persistent=1);")
    deadline = time.monotonic() + 45
    while ux.adb('shell', 'sqlite3', '-readonly', path, query) != '1':
        assert time.monotonic() < deadline, 'Fixture cookie was not persisted before simulated interruption'
        time.sleep(.5)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument('--exit-only', action='store_true', help='Run only explicit-exit cleanup checks')
    selection.add_argument('--global-only', action='store_true', help='Run only normal/private isolation and manual global cleanup checks')
    args = parser.parse_args(argv)
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    url = 'http://127.0.0.1:8875/profile-fixture.html'
    reverse_created = False
    original_prefs = {}
    prefs_dir = '/data/user/0/' + args.package + '/shared_prefs/'
    results = []

    def read_storage(expected, label):
        ux.expect('Storage read complete', timeout=15)
        before = published_sequence(ux.nodes()[0])
        assert before > 0, 'Storage fixture did not publish its initial read sequence'
        ux.tap('Read storage', timeout=15)
        deadline = time.monotonic() + 15
        next_tap = time.monotonic() + 1.5
        last_text = ''
        while True:
            root, raw = ux.nodes()
            texts = [n.get('text', '') for n in root.iter('node') if n.get('text')]
            last_text = ' '.join(texts)
            matched = storage_read_matches(root, before, expected)
            if matched is not None:
                seq, actual = matched
                results.append({'check': label, 'expected': expected, 'actual': actual,
                                'sequence': seq, 'passed': True})
                (args.output / f'{len(results):02d}-storage.xml').write_text(raw, encoding="utf-8")
                (args.output / 'result.json').write_text(json.dumps(results, indent=2), encoding="utf-8")
                print('PASS', label, flush=True)
                return
            if time.monotonic() >= deadline:
                raise AssertionError(f'{label}: before sequence {before}: {last_text[-3000:]}')
            # A completed read can precede async site-data deletion; sample a fresh sequence.
            if time.monotonic() >= next_tap:
                ux.tap('Read storage', timeout=5)
                next_tap = time.monotonic() + 1.5
            time.sleep(.3)

    def in_private(root):
        badges = ux.resource_labels('incognito_badge')
        return any(n.get('text') in badges or n.get('content-desc') in badges or
                   any(n.get('content-desc', '').endswith(' · ' + badge) for badge in badges)
                   for n in root.iter('node'))

    def enter_private():
        ux.menu_item(ux._translations[0]["menu_incognito_short"])
        time.sleep(1)
        root, raw = ux.nodes()
        # The badge identifies the mode; the storage assertions below verify isolation.
        assert in_private(root), 'Private mode was not entered'
        ux.launch(url)

    def label(key):
        return ux._translations[0][key]

    def screenshot(name):
        ux.snapshot(args.output / name)

    def selected(key, expected):
        root, raw = ux.nodes()
        choices = [n for n in root.iter('node') if n.get('checkable') == 'true' and ux.match(n, label(key)) is not None]
        assert choices, raw
        row = min(choices, key=lambda n: len(list(n.iter('node'))))
        actual = row.get('checked') == 'true' or row.get('selected') == 'true'
        assert actual == expected, raw

    def open_clear():
        ux.menu_item('更多工具')
        ux.tap(label('menu_clear_data'))
        ux.expect(label('clear_data_title'))
        root, raw = ux.nodes()
        assert not any(n.get('text') in ('当前浏览模式', '两种浏览模式', 'Current browsing mode', 'Both browsing modes')
                       for n in root.iter('node')), raw

    def open_settings_clear():
        ux.open_settings(label('settings_privacy_data'))
        ux.expect(label('clear_on_exit'), present=False)
        ux.tap(label('menu_clear_data'), wait_for=label('clear_now'))

    def confirm_clear():
        ux.tap(label('clear_now'))
        ux.expect(label('clear_data_title'), present=False, timeout=20)

    def exit_private():
        ux.menu_item(ux._translations[0]["menu_incognito_exit_short"])
        ux.launch(url)

    def finish():
        crash = ux.adb('shell', 'logcat', '-b', 'crash', '-d')
        (args.output / 'crash.log').write_text(crash, encoding="utf-8")
        assert 'com.purebrowser' not in crash, crash
        (args.output / 'result.json').write_text(json.dumps(results, indent=2), encoding='utf-8')

    def run_checks():
        ux.launch(url)
        initial, _ = ux.nodes()
        if in_private(initial):
            exit_private()
        if not args.exit_only:
            ux.tap('Write normal storage', timeout=15)
            read_storage('normal', 'normal profile contains synthetic website data')
            enter_private()
            read_storage('empty', 'private profile cannot see normal data')
            ux.tap('Write private storage')
            read_storage('private', 'private profile contains its own data')
            exit_private()
            read_storage('normal', 'normal data survives automatic private cleanup on exit')
            enter_private()
            read_storage('empty', 'new private session has no old cookie localStorage IndexedDB or CacheStorage')
            ux.tap('Write private storage')
            read_storage('private', 'new private data exists')
            open_clear()
            screenshot('clear-from-private')
            root, _ = ux.nodes()
            website, cookie, history, period, permissions = [
                ux.bounds(ux.match(root, label(key))) for key in
                ('clear_website_data', 'clear_cookies_only', 'clear_normal_history', 'clear_last_hour', 'clear_site_permissions')
            ]
            assert website[1] < cookie[1] < history[1] < period[1] < permissions[1], 'Scope options must follow their parent'
            assert website[0] == history[0] == permissions[0] < cookie[0] == period[0], 'Child scopes must share a second indent'
            confirm_clear()
            read_storage('private', 'global cleanup preserves the current private page and all its website data')
            exit_private()
            read_storage('empty', 'global cleanup from private mode erased normal website data')
            ux.tap('Write normal storage')
            read_storage('normal', 'normal website data is recreated for cookie-only cleanup')
            open_clear()
            ux.tap(label('clear_cookies_only'))
            selected('clear_cookies_only', True)
            selected('clear_all_website_data', False)
            ux.tap(label('clear_normal_history'))
            ux.expect(label('clear_history_period'), present=False)
            screenshot('cookies-only')
            confirm_clear()
            ux.launch(url)
            read_storage({'cookie': 'empty', 'local': 'normal', 'indexed': 'normal', 'cache': 'normal'},
                         'cookie-only cleanup preserves localStorage IndexedDB and CacheStorage')
            ux.tap('Write normal storage')
            open_clear()
            selected('clear_cookies_only', True)
            selected('clear_normal_history', False)
            ux.tap(label('clear_website_data'))
            ux.expect(label('clear_cookies_only'), present=False)
            root, raw = ux.nodes()
            assert any(n.get('enabled') == 'false' and ux.match(n, label('clear_now')) is not None
                       for n in root.iter('node')), raw
            ux.tap(label('clear_website_data'))
            selected('clear_all_website_data', True)
            selected('clear_cookies_only', False)
            confirm_clear()
            ux.launch(url)
            read_storage('empty', 'all-website cleanup erases cookie localStorage IndexedDB and CacheStorage')
        if args.global_only:
            finish()
            return
        # The exit-only checks below already require direct access to the app data.
        for name in ('browser_preferences.xml', 'exit_cleanup.xml'):
            path = prefs_dir + name
            original_prefs[path] = ux.snapshot_device_file(path, accessible_root='/data/user/0/' + args.package)
        open_settings_clear()
        selected('clear_on_exit', False)
        ux.tap(label('ui_close'))
        ux.launch(url)
        ux.tap('Write normal storage')
        ux.menu_item(label('ui_exit_browser'))
        ux.launch(url)
        read_storage('normal', 'explicit exit preserves normal data when clear-on-exit is off')
        open_settings_clear()
        ux.tap(label('clear_cookies_only'))
        root, _ = ux.nodes()
        if ux.match(root, label('clear_history_period')) is None:
            ux.tap(label('clear_normal_history'))
        ux.tap(label('clear_last_hour'))
        ux.tap(label('clear_on_exit'))
        selected('clear_on_exit', True)
        ux.tap(label('ui_close'))
        ux.launch(url)
        ux.adb('shell', 'input', 'keyevent', '3')
        ux.launch(url)
        read_storage('normal', 'backgrounding does not trigger exit cleanup')
        ux.adb('shell', 'input', 'keyevent', '223')
        ux.adb('shell', 'input', 'keyevent', '224')
        ux.adb('shell', 'wm', 'dismiss-keyguard')
        ux.launch(url)
        read_storage('normal', 'locking does not trigger exit cleanup')
        database = '/data/user/0/' + ux.PACKAGE + '/databases/browser.db'
        def history_count():
            return int(ux.adb('shell', 'sqlite3', database, 'SELECT COUNT(*) FROM history;'))
        assert history_count() > 0, 'Fixture did not create normal history'
        # Preserve one older visit while the selected one-hour window removes newer visits.
        ux.adb('shell', 'sqlite3', database, "UPDATE history SET visit_time=1 WHERE id=(SELECT MIN(id) FROM history);")
        ux.launch(url + '?recent=1')
        deadline = time.monotonic() + 15
        while history_count() < 2:
            assert time.monotonic() < deadline, 'Recent visit was not committed'
            time.sleep(.2)
        ux.menu_item(label('ui_exit_browser'))
        deadline = time.monotonic() + 20
        while history_count() != 1:
            assert time.monotonic() < deadline, 'Exit did not clear normal history'
            time.sleep(.2)
        assert ux.adb('shell', 'sqlite3', database, 'SELECT visit_time FROM history;').strip() == '1'
        results.append({'check': 'explicit exit clears only recent history', 'passed': True})
        ux.launch(url)
        read_storage({'cookie': 'empty', 'local': 'normal', 'indexed': 'normal', 'cache': 'normal'},
                     'explicit exit uses the saved cookies-only scope')
        state_file = '/data/user/0/' + args.package + '/shared_prefs/exit_cleanup.xml'

        def write_exit_state(scope=None, requested_at=None, pending=True):
            wait_for_fixture_cookie(args.package)
            ux.adb('shell', 'am', 'force-stop', args.package)
            payload = exit_cleanup_xml(scope, requested_at, pending)
            subprocess.run(ux.ADB + ['shell', 'cat > ' + state_file], input=payload,
                           text=True, encoding='utf-8', check=True)
            saved = parse_exit_cleanup(ux.adb('shell', 'cat', state_file))
            assert saved == {'pending': pending, 'scope': scope,
                             'requested_at': int(requested_at) if requested_at is not None else None}, saved

        def assert_pending_cleared():
            raw = ''
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                raw = ux.adb('shell', 'cat', state_file)
                if not parse_exit_cleanup(raw)['pending']:
                    return
                time.sleep(.3)
            raise AssertionError('exit cleanup marker stayed pending: ' + raw)

        marker_prefix = f'https://cleanup-boundary.invalid/{time.time_ns()}/'

        def set_marker_history(tag_to_time):
            ux.adb('shell', 'sqlite3', database, "DELETE FROM history WHERE url LIKE '" + marker_prefix + "%';")
            for tag, stamp in tag_to_time.items():
                sql = ("INSERT INTO history (title, url, host, visit_time, visit_count) "
                       "VALUES ('boundary', '%s%s', 'cleanup-boundary.invalid', %d, 1);" % (marker_prefix, tag, stamp))
                ux.adb('shell', 'sqlite3', database, sql)

        def remaining_marker_times():
            rows = ux.adb('shell', 'sqlite3', database,
                          "SELECT visit_time FROM history WHERE url LIKE '" + marker_prefix + "%' ORDER BY visit_time;")
            return sorted(int(line) for line in rows.splitlines() if line.strip())

        # 1) Legacy pending-only marker (no scope): ClearDataRequest.stored(null) uses default full cleanup.
        ux.tap('Write normal storage')
        read_storage('normal', 'interrupted exit fixture contains website data')
        history_ids = set(ux.adb('shell', 'sqlite3', database, 'SELECT id FROM history;').splitlines())
        write_exit_state()
        ux.launch(url)
        read_storage('empty', 'cold start resumes an interrupted legacy pending cleanup before loading pages')
        assert not history_ids.intersection(ux.adb('shell', 'sqlite3', database, 'SELECT id FROM history;').splitlines())
        assert_pending_cleared()

        # 2-4) Real scope and requested_at markers, checked against the recorded exit timestamp.
        now_ms = int(time.time() * 1000)
        try:
            ux.tap('Write normal storage')
            read_storage('normal', 'cookie-only scope interrupted fixture contains website data')
            cookie_requested = now_ms
            cookie_times = {'recent': cookie_requested - 1000, 'old': cookie_requested - 7200000}
            set_marker_history(cookie_times)
            write_exit_state({'types': ['COOKIES'], 'historyPeriod': 'ALL'}, cookie_requested)
            ux.launch(url)
            read_storage({'cookie': 'empty', 'local': 'normal', 'indexed': 'normal', 'cache': 'normal'},
                         'interrupted COOKIES scope clears only cookies and keeps history and website storage')
            assert_pending_cleared()
            assert remaining_marker_times() == sorted(cookie_times.values()), remaining_marker_times()
            results.append({'check': 'interrupted COOKIES scope preserves all history', 'passed': True})

            ux.tap('Write normal storage')
            read_storage('normal', 'one-hour scope interrupted fixture contains website data')
            # Two hours in the past so using wall-clock now instead of requested_at fails the check.
            hour_requested = now_ms - 2 * 3600000
            old_outside = hour_requested - 3600000 - 60000
            recent_inside = hour_requested - 600000
            after_exit = hour_requested + 5000
            set_marker_history({'old': old_outside, 'inside': recent_inside, 'after': after_exit})
            write_exit_state({'types': ['COOKIES', 'HISTORY'], 'historyPeriod': 'HOUR'}, hour_requested)
            ux.launch(url)
            read_storage({'cookie': 'empty', 'local': 'normal', 'indexed': 'normal', 'cache': 'normal'},
                         'interrupted one-hour exit scope uses recorded requested_at for cookies and history')
            assert_pending_cleared()
            assert remaining_marker_times() == sorted([old_outside, after_exit]), (
                remaining_marker_times(), sorted([old_outside, after_exit]))
            results.append({'check': 'interrupted one-hour exit scope retains only outside/after-requested_at rows', 'passed': True})

            ux.tap('Write normal storage')
            read_storage('normal', 'history-boundary interrupted fixture contains full website data')
            boundary_requested = now_ms - 3 * 3600000
            window = 3600000
            keep_far = boundary_requested - window - 60000
            keep_before_lower = boundary_requested - window - 1
            del_lower = boundary_requested - window
            del_inside = boundary_requested - 1
            del_at = boundary_requested
            keep_after = boundary_requested + 1
            set_marker_history({'keep-far': keep_far, 'keep-before-lower': keep_before_lower, 'del-lower': del_lower,
                                'del-inside': del_inside, 'del-at': del_at, 'keep-after': keep_after})
            write_exit_state({'types': ['HISTORY'], 'historyPeriod': 'HOUR'}, boundary_requested)
            ux.launch(url)
            read_storage('normal', 'HISTORY-only boundary scope leaves cookies and website storage untouched')
            assert_pending_cleared()
            expected_kept = sorted([keep_far, keep_before_lower, keep_after])
            assert remaining_marker_times() == expected_kept, (remaining_marker_times(), expected_kept, boundary_requested)
            results.append({'check': 'interrupted HISTORY scope applies exact [requested_at-1h, requested_at] bounds', 'passed': True})
        finally:
            ux.adb('shell', 'sqlite3', database, "DELETE FROM history WHERE url LIKE '" + marker_prefix + "%';")

        open_settings_clear()
        selected('clear_cookies_only', True)
        selected('clear_last_hour', True)
        selected('clear_on_exit', True)
        ux.tap(label('clear_on_exit'))
        ux.tap(label('ui_close'))
        finish()


    primary = False
    try:
        if not ux.reverse_mapped(8875):
            ux.adb('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875')
            reverse_created = True
        ux.adb('shell', 'logcat', '-b', 'crash', '-c')
        run_checks()
    except BaseException as error:
        if isinstance(error, SystemExit) and error.code in (0, None):
            raise
        primary = True
        raise
    finally:
        def cleanup_reverse():
            if reverse_created:
                ux.adb('reverse', '--remove', 'tcp:8875')

        steps = [
            ('reverse', cleanup_reverse),
            ('force-stop-package', lambda: ux.adb('shell', 'am', 'force-stop', args.package)),
        ]
        for path, original in original_prefs.items():
            steps.append(('restore:' + path, lambda p=path, s=original: ux.restore_device_snapshot(p, s)))
        errors = ux.run_cleanup(steps)
        if errors:
            print('CLEANUP FAILED:', json.dumps(errors, ensure_ascii=False), flush=True)
            (args.output / 'cleanup-errors.json').write_text(json.dumps(errors, ensure_ascii=False, indent=2), encoding='utf-8')
        if errors and not primary:
            raise AssertionError('Cleanup failed: ' + json.dumps(errors, ensure_ascii=False))
    print(json.dumps({'checks': len(results), 'passed': True}), flush=True)

if __name__ == '__main__':
    main()
