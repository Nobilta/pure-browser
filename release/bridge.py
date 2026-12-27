#!/usr/bin/env python3
"""Verify the frozen v0.27.0 legacy bridge manifest attached to ordinary releases."""
import argparse
import hashlib
import json
from pathlib import Path
import re


def verify_frozen(directory, bridge=None):
    directory = Path(directory)
    manifest_path = directory / 'update.json'
    manifest = json.loads(manifest_path.read_bytes())
    if (manifest['schemaVersion'], manifest['channel'], manifest['packageName'], manifest['versionName'],
            manifest['versionCode'], manifest['minSdk']) != (1, 'stable', 'com.mybrowser', '0.27.0', 115, 29):
        raise ValueError('Wrong legacy update manifest')
    artifact, = manifest['artifacts']
    if (artifact['abi'] != 'arm64-v8a' or artifact['assetName'] != 'PureBrowser-v0.27.0-migration.apk'
            or not 0 < artifact['size'] <= 128 * 1024 * 1024 or not re.fullmatch('[a-f0-9]{64}', artifact['sha256'])):
        raise ValueError('Wrong legacy bridge artifact')
    if bridge is not None:
        bridge = Path(bridge)
        if (bridge.name != artifact['assetName'] or bridge.stat().st_size != artifact['size']
                or hashlib.sha256(bridge.read_bytes()).hexdigest() != artifact['sha256']):
            raise ValueError('The bridge APK differs from the published manifest')
    hashes = [artifact['sha256'] + '  ' + artifact['assetName'],
              hashlib.sha256(manifest_path.read_bytes()).hexdigest() + '  update.json']
    if (directory / 'MIGRATION-SHA256SUMS').read_text(encoding='utf-8').splitlines() != hashes:
        raise ValueError('The published bridge checksums disagree with the legacy manifest')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verify-frozen', type=Path, required=True)
    parser.add_argument('--bridge', type=Path)
    args = parser.parse_args()
    verify_frozen(args.verify_frozen, args.bridge)


if __name__ == '__main__':
    main()
