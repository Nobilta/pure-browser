#!/usr/bin/env python3
"""ADB/UIAutomator helpers for repeatable signed-APK regression on a local emulator."""
import argparse
import base64
from contextlib import contextmanager
from functools import lru_cache
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET
from typing import NamedTuple

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from tools.hostencoding import ensure_utf8

PACKAGE = "com.purebrowser"
ADB = ["adb"] + (["-s", os.environ["ANDROID_SERIAL"]] if os.environ.get("ANDROID_SERIAL") else [])
UI_PROBE = "/data/local/tmp/pure-ui-dump.jar"
_probe_available = {}


def resource_strings(folder):
    resources = ROOT.parent / "app/src/main/res" / folder / "strings.xml"
    values = {}
    for item in ET.parse(resources).getroot().findall("string"):
        value = item.text or ""
        if value.startswith('"') and value.endswith('"'):
            value = value[1:-1]
        values[item.get("name")] = value.replace(r"\n", "\n").replace(r"\'", "'").replace(r'\"', '"')
    for plural in ET.parse(resources).getroot().findall("plurals"):
        forms = {item.get("quantity"): item.text or "" for item in plural.findall("item")}
        name = plural.get("name")
        values[name] = forms["other"]
        for quantity in ("one", "other"):
            values[name + "/" + quantity] = forms.get(quantity, forms["other"])
    return values


_translations = [resource_strings(folder) for folder in ("values", "values-zh", "values-b+zh+Hant")]
_label_variants = {}
_formatted_labels = []
for key in _translations[0]:
    variants = {values[key] for values in _translations}
    for value in variants:
        _label_variants.setdefault(value, set()).update(variants)
        arguments = re.findall(r"%(\d+)\$[sdif]", value)
        if arguments:
            pattern = "(.+?)".join(re.escape(part.replace("%%", "%")) for part in re.split(r"%\d+\$[sdif]", value))
            _formatted_labels.append((re.compile(pattern), arguments, variants))

# Controls owned by apps outside the browser, which the resource scan above cannot know. They
# follow the device locale, not the app's, so a suite that runs on a Chinese emulator needs the
# translations here: the capture flow waits for the AOSP camera's shutter and used to time out
# whenever the device was left in Chinese by an earlier stage.
_label_variants["Shutter"] = {"Shutter", "快门", "快門"}
_label_variants["Start browsing"] = {"Start browsing", "开始浏览", "開始瀏覽"}


@lru_cache(maxsize=512)
def labels(label):
    variants = set(_label_variants.get(label, {label}))
    for pattern, arguments, templates in _formatted_labels:
        found = pattern.fullmatch(label)
        if found:
            values = dict(zip(arguments, found.groups()))
            variants.update(re.sub(r"%(\d+)\$[sdif]", lambda m: values[m[1]], template).replace("%%", "%")
                            for template in templates)
    return variants


def resource_labels(name):
    """Every localization of one string resource, looked up by resource name.

    Selecting a control by a translated label is fragile: _label_variants keys a text to
    whichever resource happens to carry it, so deleting an unrelated resource can silently
    break the selector even though the control's own resource is untouched. Name the resource
    the control actually uses instead.
    """
    return {values[name] for values in _translations if name in values}


def open_tab_grid():
    root, _ = nodes()
    prefixes = tuple(label.split('%1$d')[0] for label in resource_labels('tabs_count'))
    button = next(n for n in root.iter('node') if visible(n) and
                  n.get('content-desc', '').startswith(prefixes))
    tap_node(button)
    expect(_translations[0]['tabs_search'])


def tab_count(expected=None, timeout=4):
    # TabsButton appends a localized badge to the private toolbar's accessibility name.
    templates = [values['tabs_count'] + suffix for values in _translations
                 for suffix in ('', ' · ' + values['incognito_badge'])]
    patterns = [re.compile(re.escape(label).replace(re.escape('%1$d'), r'(\d+)')) for label in templates]
    deadline = time.monotonic() + timeout
    while True:
        root, _ = nodes()
        for node in root.iter('node'):
            if visible(node):
                for pattern in patterns:
                    for label in ('content-desc', 'text'):
                        count = pattern.fullmatch(node.get(label, ''))
                        if count and (expected is None or int(count[1]) == expected):
                            return int(count[1])
        if expected is None or time.monotonic() >= deadline:
            raise AssertionError('Tab count is not visible' if expected is None else f'Expected {expected} tabs')


def prefixed_labels(prefix, name):
    """Every localization of a control whose accessibility name is a prefixed resource value."""
    return ['%s %s' % (prefix, value) for value in resource_labels(name)]


def expect_prefixed(prefix, name, present=True, timeout=4):
    """Wait for any localization of a prefixed accessibility name, such as a reader pill."""
    variants = prefixed_labels(prefix, name)
    deadline = time.monotonic() + timeout
    while True:
        root, _ = nodes()
        if any(match(root, variant) is not None for variant in variants) == present:
            print("PASS:", name, "visible" if present else "absent", flush=True)
            return
        assert time.monotonic() < deadline, (variants, present)


def download_row_action(action, filename):
    return _translations[0]['download_row_' + action].replace('%1$s', filename)


def download_records(xml):
    """Read the latest task edits over the last full DownloadMetadataStore snapshot."""
    root = ET.fromstring(xml)
    rows = {row['id']: row for row in json.loads(root.findtext("string[@name='entries']", "[]"))}
    for item in root.findall('string'):
        name = item.get('name', '')
        if name.startswith('entry.'):
            task_id = int(name.split('.', 1)[1])
            if item.text:
                rows[task_id] = json.loads(item.text)
            else:
                rows.pop(task_id, None)
    return list(rows.values())


