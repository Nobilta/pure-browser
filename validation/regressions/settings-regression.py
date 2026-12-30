#!/usr/bin/env python3
"""Check settings navigation, preferences, layout or real download throttling independently."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("ux", ROOT / "tools/emulator-ux.py")
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def record(name):
    checks.append(name)
    print("PASS:", name, flush=True)


def expect_selected(label):
    root, _ = ux.nodes(await_labels=[label])
    assert any((node.get("selected") == "true" or node.get("checked") == "true")
               and ux.match(node, label) is not None for node in root.iter("node")), \
        "Option is not selected: " + label


def screenshot(name):
    ux.snapshot(output / ('api' + sdk + '-settings-' + name))


def back():
    ux.adb("shell", "input", "keyevent", "4")
    time.sleep(.6)


def restart():
    ux.adb("shell", "am", "force-stop", ux.PACKAGE)
    ux.launch("http://127.0.0.1:8875/browser-ux.html")


def scroll_to(label):
    for downward in (False, True):
        for _ in range(8):
            root, _ = ux.nodes()
            if ux.match(root, label) is not None:
                return
            ux.swipe(root, downward)
    raise AssertionError('Settings item missing: ' + label)


def format_resource(key, value):
    """Format a %1$d string resource from the English template; ux.match expands all locales."""
    template = ux._translations[0][key]
    return re.sub(r"%(?:\d+\$)?[ds]", lambda _: str(value), template, count=1)


def parse_resource_value(text, key):
    """Extract the integer argument of a localized formatted string resource."""
    if not text:
        return None
    for template in ux.resource_labels(key):
        pattern = r"(-?\d+)".join(re.escape(part) for part in re.split(r"%(?:\d+\$)?[ds]", template))
        found = re.fullmatch(pattern, text)
        if found:
            return int(found.group(1))
    return None


def slider_value(node, key, root=None):
    value = parse_resource_value(node.get("content-desc"), key)
    if value is not None or root is None:
        return value
    # Stock dumps can leave the value only on the label paired by find_slider_for.
    values = {parse_resource_value(n.get("text"), key) for n in root.iter("node") if ux.visible(n)}
    values.discard(None)
    return values.pop() if len(values) == 1 else None


def find_slider_for(root, key):
    """Locate the visible SeekBar owned by `key`, by its content description or sibling label."""
    sliders = [n for n in root.iter("node")
               if n.get("class") == "android.widget.SeekBar" and ux.visible(n)]
    matching = [n for n in sliders if slider_value(n, key) is not None]
    if matching:
        return min(matching, key=lambda n: (ux.bounds(n)[2] - ux.bounds(n)[0]) * (ux.bounds(n)[3] - ux.bounds(n)[1]))
    # Fallback for trees where contentDescription is not merged onto the SeekBar node:
    # pair the label with the SeekBar immediately below/within it (not an earlier slider).
    label_nodes = [n for n in root.iter("node")
                   if ux.visible(n) and parse_resource_value(n.get("text"), key) is not None]
    candidates = []
    for slider in sliders:
        if slider.get("content-desc"):
            continue
        sx1, sy1, sx2, sy2 = ux.bounds(slider)
        for label_node in label_nodes:
            ly1, ly2 = ux.bounds(label_node)[1], ux.bounds(label_node)[3]
            gap = sy1 - ly2
            if ly1 <= sy2 and -120 <= gap <= 240:
                candidates.append((max(0, gap), slider))
    if candidates:
        candidates.sort(key=lambda item: item[0])
        return candidates[0][1]
    raise AssertionError("Slider for %s not on screen; visible SeekBars=%d" % (key, len(sliders)))


def ensure_download_settings():
    try:
        find_slider_for(ux.nodes()[0], "download_concurrent")
        return
    except AssertionError:
        pass
    restart()
    ux.open_settings("下载设置")


def scroll_to_slider(key):
    ensure_download_settings()
    for downward in (False, True):
        for _ in range(8):
            root, _ = ux.nodes()
            try:
                return root, find_slider_for(root, key)
            except AssertionError:
                ux.swipe(root, downward)
    raise AssertionError("Settings slider missing for resource: " + key)


def set_slider_value(key, value, min_value, max_value):
    """Set a discrete slider to an endpoint or value using track bounds, verified by readback."""
    last = None
    for _ in range(6):
        root, slider = scroll_to_slider(key)
        x1, y1, x2, y2 = ux.bounds(slider)
        cy = (y1 + y2) // 2
        width = max(1, x2 - x1)
        pad = max(1, int(width * 0.04))
        cur = slider_value(slider, key, root)
        last = cur
        if cur == value:
            ux.expect(format_resource(key, value), timeout=6)
            return
        span = max_value - min_value

        def pos(v):
            return x1 + pad + int(round((width - 2 * pad) * (v - min_value) / span))

        if value == min_value:
            target = x1 + 1
        elif value == max_value:
            target = x2 - 1
        elif cur is not None and min_value <= cur <= max_value:
            target = max(x1 + 1, min(x2 - 1, pos(cur) + int(round(width * (value - cur) / span))))
        else:
            target = pos(value)
        start = pos(cur) if cur is not None and min_value <= cur <= max_value else (x1 + x2) // 2
        ux.adb("shell", "input", "swipe", str(start), str(cy), str(target), str(cy), "300")
        time.sleep(0.4)
        root, _ = ux.nodes()
        updated = None
        try:
            updated = find_slider_for(root, key)
            now = slider_value(updated, key, root)
        except AssertionError:
            now = None
        last = now
        if now == value:
            ux.expect(format_resource(key, value), timeout=6)
            return
        # Close any residual gap by nudging a focused slider with arrow keys if needed.
        if now is not None and now != value and abs(now - value) <= 2:
            code = "21" if value < now else "22"  # KEYCODE_DPAD_LEFT / KEYCODE_DPAD_RIGHT
            # Focus at the thumb's position; tapping the slider center would jump the value.
            ux.adb("shell", "input", "tap", str(pos(now)), str(cy))
            for _ in range(abs(value - now)):
                ux.adb("shell", "input", "keyevent", code)
                time.sleep(0.1)
            root, _ = ux.nodes()
            if slider_value(find_slider_for(root, key), key, root) == value:
                ux.expect(format_resource(key, value), timeout=6)
                return
    raise AssertionError("Slider %s did not reach %s (last=%r)" % (key, value, last))


def settings_cleanup_steps(original, reverse_created, output_dir, sdk_value, section, initial_threads,
                           restore_limits=False):
    """Independent cleanup steps: evidence, script removal, and each setting's restoration."""
    suffix = "" if section == "all" else "-" + section

    def take_screenshot():
        png = subprocess.check_output(ux.ADB + ["exec-out", "screencap", "-p"], timeout=20)
        (output_dir / ("api" + sdk_value + "-settings" + suffix + "-last-screen.png")).write_bytes(png)

    def take_ui_dump():
        _, raw = ux.nodes()
        (output_dir / ("api" + sdk_value + "-settings" + suffix + "-last-screen.xml")).write_text(raw, encoding="utf-8")

    def delete_script(name):
        ux.open_settings("油猴脚本")
        scroll_to(name)
        root, _ = ux.nodes()
        delete_label = next(iter(ux.resource_labels("cd_delete")))
        rows = [n for n in root.iter("node") if ux.visible(n) and ux.match(n, name) is not None
                and ux.match(n, delete_label) is not None]
        assert rows, "Script row missing during cleanup: " + name
        row = min(rows, key=lambda n: len(list(n.iter("node"))))
        ux.tap_node(ux.match(row, delete_label))
        ux.confirm_dialog(delete_label)

    steps = [
        ("screenshot", take_screenshot),
        ("ui-dump", take_ui_dump),
    ]
    for name in created_scripts:
        steps.append(("delete-script:" + name, lambda name=name: delete_script(name)))
    if restore_limits:
        steps.append(("download-limits", reset_download_limits))
    if initial_threads is not None:
        steps.append(("download-thread-count", lambda: set_slider_value(
            "ui_connections_818c76", initial_threads, 1, 16)))

    def restore_setting(key, value):
        if value == "null":
            ux.adb("shell", "settings", "delete", "system", key)
        else:
            ux.adb("shell", "settings", "put", "system", key, value)

    for key in ("font_scale", "user_rotation", "accelerometer_rotation"):
        steps.append(("system-setting:" + key, lambda key=key: restore_setting(key, original[key])))
    if reverse_created:
        steps.append(("reverse", lambda: ux.adb("reverse", "--remove", "tcp:8875")))
    return steps


