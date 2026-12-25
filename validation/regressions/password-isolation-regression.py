#!/usr/bin/env python3
"""P1/P2: one-tap fill on a trusted local HTTPS login fixture (debug build).

A throwaway CA is installed in the emulator's user store and removed afterwards. The debug
build trusts user CAs through `debug-overrides`; chain and hostname validation still run.
On a WebView without JS_INJECTION_IN_FRAME_AND_WORLD the fixture must keep the existing
account selection or source confirmation, and this script records that outcome instead of
claiming a direct fill. It clears the test package's data and needs the UI probe and the
debug instrumentation APK (for the capability report; skipped when absent).
"""
import argparse, importlib.util, json, re, shlex, ssl, subprocess, sys, threading, time
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("ux", ROOT / "tools/emulator-ux.py")
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)
sys.path.insert(0, str(ROOT))
from tools.fixture_server import localhost_ca_certificate

CA_DIR = "/data/misc/user/0/cacerts-added"


def run_cleanup(steps):
    """Run every cleanup step even when an earlier one fails, returning the failures."""
    return ux.run_cleanup(steps)


def reverse_mapped(adb, port):
    endpoint = "tcp:" + str(port)
    return any(line.split()[-2:] == [endpoint, endpoint] for line in adb("reverse", "--list").splitlines())


def device_path_exists(adb, path):
    command = "if [ -e %s ]; then echo present; else echo absent; fi" % shlex.quote(path)
    return adb("shell", "sh", "-c", command).strip() == "present"


def adbd_is_root(adb):
    return "uid=0(" in adb("shell", "id")


def restore_setting(adb, key, value):
    if value in (None, "", "null"):
        adb("shell", "settings", "delete", "system", key)
    else:
        adb("shell", "settings", "put", "system", key, value)


def dialog_open(ux, timeout=2.5):
    """True when the localized password chooser or confirmation is visible."""
    deadline = time.monotonic() + timeout
    titles = ux.resource_labels("password_fill") | ux.resource_labels("password_confirm_fill")
    while True:
        root, _ = ux.nodes()
        if any(ux.visible(node) and (node.get("text") in titles or node.get("content-desc") in titles)
               for node in root.iter("node")):
            return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(.15)