def tap_resource(name, timeout=6):
    """Tap a control by its localized content description or click action."""
    wanted = resource_labels(name)
    deadline = time.monotonic() + timeout
    while True:
        # Wait for the control on the device: one connection instead of one dump per poll.
        remaining = deadline - time.monotonic()
        root, _ = nodes(await_labels=sorted(wanted), timeout_ms=max(0, int(remaining * 1000)))
        node = (address_button(root) if name == "ui_edit_address" else
                next((n for n in root.iter("node") if visible(n)
                      and n.get("content-desc") in wanted), None))
        if node is not None:
            tap_node(node)
            return
        assert time.monotonic() < deadline, "Control for resource missing: " + name


def adb(*args):
    command = ["shell", shlex.join(args[1:])] if args and args[0] == "shell" else list(args)
    return subprocess.check_output(ADB + command, text=True, encoding="utf-8", timeout=30).strip()


class DeviceFileSnapshot(NamedTuple):
    exists: bool
    data: bytes | None


def snapshot_device_file(path, prefix=(), accessible_root=None):
    """Read exact file bytes, distinguishing a confirmed absence from a read failure."""
    quoted_path = shlex.quote(path)
    parent = path.rsplit('/', 1)[0] or '/'
    root = accessible_root or parent
    probe = ('if [ -e {path} ]; then printf present; '
             'elif [ ! -e {path} ] && [ -d {root} ] && [ -r {root} ] && [ -x {root} ] && '
             '{{ [ ! -e {parent} ] || {{ [ -d {parent} ] && [ -r {parent} ] && [ -x {parent} ]; }}; }}; '
             'then printf absent; else exit 2; fi').format(
                 path=quoted_path, parent=shlex.quote(parent), root=shlex.quote(root))
    inspected = subprocess.run(ADB + ['shell', shlex.join(list(prefix) + ['sh', '-c', probe])],
                               capture_output=True, timeout=30)
    if inspected.returncode != 0:
        raise RuntimeError('Cannot inspect device file %s: %s' %
                           (path, inspected.stderr.decode(errors='replace').strip()))
    state = inspected.stdout.decode('ascii', errors='replace').strip()
    if state == 'absent':
        return DeviceFileSnapshot(False, None)
    if state != 'present':
        raise RuntimeError('Cannot determine whether device file exists: ' + path)
    # A non-PTY shell preserves bytes and reports cat's remote exit status. exec-out loses it.
    saved = subprocess.run(ADB + ['shell', '-T', shlex.join([*prefix, 'cat', path])],
                           capture_output=True, timeout=30)
    if saved.returncode != 0:
        raise RuntimeError('Cannot read device file %s: %s' %
                           (path, saved.stderr.decode(errors='replace').strip()))
    return DeviceFileSnapshot(True, saved.stdout)


def restore_device_file(snapshot, write, remove):
    """Restore even a zero-byte original; remove only a file confirmed absent beforehand."""
    if snapshot.exists:
        write(snapshot.data)
    else:
        remove()


def restore_device_snapshot(path, snapshot, prefix=()):
    def write(data):
        command = shlex.join([*prefix, 'sh', '-c', 'cat > ' + shlex.quote(path)])
        subprocess.run(ADB + ['shell', '-T', command], input=data, check=True, timeout=30)

    restore_device_file(snapshot, write, lambda: adb('shell', *prefix, 'rm', '-f', path))


def reverse_mapped(port):
    endpoint = 'tcp:' + str(port)
    return any(line.split()[-2:] == [endpoint, endpoint]
               for line in adb('reverse', '--list').splitlines())


def acquire_reverse(port):
    """Create one mapping without rebinding or taking ownership of an existing one."""
    if reverse_mapped(port):
        return False
    adb('reverse', '--no-rebind', 'tcp:' + str(port), 'tcp:' + str(port))
    return True


def sensor_value(output):
    """The emulator console can append a separate OK line to the acceleration vector."""
    value = output.partition("=")[2].partition("\n")[0].strip()
    return value if re.fullmatch(r"-?[\d.]+:-?[\d.]+:-?[\d.]+", value) else None


def run_cleanup(steps):
    """Attempt every named cleanup step and return independent, serializable failures."""
    errors = []
    for name, step in steps:
        try:
            step()
        except Exception as error:  # noqa: BLE001 - later resources still need restoration
            errors.append({'step': name, 'error': repr(error)})
    return errors


def finish_cleanup(steps):
    """Attempt every cleanup, keeping a failing scenario's original exception visible."""
    errors = run_cleanup(steps)
    if errors:
        message = 'Cleanup failed: ' + repr(errors)
        if sys.exc_info()[0] is None:
            raise RuntimeError(message)
        print(message, file=sys.stderr, flush=True)


@contextmanager
def debug_app_session(serial, package, reverse_port=None):
    """Start and finish with a clean Debug app on a dedicated emulator. Keep shared mappings."""
    global ADB, PACKAGE
    if not re.fullmatch(r'emulator-\d+', serial) or package != 'com.purebrowser.debug':
        raise ValueError('Requires com.purebrowser.debug on a dedicated emulator')
    ADB = ['adb', '-s', serial]
    PACKAGE = package
    if adb('shell', 'getprop', 'ro.kernel.qemu') != '1':
        raise ValueError('Requires a dedicated emulator')
    if not adb('shell', 'run-as', package, 'id', '-u').isdigit():
        raise RuntimeError('Cannot verify run-as for the Debug APK')
    sdk = adb('shell', 'getprop', 'ro.build.version.sdk')

    def clear():
        if adb('shell', 'pm', 'clear', package) != 'Success':
            raise RuntimeError('Cannot clear Debug app data')

    cleanup = []
    try:
        if reverse_port is not None and acquire_reverse(reverse_port):
            cleanup.append(('reverse', lambda: adb('reverse', '--remove', f'tcp:{reverse_port}')))
        clear()
        cleanup.insert(0, ('debug-data', clear))
        yield sdk
    finally:
        finish_cleanup(cleanup)


