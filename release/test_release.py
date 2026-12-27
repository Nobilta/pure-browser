"""Release failures must be caught before a draft or its attachments are uploaded."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
import urllib.error
from unittest.mock import patch

import gate
import prepare
import source
import cnb

def browser_manifest():
    return '\n'.join(f'E: activity\n A: android:name(0x01010003)="com.purebrowser.{name}"\n'
                     ' A: android:enabled(0x0101000e)=true'
                     for name in ('MainActivity', 'text.PageArchiveActivity', 'text.PlainTextActivity',
                                  'text.InternalTextViewer', 'filter.FilterUpdateJob'))



def build_elf64(segments):
    """Build a minimal 64-bit little-endian ELF with given (p_type, p_offset, p_vaddr, p_align) tuples."""
    e_ehsize = 64
    e_phentsize = 56
    e_phoff = e_ehsize
    e_phnum = len(segments)
    header = bytearray(e_ehsize)
    header[0:4] = b'\x7fELF'
    header[4] = 2  # ELFCLASS64
    header[5] = 1  # ELFDATA2LSB
    header[6] = 1  # EV_CURRENT
    struct.pack_into('<HHIQQQIHHHHHH', header, 16,
                     3, 183, 1, 0, e_phoff, 0, 0, e_ehsize, e_phentsize, e_phnum, 0, 0, 0)
    body = bytearray(header)
    for p_type, p_offset, p_vaddr, p_align in segments:
        body += struct.pack('<IIQQQQQQ', p_type, 5, p_offset, p_vaddr, p_vaddr, 0x100, 0x100, p_align)
    return bytes(body)


VALID_ELF_16K = build_elf64([
    (1, 0x0, 0x0, 0x4000),
    (1, 0x4000, 0x8000, 0x4000),
])
INVALID_ELF_4K = build_elf64([
    (1, 0x0, 0x0, 0x1000),
    (1, 0x5eec4, 0x5fec4, 0x1000),
])


class ReleaseGateTest(unittest.TestCase):
    def test_draft_rechecks_remote_main_after_gate(self):
        # Simulate a push during the gate without contacting GitHub.
        script = """
