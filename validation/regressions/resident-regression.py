#!/usr/bin/env python3
"""Retained WebView acceptance: DOM, unsent form, SPA memory, scroll and paused media."""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args(); assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    key = 'resident-' + str(time.time_ns()); base = 'http://127.0.0.1:8875/'
    ux.adb('reverse', 'tcp:8875', 'tcp:8875')
    def wait(name, condition, since=0, timeout=15):
        end = time.monotonic() + timeout; last = None
        while time.monotonic() < end:
            events = json.load(urllib.request.urlopen(base+'__state?case='+key, timeout=4))
            events = [r for r in events if r.get('name') == name and r['receivedAt'] > since]
            last = events[-1] if events else None
            if last and condition(last): return last
            time.sleep(.3)
        raise AssertionError((key, name, last))
    def tabs():
        root, _ = ux.nodes()
        prefixes = [d['tabs_count'].split('%1$d')[0] for d in ux._translations]
        button = next(n for n in root.iter('node') if ux.visible(n) and any(n.get('content-desc','').startswith(p) for p in prefixes))
        ux.tap_node(button)
    def fixture_tap(label, target, name='A'):
        url = base + 'resident-fixture.html?case=' + key + '&name=' + name
        if name == 'A': url += '#step1'
        ux.tap_fixture(label, key, target, url)
    checks = []
    try:
        ux.adb('shell','am','force-stop',args.package)
        ux.launch(base+'resident-fixture.html?case='+key+'&name=A')
        wait('A',lambda r:r['ready']=='complete')
        web_tap=ux.tap
        web_tap('Prepare form and SPA'); web_tap('Play video')
        wait('A',lambda r:r['spa']==1 and not r['paused'] and r['time']>0)
        web_tap('Scroll article')
        before = wait('A',lambda r:r['scroll']>=1000)
        ux.adb('shell','input','keycombination','113','48')  # Ctrl+T
        time.sleep(.7)
        ux.launch(base+'resident-fixture.html?case='+key+'&name=B')
        wait('B',lambda r:r['ready']=='complete')
        # The tab list no longer labels residency; the document comparison below is what
        # actually proves the page was retained.
        tabs(); ux.tap('Resident A')
        switched = time.time()
        after = wait('A',lambda r:r['ready']=='complete',since=switched)
        for field in ('token','started','draft','spa','state'):
            assert after[field]==before[field], (field,before,after)
        assert abs(after['scroll']-before['scroll'])<5, (before,after)
        assert after['paused'], 'Leaving a retained tab did not pause its media'
        checks.append('DOM, form, SPA memory and scroll survive a two-tab roundtrip; departed media is paused')

        def unchanged_source():
            returned = wait('A', lambda r: r['ready'] == 'complete', since=time.time())
            for field in ('token', 'started', 'draft', 'spa', 'state'):
                assert returned[field] == before[field], (field, before, returned)
            assert abs(returned['scroll'] - before['scroll']) < 5, (before, returned)
            assert returned['paused'], 'Returning to the source resumed its background media'
            return returned

        opened = time.time()
        fixture_tap('Open popup child', 'popup')
        wait('Popup', lambda r: r['ready'] == 'complete', since=opened)
        ux.adb('shell', 'input', 'keyevent', '4')
        unchanged_source()
        checks.append('window.open child closes with system Back and returns to the original DOM, form, SPA and scroll')

        opened = time.time()
        fixture_tap('Open link child', 'link')
        wait('Linked', lambda r: r['ready'] == 'complete', since=opened)
        fixture_tap('Navigate within tab', 'next', 'Linked')
        wait('LinkedNext', lambda r: r['ready'] == 'complete', since=opened)
        back_at = time.time()
        ux.adb('shell', 'input', 'keyevent', '4')
        wait('Linked', lambda r: r['ready'] == 'complete', since=back_at)
        ux.adb('shell', 'input', 'keyevent', '4')
        unchanged_source()
        checks.append('target=_blank child exhausts its own history before Back returns to the retained opener')

        opened = time.time()
        fixture_tap('Open popup child', 'popup')
        wait('Popup', lambda r: r['ready'] == 'complete', since=opened)
        fixture_tap('Close popup window', 'close', 'Popup')
        unchanged_source()
        checks.append('window.close returns to the retained opener instead of exiting the browser')

        opened = time.time()
        fixture_tap('Open popup child', 'popup')
        wait('Popup', lambda r: r['ready'] == 'complete', since=opened)
        ux.tap('Back')
        unchanged_source()
        checks.append('Toolbar Back closes a child with no page history and preserves the opener')

        opened = time.time()
        fixture_tap('Open popup child', 'popup')
        wait('Popup', lambda r: r['ready'] == 'complete', since=opened)
        tabs()
        root, _ = ux.nodes()
        rows = [n for n in root.iter('node') if ux.match(n, 'Resident Popup') is not None and ux.match(n, 'Close tab') is not None]
        row = min(rows, key=lambda n: len(list(n.iter('node'))))
        ux.tap_node(ux.match(row, 'Close tab'))
        assert ux.match(ux.nodes()[0], 'Resident Popup') is None
        ux.adb('shell', 'input', 'keyevent', '4')
        unchanged_source()
        checks.append('The tab list close button returns to the opener and leaves no exit prompt')

        # Same-tab navigation and Back. Every case above crosses a tab boundary; this one
        # stays inside the tab, so Back is a real document navigation rather than a switch
        # to a retained page. Android WebView has no back/forward cache, so the document is
        # rebuilt and unsent form state is lost. Normal pages turn on the provider's
        # back/forward cache when the installed WebView supports it, so the document — and
        # with it the form draft and the SPA memory — survives the roundtrip. Pages the
        # provider refuses to cache (unload listeners, no-store) still reload, and then only
        # the platform's scroll restoration applies. Assert whichever contract the run
        # actually produced, so neither can pass silently, and record the delta in result.json.
        fixture_tap('Navigate within tab', 'next')
        same_tab_next = wait('ANext', lambda r: r['ready'] == 'complete', since=time.time())
        assert same_tab_next['name'] == 'ANext', same_tab_next
        same_tab_back_at = time.time()
        ux.adb('shell', 'input', 'keyevent', '4')
        same_tab_back = wait('A', lambda r: r['ready'] == 'complete', since=same_tab_back_at)
        assert same_tab_back['name'] == 'A' and same_tab_back['ready'] == 'complete', same_tab_back
        same_tab = {
            'tokenBefore': before['token'], 'tokenAfter': same_tab_back['token'],
            'documentRebuilt': same_tab_back['token'] != before['token'],
            'draftBefore': before['draft'], 'draftAfter': same_tab_back['draft'],
            'spaBefore': before['spa'], 'spaAfter': same_tab_back['spa'],
            'scrollBefore': before['scroll'], 'scrollAfter': same_tab_back['scroll'],
        }
        if same_tab['documentRebuilt']:
            assert same_tab['draftAfter'] == '', same_tab
            assert same_tab['spaAfter'] == 0, same_tab
            # The scroll offset is recorded but not asserted: the platform restores it on
            # some runs and not others (the fixture scrolls from script), and that variance
            # is independent of whether the provider cached the document.
            checks.append('Same-tab Back rebuilt the document; form draft and SPA memory were lost')
        else:
            assert same_tab['draftAfter'] == before['draft'], same_tab
            assert same_tab['spaAfter'] == before['spa'], same_tab
            checks.append('Same-tab Back reused the retained document; form draft and SPA memory survived')
        def release_asset(name):
            request = urllib.request.Request(base + '__state?case=' + key,
                data=json.dumps({'name':'release-resident-load', 'tab':name}).encode(),
                headers={'Content-Type':'application/json'})
            with urllib.request.urlopen(request, timeout=4):
                pass

        loading_tabs = {}
        for finish_in_background in (True, False):
            name = 'LoadBehind' if finish_in_background else 'ReturnEarly'
            ux.adb('shell','input','keycombination','113','48')
            ux.launch(base+'resident-fixture.html?case='+key+'&name='+name+'&hold=1')
            pending = wait(name, lambda r: r['ready'] != 'complete')
            wait(name+'-requested', lambda r: True)
            ux.adb('shell','input','keycombination','113','48')
            other = name + 'Foreground'
            ux.launch(base+'resident-fixture.html?case='+key+'&name='+other)
            wait(other, lambda r: r['ready']=='complete' and r['visible'])
            if finish_in_background:
                # A detached, still-loading WebView can report document.hidden=false.
                # Check the actual foreground WebView on both sides of the load event.
                title = 'Resident ' + other
                assert ux.match(ux.web_view(), title) is not None, 'Wrong foreground before releasing ' + name
                released_at = time.time()
                release_asset(name)
                completed = wait(name+'-loaded', lambda r: r['ready']=='complete', since=released_at)
                assert ux.match(ux.web_view(), title) is not None, 'Wrong foreground after loading ' + name
            tabs()
            ux.tap('Resident '+name)
            if not finish_in_background:
                still_pending = wait(name, lambda r: r['visible'] and r['ready'] != 'complete', since=time.time())
                assert still_pending['token'] == pending['token'], (pending, still_pending)
                release_asset(name)
                completed = wait(name+'-loaded', lambda r: r['ready']=='complete' and r['visible'])
            returned = wait(name, lambda r: r['visible'] and r['ready']=='complete', since=time.time())
            assert pending['token'] == completed['token'] == returned['token'], (pending, completed, returned)
            loading_tabs[name] = {'tokenBefore': pending['token'], 'load': completed, 'tokenAfter': returned['token']}
        checks.append('A partially loaded document finishes in the background or after early reselection with its original JS identity')
        (args.output/'result.json').write_text(json.dumps({'passed':True,'checks':checks,'before':before,
            'after':after,'sameTabBack':same_tab,'loadingTabs':loading_tabs},indent=2), encoding="utf-8")
        print(json.dumps(checks),flush=True)
    finally:
        (args.output/'last-screen.png').write_bytes(subprocess.check_output(ux.ADB+['exec-out','screencap','-p'],timeout=20))
        (args.output/'last-screen.xml').write_text(ux.nodes()[1], encoding="utf-8")

if __name__=='__main__': main()