def set_text(text):
    """Enter UTF-8 text into the focused field without device-shell interpolation."""
    return adb('shell', 'env', 'CLASSPATH=' + UI_PROBE, 'app_process', '-Xusejit:false',
               '/system/bin', 'com.purebrowser.validation.FastUiDump', 'setText',
               base64.b64encode(text.encode()).decode())


def snapshot(prefix, state=None):
    """Save one hierarchy and screenshot; callers own waits and scenario assertions."""
    root, raw = nodes() if state is None else state
    Path(str(prefix) + '.xml').write_text(raw, encoding='utf-8')
    png = subprocess.check_output(ADB + ['exec-out', 'screencap', '-p'], timeout=20)
    Path(str(prefix) + '.png').write_bytes(png)
    return root, png


def media_dispatch(action):
    return adb("shell", "cmd", "media_session", "dispatch", action)


def nodes(await_labels=None, await_absent=False, timeout_ms=4000):
    """Tree of the current window.

    With `await_labels` the helper polls for those labels (or for their absence) before taking
    the snapshot, so a caller's condition is waited on inside one service connection instead of
    one dump per poll. The tree comes back either way — callers still decide — which keeps this
    usable as a plain snapshot and keeps the uiautomator fallback below (which cannot wait) valid.
    """
    device = tuple(ADB)
    if device not in _probe_available:
        _probe_available[device] = subprocess.run(
            ADB + ["shell", "test", "-r", UI_PROBE], stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=10).returncode == 0
    if _probe_available[device]:
        arguments = []
        # Measurement/fallback switch: PURE_UX_NO_AWAIT=1 turns every waited snapshot back
        # into a plain one, so the two behaviours can be compared under the same load.
        if await_labels and not os.environ.get("PURE_UX_NO_AWAIT"):
            variants = set()
            for label in await_labels:
                variants |= labels(label)
            variants |= {value.upper() for value in variants}
            encoded = base64.b64encode(json.dumps(sorted(variants)).encode()).decode()
            arguments = ["await", encoded, str(max(0, int(timeout_ms)))]
            if await_absent:
                arguments.append("absent")
        for _ in range(2):
            try:
                raw = adb("shell", "env", "CLASSPATH=" + UI_PROBE, "app_process", "-Xusejit:false", "/system/bin",
                          "com.purebrowser.validation.FastUiDump", *arguments)
                raw = raw[raw.index("<?xml"):raw.index("</hierarchy>") + len("</hierarchy>")]
                return ET.fromstring(raw), raw
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ET.ParseError, ValueError):
                time.sleep(.15)
        # A new ART/WebView build can reject this optional helper. Use the system
        # dumper for the rest of this run instead of repeatedly starting a killed VM.
        _probe_available[device] = False
    for _ in range(3):
        adb("shell", "rm", "-f", "/sdcard/pure-ux.xml")
        adb("shell", "uiautomator", "dump", "/sdcard/pure-ux.xml")
        try:
            raw = adb("shell", "cat", "/sdcard/pure-ux.xml")
            return ET.fromstring(raw), raw
        except (subprocess.CalledProcessError, ET.ParseError):
            time.sleep(1)
    raise AssertionError("UIAutomator did not produce a current hierarchy")


def webview_text():
    """Read visible Debug WebView text without changing the document or accessibility service."""
    pid = adb('shell', 'pidof', PACKAGE).strip()
    port = adb('forward', 'tcp:0', 'localabstract:webview_devtools_remote_' + pid)
    try:
        return subprocess.check_output(['node', '--input-type=module', '-e', """
const pages = await (await fetch('http://127.0.0.1:' + process.argv[1] + '/json')).json();
const page = pages.filter(p => JSON.parse(p.description).visible)
    .sort((a,b) => JSON.parse(b.description).screenY - JSON.parse(a.description).screenY)[0];
if (!page) process.exit(0); // Activity recreation can temporarily remove the viewer.
const ws = new WebSocket(page.webSocketDebuggerUrl);
// A closing viewer can still appear in /json. Let the caller's polling loop select
// the replacement page when this socket closes before the reply arrives.
const response = await new Promise(resolve => {
    ws.onclose = () => resolve({});
    ws.onerror = () => resolve({});
    ws.onopen = () => ws.send(JSON.stringify({id:1, method:'Runtime.evaluate', params:{expression:'document.body.innerText + [...document.querySelectorAll("textarea,input")].map(e=>e.value).join(" ")',returnByValue:true}}));
    ws.onmessage = e => {
        const message = JSON.parse(e.data);
        if (message.id === 1) resolve(message);
    };
});
process.stdout.write(response.result?.result?.value ?? "");
ws.close();
""", port], text=True, encoding='utf-8', timeout=15)
    finally:
        adb('forward', '--remove', 'tcp:' + port)


def window_nodes():
    """Read every window, including the IME, without replaying any input action."""
    raw = adb("shell", "env", "CLASSPATH=" + UI_PROBE, "app_process", "-Xusejit:false",
              "/system/bin", "com.purebrowser.validation.FastUiDump", "windows")
    return ET.fromstring(raw), raw


def popup_option(label, timeout=6):
    """Find a menu item even when another window still owns accessibility focus."""
    deadline = time.monotonic() + timeout
    while True:
        root, _ = window_nodes()
        item = match(root, label)
        if item is not None:
            return item
        assert time.monotonic() < deadline, 'Missing menu item: ' + label
        time.sleep(.15)


def bounds(node):
    return list(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))


def visible(node):
    rect = bounds(node)
    return node.get("visible-to-user") != "false" and len(rect) == 4 and rect[2] > rect[0] and rect[3] > rect[1]


