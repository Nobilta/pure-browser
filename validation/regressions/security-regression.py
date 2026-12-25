#!/usr/bin/env python3
"""Verify certificate-warning UI using a local, untrusted TLS fixture."""
import argparse
import hashlib
import http.server
import importlib.util
import json
from pathlib import Path
import ssl
import subprocess
import sys
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from tools.fixture_server import localhost_certificate
spec = importlib.util.spec_from_file_location("ux", ROOT / "tools/emulator-ux.py")
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def cleanup_run(ux, package, server, reverse_created, port=8877):
    """Restore normal browsing, stop the TLS server and remove only an owned reverse."""
    unconfirmed = []
    steps = [('normal-cold-start', lambda: ux.restore_normal_session(package))]
    if server is not None:
        steps.append(('server-shutdown', server.shutdown))
        steps.append(('server-close', server.server_close))
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:' + str(port))))
    cleanup_errors = ux.run_cleanup(steps)
    failed_steps = {item['step'] for item in cleanup_errors}
    if 'normal-cold-start' in failed_steps:
        unconfirmed.append('normal-mode')
    if reverse_created:
        try:
            if ux.reverse_mapped(port):
                unconfirmed.append('reverse tcp:' + str(port))
        except Exception:
            unconfirmed.append('reverse tcp:' + str(port))
    return cleanup_errors, unconfirmed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.purebrowser")
    parser.add_argument("--output", type=Path, default=ROOT / "results")
    args = parser.parse_args()
    if not args.serial.startswith("emulator-"):
        raise SystemExit("This regression is for local emulators only")
    ux.ADB = ["adb", "-s", args.serial]
    ux.PACKAGE = args.package
    strings = ux.resource_strings("values")
    warning = strings["ui_dangerous_connection"]
    sdk = ux.adb("shell", "getprop", "ro.build.version.sdk")
    output = args.output
    output.mkdir(parents=True, exist_ok=True)
    stem = output / ("api" + sdk + "-security")
    apk = ux.adb("shell", "pm", "path", ux.PACKAGE).partition(":")[2].strip()
    result = {"serial": args.serial, "sdk": sdk,
              "apkSha256": ux.adb("shell", "sha256sum", apk).split()[0],
              "checks": [], "error": None, "passed": False}

    def record(message):
        result["checks"].append(message)
        print("PASS:", message, flush=True)

    def snapshot(name):
        ux.snapshot(Path(str(stem) + '-' + name).with_suffix(''))

    def inspect_certificate(expected_fingerprint, expected_key):
        observed = set()
        previous = None
        for index in range(14):
            root, _ = ux.nodes()
            visible = [(n.get('text'), n.get('bounds')) for n in root.iter('node') if n.get('text')]
            observed.update(text for text, _ in visible)
            assert ux.match(root, strings['site_settings']) is None
            if expected_fingerprint in observed and expected_key in observed:
                snapshot('key-details')
            if visible == previous: break
            previous = visible
            regions = [n for n in root.iter('node') if n.get('scrollable') == 'true' and ux.visible(n)]
            if not regions: break
            region = max(regions, key=lambda n: ux.bounds(n)[3] - ux.bounds(n)[1])
            x1, y1, x2, y2 = ux.bounds(region)
            ux.adb('shell', 'input', 'swipe', str((x1+x2)//2), str(y1+(y2-y1)*4//5),
                   str((x1+x2)//2), str(y1+(y2-y1)//4), '400')
            time.sleep(.3)
        assert expected_fingerprint in observed, 'Certificate SHA-256 differs from the served certificate'
        assert expected_key in observed, 'Full public key differs from openssl output'
        assert strings['ui_the_website_certificate_is_not_trusted'] in observed
        assert strings['ui_ssl_certificate_verification_failed'] not in observed
        assert 'The safety of this page cannot be verified. Leave this page.' not in observed
        assert 'The connection is encrypted. Certificate details help identify this website.' not in observed
        snapshot('details-bottom')

    def loaded():
        # A provider may prompt again after a reload. Both paths must retain the warning.
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            root, _ = ux.nodes()
            if ux.match(root, "Continue anyway (unsafe)") is not None:
                ux.tap("Continue anyway (unsafe)")
            if ux.match(root, "Pure TLS fixture loaded") is not None:
                return
            time.sleep(.2)
        raise AssertionError("Local TLS fixture did not load after explicit override")

    def clear_site():
        ux.menu_item(strings['site_settings'])
        for _ in range(12):
            root, _ = ux.nodes()
            if ux.match(root, strings['clear_this_site']) is not None: break
            ux.swipe(root, False)
        ux.tap(strings['clear_this_site'])
        ux.tap(strings['action_clear'])
        ux.expect(strings['clear_this_site'], present=False, timeout=20)

    def require_fresh_challenge(path):
        ux.launch('https://127.0.0.1:8877/' + path)
        ux.expect('Continue anyway (unsafe)', timeout=20)
        ux.tap('Continue anyway (unsafe)'); loaded()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<!doctype html><meta name='viewport' content='width=device-width'><title>Pure TLS fixture</title><h1>Pure TLS fixture loaded</h1><p>Local test certificate only.</p>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    server = None
    reverse_created = False
    try:
        with localhost_certificate() as (cert, key):
            der = subprocess.check_output(['openssl', 'x509', '-in', str(cert), '-outform', 'DER'])
            fingerprint = ':'.join(f'{byte:02X}' for byte in hashlib.sha256(der).digest())
            public_key = subprocess.check_output(['openssl', 'x509', '-in', str(cert), '-pubkey', '-noout'], text=True, encoding="utf-8").strip()
            server = http.server.ThreadingHTTPServer(("127.0.0.1", 8877), Handler)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(str(cert), str(key))
            server.socket = context.wrap_socket(server.socket, server_side=True)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            reverse_created = ux.acquire_reverse(8877)
            ux.adb("shell", "am", "force-stop", ux.PACKAGE)
            ux.launch("https://127.0.0.1:8877/first")
            ux.expect("Continue anyway (unsafe)", timeout=20)
            snapshot("warning")
            ux.tap("Continue anyway (unsafe)", timeout=20)
            loaded()
            ux.expect(warning)
            snapshot("overridden")
            record("explicit TLS override keeps a certificate-warning indicator")
            indicator = ux.match(ux.nodes()[0], warning)
            if indicator.get('clickable') == 'true':
                ux.tap_node(indicator)
            else:
                # The bottom omnibar displays status only. The menu heading exposes the actions.
                ux.tap('菜单')
                ux.open_site_actions()
            ux.expect(strings['view_ssl_certificate'])
            root, _ = ux.nodes()
            assert {n.get('text') for n in root.iter('node') if n.get('text')} == {
                strings['view_ssl_certificate'], strings['site_settings']}
            snapshot('site-actions')
            ux.tap(strings['view_ssl_certificate'])
            ux.expect(strings['ui_certificate_details'])
            snapshot("details")
            inspect_certificate(fingerprint, public_key)
            ux.adb("shell", "input", "keyevent", "4")
            record("site actions omit domain/status rows; details show exact SHA-256 and public key without duplicate settings or generic warning text")
            ux.tap("Refresh")
            loaded()
            ux.expect(warning)
            record("reload preserves the warning even when WebView caches the SSL override")
            ux.launch("about:blank")
            ux.launch("https://127.0.0.1:8877/second")
            loaded()
            ux.expect(warning)
            snapshot("revisited")
            record("returning to another path on the same origin preserves the warning")
            ux.menu_item(strings['menu_incognito_short'])
            require_fresh_challenge('private-first')
            record('private profile asks independently for the same untrusted certificate')
            ux.menu_item(strings['menu_incognito_exit_short'])
            ux.launch('https://127.0.0.1:8877/normal-retained')
            ux.expect('Pure TLS fixture loaded', timeout=20)
            ux.expect('Continue anyway (unsafe)', present=False)
            record('leaving private mode retains the normal certificate decision')
            clear_site()
            require_fresh_challenge('after-site-clear')
            record('clearing site data revokes the real WebView SSL decision and asks again')
            ux.menu_item(strings['menu_incognito_short'])
            require_fresh_challenge('new-private')
            record('new private session does not inherit the earlier private decision')
            ux.menu_item(strings['menu_incognito_exit_short'])
    except Exception as error:
        result["error"] = str(error)
        try:
            snapshot("failure")
        except Exception as snapshot_error:
            print("FAILURE SNAPSHOT FAILED:", repr(snapshot_error), flush=True)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup_errors, unconfirmed = cleanup_run(ux, ux.PACKAGE, server, reverse_created)
        result["cleanupErrors"] = cleanup_errors
        result["unconfirmed"] = unconfirmed
        result["passed"] = not primary and result["error"] is None and not cleanup_errors and not unconfirmed
        try:
            stem.with_suffix(".json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        except Exception as write_error:
            if not primary:
                raise
            print("RESULT WRITE FAILED:", repr(write_error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError("Security cleanup failed or unconfirmed: "
                                 + json.dumps({"errors": cleanup_errors, "unconfirmed": unconfirmed}, ensure_ascii=False))


if __name__ == "__main__":
    main()
