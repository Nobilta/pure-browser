#!/usr/bin/env python3
"""Compare visible WebView and tab-card pixels across a two-tab roundtrip and a live page edit."""
import argparse
import importlib
import io
import json
from pathlib import Path
import subprocess
import sys
import time
import urllib.request

from PIL import Image

VALIDATION = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(VALIDATION / 'tools'))
ux = importlib.import_module('emulator-ux')
from fixture_server import reverse_fixture_port

COLOURS = {
    'C': ((40, 128, 54), (182, 69, 148)),
    'A': ((179, 56, 70), (24, 120, 91)),
    'B': ((56, 99, 189), (214, 140, 55)),
    'changed': ((132, 79, 163), (19, 158, 172)),
}


def open_grid():
    root, _ = ux.nodes()
    prefixes = tuple(label.split('%1$d')[0] for label in ux.resource_labels('tabs_count'))
    button = next(n for n in root.iter('node') if ux.visible(n) and
                  n.get('content-desc', '').startswith(prefixes))
    ux.tap_node(button)
    ux.expect(ux._translations[0]['tabs_search'])


def find_card(root, title):
    close = ux._translations[0]['cd_close_tab']
    # Compose may suppress click on an already-selected tab. Its title and independent
    # close action still share the same card bounds as every other tab.
    candidates = [node for node in root.iter('node')
                  if ux.match(node, title) is not None and ux.match(node, close) is not None]
    return min(candidates, key=lambda n: len(list(n.iter('node'))), default=None)


def visible_cards(case, pages):
    root, _ = ux.nodes()
    if any(find_card(root, case + ' ' + page) is None for page in pages):
        # Older tabs can fill the first grid rows. Filter only when our cards are off screen.
        ux.tap_resource('tabs_search')
        ux.set_text(case)
        ux.adb('shell', 'input', 'keyevent', '4')
        ux.expect(case + ' ' + pages[0])
        root, _ = ux.nodes()
    cards = {page: find_card(root, case + ' ' + page) for page in pages}
    assert all(node is not None for node in cards.values()), 'Missing fixture cards: ' + str(list(pages))
    return cards


