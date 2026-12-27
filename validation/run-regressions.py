#!/usr/bin/env python3
"""Run signed-APK regressions serially and bind every stage to one verified artifact."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time

from tools.hostencoding import ensure_utf8

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'validation/results'


def positive_int(value):
    try:
        number = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError('must be a positive integer') from error
    if number <= 0:
        raise argparse.ArgumentTypeError('must be a positive integer')
    return number


def atomic_write_json(path, value):
    """Replace a suite state file without exposing a partial JSON document."""
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=path.parent,
                                         prefix=path.name + '.', suffix='.tmp', delete=False) as output:
            temporary = Path(output.name)
            json.dump(value, output, ensure_ascii=False, indent=2)
            output.write('\n')
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def web_view_provider(dump):
    match = re.search(r'Current WebView package \(name, version\):\s*\(([^,\s]+),\s*([^)]+)\)', dump)
    if not match:
        raise AssertionError('Cannot determine the current WebView package and version')
    return {'package': match.group(1), 'version': match.group(2).strip()}


class TerminationSignal(Exception):
    """Catchable POSIX termination signal routed through normal suite cleanup."""

    def __init__(self, signum):
        super().__init__('received ' + signal.Signals(signum).name)
        self.signum = signum


def run_stage(command, *, env, output, timeout, cleanup_timeout=15):
    if os.name == 'nt':
        # Preserve Windows' existing termination path. POSIX process groups and SIGINT
        # cleanup below are not equivalent to Windows console groups / job objects.
        try:
            return subprocess.run(command, cwd=ROOT, env=env, stdout=output,
                                  stderr=subprocess.STDOUT, timeout=timeout).returncode
        except subprocess.TimeoutExpired:
            return -1
    process = subprocess.Popen(command, cwd=ROOT, env=env, stdout=output,
                               stderr=subprocess.STDOUT, start_new_session=True)

    def kill_stage_group():
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass

    try:
        code = process.wait(timeout=timeout)
    except (Exception, KeyboardInterrupt) as error:
        try:
            # Interrupt the Python stage first so its finally blocks can stop fixtures
            # and restore device settings before its remaining descendants are killed.
            process.send_signal(signal.SIGINT)
            try:
                process.wait(timeout=cleanup_timeout)
            except subprocess.TimeoutExpired:
                pass
        finally:
            kill_stage_group()
            process.wait()
        if isinstance(error, subprocess.TimeoutExpired):
            return -1
        raise
    if code < 0:
        # A signal can kill the stage before its finally blocks stop its fixtures.
        kill_stage_group()
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    artifact = parser.add_mutually_exclusive_group(required=True)
    artifact.add_argument('--apk', type=Path, help='Signed APK whose SHA-256 must match the installed package')
    artifact.add_argument('--build-manifest', type=Path, help='JSON containing the expected sha256 of the signed APK')
    parser.add_argument('--label', default='capabilities')
    parser.add_argument('--resume', action='store_true', help='Reuse passed stages only for the same APK and emulator')
    parser.add_argument('--stages', nargs='+', help='Run named stages only; recorded in the suite manifest')
    parser.add_argument('--profile', choices=['fast', 'smoke', 'tabs', 'full'], default='smoke',
                        help='fast, smoke (default), focused tab lifecycle, or all registered release stages; --stages overrides it')
    parser.add_argument('--cycles', type=positive_int, help='Override menu/settings repeat counts for this run')
    parser.add_argument('--keep-going', action='store_true',
                        help='Run every selected stage and report all failures instead of stopping at the first')
    parser.add_argument('--shard', metavar='N/M',
                        help='Run only shard N of M stages; use a separate emulator per shard')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-'), 'Use a dedicated emulator: regressions seed test data'
    assert re.fullmatch(r'[a-z0-9-]+', args.label), 'Use a short filename-safe label'
    OUT.mkdir(exist_ok=True)
    adb = ['adb', '-s', args.serial]

    def device(*command):
        return subprocess.check_output(adb + list(command), text=True, encoding="utf-8", timeout=30).strip()

    def apk_hash():
        path = device('shell', 'pm', 'path', 'com.purebrowser').partition(':')[2].strip()
        return device('shell', 'sha256sum', path).split()[0]

    sdk = device('shell', 'getprop', 'ro.build.version.sdk')
    shard = None
    if args.shard:
        match = re.fullmatch(r'([1-9]\d*)/([1-9]\d*)', args.shard)
        assert match, '--shard must look like 1/3'
        shard = (int(match.group(1)), int(match.group(2)))
        assert shard[0] <= shard[1], '--shard N must not exceed M'
    if int(sdk) < 30:
        parser.error('API 29 regression support has been removed; use an API 30+ emulator.')
    expected = (hashlib.sha256(args.apk.read_bytes()).hexdigest() if args.apk
                else json.loads(args.build_manifest.read_text(encoding="utf-8"))['sha256'])
    assert apk_hash() == expected, 'Installed APK does not match the build manifest'
    label = args.label + ('-shard' + str(shard[0]) if shard else '')
    prefix = 'api' + sdk + '-' + label
    summary = OUT / (prefix + '-suite.json')
    avd = device('emu', 'avd', 'name').splitlines()[0]
    result = {'serial': args.serial, 'sdk': sdk, 'apkSha256': expected,
              'startedAt': time.strftime('%Y-%m-%d %H:%M:%S'), 'stages': [], 'priorAttempts': []}
    if summary.exists():
        old = json.loads(summary.read_text(encoding="utf-8"))
        if args.resume:
            assert old['apkSha256'] == expected and old['device']['avd'] == avd, 'Cannot mix artifacts or devices'
            assert (old.get('endApkMatchesStart') is True
                    and old.get('endApkSha256') == expected
                    and old.get('endApkReadError') is None), \
                'Cannot resume stages without a successful end-of-run APK verification'
            result = old
        else:
            summary.rename(OUT / (prefix + '-suite-' + str(time.time_ns()) + '.json'))
    validation = ROOT / 'validation'
    source_dirs = [validation, *(validation / name for name in ('regressions', 'tools', 'fixtures', 'fixtures/filter-lists'))]
    source_types = {'.py', '.java', '.html', '.js', '.css', '.png', '.mp4', '.mpd', '.m3u8', '.txt'}
    # JSON is limited to the served fixtures. Hashing the validation/ root manifests too would make
    # every `npm install` or Dependabot lockfile rewrite discard all passed stages on --resume.
    scripts = sorted(p for directory in source_dirs for p in directory.iterdir()
                     if p.is_file() and (p.suffix in source_types
                                         or (p.suffix == '.json' and directory == validation / 'fixtures')))
    scripts.append(ROOT / 'scripts/androidhost.py')
    test_hash = hashlib.sha256(b''.join(p.relative_to(ROOT).as_posix().encode() + b'\0' + p.read_bytes()
                                       for p in scripts)).hexdigest()
    if args.resume:
        assert result.get('testSourcesSha256') == test_hash, 'Test definitions changed; start a new suite'
    previous_device = result.get('device') if args.resume else None
    android = device('shell', 'getprop', 'ro.build.version.release')
    web_view = device('shell', 'dumpsys', 'webviewupdate')
    provider = web_view_provider(web_view)
    if args.resume:
        assert result.get('sdk') == sdk and android and previous_device.get('android') == android, \
            'Cannot resume with a different Android SDK or release'
        old_provider = (previous_device.get('webViewProvider')
                        or web_view_provider(previous_device['webView']))
        assert old_provider == provider, 'Cannot resume with a different WebView package or version'
        result.setdefault('previousEnvironments', []).append({
            'resumedAt': time.strftime('%Y-%m-%d %H:%M:%S'), 'serial': result['serial'],
            'sdk': result['sdk'], 'device': previous_device})
        result['serial'] = args.serial
    result['testSourcesSha256'] = test_hash
    result['device'] = {'avd': avd, 'android': android, 'webView': web_view,
                        'webViewProvider': provider}

    # Exercise new capabilities and recent lifecycle fixes before the older feature matrix.
    upgrade = [('update-launch', 'update-launch-regression.py'),
               ('system-media', 'system-media-regression.py'),
               ('capture', 'capture-regression.py'), ('resources', 'script-resources-regression.py'),
               ('organization', 'organization-regression.py'), ('resident', 'resident-regression.py')]
    if int(sdk) >= 37:
        upgrade.insert(0, ('profiles', 'profile-cleanup-regression.py'))
    stages = [('media-lifecycle', ['media-lifecycle-regression.py', '--output', str(OUT / (prefix + '-media-lifecycle'))]),
              ('media-lockscreen', ['lifecycle-boundaries-regression.py', '--section', 'media', '--output', str(OUT / (prefix + '-media-lockscreen'))]),
              ('omnibar', ['omnibar-regression.py', '--output', str(OUT / (prefix + '-omnibar'))]),
              ('private-lifecycle', ['lifecycle-boundaries-regression.py', '--section', 'private', '--output', str(OUT / (prefix + '-private-lifecycle'))]),
              ('download-opening', ['download-opening-regression.py', '--output', str(OUT / (prefix + '-download-opening'))]),
              ('download-management', ['download-management-regression.py', '--output', str(OUT / (prefix + '-download-management'))]),
              # Real held-finger dismissal, repeated reopening, and exit lifecycle.
              # MotionInstrumentation separately reverses an observed moving sheet.
              ('motion-gesture', ['gesture-dismiss-regression.py', '--output', str(OUT / (prefix + '-motion-gesture'))]),
              ('motion-interruption', ['motion-interruption-regression.py', '--output', str(OUT / (prefix + '-motion-interruption'))]),
              # Blocking by hand: a long press on a resource, and the element picker. Both
              # end in a rule the engine may quietly drop, so both are checked against the
              # page's own report of what is still showing afterwards.
              ('block-element', ['block-element-regression.py']),
              # A file the page built in memory. Its bytes never travel over an address any engine
              # can fetch, so nothing else in this list covers it.
              ('blob-download', ['blob-download-regression.py', '--output', str(OUT / (prefix + '-blob-download'))])]
    stages += [(name, [script, '--package', 'com.purebrowser', '--output', str(OUT / (prefix + '-' + name))])
               for name, script in upgrade]
    additions = ['ftp-hls', 'reader-popup', 'tab-preview', 'site-filter', 'userscript-services', 'address-chrome']
    if int(sdk) >= 33:  # These fixtures switch per-app locales through Android's locale service.
        additions += ['compact-ui', 'image-search', 'reader-sharing']
    stages += [(name, [name + '-regression.py', '--output', str(OUT / (prefix + '-' + name))])
               for name in additions]
    stages += [('cosmetic-flash', ['cosmetic-flash-regression.py']),
               ('bookmark-drag', ['bookmark-drag-regression.py']),
               ('site-storage', ['site-storage-regression.py']),
              ('desktop-mode', ['desktop-mode-regression.py']),
              ('menu-navigation', ['menu-navigation-regression.py']),
              ('security', ['security-regression.py']),
              ('navigation-recovery', ['navigation-recovery-regression.py']), ('download', ['download-regression.py']),
              ('developer-tools', ['developer-tools-regression.py']),
              ('developer-tools-network', ['developer-tools-regression.py', '--network-only']),
              ('browser', ['emulator-ux.py', 'regress']),
              ('video-blob', ['video-regression.py', '--variant', 'blob'])]
    stages += [(part, ['capabilities-regression.py', '--section', part])
               for part in ['site', 'permissions', 'bookmarks', 'downloads', 'layout']]
    stages += [('features-' + part, ['features-regression.py', '--section', part])
               for part in ['scripts', 'imports', 'filters', 'dialogs', 'media']]
    stages += [('video-' + variant, ['video-regression.py', '--variant', variant] +
                (['--expect-enhanced'] if int(sdk) >= 34 and variant in ['cross', 'popup-cross', 'custom-cross'] else []))
               for variant in ['standard', 'custom', 'custom-blob', 'custom-cross', 'custom-csp', 'cross', 'square', 'popup', 'popup-cross']]
    stages += [('settings-back', ['settings-back-regression.py']), ('settings', ['settings-regression.py']),
               ('productivity', ['productivity-regression.py']), ('home-shortcut', ['home-shortcut-regression.py'])]
    if int(sdk) >= 33:
        stages += [('userscript-editor', ['userscript-editor-regression.py', '--output', str(OUT / (prefix + '-userscript-editor'))]),
                   ('features-script_input', ['features-regression.py', '--section', 'script_input'])]
        stages += [('locale', ['locale-regression.py']), ('productivity-visual', ['productivity-visual-regression.py'])]
    stages += [('settings-navigation', ['settings-regression.py', '--section', 'navigation'])]
    if args.stages:
        unknown = set(args.stages) - {name for name, _ in stages}
        assert not unknown, 'Unknown regression stages: ' + ', '.join(sorted(unknown))
        stages = [(name, command) for name, command in stages if name in args.stages]
    elif args.profile != 'full':
        profiles = {
            # The fastest useful gate: address bar, normal/private tab lifecycle and settings.
            'fast': {'omnibar', 'resident', 'settings-navigation'},
            'smoke': {'omnibar', 'resident', 'browser', 'features-dialogs'},
            'tabs': {'resident', 'tab-preview', 'media-lifecycle', 'media-lockscreen', 'private-lifecycle', 'menu-navigation', 'video-popup', 'video-popup-cross'},
        }
        stages = [(name, command) for name, command in stages if name in profiles[args.profile]]
    else:
        # Full settings already contains navigation; keep the targeted alias out of full.
        stages = [(name, command) for name, command in stages if name != 'settings-navigation']
    if shard:
        stages = [(name, command) for index, (name, command) in enumerate(stages) if index % shard[1] == shard[0] - 1]
        if not stages:
            parser.error('The selected shard contains no regression stages; use fewer shards or a different shard')
    selected = [name for name, _ in stages]
    if args.resume:
        assert result.get('selectedStages', selected) == selected, 'Cannot resume with a different regression scope'
    result['selectedStages'] = selected
    result['profile'] = 'custom' if args.stages else args.profile
    if shard:
        result['profile'] += '-shard' + str(shard[0]) + 'of' + str(shard[1])

    # Four menu cycles cover the four Back delays once; more is a stress run. Two settings
    # cycles cover both gesture directions once. `--cycles` overrides both for a targeted stress.
    menu_cycles = args.cycles or 4
    settings_cycles = args.cycles or 2
    execution_config = {'cycles': {name: cycles for name, cycles in
                                  (('menu-navigation', menu_cycles), ('settings-back', settings_cycles))
                                  if name in selected}}
    if args.resume:
        assert result.get('executionConfig') == execution_config, 'Cannot resume with a different execution configuration'
    result['executionConfig'] = execution_config

    def save():
        atomic_write_json(summary, result)

    def save_while_preserving_error():
        try:
            save()
        except Exception as error:
            print('STATE WRITE FAILED: ' + repr(error), file=sys.stderr, flush=True)

    result.update(status='running', error=None)
    result.pop('completedAt', None)
    for key in ('endApkSha256', 'endApkMatchesStart', 'endApkReadError', 'artifactCheckedAt'):
        result.pop(key, None)
    # Verified once at the start and once in the common finally path: re-running
    # `pm path` + sha256sum before every stage costs dozens of adb round trips.
    primary_error = None
    previous_signal_handlers = {}

    def handle_termination_signal(signum, _frame):
        # Repeat termination signals must not interrupt stage group cleanup.
        for caught in (signal.SIGTERM, signal.SIGHUP):
            signal.signal(caught, signal.SIG_IGN)
        raise TerminationSignal(signum)

    try:
        if os.name != 'nt':
            for signum in (signal.SIGTERM, signal.SIGHUP):
                previous_signal_handlers[signum] = signal.signal(signum, handle_termination_signal)
        save()
        for name, arguments in stages:
            if any(stage['stage'] == name and stage['exitCode'] == 0 for stage in result['stages']):
                continue
            for old in list(result['stages']):
                if old['stage'] == name:
                    result['priorAttempts'].append(old)
                    result['stages'].remove(old)
            log = OUT / (prefix + '-' + name + '-' + str(time.time_ns()) + '.log')
            command = [sys.executable, str(ROOT / 'validation' / ('tools' if arguments[0] == 'emulator-ux.py' else 'regressions') / arguments[0]), *arguments[1:]]
            if name == 'menu-navigation':
                command += ['--cycles', str(menu_cycles)]
            elif name == 'settings-back':
                command += ['--cycles', str(settings_cycles)]
            if arguments[0] != 'emulator-ux.py':
                command += ['--serial', args.serial]
            result['activeStage'] = name
            save()
            print('START:', name, flush=True)
            started = time.monotonic()
            with log.open('w', encoding='utf-8') as output:
                code = run_stage(command,
                    env={**os.environ, 'ANDROID_SERIAL': args.serial,
                         'PYTHONUTF8': '1', 'PYTHONIOENCODING': 'utf-8'}, output=output,
                    # These routes include repeated returns, recreation and rotation.
                    # Give their full UI matrices enough time on a busy local emulator.
                    timeout=900 if name in {'menu-navigation', 'settings-back', 'settings'} else 600)
            result['stages'].append({'stage': name, 'exitCode': code, 'apkSha256': expected,
                                     'seconds': round(time.monotonic() - started, 1), 'log': log.name})
            save()
            print(('PASS:' if code == 0 else 'FAIL:'), name, 'log=' + log.name, flush=True)
            if code != 0:
                result.update(status='failed', error=name)
                save()
                if not args.keep_going:
                    raise SystemExit(code if code > 0 else 1)
        failed = [stage['stage'] for stage in result['stages'] if stage['exitCode'] != 0]
        result.pop('activeStage', None)
        if failed:
            result.update(status='failed', error=', '.join(failed))
            save()
            print('FAILED:', len(failed), 'stage(s):', ', '.join(failed), flush=True)
            raise SystemExit(1)
        result.pop('error', None)
    except BaseException as error:
        primary_error = error
        if isinstance(error, TerminationSignal):
            result.update(status='interrupted', error=str(error))
            save_while_preserving_error()
            raise SystemExit(128 + error.signum) from None
        if isinstance(error, KeyboardInterrupt):
            result.update(status='interrupted', error='interrupted')
        elif not isinstance(error, SystemExit):
            result.update(status='failed', error=type(error).__name__ + ': ' + str(error))
        save_while_preserving_error()
        raise
    finally:
        for signum, handler in previous_signal_handlers.items():
            signal.signal(signum, handler)
        final_read_error = None
        try:
            end_apk_hash = apk_hash()
        except BaseException as error:
            final_read_error = error
            result.update(endApkSha256=None, endApkMatchesStart=None,
                          endApkReadError=type(error).__name__ + ': ' + str(error))
        else:
            result.update(endApkSha256=end_apk_hash, endApkMatchesStart=end_apk_hash == expected,
                          endApkReadError=None)
        result['artifactCheckedAt'] = time.strftime('%Y-%m-%d %H:%M:%S')
        pending_error = None
        if primary_error is None:
            result.pop('completedAt', None)
            if final_read_error is not None:
                if isinstance(final_read_error, KeyboardInterrupt):
                    result.update(status='interrupted', error='Final APK read interrupted')
                else:
                    result.update(status='failed', error='Final APK read failed: ' + str(final_read_error))
                pending_error = final_read_error
            elif not result['endApkMatchesStart']:
                result.update(status='failed', error='Installed APK changed during regression')
                pending_error = AssertionError('Installed APK changed during regression')
            else:
                result.pop('error', None)
                result.update(status='completed', completedAt=time.strftime('%Y-%m-%d %H:%M:%S'))
        if primary_error is None and pending_error is None:
            save()
        else:
            save_while_preserving_error()
        if pending_error is not None:
            raise pending_error
    print('COMPLETED:', len(result['stages']), 'stages; APK', expected, flush=True)


if __name__ == '__main__':
    ensure_utf8()
    main()
