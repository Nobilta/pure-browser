#!/usr/bin/env python3
"""Real WebView playback, lifecycle policy, PiP and Android MediaSession controls."""
import argparse, importlib.util, json, subprocess, sys, time, urllib.request
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('ux',ROOT / 'tools/emulator-ux.py');ux=importlib.util.module_from_spec(spec);spec.loader.exec_module(ux)


def background_toggle_row(root):
    """Find the visible background_playback switch row in any app locale, never via a fixed literal."""
    labels = sorted(ux.resource_labels('background_playback'))
    candidates = [n for n in root.iter('node')
                  if n.get('checkable') == 'true' and ux.visible(n)
                  and any(ux.match(n, label) is not None for label in labels)]
    if not candidates:
        # Compose can merge or nest the label below a checkable row; climb from the label node.
        parent_of = {child: parent for parent in root.iter() for child in parent}
        label_node = next((n for n in root.iter('node') if ux.visible(n) and (
            (n.get('text') or '') in labels or (n.get('content-desc') or '') in labels)), None)
        node = label_node
        while node is not None and node.get('checkable') != 'true':
            node = parent_of.get(node)
        if node is not None and ux.visible(node):
            return node
        raise AssertionError('background_playback toggle row missing: ' + repr([
            (n.get('text'), n.get('content-desc'), n.get('checkable')) for n in root.iter('node') if ux.visible(n)
        ][:60]))
    return min(candidates, key=lambda n: len(list(n.iter('node'))))


def read_background(ux_module, open_settings=None):
    (open_settings or (lambda: ux_module.open_settings('媒体播放')))()
    root, _ = ux_module.nodes()
    row = background_toggle_row(root)
    return row.get('checked') == 'true'