git() { if [[ $1 == rev-parse ]]; then echo candidate; fi; }
fake_python() {
    case "$1" in
        -c) echo v1.1.0 ;;
        release/gate.py) touch gated ;;
    esac
}
fake_gh() {
    case "$1 $2" in
        "api repos/Nobilta/pure-browser/commits/main")
            if [[ -f gated ]]; then echo "$AFTER_GATE"; else echo candidate; fi ;;
        "release view") echo false ;;
        "release download") ;;
        "release create") touch drafted ;;
        *) return 1 ;;
    esac
}
GH=fake_gh PYTHON=fake_python
source release/publish.sh candidate.apk notes.txt
"""
        for remote in ('candidate', 'newer'):
            with self.subTest(remote=remote), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                (root / 'release').mkdir()
                shutil.copy(Path(__file__).with_name('publish.sh'), root / 'release')
                result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), '-c', script],
                                        cwd=root, env=dict(os.environ, AFTER_GATE=remote),
                                        capture_output=True, text=True)
                self.assertTrue((root / 'gated').exists(), result.stderr)
                self.assertEqual(result.returncode, 0 if remote == 'candidate' else 1, result.stderr)
                self.assertEqual((root / 'drafted').exists(), remote == 'candidate')
                if remote != 'candidate':
                    self.assertIn('remote main', result.stderr)

    def ci_run(self, identifier, conclusion='success', status='completed', **extra):
        return dict(databaseId=identifier, headBranch='main', event='push',
                    conclusion=conclusion, status=status, **extra)

    def check_ci(self, runs):
        with patch.object(gate, 'gh_json', return_value=runs) as request:
            gate.require_ci('owner/repo', 'commit')
        arguments = request.call_args.args
        self.assertIn('ci.yml', arguments)
        self.assertIn('main', arguments)
        self.assertIn('commit', arguments)

    def test_success_supersedes_older_failure_or_cancellation(self):
        for conclusion in ('failure', 'cancelled'):
            with self.subTest(conclusion=conclusion):
                self.check_ci([self.ci_run(1, conclusion), self.ci_run(2)])

    def test_newer_pending_or_failed_run_blocks_older_success(self):
        for latest in (self.ci_run(2, 'failure'), self.ci_run(2, None, 'in_progress')):
            with self.subTest(latest=latest), self.assertRaises(gate.GateError):
                self.check_ci([latest, self.ci_run(1)])

    def test_missing_ci_blocks_release(self):
        with self.assertRaises(gate.GateError):
            self.check_ci([])

    def test_pr_or_other_branch_cannot_substitute_for_main_ci(self):
        for change in ({'event': 'pull_request'}, {'headBranch': 'feature'}):
            run = self.ci_run(1)
            run.update(change)
            with self.subTest(change=change), self.assertRaises(gate.GateError):
                self.check_ci([run])

    def test_manual_main_ci_is_accepted(self):
        run = self.ci_run(1)
        run['event'] = 'workflow_dispatch'
        self.check_ci([run])

    def test_gh_override_is_used_by_all_gates(self):
        with patch.dict(os.environ, {'GH': '/custom/gh'}), patch.object(gate.subprocess, 'run') as run:
            run.return_value = subprocess.CompletedProcess([], 0, '[]', '')
            self.assertEqual(gate.gh_json('release', 'list'), [])
            self.assertEqual(run.call_args.args[0][0], '/custom/gh')

    def test_source_version_mismatch_requires_rebuild(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / 'build.gradle.kts'
            source.write_text('val newVersionCode = 42\nval newVersionName = "0.14.1"', encoding='utf-8')
            gate.require_version(source, {'versionName': '0.14.1', 'versionCode': 42})
            with self.assertRaises(gate.GateError):
                gate.require_version(source, {'versionName': '0.14.0', 'versionCode': 41})

    def test_same_or_older_version_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(gate, 'gh'), patch.object(gate, 'android_tool'), \
                patch.object(gate, 'run', return_value="package: name='com.purebrowser' versionCode='41' versionName='0.14.0'"):
            workdir = Path(directory)
            for code in (40, 41):
                with self.subTest(code=code), self.assertRaises(gate.GateError):
                    gate.require_newer('owner/repo', 'v0.14.0', {'versionCode': code, 'versionName':'0.14.1'}, workdir)
            gate.require_newer('owner/repo', 'v0.14.0', {'versionCode': 42, 'versionName':'0.14.1'}, workdir)

    def test_invalid_published_apk_blocks_signer_comparison(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(gate, 'gh'):
            workdir = Path(directory)
            (workdir / 'published.apk').touch()
            with patch.object(gate, 'verified_signer', side_effect=subprocess.CalledProcessError(1, 'apksigner')):
                with self.assertRaisesRegex(gate.GateError, 'cannot verify'):
                    gate.require_same_signer('owner/repo', 'v0.14.0', {'signerSha256': 'a' * 64}, workdir)

    def test_changed_signer_blocks_upgrade(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(gate, 'gh'):
            workdir = Path(directory)
            (workdir / 'published.apk').touch()
            with patch.object(gate, 'verified_signer', return_value='b' * 64):
                with self.assertRaisesRegex(gate.GateError, 'differs'):
                    gate.require_same_signer('owner/repo', 'v0.14.0', {'signerSha256': 'a' * 64}, workdir)


class ReleasePreparationTest(unittest.TestCase):
    certificate = ('Verified using v2 scheme (APK Signature Scheme v2): true\n'
                   'Number of signers: 1\nSigner #1 certificate SHA-256 digest: ' + 'A' * 64 + '\n')

    def test_local_build_does_not_read_a_changelog_or_old_notes(self):
        with patch.object(Path, 'read_text', side_effect=AssertionError('Local build read release prose')):
            self.assertEqual(prepare.compose_notes('0.22.5'), 'Pure Browser 0.22.5\n')

    def test_public_notes_use_the_supplied_changes_and_reject_empty_text(self):
        with tempfile.TemporaryDirectory() as directory:
            notes = Path(directory) / 'changes.txt'
            notes.write_text('改善阅读与下载。\n', encoding='utf-8')
            self.assertEqual(prepare.compose_notes('0.23.0', notes),
                             'Pure Browser 0.23.0\n\n改善阅读与下载。\n')
            notes.write_text(' \n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'empty'):
                prepare.compose_notes('0.23.0', notes)

    def test_valid_single_signer_is_normalized(self):
        with patch.object(prepare, 'android_tool', return_value='apksigner'), patch.object(prepare, 'run', return_value=self.certificate):
            self.assertEqual(prepare.verified_signer(Path('release.apk')), 'a' * 64)

    def test_failed_verification_cannot_return_a_printed_certificate(self):
        failure = subprocess.CalledProcessError(1, 'apksigner', output=self.certificate)
        with patch.object(prepare, 'android_tool', return_value='apksigner'), patch.object(prepare, 'run', side_effect=failure):
            with self.assertRaises(subprocess.CalledProcessError):
                prepare.verified_signer(Path('tampered.apk'))

    def test_v1_only_or_multiple_signers_are_rejected(self):
        for certificate in (self.certificate.replace(': true', ': false'),
                            self.certificate.replace('Number of signers: 1', 'Number of signers: 2')):
            with self.subTest(certificate=certificate), patch.object(prepare, 'android_tool', return_value='apksigner'):
                with patch.object(prepare, 'run', return_value=certificate), self.assertRaises(ValueError):
                    prepare.verified_signer(Path('release.apk'))

    def test_mirror_metadata_must_match_the_signed_apk(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'PureBrowser-v0.14.1-release.apk'
            output = root / 'release'
            output.mkdir()
            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', VALID_ELF_16K)
                archive.writestr(source.ASSET, json.dumps({'schema': 1, 'sourceSha256': 'a' * 64}))
            checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
            info = {'apk': str(apk), 'abi': 'arm64-v8a', 'tag': 'v0.14.1', 'versionCode': 42,
                    'versionName': '0.14.1', 'signerSha256': 'a' * 64, 'minSdk': 29}
            info.update(sha256=checksum, size=apk.stat().st_size, buildIdentity=source.read_identity(apk),
                        releaseNotes=str(output / 'release-notes.md'))
            (output / 'package-info.json').write_text(json.dumps(info), encoding='utf-8')
            (output / 'release-notes.md').write_text('Pure Browser 0.14.1\n\nChange summary.\n', encoding='utf-8')
            (output / 'SHA256SUMS').write_text(f'{checksum}  {apk.name}\n', encoding='utf-8')
            def run(*command):
                if command[0] == 'apksigner':
                    return self.certificate
                if command[0] == 'zipalign':
                    return ''
                if 'xmltree' in command:
                    return browser_manifest()
                return "package: name='com.purebrowser' versionCode='42' versionName='0.14.1'\nminSdkVersion:'29'\n"
            with patch.object(prepare, 'android_tool', side_effect=lambda name: name), \
                    patch.object(prepare, 'run', side_effect=run), \
                    patch.object(prepare, 'require_source', side_effect=lambda candidate: source.read_identity(candidate)):
                prepare.verify_prepared(apk, output, require_notes_body=True)
                # Heading-only notes pass local verification but fail public body verification.
                (output / 'release-notes.md').write_text('Pure Browser 0.14.1\n', encoding='utf-8')
                prepare.verify_prepared(apk, output)
                with self.assertRaisesRegex(ValueError, 'only the version heading'):
                    prepare.verify_prepared(apk, output, require_notes_body=True)
                # Wrong version heading fails.
                (output / 'release-notes.md').write_text('Pure Browser 0.14.0\n\nBody.\n', encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'heading'):
                    prepare.verify_prepared(apk, output)
                # Missing release-notes.md fails.
                (output / 'release-notes.md').unlink()
                with self.assertRaisesRegex(ValueError, 'missing'):
                    prepare.verify_prepared(apk, output)
                # Wrong releaseNotes path fails.
                (output / 'release-notes.md').write_text('Pure Browser 0.14.1\n\nBody.\n', encoding='utf-8')
                other_notes = root / 'release-notes.md'
                other_notes.write_text('Pure Browser 0.14.1\n\nOther.\n', encoding='utf-8')
                bad_info = dict(info, releaseNotes=str(other_notes))
                (output / 'package-info.json').write_text(json.dumps(bad_info), encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'unexpected releaseNotes'):
                    prepare.verify_prepared(apk, output)
                (output / 'package-info.json').write_text(json.dumps(info), encoding='utf-8')
                (output / 'SHA256SUMS').write_text('b' * 64 + '  ' + apk.name + '\n', encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'SHA256SUMS'):
                    prepare.verify_prepared(apk, output)

    def test_sha256sums_uses_write_bytes_with_lf_only(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'PureBrowser-v1.2.3-release.apk'
            apk.write_bytes(b'candidate-apk-bytes')
            output = root / 'output'
            original_write_text = Path.write_text

            def guard_write_text(path, *args, **kwargs):
                if path.name == 'SHA256SUMS':
                    raise AssertionError('SHA256SUMS must be written with write_bytes to pin LF')
                return original_write_text(path, *args, **kwargs)

            def run_tool(*command):
                if 'xmltree' in command:
                    return browser_manifest()
                if command[0] == 'aapt2':
                    return "package: name='com.purebrowser' versionCode='42' versionName='1.2.3'\nminSdkVersion:'29'\n"
                return ''

            with patch.object(prepare, 'require_source', return_value={'schema': 1}), \
                    patch.object(prepare, 'verified_signer', return_value='a' * 64), \
                    patch.object(prepare, 'android_tool', side_effect=lambda name: name), \
                    patch.object(prepare, 'run', side_effect=run_tool), \
                    patch.object(prepare, 'verify_apk_libraries', return_value=['lib/arm64-v8a/libbrowser_native.so']), \
                    patch.object(Path, 'write_text', guard_write_text):
                prepare.prepare(apk, output)
            expected_checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
            raw = (output / 'SHA256SUMS').read_bytes()
            self.assertEqual(raw, f'{expected_checksum}  {apk.name}\n'.encode('utf-8'))
            self.assertNotIn(b'\r', raw)

    def test_delivery_replaces_previous_apk_only_after_verification(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / 'app-release.apk'
            delivery = root / 'PureBrowser-v1.1.0-release.apk'
            output = root / 'output'
            apk.write_bytes(b'new')
            delivery.write_bytes(b'previous')
            with patch.object(prepare, 'require_source', side_effect=ValueError('wrong source')):
                with self.assertRaisesRegex(ValueError, 'wrong source'):
                    prepare.prepare(apk, output, deliver_to=delivery)
            self.assertEqual(delivery.read_bytes(), b'previous')
            self.assertFalse(output.exists())
            with patch.object(prepare, 'inspect_delivery', return_value={'notes': 'notes', 'sha256': 'digest'}) as check:
                details = prepare.prepare(apk, output, deliver_to=delivery)
            check.assert_called_once()
            self.assertEqual(details['apk'], str(delivery))
            self.assertEqual(delivery.read_bytes(), apk.read_bytes())
            self.assertEqual((output / 'SHA256SUMS').read_text(), f'digest  {delivery.name}\n')

    def test_public_manifest_cannot_include_a_migration_activity(self):
        with self.assertRaisesRegex(ValueError, 'Wrong migration entry'):
            prepare.verify_manifest(Path('browser.apk'), 'com.purebrowser', False,
                                    browser_manifest() + ' migration.PackageMigrationActivity')

    def test_prepare_rejects_asset_manifest_failure_before_writing_attachments(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'PureBrowser-v1.0.0-release.apk'
            apk.write_bytes(b'candidate')
            output = root / 'output'
            with patch.object(prepare, 'require_source', side_effect=ValueError('unexpected asset')), \
                    patch.object(prepare, 'verified_signer') as signer:
                with self.assertRaisesRegex(ValueError, 'unexpected asset'):
                    prepare.prepare(apk, output)
            signer.assert_not_called()
            self.assertFalse(output.exists())

    def test_elf_16k_alignment_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            good = root / 'good.apk'
            with zipfile.ZipFile(good, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', VALID_ELF_16K)
                archive.writestr('lib/arm64-v8a/libandroidx.graphics.path.so', VALID_ELF_16K)
            self.assertEqual(
                prepare.verify_apk_libraries(good),
                ['lib/arm64-v8a/libandroidx.graphics.path.so', 'lib/arm64-v8a/libbrowser_native.so'],
            )

            old_4k = root / 'old-4k.apk'
            with zipfile.ZipFile(old_4k, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', INVALID_ELF_4K)
            with self.assertRaisesRegex(ValueError, r'old-4k\.apk \(arm64-v8a\) lib/arm64-v8a/libbrowser_native\.so PT_LOAD\[0\]: p_align=0x1000'):
                prepare.verify_apk_libraries(old_4k)

            misaligned_rem = root / 'misaligned.apk'
            bad_rem_elf = build_elf64([(1, 0x1000, 0x2000, 0x4000)])
            with zipfile.ZipFile(misaligned_rem, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', VALID_ELF_16K)
                archive.writestr('lib/arm64-v8a/libthirdparty.so', bad_rem_elf)
            with self.assertRaisesRegex(ValueError, r'libthirdparty\.so PT_LOAD\[0\]:.*% 16384 = 4096'):
                prepare.verify_apk_libraries(misaligned_rem)

            no_load = root / 'no-load.apk'
            with zipfile.ZipFile(no_load, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', build_elf64([(2, 0, 0, 8)]))
            with self.assertRaisesRegex(ValueError, 'no PT_LOAD segments'):
                prepare.verify_apk_libraries(no_load)

            corrupt = root / 'corrupt.apk'
            with zipfile.ZipFile(corrupt, 'w') as archive:
                archive.writestr('classes.dex', b'dex')
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', b'not an elf')
            with self.assertRaisesRegex(ValueError, 'invalid ELF header'):
                prepare.verify_apk_libraries(corrupt)

            missing_dex = root / 'no-dex.apk'
            with zipfile.ZipFile(missing_dex, 'w') as archive:
                archive.writestr('lib/arm64-v8a/libbrowser_native.so', VALID_ELF_16K)
            with self.assertRaisesRegex(ValueError, 'missing classes.dex'):
                prepare.verify_apk_libraries(missing_dex)

class SourceIdentityTest(unittest.TestCase):
    def test_rust_release_sources_include_generated_inputs_and_exclude_host_only_targets(self):
        for name in ('site_identity/build.rs', 'site_identity/data/rules.txt', 'adblock/src/matcher.rs',
                     'browser_native/Cargo.toml', 'Cargo.lock', 'build-abis.sh', 'build.sh', 'resolve-android-ndk.sh'):
            self.assertTrue(source.is_input('rust/' + name), name)
        for name in ('site_identity/examples/site_identity_benchmark.rs', 'adblock/tests/engine_test.rs', 'build-host-tests.sh',
                     'target/debug/generated.rs', 'target/src/dependency.rs', 'site_identity/data/NOTICE'):
            self.assertFalse(source.is_input('rust/' + name), name)

    def test_git_fingerprint_matches_worktree_with_binary_unicode_and_windows_eol(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            assets = root / 'app/src/main/assets'
            assets.mkdir(parents=True)
            (assets / 'sample image.png').write_bytes(b'\x89PNG\0\r\n\xff')
            launcher = root / 'gradlew.bat'
            launcher.write_bytes(b'echo qa\n')
            (assets / '\u6d4b\u8bd5.js').write_bytes(b'let x = 1;\n')
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            subprocess.run(['git', 'add', '.'], cwd=root, check=True)
            tree = subprocess.check_output(['git', 'write-tree'], cwd=root).decode().strip()
            launcher.write_bytes(b'echo qa\r\n')
            expected = source.fingerprint(root)
            self.assertEqual(expected, source.fingerprint(root, tree))
            (assets / 'sample image.png').write_bytes(b'changed')
            self.assertNotEqual(expected, source.fingerprint(root))
            self.assertEqual(expected, source.fingerprint(root, tree))

    def test_windows_launcher_line_endings_do_not_change_build_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            launcher = root / 'gradlew.bat'
            launcher.write_bytes(b'@echo off\nrem launcher\n')
            before = source.fingerprint(root)
            launcher.write_bytes(b'@echo off\r\nrem launcher\r\n')
            self.assertEqual(before, source.fingerprint(root))

    def test_same_version_stale_apk_and_untracked_inputs_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            code = root / 'app/src/main/java/Page.kt'
            code.parent.mkdir(parents=True)
            code.write_text('version 1; original')
            apk = root / 'release.apk'
            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr(source.ASSET, json.dumps({'schema': 1, 'sourceSha256': source.fingerprint(root)}))
                archive.writestr('assets/dexopt/baseline.prof', b'baseline')
                archive.writestr('assets/dexopt/baseline.profm', b'baseline-metadata')
            source.require_source(apk, root)
            (root / 'README.md').write_text('Documentation does not change runtime bytes')
            source.require_source(apk, root)
            code.write_text('version 1; fixed')
            with self.assertRaisesRegex(ValueError, 'differ'):
                source.require_source(apk, root)
            code.write_text('version 1; original')
            (code.parent / 'New.kt').write_text('new untracked input')
            with self.assertRaises(ValueError):
                source.require_source(apk, root)

    def test_git_check_ignore_failure_stops_asset_copy_and_fingerprinting(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            asset = root / 'app/src/main/assets/notice.txt'
            asset.parent.mkdir(parents=True)
            asset.write_bytes(b'notice')
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            (root / '.git/index').write_bytes(b'truncated')
            for read in (source.browser_assets, source.fingerprint):
                with self.subTest(read=read), self.assertRaisesRegex(ValueError, 'git check-ignore failed'):
                    read(root)

    def test_ignored_assets_fail_the_fingerprint_instead_of_being_dropped(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            assets = root / 'app/src/main/assets'
            assets.mkdir(parents=True)
            (root / '.gitignore').write_text('build/\n*.iml\n**/*.rs.bk\n__pycache__/\n*.keystore\n', encoding='utf-8')
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            ignored = ('build/payload.js', 'scratch.iml', 'filters/backup.rs.bk',
                       '__pycache__/payload.js', 'local.keystore')
            for name in ignored:
                path = assets / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'dummy offline fixture')
            with self.assertRaises(ValueError) as failure:
                source.browser_assets(root)
            for name in ignored:
                self.assertIn('app/src/main/assets/' + name, str(failure.exception))
            with self.assertRaisesRegex(ValueError, 'Ignored files'):
                source.fingerprint(root)

    def test_tracked_asset_matching_an_ignore_rule_remains_an_input(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            assets = root / 'app/src/main/assets'
            assets.mkdir(parents=True)
            (root / '.gitignore').write_text('*.log\n', encoding='utf-8')
            (assets / 'keep.js').write_text('let keep = true;\n', encoding='utf-8')
            (assets / 'legacy.log').write_text('tracked source fixture\n', encoding='utf-8')
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            subprocess.run(['git', 'add', '-f', '.'], cwd=root, check=True)
            self.assertEqual(source.browser_assets(root), ['keep.js', 'legacy.log'])

    def test_generated_asset_names_cannot_collide_with_readable_sources(self):
        for name in ('build-source.json', 'dexopt/baseline.prof', 'dexopt/baseline.profm', 'new-browser.apk'):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
                path = root / 'app/src/main/assets' / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'not a generated exception')
                with self.assertRaisesRegex(ValueError, 'reserved'):
                    source.browser_assets(root)

    def test_apk_asset_manifest_accepts_only_sources_and_explicit_generated_exceptions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            assets = root / 'app/src/main/assets'
            (assets / 'filters').mkdir(parents=True)
            (assets / 'notice.txt').write_text('notice\n', encoding='utf-8')
            (assets / 'filters/source.txt').write_text('source\n', encoding='utf-8')
            (assets / '.gitignore').write_text('*.local\n', encoding='utf-8')
            entries = {
                'assets/notice.txt': b'notice',
                'assets/filters/source.txt': b'source',
                source.ASSET: b'{}',
                'assets/dexopt/baseline.prof': b'baseline',
                'assets/dexopt/baseline.profm': b'metadata',
            }

            def write_apk(name, values, duplicate=None):
                apk = root / name
                with zipfile.ZipFile(apk, 'w') as archive:
                    for entry, data in values.items():
                        archive.writestr(entry, data)
                    if duplicate is not None:
                        with self.assertWarns(UserWarning):
                            archive.writestr(duplicate, b'duplicate')
                return apk

            source.verify_assets(write_apk('normal.apk', entries), root)
            bridged = write_apk('bridge.apk', entries | {source.EMBEDDED_ASSET: b'receiver'})
            source.verify_assets(bridged, root, embedded=True)
            with self.assertRaisesRegex(ValueError, 'unexpected.*new-browser'):
                source.verify_assets(bridged, root)
            for name, values in (
                ('extra.apk', entries | {'assets/build/payload.js': b'unlisted'}),
                ('dotfile.apk', entries | {'assets/.gitignore': b'AGP excludes this entry'}),
                ('missing-source.apk', {key: value for key, value in entries.items() if key != 'assets/notice.txt'}),
                ('missing-baseline.apk', {key: value for key, value in entries.items()
                                          if key != 'assets/dexopt/baseline.profm'}),
            ):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'asset manifest mismatch'):
                    source.verify_assets(write_apk(name, values), root)
            duplicate = write_apk('duplicate.apk', entries, duplicate='assets/notice.txt')
            with self.assertRaisesRegex(ValueError, 'duplicate APK assets'):
                source.verify_assets(duplicate, root)


@unittest.skipUnless(shutil.which('node'), 'Node.js is required for browser asset generation')
class BrowserAssetBuildTest(unittest.TestCase):
    def _prepare(self, root):
        subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
        (root / 'release').mkdir()
        (root / 'scripts').mkdir()
        shutil.copy2(source.ROOT / 'release/source.py', root / 'release/source.py')
        shutil.copy2(source.ROOT / 'scripts/build-assets.cjs', root / 'scripts/build-assets.cjs')
        terser = root / 'validation/node_modules/terser/index.js'
        terser.parent.mkdir(parents=True)
        terser.write_text('exports.minify = async source => ({code: String(source)});\n', encoding='utf-8')

    def _run(self, root):
        return subprocess.run(
            [shutil.which('node'), str(root / 'scripts/build-assets.cjs'), str(root / 'output'), sys.executable],
            cwd=root, capture_output=True, text=True, encoding='utf-8', timeout=30,
            env={**os.environ, 'PYTHONIOENCODING': 'cp936'},
        )

    def test_build_copies_exact_source_list_including_nested_binary_assets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._prepare(root)
            assets = root / 'app/src/main/assets'
            (assets / 'filters').mkdir(parents=True)
            (assets / 'nested').mkdir()
            (assets / 'simple.js').write_text('function greet() { return "ok"; }\n', encoding='utf-8')
            (assets / '测试.js').write_text('let unicode = true;\n', encoding='utf-8')
            (assets / 'filters/NOTICE.txt').write_bytes('通知\n'.encode('utf-8') + b'\x00\xff')
            (assets / 'nested/raw.js').write_bytes(b'// nested scripts remain unchanged\n')
            (assets / '.gitignore').write_text('*.local\n', encoding='utf-8')
            (root / 'output').mkdir()
            (root / 'output/stale').write_text('remove after successful preflight', encoding='utf-8')
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr or proc.stdout)
            actual = sorted(path.relative_to(root / 'output').as_posix()
                            for path in (root / 'output').rglob('*') if path.is_file())
            self.assertEqual(actual, ['.gitignore', 'filters/NOTICE.txt', 'nested/raw.js', 'simple.js', '测试.js'])
            self.assertEqual((root / 'output/filters/NOTICE.txt').read_bytes(),
                             (assets / 'filters/NOTICE.txt').read_bytes())
            self.assertEqual((root / 'output/nested/raw.js').read_bytes(), b'// nested scripts remain unchanged\n')

    def test_ignored_asset_fails_before_old_output_is_removed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._prepare(root)
            assets = root / 'app/src/main/assets'
            (assets / 'build').mkdir(parents=True)
            (assets / 'keep.js').write_text('let keep = true;\n', encoding='utf-8')
            (assets / 'build/payload.js').write_text('let unexpected = true;\n', encoding='utf-8')
            (root / '.gitignore').write_text('build/\n', encoding='utf-8')
            (root / 'output').mkdir()
            sentinel = root / 'output/sentinel'
            sentinel.write_text('preserve on failed preflight', encoding='utf-8')
            proc = self._run(root)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn('Ignored files', proc.stderr)
            self.assertEqual(sentinel.read_text(encoding='utf-8'), 'preserve on failed preflight')
            self.assertFalse((root / 'output/keep.js').exists())


class CnbPreparationTest(unittest.TestCase):
    def check_readiness(self, replies):
        with patch.object(cnb.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', '')), \
                patch.object(cnb, 'public_open', side_effect=urllib.error.HTTPError(cnb.LATEST, 404, '', {}, None)), \
                patch.object(cnb, 'api_json', side_effect=replies) as api:
            return cnb.readiness('synthetic-token'), api.call_args_list

    def test_readiness_records_transport_errors_without_tokens_and_keeps_going(self):
        error = urllib.error.URLError('synthetic-token')
        report, _ = self.check_readiness([error])
        self.assertEqual(report['tokenPermissions'], {'checked': False, 'error': 'URLError'})
        self.assertNotIn('synthetic-token', str(report))
        report, _ = self.check_readiness([{'scopes': ['group-resource:r']}, error, {'object_in_byte': 12}])
        self.assertFalse(report['storageQuota']['checked'])
        self.assertEqual(report['storageUsage']['object_in_byte'], 12)
        self.assertNotIn('synthetic-token', str(report))

    def test_readiness_checks_repository_role_and_release_storage_without_writing(self):
        report, calls = self.check_readiness([
            {'scopes': ['repo-release:rw', 'repo-basic-info:r', 'group-resource:r'], 'resource': {'range': 'all'}},
            {'path': cnb.REPO, 'access': 'Owner', 'freeze': False, 'visibility_level': 'Public', 'unused': 'omit'},
            {'object_in_byte': {'free': 1024, 'total': 2048}, 'ci_in_sec': {'free': 99}},
            {'object_in_byte': 128, 'ci_in_sec': 20},
        ])
        self.assertEqual([call.args[0] for call in calls], ['user/token/introspect', cnb.REPO,
                         'pure-browser/-/charge/quota', 'pure-browser/-/charge/volume'])
        self.assertEqual(report['repositoryInfo']['access'], 'Owner')
        self.assertEqual(report['storageQuota']['object_in_byte']['free'], 1024)
        self.assertEqual(report['storageUsage']['object_in_byte'], 128)
        self.assertNotIn('unused', report['repositoryInfo'])
        self.assertNotIn('ci_in_sec', report['storageQuota'])
        self.assertNotIn('synthetic-token', json.dumps(report))
        self.assertFalse(report['remoteWritesPerformed'])

    def test_missing_scope_is_not_reported_as_verified_capacity(self):
        report, calls = self.check_readiness([{'scopes': ['repo-release:rw']}])
        self.assertEqual(len(calls), 1)
        self.assertFalse(report['storageQuota']['checked'])
        self.assertEqual(report['storageQuota']['requiredScope'], 'group-resource:r')

    def test_repository_permission_failure_does_not_hide_token_scope_result(self):
        error = urllib.error.HTTPError(cnb.API, 403, 'synthetic-token', {}, None)
        report, _ = self.check_readiness([{'scopes': ['repo-release:rw', 'repo-basic-info:r']}, error])
        self.assertTrue(report['tokenPermissions']['releaseWrite'])
        self.assertEqual(report['repositoryInfo'], {'checked': True, 'httpStatus': 403})
        self.assertNotIn('synthetic-token', json.dumps(report))

    def test_manifest_is_derived_from_verified_apk_metadata(self):
        info = dict(apk='/tmp/PureBrowser-v1.0.0-release.apk', versionName='1.0.0', versionCode=116,
                    minSdk=29, abi='arm64-v8a', size=1234, sha256='a' * 64)
        data = cnb.manifest(info, 'Changes')
        self.assertEqual(data['packageName'], 'com.purebrowser')
        self.assertEqual(data['name'], Path(info['apk']).name)
        self.assertEqual(data['versionCode'], 116)
        self.assertEqual(data['sha256'], info['sha256'])
        self.assertNotIn('url', data)

    def test_authenticated_requests_never_follow_redirects(self):
        with self.assertRaises(ValueError):
            cnb.NoRedirects().redirect_request(None, None, 302, '', {}, 'https://other.example')

    def test_public_download_rejects_untrusted_redirects(self):
        for url in ('http://asset.cnb.cool/x', 'https://cnb.cool.evil.example/x',
                    'https://user@asset.cnb.cool/x', 'https://asset.cnb.cool:444/x'):
            with self.subTest(url=url), self.assertRaises(ValueError):
                cnb.PublicRedirects().redirect_request(None, None, 302, '', {}, url)

    def test_old_generated_jni_copies_cannot_change_source_identity(self):
        self.assertFalse(source.is_input('app/src/main/jniLibs/arm64-v8a/libold.so'))

    def test_resource_optimizer_is_part_of_build_identity(self):
        self.assertTrue(source.is_input('release/optimize.py'))

    def test_gate_downloads_previous_release_apk_only_once(self):
        with tempfile.TemporaryDirectory() as directory:
            workdir = Path(directory)
            def fake_gh(*args):
                if args[:2] == ('release', 'download'):
                    (workdir / 'PureBrowser-v1.0.0-release.apk').write_bytes(b'apk')
                return ''
            with patch.object(gate, 'gh', side_effect=fake_gh) as mock_gh, \
                    patch.object(gate, 'android_tool', return_value='aapt2'), \
                    patch.object(gate, 'run', return_value="package: name='com.purebrowser' versionCode='116' versionName='1.0.0'"), \
                    patch.object(gate, 'verified_signer', return_value='a' * 64):
                info = {'versionCode': 117, 'versionName': '1.1.0', 'signerSha256': 'a' * 64}
                gate.require_newer('owner/repo', 'v1.0.0', info, workdir)
                gate.require_same_signer('owner/repo', 'v1.0.0', info, workdir)
                self.assertEqual(mock_gh.call_count, 1)

if __name__ == '__main__':
    unittest.main()
