#!/usr/bin/env python3
"""Compact resource names and losslessly recompress an APK, preserving its release signer."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

from prepare import android_tool, verified_signer


def require_same_contents(original, optimized, *, resource_table_changed=False):
    with zipfile.ZipFile(original) as before, zipfile.ZipFile(optimized) as after:
        if len(set(before.namelist())) != len(before.namelist()) or len(set(after.namelist())) != len(after.namelist()):
            raise ValueError('Duplicate APK entries')
        if before.namelist() != after.namelist():
            raise ValueError('APK entries changed during recompression')
        for entry in before.infolist():
            # AAPT2 owns the resource-table transformation; all other payloads stay identical.
            changed_table = resource_table_changed and entry.filename == 'resources.arsc'
            if (entry.compress_type != after.getinfo(entry.filename).compress_type
                    or not changed_table and before.read(entry.filename) != after.read(entry.filename)):
                raise ValueError('APK entry changed during recompression: ' + entry.filename)


def optimize(apk, output):
    signer = verified_signer(apk)
    keystore = os.environ.get('PURE_APK_KEYSTORE')
    alias = os.environ.get('PURE_APK_KEY_ALIAS')
    if not all((keystore, alias, os.environ.get('PURE_APK_STORE_PASSWORD'), os.environ.get('PURE_APK_KEY_PASSWORD'))):
        raise ValueError('Run :app:optimizeReleaseApk with keystore.properties configured')
    original_size = apk.stat().st_size
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        aapt_output = Path(directory) / 'aapt.apk'
        resources = Path(directory) / 'resources.apk'
        compressed = Path(directory) / 'compressed.apk'
        signed = Path(directory) / 'signed.apk'
        # Android persists resource-backed shortcut icons by name and resolves them after an
        # update. WebsiteShortcuts uses the launcher icon when the site has no bitmap.
        resource_config = Path(directory) / 'resources.cfg'
        resource_config.write_text('mipmap/ic_launcher#no_collapse\n', encoding='utf-8')
        # Keep every ID, configuration and value; compact only names with no external owner.
        subprocess.run([android_tool('aapt2'), 'optimize', '--collapse-resource-names',
                        '--resources-config-path', str(resource_config),
                        '--deduplicate-entry-values', '-o', str(aapt_output), str(apk)], check=True)
        # AAPT2 also reorders ZIP entries and changes some storage methods. Take only its
        # resource table; retain the original entries, payloads and compression methods.
        with zipfile.ZipFile(apk) as original, zipfile.ZipFile(aapt_output) as compacted, \
                zipfile.ZipFile(resources, 'w') as archive:
            archive.comment = original.comment
            for entry in original.infolist():
                contents = (compacted if entry.filename == 'resources.arsc' else original).read(entry.filename)
                archive.writestr(entry, contents)
        require_same_contents(apk, resources, resource_table_changed=True)
        subprocess.run([android_tool('zipalign'), '-z', '-P', '16', '4', str(resources), str(compressed)], check=True)
        # Passwords are supplied by Gradle through the environment, never command-line arguments.
        subprocess.run([android_tool('apksigner'), 'sign', '--ks', keystore, '--ks-key-alias', alias,
                        '--ks-pass', 'env:PURE_APK_STORE_PASSWORD', '--key-pass', 'env:PURE_APK_KEY_PASSWORD',
                        '--v1-signing-enabled', 'false', '--v2-signing-enabled', 'true',
                        '--v3-signing-enabled', 'false', '--v4-signing-enabled', 'false',
                        '--out', str(signed), str(compressed)], check=True)
        require_same_contents(resources, signed)
        if verified_signer(signed) != signer:
            raise ValueError('Recompressed APK has a different signing certificate')
        subprocess.run([android_tool('zipalign'), '-c', '-P', '16', '4', str(signed)], check=True)
        signed.replace(output)
    print(f'Optimized APK: {original_size} -> {output.stat().st_size} bytes; resource names compacted, other payloads and signer unchanged')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    optimize(args.apk, args.output)
