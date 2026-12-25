"""The migration bridge must carry the same runnable JNI payload as the new app."""
from pathlib import Path
import hashlib
import struct
import tempfile
import unittest
import zipfile
import json
from unittest.mock import patch

import bridge


def _elf64(segments, marker=b''):
    e_ehsize = 64
    e_phentsize = 56
    header = bytearray(e_ehsize)
    header[0:4] = b'\x7fELF'
    header[4] = 2
    header[5] = 1
    header[6] = 1
    struct.pack_into('<HHIQQQIHHHHHH', header, 16,
                     3, 183, 1, 0, e_ehsize, 0, 0, e_ehsize, e_phentsize, len(segments), 0, 0, 0)
    body = bytearray(header)
    for p_type, p_offset, p_vaddr, p_align in segments:
        body += struct.pack('<IIQQQQQQ', p_type, 5, p_offset, p_vaddr, p_vaddr, 0x100, 0x100, p_align)
    return bytes(body) + marker


ELF_16K = _elf64([(1, 0x0, 0x0, 0x4000), (1, 0x4000, 0x8000, 0x4000)], b'good-16k')
ELF_16K_ALT = _elf64([(1, 0x0, 0x0, 0x4000), (1, 0x4000, 0x8000, 0x4000)], b'old-filter')
ELF_4K = _elf64([(1, 0x0, 0x0, 0x1000), (1, 0x5eec4, 0x5fec4, 0x1000)], b'old-4k')


