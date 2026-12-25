#!/usr/bin/env python3
"""Check media/page/fallback titles through the real WebView probe and fullscreen toolbar."""
import argparse
import importlib.util
from pathlib import Path
import urllib.parse

spec = importlib.util.spec_from_file_location('video', Path(__file__).with_name('video-regression.py'))
video = importlib.util.module_from_spec(spec)
spec.loader.exec_module(video)
ux = video.ux


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--case', choices=['media', 'session', 'page', 'empty'])
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.PACKAGE = args.package
    ux.ADB = ['adb', '-s', args.serial]
    ux.adb('reverse', 'tcp:8875', 'tcp:8875')
    args.output.mkdir(parents=True, exist_ok=True)
    tests = [
        ('media', {'title': 'Website title', 'mediaTitle': 'Episode 3 — ' + 'A long video name ' * 12}, None),
        ('session', {'title': 'Website title', 'sessionTitle': 'Session episode'}, 'Session episode'),
        ('page', {'title': 'Website fallback', 'mediaTitle': '   '}, 'Website fallback'),
        ('empty', {'title': ''}, None),
    ]
    for name, params, expected in tests:
        if args.case and name != args.case:
            continue
        test = video.Regression(args.serial, 'title-' + name, True)
        test.output = args.output
        try:
            ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
            ux.launch('http://127.0.0.1:8875/player-fixture.html?' +
                      urllib.parse.urlencode({'case': test.case, **params}))
            test.wait(lambda s: s['duration'] > 0, timeout=30)
            test.enter_fullscreen()
            state = test.wait(lambda s: s['enhanced'])
            if name == 'session' and not state['mediaSessionAvailable']:
                expected = params['title']
                test.record('provider has no MediaSession API; page title remains available')
            test.snapshot('fullscreen')
            root, _ = test.player_nodes()
            if ux.match(root, 'player_gesture_guide') is not None:
                ux.adb('shell', 'input', 'keyevent', '4')
            root = test.controls()
            title = ux.match(root, 'player_title')
            assert title is not None, 'Fullscreen title is missing'
            actual = title.get('text', '')
            if name == 'empty':
                assert actual in ux.resource_labels('ui_video_playback'), actual
            else:
                assert actual == (expected or params['mediaTitle'].strip()), actual
            left, top, right, bottom = ux.bounds(title)
            assert left >= 0 and right <= test.width and bottom > top
            assert bottom - top < test.height / 5, 'Long title enlarged the toolbar'
            test.record('selected fullscreen title', source=name, title=actual, bounds=[left, top, right, bottom])
            test.snapshot('verified')
            test.button('退出全屏')
            test.wait(lambda s: not s['fullscreen'])
        except Exception as error:
            test.snapshot('failure')
            test.save(str(error))
            raise
        else:
            test.save()
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)


if __name__ == '__main__':
    main()
