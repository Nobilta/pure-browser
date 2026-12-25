#!/usr/bin/env python3
"""Corrupt site settings, exercise the repair UI, then restore the emulator's original prefs."""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator: this stage rewrites prefs'
    ux.ADB = ['adb', '-s', args.serial]
    output = ROOT / 'results' / 'site-storage'
    output.mkdir(parents=True, exist_ok=True)
    prefs = '/data/data/com.purebrowser/shared_prefs/site_settings.xml'
    checks = []
    original = None
    touched = False
    reverse_created = False
    root_requested = False
    report = {'checks': checks, 'passed': False}

    def record(message):
        checks.append(message)
        print('PASS:', message, flush=True)

    def stop():
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)

    def write_prefs(data):
        with tempfile.TemporaryDirectory() as directory:
            local = Path(directory) / 'site_settings.xml'
            local.write_bytes(data)
            remote = '/data/local/tmp/pure-site-settings.xml'
            ux.adb('push', str(local), remote)
            owner = ux.adb('shell', 'stat', '-c', '%u:%g', '/data/data/com.purebrowser')
            ux.adb('shell', 'mkdir', '-p', '/data/data/com.purebrowser/shared_prefs')
            ux.adb('shell', 'chown', owner, '/data/data/com.purebrowser/shared_prefs')
            ux.adb('shell', 'cp', remote, prefs)
            ux.adb('shell', 'chown', owner, prefs)
            ux.adb('shell', 'chmod', '600', prefs)
            ux.adb('shell', 'restorecon', prefs)
            ux.adb('shell', 'rm', '-f', remote)

    def stored():
        raw = subprocess.check_output(ux.ADB + ['exec-out', 'cat', prefs], timeout=30)
        return ET.fromstring(raw).find("string[@name='sites']").text

    def open_site():
        ux.launch('http://127.0.0.1:8875/browser-ux.html')
        ux.expect('Pure UX First Page', timeout=15)
        ux.menu_item(ux._translations[0]['site_settings'])

    def control(root, label, attribute='clickable'):
        # Compose keeps the label in an enabled TextView even when its button or
        # toggle ancestor is disabled. Read state from the interactive owner.
        parents = {child: parent for parent in root.iter() for child in parent}
        for node in root.iter('node'):
            if node.get('text') not in ux.labels(label) or not ux.visible(node):
                continue
            while node is not None:
                if node.get(attribute) == 'true' or (attribute == 'clickable' and node.get('enabled') == 'false'):
                    return node
                node = parents.get(node)
        raise AssertionError('Interactive control missing: ' + label)

    was_root = ux.adb('shell', 'id', '-u').strip() == '0'
    try:
        if not was_root:
            root_requested = True
            subprocess.run(ux.ADB + ['root'], check=True, timeout=30, stdout=subprocess.DEVNULL)
            subprocess.run(ux.ADB + ['wait-for-device'], check=True, timeout=30)
        assert 'uid=0' in ux.adb('shell', 'id'), 'This stage requires adb root'
        original = ux.snapshot_device_file(prefs, accessible_root='/data/data/com.purebrowser')
        reverse_created = ux.acquire_reverse(8875)
        touched = True
        stop()
        corrupt = b'<map><string name="sites">{not json</string></map>'
        write_prefs(corrupt)
        open_site()
        ux.expect('Website settings could not be read. Saving is paused until you reset them.')
        root, raw = ux.nodes()
        save = control(root, 'Save and reload')
        (output / 'unreadable.xml').write_text(raw, encoding='utf-8')
        assert save.get('enabled') == 'false', 'Save must be disabled'
        record('Unreadable settings show a repair notice and disable saving')
        ux.tap('Reset all website settings')
        ux.tap('Cancel')
        assert stored() == '{not json', 'Cancelling repair must preserve the original bytes'
        record('Cancelling repair preserves the unreadable settings')
        ux.tap('Reset all website settings')
        root, _ = ux.nodes()
        ux.tap_node(control(root, 'Reset all website settings'))
        ux.expect('Website settings could not be read. Saving is paused until you reset them.', present=False)
        assert json.loads(stored()) == {}, 'Repair must commit an empty valid store'
        root, _ = ux.nodes()
        assert control(root, 'Save and reload').get('enabled') == 'true'
        ux.tap('JavaScript')
        ux.tap('Save and reload')
        assert json.loads(stored())['http://127.0.0.1:8875']['javascript'] is False
        stop()
        open_site()
        root, raw = ux.nodes()
        assert control(root, 'JavaScript', 'checkable').get('checked') == 'false', 'Saved setting did not survive restart'
        (output / 'restored.xml').write_text(raw, encoding='utf-8')
        record('Confirmed repair restores saving and JavaScript preference survives a process restart')
        report['passed'] = True
    except Exception as error:
        report['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = []
        if primary and touched:
            steps.append(('failure-screenshot', lambda: ux.snapshot(output / 'failure')))
        if touched:
            steps.extend([
                ('stop', stop),
                ('preferences', lambda: ux.restore_device_file(
                    original, write_prefs, lambda: ux.adb('shell', 'rm', '-f', prefs))),
                ('relaunch', ux.launch),
            ])
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:8875')))
        if root_requested:
            def restore_root():
                subprocess.run(ux.ADB + ['unroot'], check=True, capture_output=True, timeout=30)
                subprocess.run(ux.ADB + ['wait-for-device'], check=True, capture_output=True, timeout=30)
            steps.append(('adbd', restore_root))
        cleanup_errors = ux.run_cleanup(steps)
        report['cleanupErrors'] = cleanup_errors
        if cleanup_errors:
            report['passed'] = False
            print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
        (output / 'result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        if cleanup_errors and not primary:
            raise AssertionError('Resource cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__ == '__main__':
    main()
