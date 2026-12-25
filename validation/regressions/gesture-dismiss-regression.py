#!/usr/bin/env python3
"""Drive a bottom sheet with a held finger: does it follow, settle back, and get thrown away?

The regression stages cover sheets as navigation (open, back, nested pickers). None of them touch
the dismissal gesture, because until 0.14 there was not one.

Two things here need a real gesture rather than a synthesised swipe. The first is finger tracking:
the surface's position is read back *while* the finger is still down, which a sheet that only
reacts on release would pass with a plain swipe and still be wrong. The second is to check which
anchor wins when the finger stops before release. Fast flings are a separate manual check.

Requires the app to be installed and the UI probe pushed (validation/tools/setup-ui-probe.py).
"""
import argparse
from contextlib import contextmanager
import importlib.util
import json
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ux)


class HeldGesture:
    """One finger held on the sheet; release it exactly once even when the body raises."""

    def __init__(self, send, x, y):
        self._send = send
        self.x, self.y = int(x), int(y)
        self.released = False

    def move(self, new_y):
        self.y = int(new_y)
        self._send('MOVE', self.x, self.y)

    def release(self):
        if not self.released:
            self.released = True
            self._send('UP', self.x, self.y)


@contextmanager
def held_gesture(send, x, y):
    gesture = HeldGesture(send, x, y)
    send('DOWN', gesture.x, gesture.y)
    try:
        yield gesture
    finally:
        gesture.release()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator'
    ux.ADB = ['adb', '-s', args.serial]
    ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    # Start from the browser itself: the stage is run by the suite registry, which does not
    # promise that the app is foregrounded when it begins.
    ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
    ux.launch()
    installed = ux.adb('shell', 'pm', 'path', ux.PACKAGE).partition(':')[2].strip()
    result = {'passed': False, 'apkSha256': ux.adb('shell', 'sha256sum', installed).split()[0],
              'checks': []}

    def check(name, ok, detail):
        result['checks'].append({'name': name, 'passed': bool(ok), 'detail': detail})
        print(('PASS' if ok else 'FAIL'), name, '|', detail, flush=True)
        return ok

    def sheet_node():
        root, _ = ux.window_nodes()
        return ux.match(root, 'browser_menu')

    def sheet_bounds():
        node = sheet_node()
        return ux.bounds(node) if node is not None else None

    def sheet_present():
        node = sheet_node()
        return node is not None and ux.visible(node)

    def header_point():
        """A point on the sheet's own header strip.

        Found by the tag on the sheet's content column, whose first child is the header row — above
        the part of the sheet that scrolls. A drag has to start on the surface, so a point in that
        strip, left of the close button, is the only place where the gesture under test is the
        sheet's own rather than a list's.
        """
        rect = sheet_bounds()
        if rect is None:
            return None
        left, top, right, _ = rect
        return left + (right - left) // 4, top + 40

    def await_settled():
        """Wait until the sheet stops moving.

        The gesture is only accepted once the surface has arrived — a sheet still being driven by
        the window's own entrance spring refuses the finger, deliberately, so that two things never
        move it at once. A drag started before that is ignored rather than queued, so a stage that
        gestured on the frame the sheet appeared would be testing the race, not the gesture.
        """
        deadline = time.monotonic() + 6
        previous = sheet_bounds()
        while time.monotonic() < deadline:
            time.sleep(0.3)
            current = sheet_bounds()
            if current is not None and current == previous:
                return True
            previous = current
        return False

    def open_menu():
        if not sheet_present():
            ux.close_menu()
            time.sleep(0.4)
            # Selected by the resource the toolbar button actually uses rather than a translated
            # label, so this stage does not depend on the emulator's locale.
            ux.tap_resource('cd_menu')
        ux.expect_menu()
        assert await_settled(), 'the sheet never stopped moving after it opened'

    def motionevent(kind, x, y):
        ux.adb('shell', 'input', 'motionevent', kind, str(int(x)), str(int(y)))

    def press_and_move(steps, hold):
        """Press the sheet's header, move down in steps and release; returns the header tops around it."""
        point = header_point()
        assert point is not None, 'sheet header not found'
        x, y = point
        before = sheet_bounds()[1]
        with held_gesture(motionevent, x, y) as gesture:
            time.sleep(0.2)
            moved = 0
            for step in steps:
                moved = step
                gesture.move(y + moved)
                time.sleep(0.35)
            time.sleep(hold)
            during = sheet_bounds()[1] if sheet_present() else None
        return before, during, moved

    def surface_height():
        """The content column's parent includes the handle and bottom inset."""
        root, _ = ux.window_nodes()
        menu = ux.match(root, 'browser_menu')
        surface = next(node for node in root.iter('node') if menu in node)
        _, top, _, bottom = ux.bounds(surface)
        return bottom - top

    # --- the sheet follows a held finger ------------------------------------------------
    open_menu()
    before, during, moved = press_and_move([40, 80, 120, 160], hold=0.6)
    # Touch slop is taken before the sheet starts moving, so the travel is the drag minus that.
    followed = before is not None and during is not None and (during - before) > moved * 0.5
    check('sheet follows a held finger', followed,
          f'header top {before} -> {during} while {moved}px of drag was held')
    time.sleep(1.5)
    settled = sheet_present()
    check('short drag settles the sheet back', settled,
          f'sheet still presented after releasing a {moved}px drag' if settled
          else f'a {moved}px drag dismissed the sheet below the threshold')
    if settled:
        ux.close_menu()
    time.sleep(1.0)

    # With zero release velocity, anchoredDraggable picks the nearest anchor. BrowserSheetNavigation
    # enables only Expanded and Hidden, so the midpoint separates dismissal from rebound.
    open_menu()
    height = surface_height()
    far = int(height * 0.60)
    before, during, moved = press_and_move([far // 4, far // 2, far * 3 // 4, far], hold=0.0)
    time.sleep(1.6)
    crossed = during is not None and during - before > height / 2
    pulled = not sheet_present()
    check('a long pull dismisses the sheet', crossed and pulled,
          f'{moved}px requested on a {height}px surface, top {before} -> {during}, dismissed={pulled}')
    if not pulled:
        ux.close_menu()
        time.sleep(1.0)

    # --- the threshold is what decides, not the gesture ------------------------------------
    # A drag that stops short of the share above has to settle back even though it travelled a long
    # way, which is the other half of the rule the long pull establishes. The surface's position is
    # read while the finger is still down first, so a sheet that simply refused the gesture could
    # not pass this by staying put.
    #
    # The speed half of the rule is deliberately not asserted here. Velocity comes from a fit over
    # the samples inside the last ~100ms, and adb spends about that long starting the process for
    # each event it injects, so no sequence of `input` calls can hand Compose a stream as dense as a
    # finger's. A fast flick is therefore verified by hand rather than claimed by this stage.
    open_menu()
    height = surface_height()
    short = int(height * 0.45)
    x, y = header_point()
    before = sheet_bounds()[1]
    with held_gesture(motionevent, x, y) as gesture:
        time.sleep(0.15)
        gesture.move(y + short)
        time.sleep(0.6)
        held = sheet_bounds()[1]
    time.sleep(1.5)
    reached = held is not None and short * 0.5 < held - before < height / 2
    after = sheet_bounds()
    check('a drag short of the threshold settles back where it was pulled from',
          reached and after is not None and after[1] == before,
          f'{short}px requested on a {height}px surface, top {before} -> {held} -> {after and after[1]}')
    if after is not None:
        ux.close_menu()

    result['passed'] = all(item['passed'] for item in result['checks'])
    (args.output / 'gesture-dismiss.json').write_text(
        json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
    print('RESULT:', 'PASS' if result['passed'] else 'FAIL', flush=True)
    raise SystemExit(0 if result['passed'] else 1)


if __name__ == '__main__':
    main()
