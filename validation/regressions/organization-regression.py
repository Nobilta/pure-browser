#!/usr/bin/env python3
"""Real-touch organization, address bar, search and large-font regression on a dedicated AVD."""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)
labels = ux.resource_strings('values')


def adaptive_layout(args):
    """Exercise the same dock and sheets across actual window, font and IME changes."""
    import re
    checks = []
    saved_size = ux.adb('shell', 'wm', 'size')
    saved_density = ux.adb('shell', 'wm', 'density')
    saved_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    saved_night = ux.adb('shell', 'cmd', 'uimode', 'night')
    saved_rotation = ux.adb('shell', 'settings', 'get', 'system', 'user_rotation')
    saved_auto_rotate = ux.adb('shell', 'settings', 'get', 'system', 'accelerometer_rotation')
    saved_overlays = ux.adb('shell', 'cmd', 'overlay', 'list')
    navigation_overlay = next(line[4:] for line in saved_overlays.splitlines()
                              if line.startswith('[x] com.android.internal.systemui.navbar.'))
    cutout_overlay = 'com.android.internal.display.cutout.emulation.tall'
    fixture = 'http://127.0.0.1:8875/browser-ux.html'
    def back():
        ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.6)
    def capture(name):
        time.sleep(.5)
        root, raw = ux.nodes()
        (args.output / (name + '.xml')).write_text(raw, encoding='utf-8')
        (args.output / (name + '.png')).write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p']))
        checks.append(name)
        (args.output / 'layout.json').write_text(json.dumps({'checks': checks, 'passed': False}, indent=2), encoding='utf-8')
        print('PASS', name, flush=True)
        return root
    def viewport(width, height, scale=1, dpi=320):
        ux.adb('shell', 'wm', 'density', str(dpi))
        ux.adb('shell', 'wm', 'size', f'{round(width * dpi / 160)}x{round(height * dpi / 160)}')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', str(scale))
        time.sleep(1)
    def launch():
        ux.launch(fixture); ux.expect('编辑网址', timeout=12)
    def scroll_to(label):
        for _ in range(8):
            root, _ = ux.nodes()
            if ux.match(root, label) is not None: return
            ux.swipe(root, False)
        raise AssertionError('Setting missing: ' + label)
    def toolbar_position(bottom):
        ux.open_settings('外观与操作')
        scroll_to(labels['toolbar_position'])
        ux.select_toolbar_position(bottom)
        ux.expect(labels['toolbar_top' if bottom else 'toolbar_bottom'], present=False)
        ux.close_settings_detail()
        ux.expect('编辑网址')
    def address_node():
        root, _ = ux.nodes()
        node = ux.match(root, labels['ui_edit_address'])
        assert node is not None
        return node
    def input_check(name, bottom):
        ux.tap('编辑网址'); ux.expect(labels['ui_address_field'])
        ux.tap_resource('cd_clear'); time.sleep(.4)
        root, _ = ux.window_nodes()
        field = next(n for n in root.iter('node') if n.get('class') == 'android.widget.EditText' and n.get('package') == ux.PACKAGE)
        assert field.get('focused') == 'true', 'Clear lost the input focus'
        keyboards = [n for n in root.iter('node') if 'inputmethod' in n.get('package', '') and ux.visible(n) and n.get('clickable') == 'true' and n.get('content-desc')]
        assert keyboards, 'Clear dismissed the keyboard'
        assert ux.bounds(field)[3] <= min(ux.bounds(n)[1] for n in keyboards), 'Editor overlaps the keyboard'
        ux.adb('shell', 'input', 'text', 'pure-test')
        root = capture(name)
        assert any(n.get('text') == 'pure-test' for n in root.iter('node')), 'Keyboard did not reach the editor'
        back(); back(); ux.expect('编辑网址')
    def page_field(root):
        web = next(n for n in root.iter('node') if n.get('class') == 'android.webkit.WebView' and ux.visible(n))
        top, bottom = ux.bounds(web)[1], ux.bounds(web)[3]
        fields = [n for n in root.iter('node') if n.get('class') == 'android.widget.EditText' and ux.visible(n)
                  and ux.bounds(n)[1] >= top and ux.bounds(n)[3] <= bottom]
        assert fields, 'Page field missing inside the page'
        return fields[0]
    def app_nav(root, key):
        """The browser's own navigation node; the input method ships a Back label of its own."""
        return any(ux.visible(n) and n.get('package') == ux.PACKAGE and ux.match(n, labels[key]) is not None
                   for n in root.iter('node'))
    def page_input_check(name, bottom):
        """A page field keeps its keyboard, and the navigation row gives that space back while it is up."""
        ux.launch('http://127.0.0.1:8875/resident-fixture.html?name=' + name)
        root, _ = ux.window_nodes()
        ux.tap_node(page_field(root))
        root, _ = ux.window_nodes()
        keyboards = [n for n in root.iter('node') if 'inputmethod' in n.get('package', '') and ux.visible(n) and n.get('clickable') == 'true' and n.get('content-desc')]
        assert keyboards, 'Tapping a page field did not raise the keyboard'
        assert ux.bounds(page_field(root))[3] <= min(ux.bounds(n)[1] for n in keyboards), 'Page field overlaps the keyboard'
        for key in ('cd_back', 'cd_forward', 'cd_home', 'cd_menu'):
            assert not app_nav(root, key), 'Navigation stayed while a page field is typed into: ' + key
        ux.adb('shell', 'input', 'text', 'pagefield')
        root = capture(name)
        assert any('pagefield' in (n.get('text') or '') for n in root.iter('node')), 'Keyboard did not reach the page field'
        back()
        root, _ = ux.window_nodes()
        assert not any('inputmethod' in n.get('package', '') and ux.visible(n) for n in root.iter('node')), 'Keyboard stayed after back'
        assert app_nav(root, 'cd_menu'), 'Navigation row did not return with the keyboard'
    def open_tabs():
        root, _ = ux.nodes()
        patterns = [re.compile(re.escape(label).replace('%1\\$d', r'\d+'))
                    for label in ux.resource_labels('tabs_count')]
        node = next(n for n in root.iter('node')
                    if any(pattern.fullmatch(n.get('content-desc', '').split(' · ')[0]) for pattern in patterns))
        ux.tap_node(node); ux.expect(labels['tabs_search'])
    def home_forward_check(name):
        root, _ = ux.nodes()
        if ux.match(root, labels['cd_home']) is None:
            open_tabs()
            ux.tap(labels['tabs_new'])
        else:
            ux.tap(labels['cd_home'])
        ux.expect(labels['home_quick_links'])
        target = fixture + '?home-forward=' + name
        ux.launch(target); ux.expect('编辑网址'); time.sleep(.5)
        ux.tap_resource('cd_back'); ux.expect(labels['home_quick_links'])
        capture('home-forward-' + name)
        ux.tap_resource('cd_forward'); ux.expect('编辑网址')
        ux.tap('编辑网址'); ux.expect(labels['ui_address_field'])
        root, _ = ux.nodes()
        assert any(n.get('class') == 'android.widget.EditText' and n.get('text') == target
                   for n in root.iter('node')), 'Home Forward did not restore the original page'
        back(); back()
    try:
        ux.adb('reverse', 'tcp:8875', 'tcp:8875')
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        viewport(360, 800); launch(); toolbar_position(True)
        for width in (320, 360, 411, 720, 1024):
            viewport(width, 800); launch()
            root = capture(f'width-{width}')
            address = address_node()
            assert ux.bounds(address)[1] > 800, 'Bottom address preference was not preserved'
            ux.expect(labels['cd_forward'], present=width < 360 or width >= 600); ux.expect(labels['cd_reload'])
            # Bottom mode keeps the warning but opens site information from the menu card.
            ux.expect(labels['ui_insecure_connection'])
            ux.tap_resource('cd_menu'); root = ux.expect_menu()
            if width == 360:
                # The normal phone menu must stay compact. Intrinsic measurement at
                # a CJK word's minimum width used to add empty height to every tile.
                assert ux.match(root, labels['menu_exit_short']) is not None, \
                    'Normal menu pushes its exit action offscreen'
                for key in ('menu_more_tools', 'menu_settings'):
                    assert ux.match(root, labels[key]) is not None, 'Normal menu pushes its footer offscreen: ' + key
            card = next(n for n in root.iter('node') if ux.visible(n) and n.get('clickable') == 'true'
                        and sum(c.get('class') == 'android.widget.TextView' and ux.visible(c) for c in n.iter('node')) >= 2)
            ux.tap_node(card); ux.expect(labels['site_settings']); back()
            ux.expect_menu(); back(); ux.expect('编辑网址')
            if width == 1024:
                input_check('tablet-input', True)
                ux.open_settings(); root = capture('tablet-settings')
                assert any(n.get('selected') == 'true' and ux.match(n, labels['settings_appearance_operation']) is not None for n in root.iter('node')), 'Initial settings detail has no selected category'
                back(); back()
            if width == 320:
                input_check('phone-input', True)
            if width == 360:
                page_input_check('phone-bottom-page-input', True)
            if width < 360 or width >= 600:
                home_forward_check(str(width))
        for width, height, dpi in ((840, 600, 240), (840, 600, 320), (1200, 800, 240)):
            viewport(width, height, dpi=dpi)
            launch()
            ux.open_settings()
            ux.expect('settings_root')
            root = capture(f'settings-{width}-{dpi}')
            assert ux.bounds(ux.match(root, 'settings_root'))[1] == 0, 'Settings surface does not reach the window top'
            assert any(n.get('selected') == 'true' and ux.match(n, labels['settings_appearance_operation']) is not None
                       for n in root.iter('node')), f'No detail pane at {width}dp / {dpi}dpi'
            title = ux.match(root, labels['ui_default_browser'])
            status = next((n for n in (ux.match(root, labels[key]) for key in
                           ('ui_not_set_as_default', 'ui_set_as_default')) if n is not None), None)
            assert title is not None and status is not None, 'Default browser row missing'
            assert ux.bounds(title)[3] <= ux.bounds(status)[1], 'Default browser status must sit below its title'
            if width == 1200:
                # Keep this route mounted while changing density and width together.
                viewport(411, 800, dpi=420)
                narrow = capture('settings-resized-phone')
                assert not any(n.get('selected') == 'true' for n in narrow.iter('node')), 'Phone kept both panes'
                viewport(width, height, dpi=dpi)
                root = capture('settings-resized-tablet')
                assert ux.bounds(ux.match(root, 'settings_root')) == [0, 0, round(width * dpi / 160), round(height * dpi / 160)], \
                    'Open settings kept the old window width'
                search = next(n for n in root.iter('node') if n.get('class') == 'android.widget.EditText')
                ux.tap_node(search)
                deadline = time.monotonic() + 6
                while True:
                    windows, _ = ux.window_nodes()
                    if any('inputmethod' in n.get('package', '') and ux.visible(n) for n in windows.iter('node')):
                        break
                    assert time.monotonic() < deadline, 'IME not shown'
                root = capture('tablet-settings-keyboard')
                assert any(n.get('class') == 'android.widget.EditText' and n.get('focused') == 'true'
                           for n in root.iter('node')), 'Settings search lost focus'
                assert any(n.get('selected') == 'true' and ux.match(n, labels['settings_appearance_operation']) is not None
                           for n in root.iter('node')), 'Keyboard replaced the detail pane'
                back()
            back(); back()
        for width in (360, 1024):
            viewport(width, 800)
            ux.launch('http://127.0.0.1:8875/reader-fixture.html')
            ux.expect('Reader fixture', timeout=15)
            ux.menu_item(labels['reader_mode']); ux.expect_prefixed('A+', 'reader_font_larger')
            ux.expect(labels['cd_forward'], present=False); ux.expect(labels['cd_home'], present=False)
            root = capture(f'reader-{width}')
            back()
            ux.expect_prefixed('A+', 'reader_font_larger', present=False)
            ux.expect(labels['cd_forward'], present=width >= 600)
            capture(f'reader-exit-{width}')
        viewport(360, 800); launch(); toolbar_position(False)
        assert ux.bounds(address_node())[1] < 800
        for key in ('cd_back', 'cd_forward', 'cd_home', 'cd_menu'):
            node = ux.match(ux.nodes()[0], labels[key])
            assert node is not None and ux.bounds(node)[1] > 800, 'Navigation moved to the top with the address'
        input_check('phone-top-input', False)
        page_input_check('phone-top-page-input', False)
        home_forward_check('top')
        toolbar_position(True)
        viewport(320, 800, 2); launch()
        ux.menu_item(labels['menu_incognito_short']); time.sleep(.7); launch()
        home_forward_check('private-large')
        input_check('narrow-private-input', True)
        root = capture('narrow-private-large')
        assert ux.match(root, labels['incognito_badge']) is not None
        assert ux.match(root, 'Pure UX First Page') is not None
        ux.tap('菜单'); ux.expect_menu(); capture('narrow-private-menu')
        scroll_to(labels['menu_site_adblock'])
        def filter_tile():
            return next(n for n in ux.nodes()[0].iter('node') if n.get('checkable') == 'true'
                        and ux.match(n, labels['menu_site_adblock']) is not None)
        root, _ = ux.nodes()
        if ux.match(root, labels['filter_global_off']) is not None:
            ux.tap(labels['menu_site_adblock'])
            ux.expect(labels['ui_ad_filter_settings'])
            back()
        else:
            before = filter_tile()
            ux.tap_node(before)
            after = filter_tile()
            assert before.get('checked') != after.get('checked')
            assert ux.bounds(after) == ux.bounds(before), 'Toggling site filtering moved the large-font menu'
            ux.tap_node(after)
        back(); open_tabs(); capture('narrow-private-tabs')
        ux.tap(labels['ui_clear']); ux.expect(labels['omnibar_hint'])
        capture('private-close-all')
        ux.menu_item(labels['menu_incognito_exit_short'])
        viewport(1024, 420); launch(); ux.open_settings('媒体播放')
        ux.expect('默认启用增强播放'); ux.expect(labels['settings_appearance_operation'], present=False)
        capture('short-landscape-settings'); back(); back(); back()
        viewport(360, 800); launch()
        ux.adb('shell', 'cmd', 'uimode', 'night', 'yes'); time.sleep(.6)
        capture('phone-dark')
        ux.tap('菜单'); ux.expect_menu(); capture('phone-dark-menu'); back()
        # Real rotation puts three-button system navigation on the right. The dock must
        # reserve its inset (and the left cutout) for the buttons, not just an empty spacer.
        ux.adb('shell', 'wm', 'size', 'reset'); ux.adb('shell', 'wm', 'density', 'reset')
        ux.adb('shell', 'cmd', 'overlay', 'enable', cutout_overlay)
        ux.adb('shell', 'cmd', 'overlay', 'enable-exclusive', '--category',
               'com.android.internal.systemui.navbar.threebutton')
        ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', '1')
        time.sleep(1)
        launch()
        root = capture('landscape-system-navigation')
        display = ux.adb('shell', 'dumpsys', 'window', 'displays')
        nav = re.search(r'type=navigationBars frame=\[(\d+),0\]\[(\d+),(\d+)\]', display)
        cutout = re.search(r'mDisplayCutout=DisplayCutout\{insets=Rect\((\d+),', display)
        assert nav and cutout, 'Landscape navigation/cutout fixture did not apply'
        menu = ux.match(root, labels['cd_menu'])
        back_button = ux.match(root, labels['cd_back'])
        assert menu is not None and ux.bounds(menu)[2] <= int(nav[1]), 'System navigation covers Menu'
        assert back_button is not None and ux.bounds(back_button)[0] >= int(cutout[1]), 'Back ignores the cutout inset'
        ux.tap_node(menu); ux.expect_menu(); back()
        (args.output / 'layout.json').write_text(json.dumps({'checks': checks, 'passed': True}, indent=2), encoding='utf-8')
    finally:
        ux.adb('shell', 'cmd', 'overlay', 'enable-exclusive', '--category', navigation_overlay)
        ux.adb('shell', 'cmd', 'overlay', 'enable' if '[x] ' + cutout_overlay in saved_overlays else 'disable', cutout_overlay)
        ux.adb('shell', 'settings', 'put', 'system', 'user_rotation', saved_rotation)
        ux.adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', saved_auto_rotate)
        for command, old in [('size', saved_size), ('density', saved_density)]:
            override = re.search(r'Override \w+: (\S+)', old)
            ux.adb('shell', 'wm', command, override.group(1) if override else 'reset')
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', saved_font)
        mode = re.search(r'Night mode: (\w+)', saved_night)
        if mode: ux.adb('shell', 'cmd', 'uimode', 'night', mode.group(1))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--layout-only', action='store_true')
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    if args.layout_only:
        adaptive_layout(args)
        return
    checks = []
    font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale')
    document = 'organization-' + str(time.time_ns()) + '.html'
    remote = '/sdcard/Download/' + document
    ux.adb('reverse', 'tcp:8875', 'tcp:8875')

    def tap(key): ux.tap(labels[key], timeout=12)
    def confirm(key):
        ux.expect(labels[key])
        root, _ = ux.nodes()
        choices = [n for n in root.iter('node') if ux.visible(n) and
                   (n.get('text') in ux.labels(labels[key]) or n.get('content-desc') in ux.labels(labels[key]))]
        assert choices
        ux.tap_node(max(choices, key=lambda n: ux.bounds(n)[1]))
    def back(): ux.adb('shell', 'input', 'keyevent', '4'); time.sleep(.6)
    def text(value):
        # Real keyboard events also exercise focus when a non-focusable popup is the
        # active accessibility window. These fixture queries intentionally use ASCII.
        ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
               'com.purebrowser.validation.FastUiDump', 'selectAll')
        ux.adb('shell', 'input', 'text', value.replace(' ', '%s'))
        time.sleep(.7)
    def record(name):
        checks.append(name)
        _, xml = ux.nodes()
        (args.output / f'{len(checks):02d}.xml').write_text(xml, encoding="utf-8")
        (args.output / 'result.json').write_text(json.dumps({'checks': checks, 'passed': False}, indent=2), encoding="utf-8")
        print('PASS', name, flush=True)

    try:
        ux.adb('shell', 'am', 'force-stop', args.package)
        # DocumentsUI snapshots the directory when the picker opens.
        ux.push_download_document(ROOT / 'fixtures/organization-bookmarks.html', document)
        ux.launch('http://127.0.0.1:8875/capabilities-fixture.html')
        ux.menu_item('书签')
        tap('bookmarks_transfer'); tap('bookmarks_import')
        ux.choose_download_document(document)
        confirm('bookmarks_import')
        # The library can come back from the import flow at a restored scroll
        # position, leaving the imported folder row above the viewport. Flings
        # toward the top are inert boundary swipes once the list is already
        # there, so this only rescues the scrolled state.
        for _ in range(4):
            ux.adb('shell', 'input', 'swipe', '540', '900', '540', '1900', '200')
            time.sleep(.5)
        ux.tap('QA folder', timeout=12)
        ux.expect('QA empty folder')
        ux.tap('Docs')
        ux.expect('QA nested bookmark')
        record('Netscape import preserves nested and empty folders in the visible library')
        back()
        ux.expect('QA empty folder')
        back()
        ux.expect('QA folder')
        back(); back()

        ux.open_settings('外观与操作')
        previous_bottom = ux.select_toolbar_position(True)
        ux.close_settings_detail()
        ux.expect(labels['ui_edit_address'])
        root, _ = ux.nodes()
        address = ux.match(root, labels['ui_edit_address'])
        assert address is not None
        height = max(ux.bounds(n)[3] for n in root.iter('node') if ux.visible(n))
        assert ux.bounds(address)[1] > height / 2, 'Bottom address bar stayed at the top'
        ux.tap_node(address)
        text('QA nested')
        raw = ux.adb('shell', 'env', 'CLASSPATH=' + ux.UI_PROBE, 'app_process', '-Xusejit:false', '/system/bin',
                     'com.purebrowser.validation.FastUiDump', 'windows')
        root = ET.fromstring(raw)
        suggestion = ux.match(root, 'QA nested bookmark')
        assert suggestion is not None, 'Bookmark suggestion missing with IME open'
        # Suggestions and the editable field share the focused window.
        record('Bottom address bar opens bookmark suggestions while the input method remains usable')
        back(); back()
        if not previous_bottom:
            ux.open_settings('外观与操作')
            ux.select_toolbar_position(False)
            ux.close_settings_detail()

        ux.open_settings()
        tap('settings_search')
        # 'incognito' only appears in this privacy row's title, so the filtered list has exactly
        # the row this checks for.
        text('incognito')
        ux.expect(labels['ui_incognito_browsing'])
        record('Settings search finds the matching privacy setting')
        back(); back(); back()

        ux.open_settings()
        tap('settings_search')
        text('image')
        tap('context_search_image')
        ux.expect(labels['context_search_image'])
        ux.expect('Google Lens')
        record('Image-search settings result opens and scrolls to its engine choices')
        back(); back(); back()

        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')
        ux.launch('http://127.0.0.1:8875/capabilities-fixture.html')
        # Back from the searched category can leave the parent menu above the new page.
        ux.close_menu()
        # A late document commit dismisses site information from the preceding page.
        ux.expect('Request camera', timeout=15)
        ux.expect(labels['cd_reload'], timeout=15)
        ux.menu_item(labels['site_settings'])
        ux.expect(labels['site_save_reload'], timeout=12)
        root, _ = ux.nodes()
        safe = ux.stable_display_bounds(root)
        for label in (labels['action_cancel'], labels['site_save_reload']):
            node = ux.match(root, label)
            assert node is not None
            x1, y1, x2, y2 = ux.bounds(node)
            assert y1 >= safe[1] and y2 <= safe[3], (label, ux.bounds(node), safe)
        record('Website settings actions remain reachable at 200 percent system font scale')
        tap('action_cancel')
        (args.output / 'result.json').write_text(json.dumps({'checks': checks, 'passed': True}, indent=2), encoding="utf-8")
    finally:
        ux.adb('shell', 'settings', 'put', 'system', 'font_scale', font)
        ux.adb('shell', 'rm', '-f', remote)
        (args.output / 'last-screen.png').write_bytes(subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20))

if __name__ == '__main__':
    main()
