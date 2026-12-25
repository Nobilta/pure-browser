#!/usr/bin/env python3
"""Signed APK regression for user scripts, subscription updates, dialogs and cast entry.

Run qa-server.py first, except for the self-contained large_scripts section.
Uses real browser UI and local fixture telemetry, never
release-only test hooks. The named Pure QA list/scripts are test data only.
"""
import argparse
import base64
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("ux", ROOT / "tools/emulator-ux.py")
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def check_isolated_normal_visit(events, expected_url, baseline):
    """Prove one normal page, not background telemetry, supplied exactly one stored visit."""
    reports = [row for row in events if "storageCount" in row]
    foreign = {row.get("url") for row in reports if row.get("url") != expected_url}
    assert not foreign, "Background pages polluted the isolated storage case: " + repr(foreign)
    current = [row for row in reports if row.get("url") == expected_url]
    assert current, "The isolated normal page did not report storage"
    excess = [row["storageCount"] for row in current if row["storageCount"] > baseline + 1]
    assert not excess, "Normal storage increased more than once before settling: " + repr(excess)
    latest = current[-1]
    assert latest["storageCount"] == baseline + 1, {
        "baseline": baseline, "observed": latest["storageCount"], "expected": baseline + 1}
    return latest


def restore_setting(ux, key, value):
    if value in (None, "", "null"):
        ux.adb("shell", "settings", "delete", "system", key)
    else:
        ux.adb("shell", "settings", "put", "system", key, value)


def read_filter_mode(base):
    """Read qa-server FILTER_MODE without changing it (qa-server has no GET mode endpoint)."""
    try:
        with urllib.request.urlopen(base + "__filter-list", timeout=5) as response:
            etag = response.headers.get("ETag", "")
            match = re.fullmatch(r'"pure-(valid|updated|invalid)"', etag)
            if match:
                return match.group(1)
            return None
    except urllib.error.HTTPError as error:
        return "offline" if error.code == 503 else None
    except OSError:
        return None


def environment_cleanup(ux, rotation, font, acceleration, reverse_created,
                        filter_restore=None, port=8875):
    """Restore rotation, sensor, font scale, filter mode and owned reverse independently."""
    steps = [
        ("accelerometer-rotation", lambda: restore_setting(ux, "accelerometer_rotation", rotation["accelerometer_rotation"])),
        ("user-rotation", lambda: restore_setting(ux, "user_rotation", rotation["user_rotation"])),
        ("font-scale", lambda: restore_setting(ux, "font_scale", font)),
    ]
    if acceleration:
        steps.append(("acceleration", lambda: ux.adb("emu", "sensor", "set", "acceleration", acceleration)))
    if filter_restore is not None:
        steps.append(("filter-mode", filter_restore))
    if reverse_created:
        steps.append(("reverse", lambda: ux.adb("reverse", "--remove", "tcp:" + str(port))))
    cleanup_errors = ux.run_cleanup(steps)

    unconfirmed = []
    for key, expected in (("accelerometer_rotation", rotation["accelerometer_rotation"]),
                          ("user_rotation", rotation["user_rotation"])):
        try:
            observed = ux.adb("shell", "settings", "get", "system", key).strip()
            if observed != expected and not (expected in ("", "null") and observed in ("", "null")):
                unconfirmed.append(key)
        except Exception:
            unconfirmed.append(key)
    if reverse_created:
        try:
            if ux.reverse_mapped(port):
                unconfirmed.append("reverse tcp:" + str(port))
        except Exception:
            unconfirmed.append("reverse tcp:" + str(port))
    failed_steps = {item["step"] for item in cleanup_errors}
    if "filter-mode" in failed_steps:
        unconfirmed.append("filter-mode")
    if "acceleration" in failed_steps:
        unconfirmed.append("acceleration")
    return cleanup_errors, unconfirmed


