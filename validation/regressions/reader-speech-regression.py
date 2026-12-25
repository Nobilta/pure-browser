#!/usr/bin/env python3
"""Offline installed-engine synthesis, real media keys, background/privacy and reader layout.

Requires qa-server.py and an installed English offline TTS voice. Chinese automatic-voice
selection is also checked; Chinese synthesis is explicitly skipped if the selected engine
has no installed offline Chinese voice. The headless emulator cannot establish audible
quality; this checks synthesis/playback state and system routing.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import time
import re

spec = importlib.util.spec_from_file_location('ux', Path(__file__).parents[1] / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)


def restore_setting(ux, key, value, scope='system'):
    if value in (None, '', 'null'):
        ux.adb('shell', 'settings', 'delete', scope, key)
    else:
        ux.adb('shell', 'settings', 'put', scope, key, value)


def cleanup_run(ux, package, output, state, reverse_created=False):
    """Restore evidence, engines, locale, network, display, mode and reverse independently."""
    def restore_locale():
        command = ['shell', 'cmd', 'locale', 'set-app-locales', package]
        if state['original_locale']:
            command += ['--locales', state['original_locale']]
        ux.adb(*command)

    steps = [
        ('ui-dump', lambda: (output / 'last-screen.xml').write_text(ux.nodes()[1], encoding='utf-8')),
        ('screenshot', lambda: (output / 'last-screen.png').write_bytes(
            subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20))),
    ]
    for engine in state['disabled_engines']:
        steps.append(('engine:' + engine, lambda engine=engine: ux.adb('shell', 'pm', 'enable', '--user', '0', engine)))
    steps.extend([
        ('locale', restore_locale),
        ('airplane', lambda: ux.adb('shell', 'cmd', 'connectivity', 'airplane-mode',
                                   'enable' if state['airplane'] == '1' else 'disable')),
        ('wifi', lambda: ux.adb('shell', 'svc', 'wifi', 'enable' if state['wifi'] == '1' else 'disable')),
        ('mobile', lambda: ux.adb('shell', 'svc', 'data', 'enable' if state['mobile'] == '1' else 'disable')),
        ('leave-private', lambda: ux.restore_normal_session(package)),
        ('wake-keyguard', lambda: (ux.adb('shell', 'input', 'keyevent', '224'),
                                  ux.adb('shell', 'wm', 'dismiss-keyguard'))),
        ('font-scale', lambda: restore_setting(ux, 'font_scale', state['font'])),
        ('wm-size', lambda: ux.adb('shell', 'wm', 'size', state['overrides']['size'])),
        ('wm-density', lambda: ux.adb('shell', 'wm', 'density', state['overrides']['density'])),
        ('force-stop', lambda: ux.adb('shell', 'am', 'force-stop', package)),
    ])
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8875')))
    cleanup_errors = ux.run_cleanup(steps)

    unconfirmed = []
    for key, scope, expected in (('font_scale', 'system', state['font']),
                                 ('airplane_mode_on', 'global', state['airplane']),
                                 ('wifi_on', 'global', state['wifi']),
                                 ('mobile_data', 'global', state['mobile'])):
        try:
            observed = ux.adb('shell', 'settings', 'get', scope, key).strip()
            if observed != expected and not (expected in ('', 'null') and observed in ('', 'null')):
                unconfirmed.append(key)
        except Exception:
            unconfirmed.append(key)
    if any(item['step'] == 'leave-private' for item in cleanup_errors):
        unconfirmed.append('normal-mode')
    if reverse_created:
        try:
            if ux.reverse_mapped(8875):
                unconfirmed.append('reverse tcp:8875')
        except Exception:
            unconfirmed.append('reverse tcp:8875')
    return cleanup_errors, unconfirmed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--smoke', action='store_true', help='Verify webpage/reader playback handoff and mini controls only')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    labels = ux.resource_strings('values')
    checks, skipped = [], []
    apk = ux.adb('shell', 'pm', 'path', args.package).partition(':')[2].strip()
    report = {'passed': False, 'apk': ux.adb('shell', 'sha256sum', apk).split()[0], 'checks': checks, 'skipped': skipped,
              'engine': ux.adb('shell', 'cmd', 'package', 'query-services', '--brief', '-a', 'android.intent.action.TTS_SERVICE')}
    wifi = ux.adb('shell', 'settings', 'get', 'global', 'wifi_on').strip()
    font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale').strip()
    overrides = {}
    for setting in ('size', 'density'):
        match = re.search(r'Override .*?: (\S+)', ux.adb('shell', 'wm', setting))
        overrides[setting] = match[1] if match else 'reset'
    airplane = ux.adb('shell', 'settings', 'get', 'global', 'airplane_mode_on').strip()
    mobile = ux.adb('shell', 'settings', 'get', 'global', 'mobile_data').strip()
    original_locale = ux.adb('shell', 'cmd', 'locale', 'get-app-locales', args.package).split('[')[1].split(']')[0]
    disabled_engines = []
    def snapshot(name):
        time.sleep(1)
        ux.snapshot(args.output / name)
    def record(message):
        checks.append(message); print('PASS', message, flush=True)
    def skip(message):
        skipped.append(message); print('SKIP', message, flush=True)
    def text(key): return labels[key]
    def tap(key):
        if key == 'speech_voice':
            ux.tap_node(reach(key))
            return
        if key != 'speech_play':
            ux.tap(text(key), timeout=12)
            return
        # The panel appears before the installed engine finishes binding. Play and
        # voice selection correctly stay disabled until the voice list is ready.
        deadline = time.monotonic() + 12
        while True:
            root, _ = ux.nodes()
            button = next((n for n in root.iter('node')
                           if n.get('clickable') == 'true' and n.get('enabled') == 'true'
                           and ux.match(n, text(key)) is not None), None)
            if button is not None:
                ux.tap_node(button)
                return
            assert time.monotonic() < deadline, 'Reader control did not become enabled: ' + key
            time.sleep(.2)
    def back(): ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.5)
    def session(expected):
        for _ in range(35):
            dump = ux.adb('shell', 'dumpsys', 'media_session')
            if ('package=' + args.package) in dump and ('state=' + expected) in dump:
                return dump
            time.sleep(.2)
        raise AssertionError('Media state not reached: ' + expected + '\n' + dump)
    def key(value): ux.adb('shell', 'cmd', 'media_session', 'dispatch', value); time.sleep(.5)
    def paragraph():
        root, _ = ux.nodes()
        return next(n.get('text') for n in root.iter('node') if n.get('text', '').startswith(('Paragraph ', '第 ')))
    def start_article(extra='', reader=True):
        ux.launch('http://127.0.0.1:8875/reader-fixture.html?' + extra)
        ux.expect('Reader fixture', timeout=20)
        if reader:
            ux.menu_item(text('reader_mode')); tap('speech_title')
        else:
            ux.menu_item(text('menu_more_tools')); tap('speech_read_page')
        ux.expect(text('speech_voice'), timeout=15)
    def online():
        ux.adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'disable')
        ux.adb('shell', 'svc', 'wifi', 'enable'); ux.adb('shell', 'svc', 'data', 'enable')
    def reach(key):
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            root, _ = ux.nodes()
            node = ux.match(root, text(key))
            if node is not None:
                parents = {child: parent for parent in root.iter() for child in parent}
                target = node
                while target.get('clickable') != 'true' and target in parents:
                    target = parents[target]
                if target.get('clickable') != 'true': target = node
                # Accessibility may expose a sliver of a clipped label while its row's
                # center is below the LazyColumn. Scroll the whole action into view
                # before injecting a touch; a visible fragment is not a tap target.
                left, top, right, bottom = ux.bounds(target)
                clipped = False
                ancestor = parents.get(target)
                while ancestor is not None:
                    if ancestor.get('scrollable') == 'true':
                        x1, y1, x2, y2 = ux.bounds(ancestor)
                        clipped = left < x1 or top < y1 or right > x2 or bottom > y2
                        if clipped:
                            ux.swipe(root, top < y1)
                            break
                    ancestor = parents.get(ancestor)
                if clipped: continue
                if target.get('enabled') == 'true': return target
                time.sleep(.2)
            else:
                ux.swipe(root, False)
        raise AssertionError('Unreachable control: ' + text(key))
    def search(query):
        tap('speech_find_voice')
        ux.adb('shell', 'input', 'text', query)
    def choose_offline_voice():
        tap('speech_voice'); search('en-US'); back()  # Hide IME, keep the filtered picker.
        root, _ = ux.nodes()
        option = next(n for n in root.iter('node') if n.get('clickable') == 'true'
                      and ux.match(n, text('speech_offline')) is not None)
        title = next(n.get('text') for n in option.iter('node') if ' · Voice ' in n.get('text', ''))
        ux.tap_node(option)
        ux.expect(text('speech_play'))
        assert title in ux.nodes()[1]
        return title
    def continuous_rate():
        slider = reach('speech_rate_title')
        x1, y1, x2, y2 = ux.bounds(slider)
        prefix, _, suffix = text('speech_rate').partition('%1$s')
        pattern = re.compile(re.escape(prefix) + r'([0-9]+(?:[.,][0-9]+)?)' + re.escape(suffix))
        def shown_rate():
            root, _ = ux.nodes()
            matches = [pattern.fullmatch(n.get('text', '')) for n in root.iter('node')]
            return next((float(match[1].replace(',', '.')) for match in matches if match), None)
        previous = shown_rate()
        assert previous is not None, 'Visible speech rate label is missing'
        fraction = .61 if 1 <= previous <= 1.2 else .41
        ux.adb('shell', 'input', 'tap', str(int(x1 + (x2 - x1) * fraction)), str((y1 + y2) // 2))
        deadline = time.monotonic() + 5
        while True:
            value = shown_rate()
            if value is not None and value != previous and .5 < value < 2 and abs(value * 4 - round(value * 4)) > .01:
                break
            assert time.monotonic() < deadline, 'Speech slider still quantizes to 0.25 steps: ' + str(value)
            time.sleep(.2)
        report['continuousRate'] = value
        tap('speech_play'); session('PLAYING'); tap('speech_pause')
        reach('speech_rate_title')
        assert shown_rate() == value, 'The committed continuous speech rate changed during playback'
        snapshot('speed')
        record('speech rate commits a continuous non-quarter-step value: ' + str(value))
    def chinese_automatic_voice():
        for language, name in (('', 'missing-lang'), ('en', 'incorrect-lang')):
            start_article('content=zh&lang=' + language, reader=False)
            tap('speech_voice'); search('zh'); back()
            root, _ = ux.nodes()
            offline = any(n.get('clickable') == 'true' and ux.match(n, text('speech_offline')) is not None
                          for n in root.iter('node'))
            snapshot('chinese-' + name + '-voices')
            tap('cd_clear'); tap('speech_auto_voice')
            ux.expect(text('speech_play'))
            ux.expect(text('speech_choose_language'), present=False)
            if offline:
                ux.expect(text('speech_no_offline_voice'), present=False)
                root, _ = ux.nodes()
                assert any('Chinese' in n.get('text', '') and text('speech_offline') in n.get('text', '')
                           for n in root.iter('node')), 'Automatic voice must be offline Chinese'
                tap('speech_play'); session('PLAYING'); time.sleep(2); session('PLAYING')
                snapshot('chinese-' + name + '-playing')
                tap('speech_pause')
                record('Chinese prose with ' + name + ' automatically selects and plays an installed offline Chinese voice')
            else:
                ux.expect(text('speech_no_offline_voice'))
                root, _ = ux.nodes()
                assert not any(n.get('clickable') == 'true' and n.get('enabled') == 'true'
                               and ux.match(n, text('speech_play')) is not None for n in root.iter('node'))
                snapshot('chinese-' + name + '-no-offline-voice')
                record('Chinese prose with ' + name + ' is recognized without falling back to English or an online voice')
                skip('Chinese synthesis with ' + name + ': selected engine has no installed offline Chinese voice')
            tap('speech_stop')
    reverse_created = False
    try:
        reverse_created = ux.acquire_reverse(8875)
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', 'en')
        start_article(reader=False)
        tap('speech_play'); session('PLAYING')
        back()
        ux.expect(text('speech_playing')); ux.expect(text('cd_menu'))
        snapshot('webpage-mini')
        ux.tap('reader_speech_open'); ux.expect(text('speech_voice'))
        back(); ux.menu_item(text('reader_mode'))
        session('PLAYING'); snapshot('reader-highlight')
        back(); session('PLAYING')
        ux.expect(text('cd_menu')); ux.expect(text('speech_playing'))
        snapshot('after-reader-exit')
        tap('speech_pause'); session('PAUSED')
        ux.tap('reader_speech_open'); ux.expect(text('speech_voice'))
        record('webpage speech, collapsed controls and exiting reader retain one playback session')
        snapshot('ready')
        if args.smoke:
            back(); tap('ui_edit_address')
            ux.expect(text('ui_address_field')); ux.expect('reader_speech_open', present=False)
            root, _ = ux.nodes()
            assert any(n.get('editable') == 'true' and n.get('focused') == 'true'
                       and n.get('text', '').startswith('http://127.0.0.1:8875/reader-fixture.html')
                       for n in root.iter('node')), 'Current page address must be focused for editing'
            snapshot('address-keyboard')
            back()
            if ux.match(ux.nodes()[0], 'reader_speech_open') is None: back()
            ux.expect('reader_speech_open')
            record('address editing and its real keyboard hide the mini controls; Back restores them')
            ux.menu_item(text('browser_fullscreen'))
            ux.expect('reader_speech_open')
            snapshot('fullscreen-mini')
            tap('speech_stop')
            ux.expect('reader_speech_open', present=False)
            assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
            snapshot('after-mini-stop')
            tap('browser_fullscreen_exit')
            record('mini Stop removes controls and the media session, including fullscreen')
            report['passed'] = True
            return
        for option in ('speech_voice', 'speech_engine'):
            tap(option)
            back()
            ux.expect(text('speech_play'))
            ux.expect(text('speech_voice'))
        record('voice and engine picker system Back returns to playback controls')
        root, _ = ux.nodes()
        assert any('Offline voice' in n.get('text', '') or '离线音色' in n.get('text', '') or '離線音色' in n.get('text', '') for n in root.iter('node')), 'Install an English offline voice before running this suite'
        ux.adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'enable')
        ux.adb('shell', 'svc', 'wifi', 'disable'); ux.adb('shell', 'svc', 'data', 'disable')
        time.sleep(1)
        connectivity = ux.adb('shell', 'dumpsys', 'connectivity')
        (args.output / 'offline-connectivity.txt').write_text(connectivity, encoding='utf-8')
        assert 'Active default network: none' in connectivity, 'Device still has a network route'
        tap('speech_play'); session('PLAYING'); time.sleep(3)
        dump = session('PLAYING')
        assert 'Media button session is ' + args.package in dump, dump
        record('installed offline voice synthesized and played without an active network; browser owns media keys')
        key('pause'); session('PAUSED'); ux.expect(text('speech_play'))
        old = paragraph(); key('next'); new = paragraph(); assert old != new
        key('previous'); assert paragraph() == old
        record('real system media keys pause and skip by paragraph')
        # Radio configuration changes may recreate the source window. Verify background
        # playback on a fresh document after restoring connectivity, separately from offline synthesis.
        online(); time.sleep(2)
        start_article('phase=background'); tap('speech_play'); session('PLAYING')
        ux.adb('shell', 'input', 'keyevent', '3'); time.sleep(2); session('PLAYING')
        ux.adb('shell', 'input', 'keyevent', '223'); time.sleep(3); session('PLAYING')
        key('pause'); session('PAUSED')
        key('play'); session('PLAYING')
        ux.adb('shell', 'input', 'keyevent', '224'); ux.adb('shell', 'wm', 'dismiss-keyguard')
        ux.launch(); key('pause'); session('PAUSED')
        snapshot('paused-after-background')
        record('background and screen-off playback continue; lockscreen media transport pauses and resumes')
        online()
        continuous_rate()
        # Text and the media session belong to the loaded source document.
        ux.launch('http://127.0.0.1:8875/browser-ux.html')
        assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
        record('navigation releases the article media session')
        start_article('phase=tab', reader=False); tap('speech_play'); session('PLAYING'); back()
        prefix, _, suffix = text('tabs_count').partition('%1$d')
        root, _ = ux.nodes()
        tabs = next(n for n in root.iter('node') if n.get('content-desc', '').startswith(prefix)
                    and n.get('content-desc', '').endswith(suffix))
        parents = {child: parent for parent in root.iter() for child in parent}
        while tabs.get('clickable') != 'true': tabs = parents[tabs]
        ux.tap_node(tabs); tap('tabs_new')
        assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
        ux.expect('reader_speech_open', present=False)
        record('opening a new foreground tab clears the old article and its mini controls')
        start_article('phase=mini-stop', reader=False); tap('speech_play'); session('PLAYING'); back()
        tap('speech_stop'); ux.expect('reader_speech_open', present=False)
        assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
        record('mini Stop clears playback without requiring the reader or control panel')
        start_article('lang=')
        ux.expect(text('speech_choose_language')); snapshot('unknown-language')
        record('missing article language asks for a voice instead of guessing from device region')
        tap('speech_voice'); search('__pure_no_voice__')
        ux.expect(text('library_no_results'))
        root, _ = ux.nodes()
        assert ux.match(root, text('speech_install_voices')) is None
        assert ux.match(root, text('speech_auto_voice')) is None
        snapshot('voice-no-match-keyboard')
        tap('cd_clear')
        ux.expect(text('speech_auto_voice'))
        ux.expect(text('library_no_results'), present=False)
        back(); back()  # IME, then picker.
        selected_voice = choose_offline_voice()
        ux.tap_node(reach('speech_engine'))
        ux.tap_node(reach('speech_system_settings'))
        # The real system activity must open before Back refreshes the installed voices.
        assert 'com.android.settings' in ux.adb('shell', 'dumpsys', 'activity', 'activities').split('mResumedActivity:')[-1]
        back(); back()  # System settings, then engine picker.
        reach('speech_voice')
        assert selected_voice in ux.nodes()[1]
        ux.expect(text('speech_choose_language'), present=False)
        # Return to the controls at the top, without leaving the article.
        for _ in range(10):
            root, _ = ux.nodes()
            if ux.match(root, text('speech_play')) is not None: break
            ux.swipe(root, True)
        tap('speech_play'); session('PLAYING')
        snapshot('manual-voice-after-settings')
        record('system settings preserve an unknown-language article voice and allow playback')
        tap('speech_stop')
        ux.expect(text('speech_voice'), present=False)
        ux.expect(text('speech_title'))
        assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
        tap('speech_title'); ux.expect(text('speech_choose_language'))
        record('Stop releases playback and returns to the article; Read aloud starts a new session')
        back(); back()
        chinese_automatic_voice()
        ux.menu_item(text('menu_incognito_short'))
        start_article(); tap('speech_play'); dump = session('PLAYING')
        assert 'description=Reader fixture' not in dump
        assert 'description=Pure' in dump
        snapshot('private')
        back(); back(); ux.menu_item(text('menu_incognito_exit_short'))
        assert 'package=' + args.package not in ux.adb('shell', 'dumpsys', 'media_session')
        record('private playback hides article metadata and stops when leaving the private session')
        ux.adb('shell', 'wm', 'density', '320'); ux.adb('shell', 'wm', 'size', '640x1600')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2'); time.sleep(1)
        start_article('phase=large', reader=False)
        back(); snapshot('large-mini'); ux.tap('reader_speech_open')
        snapshot('large')
        for _ in range(8):
            root, _ = ux.nodes()
            if ux.match(root, text('speech_voice')) is not None: break
            ux.swipe(root, False)
        tap('speech_voice')
        ux.expect(text('speech_find_voice'))
        snapshot('large-voice-picker')
        back()
        ux.expect(text('speech_voice'))
        record('voice picker opens at the search field; Back preserves the playback panel scroll position')
        ux.tap_node(reach('speech_engine'))
        for _ in range(8):
            root, _ = ux.nodes()
            if ux.match(root, text('speech_system_settings')) is not None: break
            ux.swipe(root, False)
        assert ux.match(ux.nodes()[0], text('speech_system_settings')) is not None
        back()
        snapshot('large-controls')
        record('320dp and 200 percent text keep settings and playback controls reachable')
        # Cold-start after changing app language so the WebView accessibility tree belongs
        # to the new configuration, then inspect both ordinary and 200% UI with the keyboard.
        for locale, folder in [('en','values'),('zh-CN','values-zh'),('zh-Hant','values-b+zh+Hant')]:
            labels = ux.resource_strings(folder)
            for scale in ('1', '2'):
                ux.adb('shell', 'am', 'force-stop', args.package)
                ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', locale)
                ux.adb('shell', 'settings', 'put', 'system', 'font_scale', scale)
                start_article('phase=' + locale + scale)
                snapshot(locale + '-' + scale + '-controls')
                ux.tap_node(reach('speech_voice'))
                ux.expect(text('speech_find_voice')); snapshot(locale + '-' + scale + '-voices')
                search('__pure_no_voice__'); ux.expect(text('library_no_results'))
                snapshot(locale + '-' + scale + '-search-keyboard')
                tap('cd_clear'); ux.expect(text('speech_auto_voice'))
                back(); back()
                ux.tap_node(reach('speech_engine'))
                reach('speech_system_settings')
                back()
                record(locale + ' at ' + scale + 'x: voice search, clear and settings remain reachable')
        # Disable only the installed test-device engines, then restore them in finally.
        labels = ux.resource_strings('values')
        ux.adb('shell', 'am', 'force-stop', args.package)
        ux.adb('shell', 'cmd', 'locale', 'set-app-locales', args.package, '--locales', 'en')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '1')
        ux.adb('shell', 'wm', 'size', 'reset'); ux.adb('shell', 'wm', 'density', 'reset')
        for engine in sorted(set(re.findall(r'^\s+([\w.]+)/[\w.$]+\s*$', report['engine'], re.M))):
            ux.adb('shell', 'pm', 'disable-user', '--user', '0', engine)
            disabled_engines.append(engine)
        assert disabled_engines, 'No test engine found to exercise the unavailable state'
        start_article('phase=no-engine')
        ux.expect(text('speech_engine_unavailable'))
        root, _ = ux.nodes()
        for absent in ('speech_no_offline_voice','speech_choose_language','speech_install_voices'):
            assert ux.match(root, text(absent)) is None
        ux.tap_node(reach('speech_system_settings'))
        back(); snapshot('no-engine')
        record('missing engine shows one actionable error and no unavailable voice-install action')
        report['passed'] = True
    except Exception as error:
        report['error'] = repr(error)
        try:
            snapshot('failure')
        except Exception as snapshot_error:
            print('FAILURE SNAPSHOT FAILED:', repr(snapshot_error), flush=True)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        state = {'disabled_engines': list(disabled_engines), 'original_locale': original_locale,
                 'airplane': airplane, 'wifi': wifi, 'mobile': mobile, 'font': font, 'overrides': overrides}
        cleanup_errors, unconfirmed = cleanup_run(ux, args.package, args.output, state, reverse_created)
        report['cleanupErrors'] = cleanup_errors
        report['unconfirmed'] = unconfirmed
        report['passed'] = not primary and not cleanup_errors and not unconfirmed
        try:
            (args.output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        except Exception as write_error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Reader-speech cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))
    print('PASS reader speech', flush=True)


if __name__ == '__main__': main()
