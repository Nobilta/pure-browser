#!/usr/bin/env python3
"""Manual partial-backup device regression: precheck, cancel, password, result, preview, write failure."""
import argparse, hashlib, importlib.util, json, re, subprocess, time, sys
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from release import source
from scripts.androidhost import find_tool
spec=importlib.util.spec_from_file_location('ux', ROOT/'validation/tools/emulator-ux.py'); ux=importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)
OUT=None
T={}
def label(k): return T[k]
def tap(k): ux.tap(label(k), timeout=8)
def expect(k,present=True,timeout=15): ux.expect(label(k), present=present, timeout=timeout)
checks=[]
created_files=[]
created_directories=[]


def run_cleanup(steps):
    errors=[]
    for name,step in steps:
        try:
            step()
        except Exception as error:  # every cleanup item must be attempted
            errors.append({'step':name,'error':repr(error)})
    return errors


def remove_created_directory(path):
    exists=subprocess.run(ux.ADB+['shell','test','-e',path],capture_output=True).returncode==0
    if exists:
        ux.adb('shell','rmdir',path)


def assert_backup_manifest(payload,schema,missing=()):
    expected=list(missing)
    assert schema in (3,4), 'Unsupported backup schema: '+repr(schema)
    assert payload.get('schemaVersion')==schema, (schema,payload.get('schemaVersion'))
    if schema==3:
        assert not expected, expected
        assert 'missingGroups' not in payload, payload.get('missingGroups')
        return []
    assert expected, 'schema 4 must name at least one missing group'
    assert payload.get('missingGroups')==expected, (expected,payload.get('missingGroups'))
    return expected


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def find_aapt2():
    found = find_tool('aapt2')
    assert found, 'aapt2 is required to verify the Debug APK package and manifest'
    return str(found)


def default_runner(*command):
    return subprocess.check_output(command, text=True, encoding='utf-8', stderr=subprocess.STDOUT)


def parse_apk_badging(text):
    match = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", text, re.M)
    assert match, 'Unable to parse APK package identity from aapt2 badging: ' + text[:500]
    return {'package': match.group(1), 'versionCode': int(match.group(2)), 'versionName': match.group(3)}


def manifest_is_debuggable(text):
    return re.search(r'android:debuggable\(0x0101000f\)=(?:true|0xffffffff)', text) is not None


def verify_local_debug_apk(apk_path, package, runner=None, aapt2=None):
    """Verify APK path, package id and Debug provenance without touching the device."""
    path = Path(apk_path).expanduser().resolve()
    assert path.is_file(), 'Debug APK does not exist: ' + str(path)
    assert package.endswith('.debug'), 'partial backup regression needs a .debug package for run-as: ' + package
    if runner is None:
        runner = default_runner
    if aapt2 is None:
        aapt2 = find_aapt2()
    badging = parse_apk_badging(runner(aapt2, 'dump', 'badging', str(path)))
    assert badging['package'] == package, (
        f'APK package {badging["package"]} does not match --package {package}')
    assert package == 'com.purebrowser.debug', 'Expected the Pure Browser Debug package'
    manifest = runner(aapt2, 'dump', 'xmltree', str(path), '--file', 'AndroidManifest.xml')
    assert manifest_is_debuggable(manifest), 'APK is not debuggable (not a Debug build): ' + str(path)
    metadata_path = path.parent / 'output-metadata.json'
    if metadata_path.is_file():
        metadata = json.loads(metadata_path.read_text(encoding='utf-8'))
        assert metadata.get('applicationId') == package, (metadata.get('applicationId'), package)
        assert 'debug' in str(metadata.get('variantName', '')).lower(), metadata.get('variantName')
        element = next((e for e in metadata.get('elements', [])
                        if e.get('outputFile') == path.name), None)
        assert element is not None, 'APK missing from adjacent output-metadata.json: ' + path.name
        assert int(element['versionCode']) == badging['versionCode'] and element['versionName'] == badging['versionName'], (
            'output-metadata.json version does not match APK badging')
    identity = source.read_identity(path)
    if identity['sourceSha256'] != source.fingerprint():
        raise ValueError('Debug APK source differs from the current build inputs; rebuild before testing')
    return {'path': str(path), 'sha256': sha256_file(path), 'package': badging['package'],
            'sourceSha256': identity['sourceSha256'],
            'versionCode': badging['versionCode'], 'versionName': badging['versionName']}


