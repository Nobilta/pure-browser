#!/usr/bin/env python3
"""Verify picture/speed choices across fullscreen and a new source in the same player."""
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
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.PACKAGE = args.package
    ux.ADB = ['adb', '-s', args.serial]
    ux.adb('reverse', 'tcp:8875', 'tcp:8875')
    args.output.mkdir(parents=True, exist_ok=True)
    test = video.Regression(args.serial, 'preferences', True)
    test.output = args.output

    def enter():
        test.enter_fullscreen()
        state = test.wait(lambda s: s['enhanced'])
        test.snapshot('fullscreen')
        root, _ = test.player_nodes()
        if ux.match(root, 'player_gesture_guide') is not None:
            ux.adb('shell', 'input', 'keyevent', '4')
        return state

    def close_menu():
        ux.adb('shell', 'input', 'keyevent', '4')
        test.wait(lambda s: s['fullscreen'] and s['enhanced'])

    def picture_option(label):
        # Landscape leaves room for only part of the settings list. Scroll inside the
        # menu before tapping; playerTap's reveal gesture would dismiss an open menu.
        for _ in range(5):
            root, _ = test.player_nodes()
            target = ux.match(root, label)
            if target is not None:
                ux.tap_node(target)
                return
            menu = ux.match(root, 'player_video_menu')
            assert menu is not None, 'Picture menu disappeared'
            region = next((n for n in menu.iter('node')
                           if n.get('scrollable') == 'true' and ux.visible(n)), None)
            assert region is not None, 'Picture options are not scrollable'
            left, top, right, bottom = ux.bounds(region)
            ux.adb('shell', 'input', 'swipe', str((left + right) // 2),
                   str(top + (bottom - top) * 4 // 5), str((left + right) // 2),
                   str(top + (bottom - top) // 5), '350')
        raise AssertionError('Picture option missing: ' + label)

    def assert_picture(state, mirrored):
        picture = state['picture']
        flipped = picture['transform'].startswith('matrix(-1,') or picture['scale'].split()[0] == '-1'
        assert flipped == mirrored, picture
        assert picture['objectFit'] == ('fill' if mirrored else 'contain'), picture

    try:
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch('http://127.0.0.1:8875/player-fixture.html?' +
                  urllib.parse.urlencode({'case': test.case, 'preferencesTest': '1'}))
        test.wait(lambda s: s['duration'] > 0, timeout=30)
        test.set_website_playback(True)
        enter()
        test.button('Playback settings')
        test.button('Mirror')
        picture_option('3:4')
        chosen = test.wait(lambda s: s['probe']['videoMirror'] and s['probe']['videoFit'] == 'RATIO_3_4')
        assert_picture(chosen, True)
        default_rate = chosen['rate']
        test.snapshot('chosen-picture')
        close_menu()
        test.button('player_speed_action')
        test.set_speed(1.7)
        close_menu()
        test.button('退出全屏')
        test.wait(test.restored_inline)
        again = enter()
        assert again['probe']['videoId'] == chosen['probe']['videoId']
        assert again['probe']['videoMirror'] and again['probe']['videoFit'] == 'RATIO_3_4'
        assert abs(again['rate'] - 1.7) < .001, again
        assert_picture(again, True)
        test.snapshot('same-video-retained')
        test.record('same media retains speed, mirror and ratio across fullscreen', rate=again['rate'])
        test.button('退出全屏')
        test.wait(test.restored_inline)
        test.inline_button('Next video', 'nextRect')
        changed = test.wait(lambda s: s['duration'] > 0 and s['source'] != chosen['source']
                            and not s['paused'] and abs(s['rate'] - default_rate) < .001, timeout=30)
        assert changed['sameElement'], 'The test must reuse the same HTML video element'
        assert changed['probe']['videoId'] != chosen['probe']['videoId']
        assert not changed['probe']['videoMirror'] and changed['probe']['videoFit'] == 'NATURAL'
        next_fullscreen = enter()
        assert not next_fullscreen['probe']['videoMirror']
        assert next_fullscreen['probe']['videoFit'] == 'NATURAL'
        assert abs(next_fullscreen['rate'] - default_rate) < .001
        assert_picture(next_fullscreen, False)
        test.snapshot('next-video-defaults')
        test.record('replacement source starts with default speed and picture', rate=next_fullscreen['rate'])
        test.button('退出全屏')
        test.wait(test.restored_inline)
    except Exception as error:
        test.snapshot('failure')
        test.save(str(error))
        raise
    else:
        test.save()
    finally:
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)


if __name__ == '__main__':
    main()