def web_view(timeout=10):
    """The page surface arrives only after WebView enables its accessibility tree, which a
    cold launch on a loaded device can delay past the activity itself."""
    deadline = time.monotonic() + timeout
    while True:
        node = next((n for n in nodes()[0].iter("node")
                     if n.get("class") == "android.webkit.WebView" and visible(n)), None)
        if node is not None:
            return node
        if time.monotonic() >= deadline:
            raise AssertionError("The page WebView did not appear")
        time.sleep(.2)


def _probe_action(label, action, receipt):
    if _probe_available.get(tuple(ADB)) is False:
        return False
    variants = labels(label) | {value.upper() for value in labels(label)}
    encoded = base64.b64encode(json.dumps(sorted(variants)).encode()).decode()
    command = ["env", "CLASSPATH=" + UI_PROBE, "app_process", "-Xusejit:false", "/system/bin",
               "com.purebrowser.validation.FastUiDump", action, encoded]
    try:
        result = subprocess.run(ADB + ["shell", shlex.join(command)], text=True, encoding="utf-8",
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15)
    except subprocess.TimeoutExpired:
        # The helper starts a VM per action, which a loaded or software-rendered device can
        # exceed. Degrade the same way nodes() does — mark it unavailable so callers take
        # the tree-based path — instead of failing the whole stage on a transient stall.
        _probe_available[tuple(ADB)] = False
        return False
    # Some old ART versions can fail during helper shutdown after a successful tap.
    return receipt in result.stdout


def tap_now(label):
    """Resolve a current visible node and inject a real tap in one helper session."""
    return _probe_action(label, "tap", "Tapped")


def visible_now(label):
    """Look up a native control without traversing unrelated WebView descendants."""
    return _probe_action(label, "visible", "Target visible")


def address_button(root):
    """The address button exposes the title as its name and Edit address as its click action."""
    wanted = resource_labels('ui_edit_address')
    for node in root.iter('node'):
        if visible(node) and (node.get('click-label') in wanted or node.get('content-desc') in wanted):
            return node
    # Stock uiautomator omits action labels. Match the named, clickable button immediately
    # to the left of the toolbar's Reload/Stop control. Web content can carry identical titles.
    controls = resource_labels('cd_reload') | resource_labels('cd_stop')
    buttons = [n for n in root.iter('node') if visible(n) and n.get('clickable') == 'true'
               and 'click-label' not in n.attrib and n.get('package', PACKAGE) == PACKAGE]
    for control in buttons:
        if not any(c.get('content-desc') in controls for c in control.iter('node')):
            continue
        left, top, _, bottom = bounds(control)
        for button in buttons:
            _, y1, x2, y2 = bounds(button)
            if abs(x2 - left) <= 1 and top == y1 and bottom == y2 and any(
                    child.get('content-desc') for child in button.iter('node')):
                return button
    return None


def match(root, label):
    if label in resource_labels('ui_edit_address'):
        return address_button(root)
    variants = labels(label)
    variants = variants | {value.upper() for value in variants}
    return next((n for n in root.iter("node") if visible(n) and variants.intersection((
        n.get("text"), n.get("content-desc"), n.get("resource-id"), n.get("error")))), None)


def tap(label, timeout=4, *, wait_for=None, present=True):
    """Tap once; wait for an explicit result, or retain the default settling delay."""
    if tap_now(label):
        if wait_for is None:
            time.sleep(0.5)
        else:
            expect(wait_for, present=present, timeout=timeout)
        return
    deadline = time.monotonic() + timeout
    while True:
        root, _ = nodes()
        node = match(root, label)
        if node is not None:
            break
        if time.monotonic() >= deadline:
            raise AssertionError("Visible control missing: " + label)
        time.sleep(.15)
    tap_node(node, wait_for=wait_for, present=present, timeout=timeout)


def tap_node(node, *, wait_for=None, present=True, timeout=4):
    x1, y1, x2, y2 = bounds(node)
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    if wait_for is None:
        time.sleep(0.5)
    else:
        expect(wait_for, present=present, timeout=timeout)


def long_press(label):
    root, _ = nodes(await_labels=[label])
    node = match(root, label)
    assert node is not None, 'Missing long-press target: ' + label
    x1, y1, x2, y2 = bounds(node)
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    timeout = adb('shell', 'settings', 'get', 'secure', 'long_press_timeout')
    hold_ms = max(1200, (int(timeout) if timeout.isdigit() else 400) + 500)
    adb('shell', 'input', 'swipe', x, y, x, y, str(hold_ms))


def confirm_dialog(label):
    """Target the action when the dialog's title also uses the verb."""
    root, _ = nodes(await_labels=['Cancel'])
    assert match(root, 'Cancel') is not None, 'Confirmation dialog missing'
    buttons = [n for n in root.iter('node') if visible(n) and n.get('clickable') == 'true'
               and match(n, label) is not None]
    assert buttons, 'Missing confirmation action: ' + label
    tap_node(buttons[-1])


def check_library_selection(label):
    """Long-press, toggle and leave multi-select; check the accessibility state on the named row."""
    def row(checked=None):
        deadline = time.monotonic() + 5
        while True:
            root, raw = nodes()
            candidates = [n for n in root.iter('node') if visible(n)
                          and n.get('clickable') == 'true' and match(n, label) is not None]
            if candidates:
                candidate = candidates[-1]
                if checked is None:
                    assert candidate.get('checkable') != 'true', raw
                    return candidate
                if candidate.get('checked') == str(checked).lower() and candidate.get('checkable') == 'true':
                    # Compose may expose the merged role as a synthetic child while the row
                    # itself owns the toggle state and click action.
                    assert any(n.get('class') == 'android.widget.CheckBox' for n in candidate.iter('node')), raw
                    assert sum(n.get('checkable') == 'true' for n in candidate.iter('node')) == 1, raw
                    return candidate
            assert time.monotonic() < deadline, 'Missing selection state for ' + label + ': ' + raw
            time.sleep(.15)

    target = match(row(), label)
    x1, y1, x2, y2 = bounds(target)
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    timeout = adb('shell', 'settings', 'get', 'secure', 'long_press_timeout')
    hold_ms = max(1200, (int(timeout) if timeout.isdigit() else 400) + 500)
    adb('shell', 'input', 'swipe', x, y, x, y, str(hold_ms))
    row(True)
    tap(label)
    row(False)
    tap(label)
    row(True)
    adb('shell', 'input', 'keyevent', '4')
    time.sleep(.5)
    row()