def set_background(ux_module, value, *, already_open=False, timeout=6):
    """Set and re-read the background_playback switch; raise AssertionError, never StopIteration."""
    if not already_open:
        ux_module.open_settings('媒体播放')
    for _ in range(3):
        root, _ = ux_module.nodes()
        row = background_toggle_row(root)
        if row.get('checked') == str(value).lower():
            return True
        ux_module.tap_node(row)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            root, _ = ux_module.nodes()
            try:
                current = background_toggle_row(root).get('checked') == 'true'
            except AssertionError:
                time.sleep(.1)
                continue
            if current == value:
                return True
            time.sleep(.1)
    raise AssertionError('background_playback did not reach ' + repr(value))


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--serial',required=True);p.add_argument('--package',default='com.purebrowser.debug');p.add_argument('--output',type=Path,required=True)
    a=p.parse_args();assert a.serial.startswith('emulator-');ux.ADB=['adb','-s',a.serial];ux.PACKAGE=a.package;a.output.mkdir(parents=True,exist_ok=True)
    key=None;base='http://127.0.0.1:8875/';checks=[]
    result={'passed':False,'checks':checks,'package':a.package}
    reverse_created=False
    original_background=None
    scenario_ok=False
    def wait(condition,since=0):
        deadline=time.monotonic()+15;last=None
        while time.monotonic()<deadline:
            rows=json.load(urllib.request.urlopen(base+'__state?case='+key,timeout=4));last=rows[-1] if rows else None
            if last and last['receivedAt']>since and condition(last):return last
            time.sleep(.3)
        raise AssertionError(last)
    def record(name):
        checks.append(name);print('PASS',name,flush=True)
        (a.output/'result.json').write_text(json.dumps(result,indent=2), encoding="utf-8")
    def set_toggle(value):
        return set_background(ux, value)
    def page():
        nonlocal key
        # A previous fullscreen page can still be reporting while the new visit opens.
        key='system-media-'+str(time.time_ns())
        ux.launch(base+'player-fixture.html?case='+key)
        wait(lambda r: not r['fullscreen'])
        ux.expect('菜单')
    try:
        if not ux.reverse_mapped(8875):
            ux.adb('reverse','--no-rebind','tcp:8875','tcp:8875')
            reverse_created=True
        try:
            ux.adb('shell','am','force-stop',a.package);page()
            original_background=read_background(ux)
            result['originalBackgroundPlayback']=original_background
            set_background(ux, False, already_open=True);page();ux.tap('Play inline')
            wait(lambda r:not r['paused'] and r['currentTime']>0)
            left=time.time();ux.adb('shell','input','keyevent','3');wait(lambda r:r['paused'],left)
            record('Default background policy pauses a playing inline video when Home is pressed')
            ux.launch();page();ux.tap('Play fullscreen')
            wait(lambda r:r['fullscreen'] and r['enhanced'] and not r['paused'])
            left=time.time();ux.adb('shell','input','keyevent','3')
            wait(lambda r:r['paused'],left)
            activity=ux.adb('shell','dumpsys','activity','activities')
            assert not any(a.package in line and 'mode=pinned' in line for line in activity.splitlines())
            record('Home from fullscreen pauses without PiP when background playback is off')
            ux.launch();page();set_toggle(True);page();ux.tap('Play fullscreen')
            # DOM fullscreen can precede the Activity's landscape/control handoff.
            ready=wait(lambda r:r['fullscreen'] and r['enhanced'] and not r['paused']
                       and r['viewport']['width']>r['viewport']['height'])
            wait(lambda r:r['fullscreen'] and r['enhanced'] and not r['paused']
                 and r['viewport']==ready['viewport'] and r['capturedAt']>ready['capturedAt']+300)
            before=time.time();ux.adb('shell','input','keyevent','3')
            deadline=time.monotonic()+15
            while True:
                activity=ux.adb('shell','dumpsys','activity','activities')
                (a.output/'pip-activity.txt').write_text(activity, encoding="utf-8")
                if 'mode=pinned' in activity or 'windowingMode=2' in activity or 'mWindowingMode=2' in activity:break
                assert time.monotonic()<deadline, 'Activity did not enter PiP'
                time.sleep(.3)
            wait(lambda r:not r['paused'] and r['currentTime']>ready['currentTime']+1,before)
            (a.output/'pip.png').write_bytes(subprocess.check_output(ux.ADB+['exec-out','screencap','-p'],timeout=20))
            record('Home from fullscreen enters Android PiP and keeps the existing video playing')
            ux.media_dispatch('pause');wait(lambda r:r['paused'])
            record('Android MediaSession pause reaches the selected WebView video')
            ux.launch();page();set_toggle(True);page();ux.tap('Play inline')
            first=wait(lambda r:not r['paused'] and r['currentTime']>0);left=time.time()
            ux.adb('shell','input','keyevent','3');time.sleep(2)
            after=wait(lambda r:not r['paused'] and r['currentTime']>first['currentTime']+1,left)
            services=ux.adb('shell','dumpsys','activity','services',a.package);(a.output/'services.txt').write_text(services, encoding="utf-8")
            assert 'MediaPlaybackService' in services and 'isForeground=true' in services
            record('Explicit background playback continues with a media foreground service')
            ux.media_dispatch('pause');wait(lambda r:r['paused'])
            record('System pause also stops explicitly enabled background playback')
            scenario_ok=True
            result['background']=after
        except BaseException as error:
            result['error']=repr(error)
            raise
    finally:
        primary_exc = sys.exc_info()[0] is not None
        if primary_exc and 'error' not in result:
            result['error'] = 'Scenario failed before normal completion'
        def restore_background():
            if original_background is not None:
                if primary_exc:
                    ux.adb('shell','am','force-stop',a.package)
                ux.launch()
                set_toggle(original_background)
        def take_screenshot():
            (a.output/'last-screen.png').write_bytes(subprocess.check_output(ux.ADB+['exec-out','screencap','-p'],timeout=20))
        def take_dump():
            root,raw=ux.nodes()
            (a.output/'last-screen.xml').write_text(raw, encoding="utf-8")
        def remove_reverse():
            if reverse_created:
                ux.adb('reverse','--remove','tcp:8875')
        errors = ux.run_cleanup([
            ('restore-background-playback', restore_background),
            ('last-screen-png', take_screenshot),
            ('last-screen-xml', take_dump),
            ('reverse', remove_reverse),
        ])
        result['cleanupErrors']=errors
        result['passed']=scenario_ok and not primary_exc and not errors
        (a.output/'result.json').write_text(json.dumps(result,indent=2), encoding="utf-8")
        if errors:
            print('CLEANUP FAILED:',json.dumps(errors,ensure_ascii=False),flush=True)
            if not primary_exc:
                raise AssertionError('Cleanup failed: '+json.dumps(errors,ensure_ascii=False))
if __name__=='__main__':main()