def assert_pixels(output, name, regions):
    # Both halves stretch vertically. Sampling across three heights rejects partial/blank copies.
    deadline = time.monotonic() + 4
    while True:
        png = subprocess.check_output(ux.ADB + ['exec-out', 'screencap', '-p'], timeout=20)
        with Image.open(io.BytesIO(png)) as frame:
            image = frame.convert('RGB')
        matches = True
        samples = {}
        for page, (bounds, palette) in regions.items():
            left, top, right, bottom = bounds
            actual = []
            for y in (0.62, 0.72, 0.82):
                for x, expected in zip((0.26, 0.74), COLOURS[palette]):
                    pixel = image.getpixel((int(left + (right - left) * x), int(top + (bottom - top) * y)))
                    actual.append(pixel)
                    matches &= all(abs(value - wanted) <= 16 for value, wanted in zip(pixel, expected))
            samples[page] = {'palette': palette, 'expectedLeftRight': COLOURS[palette], 'bounds': bounds, 'pixels': actual}
        if matches or time.monotonic() >= deadline:
            (output / (name + '.png')).write_bytes(png)
            if not matches:
                (output / (name + '-failure.json')).write_text(json.dumps(samples, indent=2), encoding='utf-8')
            assert matches, name + ': ' + json.dumps(samples)
            return samples
        time.sleep(.12)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, default=VALIDATION / 'results/tab-preview')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a project QA emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    case = 'Preview' + str(time.time_ns())[-9:]
    fixture = 'http://127.0.0.1:8875/tab-preview-fixture.html'
    with urllib.request.urlopen(fixture, timeout=4) as response:
        assert response.status == 200, 'Start the project QA fixture server'
    package_path = ux.adb('shell', 'pm', 'path', args.package).splitlines()[0].partition(':')[2]
    metadata = {'package': args.package, 'serial': args.serial,
                'apkSha256': ux.adb('shell', 'sha256sum', package_path).split()[0]}
    (args.output / 'artifact.json').write_text(json.dumps(metadata, indent=2), encoding='utf-8')
    checks = {}

    def web(name, palette):
        view = ux.web_view(timeout=25)
        checks[name] = assert_pixels(args.output, name, {'web': (ux.bounds(view), palette)})

    def grid(name, a, b):
        open_grid()
        cards = visible_cards(case, ['A', 'B'])
        regions = {p: (ux.bounds(cards[p]), palette) for p, palette in [('A', a), ('B', b)]}
        checks[name] = assert_pixels(args.output, name, regions)

    with reverse_fixture_port(ux.adb, 8875):
        ux.launch()  # Complete first-run UI before opening the fixture.
        for page in ('A', 'B'):
            ux.launch(fixture + '?case=' + case + '&page=' + page)
            web('page-' + page, page)
        grid('grid-B-current', 'A', 'B')
        ux.tap(case + ' A')
        web('return-A', 'A')
        ux.tap('Change page colours')
        web('page-A-edited', 'changed')
        grid('grid-A-edited', 'changed', 'B')
        ux.tap(case + ' B')
        web('return-B', 'B')
        ux.tap('Change page colours')
        web('page-B-edited', 'changed')
        ux.adb('shell', 'input', 'keycombination', '113', '59', '61')
        web('shortcut-A', 'changed')
        grid('grid-edited-on-leaving', 'changed', 'changed')
        ux.tap(case + ' B')
        ux.tap('Delayed navigation')
        # Wait for the server to observe the navigation before switching away. A touch sent
        # in the same frame as a tab switch can otherwise be cancelled by WebView.
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            with urllib.request.urlopen(f'http://127.0.0.1:8875/__preview-start?case={case}', timeout=3) as response:
                if response.read() == b'1':
                    break
            time.sleep(.1)
        else:
            raise AssertionError('The delayed navigation never reached the fixture')
        ux.adb('shell', 'input', 'keycombination', '113', '59', '61')
        web('while-B-loading', 'changed')
        open_grid()
        # The open grid updates in place. A single accessibility connection can keep
        # returning B's old title, so match C and take its bounds from a fresh tree.
        deadline = time.monotonic() + 15
        while True:
            root, raw = ux.nodes()
            card = find_card(root, case + ' C')
            if card is not None:
                break
            if time.monotonic() >= deadline:
                (args.output / 'background-failure.xml').write_text(raw, encoding='utf-8')
                raise AssertionError('Missing background tab card: ' + case + ' C')
            time.sleep(.2)
        checks['background'] = assert_pixels(args.output, 'background', {'C': (ux.bounds(card), 'C')})
        ux.tap(case + ' C')
        web('return-C', 'C')
        # B navigated to C in place. End on A so ignored shortcuts cannot pass.
        # Send the entire sequence in one shell without screenshots, sleeps or UI tree reads.
        previous = 'input keycombination 113 59 61'
        following = 'input keycombination 113 61'
        ux.adb('shell', 'sh', '-ec', '\n'.join([previous, following, previous, following, previous]))
        web('rapid-return-A', 'changed')
        open_grid()
        cards = visible_cards(case, ['A', 'C'])
        checks['rapid'] = assert_pixels(args.output, 'rapid', {
            page: (ux.bounds(node), 'C' if page == 'C' else 'changed') for page, node in cards.items()})
        for page in ('A', 'C'):
            card = visible_cards(case, [page])[page]
            ux.tap_node(ux.match(card, ux._translations[0]['cd_close_tab']))
        if ux.match(ux.nodes()[0], ux._translations[0]['tabs_search']) is not None:
            ux.adb('shell', 'input', 'keyevent', '4')
        pages = [str(i) for i in range(1, 15)]
        for page in pages:
            ux.launch(fixture + '?case=' + case + '&page=' + page)
        ux.expect(case + ' 14')
        for attempt in range(2):
            open_grid()
            selected = find_card(ux.nodes()[0], case + ' 14')
            assert selected is not None and selected.get('selected') == 'true', 'Current tab missing at open'
            if attempt == 0:
                ux.adb('shell', 'input', 'keyevent', '4')
                # Wait for the toolbar to return to the accessibility tree after the sheet exits.
                ux.expect(ux._translations[0]['cd_menu'])
        for page in reversed(pages):
            card = visible_cards(case, [page])[page]
            ux.tap_node(ux.match(card, ux._translations[0]['cd_close_tab']))
        if ux.match(ux.nodes()[0], ux._translations[0]['tabs_search']) is not None:
            ux.adb('shell', 'input', 'keyevent', '4')
    (args.output / 'result.json').write_text(json.dumps(checks, indent=2), encoding='utf-8')
    print('PASS: both cards retained their own pixels, including the current page edit', flush=True)


if __name__ == '__main__':
    main()