class Regression:
    def __init__(self, serial, section, output=None, skip_large_editor=False):
        ux.ADB = ["adb", "-s", serial]
        self.serial, self.section = serial, section
        self.skip_large_editor = skip_large_editor
        self.skipped = []
        self.cleanup_errors = []
        self.unconfirmed = []
        self.sdk = ux.adb("shell", "getprop", "ro.build.version.sdk")
        self.case = "api" + self.sdk + "-features-" + str(int(time.time()))
        self.base = "http://127.0.0.1:8875/"
        self.since = 0
        self.checks = []
        self.output = Path(output) if output else ROOT / "results"
        self.output.mkdir(parents=True, exist_ok=True)
        apk = ux.adb("shell", "pm", "path", ux.PACKAGE).partition(":")[2].strip()
        self.apk_hash = ux.adb("shell", "sha256sum", apk).split()[0]

    def record(self, message, **details):
        self.checks.append({"check": message, **details})
        print("PASS:", message, json.dumps(details, ensure_ascii=False), flush=True)

    def snapshot(self, name):
        ux.snapshot((self.output / ('api' + self.sdk + '-features-' + name)).with_suffix(''))

    def page(self, extra=""):
        self.since = time.time()
        self.expected_url = self.base + "feature-fixture.html?case=" + self.case + "&visit=" + str(time.time_ns()) + extra
        ux.launch(self.expected_url)

    def wait(self, predicate, timeout=15):
        deadline = time.monotonic() + timeout
        latest = None
        while time.monotonic() < deadline:
            events = json.load(urllib.request.urlopen(self.base + "__state?case=" + self.case, timeout=5))
            latest = next((row for row in reversed(events) if row.get("url") == self.expected_url), None)
            if latest and latest["receivedAt"] > self.since and predicate(latest):
                return latest
            time.sleep(.3)
        raise AssertionError("Feature condition failed: " + json.dumps(latest))

    def back(self):
        ux.adb("shell", "input", "keyevent", "4")
        time.sleep(.6)

    def click(self, node):
        x1, y1, x2, y2 = ux.bounds(node)
        ux.adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))
        time.sleep(.5)

    def named_switch(self, root, label):
        # Compose exposes the state on the row and its name as text or a description.
        # A few pixels of a clipped switch are not a usable touch target.
        for node in root.iter("node"):
            if node.get("checkable") != "true":
                continue
            for child in node.iter("node"):
                if (child.get("content-desc") not in ux.labels(label)
                        and child.get("text") not in ux.labels(label)) or not ux.visible(child):
                    continue
                x1, y1, x2, y2 = ux.bounds(child)
                if min(x2 - x1, y2 - y1) >= 24:
                    return node, child
        return None

    def card(self, label, action=None):
        for forward in (True, False):
            previous = None
            unchanged = 0
            for _ in range(10):
                root, _ = ux.nodes()
                containers = [n for n in root.iter("node") if any(c.get("text") in ux.labels(label) for c in n.iter("node"))
                              and self.named_switch(n, label) is not None
                              and (action is None or ux.match(n, action) is not None)]
                if containers:
                    return min(containers, key=lambda n: len(list(n.iter("node"))))
                visible = [(n.get("text"), n.get("bounds")) for n in root.iter("node") if ux.visible(n) and n.get("text")]
                regions = [n for n in root.iter("node") if n.get("scrollable") == "true" and ux.visible(n)]
                if not regions:
                    # A dismissing dialog can still own the active window. Do not
                    # interpret that unchanged hierarchy as the end of the list.
                    previous = None
                    unchanged = 0
                    time.sleep(.3)
                    continue
                unchanged = unchanged + 1 if visible == previous else 0
                if unchanged >= 2:
                    break
                previous = visible
                # Swipe inside the actual list; sheet/window bounds can include a
                # header or an IME transition and are not reliable gesture targets.
                region = max(regions, key=lambda n: ux.bounds(n)[3] - ux.bounds(n)[1])
                x1, y1, x2, y2 = ux.bounds(region)
                start, end = (.9, .35) if forward else (.35, .9)
                ux.adb("shell", "input", "swipe", str((x1+x2)//2), str(int(y1+(y2-y1)*start)),
                       str((x1+x2)//2), str(int(y1+(y2-y1)*end)), "500")
                time.sleep(.6)
        raise AssertionError("Card missing: " + label)

    def set_switch(self, label, checked, wait_for_filter=False):
        card = self.card(label)
        switch, target = self.named_switch(card, label)
        for _ in range(3):
            if switch.get("checked") == str(checked).lower():
                break
            assert switch.get("enabled") == "true", "Switch disabled: " + label
            self.click(target)
            # A swallowed tap must not silently continue: re-read the switch
            # and retry, so the following navigation always tests the
            # requested state.
            time.sleep(.8)
            if wait_for_filter:
                self.filter_idle(label)
            card = self.card(label)
            switch, target = self.named_switch(card, label)
        assert switch.get("checked") == str(checked).lower(), "Switch did not apply: " + label

    def card_action(self, label, action):
        # LazyColumn only exposes visible card content. Looking for an action in a
        # parent container can accidentally select a neighboring card when the
        # target card's buttons are just below the viewport.
        variants = ux.labels(label)
        action_variants = ux.labels(action)
        for forward in (True, False):
            for _ in range(12):
                root, _ = ux.nodes()
                titles = [n for n in root.iter("node") if ux.visible(n) and
                          (n.get("text") in variants or n.get("content-desc") in variants)]
                actions = [n for n in root.iter("node") if ux.visible(n) and
                           (n.get("text") in action_variants or n.get("content-desc") in action_variants)]
                for title in titles:
                    ty = (ux.bounds(title)[1] + ux.bounds(title)[3]) // 2
                    nearby = [n for n in actions if (ux.bounds(n)[1] + ux.bounds(n)[3]) // 2 >= ty and
                              (ux.bounds(n)[1] + ux.bounds(n)[3]) // 2 - ty <= 560]
                    if nearby:
                        self.click(min(nearby, key=lambda n: (ux.bounds(n)[1] + ux.bounds(n)[3]) // 2 - ty))
                        return
                regions = [n for n in root.iter("node") if n.get("scrollable") == "true" and ux.visible(n)]
                if not regions:
                    time.sleep(.3)
                    continue
                region = max(regions, key=lambda n: ux.bounds(n)[3] - ux.bounds(n)[1])
                x1, y1, x2, y2 = ux.bounds(region)
                start, end = (.88, .38) if forward else (.38, .88)
                ux.adb("shell", "input", "swipe", str((x1+x2)//2), str(int(y1+(y2-y1)*start)),
                       str((x1+x2)//2), str(int(y1+(y2-y1)*end)), "450")
                time.sleep(.5)
        raise AssertionError("Card action missing: " + label + " / " + action)

    def open_details(self, label):
        # The script card has no separate details action: the whole card is the tap target.
        card = self.card(label)
        names = [n for n in card.iter("node") if ux.visible(n) and n.get("text") in ux.labels(label)]
        assert names, "Name row missing: " + label
        self.click(names[0])

    def input(self, index, text, masked=False):
        fields = [n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText" and ux.visible(n)]
        self.click(fields[index])
        ux.set_text(text)
        displayed = "•" * len(text) if masked else text
        assert any(n.get("class") == "android.widget.EditText" and n.get("text") == displayed
                   for n in ux.nodes()[0].iter("node")), "Text input was not entered completely"

    def delete_script(self, name):
        self.open_details(name)
        ux.tap(ux._translations[0]["cd_delete"])
        self.confirm_delete()

    def confirm_delete(self):
        matches = [n for n in ux.nodes()[0].iter("node") if ux.visible(n) and n.get("text") in ux.labels("删除")]
        self.click(matches[-1])  # The dialog title has the same text as the action.

    def enter_source(self, source):
        deadline = time.monotonic() + 10
        while True:
            field = next((n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText" and ux.visible(n)), None)
            if field is not None: break
            assert time.monotonic() < deadline, "Source editor did not open"
            time.sleep(.2)
        self.click(field)
        encoded = base64.b64encode(source.encode()).decode()
        last_error = None
        for attempt in range(3):
            try:
                ux.adb("shell", "env", "CLASSPATH=" + ux.UI_PROBE, "app_process", "-Xusejit:false", "/system/bin",
                       "com.purebrowser.validation.FastUiDump", "setText", encoded)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                # An IME transition can temporarily hide the accessibility root. The
                # shell helper may die after performing the action, so verify the real
                # field before retrying this idempotent replacement.
                last_error = error
            time.sleep(.25)
            fields = [n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText"]
            if any(n.get("text") == source for n in fields):
                return
            print("Retrying source entry after UI helper interruption:", attempt + 1, flush=True)
            time.sleep(.35)
        raise AssertionError("Script source was not entered completely") from last_error

    def imports(self):
        self.page()
        ux.open_settings("油猴脚本")
        ux.tap(ux._translations[0]["script_paste"])
        self.enter_source("// ==UserScript==\n// @name Pure paste fixture\n// @namespace pure.validation\n"
                          "// @match http://127.0.0.1/feature-fixture.html*\n// @grant none\n"
                          "// @run-at document-end\n// ==/UserScript==\n"
                          "document.documentElement.dataset.pasted='yes';")
        self.back()
        ux.tap(ux._translations[0]["script_preview"])
        root, _ = ux.nodes()
        ux.tap("替换脚本" if ux.match(root, "替换脚本") is not None else "安装脚本")
        self.page()
        self.wait(lambda s: s.get("pasted") == "yes")
        self.record("pasted source is reviewed, installed and executed")
        document = "PureDOM-" + self.case + ".user.js"
        ux.push_download_document(ROOT / "fixtures/feature-dom.user.js", document)
        try:
            ux.open_settings("油猴脚本")
            ux.tap(ux._translations[0]["script_import_file"])
            ux.choose_download_document(document)
            ux.expect("Pure DOM fixture")
        finally:
            ux.adb("shell", "rm", "-f", "/sdcard/Download/" + document)
        self.snapshot("file-import-preview")
        root, _ = ux.nodes()
        ux.tap("替换脚本" if ux.match(root, "替换脚本") is not None else "安装脚本")
        self.page()
        self.wait(lambda s: s["domReady"] != "")
        self.record("system file picker imports and executes a local user script")
        for name in ["Pure paste fixture", "Pure DOM fixture"]:
            ux.open_settings("油猴脚本")
            self.delete_script(name)
            self.page()

    def large_scripts(self):
        """Exercise sources above 1 MiB through HTTP, the source editor and SAF on the installed APK."""
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        import threading
        import tempfile

        names = {kind: "Pure large " + kind + " " + self.case for kind in ("url", "paste", "file")}
        seen = {kind: threading.Event() for kind in names}
        def header(kind, grant="none"):
            return ("// ==UserScript==\n// @name " + names[kind] + "\n// @namespace pure.validation\n"
                    "// @match http://127.0.0.1/*\n// @grant " + grant + "\n"
                    "// @run-at document-end\n// ==/UserScript==\n")
        def report(kind):
            return "fetch('/seen?" + kind + "');"
        # Accessibility returns at most 100,000 text characters. Verify the whole
        # editor payload at execution time, beyond the prefix visible to UI dumps.
        paste = (header("paste") + "const largeInput = '" + "汉" * 360_000 + "';\n"
                 "if (largeInput.length === 360000 && !/[^汉]/.test(largeInput)) " + report("paste"))
        sources = {
            "url": header("url") + "/*" + "x" * (2 * 1024 * 1024) + "*/\n" + report("url"),
            "paste": paste,
            "file": header("file") + "/*" + "x" * (2 * 1024 * 1024) + "*/\n" + report("file"),
        }

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path.startswith("/seen?"):
                    event = seen.get(self.path.split("?", 1)[1])
                    if event is not None: event.set()
                    self.send_response(204); self.end_headers(); return
                script = self.path == "/large.user.js"
                body = (sources["url"] if script else
                        "<html><body><h1>Large script fixture</h1></body></html>").encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/javascript" if script else "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers(); self.wfile.write(body)

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        worker = threading.Thread(target=server.serve_forever, daemon=True); worker.start()
        port = server.server_address[1]
        base = "http://127.0.0.1:" + str(port)
        remote = "/sdcard/Download/PureLarge-" + self.case + ".user.js"
        installed = []
        reverse_created = False
        def page():
            ux.launch(base + "/page?visit=" + str(time.time_ns()))
        try:
            reverse_created = ux.acquire_reverse(port)
            page()
            ux.open_settings("油猴脚本")
            ux.tap(ux._translations[0]["script_import_url"])
            self.enter_source(base + "/large.user.js")
            self.back(); ux.tap(ux._translations[0]["script_review"])
            self.confirm_script_preview(); installed.append("url")
            page(); assert seen["url"].wait(15), "HTTP source tail did not execute"
            self.record("HTTP imports and executes a source above 1 MiB", bytes=len(sources["url"].encode()))

            if self.skip_large_editor:
                skipped = {"check": "Source editor accepts and executes multibyte UTF-8 above 1 MiB",
                           "reason": "Explicit --skip-large-editor: Android Binder limits single input; chunked clipboard input cannot be reliably synchronized on this device."}
                self.skipped.append(skipped)
                print("SKIP:", json.dumps(skipped), flush=True)
            else:
                ux.open_settings("油猴脚本")
                ux.tap(ux._translations[0]["script_paste"])
                self.enter_source("")
                with tempfile.TemporaryDirectory() as directory:
                    local = Path(directory) / "source.txt"
                    local.write_text(paste, encoding="utf-8")
                    ux.adb("push", str(local), "/data/local/tmp/pure-large-source.txt")
                print(ux.adb("shell", "env", "CLASSPATH=" + ux.UI_PROBE, "app_process", "-Xusejit:false", "/system/bin",
                             "com.purebrowser.validation.FastUiDump", "pasteTextFile", "/data/local/tmp/pure-large-source.txt"), flush=True)
                deadline = time.monotonic() + 20
                while True:
                    fields = [n.get("text", "") for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText"]
                    if any(text == paste or text == paste[:100_000] for text in fields): break
                    assert time.monotonic() < deadline, "Editor source was incomplete: " + repr([len(text) for text in fields])
                    time.sleep(.2)
                self.back(); ux.tap(ux._translations[0]["script_preview"])
                ux.expect(names["paste"], timeout=15)
                self.confirm_script_preview(); installed.append("paste")
                page(); assert seen["paste"].wait(15), "Pasted source tail did not execute"
                self.record("Source editor accepts and executes multibyte UTF-8 above 1 MiB", bytes=len(paste.encode()))
            with tempfile.TemporaryDirectory() as directory:
                local = Path(directory) / "large.user.js"
                local.write_text(sources["file"], encoding="utf-8")
                ux.push_download_document(local, remote.rsplit("/", 1)[1])
            ux.open_settings("油猴脚本")
            ux.tap(ux._translations[0]["script_import_file"])
            ux.choose_download_document(remote.rsplit("/", 1)[1])
            self.confirm_script_preview(); installed.append("file")
            page(); assert seen["file"].wait(15), "SAF source tail did not execute"
            self.record("SAF imports and executes a source above 1 MiB", bytes=len(sources["file"].encode()))
            ux.adb("shell", "am", "force-stop", ux.PACKAGE)
            for event in seen.values(): event.clear()
            page()
            assert all(seen[kind].wait(15) for kind in installed), "Large scripts did not survive process restart"
            self.record("All installed large scripts reload and execute after process restart", scripts=installed.copy())
            self.snapshot("large-scripts")
        except Exception:
            self.snapshot("large-scripts-failure")
            raise
        finally:
            primary = sys.exc_info()[0] is not None

            def delete_one(kind):
                ux.adb("shell", "am", "force-stop", ux.PACKAGE)
                page(); ux.open_settings("油猴脚本")
                self.delete_script(names[kind])

            steps = [("script:" + kind, lambda kind=kind: delete_one(kind)) for kind in installed]
            steps += [
                ("device-files", lambda: ux.adb("shell", "rm", "-f", remote, "/data/local/tmp/pure-large-source.txt")),
                ("server-shutdown", server.shutdown),
                ("server-close", server.server_close),
                ("server-join", lambda: worker.join(timeout=3)),
            ]
            if reverse_created:
                steps.append(("reverse", lambda: ux.adb("reverse", "--remove", "tcp:" + str(port))))
            errors = ux.run_cleanup(steps)
            self.cleanup_errors.extend(errors)
            if errors and not primary:
                raise AssertionError("Large-script cleanup failed: " + json.dumps(errors, ensure_ascii=False))

    def script_input(self):
        """Real IME and large-font regression for source draft/preview ownership."""
        original_font = ux.adb("shell", "settings", "get", "system", "font_scale").strip()
        original_locale = ux.adb("shell", "cmd", "locale", "get-app-locales", ux.PACKAGE).split("[")[1].split("]")[0]
        source = ("// ==UserScript==\n// @name Import draft fixture\n// @namespace pure.validation\n"
                  "// @match https://example.com/*\n// @grant none\n// ==/UserScript==\n"
                  "console.log('保留草稿 / keep draft');")
        def actions(*keys):
            deadline = time.monotonic() + 5
            while True:
                root, raw = ux.nodes()
                ime_tops = [int(y) for y in re.findall(r"type=ime frame=\[\d+,(\d+)\]\[\d+,\d+\][^\n]*visible=true",
                                                      ux.adb("shell", "dumpsys", "window")) if int(y) > 0]
                failures = []
                for key in keys:
                    node = ux.match(root, ux._translations[0][key])
                    buttons = [n for n in root.iter("node") if n.get("clickable") == "true"
                               and ux.match(n, ux._translations[0][key]) is not None]
                    if node is None or not ux.visible(node) or not buttons:
                        failures.append("Dialog action hidden: " + key)
                    elif ime_tops:
                        button = min(buttons, key=lambda n: len(list(n.iter("node"))))
                        if ux.bounds(button)[3] > min(ime_tops):
                            failures.append("Dialog action partly behind keyboard: " + key + " " + str(ux.bounds(button)) + " IME " + str(ime_tops))
                if not failures: return root
                if time.monotonic() >= deadline:
                    self.snapshot("draft-failure")
                    raise AssertionError("; ".join(failures))
                time.sleep(.2)  # Wait for the IME/error-content layout transition.
        def retained_source():
            deadline = time.monotonic() + 8
            while True:
                fields = [n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText"]
                if any(n.get("text") == source for n in fields): return
                if time.monotonic() >= deadline:
                    self.snapshot("draft-retention-failure")
                    raise AssertionError("Returning to source discarded the draft")
                time.sleep(.2)
        def show_keyboard():
            field = next(n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText")
            ux.tap_node(field)
            deadline = time.monotonic() + 8
            while "mInputShown=true" not in ux.adb("shell", "dumpsys", "input_method"):
                assert time.monotonic() < deadline, "Real keyboard did not open"
                time.sleep(.2)
        try:
            for locale in ("en", "zh-CN", "zh-TW"):
                for scale in ("1.0", "2.0"):
                    ux.adb("shell", "am", "force-stop", ux.PACKAGE)
                    ux.adb("shell", "cmd", "locale", "set-app-locales", ux.PACKAGE, "--locales", locale)
                    ux.adb("shell", "settings", "put", "system", "font_scale", scale)
                    ux.launch()
                    ux.open_settings("油猴脚本")
                    ux.tap(ux._translations[0]["script_paste"])
                    self.enter_source(source)
                    show_keyboard()
                    actions("script_preview", "cd_back")
                    self.snapshot("draft-" + locale + "-" + scale)
                    ux.tap(ux._translations[0]["script_preview"])
                    actions("script_install", "script_continue_editing")
                    ux.tap(ux._translations[0]["script_continue_editing"])
                    retained_source()
                    ux.tap(ux._translations[0]["cd_back"])
                    ux.tap(ux._translations[0]["script_discard_confirm"])
                    ux.expect(ux._translations[0]["script_import_url"])
                    ux.tap(ux._translations[0]["script_paste"])
                    ux.expect(ux._translations[0]["script_preview"])
                    field = next(n for n in ux.nodes()[0].iter("node") if n.get("class") == "android.widget.EditText")
                    assert not field.get("text"), "Discarded source was restored"
                    self.enter_source("invalid source")
                    ux.tap(ux._translations[0]["script_preview"])
                    ux.expect(ux._translations[0]["script_invalid_source"])
                    show_keyboard()
                    actions("script_preview", "cd_back")
                    self.snapshot("draft-error-" + locale + "-" + scale)
                    # Cancelling while the IME is visible must reach the manager.
                    ux.tap(ux._translations[0]["cd_back"])
                    ux.tap(ux._translations[0]["script_discard_confirm"])
                    ux.expect(ux._translations[0]["script_import_url"])
                    ux.expect(ux._translations[0]["script_invalid_source"], present=False)
                    self.record("Preview retains edits, confirmed discard clears them with or without the IME", locale=locale, fontScale=scale)
        finally:
            primary = sys.exc_info()[0] is not None
            def restore_locale():
                command = ["shell", "cmd", "locale", "set-app-locales", ux.PACKAGE]
                if original_locale:
                    command += ["--locales", original_locale]
                ux.adb(*command)
            errors = ux.run_cleanup([
                ("force-stop", lambda: ux.adb("shell", "am", "force-stop", ux.PACKAGE)),
                ("font-scale", lambda: restore_setting(ux, "font_scale", original_font)),
                ("locale", restore_locale),
            ])
            if errors and not primary:
                raise AssertionError("Script-input cleanup failed: " + json.dumps(errors, ensure_ascii=False))

    def confirm_script_preview(self):
        previous = None
        deadline = time.monotonic() + 10
        while True:
            root, _ = ux.nodes()
            node = ux.match(root, "替换脚本")
            if node is None:
                node = ux.match(root, "安装脚本")
            current = ux.bounds(node) if node is not None and node.get("enabled") == "true" else None
            # A short preview moves as its dialog enters; the label can exist
            # before its screen coordinates settle. Inject one tap at rest.
            if current is not None and current == previous:
                self.click(node)
                break
            assert time.monotonic() < deadline, "Script preview action did not settle"
            previous = current
            time.sleep(.3)
        ux.expect("油猴脚本")

    def scripts(self):
        self.page()
        ux.tap("Install storage fixture")
        ux.expect("Pure storage fixture")
        self.snapshot("script-preview")
        self.confirm_script_preview()
        root, _ = ux.nodes()
        legacy = ux.match(root, ux._translations[0]["script_old_webview"]) is not None
        if not legacy:
            self.set_switch("Pure storage fixture", True)
        self.record("script links require review before installation", legacyWebView=legacy)
        self.page()
        if not legacy:
            first = self.wait(lambda s: s["storageCount"] > 0 and s["dependency"] == "dependency-ok" and s["styleApplied"])
            count = first["storageCount"]
            self.page()
            second = self.wait(lambda s: s["storageCount"] > count)
            ux.adb("shell", "am", "force-stop", ux.PACKAGE)
            self.page()
            third = self.wait(lambda s: s["storageCount"] > second["storageCount"])
            self.record("GM values and required library survive reload and process restart", visits=third["storageCount"])
            self.page("&excluded=1")
            self.wait(lambda s: s["ready"] == "complete" and s["storageCount"] == 0)
            self.record("excluded page does not execute the storage script")
        else:
            self.wait(lambda s: s["ready"] == "complete" and s["storageCount"] == 0)
            self.record("old WebView leaves privileged storage scripts unexecuted")
        self.page()
        ux.tap("Install DOM fixture")
        self.confirm_script_preview()
        # Replacement preserves the user's enabled state, including a previous
        # interrupted regression that stopped just after disabling this fixture.
        self.set_switch("Pure DOM fixture", True)
        self.page()
        start = self.wait(lambda s: s["domReady"] != "")
        assert start["domReady"] == ("complete" if legacy else "loading"), start
        self.record("document-start script uses the detected WebView capability", observedReadyState=start["domReady"])
        self.since = time.time()
        self.expected_url = self.base + "feature-fixture.html?case=" + self.case + "&popup=1"
        ux.launch(self.base + "feature-popup-fixture.html?case=" + self.case + "&popup=1")
        ux.tap("Open script fixture in new tab")
        popup = self.wait(lambda s: s.get("popup") and s["domReady"] != "" and (legacy or s["storageCount"] > start["storageCount"]))
        assert popup["domReady"] == ("complete" if legacy else "loading"), popup
        if legacy:
            assert popup["storageCount"] == 0
        else:
            assert popup["dependency"] == "dependency-ok" and popup["styleApplied"]
        self.record("popup transport preserves script timing and supported GM storage", legacyWebView=legacy)
        ux.open_settings("油猴脚本")
        self.set_switch("Pure DOM fixture", False)
        self.snapshot("script-list")
        self.page()
        self.wait(lambda s: s["ready"] == "complete" and s["domReady"] == "")
        self.record("disabled script stops on the next navigation")
        ux.open_settings("油猴脚本")
        self.set_switch("Pure DOM fixture", True)
        self.page()
        # Settle first: the storage script reads its value asynchronously, so a count sampled the
        # instant the page reports can be one visit behind the one that is actually stored.
        before_private = self.wait(lambda s: s["ready"] == "complete" and s["domReady"] != ""
                                   and (legacy or s["storageCount"] > 0))
        baseline = before_private["storageCount"]
        if not legacy:
            # Leaving private mode reloads the selected normal document. Park on the
            # storage script's excluded URL so that restoration cannot add a visit.
            self.page("&excluded=1")
            self.wait(lambda s: s["ready"] == "complete" and s["domReady"] != "" and s["storageCount"] == 0)
        ux.menu_item(ux._translations[0]["menu_incognito_short"])
        self.page()
        # Scripts run in incognito too. What must not cross the boundary is their own stored data:
        # a private session starts from no GM values (so the storage fixture counts its first visit
        # as the first one), and on a WebView without document-start support the privileged script
        # still stays out while the DOM one runs.
        private = self.wait(lambda s: s["ready"] == "complete" and s["domReady"] != ""
                            and s["storageCount"] == (0 if legacy else 1))
        self.record("incognito runs user scripts against a session-only GM store", visits=private["storageCount"])
        ux.menu_item(ux._translations[0]["menu_incognito_exit_short"])
        if not legacy:
            # Use a fresh telemetry case and URL so no earlier/background normal page can
            # supply this sample. This single normal navigation must add exactly one visit;
            # a larger jump includes writes from outside the post-private scenario.
            self.case += "-normal-after-private"
            self.page("&storageIsolation=normal-after-private")
        else:
            self.page()
        self.wait(lambda s: s["domReady"] != "")
        if not legacy:
            after = self.wait(lambda s: s["storageCount"] == baseline + 1)
            events = json.load(urllib.request.urlopen(self.base + "__state?case=" + self.case, timeout=5))
            after = check_isolated_normal_visit(events, self.expected_url, baseline)
            self.record("private GM writes never reached the normal session's store",
                        visits=after["storageCount"], normalIncrement=after["storageCount"] - baseline)
        ux.tap("Install unsupported fixture")
        self.confirm_script_preview()
        card = self.card("Pure unsupported fixture")
        switch = next(n for n in card.iter("node") if n.get("checkable") == "true")
        assert switch.get("checked") == "false" and switch.get("enabled") == "false"
        self.record("unsupported GM API is explained and kept disabled")
        self.snapshot("unsupported-script")
        for name in ["Pure unsupported fixture", "Pure DOM fixture", "Pure storage fixture"]:
            self.page()
            ux.open_settings("油猴脚本")
            self.delete_script(name)
        self.page()
        self.wait(lambda s: s["ready"] == "complete" and s["domReady"] == "" and s["storageCount"] == 0)
        self.record("deleting scripts removes execution and stored data")

    def filter_mode(self, value):
        request = urllib.request.Request(self.base + "__filter-mode?value=" + value, data=b"", method="POST")
        urllib.request.urlopen(request, timeout=5).close()

    def filter_settings(self):
        ux.open_settings("广告过滤")
        ux.expect("自动更新规则")

    def filter_idle(self, label="Pure QA", timeout=60):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            root, _ = ux.nodes()
            action = ux.match(root, ux._translations[0]['filter_add_action'])
            if action is None or not ux.visible(action):
                ux.swipe(root, downward=True)
                continue
            parents = {child: parent for parent in root.iter('node') for child in parent}
            # Subscription switches intentionally remain usable during downloads. The Add
            # action, unlike those switches, reflects the whole subscription update job.
            while action is not None and action.get('clickable') != 'true' and action.get('enabled') != 'false':
                action = parents.get(action)
            if action is not None and action.get('enabled') == 'true': return
            time.sleep(.25)
        raise AssertionError("Filter update remained busy")

    def bundled_filters(self):
        defaults = {"CJX Annoyance": True, "AdGuard Mobile Ads": True,
                    "AdGuard Mobile App Banners": False, "EasyList Cookie": False}
        self.filter_settings()
        root, _ = ux.nodes()
        master = next(n for n in root.iter("node") if n.get("checkable") == "true"
                      and any(ux.match(n, label) is not None for label in ux.resource_labels("ui_ad_filtering")))
        if master.get("checked") != "true":
            self.click(master)
        # First use now downloads the selected public subscriptions, which can try two sources.
        self.filter_idle("EasyList", timeout=300)
        for name in ["EasyList", "EasyPrivacy", "EasyList China", *defaults]:
            card = self.card(name)
            if name in defaults:
                switch, _ = self.named_switch(card, name)
                assert switch.get("checked") == str(defaults[name]).lower(), name
        self.snapshot("bundled-optional-defaults")
        self.record("filtering explicitly enabled; five selected subscriptions and two optional addresses")

        def probe(hidden):
            # localhost is exempted from generic hiding in EasyList. Keep telemetry on
            # host loopback, but load the page via the emulator's host alias.
            self.since = time.time()
            self.expected_url = ("http://10.0.2.2:8875/feature-fixture.html?case=" + self.case
                                 + "&visit=" + str(time.time_ns()))
            ux.launch(self.expected_url)
            self.wait(lambda s: s["ready"] == "complete" and s["bundledHidden"] == hidden)

        def toggle(name, enabled):
            self.filter_idle(name)
            self.set_switch(name, enabled, wait_for_filter=True)
            self.filter_idle(name)  # The saved switch precedes the native snapshot rebuild.

        probe([True, True, False, False])
        self.record("default sources hide their real upstream selectors and leave optional notices visible")
        self.filter_settings()
        for name in list(defaults)[:2]:
            toggle(name, False)
        probe([False, False, False, False])
        self.record("disabling CJX and Mobile Ads restores their matching elements")
        self.filter_settings()
        for name in list(defaults)[:3]:
            toggle(name, True)
        probe([True, True, True, False])
        self.record("app-banner source hides its upstream selector without enabling cookie filtering")
        self.filter_settings()
        toggle("EasyList Cookie", True)
        probe([True, True, True, True])
        ux.adb("shell", "am", "force-stop", ux.PACKAGE)
        probe([True, True, True, True])
        self.record("all sources load together and optional choices survive process restart")
        self.filter_settings()
        toggle("AdGuard Mobile App Banners", False)
        toggle("EasyList Cookie", False)
        probe([True, True, False, False])
        self.record("turning optional sources off restores their elements")

    def filters(self):
        self.filter_mode("valid")
        self.page()
        self.bundled_filters()
        self.filter_settings()
        try:
            self.card("Pure QA")
        except AssertionError:
            pass
        else:
            self.card_action("Pure QA", "删除")
            self.confirm_delete()
        self.page()
        self.filter_settings()
        ux.tap("添加列表")
        self.input(0, "Pure QA")
        self.input(1, self.base + "__filter-list")
        self.back()  # keyboard
        ux.tap("添加")
        # Adding a subscription also rebuilds the downloaded native/CSS rules on a
        # worker. Wait for completion, rather than the ordinary UI transition.
        ux.expect("自动更新规则", timeout=20)
        self.filter_idle()
        self.snapshot("filter-subscribed")
        self.page()
        self.wait(lambda s: s["ready"] == "complete" and s["cosmeticHidden"] and not s["markerLoaded"])
        self.record("custom subscription blocks requests and hides matching elements")
        self.filter_settings()
        self.card_action("Pure QA", "更新")
        self.filter_idle()
        requests = json.load(urllib.request.urlopen(self.base + "__state?case=filter-requests"))
        assert any(r.get("validator") == '"pure-valid"' for r in requests)
        self.record("conditional update sends ETag and accepts unchanged content")
        for mode in ["invalid", "offline", "updated"]:
            self.filter_mode(mode)
            self.page()
            self.filter_settings()
            self.card_action("Pure QA", "更新")
            self.filter_idle()
            self.snapshot("filter-" + mode)
            self.page()
            self.wait(lambda s: s["cosmeticHidden"] and not s["markerLoaded"])
            self.record("subscription update keeps filtering usable", response=mode)
        self.filter_settings()
        self.set_switch("Pure QA", False)
        self.filter_idle()
        self.page()
        self.wait(lambda s: s["ready"] == "complete" and not s["cosmeticHidden"] and s["markerLoaded"])
        ux.adb("shell", "am", "force-stop", ux.PACKAGE)
        self.page()
        self.wait(lambda s: s["ready"] == "complete" and not s["cosmeticHidden"] and s["markerLoaded"])
        self.record("subscription disable survives process restart")
        self.filter_settings()
        self.set_switch("Pure QA", True)
        self.filter_idle()
        self.page()
        self.wait(lambda s: s["cosmeticHidden"] and not s["markerLoaded"])
        self.filter_settings()
        self.card_action("Pure QA", "删除")
        self.confirm_delete()
        self.record("custom subscription can be re-enabled and deleted")
        self.page()
        self.filter_settings()
        self.set_switch("自动更新规则", False)
        result = subprocess.run(ux.ADB + ["shell", "cmd", "jobscheduler", "get-job-state", ux.PACKAGE, "4107"],
                                text=True, encoding="utf-8", stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        assert "could not find job" in result.stdout.lower() or "unknown" in result.stdout.lower(), result.stdout
        self.set_switch("自动更新规则", True)
        jobs = ux.adb("shell", "dumpsys", "jobscheduler", ux.PACKAGE)
        assert "4107" in jobs and "FilterUpdateJob" in jobs
        self.record("automatic update switch cancels and schedules the persisted job")

    def dialogs(self):
        self.page()
        ux.tap("Show alert")
        ux.expect("MD3 alert fixture")
        self.snapshot("md3-alert")
        ux.tap("确定")
        self.wait(lambda s: s.get("dialogResult") == "Alert completed")
        ux.tap("Show confirm")
        self.back()
        self.wait(lambda s: s.get("dialogResult") == "Confirm false")
        ux.tap("Show prompt")
        ux.tap("确定")
        self.wait(lambda s: s.get("dialogResult") == "Prompt example")
        self.record("Material dialogs answer alert, confirm cancellation and prompt callbacks")
        self.page("&authOwnership=1")
        self.wait(lambda s: s["ready"] == "complete")
        ux.tap("Request page login")
        ux.expect("需要身份验证")
        request = urllib.request.Request(self.base + "__state?case=" + self.case,
            data=json.dumps({"navigateAfterAuth": True}).encode(),
            headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(request, timeout=5):
            pass
        self.expected_url = self.base + "feature-fixture.html?case=" + self.case + "&afterAuth=1"
        self.wait(lambda s: s["ready"] == "complete")
        self.snapshot("http-auth-after-navigation")
        ux.expect("需要身份验证", present=False)
        self.record("document navigation cancels the old HTTP authentication prompt")
        ux.launch(self.base + "__auth")
        ux.expect("需要身份验证")
        self.input(0, "test")
        self.input(1, "pure", masked=True)
        self.snapshot("md3-http-auth")
        self.back()
        ux.tap("登录")
        ux.expect("Authentication completed")
        self.record("themed HTTP auth dialog submits masked credentials")

    def media(self):
        self.since = time.time()
        self.expected_url = self.base + "media-fixture.html?case=" + self.case
        ux.launch(self.expected_url)
        self.wait(lambda s: bool(s.get("mediaButtons")))
        patterns = [re.escape(s["cast_detected_sources"]).replace(re.escape("%1$d"), r"\d+") for s in ux._translations]
        def cast_button():
            nodes = [n for n in ux.nodes()[0].iter("node") if ux.visible(n) and
                     any(re.fullmatch(p, n.get("content-desc", "")) for p in patterns)]
            assert len(nodes) == 1
            return nodes[0]
        def tap_media_button(name):
            try:
                ux.tap(name, timeout=25)
                return
            except AssertionError:
                # Old WebView can paint both buttons but omit them after a dialog
                # closes. Use fresh DOM geometry inside the verified page viewport.
                root, _ = ux.nodes()
                assert ux.match(root, "Pure media detection fixture") is not None
                web = next(n for n in root.iter("node") if n.get("class") == "android.webkit.WebView" and ux.visible(n))
                after = int(ux.adb("shell", "date", "+%s%3N"))
                state = self.wait(lambda s: s.get("capturedAt", 0) >= after
                                  and s.get("mediaButtons", {}).get(name, {}).get("width", 0) > 0)
                rect, scale = state["mediaButtons"][name], state["viewport"]["dpr"]
                left, top, right, bottom = ux.bounds(web)
                x, y = int(left + (rect["x"] + rect["width"] / 2) * scale), int(top + (rect["y"] + rect["height"] / 2) * scale)
                assert left <= x < right and top <= y < bottom, "Media button is outside the visible page"
                ux.adb("shell", "input", "tap", str(x), str(y))
                time.sleep(.7)
        for name, label in [("Play primary", "sample-default.mp4"), ("Play secondary", "player-sample.mp4")]:
            tap_media_button(name)
            self.wait(lambda s: s.get("playing") == name.removeprefix("Play "))
            time.sleep(1.2)
            self.snapshot("floating-cast-" + name[-7:])
            self.click(cast_button())
            ux.expect("选择要投送的内容")
            root, _ = ux.nodes()
            rows = [n for n in root.iter("node") if ux.match(n, "正在播放") is not None and
                    (n.get("selected") == "true" or n.get("checkable") == "true") and
                    any(label in c.get("text", "") for c in n.iter("node"))]
            assert rows, label
            row = min(rows, key=lambda n: len(list(n.iter("node"))))
            assert row.get("selected") == "true" or row.get("checked") == "true", "Current stream should be selected by default"
            self.snapshot("cast-playing-" + name[-7:])
            self.back()
            self.record("floating cast selects the currently playing media", media=label)
        self.page()
        assert not [n for n in ux.nodes()[0].iter("node") if any(re.fullmatch(p, n.get("content-desc", "")) for p in patterns)]
        self.record("cast action disappears when navigating to a page without media")

    def run(self):
        rotation = {key: ux.adb("shell", "settings", "get", "system", key).strip()
                    for key in ("accelerometer_rotation", "user_rotation")}
        font = ux.adb("shell", "settings", "get", "system", "font_scale").strip()
        acceleration = ux.sensor_value(ux.adb("emu", "sensor", "get", "acceleration"))
        assert acceleration is not None, "Cannot read original acceleration"
        filter_restore = None
        if self.section in ("filters", "all"):
            original_mode = read_filter_mode(self.base)
            assert original_mode is not None, "Cannot read original FILTER_MODE"

            def filter_restore():
                self.filter_mode(original_mode)
                assert read_filter_mode(self.base) == original_mode, "FILTER_MODE was not restored"
        reverse_created = False
        primary = False
        try:
            if self.section != "large_scripts":
                reverse_created = ux.acquire_reverse(8875)
            if self.section != "script_input":
                ux.adb("shell", "settings", "put", "system", "font_scale", "1.0")
            ux.adb("shell", "settings", "put", "system", "accelerometer_rotation", "1")
            ux.adb("emu", "sensor", "set", "acceleration", "0:9.8:0")
            ux.adb("shell", "am", "force-stop", ux.PACKAGE)
            for section in (["scripts", "imports", "large_scripts", "script_input", "filters", "dialogs", "media"] if self.section == "all" else [self.section]):
                getattr(self, section)()
        except BaseException:
            primary = True
            raise
        finally:
            errors, unconfirmed = environment_cleanup(
                ux, rotation, font, acceleration, reverse_created, filter_restore)
            self.cleanup_errors = errors
            self.unconfirmed = unconfirmed
            if (errors or unconfirmed) and not primary:
                raise AssertionError("Features cleanup failed or unconfirmed: "
                                     + json.dumps({"errors": errors, "unconfirmed": unconfirmed}))

    def save(self, error=None):
        passed = error is None and not self.cleanup_errors and not self.unconfirmed
        (self.output / ("api" + self.sdk + "-features-" + self.section + ".json")).write_text(json.dumps({
            "serial": self.serial, "sdk": self.sdk, "case": self.case,
            "apkSha256": self.apk_hash, "checks": self.checks, "skipped": self.skipped, "error": error,
            "passed": passed, "cleanupErrors": self.cleanup_errors, "unconfirmed": self.unconfirmed
        }, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--section", choices=["scripts", "imports", "large_scripts", "script_input", "filters", "dialogs", "media", "all"], default="all")
    parser.add_argument("--package", default="com.purebrowser")
    parser.add_argument("--output", type=Path, help="directory for JSON reports and UI snapshots")
    parser.add_argument("--skip-large-editor", action="store_true",
                        help="explicitly skip large clipboard input when Android automation cannot reliably transfer it")
    args = parser.parse_args()
    ux.PACKAGE = args.package
    test = Regression(args.serial, args.section, args.output, args.skip_large_editor)
    try:
        test.run()
    except Exception as error:
        test.save(str(error))
        raise
    test.save()
