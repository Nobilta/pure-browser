#!/usr/bin/env python3
"""Build/verify the old-identity bridge and its private migration receiver. Never publishes."""
import argparse
import hashlib
import os
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

from prepare import ROOT, android_tool, run, verified_signer, verify_apk_libraries, verify_manifest, verify_prepared
from source import read_identity, require_source, verify_assets


def verify_entry(apk, identity, migration):
    badging = run(android_tool('aapt2'), 'dump', 'badging', str(apk))
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not match or match.groups() != identity:
        raise ValueError(f'Unexpected APK identity for {apk.name}')
    manifest = run(android_tool('aapt2'), 'dump', 'xmltree', str(apk), '--file', 'AndroidManifest.xml')
    verify_manifest(apk, identity[0], migration, manifest)


def verify(new_apk, bridge):
    with tempfile.TemporaryDirectory() as directory, zipfile.ZipFile(bridge) as archive:
        if 'assets/new-browser.apk' not in archive.namelist():
            raise ValueError(f'Missing embedded assets/new-browser.apk in {bridge.name}')
        receiver = Path(directory) / 'new-browser.apk'
        receiver.write_bytes(archive.read('assets/new-browser.apk'))
        verify_packages(new_apk, receiver, bridge)


def verify_packages(new_apk, receiver, bridge):
    source = read_identity(new_apk)
    signer = verified_signer(new_apk)
    native = None
    for apk, identity in ((new_apk, ('com.purebrowser', '116', '1.0.0')),
                          (receiver, ('com.purebrowser', '115', '0.99.0')),
                          (bridge, ('com.mybrowser', '115', '0.27.0'))):
        if apk != new_apk:
            if read_identity(apk) != source:
                raise ValueError('Migration build inputs differ')
            if verified_signer(apk) != signer:
                raise ValueError('Migration signer differs')
        run(android_tool('zipalign'), '-c', '-P', '16', '4', str(apk))
        verify_entry(apk, identity, apk != new_apk)
        verify_assets(apk, embedded=apk == bridge)
        verify_apk_libraries(apk)
        with zipfile.ZipFile(apk) as contents:
            payload = contents.read('lib/arm64-v8a/libbrowser_native.so')
            if native is not None and payload != native:
                raise ValueError('Migration JNI libraries differ from the verified new app')
            native = payload


def build_variant(directory, prop):
    subprocess.run([str(ROOT / ('gradlew.bat' if os.name == 'nt' else 'gradlew')), prop, ':app:lintRelease', ':app:optimizeReleaseApk',
                    '--console=plain'], cwd=ROOT, check=True)
    return ROOT / 'app/build' / directory / 'outputs/apk/optimized/release/app-release.apk'


def _write_atomic(path, text):
    tmp = path.with_name(path.name + '.tmp')
    try:
        # The legacy manifest checksum covers these exact bytes. Path.write_text() uses the
        # host newline convention unless told otherwise, which would make Windows write CRLF
        # after the checksum was calculated from the LF text above.
        tmp.write_bytes(text.encode('utf-8'))
        tmp.replace(path)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise


def _stage_legacy_files(stage_dir, candidate_bridge, final_bridge):
    """Write and validate the four legacy files in stage_dir targeting final_bridge."""
    notes = ('Pure-Browser迎来正式版啦！由于包名发生变化，无法直接覆盖升级，本次安装需要先安装过渡包，再按提示安装内置的 0.99.0 并迁移数据。迁移后请将 0.99.0 更新至 1.0.0 正式版。'
             '如果提示手动还原，请选择备份的保存位置，再到新版中导入。确认数据已恢复后，再卸载旧版。')
    checksum = hashlib.sha256(candidate_bridge.read_bytes()).hexdigest()
    manifest = dict(schemaVersion=1, channel='stable', packageName='com.mybrowser', versionName='0.27.0',
                    versionCode=115, minSdk=29, releaseNotes=notes)
    manifest['artifacts'] = [dict(abi='arm64-v8a', assetName=final_bridge.name, size=candidate_bridge.stat().st_size, sha256=checksum)]
    manifest_text = json.dumps(manifest, ensure_ascii=False, indent=2) + '\n'
    manifest_hash = hashlib.sha256(manifest_text.encode('utf-8')).hexdigest()
    _write_atomic(stage_dir / 'release-notes.md', notes + '\n')
    _write_atomic(stage_dir / 'update.json', manifest_text)
    _write_atomic(stage_dir / 'bridge-info.json', json.dumps(dict(apk=str(final_bridge.resolve()), sha256=checksum), indent=2) + '\n')
    # Keep the normal release checksum contract; migration assets have their own checksum file.
    _write_atomic(stage_dir / 'MIGRATION-SHA256SUMS', f'{checksum}  {final_bridge.name}\n{manifest_hash}  update.json\n')
    verify_frozen(stage_dir, candidate_bridge)


def _commit_staged_files(pairs, backup_dir):
    """Atomically swap (staged_src, final_dst) pairs; roll back every swapped file on any error."""
    backups = []
    swapped = []
    try:
        for index, (_, dst) in enumerate(pairs):
            dst.parent.mkdir(parents=True, exist_ok=True)
            if dst.exists():
                backup = backup_dir / f'bak-{index}-{dst.name}'
                shutil.copyfile(dst, backup)
                backups.append((dst, backup))
            else:
                backups.append((dst, None))
        for src, dst in pairs:
            os.replace(src, dst)
            swapped.append(dst)
    except BaseException:
        backup_map = dict(backups)
        for dst in reversed(swapped):
            backup = backup_map.get(dst)
            try:
                if backup is not None and backup.exists():
                    shutil.copyfile(backup, dst)
                elif dst.exists():
                    dst.unlink()
            except OSError:
                pass
        raise


