#!/usr/bin/env python3
"""Device checks for diagnostics, console state and capture/lock lifecycles."""
import argparse
import base64
import importlib.util
import json
from pathlib import Path
import struct
import re
import subprocess
import time
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
from tools.filter_fixture import local_filter_list


def record(message):
    result['checks'].append(message)
    print('PASS:', message, flush=True)


def wait_text(fragment):
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        root, _ = ux.nodes()
        if any(fragment in node.get('text', '') for node in root.iter('node') if ux.visible(node)):
            return
        time.sleep(.2)
    raise AssertionError('Diagnostics text missing: ' + fragment)


def snapshot(name):
    _, png = ux.snapshot(Path(str(stem) + '-' + name).with_suffix(''))
    return struct.unpack('>II', png[16:24])


def labelled_field(node, resource):
    # Compose can expose the label on a semantic child of the editable node.
    return (ux.visible(node) and node.get('class') == 'android.widget.EditText' and
            any(child.get('content-desc') in ux.resource_labels(resource) for child in node.iter()))


def enter(command):
    # `input text` goes through the device shell, which ends the argument at the first
    # metacharacter: a JavaScript command arrived as just "setTimeout". Set the field
    # through the accessibility action instead, then read back what actually landed.
    encoded = base64.b64encode(command.encode()).decode()
    for _ in range(3):
        root, _ = ux.nodes()
        field = next(n for n in root.iter('node') if labelled_field(n, 'ui_enter_a_javascript_command'))
        ux.tap_node(field)
        try:
            ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
                   'com.purebrowser.validation.FastUiDump', 'setText', encoded)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass  # An old ART helper can fail while shutting down after the edit already landed.
        # The clipboard overlay can consume the first focus tap. An already empty,
        # unfocused field does not mean setText('') succeeded or that Paste will land.
        if any(n.get('text') == command and n.get('focused') == 'true' for n in ux.nodes()[0].iter('node')
               if labelled_field(n, 'ui_enter_a_javascript_command')):
            time.sleep(.3)
            return
        time.sleep(.25)
    raise AssertionError('Console field did not accept ' + command)


def back():
    ux.adb('shell', 'input', 'keyevent', '4')
    time.sleep(.5)


def copy_console_entry(fragment):
    root, _ = ux.nodes()
    node = next(node for node in root.iter('node') if ux.visible(node)
                and node.get('class') == 'android.widget.TextView' and fragment in node.get('text', ''))
    expected = node.get('text')
    # A webpage log selects body and its secondary metadata as one entry.
    if fragment == 'pure-audit-hidden':
        parent = {child: owner for owner in root.iter('node') for child in owner}
        owner = parent[node]
        expected = '\n'.join(n.get('text') for n in owner.iter('node') if n.get('text'))
    x1, y1, x2, y2 = ux.bounds(node)
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    ux.adb('shell', 'input', 'swipe', x, y, x, y, '1200')
    # Android's floating text toolbar is a separate accessibility window.
    for label in ('Select all', 'Copy'):
        deadline = time.monotonic() + 20
        while True:
            root, _ = ux.window_nodes()
            action = ux.match(root, label)
            if action is not None:
                break
            assert time.monotonic() < deadline, 'Text selection action missing: ' + label
            time.sleep(.2)
        ux.tap_node(action)
        time.sleep(.3)
    # Dismiss the system clipboard preview outside the bottom input area.
    ux.tap('Console')
    enter('')
    ux.adb('shell', 'input', 'keyevent', '279')  # Paste into the visible console field.
    root, _ = ux.nodes()
    field = next(node for node in root.iter('node') if labelled_field(node, 'ui_enter_a_javascript_command'))
    assert field.get('text') == expected, f'Clipboard mismatch: expected {expected!r}, got {field.get("text")!r}'
    enter('')
    back()


def open_devtools():
    """The row lives inside the menu's More tools page, not the top-level sheet."""
    ux.menu_item('More tools')
    for _ in range(8):
        root, _ = ux.nodes(await_labels=['Developer tools'], timeout_ms=500)
        if ux.match(root, 'Developer tools') is not None:
            ux.tap('Developer tools')
            time.sleep(.5)
            return
        ux.swipe(root, downward=False)
    raise AssertionError('Developer tools row missing from More tools')


def orient(rotation):
    # Settings writes and the display's rotation observer do not complete together.
    # Confirm the actual locked display before UIAutomation connects or opens the IME.
    ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
    ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', rotation)
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        display = ux.adb('shell', 'dumpsys', 'window', 'displays')
        png = subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20)
        width, height = struct.unpack('>II', png[16:24])
        if 'mUserRotationMode=USER_ROTATION_LOCKED' in display and (width > height) == (rotation == '1'):
            return
        time.sleep(.2)
    raise AssertionError('System did not apply requested display rotation: ' + rotation)


