#!/usr/bin/env python3
"""Generate GitHub Release attachments from the verified, signed delivery APK."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from source import require_source

ROOT = Path(__file__).resolve().parents[1]
ELF_PAGE_SIZE = 16384
REQUIRED_NATIVE_LIBS = ('libbrowser_native.so',)
_PT_LOAD = 1


sys.path.insert(0, str(ROOT / 'scripts'))
from androidhost import find_tool


def android_tool(name):
    tool = find_tool(name, patterns=('build-tools/*',))
    if tool is None:
        raise ValueError('Android build tool not found: ' + name)
    return str(tool)


def run(*command):
    return subprocess.check_output(command, text=True, encoding='utf-8', stderr=subprocess.STDOUT)


def verify_elf_alignment(data, apk_name, abi, lib_name, page_size=ELF_PAGE_SIZE):
    """Verify every PT_LOAD segment in an ELF shared library meets the required page alignment."""
    if len(data) < 52 or data[:4] != b'\x7fELF':
        raise ValueError(f'{apk_name} ({abi}) {lib_name}: invalid ELF header (size={len(data)})')
    ei_class, ei_data = data[4], data[5]
    if ei_data == 1:
        endian = '<'
    elif ei_data == 2:
        endian = '>'
    else:
        raise ValueError(f'{apk_name} ({abi}) {lib_name}: unknown ELF endianness {ei_data}')
    if ei_class == 2:
        if len(data) < 64:
            raise ValueError(f'{apk_name} ({abi}) {lib_name}: truncated ELF64 header (size={len(data)})')
        e_phoff, = struct.unpack_from(endian + 'Q', data, 32)
        e_phentsize, e_phnum = struct.unpack_from(endian + 'HH', data, 54)
        min_phentsize = 56
    elif ei_class == 1:
        e_phoff, = struct.unpack_from(endian + 'I', data, 28)
        e_phentsize, e_phnum = struct.unpack_from(endian + 'HH', data, 42)
        min_phentsize = 32
    else:
        raise ValueError(f'{apk_name} ({abi}) {lib_name}: unknown ELF class {ei_class}')
    if e_phnum == 0 or e_phnum == 0xFFFF or e_phentsize < min_phentsize or e_phoff == 0:
        raise ValueError(
            f'{apk_name} ({abi}) {lib_name}: invalid program header table '
            f'(e_phoff={e_phoff}, e_phentsize={e_phentsize}, e_phnum={e_phnum})'
        )
    if e_phoff + e_phnum * e_phentsize > len(data):
        raise ValueError(
            f'{apk_name} ({abi}) {lib_name}: truncated program header table '
            f'(end={e_phoff + e_phnum * e_phentsize}, size={len(data)})'
        )
    load_segments = 0
    for index in range(e_phnum):
        offset = e_phoff + index * e_phentsize
        if ei_class == 2:
            p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = struct.unpack_from(
                endian + 'IIQQQQQQ', data, offset
            )
        else:
            p_type, p_offset, p_vaddr, _paddr, _filesz, _memsz, _flags, p_align = struct.unpack_from(
                endian + 'IIIIIIII', data, offset
            )
        if p_type != _PT_LOAD:
            continue
        load_segments += 1
        remainder = (p_vaddr - p_offset) % page_size
        if p_align < page_size or remainder != 0:
            raise ValueError(
                f'{apk_name} ({abi}) {lib_name} PT_LOAD[{index}]: '
                f'p_align=0x{p_align:x} (need >= 0x{page_size:x}), '
                f'(p_vaddr - p_offset) % {page_size} = {remainder} '
                f'(p_vaddr=0x{p_vaddr:x}, p_offset=0x{p_offset:x})'
            )
    if load_segments == 0:
        raise ValueError(f'{apk_name} ({abi}) {lib_name}: no PT_LOAD segments found')


def verify_apk_libraries(apk, *, expected_abis=('arm64-v8a',), required_libs=REQUIRED_NATIVE_LIBS,
                         require_dex=True, page_size=ELF_PAGE_SIZE):
    """Verify DEX presence, ABI set, required native libraries, and 16 KiB ELF alignment."""
    apk = Path(apk)
    expected = set(expected_abis)
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
        if require_dex and 'classes.dex' not in names:
            raise ValueError(f'{apk.name}: missing classes.dex')
        libraries = sorted(name for name in names if name.startswith('lib/') and name.endswith('.so'))
        if not libraries:
            raise ValueError(f'{apk.name}: missing native libraries for {sorted(expected)}')
        abis = set()
        by_abi = {}
        for lib in libraries:
            parts = lib.split('/')
            if len(parts) != 3:
                raise ValueError(f'{apk.name}: unexpected native library path {lib}')
            abi = parts[1]
            abis.add(abi)
            by_abi.setdefault(abi, set()).add(parts[2])
        if abis != expected:
            raise ValueError(f'{apk.name}: expected ABIs {sorted(expected)}, found {sorted(abis)}')
        for abi in sorted(expected):
            missing = [req for req in required_libs if req not in by_abi.get(abi, set())]
            if missing:
                raise ValueError(f'{apk.name} ({abi}): missing required native libraries {missing}')
        for lib in libraries:
            abi = lib.split('/')[1]
            verify_elf_alignment(archive.read(lib), apk.name, abi, lib, page_size=page_size)
    return libraries


def verify_apk(apk, *, signed=True, expected_abis=('arm64-v8a',), require_dex=True, check_source=True):
    """Run shared final APK packaging verification: ZIP alignment, signature, source, DEX, ELF."""
    apk = Path(apk)
    if not apk.is_file():
        raise ValueError(f'APK not found: {apk}')
    if signed:
        verified_signer(apk)
    run(android_tool('zipalign'), '-c', '-P', '16', '4', str(apk))
    if check_source:
        require_source(apk)
    return verify_apk_libraries(apk, expected_abis=expected_abis, require_dex=require_dex)


def verified_signer(apk):
    """Verify the whole APK before trusting the certificate printed by apksigner."""
    certificate = run(android_tool('apksigner'), 'verify', '--verbose', '--print-certs', str(apk))
    if 'Verified using v2 scheme (APK Signature Scheme v2): true' not in certificate:
        raise ValueError('The delivery APK must have a valid v2 signature')
    signers = {value.lower() for value in re.findall(r'certificate SHA-256 digest: ([0-9a-fA-F]{64})', certificate)}
    if len(signers) != 1 or not re.search(r'^Number of signers: 1$', certificate, re.M):
        raise ValueError('Expected one release signing certificate')
    return next(iter(signers))


def compose_notes(version, notes_file=None):
    """Local builds need no release prose; public releases supply their reviewed change list."""
    heading = 'Pure Browser ' + version + '\n'
    if notes_file is None:
        return heading
    body = notes_file.read_text(encoding='utf-8').strip()
    if not body:
        raise ValueError('The public release notes file is empty')
    return heading + '\n' + body + '\n'


def _find_component(components, full_name):
    return next((part for part in components if f'android:name(0x01010003)="{full_name}"' in part), '')


def verify_manifest(apk, package, migration, manifest):
    if any((marker in manifest) != migration for marker in
           ('migration.PackageMigrationActivity', 'com.purebrowser.permission.MIGRATE')):
        raise ValueError(f'Wrong migration entry for {apk.name}')
    components = re.split(r'\n\s*E: ', manifest)
    is_bridge = package == 'com.mybrowser'
    browser_enabled = 'false' if is_bridge else 'true'
    for name in ('MainActivity', 'text.PageArchiveActivity', 'text.PlainTextActivity',
                 'text.InternalTextViewer', 'filter.FilterUpdateJob'):
        item = _find_component(components, f'com.purebrowser.{name}')
        if f'android:enabled(0x0101000e)={browser_enabled}' not in item:
            raise ValueError(f'Unexpected {name} state in {apk.name}')
    bridge_enabled = 'true' if is_bridge else 'false'
    for name in ('migration.BridgeLauncher', 'migration.PackageMigrationProvider'):
        item = _find_component(components, f'com.purebrowser.{name}')
        if migration:
            if f'android:enabled(0x0101000e)={bridge_enabled}' not in item:
                raise ValueError(f'Unexpected {name} state in {apk.name}')
        elif item:
            raise ValueError(f'Unexpected {name} entry in {apk.name}')
    if migration:
        activity = _find_component(components, 'com.purebrowser.migration.PackageMigrationActivity')
        if not activity or 'android:enabled(0x0101000e)=false' in activity:
            raise ValueError(f'Unexpected migration.PackageMigrationActivity state in {apk.name}')


def verify_public_entry(apk):
    manifest = run(android_tool('aapt2'), 'dump', 'xmltree', str(apk), '--file', 'AndroidManifest.xml')
    verify_manifest(apk, 'com.purebrowser', False, manifest)


def write_attachment(path, text):
    temporary = path.with_name(path.name + '.tmp')
    try:
        temporary.write_bytes(text.encode('utf-8'))
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def prepare(apk, output, notes_file=None, *, deliver_to=None):
    if deliver_to is not None:
        # Check the copy on the destination filesystem before atomically publishing it.
        with tempfile.TemporaryDirectory(dir=deliver_to.parent) as staging:
            candidate = Path(staging) / deliver_to.name
            shutil.copyfile(apk, candidate)
            details = inspect_delivery(candidate, notes_file)
            candidate.replace(deliver_to)
        apk = deliver_to
    else:
        details = inspect_delivery(apk, notes_file)
    output.mkdir(parents=True, exist_ok=True)
    notes_path = output / 'release-notes.md'
    write_attachment(notes_path, details.pop('notes'))
    write_attachment(output / 'SHA256SUMS', f"{details['sha256']}  {apk.name}\n")
    details.update(apk=str(apk), releaseNotes=str(notes_path))
    write_attachment(output / 'package-info.json', json.dumps(details, indent=2) + '\n')
    return details


def inspect_delivery(apk, notes_file):
    if not apk.is_file() or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,150}\.apk', apk.name):
        raise ValueError('Choose the signed delivery APK with a filename safe for release assets')
    size = apk.stat().st_size
    if not 0 < size <= 128 * 1024 * 1024:
        raise ValueError('APK exceeds the updater size limit')
    identity = require_source(apk)
    signer = verified_signer(apk)
    run(android_tool('zipalign'), '-c', '-P', '16', '4', str(apk))
    verify_apk_libraries(apk)
    verify_public_entry(apk)
    badging = run(android_tool('aapt2'), 'dump', 'badging', str(apk))
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    sdk = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", badging, re.M)
    if not package or package[1] != 'com.purebrowser' or not sdk:
        raise ValueError('Only the com.purebrowser release package can be published')
    code, version, min_sdk = int(package[2]), package[3], int(sdk[1])
    if not 0 < code <= 2_100_000_000 or not re.fullmatch(r'[0-9A-Za-z][0-9A-Za-z.+_-]{0,99}', version):
        raise ValueError('Invalid release version')
    checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
    release_notes = compose_notes(version, notes_file)
    if len(release_notes) > 12_000:
        raise ValueError('Release notes exceed 12,000 characters')
    if apk.name != f'PureBrowser-v{version}-release.apk' or not re.fullmatch(r'(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){1,2}', version):
        raise ValueError('Expected a numeric release tag and its matching APK filename')
    return {'buildIdentity': identity, 'sha256': checksum, 'signerSha256': signer, 'tag': 'v' + version,
            'size': size, 'versionCode': code, 'versionName': version, 'minSdk': min_sdk, 'abi': 'arm64-v8a',
            'notes': release_notes}


def verify_prepared(apk, output, *, require_notes_body=False):
    """Ensure the mirror metadata still describes the exact APK being uploaded."""
    apk = apk.resolve()
    output = output.resolve()
    info = json.loads((output / 'package-info.json').read_text(encoding='utf-8'))
    if Path(info['apk']).resolve() != apk:
        raise ValueError('package-info.json points to a different APK')
    identity = require_source(apk)
    if info.get('buildIdentity') != identity:
        raise ValueError('APK build identity differs from package-info.json')
    if info['abi'] != 'arm64-v8a' or info['tag'] != 'v' + info['versionName']:
        raise ValueError('package-info.json has inconsistent release metadata')
    notes_value = info.get('releaseNotes')
    expected_notes = (output / 'release-notes.md').resolve()
    if not isinstance(notes_value, str) or not notes_value or Path(notes_value).resolve() != expected_notes:
        raise ValueError('package-info.json points to unexpected releaseNotes')
    if not expected_notes.is_file():
        raise ValueError('Prepared release-notes.md is missing')
    notes_text = expected_notes.read_text(encoding='utf-8')
    if len(notes_text) > 12_000:
        raise ValueError('Release notes exceed 12,000 characters')
    heading = 'Pure Browser ' + info['versionName'] + '\n'
    if not notes_text.startswith(heading):
        raise ValueError('Prepared release-notes.md heading does not match package version')
    if require_notes_body and not notes_text[len(heading):].strip():
        raise ValueError('Prepared release notes contain only the version heading')

    signer = verified_signer(apk)
    run(android_tool('zipalign'), '-c', '-P', '16', '4', str(apk))
    verify_apk_libraries(apk, expected_abis=(info['abi'],))
    verify_public_entry(apk)
    badging = run(android_tool('aapt2'), 'dump', 'badging', str(apk))
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    sdk = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", badging, re.M)
    if not package or package.groups() != ('com.purebrowser', str(info['versionCode']), info['versionName']):
        raise ValueError('APK package version differs from package-info.json')
    if not sdk or int(sdk[1]) != info['minSdk']:
        raise ValueError('APK minimum SDK differs from package-info.json')
    apk_bytes = apk.read_bytes()
    apk_hash = hashlib.sha256(apk_bytes).hexdigest()
    if signer != info['signerSha256']:
        raise ValueError('APK signing certificate differs from package-info.json')

    if info.get('sha256') != apk_hash or info.get('size') != len(apk_bytes) or apk.name != f"PureBrowser-{info['tag']}-release.apk":
        raise ValueError('package-info.json differs from the APK')
    expected = {apk.name: apk_hash}
    checksums = {}
    for line in (output / 'SHA256SUMS').read_text(encoding='utf-8').splitlines():
        checksum, separator, name = line.partition('  ')
        if not separator or name in checksums:
            raise ValueError('SHA256SUMS is malformed')
        checksums[name] = checksum
    if checksums != expected:
        raise ValueError('SHA256SUMS does not match the APK')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--output', type=Path, default=ROOT / 'outputs/release')
    parser.add_argument('--release-notes', type=Path,
                        help='public change list without a version heading; omit for a local test build')
    parser.add_argument('--deliver-to', type=Path,
                        help='verify a staged copy and replace the delivery APK on success')
    parser.add_argument('--verify-prepared', action='store_true',
                        help='verify existing mirror attachments against the signed APK')
    parser.add_argument('--require-notes-body', action='store_true',
                        help='require prepared release-notes.md to contain more than the version heading')
    parser.add_argument('--verify-apk', action='store_true',
                        help='verify a signed candidate APK before publishing it to the workspace root')
    args = parser.parse_args()
    try:
        if args.verify_apk:
            libs = verify_apk(args.apk.resolve())
            print('Verified delivery APK:', args.apk.resolve(), 'libraries:', libs)
            return
        if args.verify_prepared:
            verify_prepared(args.apk, args.output, require_notes_body=args.require_notes_body)
            print('Prepared release attachments match the signed APK')
            return
        details = prepare(args.apk.resolve(), args.output.resolve(), args.release_notes,
                          deliver_to=args.deliver_to.absolute() if args.deliver_to else None)
    except (ValueError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        parser.exit(1, 'Release preparation failed: ' + str(error) + '\n')
    print(json.dumps(details, ensure_ascii=False, indent=2))
    print('Release attachments:', args.output / 'SHA256SUMS')


if __name__ == '__main__':
    main()
