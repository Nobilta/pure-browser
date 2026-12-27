"""Verification checks for the frozen v0.27.0 legacy update manifest."""
from pathlib import Path
import hashlib
import json
import tempfile
import unittest

import bridge


class FrozenBridgeVerificationTest(unittest.TestCase):
    def _write_frozen(self, root: Path, payload: bytes = b'bridge'):
        apk = root / 'PureBrowser-v0.27.0-migration.apk'
        apk.write_bytes(payload)
        digest = hashlib.sha256(payload).hexdigest()
        manifest = root / 'update.json'
        manifest.write_text(json.dumps(dict(
            schemaVersion=1,
            channel='stable',
            packageName='com.mybrowser',
            versionName='0.27.0',
            versionCode=115,
            minSdk=29,
            artifacts=[dict(
                abi='arm64-v8a',
                assetName=apk.name,
                size=len(payload),
                sha256=digest,
            )],
        )), encoding='utf-8')
        checksum = hashlib.sha256(manifest.read_bytes()).hexdigest()
        (root / 'MIGRATION-SHA256SUMS').write_text(
            f'{digest}  {apk.name}\n{checksum}  update.json\n',
            encoding='utf-8',
        )
        return apk, manifest

    def test_frozen_bridge_checks_actual_package_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk, _ = self._write_frozen(root)
            bridge.verify_frozen(root)
            bridge.verify_frozen(root, apk)
            for changed in (b'other!', b'short'):
                apk.write_bytes(changed)
                with self.assertRaisesRegex(ValueError, 'APK differs'):
                    bridge.verify_frozen(root, apk)

    def test_tampered_manifest_or_checksum_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            _, manifest = self._write_frozen(root)
            (root / 'MIGRATION-SHA256SUMS').write_text('bad\n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'checksums disagree'):
                bridge.verify_frozen(root)
            data = json.loads(manifest.read_text(encoding='utf-8'))
            data['versionName'] = '0.28.0'
            manifest.write_text(json.dumps(data), encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'Wrong legacy update manifest'):
                bridge.verify_frozen(root)