def verify_installed_apk(ux_module, package, info):
    """Verify the installed package identity, Debug access and SHA-256 before pm clear."""
    paths = [line.split(':', 1)[1].strip() for line in
             ux_module.adb('shell', 'pm', 'path', package).splitlines() if line.startswith('package:')]
    assert paths, 'Package not installed after adb install: ' + package
    digests = {}
    for apk_on_device in paths:
        digest = ux_module.adb('shell', 'sha256sum', apk_on_device).split()[0]
        digests[apk_on_device] = digest
        assert digest == info['sha256'], (
            f'Installed APK sha256 mismatch for {apk_on_device}: {digest} != {info["sha256"]}')
    dump = ux_module.adb('shell', 'dumpsys', 'package', package)
    assert re.search(r'\bversionCode=' + str(info['versionCode']) + r'\b', dump), 'Installed versionCode differs'
    assert f'versionName={info["versionName"]}' in dump, 'Installed versionName differs'
    ux_module.adb('shell', 'run-as', package, 'id')
    return {'package': package, 'paths': paths, 'sha256': digests[paths[0]],
            'versionCode': info['versionCode'], 'versionName': info['versionName']}


def record(msg):
    checks.append(msg); print('PASS:', msg, flush=True)
def texts():
    return [n.get('text') for n in ux.nodes()[0].iter('node') if ux.visible(n) and n.get('text')]
def set_text(text):
    root,_=ux.nodes()
    field=next(n for n in root.iter('node') if n.get('class')=='android.widget.EditText' and ux.visible(n))
    ux.tap_node(field); ux.set_text(text)
def secret_fields(value, confirm=False):
    for index in range(2 if confirm else 1):
        root,_=ux.nodes()
        fields=[n for n in root.iter('node') if n.get('class')=='android.widget.EditText' and ux.visible(n)]
        ux.tap_node(fields[index]); ux.set_text(value)
    ux.adb('shell','input','keyevent','4'); time.sleep(.5)
def back():
    ux.adb('shell','input','keyevent','4'); time.sleep(.6)
def shot(name):
    path='/sdcard/'+name+'.png'
    ux.adb('shell','screencap','-p',path)
    if path not in created_files: created_files.append(path)
    ux.adb('pull',path,str(OUT/(name+'.png')))
def dismiss_onboarding():
    for _ in range(6):
        ts=texts()
        if any(x in ts for x in ('Skip setup','跳过设置')): ux.tap('Skip setup', timeout=5); time.sleep(1.2); continue
        if 'Welcome to Pure Browser' in ts or '欢迎使用 Pure Browser' in ts:
            back(); time.sleep(.6); continue
        return
def ensure_backup_screen():
    ts=texts()
    if label('settings_export') in ts and label('settings_import') in ts: return
    ux.open_settings('备份与恢复')

def create_export(name, expect_precheck=True, unselect=()):
    ensure_backup_screen()
    tap('settings_export')
    ux.expect(label('backup_select_title'), timeout=15)
    ts=texts()
    assert label('backup_library') in ts and label('backup_tabs') in ts, ts
    assert label('search_engine_web') not in ts and label('settings_group_home') not in ts, ts
    for key in unselect:
        root,raw=ux.nodes()
        rows=[n for n in root.iter('node') if n.get('checkable')=='true' and ux.match(n,label(key)) is not None]
        assert rows, raw
        row=min(rows,key=lambda n:len(list(n.iter('node'))))
        assert row.get('checked')=='true', (key,row.attrib)
        ux.tap_node(row)
        root,raw=ux.nodes()
        rows=[n for n in root.iter('node') if n.get('checkable')=='true' and ux.match(n,label(key)) is not None]
        assert rows and min(rows,key=lambda n:len(list(n.iter('node')))).get('checked')=='false', raw
    tap('backup_select_next')
    ux.expect('Save', timeout=15)
    ux.open_downloads_directory()
    ux.expect('Save')
    set_text(name)
    ux.tap('Save')
    path='/sdcard/Download/'+name
    created_files.append(path)
    if expect_precheck:
        ux.expect(label('backup_precheck_title'), timeout=60)
    return path
