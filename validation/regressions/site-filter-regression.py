#!/usr/bin/env python3
"""Current-origin menu filtering, global-off routing and compact settings on a dedicated AVD.

Run qa-server.py first. This changes filtering preferences in the test application.
"""
import argparse
import importlib.util
import json
import re
import sys
from pathlib import Path
import time

spec = importlib.util.spec_from_file_location('features', Path(__file__).with_name('features-regression.py'))
features = importlib.util.module_from_spec(spec)
spec.loader.exec_module(features)
ux = features.ux


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.PACKAGE = args.package
    test = features.Regression(args.serial, 'site-filter')
    test.output = args.output
    args.output.mkdir(parents=True, exist_ok=True)
    previous = {}
    created = False
    restore_site = False
    original = test.base
    subscription = 'Site scope QA ' + str(time.time_ns())
    font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    overrides = {}
    for setting in ('size', 'density'):
        match = re.search(r'Override .*?: (\S+)', ux.adb('shell', 'wm', setting))
        overrides[setting] = match[1] if match else 'reset'
    mapped = []
    labels = ux.resource_strings('values')
    def menu_state():
        ux.tap_resource('cd_menu'); ux.expect_menu()
        for _ in range(5):
            root, _ = ux.nodes()
            rows = [n for n in root.iter('node') if n.get('checkable') == 'true'
                    and ux.match(n, labels['menu_site_adblock']) is not None]
            if rows: return rows[0]
            ux.swipe(root, False)
        raise AssertionError('Site filtering switch missing')
    def disable(name):
        previous[name] = test.named_switch(test.card(name), name)[0].get('checked') == 'true'
        test.set_switch(name, False)

    passed = False
    try:
        for port in (8875, 8876):
            if ux.acquire_reverse(port):
                mapped.append(f'tcp:{port}')
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        test.page()
        test.filter_settings()
        disable(labels['ui_ad_filtering'])
        # Keep this test independent from the availability of public rule servers.
        for name in ('EasyList', 'EasyPrivacy', 'EasyList China', 'CJX Annoyance', 'AdGuard Mobile Ads',
                     'AdGuard Mobile App Banners', 'EasyList Cookie'):
            disable(name)
        test.page(); test.filter_settings()
        test.snapshot('settings-global-off')
        test.card('EasyList', labels['filter_easylist_summary'])
        ux.expect(labels['filter_easylist_summary'])
        ux.expect(labels['filter_details'], present=False)
        ux.expect(labels['filter_update'], present=False)
        test.snapshot('built-in-subscription')
        test.set_switch(labels['ui_ad_filtering'], True)
        ux.tap(labels['filter_add_action'])
        test.input(0, subscription); test.input(1, test.base + '__filter-list')
        test.back(); ux.tap(labels['ui_add'])
        created = True
        ux.expect(labels['ui_ad_filter_settings'], timeout=20)
        test.filter_idle(subscription)
        test.page()
        test.wait(lambda s: s['ready'] == 'complete' and s['cosmeticHidden'] and not s['markerLoaded'])
        row = menu_state(); assert row.get('checked') == 'true'
        restore_site = True
        ux.tap_node(row); time.sleep(1)
        test.snapshot('menu-site-off')
        ux.close_menu()
        test.wait(lambda s: s['ready'] == 'complete' and not s['cosmeticHidden'] and s['markerLoaded'])
        test.record('menu disables only the current origin and reloads its actual network and cosmetic filtering')
        test.base = 'http://127.0.0.1:8876/'
        test.page(); test.wait(lambda s: s['ready'] == 'complete' and s['cosmeticHidden'])
        assert menu_state().get('checked') == 'true'; ux.close_menu()
        test.base = original
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        test.page(); test.wait(lambda s: s['ready'] == 'complete' and not s['cosmeticHidden'])
        row = menu_state(); assert row.get('checked') == 'false'; ux.tap_node(row); ux.close_menu()
        test.wait(lambda s: s['ready'] == 'complete' and s['cosmeticHidden'] and not s['markerLoaded'])
        restore_site = False
        test.record('different origins remain filtered; the exception persists after restart and can be re-enabled')
        test.filter_settings(); test.set_switch(labels['ui_ad_filtering'], False)
        test.page(); ux.menu_item(labels['menu_site_adblock'])
        ux.expect(labels['ui_ad_filter_settings'])
        assert test.named_switch(test.card(labels['ui_ad_filtering']), labels['ui_ad_filtering'])[0].get('checked') == 'false'
        test.record('globally disabled menu opens settings without silently enabling all websites')
        test.snapshot('settings')
        ux.adb('shell', 'wm', 'density', '320'); ux.adb('shell', 'wm', 'size', '640x1600')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2')
        time.sleep(1); test.snapshot('settings-large')
        test.card_action(subscription, labels['cd_delete']); test.confirm_delete()
        created = False
        test.record('large-font subscription actions remain reachable')
        passed = True
    finally:
        primary = sys.exc_info()[0] is not None

        def restore_font():
            if font == 'null':
                ux.adb('shell', 'settings', 'delete', 'system', 'font_scale')
            else:
                ux.adb('shell', 'settings', 'put', 'system', 'font_scale', font)

        def open_original():
            test.base = original
            ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
            test.page()

        def restore_origin_filter():
            open_original()
            test.wait(lambda s: s['ready'] == 'complete')
            row = menu_state()
            if row.get('checked') == 'false':
                ux.tap_node(row)
            ux.close_menu()
            test.wait(lambda s: s['ready'] == 'complete' and s['cosmeticHidden'] and not s['markerLoaded'])

        def reopen():
            open_original()
            test.filter_settings()

        def remove_subscription():
            test.card_action(subscription, labels['cd_delete'])
            test.confirm_delete()

        steps = [('font', restore_font)]
        for setting, value in overrides.items():
            steps.append((setting, lambda k=setting, v=value: ux.adb('shell', 'wm', k, v)))
        if restore_site:
            steps.append(('site-filter', restore_origin_filter))
        if previous:
            steps.append(('reopen', reopen))
            if created:
                steps.append(('subscription', remove_subscription))
            for name, checked in reversed(previous.items()):
                steps.append((name, lambda n=name, v=checked: test.set_switch(n, v)))
        for port in mapped:
            steps.append((port, lambda p=port: ux.adb('reverse', '--remove', p)))
        errors = ux.run_cleanup(steps)
        report = {'passed': passed and not errors, 'apk': test.apk_hash,
                  'checks': test.checks, 'cleanupErrors': errors}
        (args.output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        if errors and not primary:
            raise AssertionError('Site filter cleanup failed: ' + json.dumps(errors, ensure_ascii=False))
    print('PASS site filtering', flush=True)


if __name__ == '__main__':
    main()
