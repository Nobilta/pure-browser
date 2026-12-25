#!/usr/bin/env python3
"""Exercise download confirmation, filtering, bulk actions, details and deletion on an emulator."""
import argparse
import base64
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import time
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def requests_for_case(events, source_case):
    """Select only transfers started by this run's uniquely named slow-file URL."""
    return [row for row in events
            if urllib.parse.parse_qs(row.get('query', '')).get('case') == [source_case]]


def published_download_names(adb):
    return set(adb('shell', 'ls', '-1', '/sdcard/Download/').splitlines())


def check_cancelled_requests(at_cancel, after_quiet_period, name):
    assert at_cancel, 'No transfer requests observed for cancelled task: ' + name
    assert after_quiet_period == at_cancel, 'Cancelled task made another request: ' + name


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    args.output.mkdir(parents=True, exist_ok=True)
    key = 'manage-' + str(time.time_ns())[-10:]
    apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0], 'checks': []}

    def record(name):
        result['checks'].append(name)
        print('PASS:', name, flush=True)
        (args.output / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')

    def save(name):
        (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))

    def back():
        ux.adb('shell', 'input', 'keyevent', '4')
        time.sleep(.5)

    def tap_label(resource):
        ux.tap(next(iter(ux.resource_labels(resource))))

    def set_text(value):
        ux.set_text(value)

    def more(name):
        ux.tap(ux.download_row_action('more', name))

    def select(name):
        node = ux.match(ux.nodes()[0], name)
        x1, y1, x2, y2 = ux.bounds(node)
        ux.adb('shell', 'input', 'swipe', str((x1+x2)//2), str((y1+y2)//2), str((x1+x2)//2), str((y1+y2)//2), '1200')

    def choose_test_directory():
        deadline = time.monotonic() + 10
        while 'documentsui' not in ux.nodes()[1]:
            assert time.monotonic() < deadline, 'System folder chooser did not open'
            time.sleep(.2)
        root, raw = ux.nodes()
        use_folder = ux.match(root, 'Use this folder')
        if use_folder is None or use_folder.get('enabled') != 'true' or 'PureDownloadQA' not in raw:
            if ux.match(root, 'PureDownloadQA') is None:
                ux.tap_node(ux.match(root, 'Download'))
                ux.expect('PureDownloadQA', timeout=10)
            ux.tap_node(ux.match(ux.nodes()[0], 'PureDownloadQA'))
            time.sleep(.5)
        ux.tap_node(ux.match(ux.nodes()[0], 'Use this folder'))
        ux.expect('Allow')

    def leave_folder_picker():
        # DocumentsUI can reopen in the last folder. Back traverses its parents first.
        ux.expect('Use this folder', timeout=10)
        deadline = time.monotonic() + 12
        while 'documentsui' in ux.nodes()[1]:
            assert time.monotonic() < deadline, 'Folder chooser did not return to the download dialog'
            back()
        ux.expect(next(iter(ux.resource_labels('ui_system_downloads_folder'))))

    def start(label, name, custom=False):
        ux.launch('http://127.0.0.1:8875/download-management-fixture.html?case=' + key + '-' + name)
        ux.tap(label)
        ux.expect(next(iter(ux.resource_labels('download_confirm_title'))), timeout=10)
        field = next(n for n in ux.nodes()[0].iter('node') if ux.visible(n) and n.get('class') == 'android.widget.EditText')
        ux.tap_node(field)
        set_text(name)
        back()  # IME
        if custom:
            tap_label('ui_system_downloads_folder')
            tap_label('download_choose_folder')
            leave_folder_picker()
            assert ux.match(ux.nodes()[0], next(iter(ux.resource_labels('download_choose_folder')))) is None
            tap_label('ui_system_downloads_folder')
            tap_label('download_choose_folder')
            choose_test_directory()
            ux.tap('Cancel')
            leave_folder_picker()
            tap_label('ui_system_downloads_folder')
            tap_label('download_choose_folder')
            choose_test_directory()
            ux.tap('Allow')
            ux.expect('Download', timeout=10)
            root, _ = ux.nodes()
            directory = next(n.get('text') for n in root.iter('node') if 'PureDownloadQA' in n.get('text', ''))
            try:
                ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '1')
                deadline = time.monotonic() + 12
                while True:
                    root, _ = ux.nodes()
                    left, top, right, bottom = ux.stable_display_bounds(root)
                    if right - left > bottom - top and ux.match(root, name) is not None:
                        break
                    assert time.monotonic() < deadline, 'Filename did not survive rotation'
            finally:
                ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
            ux.expect(directory)
            ux.tap(directory)
            tap_label('ui_system_downloads_folder')
            tap_label('ui_system_downloads_folder')
            ux.tap(directory)
            ux.expect(directory)
            record('Cancelling the picker, denying the folder grant, rotating, and switching folders preserve the expected destination')
        else:
            assert 'PureDownloadQA' not in ux.nodes()[1], 'A previous task changed the default directory'
        save('confirmation-' + ('custom' if custom else name))
        tap_label('download_confirm_action')

    def downloads():
        ux.menu_item('下载')
        ux.expect('下载管理')

    def filter_tasks(resource):
        label = next(iter(ux.resource_labels(resource)))
        if ux.match(ux.nodes()[0], label) is None:
            root = ux.nodes()[0]
            chips = ux.match(root, next(iter(ux.resource_labels('download_filter_all'))))
            _, y1, _, y2 = ux.bounds(chips)
            width = ux.stable_display_bounds(root)[2]
            ux.adb('shell', 'input', 'swipe', str(width - 60), str((y1+y2)//2), '50', str((y1+y2)//2), '300')
        tap_label(resource)
        root = ux.nodes()[0]
        radio = next((n for n in root.iter('node') if ux.match(n, label) is not None
                      and any(c.get('class') == 'android.widget.RadioButton' for c in n.iter('node'))
                      and n.get('checkable') == 'true'), None)
        assert radio is not None and radio.get('checked') == 'true', 'Filter must expose selected radio semantics'


    def wait_file(path):
        expected = hashlib.sha256(bytes(range(256)) * (6 * 1024 * 1024 // 256)).hexdigest()
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            value = subprocess.run(ux.ADB + ['shell', 'sha256sum', path], capture_output=True, text=True, encoding="utf-8")
            if value.returncode == 0 and value.stdout.split()[0] == expected:
                return
            time.sleep(.4)
        raise AssertionError('Downloaded file mismatch: ' + path)

    def request_snapshot(source_case):
        events = json.load(urllib.request.urlopen(
            'http://127.0.0.1:8875/__state?case=download-requests', timeout=5))
        return requests_for_case(events, source_case)

    try:
        ux.adb('reverse', 'tcp:8875', 'tcp:8875')
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.adb('shell', 'mkdir', '-p', '/sdcard/Download/PureDownloadQA')
        ux.adb('shell', 'pm', 'grant', ux.PACKAGE, 'android.permission.POST_NOTIFICATIONS')
        first = key + '.bin'
        start('Quick file', first)
        wait_file('/sdcard/Download/' + first)
        downloads()
        more(first)
        tap_label('download_details')
        ux.expect(first)
        copy = ux.match(ux.nodes()[0], next(iter(ux.resource_labels('download_copy_source'))))
        x1, y1, x2, y2 = ux.bounds(copy)
        feedback = base64.b64encode(json.dumps(sorted(ux.resource_labels('plain_text_copied'))).encode()).decode()
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false',
               '/system/bin', 'com.purebrowser.validation.FastUiDump', 'tapAndAwaitLabel',
               feedback, str((x1 + x2) // 2), str((y1 + y2) // 2))
        save('details')
        tap_label('ui_close')
        tap_label('download_search')
        ux.adb('shell', 'input', 'keyevent', '279')  # Paste the copied source through the real IME pipeline.
        assert 'download-test.bin' in ux.nodes()[1], 'Copy source did not reach the search field'
        set_text(first)
        back()
        ux.expect(first)
        record('Edited filename produces correct bytes; details and source copy work; filename search finds the task')
        more(first)
        tap_label('download_delete')
        save('delete-choices')
        tap_label('ui_delete_records_only')
        tap_label('cd_delete')
        wait_file('/sdcard/Download/' + first)
        record('Removing only the record preserves the downloaded file')
        back()
        back()

        custom = key + '-custom.bin'
        # A previous fullscreen test can leave the AVD in landscape. The folder grid
        # needs portrait, and the draft check below must exercise an actual rotation.
        original_rotation = ux.adb('shell', 'settings', 'get', 'system', 'user_rotation')
        auto_rotate = ux.adb('shell', 'settings', 'get', 'system', 'accelerometer_rotation')
        try:
            ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
            ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
            start('Quick file', custom, custom=True)
        finally:
            ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', original_rotation)
            ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', auto_rotate)
        path = '/sdcard/Download/PureDownloadQA/' + custom
        wait_file(path)
        downloads()
        more(custom)
        tap_label('download_delete')
        tap_label('ui_delete_records_and_files')
        tap_label('cd_delete')
        deadline = time.monotonic() + 10
        while subprocess.run(ux.ADB + ['shell', 'test', '-e', path]).returncode == 0:
            assert time.monotonic() < deadline, 'Delete-file choice retained the file'
            time.sleep(.2)
        record('A task-specific SAF folder is used, and deleting record plus file removes the file')
        back()
        back()

        a, b = key + '-A.bin', key + '-B.bin'
        start('Slow file A', a)
        start('Slow file B', b)
        downloads()
        tap_label('download_search')
        set_text(key)
        back()
        ux.expect(a)
        ux.expect(b)
        select(a)
        ux.tap(b)
        tap_label('download_pause')
        filter_tasks('download_filter_paused')
        ux.expect(a)
        ux.expect(b)
        save('paused-filter')
        ux.check_library_selection(a)
        select(a)
        ux.tap(b)
        tap_label('ui_retry')
        ux.expect(a, present=False)
        ux.expect(b, present=False)
        record('Bulk pause and resume change both tasks; status filtering and accessible selection work; resumed tasks leave the paused filter')
        save('filtered')
        filter_tasks('download_filter_active')
        sources = {a: key + '-' + a + '-slow-a', b: key + '-' + b + '-slow-b'}
        settled_requests = {}
        for name, source_case in sources.items():
            more(name)
            tap_label('ui_cancel_download')
            # cancel() removes the task record after cancelling its transfer and persisting
            # the removal. Wait for that terminal disappearance, not just the menu click.
            ux.expect(ux.download_row_action('more', name), present=False, timeout=10)
            settled_requests[source_case] = request_snapshot(source_case)
        all_label = next(iter(ux.resource_labels('download_filter_all')))
        if ux.match(ux.nodes()[0], all_label) is not None:
            filter_tasks('download_filter_all')
        ux.expect(a, present=False, timeout=10)
        ux.expect(b, present=False, timeout=10)
        # A cancelled transfer must not issue another range/retry after its row is gone.
        # The second retry backoff is 2 seconds; 3 seconds covers it with scheduling margin.
        time.sleep(3.0)
        current_requests = {source_case: request_snapshot(source_case) for source_case in sources.values()}
        published = published_download_names(ux.adb)
        cancellation = {}
        for name, source_case in sources.items():
            current = current_requests[source_case]
            check_cancelled_requests(settled_requests[source_case], current, name)
            assert name not in published, 'Cancelled task published its target file: ' + name
            cancellation[name] = {'recordRemoved': True, 'published': False,
                                  'requestsAtCancellation': len(settled_requests[source_case]),
                                  'requestsAfterQuietPeriod': len(current)}
        result['cancellation'] = cancellation
        record('Cancelled tasks stay removed, make no further requests, and never publish target files')
        result['passed'] = True
        (args.output / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    except Exception:
        save('failure')
        raise
    finally:
        # Stop only this emulator app; interrupted tasks remain available for regression inspection.
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)


if __name__ == '__main__':
    main()
