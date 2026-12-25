#!/usr/bin/env python3
"""Check download selection and player controls at narrow widths and large font sizes.

Run qa-server.py first. Downloads use a small image fixture; FTP/HLS is independent.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('video', ROOT / 'regressions/video-regression.py')
video = importlib.util.module_from_spec(spec)
spec.loader.exec_module(video)
ux = video.ux


CASES = ((320, 1), (320, 2), (360, 1), (360, 2), (400, 1), (400, 2), (720, 1))
REPRESENTATIVE_CASES = ((360, 1), (320, 2), (720, 1))
PLAYER_TITLE = 'A very long video title that must stay on one line without pushing the player actions away'


def restore_setting(ux, key, value):
    if value in ('', 'null'):
        ux.adb('shell', 'settings', 'delete', 'system', key)
    else:
        ux.adb('shell', 'settings', 'put', 'system', key, value)


def restore_environment(ux, state, reverse_created, port=8875):
    """Restore rotation, sensor, display, locale and owned reverse independently."""
    def restore_locale():
        command = ['shell', 'cmd', 'locale', 'set-app-locales', ux.PACKAGE]
        if state['locale']:
            command += ['--locales', state['locale']]
        ux.adb(*command)

    steps = [
        ('force-stop', lambda: ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)),
        ('font-scale', lambda: restore_setting(ux, 'font_scale', state['font'])),
        ('accelerometer-rotation', lambda: restore_setting(ux, 'accelerometer_rotation', state['rotation'])),
        ('user-rotation', lambda: restore_setting(ux, 'user_rotation', state['user_rotation'])),
        ('wm-size', lambda: ux.adb('shell', 'wm', 'size', state['size'])),
        ('locale', restore_locale),
    ]
    if state.get('acceleration'):
        steps.append(('acceleration', lambda: ux.adb('emu', 'sensor', 'set', 'acceleration', state['acceleration'])))
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:' + str(port))))
    cleanup_errors = ux.run_cleanup(steps)

    unconfirmed = []
    for key, expected in (('accelerometer_rotation', state['rotation']),
                          ('user_rotation', state['user_rotation'])):
        try:
            observed = ux.adb('shell', 'settings', 'get', 'system', key).strip()
            if observed != expected and not (expected in ('', 'null') and observed in ('', 'null')):
                unconfirmed.append(key)
        except Exception:
            unconfirmed.append(key)
    if reverse_created:
        try:
            if ux.reverse_mapped(port):
                unconfirmed.append('reverse tcp:' + str(port))
        except Exception:
            unconfirmed.append('reverse tcp:' + str(port))
    if any(item['step'] == 'acceleration' for item in cleanup_errors):
        unconfirmed.append('acceleration')
    return cleanup_errors, unconfirmed


def configure(width, scale, density):
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.adb('shell', 'wm', 'size', f'{round(width*density)}x{round((400 if width >= 600 else 720)*density)}')
    ux.adb('shell', 'settings', 'put', 'system', 'font_scale', str(scale))


def prepare_download(key):
    name = 'pure-open-' + key + '-image.png'
    ux.launch('http://127.0.0.1:8875/download-opening-fixture.html?case=' + key)
    ux.tap('Download image')
    ux.expect(next(iter(ux.resource_labels('download_confirm_title'))), timeout=10)
    ux.tap(next(iter(ux.resource_labels('download_confirm_action'))))
    root, _ = ux.nodes()
    deny = next((n for n in root.iter('node') if n.get('resource-id', '').endswith('/permission_deny_button')), None)
    if deny is not None:
        ux.tap_node(deny)
    ux.menu_item('Downloads')
    ux.expect('Download manager')
    deadline = time.monotonic() + 15
    while True:
        root, _ = ux.nodes()
        row = ux.match(root, name)
        if row is not None:
            parents = {child: parent for parent in root.iter('node') for child in parent}
            while row.get('clickable') != 'true' and row in parents:
                row = parents[row]
            if row.get('clickable') == 'true' and any(
                    n.get('text', '').startswith('Completed ·') for n in row.iter('node')):
                return
        assert time.monotonic() < deadline, 'Small download fixture did not complete: ' + name
        time.sleep(.2)


def remove_download(name):
    # Only remove this run's unique record and file, including after a failed layout assertion.
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch()
    ux.menu_item('Downloads')
    ux.expect('Download manager')
    root, _ = ux.nodes()
    node = ux.match(root, name)
    if node is not None:
        left, top, right, bottom = ux.bounds(node)
        x, y = str((left + right) // 2), str((top + bottom) // 2)
        ux.adb('shell', 'input', 'swipe', x, y, x, y, '1200')
        ux.expect(next(iter(ux.resource_labels('library_select_all'))))
        ux.tap(next(iter(ux.resource_labels('cd_delete'))))
        ux.tap(next(iter(ux.resource_labels('ui_delete_records_and_files'))))
        ux.tap(next(iter(ux.resource_labels('cd_delete'))))
        ux.expect(name, present=False)


def check_downloads(name, density, record, save):
    generated = name is None
    key = 'compact-' + str(time.time_ns())
    if generated:
        name = 'pure-open-' + key + '-image.png'
    try:
        # Prepare at a normal size; the assertion below still uses 320dp / 200%.
        if generated:
            configure(360, 1, density)
            prepare_download(key)
        configure(320, 2, density)
        ux.launch()
        ux.menu_item('Downloads')
        ux.expect('Download manager')
        root, raw = ux.nodes()
        stem, suffix = name.rsplit('.', 1)
        fixture = re.compile(re.escape(stem) + r'(?: \(\d+\))?\.' + re.escape(suffix))
        node = next((n for n in root.iter('node') if ux.visible(n) and fixture.fullmatch(n.get('text', ''))), None)
        assert node is not None, 'Completed download fixture missing: ' + name
        radios = [n for n in root.iter('node') if n.get('class') == 'android.widget.RadioButton']
        assert radios and any(n.get('checked') == 'true' and any(c in radios for c in n.iter('node'))
                              for n in root.iter('node')), 'Missing radio selection semantics'
        assert not any(n.get('class') == 'android.widget.Switch' for n in root.iter('node'))
        record('Download filters expose selected RadioButton semantics')
        left, top, right, bottom = ux.bounds(node)
        x, y = str((left+right)//2), str((top+bottom)//2)
        ux.adb('shell', 'input', 'swipe', x, y, x, y, '1200')
        # Selection no longer shows a count; the select-all row is what selection mode adds.
        select_all = next(iter(ux.resource_labels('library_select_all')))
        ux.expect(select_all)
        root, raw = ux.nodes()
        save('download-selection-320-200', raw)
        title = ux.match(root, 'Download manager')
        assert title is not None and ux.visible(title), 'Selection lost its title'
        title_bounds = ux.bounds(title)
        assert title_bounds[2] > title_bounds[0] and title_bounds[3] > title_bounds[1], 'Selection title has no space'
        bar = ux.match(root, select_all)
        assert bar is not None, 'Selection bar missing'
        bar_bounds = ux.bounds(bar)
        parents = {child: parent for parent in root.iter('node') for child in parent}
        assert bar_bounds[3] - bar_bounds[1] <= 52*density, 'Selection bar text wraps into multiple lines'
        for resource in ('download_pause', 'ui_retry', 'cd_delete'):
            labels = ux.resource_labels(resource)
            node = next((n for n in root.iter('node') if ux.visible(n)
                         and (n.get('text') in labels or n.get('content-desc') in labels)), None)
            assert node is not None, resource
            # The label may belong to the text inside its button.
            while node.get('clickable') != 'true' and node.get('enabled') != 'false':
                node = parents[node]
            if node.get('enabled') == 'false':
                assert node.get('clickable') == 'false', 'Disabled action must not expose a click'
            left, top, right, bottom = ux.bounds(node)
            assert 0 <= left < right <= round(320*density), resource
            assert top >= title_bounds[3], f'{resource} overlaps the title at 320dp and 200%'
            assert bottom - top >= round(48*density) - 1, f'{resource} has a short touch target'
            assert bottom <= bar_bounds[1], f'{resource}: action {bottom} overlaps the selection bar top {bar_bounds[1]}'
        assert abs(right - round(308*density)) <= 2, 'Selection actions must align to the header right inset'
        ux.tap(next(iter(ux.resource_labels('cd_back'))))
        ux.expect(select_all, present=False)
        ux.expect('Download manager')
        record('Selection title and all three actions fit above Select all, and Back leaves selection at 320dp and 200%')

    finally:
        if generated:
            primary = sys.exc_info()[0] is not None
            errors = ux.run_cleanup([
                ('configure', lambda: configure(360, 1, density)),
                ('remove-download', lambda: remove_download(name)),
            ])
            if errors and not primary:
                raise AssertionError('Compact download cleanup failed: ' + json.dumps(errors, ensure_ascii=False))


def check_player(args, cases, density, record, save):
    ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '1')
    ux.adb('emu', 'sensor', 'set', 'acceleration', '0:9.8:0')
    for width, scale in cases:
        configure(400 if width >= 600 else width, scale, density)
        test = video.Regression(args.serial, 'square', True)
        test.output = args.output
        test.case += f'-{width}-{scale}'
        ux.launch('http://127.0.0.1:8875/player-fixture.html?' +
                  urlencode(dict(square=1, case=test.case, title=PLAYER_TITLE)))
        test.wait(lambda state: state['duration'] > 0, timeout=40)
        test.enter_fullscreen()
        if width >= 600:
            ux.adb('shell', 'wm', 'size', f'{round(width*density)}x{round(400*density)}')
            time.sleep(1)
        root, _ = ux.nodes()
        if ux.match(root, 'Got it') is not None:
            ux.tap('Got it')
        test.snapshot('entered')
        test.button('暂停视频')
        test.wait(lambda state: state['paused'])
        root, raw = test.player_nodes(reveal=True)
        save(f'player-{width}-{scale}', raw)
        status = next((n for n in root.iter('node') if n.get('resource-id', '').endswith('player_status_strip')), None)
        if (width, scale) == (360, 1):
            assert status is not None, 'Portrait player must retain time and battery at normal font size'
        if (width, scale) == (320, 2):
            assert status is None, 'Large-font narrow player must reserve space for its title'
        title = ux.match(root, PLAYER_TITLE)
        assert title is not None and ux.bounds(title)[2] > ux.bounds(title)[0], 'Player title is missing'
        assert ux.bounds(title)[3] - ux.bounds(title)[1] <= 30*density*scale, 'Long player title wraps'
        for resource in ('ui_exit_fullscreen', 'picture_in_picture', 'ui_rotate_screen',
                         'player_video_menu'):
            label = next(iter(ux.resource_labels(resource)))
            targets = [n for n in root.iter('node') if n.get('clickable') == 'true'
                       and ux.match(n, label) is not None]
            assert targets, f'{width}/{scale}: {resource} missing'
            left, top, right, bottom = ux.bounds(targets[-1])
            assert 0 <= left < right <= test.width and 0 <= top < bottom <= test.height, resource
            assert right-left >= 47*density and bottom-top >= 47*density, 'Player touch target is clipped'
        record(f'Player title and all four 48dp top actions fit at {width}dp / {scale*100}%')
        if width == 400 and scale == 2:
            background = next(iter(ux.resource_labels('player_background_audio')))
            def checked(tree):
                return next(n.get('checked') for n in tree.iter('node')
                            if n.get('checkable') == 'true' and ux.match(n, background) is not None)
            assert ux.match(root, background) is None, 'Background playback remains in toolbar'
            test.button(next(iter(ux.resource_labels('player_video_menu'))))
            root, raw = test.player_nodes(reveal=True)
            save('player-menu-400-2', raw)
            initial = checked(root)
            test.button(background)
            assert checked(test.player_nodes(reveal=True)[0]) != initial
            test.button(background)
            assert checked(test.player_nodes(reveal=True)[0]) == initial
            record('Background playback menu switch toggles both ways at 400dp and 200%')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--section', choices=('all', 'downloads', 'player'), default='all')
    parser.add_argument('--download-name', help='Use an existing completed record instead of preparing an image')
    matrix = parser.add_mutually_exclusive_group()
    matrix.add_argument('--matrix', choices=('full', 'representative'),
                        help='Player sizes: full (default) or normal/narrow-large-font/wide')
    matrix.add_argument('--case', action='append', choices=[f'{w}:{s}' for w, s in CASES],
                        help='One player width:font-scale; repeat to select several')
    args = parser.parse_args(argv)
    if args.section == 'downloads' and (args.matrix or args.case):
        parser.error('--matrix/--case apply to the player section')
    if args.section == 'player' and args.download_name:
        parser.error('--download-name applies to the downloads section')
    cases = (tuple(tuple(map(int, value.split(':'))) for value in dict.fromkeys(args.case)) if args.case
             else REPRESENTATIVE_CASES if args.matrix == 'representative' else CASES)
    if args.section == 'downloads':
        cases = ()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'passed': False, 'section': args.section, 'playerCases': cases, 'package': ux.PACKAGE, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0], 'checks': []}
    font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale').strip()
    size = ux.adb('shell', 'wm', 'size')
    original_size = size.split('Override size: ')[1].strip() if 'Override size:' in size else 'reset'
    locale = ux.adb('shell', 'cmd', 'locale', 'get-app-locales', ux.PACKAGE).split('[')[1].split(']')[0]
    rotation = ux.adb('shell', 'settings', 'get', 'system', 'accelerometer_rotation').strip()
    user_rotation = ux.adb('shell', 'settings', 'get', 'system', 'user_rotation').strip()
    density = int(ux.adb('shell', 'wm', 'density').strip().splitlines()[-1].split(':')[1]) / 160

    def record(check):
        result['checks'].append(check)
        print('PASS:', check, flush=True)

    def save(name, raw):
        (args.output / (name + '.xml')).write_text(raw, encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))

    acceleration = None
    if cases:
        acceleration = video.sensor_value(ux.adb('emu', 'sensor', 'get', 'acceleration'))
        assert acceleration is not None, 'Cannot read original acceleration'
    started = time.monotonic()
    reverse_created = False

    try:
        reverse_created = ux.acquire_reverse(8875)
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', ux.PACKAGE, '--locales', 'en')
        ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '0')
        if args.section in ('all', 'downloads'):
            check_downloads(args.download_name, density, record, save)
        if args.section in ('all', 'player'):
            check_player(args, cases, density, record, save)
        result['passed'] = True
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        state = {'font': font, 'rotation': rotation, 'user_rotation': user_rotation,
                 'acceleration': acceleration, 'size': original_size, 'locale': locale}
        cleanup_errors, unconfirmed = restore_environment(ux, state, reverse_created)
        result['cleanupErrors'] = cleanup_errors
        result['unconfirmed'] = unconfirmed
        result['passed'] = not primary and not cleanup_errors and not unconfirmed
        result['seconds'] = round(time.monotonic() - started, 1)
        try:
            (args.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Compact UI cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))


if __name__ == '__main__':
    main()
