#!/usr/bin/env python3
"""Check real release sources and automatic fallback on a rooted local emulator."""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--output', type=Path, default=ROOT / 'results/update-sources')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated local emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = 'com.purebrowser'
    args.output.mkdir(parents=True, exist_ok=True)
    was_root = ux.adb('shell', 'id', '-u').strip() == '0'
    directory = '/data/user/0/' + ux.PACKAGE + '/shared_prefs'
    path = directory + '/app_updates.xml'
    result = {
        'checks': [], 'passed': False,
        'notTested': ['Real upgrade installation', 'Physical devices', 'CNB-only success before its first public manifest'],
    }
    original = None
    owner = None
    root_requested = False
    touched = False

    def write_preferences(data):
        ux.adb('shell', 'mkdir', '-p', directory)
        ux.adb('shell', 'chown', owner, directory)
        subprocess.run(ux.ADB + ['shell', 'cat > ' + path], input=data, check=True)
        ux.adb('shell', 'chown', owner, path)
        ux.adb('shell', 'chmod', '600', path)

    def check(name, blocked, expected_source):
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        prefs = ET.Element('map')
        for source in blocked:
            ET.SubElement(prefs, 'long', name='retry_after_' + source,
                          value=str(int(time.time() * 1000) + 3_600_000))
        write_preferences(ET.tostring(prefs, encoding='utf-8', xml_declaration=True))
        ux.launch('about:blank')
        ux.open_settings('关于与更新')
        ux.tap('Check for updates')
        keys = ['update_latest', 'update_confirm_download'] if expected_source else ['update_rate_limit']
        labels = set().union(*(ux.resource_labels(key) for key in keys))
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            root, raw = ux.nodes()
            if any(ux.visible(node) and node.get('text') in labels for node in root.iter('node')):
                break
            time.sleep(.3)
        else:
            raise AssertionError('Update dialog did not reach the expected result: ' + name)
        prefs = ET.fromstring(ux.adb('shell', 'cat', path))
        assert prefs.find("string[@name='manifest']") is None, 'Checks must not save a manifest cache'
        # Exact request ordering is asserted by UpdateRepositoryTransferTest. With CNB's
        # backoff active, a successful request here can only come from the GitHub path.
        result['checks'].append({'name': name, 'cnbBackoff': 'CNB' in blocked,
                                 'outcome': 'checked' if expected_source else 'rate-limited'})
        (args.output / (name + '.xml')).write_text(raw, encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(
            ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20))
        print('PASS:', name, flush=True)

    try:
        if not was_root:
            root_requested = True
            ux.adb('root')
            ux.adb('wait-for-device')
        assert ux.adb('shell', 'id', '-u') == '0', 'This suite needs a rootable emulator'
        original = ux.snapshot_device_file(path, accessible_root='/data/user/0/' + ux.PACKAGE)
        owner = ux.adb('shell', 'stat', '-c', '%u:%g', '/data/user/0/' + ux.PACKAGE)
        apk = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
        result.update(apkSha256=ux.adb('shell', 'sha256sum', apk).split()[0],
                      sdk=ux.adb('shell', 'getprop', 'ro.build.version.sdk'))
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        touched = True
        check('default-source-order', [], 'ANY')
        check('github-fallback', ['CNB'], 'GITHUB')
        check('both-rate-limited', ['CNB', 'GITHUB'], None)
        result['passed'] = True
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = []
        if touched:
            steps.append(('stop', lambda: ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)))
            steps.append(('preferences', lambda: ux.restore_device_file(
                original, write_preferences, lambda: ux.adb('shell', 'rm', '-f', path))))
        if root_requested:
            def restore_adbd():
                subprocess.run(ux.ADB + ['unroot'], check=True, capture_output=True, timeout=30)
                subprocess.run(ux.ADB + ['wait-for-device'], check=True, capture_output=True, timeout=30)
            steps.append(('adbd', restore_adbd))
        cleanup_errors = ux.run_cleanup(steps)
        if cleanup_errors:
            result['passed'] = False
            result['cleanupErrors'] = cleanup_errors
            print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
        try:
            (args.output / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        except Exception:
            if not primary:
                raise
        if cleanup_errors and not primary:
            raise AssertionError('Update-source cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__ == '__main__':
    main()
