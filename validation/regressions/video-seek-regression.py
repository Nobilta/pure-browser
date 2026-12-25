#!/usr/bin/env python3
"""Compare website and enhanced-slider seeks with buffered and throttled real video."""
import argparse
import importlib.util
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('video', ROOT / 'regressions/video-regression.py')
video = importlib.util.module_from_spec(spec)
spec.loader.exec_module(video)
ux = video.ux


def restore_setting(ux, key, value):
    if value in ('', 'null'):
        ux.adb('shell', 'settings', 'delete', 'system', key)
    else:
        ux.adb('shell', 'settings', 'put', 'system', key, value)


def cleanup_run(ux, old_rotation, old_acceleration, reverse_created, active_test, port=8875):
    """Exit fullscreen with verification, then restore rotation, sensor and owned reverse."""
    unconfirmed = []

    def exit_fullscreen():
        if active_test is not None:
            exit_fullscreen_case(ux, active_test)

    steps = [('exit-fullscreen', exit_fullscreen)]
    for key in ('accelerometer_rotation', 'user_rotation'):
        steps.append((key, lambda key=key: restore_setting(ux, key, old_rotation[key])))
    if old_acceleration:
        steps.append(('acceleration', lambda: ux.adb('emu', 'sensor', 'set', 'acceleration', old_acceleration)))
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', f'tcp:{port}')))
    cleanup_errors = ux.run_cleanup(steps)

    if any(item['step'] == 'exit-fullscreen' for item in cleanup_errors):
        unconfirmed.append('fullscreen')
    for key in ('accelerometer_rotation', 'user_rotation'):
        try:
            observed = ux.adb('shell', 'settings', 'get', 'system', key).strip()
            expected = old_rotation[key]
            if observed != expected and not (expected in ('', 'null') and observed in ('', 'null')):
                unconfirmed.append(key)
        except Exception:
            unconfirmed.append(key)
    if reverse_created:
        try:
            if ux.reverse_mapped(port):
                unconfirmed.append(f'reverse tcp:{port}')
        except Exception:
            unconfirmed.append(f'reverse tcp:{port}')
    return cleanup_errors, unconfirmed


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--output', type=Path, required=True)
    a = p.parse_args(argv)
    a.output.mkdir(parents=True, exist_ok=True)
    rows = []
    ux.ADB = ['adb', '-s', a.serial]
    old_rotation = {k: ux.adb('shell', 'settings', 'get', 'system', k).strip()
                    for k in ('accelerometer_rotation', 'user_rotation')}
    old_acceleration = video.sensor_value(ux.adb('emu', 'sensor', 'get', 'acceleration'))
    reverse_created = False
    active_test = None
    report = {'passed': False, 'error': None}
    try:
        reverse_created = ux.acquire_reverse(8875)
        for slow in (False, True):
            for enhanced in (False, True):
                test = video.Regression(a.serial, 'seek')
                active_test = test
                test.case += '-' + str(int(slow)) + '-' + str(int(enhanced))
                ux.launch('http://127.0.0.1:8875/player-fixture.html?case=' + test.case + '&seekTest=1'
                          + ('&seekSlow=1' if slow else ''))
                test.wait(lambda s: s['duration'] > 0, timeout=40)
                entered_fullscreen = False
                try:
                    if enhanced:
                        entered_fullscreen = True
                        test.enter_fullscreen()
                        test.snapshot('seek')
                        root, _ = ux.nodes()
                        if ux.match(root, 'Got it') is not None:
                            ux.tap('Got it')
                        test.wait(lambda s: s['enhanced'] and not s['paused'], timeout=25)
                    else:
                        ux.tap('Play inline')
                        test.wait(lambda s: not s['paused'], timeout=25)
                    if not slow:
                        test.wait(lambda s: any(end >= s['duration'] * .95 for start, end in s['buffered']), timeout=25)
                    before = test.events()[-1]
                    if enhanced:
                        root = test.controls()
                        slider = ux.match(root, ux._translations[0]['ui_video_progress'])
                        assert slider is not None, 'Slider missing'
                        x1, y1, x2, y2 = ux.bounds(slider)
                        inset = 8 * before['viewport']['dpr']
                        span = x2 - x1 - 2 * inset
                        ux.adb('shell', 'input', 'swipe', str(int(x1 + inset + span * .15)), str((y1 + y2) // 2),
                               str(int(x1 + inset + span * .75)), str((y1 + y2) // 2), '1000')
                    else:
                        ux.tap('Website seek to 75 percent')
                    after = test.wait(lambda s: s['capturedAt'] > before['capturedAt'] and not s['seeking']
                                      and s['currentTime'] > s['duration'] * .68 and s['readyState'] >= 3, timeout=40)
                    events = [e for e in test.events() if before['capturedAt'] < e['capturedAt'] <= after['capturedAt']]
                    starts = [e for e in events if e['event'] == 'seeking']
                    ends = [e for e in events if e['event'] == 'seeked']
                    assert len(starts) == 1, [(e['event'], e['currentTime']) for e in events]
                    assert ends, 'Seek never completed'
                    row = {'slow': slow, 'enhanced': enhanced, 'bufferedBefore': before['buffered'],
                           'target': starts[0]['currentTime'],
                           'seekMs': round(ends[0]['capturedAt'] - starts[0]['capturedAt'], 1),
                           'seekingEvents': len(starts), 'sourceUnchanged': before['source'] == after['source']}
                    assert row['sourceUnchanged'] and after['sameElement']
                    rows.append(row)
                    (a.output / 'result.json').write_text(json.dumps(rows, indent=2), encoding='utf-8')
                    (a.output / (test.case + '.json')).write_text(json.dumps(events, indent=2), encoding='utf-8')
                    print('PASS', json.dumps(row), flush=True)
                finally:
                    # Never start the next case with unverified fullscreen state.
                    # On failure the outer cleanup retries without masking the cause.
                    if entered_fullscreen and sys.exc_info()[0] is None:
                        exit_fullscreen_case(ux, test)
    except BaseException as error:
        report['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup_errors, unconfirmed = cleanup_run(ux, old_rotation, old_acceleration, reverse_created, active_test)
        report['cleanupErrors'] = cleanup_errors
        report['unconfirmed'] = unconfirmed
        report['rows'] = len(rows)
        report['passed'] = not primary and not cleanup_errors and not unconfirmed
        try:
            (a.output / 'report.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Video-seek cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))


def exit_fullscreen_case(ux, test):
    events = test.events()
    assert events and isinstance(events[-1].get('fullscreen'), bool), 'Missing fullscreen telemetry'
    if events[-1]['fullscreen']:
        ux.adb('shell', 'input', 'keyevent', '4')
        test.wait(lambda s: s.get('fullscreen') is False, timeout=8)


if __name__ == '__main__':
    main()