def prepare_bridge(new_apk, bridge, output):
    require_source(new_apk)
    verify_prepared(new_apk, output)
    verify(new_apk, bridge)
    if bridge.name != 'PureBrowser-v0.27.0-migration.apk':
        raise ValueError("Use the permanent bridge asset name")
    legacy_dir = output / 'legacy'
    legacy_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=legacy_dir, prefix='.legacy-stage-') as stage_raw, \
            tempfile.TemporaryDirectory(dir=legacy_dir, prefix='.legacy-backup-') as backup_raw:
        stage_dir = Path(stage_raw)
        backup_dir = Path(backup_raw)
        _stage_legacy_files(stage_dir, bridge, bridge)
        names = ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS')
        _commit_staged_files([(stage_dir / name, legacy_dir / name) for name in names], backup_dir)


def verify_frozen(directory, bridge=None):
    manifest_path = directory / 'update.json'
    manifest = json.loads(manifest_path.read_bytes())
    if (manifest['schemaVersion'], manifest['channel'], manifest['packageName'], manifest['versionName'],
            manifest['versionCode'], manifest['minSdk']) != (1, 'stable', 'com.mybrowser', '0.27.0', 115, 29):
        raise ValueError('Wrong legacy update manifest')
    artifact, = manifest['artifacts']
    if (artifact['abi'] != 'arm64-v8a' or artifact['assetName'] != 'PureBrowser-v0.27.0-migration.apk'
            or not 0 < artifact['size'] <= 128 * 1024 * 1024 or not re.fullmatch('[a-f0-9]{64}', artifact['sha256'])):
        raise ValueError('Wrong legacy bridge artifact')
    if bridge is not None and (bridge.name != artifact['assetName'] or bridge.stat().st_size != artifact['size']
                               or hashlib.sha256(bridge.read_bytes()).hexdigest() != artifact['sha256']):
        raise ValueError('The bridge APK differs from the published manifest')
    hashes = [artifact['sha256'] + '  ' + artifact['assetName'],
              hashlib.sha256(manifest_path.read_bytes()).hexdigest() + '  update.json']
    if (directory / 'MIGRATION-SHA256SUMS').read_text().splitlines() != hashes:
        raise ValueError('The published bridge checksums disagree with the legacy manifest')


def build_and_stage_bridge(apk, bridge, output):
    """Build receiver + bridge, stage and verify bridge + all 4 legacy files, then swap transactionally."""
    if bridge == apk:
        raise ValueError('New APK filename must end in -release.apk')
    if bridge.name != 'PureBrowser-v0.27.0-migration.apk':
        raise ValueError("Use the permanent bridge asset name")
    receiver = build_variant('migrationReceiver', '-Ppure.migrationReceiver=true')
    with tempfile.TemporaryDirectory() as directory:
        staging = Path(directory) / 'new-browser.apk'
        shutil.copyfile(receiver, staging)
        built = build_variant('migrationBridge', '-Ppure.migrationApk=' + str(staging))
    receiver_bytes = receiver.read_bytes()
    legacy_dir = output / 'legacy'
    legacy_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=bridge.parent, prefix='.bridge-stage-') as bridge_stage_raw, \
            tempfile.TemporaryDirectory(dir=legacy_dir, prefix='.legacy-stage-') as legacy_stage_raw, \
            tempfile.TemporaryDirectory(dir=bridge.parent, prefix='.bridge-backup-') as backup_raw:
        candidate = Path(bridge_stage_raw) / bridge.name
        legacy_stage = Path(legacy_stage_raw)
        backup_dir = Path(backup_raw)
        shutil.copyfile(built, candidate)
        with zipfile.ZipFile(candidate) as archive:
            if 'assets/new-browser.apk' not in archive.namelist() or archive.read('assets/new-browser.apk') != receiver_bytes:
                raise ValueError('Embedded APK differs from the signed migration receiver')
        verify(apk, candidate)
        _stage_legacy_files(legacy_stage, candidate, bridge)
        names = ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS')
        pairs = [(candidate, bridge)] + [(legacy_stage / name, legacy_dir / name) for name in names]
        _commit_staged_files(pairs, backup_dir)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--apk', type=Path)
    action.add_argument('--verify-frozen', type=Path)
    parser.add_argument('--bridge', type=Path, help='Verify/package an already built bridge instead of building')
    parser.add_argument('--output', type=Path, default=ROOT / 'outputs/release')
    args = parser.parse_args()
    if args.verify_frozen:
        verify_frozen(args.verify_frozen, args.bridge)
        return
    apk = args.apk.resolve()
    require_source(apk)
    verify_prepared(apk, args.output)
    if args.bridge:
        bridge = args.bridge.resolve()
        prepare_bridge(apk, bridge, args.output)
    else:
        bridge = apk.with_name('PureBrowser-v0.27.0-migration.apk')
        build_and_stage_bridge(apk, bridge, args.output)
    print('Signed migration bridge:', bridge)


if __name__ == '__main__':
    main()
