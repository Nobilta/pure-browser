#!/usr/bin/env python3
"""Secure DNS selection, real query timing, custom endpoint and cold-start settings.

Uses a dedicated emulator and public DoH services. Changes only the test app's DNS preferences;
leaves DoH disabled at the end. --section routing checks rules without public queries;
--section layout checks both forms at the current display/font settings without queries.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--section', choices=('all', 'choices', 'custom', 'routing', 'layout'), default='all')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    checks = []

    def label(key):
        return next(iter(ux.resource_labels(key)))

    def tap_key(key):
        for _ in range(8):
            root, _ = ux.nodes()
            node = ux.match(root, label(key))
            if node is not None and ux.visible(node):
                ux.tap_node(node)
                return
            ux.swipe(root, downward=False)
        raise AssertionError('Settings control missing: ' + key)

    def shot(name):
        (args.output / (name + '.xml')).write_text(ux.nodes()[1], encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))

    def record(name):
        checks.append(name); print('PASS:', name, flush=True)

    def dns_settings():
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch()
        ux.open_settings('隐私与数据')
        ux.expect(label('secure_dns_enable'))

    def set_enabled(enabled):
        root, _ = ux.nodes()
        row = ux.match(root, label('secure_dns_enable'))
        # The row owns the switch semantics; its text is a child in some WebView/Compose versions.
        parents = {child: parent for parent in root.iter() for child in parent}
        while row is not None and row.get('checkable') != 'true': row = parents.get(row)
        assert row is not None, 'DNS switch semantics missing'
        if (row.get('checked') == 'true') != enabled:
            ux.tap_node(row)
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            root, _ = ux.nodes()
            if any(n.get('checkable') == 'true' and n.get('enabled') == 'true' and
                   n.get('checked') == str(enabled).lower() and ux.match(n, label('secure_dns_enable')) is not None
                   for n in root.iter('node')): break
        else: raise AssertionError('DNS switch did not settle')
        ux.expect(label('secure_dns_apply_failed'), present=False)

    def edit_custom():
        tap_key('secure_dns_provider')
        tap_key('secure_dns_custom')
        root, _ = ux.nodes()
        if not any(n.get('class') == 'android.widget.EditText' for n in root.iter('node')):
            tap_key('secure_dns_provider')
            tap_key('dev_edit')
        ux.expect(label('secure_dns_url'))

    def fill(index, value):
        def fields():
            return [n for n in ux.nodes()[0].iter('node') if ux.visible(n) and n.get('class') == 'android.widget.EditText']

        ux.tap_node(fields()[index])
        try:
            ux.set_text(value)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            # The IME transition can briefly leave the probe without an active window.
            # Check the specific field before repeating its idempotent replacement.
            current = fields()[index]
            if current.get('text') != value:
                assert current.get('focused') == 'true', 'DNS field lost input focus'
                ux.set_text(value)
        assert fields()[index].get('text') == value, 'DNS field did not retain its input'

    def assert_save_disabled():
        root, _ = ux.nodes()
        save = ux.match(root, label('bookmark_save'))
        parents = {child: parent for parent in root.iter() for child in parent}
        while save is not None and save.get('enabled') != 'false': save = parents.get(save)
        assert save is not None and save.get('enabled') == 'false', 'Invalid input must not be savable'

    def edit_domains():
        tap_key('secure_dns_scope')
        tap_key('secure_dns_scope_include')
        tap_key('secure_dns_domains')

    installed = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    report = {'apkSha256': ux.adb('shell', 'sha256sum', installed).split()[0], 'checks': checks, 'passed': False}
    try:
        dns_settings()
        set_enabled(False)
        if args.section == 'layout':
            edit_custom(); fill(0, 'https://cloudflare-dns.com/dns-query')
            ux.expect(label('bookmark_save'))
            shot('custom-keyboard')
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.expect(label('bookmark_save')); shot('custom-form')
            tap_key('action_cancel')
            record('custom form and actions remain reachable with the actual keyboard')
            dns_settings(); edit_domains(); fill(0, 'example.com\ncdn.example.net')
            ux.expect(label('bookmark_save')); shot('domains-keyboard')
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.expect(label('bookmark_save')); shot('domains-form')
            tap_key('action_cancel')
            record('domain list and actions remain reachable with the actual keyboard')
        else:
            if args.section in ('all', 'routing'):
                edit_domains(); fill(0, '*.example.com')
                assert_save_disabled(); shot('invalid-domain')
                fill(0, 'Example.COM. example.com cdn.test')
                ux.adb('shell', 'input', 'keyevent', '4')
                tap_key('bookmark_save'); shot('scope-include')
                tap_key('secure_dns_scope_exclude')
                dns_settings(); tap_key('secure_dns_scope')
                root, _ = ux.nodes()
                row = ux.match(root, label('secure_dns_scope_exclude'))
                parents = {child: parent for parent in root.iter() for child in parent}
                while row is not None and row.get('checkable') != 'true': row = parents.get(row)
                assert row is not None and row.get('checked') == 'true', 'Scope did not survive restart'
                assert ux.match(row, label('secure_dns_scope_exclude_hint')) is not None, 'Scope explanation must belong to the selected row'
                tap_key('secure_dns_domains')
                ux.expect('example.com\ncdn.test'); shot('domains-restored')
                tap_key('action_cancel'); tap_key('secure_dns_scope_all')
                ux.adb('shell', 'input', 'keyevent', '4')
                record('scope and normalized shared list persist; malformed domain rules are rejected')
                dns_settings()
            if args.section in ('all', 'choices'):
                set_enabled(False)
                tap_key('secure_dns_provider')
                for name in ('DNSPod', 'Cloudflare', 'Google', label('secure_dns_aliyun'), label('secure_dns_custom')): ux.expect(name)
                before, _ = ux.nodes()
                expected = 4 if ux.match(before, label('secure_dns_not_configured')) is not None else 5
                def selected_title(root):
                    return next(next(child.get('text') for child in n.iter('node') if child.get('text'))
                                for n in root.iter('node') if (n.get('selected') == 'true' or n.get('checked') == 'true') and any(child.get('text') for child in n.iter('node')))
                selected = selected_title(before)
                tap_key('secure_dns_test')
                deadline = time.monotonic() + 25
                while time.monotonic() < deadline:
                    if not any(line in ux.resource_labels('secure_dns_testing')
                               for n in ux.nodes()[0].iter('node') for line in n.get('text', '').splitlines()): break
                    time.sleep(.2)
                root, _ = ux.nodes()
                results = [line for n in root.iter('node') for line in n.get('text', '').splitlines()
                           if line.endswith((' ms', ' 毫秒')) or line in ux.resource_labels('secure_dns_unreachable')]
                assert len(results) == expected, results
                subtitles = [n.get('text', '').splitlines() for n in root.iter('node')]
                for host in ('doh.pub', 'dns.alidns.com', 'cloudflare-dns.com', 'dns.google'):
                    endpoint = f'https://{host}/dns-query'
                    assert any(lines[:1] == [endpoint] and len(lines) == 2 and lines[1] in results
                               for lines in subtitles), 'Missing endpoint and latency together: ' + endpoint
                assert selected_title(root) == selected, "Latency test changed the selected service"
                shot('latency'); report['latencyResults'] = results
                record('all four services show actual query timing or failure without selecting a different service')
                ux.tap('Cloudflare')
                set_enabled(True)
                ux.launch('https://example.com/?doh=enabled')
                ux.expect('Example Domain', timeout=25)
                record('enabled DoH loads a real HTTPS website')
            if args.section in ('all', 'custom'):
                dns_settings(); edit_custom()
                fill(0, 'http://invalid.example/dns-query')
                assert_save_disabled()
                shot('invalid-url')
                fill(0, 'https://cloudflare-dns.com/dns-query')
                fill(1, '1.1.1.1, 1.0.0.1')
                ux.adb('shell', 'input', 'keyevent', '4')
                shot('custom'); tap_key('bookmark_save'); set_enabled(True)
                dns_settings()
                ux.expect(label('secure_dns_custom'))
                tap_key('secure_dns_provider')
                root, _ = ux.nodes()
                selected = next(row for row in root.iter('node') if row.get('checked') == 'true' or row.get('selected') == 'true')
                assert ux.match(selected, 'https://cloudflare-dns.com/dns-query') is not None
                shot('custom-selected')
                record('selected custom service displays its saved endpoint')
                ux.launch('https://example.com/?doh=custom')
                ux.expect('Example Domain', timeout=25)
                record('custom URL and bootstrap persist across cold start and resolve a real website')
            dns_settings(); set_enabled(False)
            if args.section != 'routing':
                ux.launch('https://example.com/?doh=disabled')
                ux.expect('Example Domain', timeout=25)
                record('disabling DoH restores normal browsing')
        report['passed'] = True
    finally:
        try:
            # A completed run ends with DoH switched off (or never enables it), so only a run that
            # stopped early can leave the reused device resolving through the saved endpoint.
            if not report['passed']:
                dns_settings(); set_enabled(False)
        finally:
            (args.output / 'secure-dns.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