def decode_file(path):
    crypto_spec=importlib.util.spec_from_file_location('backup_crypto', ROOT/'validation/tools/backup-crypto.py')
    crypto=importlib.util.module_from_spec(crypto_spec); crypto_spec.loader.exec_module(crypto)
    raw=json.loads(ux.adb('shell','cat',path))
    crypto.PASSWORD='migration-test-password'
    return crypto.decode(raw)

def main(argv=None):
    global OUT,T,checks,created_files,created_directories
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug')
    parser.add_argument('--output', type=Path, default=ROOT/'validation/results/partial-backup')
    parser.add_argument('--apk', type=Path, required=True,
                        help='Current Debug APK for --package; verified before installing or clearing app data')
    args=parser.parse_args(argv)
    assert args.serial.startswith('emulator-')
    assert args.package.endswith('.debug'), 'partial backup regression needs a debuggable package for run-as prefs fixtures'
    ux.ADB=['adb','-s',args.serial]; ux.PACKAGE=args.package; ux._onboarding_checked=True
    OUT=args.output; OUT.mkdir(parents=True,exist_ok=True)
    T=ux._translations[0]
    checks=[]; created_files=[]; created_directories=[]
    result={'checks':checks}
    prefs = 'shared_prefs/search_engines.xml'
    app = ('run-as', ux.PACKAGE)
    original = None
    try:
        # Verify local artifact and installed package identity/digest BEFORE pm clear wipes any data.
        info=verify_local_debug_apk(args.apk,args.package)
        result['apk']=info['path']; result['apkSha256']=info['sha256']
        result['apkVersion']={'versionCode':info['versionCode'],'versionName':info['versionName']}
        result['sourceSha256']=info['sourceSha256']
        ux.adb('install','-r', info['path'])
        result['installedApk']=verify_installed_apk(ux,args.package,info)
        prefix='t3a-'+str(time.time_ns())+'-'
        ux.adb('shell','pm','clear',ux.PACKAGE)
        ux.adb('shell','am','start','-W','-n',ux.PACKAGE+'/com.purebrowser.MainActivity','-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER')
        time.sleep(1); dismiss_onboarding()

        # 1) all-selected success remains the complete schema 3 control.
        name0=prefix+'complete.json'
        p0=create_export(name0,expect_precheck=False)
        ux.expect(label('password_backup_create'), timeout=12)
        secret_fields('migration-test-password', confirm=True)
        tap('ui_ok')
        ux.expect(label('settings_exported'), timeout=90)
        ts=texts()
        assert label('backup_partial_title') not in ts and label('backup_not_backed_up') not in ts, ts
        tap('backup_done')
        payload=decode_file(p0)
        assert_backup_manifest(payload,3)
        assert 'migration' in payload
        record('All-selected successful export shows the complete result and writes schema 3 without missingGroups')

        ux.adb('shell','am','force-stop',ux.PACKAGE)
        original = ux.snapshot_device_file(prefs, prefix=app, accessible_root='.')
        # Corrupt the search engine store only for the partial-backup checks.
        xml="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"current_engine_id\">bing</string>\n    <string name=\"custom_engines\">{not json</string>\n</map>\n"
        ux.restore_device_snapshot(prefs, ux.DeviceFileSnapshot(True, xml.encode()), prefix=app)
        ux.adb('shell','am','start','-W','-n',ux.PACKAGE+'/com.purebrowser.MainActivity','-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER')
        time.sleep(1.5)

        # 2) partial precheck then cancel
        name1=prefix+'cancel.json'
        p1=create_export(name1)
        ts=texts()
        assert label('backup_cannot_save') in ts and label('backup_can_save') in ts and label('search_engine_web') in ts, ts
        expect('backup_partial_action')
        shot('t3a-precheck')
        tap('action_cancel')
        expect('backup_precheck_title', present=False, timeout=6)
        exists=subprocess.run(ux.ADB+['shell','test','-e',p1]).returncode
        assert exists!=0, 'cancelled precheck must delete the empty SAF document'
        record('Partial precheck lists names; Cancel closes and deletes the empty document')

        # 3) An unselected group is missing, not failed; a selected unreadable group is both.
        name2=prefix+'partial.json'
        p2=create_export(name2,unselect=('package_migration_group_passwords',))
        ts=texts()
        assert label('search_engine_web') in ts and label('package_migration_group_passwords') not in ts, ts
        tap('backup_partial_action')
        ux.expect(label('password_backup_create'), timeout=12)
        secret_fields('migration-test-password', confirm=True)
        tap('ui_ok')
        ux.expect(label('backup_partial_title'), timeout=90)
        ts=texts()
        assert label('backup_not_backed_up') in ts and label('backup_backed_up') in ts, ts
        not_backed=ts.index(label('backup_not_backed_up')); backed=ts.index(label('backup_backed_up'))
        assert not_backed<backed, ts
        failed_text=ts[not_backed+1:backed]
        assert label('search_engine_web') in failed_text, failed_text
        assert label('package_migration_group_browser') not in failed_text, failed_text
        assert label('package_migration_group_passwords') not in ts, 'An unselected group must not be reported as failed: '+repr(ts)
        assert label('backup_view_file') in ts and label('backup_done') in ts, ts
        shot('t3a-result')
        tap('backup_done')
        payload=decode_file(p2)
        missing=assert_backup_manifest(payload,4,['passwords','webSearch'])
        assert 'migration' in payload
        result['groupAttribution']={'missingGroups':missing,'failedGroups':['webSearch']}
        record('Schema 4 lists unselected passwords plus failed webSearch as missing, while the result names only webSearch as failed')

        # 4) restore preview lists and cancel
        ensure_backup_screen()
        tap('settings_import')
        ux.open_downloads_directory()
        ux.expect(name2, timeout=15)
        root,_=ux.nodes()
        row=next(n for n in root.iter('node') if n.get('resource-id','').endswith('/item_root') and ux.match(n,name2) is not None)
        ux.tap_node(row)
        ux.expect(label('password_backup_open'), timeout=15)
        secret_fields('migration-test-password')
        tap('ui_ok')
        ux.expect(label('migration_replace_action'), timeout=30)
        ts=texts()
        assert label('backup_not_restored') in ts and label('backup_will_restore') in ts, ts
        assert label('search_engine_web') in ts and label('package_migration_group_passwords') in ts, ts
        shot('t3a-restore-preview')
        tap('action_cancel')
        expect('migration_replace_action', present=False, timeout=6)
        time.sleep(.5)
        record('Restore preview lists Won’t be restored / Will be restored names and Cancel closes the preview')

        # 5) write failure after confirming partial precheck
        name3=prefix+'fail.json'
        p3=create_export(name3)
        tap('backup_partial_action')
        ux.expect(label('password_backup_create'), timeout=12)
        ux.adb('shell','rm','-f',p3); ux.adb('shell','mkdir',p3)
        created_files.remove(p3); created_directories.append(p3)
        secret_fields('migration-test-password', confirm=True)
        tap('ui_ok')
        ux.expect(label('settings_backup_failed'), timeout=30)
        expect('settings_backup_not_saved')
        ts=texts()
        assert label('password_backup_create') not in ts, ts
        assert label('backup_backed_up') not in ts and label('backup_not_backed_up') not in ts, ts
        shot('t3a-write-failure')
        tap('ui_ok')
        record('Unavailable export document reports Backup failed without listing backed-up groups and closes the password dialog')
    except Exception as error:
        result['error']=repr(error)
        raise
    finally:
        primary=sys.exc_info()[0] is not None
        steps=[('file:'+path,lambda path=path:ux.adb('shell','rm','-f',path)) for path in created_files]
        steps += [('directory:'+path,lambda path=path:remove_created_directory(path)) for path in created_directories]
        if original is not None:
            steps.append(('stop', lambda: ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)))
            steps.append(('search-engines', lambda: ux.restore_device_snapshot(prefs, original, prefix=app)))
        cleanup_errors=run_cleanup(steps)
        result['passed'] = not primary and not cleanup_errors
        if cleanup_errors:
            result['cleanupErrors']=cleanup_errors
            print('CLEANUP FAILED:',json.dumps(cleanup_errors,ensure_ascii=False),flush=True)
        try:
            (OUT/'result.json').write_text(json.dumps(result,indent=2,ensure_ascii=False),encoding='utf-8')
        except Exception as write_error:
            if not primary: raise
            print('RESULT WRITE FAILED:',repr(write_error),flush=True)
        if cleanup_errors and not primary:
            raise AssertionError('Cleanup failed: '+json.dumps(cleanup_errors,ensure_ascii=False))
    print('ALL T3a AUTO CHECKS PASSED')


if __name__=='__main__': main()