class BridgeVerificationTest(unittest.TestCase):
    libraries = {
        'lib/arm64-v8a/libbrowser_native.so': ELF_16K,
    }

    def _manifest(self, is_current, is_bridge, *, public_entry=False, bridge_viewer=False,
                  bridge_main_enabled=False, receiver_provider_enabled=False):
        manifest = ''
        if not is_current or public_entry:
            manifest += (
                '\n E: activity'
                '\n A: android:name(0x01010003)="com.purebrowser.migration.PackageMigrationActivity"'
                '\n A: android:permission(0x01010006)="com.purebrowser.permission.MIGRATE"'
            )
            bridge_enabled = is_bridge
            for name in ('migration.BridgeLauncher', 'migration.PackageMigrationProvider'):
                enabled = bridge_enabled or (not is_bridge and receiver_provider_enabled and name == 'migration.PackageMigrationProvider')
                manifest += (f'\n E: component\n A: android:name(0x01010003)="com.purebrowser.{name}"'
                             f'\n A: android:enabled(0x0101000e)={str(enabled).lower()}')
        for name in ('MainActivity', 'text.PageArchiveActivity', 'text.PlainTextActivity',
                     'text.InternalTextViewer', 'filter.FilterUpdateJob'):
            enabled = (not is_bridge) or (bridge_viewer and name == 'text.PlainTextActivity') or (
                bridge_main_enabled and name == 'MainActivity')
            manifest += (f'\n E: activity\n A: android:name(0x01010003)="com.purebrowser.{name}"'
                         f'\n A: android:enabled(0x0101000e)={str(enabled).lower()}')
        return manifest

    def verify(self, libraries, embedded_version='0.99.0', public_entry=False, bridge_viewer=False,
               bridge_main_enabled=False, receiver_provider_enabled=False, receiver_libraries=None):
        with tempfile.TemporaryDirectory() as directory:
            current = Path(directory) / 'new.apk'
            migration = Path(directory) / 'migration.apk'
            receiver = Path(directory) / 'receiver.apk'
            with zipfile.ZipFile(current, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('assets/build-source.json', json.dumps({'schema': 1, 'sourceSha256': 'a' * 64, 'abi': 'arm64-v8a'}))
                for name, data in self.libraries.items():
                    archive.writestr(name, data)
            with zipfile.ZipFile(receiver, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('assets/build-source.json', json.dumps({'schema': 1, 'sourceSha256': 'a' * 64, 'abi': 'arm64-v8a'}))
                for name, data in (receiver_libraries if receiver_libraries is not None else self.libraries).items():
                    archive.writestr(name, data)
            with zipfile.ZipFile(migration, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('assets/build-source.json', json.dumps({'schema': 1, 'sourceSha256': 'a' * 64, 'abi': 'arm64-v8a'}))
                for name, data in libraries.items():
                    archive.writestr(name, data)
                archive.writestr('assets/new-browser.apk', receiver.read_bytes())

            def run(*command):
                if command[0] != 'aapt2':
                    return ''
                if command[2] == 'xmltree':
                    return self._manifest(
                        command[3] == str(current),
                        command[3] == str(migration),
                        public_entry=public_entry,
                        bridge_viewer=bridge_viewer,
                        bridge_main_enabled=bridge_main_enabled,
                        receiver_provider_enabled=receiver_provider_enabled,
                    )
                identity = {str(current): ('com.purebrowser', 116, '1.0.0'),
                            str(migration): ('com.mybrowser', 115, '0.27.0')}.get(
                                command[-1], ('com.purebrowser', 115, embedded_version))
                return "package: name='%s' versionCode='%s' versionName='%s'" % identity

            with patch.object(bridge, 'verified_signer', return_value='same signer'), \
                    patch.object(bridge, 'android_tool', side_effect=lambda name: name), \
                    patch.object(bridge, 'run', side_effect=run), \
                    patch.object(bridge, 'verify_assets') as asset_checks:
                bridge.verify(current, migration)
                return asset_checks

    def test_bridge_cannot_handle_plain_text(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected text.PlainTextActivity'):
            self.verify(self.libraries, bridge_viewer=True)

    def test_frozen_bridge_checks_actual_package_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'PureBrowser-v0.27.0-migration.apk'
            apk.write_bytes(b'bridge')
            digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            manifest = root / 'update.json'
            manifest.write_text(json.dumps(dict(schemaVersion=1, channel='stable', packageName='com.mybrowser',
                versionName='0.27.0', versionCode=115, minSdk=29, artifacts=[dict(abi='arm64-v8a',
                    assetName=apk.name, size=6, sha256=digest)])))
            checksum = hashlib.sha256(manifest.read_bytes()).hexdigest()
            (root / 'MIGRATION-SHA256SUMS').write_text(f'{digest}  {apk.name}\n{checksum}  update.json\n')
            bridge.verify_frozen(root)
            bridge.verify_frozen(root, apk)
            for changed in (b'other!', b'short'):
                apk.write_bytes(changed)
                with self.assertRaisesRegex(ValueError, 'APK differs'):
                    bridge.verify_frozen(root, apk)

    def test_matching_native_payload_is_accepted(self):
        asset_checks = self.verify(self.libraries)
        self.assertEqual([call.kwargs['embedded'] for call in asset_checks.call_args_list],
                         [False, False, True])

    def test_public_release_cannot_replace_receiver(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected APK identity'):
            self.verify(self.libraries, embedded_version='1.0.0')

    def test_public_release_cannot_expose_migration(self):
        with self.assertRaisesRegex(ValueError, 'Wrong migration entry'):
            self.verify(self.libraries, public_entry=True)

    def test_missing_libraries_are_rejected_even_with_exact_embedded_apk(self):
        for libraries, pattern in (
            ({}, 'missing native libraries'),
            ({'lib/arm64-v8a/libmybrowser_adblock.so': ELF_16K}, 'missing required native libraries'),
        ):
            with self.subTest(libraries=list(libraries)), self.assertRaisesRegex(ValueError, pattern):
                self.verify(libraries)

    def test_wrong_abi_or_stale_native_payload_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'expected ABIs'):
            self.verify(self.libraries | {'lib/x86_64/libbrowser_native.so': ELF_16K})
        with self.assertRaisesRegex(ValueError, 'JNI libraries differ'):
            self.verify(self.libraries | {'lib/arm64-v8a/libbrowser_native.so': ELF_16K_ALT})

    def test_4k_aligned_bridge_or_embedded_receiver_is_rejected(self):
        with self.assertRaisesRegex(ValueError, r'PT_LOAD\[0\]: p_align=0x1000'):
            self.verify({'lib/arm64-v8a/libbrowser_native.so': ELF_4K})
        with self.assertRaisesRegex(ValueError, r'new-browser\.apk \(arm64-v8a\).*PT_LOAD\[0\]: p_align=0x1000'):
            self.verify(self.libraries, receiver_libraries={'lib/arm64-v8a/libbrowser_native.so': ELF_4K})

    def test_component_enabled_states_are_checked(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected MainActivity'):
            self.verify(self.libraries, bridge_main_enabled=True)
        with self.assertRaisesRegex(ValueError, 'Unexpected migration.PackageMigrationProvider'):
            self.verify(self.libraries, receiver_provider_enabled=True)

    def test_failed_candidate_preserves_existing_bridge_and_legacy_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            new_apk = root / 'PureBrowser-v1.0.0-release.apk'
            existing_bridge = root / 'PureBrowser-v0.27.0-migration.apk'
            output = root / 'outputs'
            legacy = output / 'legacy'
            legacy.mkdir(parents=True)
            new_apk.write_bytes(b'new-release')
            original_bridge_bytes = b'verified-previous-bridge'
            existing_bridge.write_bytes(original_bridge_bytes)
            original_manifest = '{"preserved": true}\n'
            (legacy / 'update.json').write_text(original_manifest, encoding='utf-8')

            built_receiver = root / 'built-receiver.apk'
            built_receiver.write_bytes(b'receiver-bytes')
            bad_candidate = root / 'built-bridge.apk'
            with zipfile.ZipFile(bad_candidate, 'w') as archive:
                archive.writestr('assets/new-browser.apk', b'receiver-bytes')

            with patch.object(bridge, 'build_variant', side_effect=[built_receiver, bad_candidate]), \
                    patch.object(bridge, 'verify', side_effect=ValueError('candidate failed 16 KiB ELF check')):
                with self.assertRaisesRegex(ValueError, '16 KiB ELF'):
                    bridge.build_and_stage_bridge(new_apk, existing_bridge, output)

            # Previous verified bridge and legacy manifest must remain untouched, and no temp dir left behind.
            self.assertEqual(existing_bridge.read_bytes(), original_bridge_bytes)
            self.assertEqual((legacy / 'update.json').read_text(encoding='utf-8'), original_manifest)
            leftovers = [p.name for p in root.iterdir() if p.name.startswith('.bridge-stage-')]
            self.assertEqual(leftovers, [])

            # Corrupt embedded APK is also rejected before replacing existing bridge.
            bad_embedded = root / 'bad-embedded.apk'
            with zipfile.ZipFile(bad_embedded, 'w') as archive:
                archive.writestr('assets/new-browser.apk', b'corrupted-receiver')
            with patch.object(bridge, 'build_variant', side_effect=[built_receiver, bad_embedded]):
                with self.assertRaisesRegex(ValueError, 'Embedded APK differs'):
                    bridge.build_and_stage_bridge(new_apk, existing_bridge, output)
            self.assertEqual(existing_bridge.read_bytes(), original_bridge_bytes)
            self.assertEqual([p.name for p in root.iterdir() if p.name.startswith('.bridge-stage-')], [])

    def test_legacy_write_or_swap_failure_rolls_back_bridge_and_all_legacy_files(self):
        real_replace = bridge.os.replace
        for fail_target in ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS'):
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                new_apk = root / 'PureBrowser-v1.0.0-release.apk'
                existing_bridge = root / 'PureBrowser-v0.27.0-migration.apk'
                output = root / 'outputs'
                legacy = output / 'legacy'
                legacy.mkdir(parents=True)
                new_apk.write_bytes(b'new-release')

                # Seed a valid prior bridge + 4 legacy files that pass verify_frozen.
                old_receiver = root / 'old-receiver.apk'
                old_receiver.write_bytes(b'old-receiver-bytes')
                with zipfile.ZipFile(existing_bridge, 'w') as archive:
                    archive.writestr('assets/new-browser.apk', b'old-receiver-bytes')
                with patch.object(bridge, 'require_source'), patch.object(bridge, 'verify_prepared'), \
                        patch.object(bridge, 'verify'):
                    bridge.prepare_bridge(new_apk, existing_bridge, output)
                manifest_bytes = (legacy / 'update.json').read_bytes()
                self.assertNotIn(b'\r\n', manifest_bytes)
                self.assertIn(b'\n', manifest_bytes)
                manifest_hash = hashlib.sha256(manifest_bytes).hexdigest()
                self.assertIn(f'{manifest_hash}  update.json\n',
                              (legacy / 'MIGRATION-SHA256SUMS').read_text(encoding='utf-8'))
                bridge.verify_frozen(legacy, existing_bridge)
                before_bridge = existing_bridge.read_bytes()
                before_legacy = {name: (legacy / name).read_bytes()
                                 for name in ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS')}

                # Build a distinct new candidate.
                new_receiver = root / 'new-receiver.apk'
                new_receiver.write_bytes(b'new-receiver-bytes-v2')
                new_candidate = root / 'new-candidate.apk'
                with zipfile.ZipFile(new_candidate, 'w') as archive:
                    archive.writestr('assets/new-browser.apk', b'new-receiver-bytes-v2')

                # Staging-phase failure: matches stage_dir/<name> written via tmp.replace(path).
                def flaky_replace(src, dst):
                    if Path(dst).parent != legacy and Path(dst).name == fail_target:
                        raise OSError(f'injected staging failure for {fail_target}')
                    return real_replace(src, dst)

                with patch.object(bridge, 'build_variant', side_effect=[new_receiver, new_candidate]), \
                        patch.object(bridge, 'verify'), \
                        patch.object(bridge.os, 'replace', side_effect=flaky_replace):
                    with self.assertRaisesRegex(OSError, 'injected staging failure'):
                        bridge.build_and_stage_bridge(new_apk, existing_bridge, output)

                # Prior bridge + all 4 legacy files must be completely restored and pass verify_frozen.
                self.assertEqual(existing_bridge.read_bytes(), before_bridge, fail_target)
                for name, expected in before_legacy.items():
                    self.assertEqual((legacy / name).read_bytes(), expected, (fail_target, name))
                bridge.verify_frozen(legacy, existing_bridge)
                self.assertEqual([p.name for p in root.iterdir() if p.name.startswith('.bridge-')], [])
                self.assertEqual([p.name for p in legacy.iterdir() if p.name.startswith('.legacy-')], [])

        # Stage-time verify_frozen failure also leaves prior bridge + legacy intact.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            new_apk = root / 'PureBrowser-v1.0.0-release.apk'
            existing_bridge = root / 'PureBrowser-v0.27.0-migration.apk'
            output = root / 'outputs'
            legacy = output / 'legacy'
            legacy.mkdir(parents=True)
            new_apk.write_bytes(b'new-release')
            with zipfile.ZipFile(existing_bridge, 'w') as archive:
                archive.writestr('assets/new-browser.apk', b'old-receiver-bytes')
            with patch.object(bridge, 'require_source'), patch.object(bridge, 'verify_prepared'), \
                    patch.object(bridge, 'verify'):
                bridge.prepare_bridge(new_apk, existing_bridge, output)
            before_bridge = existing_bridge.read_bytes()
            new_receiver = root / 'new-receiver.apk'
            new_receiver.write_bytes(b'new-receiver-bytes-v3')
            new_candidate = root / 'new-candidate.apk'
            with zipfile.ZipFile(new_candidate, 'w') as archive:
                archive.writestr('assets/new-browser.apk', b'new-receiver-bytes-v3')
            with patch.object(bridge, 'build_variant', side_effect=[new_receiver, new_candidate]), \
                    patch.object(bridge, 'verify'), \
                    patch.object(bridge, 'verify_frozen', side_effect=ValueError('staged manifest mismatch')):
                with self.assertRaisesRegex(ValueError, 'staged manifest mismatch'):
                    bridge.build_and_stage_bridge(new_apk, existing_bridge, output)
            self.assertEqual(existing_bridge.read_bytes(), before_bridge)
            bridge.verify_frozen(legacy, existing_bridge)

    def _seed_prior_bridge(self, root):
        new_apk = root / 'PureBrowser-v1.0.0-release.apk'
        existing_bridge = root / 'PureBrowser-v0.27.0-migration.apk'
        output = root / 'outputs'
        legacy = output / 'legacy'
        legacy.mkdir(parents=True)
        new_apk.write_bytes(b'new-release')
        with zipfile.ZipFile(existing_bridge, 'w') as archive:
            archive.writestr('assets/new-browser.apk', b'old-receiver-bytes')
        with patch.object(bridge, 'require_source'), patch.object(bridge, 'verify_prepared'), \
                patch.object(bridge, 'verify'):
            bridge.prepare_bridge(new_apk, existing_bridge, output)
        return new_apk, existing_bridge, output, legacy

    @staticmethod
    def _new_candidate(root):
        new_receiver = root / 'new-receiver.apk'
        new_receiver.write_bytes(b'new-receiver-bytes-v2')
        new_candidate = root / 'new-candidate.apk'
        with zipfile.ZipFile(new_candidate, 'w') as archive:
            archive.writestr('assets/new-browser.apk', b'new-receiver-bytes-v2')
        return new_receiver, new_candidate

    def test_final_path_swap_failure_rolls_back_swapped_new_bridge_and_legacy_files(self):
        real_replace = bridge.os.replace
        for fail_target in ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS'):
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                new_apk, existing_bridge, output, legacy = self._seed_prior_bridge(root)
                before_bridge = existing_bridge.read_bytes()
                before_legacy = {name: (legacy / name).read_bytes()
                                 for name in ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS')}
                new_receiver, new_candidate = self._new_candidate(root)
                target_dst = legacy / fail_target
                saw_new_bridge = []

                def flaky_replace(src, dst):
                    # Match only the final commit destination, never staging or backup paths.
                    if Path(dst) == target_dst:
                        # Bridge is the first pair; by the time a legacy target swaps, it is already new.
                        if existing_bridge.read_bytes() == before_bridge:
                            raise AssertionError('rollback test did not observe the new bridge swapped in')
                        saw_new_bridge.append(True)
                        raise OSError(f'injected final swap failure for {target_dst}')
                    return real_replace(src, dst)

                with patch.object(bridge, 'build_variant', side_effect=[new_receiver, new_candidate]), \
                        patch.object(bridge, 'verify'), \
                        patch.object(bridge.os, 'replace', side_effect=flaky_replace):
                    with self.assertRaisesRegex(OSError, 'injected final swap failure'):
                        bridge.build_and_stage_bridge(new_apk, existing_bridge, output)

                self.assertTrue(saw_new_bridge, fail_target)
                self.assertEqual(existing_bridge.read_bytes(), before_bridge, fail_target)
                for name, expected in before_legacy.items():
                    self.assertEqual((legacy / name).read_bytes(), expected, (fail_target, name))
                bridge.verify_frozen(legacy, existing_bridge)
                self.assertEqual([p.name for p in root.iterdir() if p.name.startswith('.bridge-')], [])
                self.assertEqual([p.name for p in legacy.iterdir() if p.name.startswith('.legacy-')], [])

    def test_final_path_swap_failure_withdraws_new_files_when_originals_absent(self):
        real_replace = bridge.os.replace
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            new_apk, existing_bridge, output, legacy = self._seed_prior_bridge(root)
            # Remove all original deliverables; commit must withdraw every newly added file.
            existing_bridge.unlink()
            for name in ('release-notes.md', 'update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS'):
                (legacy / name).unlink()
            new_receiver, new_candidate = self._new_candidate(root)
            target_dst = legacy / 'bridge-info.json'

            def flaky_replace(src, dst):
                if Path(dst) == target_dst:
                    raise OSError('injected final swap failure')
                return real_replace(src, dst)

            with patch.object(bridge, 'build_variant', side_effect=[new_receiver, new_candidate]), \
                    patch.object(bridge, 'verify'), \
                    patch.object(bridge.os, 'replace', side_effect=flaky_replace):
                with self.assertRaisesRegex(OSError, 'injected final swap failure'):
                    bridge.build_and_stage_bridge(new_apk, existing_bridge, output)

            self.assertFalse(existing_bridge.exists())
            self.assertEqual(list(legacy.iterdir()), [])
            self.assertEqual([p.name for p in root.iterdir() if p.name.startswith('.bridge-')], [])
            self.assertEqual([p.name for p in legacy.iterdir() if p.name.startswith('.legacy-')], [])

        # Partial originals: only pre-existing files survive, with their original bytes.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            new_apk, existing_bridge, output, legacy = self._seed_prior_bridge(root)
            existing_bridge.unlink()
            (legacy / 'release-notes.md').unlink()
            before_legacy = {name: (legacy / name).read_bytes()
                             for name in ('update.json', 'bridge-info.json', 'MIGRATION-SHA256SUMS')}
            new_receiver, new_candidate = self._new_candidate(root)
            target_dst = legacy / 'MIGRATION-SHA256SUMS'

            def flaky_replace_partial(src, dst):
                if Path(dst) == target_dst:
                    raise OSError('injected final swap failure')
                return real_replace(src, dst)

            with patch.object(bridge, 'build_variant', side_effect=[new_receiver, new_candidate]), \
                    patch.object(bridge, 'verify'), \
                    patch.object(bridge.os, 'replace', side_effect=flaky_replace_partial):
                with self.assertRaisesRegex(OSError, 'injected final swap failure'):
                    bridge.build_and_stage_bridge(new_apk, existing_bridge, output)

            self.assertFalse(existing_bridge.exists())
            self.assertFalse((legacy / 'release-notes.md').exists())
            for name, expected in before_legacy.items():
                self.assertEqual((legacy / name).read_bytes(), expected, name)
            bridge.verify_frozen(legacy)


if __name__ == '__main__':
    unittest.main()
