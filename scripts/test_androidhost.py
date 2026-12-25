import os
import stat
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import androidhost


class AndroidHostToolLookupTest(unittest.TestCase):
    def _make_exec(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('#!/bin/sh\n', encoding='utf-8')
        path.chmod(path.stat().st_mode | stat.S_IXUSR)

    def test_windows_prefers_exe_and_bat_over_extensionless_launcher(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            bin_dir = sdk / 'build-tools' / '37.0.0'
            self._make_exec(bin_dir / 'apksigner')
            self._make_exec(bin_dir / 'apksigner.bat')
            self._make_exec(bin_dir / 'zipalign')
            self._make_exec(bin_dir / 'zipalign.exe')

            with mock.patch.object(androidhost, 'sdk_root', return_value=sdk):
                self.assertEqual(
                    androidhost.find_tool('apksigner', windows=True),
                    bin_dir / 'apksigner.bat',
                )
                self.assertEqual(
                    androidhost.find_tool('zipalign', windows=True),
                    bin_dir / 'zipalign.exe',
                )
                self.assertEqual(
                    androidhost.find_tool('apksigner', windows=False),
                    bin_dir / 'apksigner',
                )
                self.assertEqual(
                    androidhost.find_tool('zipalign', windows=False),
                    bin_dir / 'zipalign',
                )
                self.assertEqual(
                    androidhost.newest('build-tools/*', 'apksigner', windows=True)[-1],
                    bin_dir / 'apksigner.bat',
                )
                self.assertEqual(
                    androidhost.newest('build-tools/*', 'zipalign', windows=True)[-1],
                    bin_dir / 'zipalign.exe',
                )
                self.assertEqual(
                    androidhost.newest('build-tools/*', 'apksigner', windows=False)[-1],
                    bin_dir / 'apksigner',
                )


if __name__ == '__main__':
    unittest.main()
