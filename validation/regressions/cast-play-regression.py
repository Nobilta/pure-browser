#!/usr/bin/env python3
"""Check cast-list actions and foreground media tabs on the local QA fixture server."""
import argparse
import base64
import importlib.util
import json
from pathlib import Path
import re
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
from tools.fixture_server import reverse_fixture_port


def run(serial):
    assert serial.startswith('emulator-'), 'Use a local test emulator'
    ux.ADB = ['adb', '-s', serial]
    with reverse_fixture_port(ux.adb, 8875):
        check_playback(serial)


def check_playback(serial):
    apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'serial': serial, 'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0],
              'checks': [], 'error': None}

    def record(message):
        result['checks'].append(message)
        print('PASS:', message, flush=True)

    def back():
        ux.adb('shell', 'input', 'keyevent', '4')
        time.sleep(.5)

    def row(fragment):
        values = [n for n in ux.nodes()[0].iter('node') if ux.visible(n)
                  and n.get('checkable') == 'true'
                  and any(fragment in c.get('text', '') for c in n.iter('node'))]
        assert values, 'Missing media row: ' + fragment
        return min(values, key=lambda n: len(list(n.iter('node'))))

    def selected(item):
        return item.get('checked') == 'true' or item.get('selected') == 'true'

    def activate(source, name, *, check_only=False):
        labels = base64.b64encode(json.dumps(sorted(ux.resource_labels(name))).encode()).decode()
        receipt = ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false',
                         '/system/bin', 'com.purebrowser.validation.FastUiDump',
                         'visibleInRow' if check_only else 'tapInRow', ' · ' + source, labels)
        assert ('Row action visible' if check_only else 'Tapped row action') in receipt, receipt

    def cast():
        prefixes = [label.split('%')[0] for label in ux.resource_labels('cast_detected_sources')]
        button = next(n for n in ux.nodes()[0].iter('node') if ux.visible(n)
                      and any(n.get('content-desc', '').startswith(prefix) for prefix in prefixes))
        ux.tap_node(button)
        ux.expect('Choose media to cast')

    def tab_count():
        patterns = [re.compile(re.escape(label).replace('%1\\$d', r'(\d+)'))
                    for label in ux.resource_labels('tabs_count')]
        for node in ux.nodes()[0].iter('node'):
            for key in ('text', 'content-desc'):
                for pattern in patterns:
                    found = pattern.fullmatch(node.get(key, ''))
                    if found:
                        return int(found[1])
        raise AssertionError('Tab count is not visible')

    try:
        ux.launch('http://127.0.0.1:8875/cast-play-fixture.html')
        ux.expect('Cast playback fixture')
        ux.tap('Refresh sources')
        ux.tap('Play primary')
        time.sleep(1)
        cast()
        assert selected(row('sample-default.mp4')), 'Playing source is not selected'
        for source in ('sample-default.mp4', 'player-sample.mp4', 'stream-secondary.m3u8', 'cast-sample.mpd'):
            activate(source, 'cast_play', check_only=True)
            activate(source, 'download_confirm_action', check_only=True)
        assert not any(n.get('text') in {'Copy', '复制', '複製'} for n in ux.nodes()[0].iter('node'))
        record('direct media, HLS and DASH all have Play/Download actions')
        activate('player-sample.mp4', 'download_confirm_action')
        ux.expect('Download file?')
        ux.tap('Cancel')
        assert selected(row('sample-default.mp4')), 'Download changed the cast selection'
        record('download confirmation and cancellation preserve the selected cast source')
        activate('player-sample.mp4', 'cast_play')
        ux.expect('Choose media to cast', present=False)
        ux.menu_item('More tools')
        ux.tap('Developer tools')
        ux.tap('Console')
        field = next(n for n in ux.nodes()[0].iter('node')
                     if ux.visible(n) and n.get('class') == 'android.widget.EditText'
                     and any(c.get('content-desc') in ux.resource_labels('ui_enter_a_javascript_command')
                             for c in n.iter()))
        ux.tap_node(field)
        expression = "JSON.stringify((v=>({url:location.href,video:!!v,ready:v?.readyState,playing:v?.paused===false,ended:v?.ended,time:v?.currentTime,duration:v?.duration}))(document.querySelector('video')))"
        encoded = base64.b64encode(expression.encode()).decode()
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false',
               '/system/bin', 'com.purebrowser.validation.FastUiDump', 'setText', encoded)
        ux.tap('Run')
        deadline = time.monotonic() + 10
        while True:
            text = '\n'.join(n.get('text', '') for n in ux.nodes()[0].iter('node'))
            snapshots = [json.loads(line) for line in text.splitlines() if line.startswith('{"url":')]
            state = snapshots[-1] if snapshots else {}
            # Opening the console can outlast the 30-second fixture. A completed playback
            # proves the action worked too; a merely loaded or paused-at-zero video does not.
            finished = (state.get('ended') and (state.get('duration') or 0) > 0
                        and (state.get('time') or 0) >= state['duration'])
            if (state.get('video') and state.get('ready') in (3, 4) and (state.get('time') or 0) > 0
                    and (state.get('playing') or finished)):
                assert state['url'] == 'http://127.0.0.1:8875/player-sample.mp4?token=second%2Bsource&quality=720'
                break
            assert time.monotonic() < deadline, text
            time.sleep(.3)
        record('Play opens the complete URL in a foreground tab and video playback advances or completes')
        # Close the keyboard and nested tool/menu pages before testing the tab's Back action.
        for _ in range(6):
            if ux.match(ux.nodes()[0], 'Edit address') is not None:
                break
            back()
        ux.expect('Edit address')
        back()
        ux.expect('Cast playback fixture')
        # The existing cast store follows the active tab; returning must rediscover its requests.
        ux.tap('Refresh sources')
        ux.tap('Play primary')
        time.sleep(1)
        cast()
        assert selected(row('sample-default.mp4')), 'Playing source is not selected after returning'
        ux.tap_node(row('stream-secondary.m3u8'))
        assert selected(row('stream-secondary.m3u8')), 'Stream selection stopped working'
        record('Back returns to the original page; explicit cast-row selection still works')
        back()
        for source in ('stream-secondary.m3u8?token=stream', 'cast-sample.mpd?token=dash%2Bsource'):
            ux.tap('Refresh sources')
            ux.tap('Play primary')
            count = tab_count()
            cast()
            activate(source.split('?')[0], 'download_confirm_action')
            ux.expect('Download file?')
            ux.tap('Cancel')
            assert selected(row('sample-default.mp4')), 'Manifest download changed the cast selection'
            activate(source.split('?')[0], 'cast_play')
            ux.expect('Choose media to cast', present=False)
            # Unsupported formats may invoke WebView's normal download callback after navigation.
            root = ux.nodes()[0]
            if ux.match(root, 'Download file?') is not None:
                ux.tap('Cancel')
            assert tab_count() == count + 1, 'Manifest Play did not open a new tab'
            # The browsing address bar shows the page title/host. Inspect the edit value
            # to verify that navigation preserved the complete manifest URL.
            ux.tap('Edit address')
            text = '\n'.join(n.get('text', '') for n in ux.nodes()[0].iter('node'))
            assert source in text, 'Manifest URL lost its query: ' + text
            for _ in range(3):
                if ux.match(ux.nodes()[0], 'Edit address') is not None:
                    break
                back()
            ux.expect('Edit address')
            back()
            ux.expect('Cast playback fixture')
            assert tab_count() == count, 'Back did not close the media child tab'
            record(source.split('?')[0] + ': Download opens confirmation; Play opens the full URL in a new tab; Back returns')
    except Exception as error:
        result['error'] = str(error)
        raise
    finally:
        output = ROOT / 'results/cast-play.json'
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    run(parser.parse_args().serial)