class ResourceGuard:
    """Records the original adbd state and every resource this run acquired.

    Cleanup attempts each item independently, verifies the resulting device state and never
    removes a mapping or certificate that existed before the run.
    """

    def __init__(self, adb, port):
        self.adb = adb
        self.port = port
        self.original_root = None
        self.root_requested = False
        self.reverse_created = False
        self.ca_device_path = None
        self.ca_installed = False
        self.ca_dir_created = False
        self.server = None
        self.server_started = False
        self.original_rotation = {
            key: self.adb("shell", "settings", "get", "system", key).strip()
            for key in ("accelerometer_rotation", "user_rotation")
        }

    def prepare_adbd(self):
        self.original_root = adbd_is_root(self.adb)
        reply = self.adb("root"); time.sleep(.8)
        assert "cannot run as root" not in reply, "This emulator image does not allow adb root: " + reply
        if not self.original_root:
            self.adb("wait-for-device"); time.sleep(.3)
            assert adbd_is_root(self.adb), "adb root did not take effect on this emulator"
            self.root_requested = True

    def acquire_reverse(self):
        preexisting = reverse_mapped(self.adb, self.port)
        if not preexisting:
            self.adb("reverse", "--no-rebind", "tcp:" + str(self.port), "tcp:" + str(self.port))
            self.reverse_created = True
        return preexisting

    def certificate_exists(self, digest):
        return device_path_exists(self.adb, CA_DIR + "/" + digest + ".0")

    def prepare_certificate(self, digest):
        path = CA_DIR + "/" + digest + ".0"
        assert not device_path_exists(self.adb, path), "Refusing to overwrite existing certificate: " + path
        self.ca_device_path = path
        if not device_path_exists(self.adb, CA_DIR):
            self.adb("shell", "mkdir", "-p", CA_DIR)
            self.ca_dir_created = True

    def install_certificate(self, ca_cert):
        self.adb("shell", "chmod", "755", CA_DIR)
        self.adb("shell", "chown", "system:system", CA_DIR)
        self.adb("push", str(ca_cert), self.ca_device_path)
        self.ca_installed = True
        self.adb("shell", "chmod", "644", self.ca_device_path)
        self.adb("shell", "chown", "system:system", self.ca_device_path)

    def own_server(self, server):
        self.server, self.server_started = server, True

    def cleanup(self):
        def stop_server():
            if self.server is not None:
                try:
                    if self.server_started:
                        self.server.shutdown()
                finally:
                    self.server.server_close()

        def remove_reverse():
            if self.reverse_created:
                self.adb("reverse", "--remove", "tcp:" + str(self.port))

        def remove_ca():
            if self.ca_installed and self.ca_device_path:
                self.adb("shell", "rm", "-f", self.ca_device_path)
            if self.ca_dir_created:
                subprocess.run(ux.ADB + ["shell", "rmdir", CA_DIR],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        def restore_adbd_state():
            if self.root_requested and not self.original_root:
                self.adb("unroot"); self.adb("wait-for-device"); time.sleep(.8)

        errors = run_cleanup([("server", stop_server), ("reverse", remove_reverse),
                              ("certificate", remove_ca), ("adbd", restore_adbd_state)] + [
            (key, lambda k=key, v=value: restore_setting(self.adb, k, v))
            for key, value in self.original_rotation.items() if value != ""
        ])
        post = {}
        try:
            post = {"reverse": reverse_mapped(self.adb, self.port),
                    "certificate": device_path_exists(self.adb, self.ca_device_path) if self.ca_device_path else False,
                    "adbdRoot": adbd_is_root(self.adb)}
        except Exception as error:  # noqa: BLE001 - cleanup evidence must not replace the primary error
            errors.append({"step": "verify", "error": repr(error)})
        unconfirmed = []
        if self.reverse_created and post.get("reverse") is not False:
            unconfirmed.append("reverse tcp:" + str(self.port))
        if self.ca_installed and post.get("certificate") is not False:
            unconfirmed.append(self.ca_device_path)
        if self.root_requested and post.get("adbdRoot") != self.original_root:
            unconfirmed.append("adbd root state")
        for key, value in self.original_rotation.items():
            if value == "":
                continue
            try:
                observed = self.adb("shell", "settings", "get", "system", key).strip()
            except Exception as error:  # noqa: BLE001
                errors.append({"step": "verify-" + key, "error": repr(error)})
                unconfirmed.append(key)
                continue
            expected = "null" if value == "null" else value
            if observed != expected and not (value == "null" and observed == ""):
                unconfirmed.append(key)
        return {"errors": errors, "post": post, "unconfirmed": unconfirmed}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.purebrowser.debug")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--port", type=int, default=8878)
    a = parser.parse_args(argv)
    assert a.serial.startswith("emulator-"), "Use a dedicated emulator"
    assert a.package.endswith(".debug"), "The trusted P1 HTTPS fixture needs the debug build's user-CA trust"
    ux.ADB = ["adb", "-s", a.serial]; ux.PACKAGE = a.package; ux._onboarding_checked = True
    assert ux.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "Use a dedicated emulator"
    a.output.mkdir(parents=True, exist_ok=True)

    checks, evidence = [], {}
    HOST = "127.0.0.1"
    BASE = f"https://{HOST}:{a.port}/password-fixture.html"
    ALT = f"https://localhost:{a.port}/password-fixture.html"

    def label(key): return ux._translations[0][key]
    def expect(key, present=True, timeout=15): ux.expect(label(key), present=present, timeout=timeout)
    def tap(key): ux.tap(label(key), timeout=10)
    def back():
        ux.adb("shell", "input", "keyevent", "4"); time.sleep(.8)

    def snapshot(name):
        ux.snapshot(a.output / name)

    def write_result(passed=False):
        (a.output / "result.json").write_text(json.dumps(
            {"passed": bool(passed), "checks": checks, "evidence": evidence}, ensure_ascii=False, indent=2),
            encoding="utf-8")

    def record(name, detail=None):
        checks.append({"name": name, "detail": detail or ""})
        write_result()
        print("PASS", name, ("-" + detail) if detail else "", flush=True)

    def wait_text(fragment, present=True, timeout=10):
        deadline = time.monotonic() + timeout
        while True:
            root, _ = ux.nodes()
            found = any(fragment in (node.get("text") or "") for node in root.iter("node") if ux.visible(node))
            if found == present:
                return True
            assert time.monotonic() < deadline, "Web text %r presence=%s not reached" % (fragment, present)
            time.sleep(.2)

    def check_dialog_open(timeout=2.5):
        return dialog_open(ux, timeout)

    def field_node(resource):
        deadline = time.monotonic() + 15
        while True:
            root, _ = ux.nodes()
            fields = [n for n in root.iter("node") if n.get("class") == "android.widget.EditText"
                      and ux.visible(n) and (resource is None or n.get("resource-id") == resource)]
            if fields:
                return fields[0]
            assert time.monotonic() < deadline, "Editable field missing: " + str(resource)
            time.sleep(.2)

    def type_into(resource, value):
        ux.tap_node(field_node(resource))
        ux.set_text(value)

    def hide_keyboard():
        if "mInputShown=true" in ux.adb("shell", "dumpsys", "input_method"):
            back()

    def page_ready(text="Username", timeout=20):
        deadline = time.monotonic() + timeout
        while True:
            root, _ = ux.nodes()
            if ux.match(root, text) is not None:
                return
            assert time.monotonic() < deadline, "Page field not visible: " + text
            time.sleep(.3)

    def choose(label_value):
        """Tap one account row inside a chooser dialog."""
        ux.tap(label_value, timeout=10)

    def inspect_and_expect(fragment, timeout=10):
        hide_keyboard()
        ux.tap("Inspect form", timeout=10)
        wait_text(fragment, timeout=timeout)

    def read_webview_probe():
        """Read the capability the app uses, from the existing userscripts instrumentation suite."""
        packages = ux.adb("shell", "pm", "list", "packages", a.package + ".test")
        if "package:" + a.package + ".test" not in packages:
            return None
        try:
            out = ux.adb("shell", "am", "instrument", "-w", "-e", "suite", "userscripts",
                         a.package + ".test/com.purebrowser.validation.NativeFilterInstrumentation")
        except Exception as error:  # noqa: BLE001 - an optional probe must not hide the UI result
            return {"error": repr(error)}
        replies = re.search(r"frameReplies=(true|false)", out)
        webview = re.search(r"webview=(\S+)", out)
        return {"frameReplies": replies.group(1) == "true" if replies else None,
                "webview": webview.group(1) if webview else None}

    server = None
    scenario_ok = False
    guard = ResourceGuard(ux.adb, a.port)
    try:
        guard.prepare_adbd()
        evidence["initialState"] = {"adbdRoot": guard.original_root}
        capability = read_webview_probe()
        evidence["capability"] = capability
        evidence["api"] = ux.adb("shell", "getprop", "ro.build.version.sdk")
        evidence["device"] = ux.adb("shell", "getprop", "ro.product.model")
        installed = ux.adb("shell", "pm", "path", a.package).partition(":")[2].strip()
        if installed:
            evidence["apkSha256"] = ux.adb("shell", "sha256sum", installed).split()[0]
        if capability and not capability.get("webview"):
            match = re.search(r"Current WebView package \(name, version\): \(([^,]+), ([^)]+)\)",
                              ux.adb("shell", "dumpsys", "webviewupdate"))
            if match:
                capability["webview"] = match.group(2)

        with localhost_ca_certificate() as (ca_cert, server_cert, server_key):
            digest = subprocess.check_output(
                ["openssl", "x509", "-in", str(ca_cert), "-noout", "-subject_hash_old"], text=True, encoding="utf-8").strip()
            evidence["initialState"]["certificate"] = {"name": digest + ".0",
                                                        "existing": guard.certificate_exists(digest)}
            guard.prepare_certificate(digest)
            evidence["initialState"]["reverse"] = {"existing": guard.acquire_reverse()}
            guard.install_certificate(ca_cert)

            server = ThreadingHTTPServer(
                (HOST, a.port), partial(SimpleHTTPRequestHandler, directory=str(ROOT / "fixtures")))
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(str(server_cert), str(server_key))
            server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            guard.own_server(server)

            # --- P1: save the only account for this HTTPS origin -----------------------------
            ux.adb("shell", "pm", "clear", a.package)
            ux.launch(BASE + "?expected=iso-secret")
            page_ready()
            type_into("user", "iso-user")
            type_into("pass", "iso-secret")
            hide_keyboard()
            ux.tap("Sign in")
            expect("password_save_question"); snapshot("p1-save-prompt")
            tap("bookmark_save")
            evidence["httpsOrigin"] = BASE.rsplit("/", 1)[0]
            record("HTTPS fixture loads through normal certificate verification and saves one account")

            # --- P1 username field: one tap, or the required confirmation fallback -----------
            direct = {}
            ux.launch(BASE + "?expected=iso-secret")
            page_ready()
            ux.tap("Inspect form")
            wait_text(" / password differs / input events 0")
            assert not check_dialog_open(1.0), "An unrelated click must not open a password prompt"
            record("fresh HTTPS page is empty and an unrelated click neither fills nor prompts")

            ux.tap("Username")
            opened = check_dialog_open()
            if opened:
                snapshot("p1-username-chooser")
                assert ux.match(ux.nodes()[0], "https://" + HOST + ":" + str(a.port)) is not None, \
                    "The account choice must show the HTTPS origin that receives the credentials"
                tap("action_cancel")
                inspect_and_expect(" / password differs / input events 0")
                record("first click on the username field shows account choice before any write")
                ux.tap("Username")
                assert check_dialog_open(), "Account choice did not reopen"
                choose("iso-user")
                inspect_and_expect("iso-user / password matches / input events 2")
                record("choosing the unique account once fills username and password")
                direct["username"] = False
            else:
                inspect_and_expect("iso-user / password matches / input events 2")
                record("first click on the username field fills username and password directly")
                direct["username"] = True

            # --- P1 password field, fresh empty form -----------------------------------------
            ux.launch(BASE + "?expected=iso-secret")
            page_ready()
            ux.tap("Password")
            opened = check_dialog_open()
            if opened:
                snapshot("p1-password-chooser")
                tap("action_cancel")
                inspect_and_expect(" / password differs / input events 0")
                ux.tap("Password")
                assert check_dialog_open(), "Account choice did not reopen for the password field"
                choose("iso-user")
                inspect_and_expect("iso-user / password matches / input events 2")
                direct["password"] = False
            else:
                inspect_and_expect("iso-user / password matches / input events 2")
                direct["password"] = True
            record("first click on the password field %s" %
                   ("fills both fields directly" if direct["password"] else
                    "shows account choice; the chosen account fills both fields"))
            evidence["directFill"] = direct

            # --- P1: programmatic focus and unrelated click never fill ----------------------
            ux.launch(BASE + "?expected=iso-secret&mode=dynamic")
            ux.expect("Show login", timeout=20)
            ux.tap("Show login")
            assert not check_dialog_open(1.5), "A page-script focus must not open the password prompt"
            inspect_and_expect(" / password differs / input events 0")
            record("page-script focus does not fill or prompt")

            # --- P2: HTTPS password-only account shows the receiving origin ------------------
            ux.launch(ALT + "?mode=password&expected=iso-password")
            page_ready("Password")
            type_into("pass", "iso-password")
            hide_keyboard()
            ux.tap("Sign in")
            expect("password_save_question"); tap("bookmark_save")
            ux.launch(ALT + "?mode=password&expected=iso-password")
            page_ready("Password")
            ux.tap("Password")
            expect("password_confirm_fill")
            root, _ = ux.nodes()
            assert any(node.get("text") == "https://localhost:" + str(a.port) for node in root.iter("node")), \
                "The source confirmation must show the HTTPS origin that receives the credentials"
            snapshot("p2-https-source-confirmation")
            tap("password_fill")
            inspect_and_expect("Password only / password matches / input events 1")
            record("HTTPS password-only account confirms with its actual origin, then fills after confirmation")

            # --- verdict ----------------------------------------------------------------
            isolated = capability.get("frameReplies") if isinstance(capability, dict) else None
            bothDirect = direct.get("username") and direct.get("password")
            if isolated is True:
                assert bothDirect, "An isolated HTTPS page must fill from a single click"
                verdict = "passed"
            elif isolated is False:
                assert not direct.get("username") and not direct.get("password"), \
                    "Without isolated worlds neither field may fill from a single click"
                verdict = "device-untested: JS_INJECTION_IN_FRAME_AND_WORLD=false, confirmation kept"
            else:
                assert not bothDirect, "Direct fill without an isolation reading is not evidence of isolation"
                verdict = "device-untested: isolation capability not read"
            evidence["p1"] = {"isolation": isolated, "directFill": direct, "verdict": verdict}
            scenario_ok = True
            write_result()
            print("P1:", verdict, flush=True)

    except Exception:
        try:
            snapshot("failure")
        except Exception as snapshot_error:  # noqa: BLE001 - the primary failure stays visible
            print("FAILURE SNAPSHOT FAILED:", repr(snapshot_error), flush=True)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup = guard.cleanup()
        evidence["cleanup"] = cleanup
        clean_success = not primary and scenario_ok and not cleanup["errors"] and not cleanup["unconfirmed"]
        try:
            write_result(passed=clean_success)
        except Exception as write_error:
            if not primary:
                raise
            print("RESULT WRITE FAILED:", repr(write_error), flush=True)
        if cleanup["errors"]:
            print("CLEANUP FAILED:", json.dumps(cleanup["errors"], ensure_ascii=False), flush=True)
        if cleanup["unconfirmed"]:
            print("CLEANUP UNCONFIRMED:", ", ".join(cleanup["unconfirmed"]), flush=True)
        if (cleanup["errors"] or cleanup["unconfirmed"]) and not primary:
            raise AssertionError("Resource cleanup failed or unconfirmed: "
                                 + json.dumps(cleanup, ensure_ascii=False))


if __name__ == "__main__":
    main()