def choose_tab(label):
    for _ in range(5):
        root, _ = ux.nodes()
        if ux.match(root, label) is not None:
            ux.tap(label)
            return
        anchor = next(n for n in root.iter('node') if ux.visible(n) and n.get('text') in ('Console', 'Network', 'Elements', 'Storage'))
        left, top, right, bottom = ux.bounds(anchor)
        width = int(ux.adb('shell', 'wm', 'size').split()[-1].split('x')[0])
        ux.adb('shell', 'input', 'swipe', str(width - 30), str((top + bottom) // 2), '30', str((top + bottom) // 2), '300')
    raise AssertionError('Tab inaccessible: ' + label)


def keyboard_filter_check():
    enter('1+1')
    try:
        # This shorter portrait viewport used to clip the filter pills into the log edge.
        ux.adb('shell', 'wm', 'size', '1080x1920')
        time.sleep(.8)
        root, _ = ux.nodes()
        parents = {child: owner for owner in root.iter('node') for child in owner}
        pill = ux.match(root, 'All')
        assert pill is not None, 'Console filters vanished with the keyboard open'
        while pill.get('checkable') != 'true':
            pill = parents[pill]
        _, top, _, bottom = ux.bounds(pill)
        density = int(ux.adb('shell', 'wm', 'density').split()[-1]) / 160
        assert bottom - top >= 48 * density - 2, 'Console filter row was clipped'
        logs = [n for n in root.iter('node') if ux.visible(n) and n.get('text', '').startswith('scroll-check-')]
        assert logs, 'No console messages visible above the keyboard'
        assert all(ux.bounds(n)[1] >= bottom for n in logs), 'Console messages overlap the filter row'
        snapshot('portrait-keyboard-filters')
        record('Portrait keyboard leaves complete filter buttons above a separate console message viewport')
    finally:
        ux.adb('shell', 'wm', 'size', 'reset')
        back()


def compact_layout_checks(search_only=False):
    font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    display = {key: ux.adb('shell', 'wm', key) for key in ('size', 'density')}
    night = re.search(r'Night mode: (\w+)', ux.adb('shell', 'cmd', 'uimode', 'night')).group(1)
    rotation = {key: ux.adb('shell', 'settings', 'get', 'system', key)
                for key in ('accelerometer_rotation', 'user_rotation')}
    try:
        orient('0')
        ux.adb('shell', 'wm', 'size', '960x1600')
        ux.adb('shell', 'wm', 'density', '480')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
        ux.adb('shell', 'cmd', 'uimode', 'night', 'yes')
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html')
        open_devtools()
        snapshot('compact-dark-console')
        # Focusing search used to remove the field when the IME reduced the viewport
        # below the compact-layout threshold, immediately dismissing the keyboard.
        root, _ = ux.nodes()
        controls = next(n for n in root.iter('node') if n.get('scrollable') == 'true'
                        and ux.match(n, 'Developer tools') is not None)
        left, top, right, bottom = ux.bounds(controls)
        x = str((left + right) // 2)
        ux.adb('shell', 'input', 'swipe', x, str(bottom - 24), x, str(top + 24), '450')
        field = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_console_search'))
        ux.tap_node(field)
        time.sleep(.8)
        query = 'console-search-check'
        encoded = base64.b64encode(query.encode()).decode()
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
               'com.purebrowser.validation.FastUiDump', 'setText', encoded)
        root, _ = ux.nodes()
        field = next(n for n in root.iter('node') if labelled_field(n, 'dev_console_search'))
        assert field.get('focused') == 'true' and field.get('text') == query, 'Compact search lost its editor'
        assert 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'), 'Search keyboard disappeared'
        parents = {child: parent for parent in root.iter('node') for child in parent}
        viewport = parents[field]
        while viewport.get('scrollable') != 'true' and viewport in parents:
            viewport = parents[viewport]
        assert ux.bounds(field)[1] >= ux.bounds(viewport)[1] and ux.bounds(field)[3] <= ux.bounds(viewport)[3], \
            'Search editor is clipped by its scroll viewport'
        empty = ux.match(root, 'No console output')
        assert empty is not None and ux.bounds(empty)[1] >= ux.bounds(field)[3], 'Console results overlap search'
        snapshot('compact-dark-search-keyboard')
        back()
        field = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_console_search'))
        assert field.get('text') == query, 'Closing the keyboard lost the search'
        record('320dp at 200% keeps console search focused, editable and visible with the keyboard')
        if search_only:
            return
        choose_tab('Network')
        wait_text('browser-ux.html')
        ux.tap('browser-ux.html', wait_for='Request details')
        ux.expect('Developer tools', present=False)
        snapshot('compact-dark-network-detail')
        ux.tap('Back')
        choose_tab('Elements')
        ux.expect('Start capture and reload')
        snapshot('compact-dark-elements-guide')
        ux.tap('Start capture and reload')
        # The half-height controls can scroll independently from the DOM content.
        wait_text('<html')
        snapshot('compact-dark-dom')
        record('320dp at 200% text in dark mode keeps root content, capture action and one detail header accessible')
        orient('1')
        root, _ = ux.nodes()
        controls = next(n for n in root.iter('node') if n.get('scrollable') == 'true' and ux.match(n, 'Developer tools') is not None)
        left, top, right, bottom = ux.bounds(controls)
        x = str((left + right) // 2)
        ux.adb('shell', 'input', 'swipe', x, str(bottom - 12), x, str(top + 12), '450')
        ux.expect('Inspect element')
        ux.expect('Refresh DOM')
        snapshot('compact-dark-landscape-dom')
        record('Landscape at 200% text keeps DOM actions reachable by scrolling the controls')
    finally:
        for key, value in display.items():
            override = re.search(r'Override \w+: (\S+)', value)
            ux.adb('shell', 'wm', key, override.group(1) if override else 'reset')
        for key, value in {'font_scale': font, **rotation}.items():
            if value == 'null':
                ux.adb('shell', 'settings', 'delete', 'system', key)
            else:
                ux.adb('shell', 'settings', 'put', 'system', key, value)
        ux.adb('shell', 'cmd', 'uimode', 'night', night)


def dom_move_check():
    orient('0')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html?page=dom-move')
    open_devtools()
    ux.tap(ux._translations[0]['dev_enhanced_enable'])
    ux.expect('Stop capture')
    enter("document.body.innerHTML='<section><p id=\"moving-node\">Moved</p></section><article><span>Fixed</span></article>'; 20261128")
    back()
    ux.tap('Run')
    wait_text('\n20261128')
    ux.tap('Elements')
    wait_text('<html')
    ux.tap('Expand body')
    ux.tap('Expand section')
    wait_text('moving-node')
    pid = ux.adb('shell', 'pidof', ux.PACKAGE)
    ux.tap('Console')
    enter("document.querySelector('article').appendChild(document.getElementById('moving-node')); 20261129")
    back()
    ux.tap('Run')
    wait_text('\n20261129')
    ux.tap('Elements')
    ux.tap('Expand article')
    ux.expect('This DOM node is no longer valid. Refresh DOM.')
    root, _ = ux.nodes()
    assert sum('moving-node' in n.get('text', '') for n in root.iter('node')) == 1, 'Moved node rendered twice'
    assert ux.adb('shell', 'pidof', ux.PACKAGE) == pid, 'DOM move restarted the browser'
    snapshot('moved-node')
    record('Moving a live node between cached branches keeps unique rows and reports the stale tree without crashing')
    ux.tap('Refresh DOM')
    wait_text('<html')
    ux.tap('Expand body')
    ux.expect('Expand section', present=False)
    ux.tap('Expand article')
    wait_text('moving-node')
    ux.expect('This DOM node is no longer valid. Refresh DOM.', present=False)
    snapshot('refreshed-node')
    record('Refreshing DOM shows the moved node under its new parent and clears the stale notice')


def source_export_check():
    orient('0')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    base = f'http://127.0.0.1:{args.port}'
    case = 'source-export-' + str(time.time_ns())
    files = []
    ux.launch(base + '/browser-ux.html?page=export-original')
    open_devtools()
    ux.tap(ux._translations[0]['dev_enhanced_enable'])
    ux.expect('Stop capture')

    def picker(name):
        ux.tap('Elements'); ux.tap(ux._translations[0]['dev_source_title'])
        wait_text('export-original')
        ux.tap_resource('dev_more'); ux.tap(ux._translations[0]['dev_source_export'])
        ux.expect('Save')
        ux.tap('Show roots'); ux.tap('Downloads')
        root, _ = ux.nodes()
        field = next(n for n in root.iter('node') if ux.visible(n) and n.get('class') == 'android.widget.EditText')
        ux.tap_node(field)
        encoded = base64.b64encode(name.encode()).decode()
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
               'com.purebrowser.validation.FastUiDump', 'setText', encoded)
        back()  # Close the system keyboard while keeping the save dialog open.
        files.append('/sdcard/Download/' + name)

    try:
        picker(case + '-normal.html')
        ux.tap('Save')
        ux.expect('Exported the current DOM serialization.')
        text = ux.adb('shell', 'cat', files[-1])
        assert 'Pure UX export-original Page' in text and 'URL: ' + base in text
        record('Source export writes the selected document through the system save dialog')

        ux.tap('Console')
        command = ("window.exportGate=setInterval(async()=>{const events=await fetch('/__state?case=" + case +
                   "').then(r=>r.json());if(events.length){clearInterval(window.exportGate);location.href=" +
                   json.dumps(base + '/browser-ux.html?page=export-new&touchProbe=' + case + '-seen') +
                   ";}},200); 'export-gate-ready'")
        enter(command); back(); ux.tap('Run'); wait_text('export-gate-ready')
        picker(case + '-stale.html')
        with urlopen(Request(base + '/__state?case=' + case, data=b'{}',
                             headers={'Content-Type': 'application/json'}), timeout=5):
            pass
        deadline = time.monotonic() + 15
        while True:
            with urlopen(base + '/__state?case=' + case + '-seen', timeout=5) as response:
                if json.load(response): break
            assert time.monotonic() < deadline, 'The page did not navigate while the save dialog was open'
            time.sleep(.2)
        ux.tap('Save')
        ux.expect('Could not export source.')
        assert ux.adb('shell', 'stat', '-c', '%s', files[-1]).strip() == '0'
        snapshot('source-export-stale')
        record('Navigation during the system save dialog fails export without writing the replacement document')
    finally:
        for path in files:
            ux.adb('shell', 'rm', '-f', path)


def lock_lifecycle_checks():
    orient('0')
    ux.adb('shell', 'input', 'keyevent', '224')
    ux.adb('shell', 'wm', 'dismiss-keyguard')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch()
    ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html?page=lock-repro')
    ux.expect('Pure UX lock-repro Page')
    pid = ux.adb('shell', 'pidof', ux.PACKAGE)
    assert pid, 'Browser did not start'
    result['pid'] = pid
    ux.adb('logcat', '-c')

    def close_tools():
        ux.tap('Back')
        ux.expect('More tools')
        back()
        back()
        ux.expect('Menu')

    try:
        for cycle in range(args.lock_cycles):
            capture_mode = cycle % 4
            open_devtools()
            if capture_mode in (1, 2):
                ux.tap(ux._translations[0]['dev_enhanced_enable'])
                ux.expect('Stop capture')
                if capture_mode == 2:
                    ux.tap(ux._translations[0]['dev_enhanced_stop'])
                    ux.expect('Stop capture', present=False)
            if capture_mode == 3:
                enter('1+1')
                back()
            close_tools()
            time.sleep((0, .1, .5)[cycle % 3])
            ux.adb('shell', 'input', 'keyevent', '223')
            time.sleep((.2, 1, 3)[cycle % 3])
            ux.adb('shell', 'input', 'keyevent', '224')
            ux.adb('shell', 'wm', 'dismiss-keyguard')
            time.sleep(.4)
            current = subprocess.run(ux.ADB + ['shell', 'pidof', ux.PACKAGE],
                                     capture_output=True, text=True, encoding="utf-8", timeout=30).stdout.strip()
            assert current == pid, f'Browser process changed: {pid} -> {current}'
            ux.expect('Menu')
            ux.expect('Pure UX lock-repro Page')
            name = ('panel only', 'capture active', 'capture stopped', 'keyboard dismissed')[capture_mode]
            record(f'Lock cycle {cycle + 1}: {name}; same process and page restored')
            if capture_mode == 1:
                open_devtools()
                ux.expect('Stop capture')
                ux.tap(ux._translations[0]['dev_enhanced_stop'])
                close_tools()
        open_devtools()
        ux.tap(ux._translations[0]['dev_enhanced_enable'])
        ux.tap('Elements')
        wait_text('<html')
        ux.tap(ux._translations[0]['dev_enhanced_stop'])
        wait_text('<html')
        ux.tap('Console')
        enter('6*7')
        back()
        ux.tap('Run')
        wait_text('6*7\n42')
        record('Capture restarts after lock cycles; DOM stays readable and console works after Stop')
        close_tools()
        snapshot('lock-restored')
    finally:
        ux.adb('shell', 'input', 'keyevent', '224')
        ux.adb('shell', 'wm', 'dismiss-keyguard')
        Path(str(stem) + '-logcat.txt').write_text(ux.adb('logcat', '-d'), encoding='utf-8')
        result['exitInfo'] = ux.adb('shell', 'dumpsys', 'activity', 'exit-info', ux.PACKAGE)



def network_checks():
    spec = importlib.util.spec_from_file_location('features', Path(__file__).with_name('features-regression.py'))
    features = importlib.util.module_from_spec(spec); spec.loader.exec_module(features)
    features.ux.PACKAGE = ux.PACKAGE
    helper = features.Regression(args.serial, 'network-details')
    helper.base = f'http://127.0.0.1:{args.port}/'
    labels = ux.resource_strings('values')
    orient('0')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html')
    open_devtools(); ux.tap('Start capture and reload'); ux.expect('Stop capture')
    enter("fetch('/__state?case=network-details',{method:'POST',headers:{'Content-Type':'application/json','X-Detail-1':'one','X-Detail-2':'two','X-Detail-3':'three','X-Detail-4':'four'},body:JSON.stringify({payload:'VISIBLE_REQUEST_BODY_'+ 'x'.repeat(800)})}).then(()=>fetch('/__state?case=network-details')).then(r=>r.json()).then(()=>console.log('DETAILS_READY'))")
    back(); ux.tap('Run'); wait_text('DETAILS_READY'); ux.tap('Network')
    field = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_network_search'))
    ux.tap_node(field); ux.set_text('__state'); back()

    def open_request(method):
        root, _ = ux.nodes()
        row = next(n for n in root.iter('node') if n.get('clickable') == 'true'
                   and any('__state' in c.get('text', '') for c in n.iter('node'))
                   and any(method in c.get('text', '') and 'Page script' in c.get('text', '') for c in n.iter('node')))
        ux.tap_node(row); ux.expect('Request details')

    def scroll_to(fragment):
        for _ in range(18):
            root, _ = ux.nodes()
            assert not any(n.get('content-desc', '').startswith(('Expand Request', 'Expand Response')) for n in root.iter('node'))
            if any(fragment in n.get('text', '') for n in root.iter('node') if ux.visible(n)): return
            ux.swipe(root, False)
        raise AssertionError('Network detail content not visible: ' + fragment)

    open_request('POST'); scroll_to('X-Detail-4'); scroll_to('VISIBLE_REQUEST_BODY_'); snapshot('request-group')
    back(); ux.expect('Network'); open_request('GET'); scroll_to('Response body'); scroll_to('VISIBLE_REQUEST_BODY_'); snapshot('response-group')
    record('Request/response groups show long headers and bodies directly, without disclosure arrows')
    back(); ux.tap(labels['dev_network_any_status']); ux.expect(labels['dev_network_blocked']); ux.expect(labels['dev_network_failed'])
    ux.tap(labels['dev_network_failed']); ux.expect(labels['library_no_results'])
    assert not re.search(r'Requests: \d+ / \d+', ux.nodes()[1]), 'Redundant request ratio remains'
    snapshot('status-selector'); record('Status dropdown exposes alternatives and filtering omits the request ratio')
    ux.tap('Back'); back(); back()
    subscription = 'Network detail QA ' + str(time.time_ns())
    with local_filter_list(ux, helper, subscription, result['cleanupErrors']):
        def marker_requests():
            events = json.load(urlopen(helper.base + '__state?case=filter-requests', timeout=5))
            return sum(event.get('kind') == 'marker' for event in events)

        marker_before = marker_requests()
        ux.launch(f'http://127.0.0.1:{args.port}/feature-fixture.html?case=network-block')
        open_devtools(); ux.tap('Network')
        ux.tap(labels['dev_network_any_status']); ux.tap(labels['dev_network_blocked'])
        ux.tap('filter-marker.js'); ux.expect('Request details')
        ux.expect(helper.base + 'filter-marker.js')
        scroll_to(f'||127.0.0.1:{args.port}/filter-marker.js'); ux.expect(subscription)
        ux.expect('Explain filtering', present=False); snapshot('blocked-reason-inline')
        record('A blocked request displays its rule and subscription inline without a second action')
        assert marker_requests() == marker_before, 'Blocked filter-marker.js reached the network server'
        record('The blocked marker script is filtered before any HTTP request reaches QA server')


def storage_checks():
    orient('0')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    origin = f'http://storage-qa.localhost:{args.port}'
    ux.launch(origin + '/browser-ux.html')
    ux.expect('Pure UX First Page')
    open_devtools()
    # Same host, two distinct paths. Only the first cookie belongs to the inspected URL.
    ux.tap('Console')
    copy_tail = f'-end-{time.monotonic_ns()}'
    enter("document.cookie='qa_visible=visible; Path=/browser-ux.html';"
          "document.cookie='qa_other_path=preserved; Path=/feature-fixture.html';"
          f"localStorage.setItem('qa_copy_all',('v'.repeat(63)+'\\n').repeat(1024)+'{copy_tail}');'fixtures-ready'")
    back(); ux.tap('Run'); wait_text('fixtures-ready')
    ux.tap('Elements')
    ux.expect('Enable capture and refresh to view DOM and source.')
    snapshot('elements-before-capture')
    ux.tap('Storage')

    def field(resource, value):
        node = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, resource))
        ux.tap_node(node); ux.set_text(value)
        back()  # Close the keyboard before operating dialog actions.

    for index, tab in enumerate(('Cookies', 'Local Storage', 'Session Storage')):
        ux.tap(tab)
        name = 'pure_storage_ui_' + str(index)
        ux.tap('Add')
        field('dev_storage_name', name)
        field('dev_storage_value', 'before')
        ux.tap('Apply'); ux.expect(name)
        ux.tap(name); ux.tap('Edit')
        field('dev_storage_value', 'after')
        ux.tap('Apply'); ux.expect('after')
        snapshot('storage-edited-' + str(index))
        ux.expect('Remove'); ux.tap('Remove'); ux.expect('Cancel'); ux.tap('Cancel'); ux.expect('after')
        ux.expect('Raw', present=False)
        ux.tap('Back'); ux.expect(tab)
        ux.long_press(name); ux.tap('Remove'); ux.expect('Cancel'); ux.tap('Cancel'); ux.expect(name)
        ux.tap('Remove'); ux.confirm_dialog('Remove')
        ux.expect(tab); ux.expect(name, present=False)
        record(tab + ' keeps edits in details, cancels row removal, then removes only the confirmed entry')
    ux.tap('Local Storage'); ux.tap('qa_copy_all')
    ux.expect('Load more')
    ux.tap('Edit')
    value_node = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_storage_value'))
    expected = ('v' * 63 + '\n') * 1024 + copy_tail
    assert value_node.get('text') == expected, 'Edit did not load the full storage value'
    ux.tap('Cancel'); ux.tap('Copy full value')
    ux.tap('Back'); ux.expect('qa_copy_all')
    ux.tap('Add'); ux.expect('Apply')
    value_node = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_storage_value'))
    assert not value_node.get('text'), 'Paste destination must start empty'
    ux.tap_node(value_node); ux.adb('shell', 'input', 'keyevent', '279')
    value_node = next(n for n in ux.nodes()[0].iter('node') if labelled_field(n, 'dev_storage_value'))
    assert value_node.get('text') == expected, 'Copy full value lost data beyond the first chunk'
    back(); ux.tap('Cancel'); ux.expect('qa_copy_all')
    ux.long_press('qa_copy_all'); ux.tap('Remove'); ux.confirm_dialog('Remove'); ux.expect('qa_copy_all', present=False)
    record('Details edit and copy the complete storage value across the 64 KiB read boundary')

    ux.tap('Cookies'); ux.tap('Add')
    field('dev_storage_name', 'invalid;name')
    field('dev_storage_value', 'value')
    ux.tap('Apply'); ux.expect(ux.resource_strings('values')['dev_storage_cookie_invalid'])
    ux.tap('Cancel'); ux.expect('Cookies')
    record('Cookie validation keeps the dialog open and allows cancellation')
    ux.expect('qa_visible'); ux.expect('qa_other_path', present=False)
    ux.tap('Clear'); ux.expect('Cancel'); ux.tap('Cancel'); ux.expect('qa_visible')
    ux.tap('Clear'); ux.confirm_dialog('Clear'); ux.expect('No data')
    snapshot('cookies-cleared')
    ux.tap('Back'); ux.expect('More tools'); back(); back()
    ux.launch(origin + '/feature-fixture.html')
    open_devtools(); ux.tap('Storage'); ux.tap('Cookies')
    ux.expect('qa_other_path'); ux.expect('preserved')
    ux.long_press('qa_other_path'); ux.tap('Remove'); ux.confirm_dialog('Remove'); ux.expect('qa_other_path', present=False)
    record('Clearing cookies requires confirmation and preserves cookies scoped to another path on the same host')
    ux.tap('Back'); ux.expect('More tools'); back(); back()