def tap_fixture(label, case, target, expected_url, hold_ms=0):
    """Use current fixture geometry when WebView omits a visible virtual node."""
    def press(x, y):
        x, y = str(round(x)), str(round(y))
        if hold_ms:
            adb("shell", "input", "swipe", x, y, x, y, str(hold_ms))
        else:
            adb("shell", "input", "tap", x, y)
        time.sleep(.5)

    root, _ = nodes()
    node = match(root, label)
    if node is not None:
        x1, y1, x2, y2 = bounds(node)
        press((x1 + x2) / 2, (y1 + y2) / 2)
        return {"accessibilityNode": True}
    deadline = time.monotonic() + 10
    while True:
        root, _ = nodes()
        rows = json.load(urllib.request.urlopen("http://127.0.0.1:8875/__state?case=" + case, timeout=4))
        state = next((row for row in reversed(rows) if row.get("url") == expected_url
                      and time.time() - row["receivedAt"] < 2), None)
        web = next((n for n in root.iter("node") if n.get("class") == "android.webkit.WebView" and visible(n)), None)
        if state and web is not None and state[target]["width"] > 0:
            x1, y1, x2, y2 = bounds(web)
            scale = (x2 - x1) / state["viewportWidth"]
            rect = state[target]
            x = x1 + (rect["left"] + rect["width"] / 2) * scale
            y = y1 + (rect["top"] + rect["height"] / 2) * scale
            assert x1 < x < x2 and y1 < y < y2, "Fixture target is outside the visible WebView"
            press(x, y)
            return {"x": x, "y": y, "page": state}
        assert time.monotonic() < deadline, "No current fixture geometry: " + target
        time.sleep(.2)


def open_downloads_directory():
    """Navigate within the SAF drawer, ignoring same-named controls behind it."""
    deadline = time.monotonic() + 10
    while True:
        root, raw = nodes()
        if 'documentsui' in raw:
            break
        assert time.monotonic() < deadline, 'System document picker did not open'
        time.sleep(.2)
    drawer = next((n for n in root.iter('node') if visible(n) and n.get('content-desc') in
                   ('Show roots', '显示根目录', '顯示根目錄', 'Open navigation drawer')), None)
    assert drawer is not None, 'Document picker navigation is unavailable'
    tap_node(drawer)
    while time.monotonic() < deadline:
        root, _ = nodes()
        roots = next((n for n in root.iter('node') if n.get('resource-id', '').endswith('/roots_list')), None)
        if roots is None:
            continue
        matches = [n for n in roots.iter('node') if visible(n) and n.get('text') in labels('Downloads')]
        if matches:
            tap_node(matches[-1])
            break
    else:
        raise AssertionError('Downloads folder is unavailable')
    while any(n.get('resource-id', '').endswith('/roots_list') and visible(n) for n in nodes()[0].iter('node')):
        assert time.monotonic() < deadline, 'Downloads drawer did not close'


def stable_display_bounds(root):
    display = adb('shell', 'dumpsys', 'window', 'displays')
    stable = re.search(r'\bmStable=(\[\d+,\d+\]\[\d+,\d+\])', display)
    if stable:
        return tuple(map(int, re.findall(r'\d+', stable[1])))
    # Newer WindowManager exposes inset sources. App/root bounds can extend
    # beneath bars, so subtract visible edge obstructions from the whole display.
    size = re.search(r'\bcur=(\d+)x(\d+)', display)
    sources = re.findall(r'InsetsSource[^\n]*\btype=(?:statusBars|navigationBars|displayCutout)\b'
                         r'[^\n]*\bframe=\[(\d+),(\d+)\]\[(\d+),(\d+)\][^\n]*\bvisible=true\b', display)
    if size and sources:
        width, height = map(int, size.groups())
        safe = [0, 0, width, height]
        for source in sources:
            x1, y1, x2, y2 = map(int, source)
            if x1 == 0 and x2 == width:
                if y1 == 0 and 0 < y2 < height:
                    safe[1] = max(safe[1], y2)
                elif y2 == height and 0 < y1 < height:
                    safe[3] = min(safe[3], y1)
            if y1 == 0 and y2 == height:
                if x1 == 0 and 0 < x2 < width:
                    safe[0] = max(safe[0], x2)
                elif x2 == width and 0 < x1 < width:
                    safe[2] = min(safe[2], x1)
        return tuple(safe)
    app_bounds = re.search(r'\bmAppBounds=Rect\((\d+), (\d+) - (\d+), (\d+)\)', display)
    return tuple(map(int, app_bounds.groups())) if app_bounds else bounds(next(root.iter('node')))


def push_download_document(source, name):
    """Make an adb-pushed fixture visible to the Downloads provider before opening SAF."""
    remote = '/sdcard/Download/' + name
    adb('push', str(source), remote)
    # adb can preserve a checkout timestamp months older than the other downloads.
    adb('shell', 'touch', remote)
    adb('shell', 'am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE',
        '-d', 'file://' + remote)


