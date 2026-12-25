#!/usr/bin/env python3
"""Exercise in-app language selection and global third-party cookie policy on a dedicated QA device."""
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
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial', required=True)
p.add_argument('--output', type=Path, required=True)
a = p.parse_args()
if not a.serial.startswith('emulator-'):
    p.error('This test clears app data and requires a dedicated emulator')
ux.ADB = ['adb', '-s', a.serial]
a.output.mkdir(parents=True, exist_ok=True)
checks = []
def record(name):
    checks.append(name)
    (a.output / 'result.json').write_text(json.dumps(checks, ensure_ascii=False, indent=2), encoding='utf-8')
    print('PASS', name, flush=True)
def label(key): return ux._translations[0][key]
def read_cookie(expected):
    ux.tap('Read embedded cookie')
    ux.expect('Embedded cookie: ' + expected)
def cookie_switch():
    root, _ = ux.nodes()
    row = next((n for n in root.iter('node') if n.get('checkable') == 'true'
                and ux.match(n, label('block_third_party_cookies')) is not None), None)
    assert row is not None, 'Third-party cookie switch is missing'
    return row
# Captured before this run clears the app, so a run that stops early cannot leave the reused
# device in another language. Only API 33+ has the per-app locale service this run changes.
original_locale = None
if int(ux.adb('shell', 'getprop', 'ro.build.version.sdk')) >= 33:
    original_locale = ux.adb('shell', 'cmd', 'locale', 'get-app-locales', ux.PACKAGE, '--user', 'current').split('[')[1].split(']')[0]
try:
    ux.adb('reverse', 'tcp:8875', 'tcp:8875')
    ux.adb('shell', 'pm', 'clear', ux.PACKAGE)
    ux.launch()
    ux.launch('http://localhost:8875/third-party-cookie-fixture.html?child')
    ux.tap('Set first-party cookie', timeout=15)
    ux.expect('First-party cookie: present')
    url = 'http://127.0.0.1:8875/third-party-cookie-fixture.html'
    ux.launch(url)
    read_cookie('present')
    record('third-party cookies retain the existing default')
    for enabled in (True, False):
        ux.open_settings(label('settings_privacy_data'))
        ux.tap(label('block_third_party_cookies'))
        # Close the sheet without reloading the webpage: the live WebView policy must change.
        ux.adb('shell', 'input', 'keyevent', '4')
        time.sleep(.6)
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.expect(label('block_third_party_cookies'), present=False)
        ux.close_menu()
        read_cookie('empty' if enabled else 'present')
        record('global cookie policy updates the live page: ' + str(enabled))
    ux.open_settings(label('settings_privacy_data'))
    ux.tap(label('block_third_party_cookies'))
    ux.launch(url)
    ux.adb('shell','am','force-stop',ux.PACKAGE)
    ux.launch(url)
    read_cookie('empty')
    record('global cookie policy survives process restart')
    ux.menu_item(label('site_settings'))
    ux.expect(label('site_third_party_cookies_blocked'))
    root,raw=ux.nodes()
    assert any(n.get('enabled')=='false' and ux.match(n,label('site_third_party_cookies_blocked')) is not None for n in root.iter('node')),raw
    ux.launch(url)
    ux.menu_item(label('menu_incognito_short'))
    ux.launch('http://localhost:8875/third-party-cookie-fixture.html?child')
    ux.tap('Set first-party cookie',timeout=15)
    ux.expect('First-party cookie: present')
    ux.launch(url)
    read_cookie('empty')
    record('global policy applies in incognito while first-party cookies still work')
    ux.menu_item(label('menu_incognito_exit_short'))
    ux.launch(url)
    ux.open_settings(label('settings_privacy_data'))
    ux.tap(label('block_third_party_cookies'))
    ux.launch(url)
    if int(ux.adb('shell', 'getprop', 'ro.build.version.sdk')) >= 33:
        for choice,tag,title in [('English','en','Language'),('繁體中文','zh-Hant','應用程式語言'),('简体中文','zh-Hans','应用语言'),(label('ui_system_default'),'','Language')]:
            ux.open_settings(label('settings_search_language'))
            ux.tap(label('app_language'))
            ux.tap(choice)
            time.sleep(1)
            locales = ux.adb('shell', 'cmd', 'locale', 'get-app-locales', ux.PACKAGE, '--user', 'current')
            assert '['+tag+']' in locales, locales
            ux.adb('shell','am','force-stop',ux.PACKAGE)
            ux.launch(url)
            ux.open_settings(label('settings_search_language'))
            root,raw = ux.nodes()
            assert any(n.get('text') == title for n in root.iter('node')), raw
            (a.output / ('language-' + (tag or 'system') + '.png')).write_bytes(subprocess.check_output(ux.ADB+['exec-out','screencap','-p']))
            ux.adb('shell', 'input', 'keyevent', '4')
            time.sleep(.6)
            ux.adb('shell', 'input', 'keyevent', '4')
            ux.close_menu()
            record('in-app language survives restart: ' + (tag or 'system'))
finally:
    try:
        # Start from a known screen: an early failure can leave a sheet or another language open.
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch('about:blank')
        ux.open_settings(label('settings_privacy_data'))
        if cookie_switch().get('checked') == 'true':
            ux.tap(label('block_third_party_cookies'))
            assert cookie_switch().get('checked') == 'false', 'Third-party cookie policy was not restored'
        ux.adb('shell', 'input', 'keyevent', '4')
        time.sleep(.6)
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.close_menu()
    finally:
        if original_locale is not None:
            command = ['shell', 'cmd', 'locale', 'set-app-locales', ux.PACKAGE, '--user', 'current']
            if original_locale: command += ['--locales', original_locale]
            ux.adb(*command)