def speed_row():
    prefixes = ux.resource_labels("download_speed_limit")
    for _ in range(5):
        root, _ = ux.nodes()
        row = next((n for n in root.iter("node") if ux.visible(n)
                    and any(n.get("text", "") in ux.labels(p) for p in prefixes)), None)
        if row is not None:
            return row
        ux.swipe(root, downward=False)
    raise AssertionError("Download speed setting missing")


def navigation_checks():
    restart()
    ux.open_settings()
    for name in ("外观与操作", "搜索与语言", "默认浏览器", "隐私与数据", "密码管理", "备份与恢复", "广告过滤", "媒体播放", "下载设置", "油猴脚本", "关于与更新"):
        scroll_to(name)
    screenshot("root")
    record("all settings categories and default browser are reachable")
    scroll_to("搜索与语言"); ux.tap("搜索与语言")
    ux.tap("搜索引擎")
    ux.tap("Google")
    # This combined web/image engine manager stays open so either group can be edited.
    expect_selected("Google")
    back()
    ux.tap(ux._translations[0]["omnibar_suggestions_title"])
    for key in ("omnibar_suggestions_bookmarks", "omnibar_suggestions_history",
                "ui_online_search_suggestions", "ui_private_search_suggestions"):
        ux.expect(next(iter(ux.resource_labels(key))))
    back()
    ux.tap("搜索引擎")
    expect_selected("Google")
    back()
    ux.expect("Address bar suggestions")
    record("search selection is retained after returning to the browsing category")
    back()
    ux.expect("Address bar suggestions", present=False)
    scroll_to("外观与操作")
    ux.tap("外观与操作")
    ux.tap("应用主题")
    ux.tap("深色")
    ux.expect("应用主题")
    screenshot("dark")
    restart()
    ux.open_settings("外观与操作")
    ux.tap("应用主题")
    expect_selected("深色")
    record("theme selection survives a process restart")
    ux.tap("浅色")
    screenshot("light")
    ux.tap("应用主题")
    # Wait for the picker to detach before Back targets the category beneath it.
    ux.tap("跟随系统", wait_for="浅色", present=False)
    back()
    scroll_to("广告过滤")
    ux.tap("广告过滤", wait_for="自动更新规则")
    back()
    ux.expect("广告过滤")
    record("filter management returns to the settings root")
    ux.tap("广告过滤")
    ux.launch("http://127.0.0.1:8875/browser-ux.html")
    ux.expect("自动更新规则", present=False)
    record("an external navigation dismisses filter management")