def choose_download_document(name):
    """Select a fixture through SAF even when Recent omits it or Downloads spans pages."""
    open_downloads_directory()
    root, _ = nodes()
    viewport = stable_display_bounds(root)

    def visible_document(root):
        for row in root.iter('node'):
            if not row.get('resource-id', '').endswith('/item_root'):
                continue
            for node in row.iter('node'):
                if not visible(node) or name not in (node.get('text'), node.get('content-desc', '').split(', ')[0]):
                    continue
                x1, y1, x2, y2 = bounds(node)
                if viewport[0] < (x1+x2)//2 < viewport[2] and viewport[1] < (y1+y2)//2 < viewport[3]:
                    return node

    target = visible_document(root)
    if target is not None:
        tap_node(target)
        return
    list_view = next((n for n in root.iter('node') if visible(n) and n.get('content-desc') in
                      ('List view', '列表视图', '清單檢視')), None)
    if list_view is not None:
        tap_node(list_view)
        root, _ = nodes()
        target = visible_document(root)
        if target is not None:
            tap_node(target)
            return
    # A reused AVD can have hundreds of newer downloads and a remembered scroll position.
    # Search by filename instead of assuming the fixture is in the first twenty pages.
    search = next((n for n in root.iter('node') if visible(n)
                   and n.get('resource-id', '').endswith('/option_menu_search')), None)
    searching = search is not None and _probe_available.get(tuple(ADB))
    if searching:
        tap_node(search)
        encoded = base64.b64encode(name.encode()).decode()
        adb('shell', 'env', 'CLASSPATH=' + UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
            'com.purebrowser.validation.FastUiDump', 'setText', encoded)
        adb('shell', 'input', 'keyevent', '66')
    # Old DocumentsUI reports clipped rows behind the three-button navigation bar
    # as visible. A tap there presses Android Back and cancels the picker.
    for _ in range(20):
        root, _ = nodes()
        # Search fields and history suggestions can contain the same filename. Only select
        # a node inside an actual document row, never the search UI itself.
        target = visible_document(root)
        if target is not None:
            tap_node(target)
            return
        if searching:
            time.sleep(.3)
            continue
        regions = [n for n in root.iter('node') if n.get('scrollable') == 'true' and visible(n)]
        assert regions, 'No document list for ' + name
        region = max(regions, key=lambda n: bounds(n)[3] - bounds(n)[1])
        x1, y1, x2, y2 = bounds(region)
        adb('shell', 'input', 'swipe', str((x1+x2)//2), str(y1+(y2-y1)*4//5),
            str((x1+x2)//2), str(y1+(y2-y1)//5), '350')
        time.sleep(.3)
    raise AssertionError('Document not found in Downloads: ' + name)


def inspect(name=None):
    root, raw = nodes()
    if name:
        (ROOT / (name + ".xml")).write_text(raw, encoding="utf-8")
        png = subprocess.check_output(ADB + ['exec-out', 'screencap', '-p'], timeout=20)
        (ROOT / (name + ".png")).write_bytes(png)
    entries = [{k: n.get(k) for k in ("text", "content-desc", "class", "checked", "bounds")}
               for n in root.iter("node") if visible(n) and
               (n.get("text") or n.get("content-desc") or n.get("class") == "android.widget.EditText")]
    print(json.dumps(entries, ensure_ascii=False, indent=2))


def open_settings(category=None):
    menu_item("设置")
    if category:
        for downward in (False, True):
            for _ in range(8):
                root, _ = nodes()
                if match(root, category) is not None:
                    tap(category)
                    return
                swipe(root, downward)
        raise AssertionError("Settings category missing: " + category)


def select_toolbar_position(bottom):
    """Choose a position from Appearance and return its previous value."""
    strings = _translations[0]
    choices = (strings['toolbar_top'], strings['toolbar_bottom'])
    tap(strings['toolbar_position'])
    # The settings row behind the picker also shows the current position. Only
    # the picker exposes both positions as checkable rows.
    deadline = time.monotonic() + 6
    while True:
        root, _ = nodes(await_labels=choices, timeout_ms=1000)
        rows = [next((n for n in root.iter('node') if n.get('checkable') == 'true'
                      and visible(n) and match(n, label) is not None), None) for label in choices]
        if all(row is not None for row in rows):
            break
        assert time.monotonic() < deadline, 'Address bar position choices did not open'
    assert {row.get('checked') for row in rows} == {'true', 'false'}, 'Expected exactly one address bar position'
    previous = rows[1].get('checked') == 'true'
    if previous == bottom:
        tap_resource('cd_back')
    else:
        tap_node(rows[bottom])
    expect('settings_detail')
    expect(choices[bottom])
    return previous


def close_settings_detail():
    """Leave a settings category via its parent list and the browser menu."""
    tap_resource('cd_back')
    expect('settings_root')
    tap_resource('cd_back')
    expect_menu()
    close_menu()


def configure_scroll_toolbar(bottom=False, fixed=False):
    """Only an unpinned top address bar collapses when a page scrolls."""
    open_settings(_translations[0]['settings_appearance_operation'])
    previous_bottom = select_toolbar_position(False)
    label = _translations[0]['fixed_top_bar']

    def fixed_switch():
        root, _ = nodes(await_labels=[label])
        row = next((n for n in root.iter('node') if n.get('checkable') == 'true'
                    and match(n, label) is not None), None)
        assert row is not None, 'Fixed top bar switch missing'
        return row

    switch = fixed_switch()
    previous_fixed = switch.get('checked') == 'true'
    if fixed != previous_fixed:
        tap_node(switch)
        assert fixed_switch().get('checked') == str(fixed).lower(), 'Fixed top bar switch did not change'
    if bottom:
        select_toolbar_position(True)
    close_settings_detail()
    return previous_bottom, previous_fixed


def menu_open(root):
    """Distinguish the actual sheet (including a scrolled sheet) from the toolbar button."""
    if match(root, 'browser_menu') is not None:
        return True
    texts = {node.get('text') for node in root.iter('node') if visible(node)}
    return bool(texts.intersection(labels('浏览器菜单'))) or all(
        texts.intersection(labels(label)) for label in ('设置', '开发者工具', '退出浏览器'))


def expect_menu():
    # Any of the labels the sheet itself exposes is enough to stop waiting; menu_open() below
    # is still what decides, including the three-row fallback the await cannot express.
    deadline = time.monotonic() + 4
    while True:
        remaining = deadline - time.monotonic()
        root, _ = nodes(await_labels=['browser_menu', '浏览器菜单', '设置', '开发者工具', '退出浏览器'],
                        timeout_ms=max(0, int(remaining * 1000)))
        if menu_open(root):
            return root
        assert time.monotonic() < deadline, 'Browser menu sheet is missing (a toolbar Menu button is not a menu)'


def close_menu():
    root, _ = nodes()
    if menu_open(root):
        adb('shell', 'input', 'keyevent', '4')
        time.sleep(.6)
        root, _ = nodes()
        assert not menu_open(root), 'Browser menu did not close'
        assert match(root, '编辑网址') is not None or any(match(root, label) is not None for label in resource_labels('omnibar_hint')), 'Closing the menu did not return to the browser'


def open_site_actions():
    root = expect_menu()
    card = next(n for n in root.iter('node') if visible(n) and n.get('clickable') == 'true'
                and n.get('enabled') == 'true' and sum(c.get('class') == 'android.widget.TextView'
                    and visible(c) for c in n.iter('node')) >= 2)
    tap_node(card)


def menu_item(label):
    if label in resource_labels('ui_exit_browser'):
        label = _translations[0]['menu_exit_short']
    root, _ = nodes()
    if not menu_open(root):
        try:
            tap("菜单")
        except AssertionError:
            # A helper VM that outlives its client can land the tap after the probe gave up:
            # the menu is then open and its button covered, which reads as a missing control.
            if not menu_open(nodes()[0]):
                raise
    if label in resource_labels('site_settings'):
        # The heading opens website information, which links to site settings.
        open_site_actions()
        tap(_translations[0]['site_settings'])
        return
    # Returning from a child keeps the menu's previous scroll position. The first read of
    # each pass waits for the row on the device, so an already-reachable row costs one
    # connection and only a row that needs scrolling keeps stepping through the list.
    for downward in (False, True):
        for index in range(8):
            root, _ = nodes(await_labels=[label], timeout_ms=1200 if index == 0 else 0)
            if match(root, label) is not None:
                tap(label)
                return
            swipe(root, downward=downward)
    # A few low-frequency rows live on the menu's second page. Tests should not need to know
    # which page a tool belongs to; if the label is not on the main page, try "更多工具".
    for _ in range(8):
        root, _ = nodes()
        more = match(root, "更多工具")
        if more is not None:
            tap_node(more)
            time.sleep(.5)
            for index in range(8):
                root, _ = nodes(await_labels=[label], timeout_ms=1200 if index == 0 else 0)
                if match(root, label) is not None:
                    tap(label)
                    return
                swipe(root, downward=False)
            break
        swipe(root, downward=False)
    raise AssertionError("Menu row missing: " + label)


def restore_normal_session(package=None):
    """Exit any active private session and verify a cold start lands in normal mode."""
    target = package or PACKAGE
    adb('shell', 'am', 'force-stop', target)
    launch()
    tap_resource('cd_menu')
    root = expect_menu()
    exit_labels = resource_labels('menu_incognito_exit_short')
    active = any(match(root, label) is not None for label in exit_labels)
    close_menu()
    if active:
        menu_item(next(iter(exit_labels)))
        time.sleep(.5)
    adb('shell', 'am', 'force-stop', target)
    launch()
    tap_resource('cd_menu')
    root = expect_menu()
    still_private = any(match(root, label) is not None for label in exit_labels)
    normal_entry = any(match(root, label) is not None for label in resource_labels('menu_incognito_short'))
    close_menu()
    assert not still_private and normal_entry, 'Cold start did not return to normal browsing'


def swipe(root, downward):
    scrollable = [n for n in root.iter('node') if visible(n) and n.get('scrollable') == 'true']
    viewport = max(scrollable, key=lambda n: (bounds(n)[2]-bounds(n)[0]) * (bounds(n)[3]-bounds(n)[1])) if scrollable else next(root.iter('node'))
    x1, y1, x2, y2 = bounds(viewport)
    top, bottom = int(y1 + (y2-y1) * .25), int(y1 + (y2-y1) * .8)
    start, end = (top, bottom) if downward else (bottom, top)
    adb("shell", "input", "swipe", str((x1+x2)//2), str(start), str((x1+x2)//2), str(end), "450")
    time.sleep(0.6)


def expect(label, present=True, timeout=4):
    # The device waits on the condition; the loop stays so the uiautomator fallback, which
    # cannot wait, behaves exactly as before.
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        root, _ = nodes(await_labels=[label], await_absent=not present,
                        timeout_ms=max(0, int(remaining * 1000)))
        if (match(root, label) is not None) == present:
            break
        assert time.monotonic() < deadline, (label, present)
    print("PASS:", label, "visible" if present else "absent", flush=True)


def regress():
    adb("reverse", "tcp:8875", "tcp:8875")
    evidence = "results/api" + adb("shell", "getprop", "ro.build.version.sdk") + "-browser-"
    base = "http://127.0.0.1:8875/browser-ux.html"
    page_probe = "browser-touch-" + str(time.time_ns())
    probe_url = base + "?touchProbe=" + page_probe

    def swipe_page(downward):
        root, _ = nodes()
        web = next(n for n in root.iter("node")
                   if n.get("class") == "android.webkit.WebView" and visible(n))
        left, top, right, bottom = bounds(web)
        # A touch at 80% of the window height can hit the bottom address bar.
        # Keep the complete gesture inside the current webpage in either layout.
        upper, lower = top + int((bottom - top) * .3), top + int((bottom - top) * .8)
        start, end = (upper, lower) if downward else (lower, upper)
        x = (left + right) // 2
        adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "450")
        time.sleep(.6)

    def restore_switch():
        root, _ = nodes()
        return next(n for n in root.iter('node') if n.get('checkable') == 'true'
                    and match(n, '启动时恢复上次网页') is not None)

    # Start this stage with a fresh renderer. Older WebView accessibility trees can
    # retain missing header nodes after the preceding stage rotates its diagnostics UI.
    adb("shell", "am", "force-stop", PACKAGE)
    launch(base)
    nodes()  # Enable WebView accessibility before the fixture reload and style injection.
    tap("刷新")
    expect("Pure UX First Page")
    tap("SPA route")
    expect("Pure UX SPA Updated")
    tap("编辑网址")
    expect(base + "?route=updated")
    adb("shell", "input", "keyevent", "4")
    time.sleep(0.4)
    adb("shell", "input", "keyevent", "4")
    time.sleep(0.4)
    original_toolbar = configure_scroll_toolbar()
    try:
        swipe_page(downward=False)
        expect("编辑网址", present=False)
        swipe_page(downward=True)
        expect("编辑网址")
        inspect(evidence + "toolbar")
    finally:
        if any(original_toolbar):
            configure_scroll_toolbar(*original_toolbar)
    open_settings("外观与操作")
    tap("主页")
    tap("导航首页")
    adb("shell", "input", "keyevent", "4")
    expect("启动时恢复上次网页")
    original_restore = restore_switch().get('checked') == 'true'

    def set_session_restore(enabled):
        open_settings("外观与操作")
        expect("启动时恢复上次网页")
        current = restore_switch().get('checked') == 'true'
        if current != enabled:
            tap("启动时恢复上次网页")
        assert restore_switch().get('checked') == str(enabled).lower(), 'Session restore switch not restored'
        tap_resource("cd_back")
        tap_resource("cd_back")

    primary = False
    try:
        if not original_restore:
            tap("启动时恢复上次网页")
        assert restore_switch().get('checked') == 'true', 'Session restore was not enabled'
        tap_resource("cd_back")
        tap_resource("cd_back")
        launch(probe_url)
        nodes()
        tap("刷新")
        geometry = tap_fixture("Popup page", page_probe, "popup", probe_url)
        (ROOT / (evidence + "popup-touch.json")).write_text(json.dumps(geometry, indent=2), encoding="utf-8")
        expect("Pure UX popup Page")
        adb("shell", "input", "keyevent", "3")
        time.sleep(1)
        adb("shell", "am", "force-stop", PACKAGE)
        launch()
        expect("Pure UX popup Page")
        inspect(evidence + "restored")
    except Exception:
        primary = True
        raise
    finally:
        try:
            set_session_restore(original_restore)
        except Exception as restore_error:
            if not primary:
                raise
            print('SESSION RESTORE CLEANUP FAILED: ' + repr(restore_error), flush=True)
    # Reproduce a task whose surviving root is a system picker after process death.
    menu_item("书签")
    tap_resource("bookmarks_transfer")
    tap("导入书签")
    assert "documentsui" in nodes()[1], "Bookmark file picker did not open"
    adb("shell", "am", "force-stop", PACKAGE)
    launch()
    activities = adb("shell", "dumpsys", "activity", "activities")
    current_task = re.search(r'(?:topResumedActivity|mResumedActivity)[^\n]*'
                             + re.escape(PACKAGE) + r'/[^\s]+ t(\d+)', activities)
    assert current_task is not None, "Browser is not the resumed activity"
    task_pattern = r'Task(?:Record)?\{[^}\n]* #' + current_task[1] + r'\b'
    assert re.search(task_pattern, adb("shell", "dumpsys", "activity", "recents")), \
        "Current browser task was not present before exit"
    menu_item("退出浏览器")
    deadline = time.monotonic() + 5
    while re.search(task_pattern, adb("shell", "dumpsys", "activity", "recents")):
        assert time.monotonic() < deadline, "Exit did not remove the current browser task"
        time.sleep(.25)
    print("PASS: exit removes the browser task and its orphaned system picker after process death", flush=True)
    launch()
    if original_restore:
        # Exit persists the selected tab when this preference was enabled on entry.
        expect("Pure UX popup Page")
        launch("about:blank")
    expect(_translations[0]['home_quick_links'])
    inspect(evidence + "home")


_onboarding_checked = False


def launch(url=None):
    global _onboarding_checked
    args = ["shell", "am", "start", "-W", "-n", PACKAGE + "/com.purebrowser.MainActivity"]
    if url:
        args += ["-a", "android.intent.action.VIEW", "-d", url]
    else:
        args += ["-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"]
    print(adb(*args))
    # `am start -W` already waits for the activity. Leave a short frame for the first composition;
    # every caller follows with tap/expect, which waits for the real control.
    time.sleep(0.2)
    if not _onboarding_checked and not url:
        # Only a launcher open presents onboarding; an external URL leaves it for later.
        # A fresh install opens the one-time welcome dialog. Dismiss it once so the rest of the
        # suite starts from the browser, without adding a UI dump to every launch.
        skip = _translations[0]["onboarding_skip_all"]
        # am start -W can return before the first accessibility tree is populated.
        root, _ = nodes(await_labels=[skip, _translations[0]["cd_menu"]])
        if match(root, skip) is not None:
            tap(skip)
        _onboarding_checked = True


if __name__ == "__main__":
    ensure_utf8()
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["inspect", "tap", "settings", "launch", "menu", "regress"])
    parser.add_argument("value", nargs="?")
    args = parser.parse_args()
    if args.action == "inspect":
        inspect(args.value)
    elif args.action == "tap":
        tap(args.value)
    elif args.action == "settings":
        open_settings()
    elif args.action == "launch":
        launch(args.value)
    elif args.action == "menu":
        menu_item(args.value)
    elif args.action == "regress":
        regress()
