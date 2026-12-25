"""Recompression must preserve installable contents and never replace a good output on failure."""
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import optimize


class ApkCompressionTest(unittest.TestCase):
    def archive(self, path, entries, level=6, method=zipfile.ZIP_DEFLATED):
        with zipfile.ZipFile(path, 'w', compression=method, compresslevel=level) as archive:
            for name, contents in entries.items():
                archive.writestr(name, contents)

    def test_changed_deflate_bytes_are_allowed_but_payload_changes_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            before, after = [Path(directory) / name for name in ('before.apk', 'after.apk')]
            entries = {'classes.dex': b'code ' * 1000, 'assets/filters/list.txt': b'||ads.example^\n' * 2000}
            self.archive(before, entries, level=1)
            self.archive(after, entries, level=9)
            self.assertNotEqual(before.read_bytes(), after.read_bytes())
            optimize.require_same_contents(before, after)
            self.archive(after, entries | {'classes.dex': b'different code'})
            with self.assertRaisesRegex(ValueError, 'APK entry changed'):
                optimize.require_same_contents(before, after)

    def test_missing_entry_and_changed_storage_method_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            before, after = [Path(directory) / name for name in ('before.apk', 'after.apk')]
            entries = {'classes.dex': b'code', 'resources.arsc': b'table'}
            self.archive(before, entries)
            self.archive(after, {'classes.dex': b'code'})
            with self.assertRaisesRegex(ValueError, 'APK entries changed'):
                optimize.require_same_contents(before, after)
            self.archive(after, entries, method=zipfile.ZIP_STORED)
            with self.assertRaisesRegex(ValueError, 'APK entry changed'):
                optimize.require_same_contents(before, after)

    def test_resource_compaction_allows_only_the_resource_table_to_change(self):
        with tempfile.TemporaryDirectory() as directory:
            before, after = [Path(directory) / name for name in ('before.apk', 'after.apk')]
            entries = {'classes.dex': b'code', 'resources.arsc': b'named table', 'res/icon.xml': b'icon'}
            self.archive(before, entries)
            compacted = entries | {'resources.arsc': b'compact table'}
            self.archive(after, compacted)
            optimize.require_same_contents(before, after, resource_table_changed=True)
            with self.assertRaisesRegex(ValueError, 'APK entry changed'):
                optimize.require_same_contents(before, after)
            for name in ('classes.dex', 'res/icon.xml'):
                self.archive(after, compacted | {name: b'changed'})
                with self.assertRaisesRegex(ValueError, 'APK entry changed'):
                    optimize.require_same_contents(before, after, resource_table_changed=True)
    def test_tool_failure_or_changed_signer_keeps_previous_delivery(self):
        with tempfile.TemporaryDirectory() as directory:
            before, output = [Path(directory) / name for name in ('input.apk', 'output.apk')]
            entries = {'classes.dex': b'code', 'resources.arsc': b'named table', 'META-INF/app-metadata.properties': b'metadata'}
            self.archive(before, entries)
            previous = b'previous signed delivery'
            output.write_bytes(previous)

            def run(command, **kwargs):
                if command[0] == 'aapt2':
                    self.assertIn('--collapse-resource-names', command)
                    self.assertIn('--deduplicate-entry-values', command)
                    config = Path(command[command.index('--resources-config-path') + 1])
                    self.assertIn('mipmap/ic_launcher#no_collapse', config.read_text(encoding='utf-8').splitlines())
                    # Model real AAPT2: it changes order and stores previously compressed metadata.
                    self.archive(Path(command[command.index('-o') + 1]),
                                 {'resources.arsc': b'compact table', 'META-INF/app-metadata.properties': b'metadata', 'classes.dex': b'code'},
                                 method=zipfile.ZIP_STORED)
                if command[0] == 'zipalign' and '-z' in command:
                    Path(command[-1]).write_bytes(Path(command[-2]).read_bytes())
                if command[0] == 'apksigner':
                    self.assertIn('env:PURE_APK_STORE_PASSWORD', command)
                    self.assertIn('env:PURE_APK_KEY_PASSWORD', command)
                    Path(command[command.index('--out') + 1]).write_bytes(Path(command[-1]).read_bytes())

            with patch.dict(optimize.os.environ, {'PURE_APK_KEYSTORE': 'key.jks', 'PURE_APK_KEY_ALIAS': 'release', 'PURE_APK_STORE_PASSWORD': 'test', 'PURE_APK_KEY_PASSWORD': 'test'}), \
                    patch.object(optimize, 'android_tool', side_effect=lambda name: name):
                with patch.object(optimize, 'verified_signer', return_value='original'), \
                        patch.object(optimize.subprocess, 'run', side_effect=subprocess.CalledProcessError(1, 'zipalign')):
                    with self.assertRaises(subprocess.CalledProcessError):
                        optimize.optimize(before, output)
                self.assertEqual(previous, output.read_bytes())
                with patch.object(optimize, 'verified_signer', side_effect=['original', 'different']), \
                        patch.object(optimize.subprocess, 'run', side_effect=run):
                    with self.assertRaisesRegex(ValueError, 'different signing certificate'):
                        optimize.optimize(before, output)
                self.assertEqual(previous, output.read_bytes())
                with patch.object(optimize, 'verified_signer', return_value='original'), \
                        patch.object(optimize.subprocess, 'run', side_effect=run):
                    optimize.optimize(before, output)
                optimize.require_same_contents(before, output, resource_table_changed=True)
                with zipfile.ZipFile(output) as archive:
                    self.assertEqual(b'compact table', archive.read('resources.arsc'))
                self.assertEqual({'input.apk', 'output.apk'}, {path.name for path in Path(directory).iterdir()})


if __name__ == '__main__':
    unittest.main()