def set_limit(value):
    ux.tap("KB/s")
    root, _ = ux.nodes()
    field = next(n for n in root.iter("node") if n.get("class") == "android.widget.EditText" and ux.visible(n))
    ux.tap_node(field)
    ux.set_text(str(value))
    ux.tap("Confirm")


def read_download_speed(root):
    for node in root.iter("node"):
        if not ux.visible(node):
            continue
        text = node.get("text")
        if text in ux.resource_labels("download_speed_unlimited"):
            return 0, text
        for key, factor in (("download_speed_value", 1), ("download_speed_value_mib", 1024)):
            amount = parse_resource_value(text, key)
            if amount is not None:
                return amount * factor, text
    raise AssertionError("Original HTTP download speed limit was not readable")


def prepare_download_limits():
    global initial_thread_count, initial_limits
    restart()
    ux.open_settings("下载设置")
    root, segment_slider = scroll_to_slider("ui_connections_818c76")
    initial_thread_count = slider_value(segment_slider, "ui_connections_818c76", root)
    root, task_slider = scroll_to_slider("download_concurrent")
    tasks = slider_value(task_slider, "download_concurrent", root)
    assert tasks is not None and initial_thread_count is not None, "Original download settings unreadable"
    speed_row()
    initial_limits = tasks, read_download_speed(ux.nodes()[0])
    set_slider_value("download_concurrent", 1, 1, 5)
    ux.expect(format_resource("download_concurrent", 1))

    ux.tap_node(speed_row())
    set_limit(512)
    restart()
    ux.open_settings("下载设置")
    ux.expect(format_resource("download_concurrent", 1))
    speed_row()
    ux.expect("512 KB/s")
    screenshot("download-limits")
    record("download concurrency and total speed limit survive a process restart")