def storage_search_focus_check():
    def search_field(root):
        return next(n for n in root.iter('node') if labelled_field(n, 'dev_storage_search'))

    field = search_field(ux.nodes()[0])
    before = ux.bounds(field)
    ux.tap_node(field)
    time.sleep(.4)
    root, _ = ux.snapshot(Path(str(stem) + '-storage-keyboard'))
    focused = search_field(root)
    after = ux.bounds(focused)
    assert focused.get('focused') == 'true', 'Storage search did not receive focus'
    assert 'mInputShown=true' in ux.adb('shell', 'dumpsys', 'input_method'), 'Storage search keyboard missing'
    assert after == before, f'Search field moved or resized after focus: {before} -> {after}'
    back()
    record(f'Storage search keeps its bounds {before} with the keyboard visible')


def full_checks():
    orient('0')
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html')
    ux.expect('Pure UX First Page')
    open_devtools()
    for label in ('Help', '使用说明', '使用說明', 'Page information', '页面信息', '頁面資訊', 'Close'):
        ux.expect(label, present=False)
    record('developer tools header contains no help, page information or close actions')
    for label in ('Console', 'Network', 'Elements', 'Storage'):
        ux.expect(label)
    enter('6*7')
    back()
    ux.tap('Network')
    wait_text('browser-ux.html')
    snapshot('network')
    record('opening diagnostics collects requests recorded while the panel was hidden')
    ux.tap('Console')
    ux.expect('6*7')
    ux.tap('Run')
    wait_text('6*7\n42')
    record('console draft survives tab changes and JavaScript execution returns 42')
    copy_console_entry('6*7\n42')
    record('console execution results support long-press selection and clipboard copy')
    ux.tap('Elements')
    ux.expect('Start capture and reload')
    ux.expect('Enable capture and refresh to view DOM and source.')
    snapshot('elements-guide')
    ux.tap('Storage')
    wait_text('Cookies')
    ux.expect('More actions', present=False)
    fallback = ux.resource_strings('values')['dev_storage_cookie_fallback']
    cookie_view, _ = ux.nodes(await_labels=['Clear', fallback])
    ux.expect('Clear', present=ux.match(cookie_view, fallback) is None)
    ux.tap('Local Storage')
    ux.expect('More actions', present=False)
    ux.expect('Clear')
    wait_text('Local Storage')
    width, height = snapshot('storage')
    for _ in range(3):
        ux.adb('shell', 'input', 'swipe', str(width // 2), str(height // 2),
               str(width // 2), str(height * 9 // 10), '180')
        ux.expect('Developer tools')
        ux.expect('Local Storage')
    record('scrolling toward the top repeatedly does not dismiss fullscreen developer tools')
    storage_search_focus_check()
    ux.tap('Console')
    wait_text('6*7\n42')
    record('elements guide and storage load; console results survive tab changes')
    enter("for(var i=0;i<30;i++)console.log('scroll-check-'+i)")
    back()
    ux.tap('Run')
    wait_text('scroll-check-29')
    root, _ = ux.nodes()
    listing = max((n for n in root.iter('node') if n.get('scrollable') == 'true'), key=lambda n: ux.bounds(n)[3] - ux.bounds(n)[1])
    left, top, right, bottom = ux.bounds(listing)
    x = str((left + right) // 2)
    ux.adb('shell', 'input', 'swipe', x, str(top + (bottom - top) // 4), x, str(bottom - (bottom - top) // 4), '450')
    time.sleep(.6)
    def visible_logs():
        return [n.get('text') for n in ux.nodes()[0].iter('node') if ux.visible(n) and n.get('text', '').startswith('scroll-check-')]
    before = visible_logs()
    assert before, 'Log scroll did not reveal page messages'
    ux.tap('Network')
    ux.tap('Console')
    assert visible_logs() == before, 'Returning to Console jumped away from its reading position'
    record('Console retains its reading position across tool tab changes after command execution')

    keyboard_filter_check()
    ux.tap('Clear')
    enter("setTimeout(()=>console.log('pure-audit-hidden'),4000)")
    back()
    ux.tap('Run')
    back()
    ux.expect('More tools')
    ux.expect('Console', present=False)
    record('system Back exits developer tools to More tools')
    back()
    back()
    ux.expect('Menu')
    time.sleep(4.1)
    open_devtools()
    wait_text('pure-audit-hidden')
    snapshot('reopened-console')
    record('console messages recorded with diagnostics closed appear after reopening')
    copy_console_entry('pure-audit-hidden')
    record('webpage console logs support long-press selection and clipboard copy')
    for cycle in range(3):
        orient('1')
        enter('10+10')
        width, height = snapshot('landscape-keyboard-' + str(cycle))
        assert width > height, 'Rotation did not take effect'
        ux.tap('Run')
        wait_text('10+10\n20')
        back()
        ux.expect('Developer tools')
        ux.expect('Network')
        wait_text('10+10\n20')
        if cycle < 2:
            orient('0')
    record('three landscape keyboard cycles keep Run accessible and show the latest result')
    snapshot('landscape-toolbar')
    record('dismissing the landscape keyboard restores the diagnostics toolbar')
    ux.adb('shell', 'input', 'keyevent', '3')
    ux.launch()
    ux.expect('Developer tools')
    wait_text('10+10\n20')
    record('returning to the app without a URL preserves the open diagnostics panel')
    ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html?page=external')
    ux.expect('Developer tools', present=False)
    ux.expect('Menu')
    ux.expect('Pure UX external Page')
    snapshot('external-view')
    record('an external VIEW URL closes diagnostics and immediately reveals its destination')
    open_devtools()
    ux.expect('Developer tools')
    ux.adb('shell', 'am', 'start', '-W', '-n', ux.PACKAGE + '/com.purebrowser.MainActivity',
           '-a', 'android.intent.action.SEND', '-t', 'text/plain', '--es', 'android.intent.extra.TEXT',
           f'http://127.0.0.1:{args.port}/browser-ux.html?page=shared')
    ux.expect('Developer tools', present=False)
    ux.expect('Menu')
    ux.expect('Pure UX shared Page')
    snapshot('external-shared')
    record('a shared URL closes diagnostics and reveals the shared destination')
    open_devtools()
    ux.tap(ux._translations[0]['dev_enhanced_enable'])
    ux.expect('Stop capture')
    ux.expect('Start capture and reload', present=False)
    ux.tap('Elements')
    wait_text('<html')
    ux.tap(ux._translations[0]['dev_enhanced_stop'])
    ux.expect('Start capture and reload')
    wait_text('<html')
    record('Header directly starts capture and reloads, then stops on the next tap while keeping the DOM readable')
    dom_move_check()
    compact_layout_checks()


def main(argv=None):
    global args, sdk, stem, result, original
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--console-viewport-only', action='store_true', help='Check command results across landscape keyboard viewport changes')
    mode.add_argument('--search-only', action='store_true', help='Only check compact console search and the real keyboard')
    mode.add_argument('--layout-only', action='store_true', help='Only check 320dp/200%% and landscape layouts')
    mode.add_argument('--storage-only', action='store_true', help='Check the shared cookie/local/session mutation workflow')
    mode.add_argument('--network-only', action='store_true', help='Check expanded grouped request details and inline filter explanations')
    mode.add_argument('--dom-move-only', action='store_true', help='Check live DOM moves across cached branches')
    mode.add_argument('--source-export-only', action='store_true', help='Check source export across a system save dialog and navigation')
    mode.add_argument('--lock-cycles', type=int, default=0,
                      help='Repeat panel/capture/keyboard close and screen lock lifecycles (use 24 for stress)')
    parser.add_argument('--port', type=int, default=8875, help='Local static fixture server port')
    args = parser.parse_args(argv)
    assert args.serial.startswith('emulator-'), 'Use a local test emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    sdk = ux.adb('shell', 'getprop', 'ro.build.version.sdk')
    stem = ROOT / 'results' / ('api' + sdk + '-devtools' +
                             ('-network' if args.network_only else '-storage' if args.storage_only else '-viewport' if args.console_viewport_only else '-search' if args.search_only else '-layout' if args.layout_only else '-dom-move' if args.dom_move_only else '-source-export' if args.source_export_only else '-lock' if args.lock_cycles else ''))
    apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'serial': args.serial, 'sdk': sdk,
              'apkSha256': ux.adb('shell', 'sha256sum', apk).split()[0],
              'scope': 'network' if args.network_only else 'storage' if args.storage_only else 'viewport' if args.console_viewport_only else 'search' if args.search_only else 'layout' if args.layout_only else 'dom-move' if args.dom_move_only else 'source-export' if args.source_export_only else 'lock' if args.lock_cycles else 'all',
              'passed': False, 'webview': ux.adb('shell', 'dumpsys', 'webviewupdate'), 'checks': [], 'error': None,
              'cleanupErrors': []}
    original = {name: ux.adb('shell', 'settings', 'get', 'system', name)
                for name in ('accelerometer_rotation', 'user_rotation')}

    stem.parent.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    reverse_created = scenario_ok = False
    try:
        reverse_created = ux.acquire_reverse(args.port)
        if args.console_viewport_only:
            ux.launch(f'http://127.0.0.1:{args.port}/browser-ux.html')
            open_devtools()
            ux.tap('Console')
            enter("console.log('preceding log')"); ux.tap('Run'); back()
            for cycle in range(3):
                orient('1')
                enter('10+10'); ux.tap('Run'); wait_text('10+10\n20')
                back(); ux.expect('Developer tools'); wait_text('10+10\n20')
                snapshot('viewport-' + str(cycle))
                if cycle < 2: orient('0')
            record('Three landscape keyboard cycles keep the newest result visible after viewport contraction')
        elif args.network_only:
            network_checks()
        elif args.storage_only:
            storage_checks()
        elif args.dom_move_only:
            dom_move_check()
        elif args.source_export_only:
            source_export_check()
        elif args.lock_cycles:
            assert args.lock_cycles > 0, '--lock-cycles must be positive'
            lock_lifecycle_checks()
        elif args.layout_only or args.search_only:
            compact_layout_checks(search_only=args.search_only)
        else:
            full_checks()
        scenario_ok = True
    except BaseException as error:
        result['error'] = str(error)
        result['cleanupErrors'].extend(ux.run_cleanup([
            ('snapshot', lambda: snapshot('failure-' + str(time.time_ns()))),
        ]))
        raise
    finally:
        result['seconds'] = round(time.monotonic() - started, 1)
        def restore_setting(name, value):
            if value == 'null':
                ux.adb('shell', 'settings', 'delete', 'system', name)
            else:
                ux.adb('shell', 'settings', 'put', 'system', name, value)
        steps = [(key, lambda k=key, v=value: restore_setting(k, v)) for key, value in original.items()]
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse', '--remove', f'tcp:{args.port}')))
        result['cleanupErrors'].extend(ux.run_cleanup(steps))
        result['passed'] = scenario_ok and not result['cleanupErrors']
        stem.with_suffix('.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding="utf-8")
        if scenario_ok and result['cleanupErrors']:
            raise AssertionError('Device cleanup failed: ' + json.dumps(result['cleanupErrors'], ensure_ascii=False))


if __name__ == '__main__':
    main()
