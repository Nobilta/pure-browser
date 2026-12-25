#!/usr/bin/env python3
"""Compare a real held boost with website 2x playback, buffered and throttled."""
import argparse
import importlib.util
import json
import math
import struct
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def sufficiently_buffered(state):
    return any(end > state['duration'] * .95 for start, end in state['buffered'])


def classify_boost_samples(samples, prepared):
    advance = round(samples[-1]['currentTime'] - samples[0]['currentTime'], 2) if samples else None
    elapsed = round((samples[-1]['capturedAt'] - samples[0]['capturedAt']) / 1000, 2) if samples else None
    if len(samples) < 2 or not math.isfinite(elapsed) or elapsed <= 0 or not math.isfinite(advance):
        status = 'unsampled'
    elif not prepared:
        status = 'underprepared'
    elif advance <= 0:
        status = 'stalled'
    else:
        status = 'advanced'
    return dict(sampleStatus=status, boostSamples=len(samples), advance=advance, elapsed=elapsed)


def assert_boost_progress(row):
    assert row['sampleStatus'] != 'unsampled', 'No comparable 2x telemetry samples: ' + json.dumps(row)
    assert row['sampleStatus'] != 'stalled', 'Sufficiently buffered 2x playback did not advance: ' + json.dumps(row)
    if row['sampleStatus'] == 'underprepared':
        # Throttling can stop playback, but it cannot explain a backwards jump without a seek.
        assert row['advance'] >= 0, 'Underprepared 2x playback moved backwards: ' + json.dumps(row)


def cleanup(steps):
    errors = ux.run_cleanup(steps)
    if errors:
        message = 'Cleanup failed: ' + json.dumps(errors, ensure_ascii=False)
        if sys.exc_info()[0] is None:
            raise AssertionError(message)
        print(message, file=sys.stderr, flush=True)


def finish_case(gesture, entered_fullscreen, wait):
    def stop_gesture():
        if gesture.poll() is None:
            gesture.terminate()
            try:
                gesture.wait(timeout=5)
            except subprocess.TimeoutExpired:
                gesture.kill()
                gesture.wait(timeout=5)

    steps = [('gesture', stop_gesture)] if gesture is not None else []
    if entered_fullscreen:
        steps += [
            ('back', lambda: ux.adb('shell', 'input', 'keyevent', '4')),
            ('fullscreen-exit', lambda: wait(lambda s: not s['fullscreen'], 'fullscreen exited', timeout=8)),
        ]
    cleanup(steps)


def wait_for_telemetry(read_events, pred, condition, case, slow, held, timeout=30):
    deadline = time.monotonic() + timeout
    recent = []
    last_error = None
    while time.monotonic() < deadline:
        try:
            values = read_events()
            last_error = None
            if values:
                recent = values[-20:]
                if pred(values[-1]):
                    return values[-1]
        except (OSError, ValueError) as error:
            last_error = repr(error)
        time.sleep(.2)
    evidence = dict(case=case, slow=slow, held=held, waitingFor=condition,
                    latestTelemetry=recent[-1] if recent else None, recentTelemetry=recent)
    if last_error is not None:
        evidence['telemetryError'] = last_error
    raise AssertionError(json.dumps(evidence, ensure_ascii=False))


def run_case(case, slow, hold, output, rows):
    base = 'http://127.0.0.1:8875/'
    url = base + 'player-fixture.html?case=' + case + '&boostTest=1' + ('&seekSlow=1' if slow else '')

    def events():
        with urllib.request.urlopen(base + '__state?case=' + case, timeout=5) as response:
            return sorted(json.load(response), key=lambda x: x['capturedAt'])

    def wait(pred, condition, timeout=30):
        return wait_for_telemetry(events, pred, condition, case, slow, hold, timeout)

    ux.launch(url)
    wait(lambda s: s['duration'] > 0, 'media metadata loaded')
    gesture = None
    try:
        if hold:
            ux.tap('Play fullscreen')
            wait(lambda s: s['fullscreen'] and s['enhanced'], 'enhanced fullscreen entered')
            root, _ = ux.nodes()
            for key in ('Got it', ux._translations[0]['first_use_got_it']):
                if ux.match(root, key) is not None:
                    ux.tap(key)
                    root, _ = ux.nodes()
        else:
            ux.tap('Play inline')
            wait(lambda s: not s['paused'], 'inline playback started')
        if not slow:
            wait(sufficiently_buffered, 'more than 95% of media buffered')
        # Let controls finish disappearing before sending the real held gesture.
        time.sleep(2)
        before = events()[-1]
        if hold:
            png = subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20)
            width, height = struct.unpack('>II', png[16:24])
            center = [str(width // 2), str(height // 2)]
            gesture = subprocess.Popen(ux.ADB + ['shell', 'input', 'swipe', *center, *center, '6000'])
            wait(lambda s: s['rate'] == 2, 'held gesture applied 2x playback', 10)
            code = gesture.wait(timeout=15)
            assert code == 0, 'Held gesture failed with exit code ' + str(code)
            gesture = None
        else:
            ux.tap('Website 2x')
            wait(lambda s: s['rate'] == 2, 'website applied 2x playback', 10)
            time.sleep(5)

        values = events()
        after = values[-1]
        segment = [s for s in values if before['capturedAt'] < s['capturedAt'] <= after['capturedAt']]
        boost = [s for s in segment if s['rate'] == 2]
        assert not any(s['event'] == 'seeking' for s in segment), 'Unexpected seek during boost'
        assert after['sameElement'] and before['source'] == after['source']
        summary = classify_boost_samples(boost, sufficiently_buffered(before))
        row = dict(case=case, slow=slow, held=hold, rateChanges=sum(s['event'] == 'ratechange' for s in segment),
                   waitingEvents=sum(s['event'] == 'waiting' for s in boost),
                   bufferedAtStart=before['buffered'], sourceUnchanged=True, **summary)
        rows.append(row)
        (output / 'result.json').write_text(json.dumps(rows, indent=2), encoding='utf-8')
        (output / (case + '.json')).write_text(json.dumps(segment), encoding='utf-8')
        assert_boost_progress(row)
        if hold:
            wait(lambda s: s['rate'] == 1, 'held gesture released and playback returned to 1x')
    finally:
        finish_case(gesture, hold, wait)
    print('PASS' if row['sampleStatus'] == 'advanced' else 'RECORDED', row, flush=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args(argv)
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    rotation = {key: ux.adb('shell', 'settings', 'get', 'system', key).strip()
                for key in ('accelerometer_rotation', 'user_rotation')}
    reverse_created = ux.acquire_reverse(8875)
    try:
        rows = []
        for slow in (False, True):
            for hold in (False, True):
                run_case('boost-' + str(time.time_ns()), slow, hold, args.output, rows)
    finally:
        steps = []
        for key, value in rotation.items():
            command = ('put', 'system', key, value) if value and value != 'null' else ('delete', 'system', key)
            steps.append((key, lambda command=command: ux.adb('shell', 'settings', *command)))
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8875')))
        cleanup(steps)


if __name__ == '__main__':
    main()