def rate_limit_check():
    rate_case = "rate-" + str(time.time_ns())[-10:]
    ux.launch("http://127.0.0.1:8875/download-management-fixture.html?case=" + rate_case)
    ux.tap("Quick file")
    ux.tap("下载")
    started = time.monotonic()
    expected = hashlib.sha256(bytes(range(256)) * (6 * 1024 * 1024 // 256)).hexdigest()
    path = "/sdcard/Download/pure-range-test-" + rate_case + "-quick.bin"
    while True:
        check = subprocess.run(ux.ADB + ["shell", "sha256sum", path], capture_output=True, text=True, encoding="utf-8")
        if check.returncode == 0 and check.stdout.split()[0] == expected:
            break
        assert time.monotonic() - started < 45, "Limited download did not produce the expected bytes"
        time.sleep(.3)
    elapsed = time.monotonic() - started
    assert elapsed >= 9, "512 KiB/s limit did not throttle the 6 MiB transfer: " + str(elapsed)
    record("512 KiB/s limits a real 6 MiB HTTP transfer with correct bytes (%.1f seconds)" % elapsed)


def reset_download_limits():
    if initial_limits is None:
        return
    tasks, (speed, label) = initial_limits

    def restore_speed():
        ensure_download_settings()
        ux.tap_node(speed_row())
        set_limit(speed)
        ux.expect(label)

    errors = ux.run_cleanup([
        ("speed", restore_speed),
        ("concurrency", lambda: set_slider_value("download_concurrent", tasks, 1, 5)),
    ])
    if errors:
        raise AssertionError("Download limits not restored: " + json.dumps(errors, ensure_ascii=False))


def finish_download_preferences():
    original_threads = initial_thread_count
    if original_threads is None:
        root, segment_slider = scroll_to_slider("ui_connections_818c76")
        original_threads = slider_value(segment_slider, "ui_connections_818c76", root)
    assert original_threads is not None, "Original parts-per-task value was not readable"
    failure = None
    try:
        reset_download_limits()
        for desired in (1, 16):
            set_slider_value("ui_connections_818c76", desired, 1, 16)
            ux.expect(format_resource("ui_connections_818c76", desired), timeout=8)
            record("download parts per task set to %d via labelled slider" % desired)
        restart()
        ux.open_settings("下载设置")
        root, _ = scroll_to_slider("ui_connections_818c76")
        ux.expect(format_resource("ui_connections_818c76", 16), timeout=8)
        assert slider_value(find_slider_for(root, "ui_connections_818c76"), "ui_connections_818c76", root) == 16
        record("download connection count survives a process restart")
        screenshot("downloads")
    except BaseException as error:
        failure = error
        raise
    finally:
        try:
            set_slider_value("ui_connections_818c76", original_threads, 1, 16)
            ux.expect(format_resource("ui_connections_818c76", original_threads), timeout=8)
            record("download parts per task restored to original value %d" % original_threads)
        except Exception as restore_error:
            if failure is None:
                raise
            print("THREAD RESTORE FAILED AFTER FAILURE:", repr(restore_error), flush=True)


def layout_checks():
    restart()
    ux.open_settings("媒体播放")
    ux.expect("默认启用增强播放")
    screenshot("video")
    ux.adb("shell", "settings", "put", "system", "font_scale", "1.3")
    time.sleep(1)
    ux.expect("默认启用增强播放")
    screenshot("large-font")
    record("video settings remain accessible at 1.3 font scale")
    ux.adb("shell", "settings", "put", "system", "font_scale", "1.0")
    time.sleep(1)
    ux.adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
    ux.adb("shell", "settings", "put", "system", "user_rotation", "1")
    time.sleep(1.5)
    screenshot("landscape")
    if int(sdk) >= 34:
        ux.expect("外观与操作", present=False)
        ux.expect("默认启用增强播放")
        record("short landscape settings retain one usable detail pane")


def pull_refresh_checks():
    """R1-R3: the opt-in switch and real pulls against the local telemetry fixture."""
    import re
    import struct
    import urllib.request

    run = str(time.time_ns())[-9:]
    base = "http://127.0.0.1:8875/pull-refresh-fixture.html?case="

    def telemetry(case):
        with urllib.request.urlopen("http://127.0.0.1:8875/__state?case=" + case, timeout=5) as response:
            return json.loads(response.read())

    def loads(case):
        return sum(1 for row in telemetry(case) if row.get("event") == "load")

    def latest(case, event):
        rows = [row for row in telemetry(case) if row.get("event") == event]
        return rows[-1] if rows else None

    def wait_until(condition, description, timeout=18):
        deadline = time.monotonic() + timeout
        while True:
            value = condition()
            if value:
                return value
            assert time.monotonic() < deadline, description
            time.sleep(.25)

    def language_label():
        output = ux.adb("shell", "cmd", "locale", "get-app-locales", ux.PACKAGE)
        found = re.search(r"are \[([^\]]*)\]", output)
        tag = found.group(1).split(",")[0].strip() if found and found.group(1).strip() else ""
        if not tag:
            tag = ux.adb("shell", "getprop", "persist.sys.locale")
        tag = tag.lower()
        if "zh" in tag:
            return "下拉重新整理" if "hant" in tag or any(part in tag for part in ("tw", "hk", "mo")) else "下拉刷新"
        return "Pull to refresh"

    pull_label = language_label()
    search_word = "pull" if pull_label.startswith("Pull") else "下拉"

    def toggle_row(root):
        variants = ux.resource_labels("pull_to_refresh")

        def walk(node, ancestors):
            for child in node:
                if child.tag != "node":
                    continue
                if (child.get("text") or child.get("content-desc")) in variants:
                    for parent in reversed(ancestors):
                        if parent.get("checkable") == "true":
                            return parent
                found = walk(child, ancestors + [child])
                if found is not None:
                    return found
            return None

        return walk(root, [root])

    def pull_state(root=None):
        row = toggle_row(root if root is not None else ux.nodes()[0])
        assert row is not None, "Pull to refresh toggle is not on screen"
        return row.get("checked") == "true"

    def open_pull_toggle():
        ux.open_settings()
        ux.tap("Search settings")
        ux.set_text(search_word)
        ux.tap(pull_label)
        deadline = time.monotonic() + 6
        while True:
            root, _ = ux.nodes()
            if toggle_row(root) is not None:
                return pull_state(root)
            assert time.monotonic() < deadline, "Settings search did not open pull-to-refresh"
            time.sleep(.25)

    def leave_settings():
        for _ in range(6):
            root, _ = ux.nodes()
            if any(n.get("class") == "android.webkit.WebView" and ux.visible(n) for n in root.iter("node")):
                # Let the closed sheet's window finish its transition before touching the page.
                time.sleep(.8)
                return
            ux.adb("shell", "input", "keyevent", "4")
            time.sleep(.8)
        raise AssertionError("Settings did not close back to the page")

    def set_pull(desired):
        if open_pull_toggle() != desired:
            ux.tap(pull_label)
            wait_until(lambda: toggle_row(ux.nodes()[0]) is not None and pull_state() == desired,
                       "Pull to refresh switch did not change")
        assert pull_state() == desired
        leave_settings()

    def visible_web():
        root, _ = ux.nodes()
        node = next((n for n in root.iter("node")
                     if n.get("class") == "android.webkit.WebView" and ux.visible(n)), None)
        return ux.bounds(node) if node is not None else None

    def page_bounds(case, extra="", timeout=25):
        ux.launch(base + case + extra)
        wait_until(lambda: loads(case) >= 1, "Fixture load event missing: " + case, timeout)
        return wait_until(visible_web, "WebView is not visible", timeout)

    def drag(x, y0, y1, ms=600, settle=1.2):
        ux.adb("shell", "input", "swipe", str(int(x)), str(int(y0)), str(int(x)), str(int(y1)), str(int(ms)))
        time.sleep(settle)

    def motion(kind, x, y):
        ux.adb("shell", "input", "motionevent", kind, str(int(x)), str(int(y)))

    restart()
    set_pull(False)
    record("settings search reaches the pull-to-refresh switch")

    off_case = "refresh-off-" + run
    bounds = page_bounds(off_case)
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    drag(x, top + 160, top + 920)
    assert loads(off_case) == 1
    record("pull-to-refresh off: a full top pull does not reload")

    set_pull(True)
    assert loads(off_case) == 1
    record("enabling pull-to-refresh leaves the loaded page in place")
    time.sleep(1.0)
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(off_case) == 2, "enabled top pull did not reload once")
    time.sleep(1.5)
    assert loads(off_case) == 2
    record("enabled top pull reloads the page exactly once")

    set_pull(False)
    assert loads(off_case) == 2
    record("disabling pull-to-refresh leaves the loaded page in place")
    drag(x, top + 160, top + 920)
    assert loads(off_case) == 2
    record("after disabling, a full top pull no longer reloads")

    set_pull(True)
    assert loads(off_case) == 2
    record("re-enabling pull-to-refresh leaves the loaded page in place")
    restart()
    assert open_pull_toggle() is True
    leave_settings()
    record("pull-to-refresh stays on after a process restart")

    gesture_case = "refresh-gesture-" + run
    bounds = page_bounds(gesture_case)
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top

    drag(x, top + 160, top + 440, ms=450)
    assert loads(gesture_case) == 1
    record("a pull below the trigger distance does not reload")

    motion("DOWN", x, top + 160); time.sleep(.15)
    for moved in (120, 240, 360, 480, 560):
        motion("MOVE", x, top + 160 + moved); time.sleep(.1)
    for moved in (420, 300, 180, 60):
        motion("MOVE", x, top + 160 + moved); time.sleep(.1)
    time.sleep(.3)
    motion("UP", x, top + 220); time.sleep(1.2)
    assert loads(gesture_case) == 1
    record("pulling past the threshold and back before release does not reload")

    motion("DOWN", x, top + 160); time.sleep(.15)
    for moved in (120, 240, 360, 480, 560):
        motion("MOVE", x, top + 160 + moved); time.sleep(.1)
    screenshot("pull-indicator")
    motion("CANCEL", x, top + 160 + 560); time.sleep(1.0)
    screenshot("pull-cancelled")
    assert loads(gesture_case) == 1
    record("a cancelled gesture neither reloads nor leaves the indicator (screenshot)")

    # A pull already travelling vertically that turns horizontal drops the candidate cleanly.
    motion("DOWN", x, top + 160); time.sleep(.15)
    for moved in (120, 240, 360):
        motion("MOVE", x, top + 160 + moved); time.sleep(.1)
    screenshot("pull-horizontal-before")
    motion("MOVE", x + 360, top + 160 + 360); time.sleep(.2)
    motion("MOVE", x + 440, top + 160 + 360); time.sleep(.4)
    screenshot("pull-horizontal-turn")
    motion("UP", x + 440, top + 160 + 360); time.sleep(1.0)
    assert loads(gesture_case) == 1
    record("a pull that turns horizontal is cancelled without reloading (screenshot)")

    drag(x, top + int(height * .8), top + int(height * .2), ms=500)
    wait_until(lambda: (latest(gesture_case, "page-scroll") or {}).get("scrollY", 0) > 100,
               "fixture did not scroll down")
    drag(x, top + int(height * .3), top + int(height * .95), ms=900)
    assert loads(gesture_case) == 1
    # A fast fling can leave the first upward drag a few pixels short of the top; repeat
    # from a still-scrolled position until the page is at the top (still no reload).
    for _ in range(2):
        if (latest(gesture_case, "page-scroll") or {}).get("scrollY", -1) == 0:
            break
        drag(x, top + int(height * .3), top + int(height * .95), ms=900)
        assert loads(gesture_case) == 1
    wait_until(lambda: (latest(gesture_case, "page-scroll") or {}).get("scrollY", -1) == 0,
               "fixture did not return to the top")
    record("a mid-page drag that reaches the top does not reload until a new press")

    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(gesture_case) == 2, "top pull after scrolling did not reload")
    reloads = [row for row in telemetry(gesture_case) if row.get("event") == "load"]
    assert reloads[-1].get("historyLength") == reloads[-2].get("historyLength"), "reload added a history entry"
    record("a top pull after scrolling reloads once without adding a history entry")

    slow_case = "refresh-slow-" + run
    bounds = page_bounds(slow_case, "&delay=3")
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    drag(x, top + 160, top + 920, ms=600, settle=.8)
    drag(x, top + 160, top + 920, ms=400, settle=.4)
    wait_until(lambda: loads(slow_case) == 2, "slow reload did not complete", timeout=15)
    time.sleep(2.5)
    assert loads(slow_case) == 2
    record("pulling again during a slow reload keeps the request and adds no second load")

    # R4: a release animation that is cancelled or replaced must not leave the widget stuck
    # or hand the next pull the previous document. Both swipes run in one shell command so
    # the horizontal swipe starts immediately after the pull is released.
    rapid_case = "refresh-rapid-" + run
    bounds = page_bounds(rapid_case)
    left, top, right, bottom = bounds
    width = right - left
    x = (left + right) // 2
    horizontal_from = left + int(width * .16)
    horizontal_to = left + int(width * .74)

    def rapid_gestures():
        command = ("input swipe %d %d %d %d 520 && input swipe %d %d %d %d 100" % (
            x, top + 160, x, top + 920,
            horizontal_from, top + 260, horizontal_to, top + 260))
        subprocess.check_output(ux.ADB + ["shell", command], text=True, encoding="utf-8", timeout=30)

    rapid_gestures()
    time.sleep(1.6)
    settled = loads(rapid_case)
    assert settled in (1, 2), "rapid pull and horizontal swipe produced unexpected loads: %d" % settled
    # Either the horizontal swipe cancelled the released target (1) or the release won the
    # race and reloaded once (2); both are valid, a stuck widget or a second load is not.
    record("rapid pull then horizontal swipe leaves %d load(s), never a second reload" % settled)
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(rapid_case) == settled + 1, "top pull after the rapid gesture did not reload once")
    time.sleep(1.5)
    assert loads(rapid_case) == settled + 1, "top pull after the rapid gesture added another load"
    record("a valid top pull after the rapid gesture reloads exactly once")

    rapid_gestures()
    time.sleep(1.6)
    again = loads(rapid_case)
    assert again in (settled + 1, settled + 2), "second rapid gesture produced unexpected loads: %d" % again
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(rapid_case) == again + 1, "top pull after the second rapid gesture did not reload once")
    time.sleep(1.5)
    assert loads(rapid_case) == again + 1, "top pull after the second rapid gesture added another load"
    record("a second rapid gesture still lets the next top pull reload exactly once")

    # Stop during a pull-triggered slow reload ends that request; pulling again reloads once.
    stop_case = "refresh-stop-" + run
    bounds = page_bounds(stop_case, "&delay=4")
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    stop_label = next(iter(ux.resource_labels("cd_stop")))
    reload_label = next(iter(ux.resource_labels("cd_reload")))
    drag(x, top + 160, top + 920, ms=600, settle=.4)
    ux.expect(stop_label, timeout=6)
    ux.tap(stop_label, wait_for=reload_label, timeout=6)
    assert loads(stop_case) == 1, "a stopped pull reload committed a load before Stop took effect"
    record("Stop ends the pull-triggered slow reload before it commits")
    time.sleep(4.5)
    settled = loads(stop_case)
    assert settled in (1, 2), "stopped pull left an unexpected load count: %d" % settled
    if settled == 2:
        # The delayed response still reached the renderer before Stop took effect.
        drag(x, top + 160, top + 920, ms=600, settle=1.0)
        wait_until(lambda: loads(stop_case) == 3, "top pull after the stalled reload did not reload once", timeout=15)
        settled = 2
        record("a top pull after the stopped reload still reloads exactly once")
    else:
        drag(x, top + 160, top + 920, ms=600, settle=1.0)
        wait_until(lambda: loads(stop_case) == 2, "top pull after Stop did not reload once", timeout=15)
        record("a top pull after Stop reloads exactly once")
    time.sleep(1.5)
    assert loads(stop_case) == settled + 1, "top pull after Stop added another load"

    rail_case = "refresh-rail-" + run
    bounds = page_bounds(rail_case, "&rail=1")
    left, top, right, bottom = bounds
    width, height = right - left, bottom - top
    rail_y = top + int(height * .17)
    ux.adb("shell", "input", "swipe", str(left + int(width * .85)), str(rail_y),
           str(left + int(width * .2)), str(rail_y + 8), "500")
    time.sleep(1.0)
    wait_until(lambda: (latest(rail_case, "rail-scroll") or {}).get("railLeft", 0) > 0,
               "horizontal rail did not scroll")
    assert loads(rail_case) == 1
    record("a horizontal drag scrolls the inner rail and does not reload")

    list_case = "refresh-list-" + run
    bounds = page_bounds(list_case, "&list=1")
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    ready = wait_until(lambda: latest(list_case, "inner-ready"), "inner list was not initialized")
    start_top = ready.get("innerTop")
    assert start_top and start_top > 100, start_top
    drag(x, top + int(height * .26), top + int(height * .60), ms=800)
    wait_until(lambda: (latest(list_case, "inner-scroll") or {}).get("innerTop", start_top) < start_top,
               "inner list did not scroll on a downward drag")
    assert loads(list_case) == 1
    record("a scrolled inner list consumes the downward drag; the page does not reload")
    drag(x, top + int(height * .65), top + int(height * .65) + 560, ms=600)
    wait_until(lambda: loads(list_case) == 2, "page-level pull below the list did not reload")
    record("a pull outside the inner list still reloads the page")

    frame_case = "refresh-frame-" + run
    bounds = page_bounds(frame_case, "&frame=1")
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    frame_ready = wait_until(lambda: latest(frame_case, "frame-ready"), "inner frame was not ready")
    assert frame_ready.get("frameTop") == 600, frame_ready
    drag(x, top + int(height * .26), top + int(height * .60), ms=800)
    wait_until(lambda: (latest(frame_case, "frame-scroll") or {}).get("frameTop", 600) < 600,
               "scrollable inner frame did not consume the downward drag")
    assert loads(frame_case) == 1
    record("a scrolled inner iframe keeps the downward drag; the page does not reload")

    # A failed page shows the recovery overlay instead of a pull target.
    network_label = next(iter(ux.resource_labels("recovery_network")))
    retry_label = next(iter(ux.resource_labels("recovery_retry")))
    ux.launch("https://dead.invalid/?case=" + run)
    ux.expect(network_label, timeout=20)
    png = subprocess.check_output(ux.ADB + ["exec-out", "screencap", "-p"], timeout=20)
    screen_width, screen_height = struct.unpack(">II", png[16:24])
    drag(screen_width // 2, int(screen_height * .22), int(screen_height * .52), settle=.8)
    ux.expect(network_label, timeout=2)
    ux.expect(retry_label, timeout=2)
    record("a downward pull on the failure overlay keeps recovery in place")
    failure_case = "refresh-failure-" + run
    bounds = page_bounds(failure_case)
    left, top, right, bottom = bounds
    x = (left + right) // 2
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(failure_case) == 2, "top pull after leaving failure recovery did not reload once")
    time.sleep(1.5)
    assert loads(failure_case) == 2
    record("after leaving a failed page, a top pull reloads the fixture once")

    # Video fullscreen is its own surface: a downward drag there neither reloads the page
    # nor leaves fullscreen, and Back restores the page.
    video_case = "refresh-video-" + run
    ux.launch("http://127.0.0.1:8875/player-fixture.html?case=" + video_case)
    wait_until(lambda: latest(video_case, "loadedmetadata") is not None,
               "player fixture did not load media", timeout=25)
    ux.tap("Play fullscreen", timeout=15)
    wait_until(lambda: telemetry(video_case)[-1].get("fullscreen"), "video did not enter fullscreen", timeout=15)
    root, _ = ux.nodes()
    if ux.match(root, "Got it") is not None:
        ux.tap("Got it")
    before = telemetry(video_case)[-1]
    png = subprocess.check_output(ux.ADB + ["exec-out", "screencap", "-p"], timeout=20)
    screen_width, screen_height = struct.unpack(">II", png[16:24])
    # A left-half downward drag is the player's brightness gesture, not a tap/menu action.
    ux.adb("shell", "input", "swipe", str(screen_width // 4), str(int(screen_height * .30)),
           str(screen_width // 4), str(int(screen_height * .60)), "520")
    time.sleep(.8)
    after = telemetry(video_case)[-1]
    assert after.get("fullscreen"), "a downward drag in video fullscreen left fullscreen"
    assert after.get("sameElement") and after.get("source") == before.get("source"), \
        "a downward drag in video fullscreen replaced the video element"
    assert after.get("pauseCount") == before.get("pauseCount"), \
        "a downward drag in video fullscreen paused playback"
    record("a downward drag in video fullscreen neither leaves fullscreen nor reloads the page")
    ux.adb("shell", "input", "keyevent", "4")
    wait_until(lambda: not telemetry(video_case)[-1].get("fullscreen"), "Back did not exit video fullscreen", 10)
    time.sleep(.8)
    record("leaving video fullscreen returns to the page")
    # Video fullscreen asks for sensor-landscape; the emulator's accessibility automation can
    # persist the rotated user_rotation while that request is active. Restore portrait so the
    # remaining checks (and the rest of the suite) run in the layout they measure.
    for key in ("accelerometer_rotation", "user_rotation"):
        if ux.adb("shell", "settings", "get", "system", key).strip() != "0":
            ux.adb("shell", "settings", "put", "system", key, "0")

    def portrait():
        found = re.search(r"cur=(\d+)x(\d+)", ux.adb("shell", "dumpsys", "window", "displays"))
        return found is not None and int(found.group(1)) < int(found.group(2))

    wait_until(portrait, "rotation did not return to portrait", 10)

    # Browser fullscreen enlarges the page box; pull refresh stays available before and after.
    fullscreen_case = "refresh-fullscreen-" + run
    page_bounds(fullscreen_case)
    exit_fullscreen_label = next(iter(ux.resource_labels("browser_fullscreen_exit")))
    ux.menu_item(next(iter(ux.resource_labels("browser_fullscreen"))))
    ux.expect(exit_fullscreen_label, timeout=10)
    bounds = wait_until(visible_web, "WebView is not visible in browser fullscreen", 10)
    left, top, right, bottom = bounds
    x = (left + right) // 2
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(fullscreen_case) == 2, "browser fullscreen top pull did not reload once")
    time.sleep(1.5)
    assert loads(fullscreen_case) == 2
    record("browser fullscreen: a top pull reloads the page exactly once")
    ux.tap(exit_fullscreen_label)
    ux.expect(exit_fullscreen_label, present=False)
    bounds = wait_until(visible_web, "WebView did not return after leaving browser fullscreen", 10)
    left, top, right, bottom = bounds
    x = (left + right) // 2
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(fullscreen_case) == 3, "top pull after leaving browser fullscreen did not reload once")
    time.sleep(1.5)
    assert loads(fullscreen_case) == 3
    record("after leaving browser fullscreen, a top pull still reloads exactly once")

    # R3: the other address-bar placement and dark appearance use the same pull path.
    ux.open_settings("外观与操作")
    scroll_to("Address bar position")
    ux.tap("Address bar position"); ux.tap("Bottom")
    scroll_to("App theme")
    ux.tap("App theme"); ux.tap("Dark")
    leave_settings()
    dark_case = "refresh-dark-" + run
    bounds = page_bounds(dark_case)
    left, top, right, bottom = bounds
    x, height = (left + right) // 2, bottom - top
    drag(x, top + 160, top + 920)
    wait_until(lambda: loads(dark_case) == 2, "dark theme and bottom address bar pull did not reload")
    screenshot("pull-bottom-dark")
    record("dark theme and bottom address bar still reload on a top pull")
    ux.open_settings("外观与操作")
    scroll_to("Address bar position")
    ux.tap("Address bar position"); ux.tap("Top")
    scroll_to("App theme")
    ux.tap("App theme"); ux.tap("System default")
    leave_settings()
    record("restored the top address bar and system theme")
    set_pull(False)
    assert loads(dark_case) == 2
    record("restored pull-to-refresh off after the layout checks")


created_scripts = []
initial_thread_count = None
initial_limits = None


def main(argv=None):
    global args, sdk, output, checks, initial_thread_count, initial_limits
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.purebrowser")
    parser.add_argument("--section", choices=("all", "navigation", "downloads", "layout", "rate-limit"),
                        default="all", help="Run one independent scenario; all retains the complete checks")
    args = parser.parse_args(argv)
    assert args.serial.startswith("emulator-"), "Use a dedicated emulator"
    ux.ADB = ["adb", "-s", args.serial]
    ux.PACKAGE = args.package
    sdk = ux.adb("shell", "getprop", "ro.build.version.sdk")
    output = ROOT / "results"
    output.mkdir(exist_ok=True)
    checks = []
    created_scripts.clear()
    initial_thread_count = None
    initial_limits = None
    restore_limits = False
    original = {key: ux.adb("shell", "settings", "get", "system", key)
                for key in ("font_scale", "user_rotation", "accelerometer_rotation")}
    apk = ux.adb("shell", "pm", "path", ux.PACKAGE).partition(":")[2].strip()
    result = {"section": args.section, "package": ux.PACKAGE, "checks": checks, "passed": False,
              "apkSha256": ux.adb("shell", "sha256sum", apk).split()[0]}
    started = time.monotonic()
    scenario_ok = False
    reverse_created = False
    try:
        ux.adb("shell", "settings", "put", "system", "font_scale", "1.0")
        ux.adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
        ux.adb("shell", "settings", "put", "system", "user_rotation", "0")
        if not ux.reverse_mapped(8875):
            ux.adb("reverse", "--no-rebind", "tcp:8875", "tcp:8875")
            reverse_created = True
        if args.section in ("all", "navigation"):
            navigation_checks()
            pull_refresh_checks()
        if args.section in ("all", "downloads", "rate-limit"):
            restore_limits = True
            prepare_download_limits()
            if args.section in ("all", "rate-limit"):
                rate_limit_check()
            if args.section in ("all", "downloads"):
                finish_download_preferences()
                # Its finally block already restored and verified the slider. The layout
                # phase that follows may navigate away from download settings.
                initial_thread_count = None
                restore_limits = False
        if args.section in ("all", "layout"):
            layout_checks()
        scenario_ok = True
    except BaseException as error:
        result["error"] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        errors = ux.run_cleanup(settings_cleanup_steps(
            original, reverse_created, output, sdk, args.section, initial_thread_count, restore_limits))
        result["cleanupErrors"] = errors
        result["passed"] = scenario_ok and not primary and not errors
        result["seconds"] = round(time.monotonic() - started, 1)
        suffix = "" if args.section == "all" else "-" + args.section
        (output / ("api" + sdk + "-settings" + suffix + ".json")).write_text(
            json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        if errors:
            print("CLEANUP FAILED:", json.dumps(errors, ensure_ascii=False), flush=True)
            if not primary:
                raise AssertionError("Settings cleanup failed: " + json.dumps(errors, ensure_ascii=False))


if __name__ == "__main__":
    main()
