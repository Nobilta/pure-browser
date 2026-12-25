#!/usr/bin/env python3
"""Reviewed resource download, UTF-8/binary bytes, restart, exclusions and private mode."""
import argparse
import importlib.util
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('features', ROOT / 'regressions/features-regression.py')
features = importlib.util.module_from_spec(spec)
spec.loader.exec_module(features)
ux = features.ux

SCRIPT_NAME = 'Pure resource fixture'


def remove_script_if_present(ux, r, script_name):
    """Open script settings and delete only this fixture script if its card is present."""
    ux.open_settings('油猴脚本')
    for forward in (True, False):
        for _ in range(10):
            root, _ = ux.nodes()
            if any(node.get('text') == script_name for node in root.iter('node')):
                r.delete_script(script_name)
                ux.expect(script_name, present=False, timeout=10)
                return True
            if not any(n.get('scrollable') == 'true' for n in root.iter('node')):
                break
            ux.swipe(root, downward=forward)
    return False


def cleanup_run(ux, output, package, r, install_attempted, reverse_created, port=8875):
    """Run evidence, normal-mode, script and reverse cleanup steps independently."""
    unconfirmed = []
    steps = [
        ('ui-dump', lambda: (output / 'last-screen.xml').write_text(ux.nodes()[1], encoding='utf-8')),
        ('screenshot', lambda: (output / 'last-screen.png').write_bytes(
            subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))),
        ('normal-cold-start', lambda: ux.restore_normal_session(package)),
    ]
    if install_attempted:
        steps.append(('delete-script', lambda: remove_script_if_present(ux, r, SCRIPT_NAME)))
    if reverse_created:
        steps.append(('reverse', lambda: ux.adb('reverse', '--remove', 'tcp:' + str(port))))
    cleanup_errors = ux.run_cleanup(steps)

    failed_steps = {item['step'] for item in cleanup_errors}
    if 'normal-cold-start' in failed_steps:
        unconfirmed.append('normal-mode')
    if 'delete-script' in failed_steps:
        unconfirmed.append('script:' + SCRIPT_NAME)
    if reverse_created:
        try:
            if ux.reverse_mapped(port):
                unconfirmed.append('reverse tcp:' + str(port))
        except Exception:
            unconfirmed.append('reverse tcp:' + str(port))
    return cleanup_errors, unconfirmed


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--package', default='com.purebrowser')
    p.add_argument('--output', type=Path, required=True)
    a = p.parse_args(argv)
    assert a.serial.startswith('emulator-')
    ux.PACKAGE = a.package
    r = features.Regression(a.serial, 'resources')
    r.output = a.output
    a.output.mkdir(parents=True, exist_ok=True)
    expected = (ROOT / 'fixtures/resource-style.css').read_text(encoding='utf-8')
    result = {'passed': False, 'apkSha256': r.apk_hash, 'checks': r.checks, 'error': None}

    def good(s):
        return (s['resourceText'] == expected and s['resourceHeader'] == '137,80,78,71,13,10,26,10'
                and s['resourceBytes'] > 50)

    reverse_created = False
    install_attempted = False
    try:
        reverse_created = ux.acquire_reverse(8875)
        ux.adb('shell', 'am', 'force-stop', a.package)
        r.page()
        ux.tap('Install resource fixture')
        ux.expect('Pure resource fixture')
        root, _ = ux.nodes()
        install_attempted = True
        ux.tap('替换脚本' if ux.match(root, '替换脚本') is not None else '安装脚本')
        r.page()
        first = r.wait(good)
        r.record('Installed resources return exact UTF-8 text and actual PNG bytes',
                 bytes=first['resourceBytes'], browserVersion=first['browserVersion'])
        ux.adb('shell', 'am', 'force-stop', a.package)
        r.page()
        r.wait(good)
        r.record('Resource bytes survive browser process restart')
        r.page('&excluded=1')
        r.wait(lambda s: s['ready'] == 'complete' and not s['resourceText'])
        r.record('Excluded pages do not receive script resources')
        ux.menu_item(ux._translations[0]["menu_incognito_short"])
        r.page()
        r.wait(good)
        r.record('Private pages can use the installed script resources')
        ux.menu_item(ux._translations[0]["menu_incognito_exit_short"])
        r.page()
        r.wait(good)
        r.record('Returning to normal browsing preserves installed script resources')
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        cleanup_errors, unconfirmed = cleanup_run(
            ux, a.output, a.package, r, install_attempted, reverse_created)
        result['cleanupErrors'] = cleanup_errors
        result['unconfirmed'] = unconfirmed
        result['passed'] = not primary and not cleanup_errors and not unconfirmed
        try:
            (a.output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        except Exception as error:
            if not primary:
                raise
            print('RESULT WRITE FAILED:', repr(error), flush=True)
        if (cleanup_errors or unconfirmed) and not primary:
            raise AssertionError('Script-resource cleanup failed or unconfirmed: '
                                 + json.dumps({'errors': cleanup_errors, 'unconfirmed': unconfirmed}))


if __name__ == '__main__':
    main()
