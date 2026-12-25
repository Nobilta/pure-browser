import json
import os
import re
import shlex
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'release' / 'sync-gitee.sh'


class SyncGiteeOfflineTest(unittest.TestCase):
    def _write_exec(self, path: Path, content: str):
        # Git Bash executes these small fixtures on Windows too. A CRLF shebang or
        # CRLF shell keywords can make the fake commands fail before the assertions run.
        path.write_bytes(content.replace('\r\n', '\n').encode('utf-8'))
        path.chmod(path.stat().st_mode | stat.S_IXUSR)

    def _run_fixture(self, release_json: dict, curl_fail_code: int = 0, existing_files: dict = None):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bin_dir = tmp_path / 'bin'
            bin_dir.mkdir()
            existing_dir = tmp_path / 'existing'
            existing_dir.mkdir()
            # Git Bash uses POSIX paths even when the host Python returns native
            # Windows paths. Keep paths embedded in fixture shell scripts in
            # that form so backslashes are not interpreted as escapes.
            for name, data in (existing_files or {}).items():
                (existing_dir / name).write_bytes(data)
            log_file = tmp_path / 'curl.log'
            release_file = tmp_path / 'release_payload.json'
            release_file.write_text(json.dumps({
                'tag_name': 'v0.27.0',
                'prerelease': False,
                **release_json,
            }), encoding='utf-8')

            # Fake gh: returns published=false for isDraft/isPrerelease, downloads minimal dummy bridge assets
            self._write_exec(
                bin_dir / 'gh',
                '#!/bin/bash\n'
                'if [[ "$1" == "release" && "$2" == "view" ]]; then echo false; exit 0; fi\n'
                'if [[ "$1" == "release" && "$2" == "download" ]]; then\n'
                '  dir=""\n'
                '  while [[ $# -gt 0 ]]; do\n'
                '    if [[ "$1" == "--dir" ]]; then dir="$2"; shift 2; else shift; fi\n'
                '  done\n'
                '  printf "apk-bytes" > "$dir/PureBrowser-v0.27.0-migration.apk"\n'
                '  printf \'{"releaseNotes":"notes"}\' > "$dir/update.json"\n'
                '  printf "sum  file\\n" > "$dir/MIGRATION-SHA256SUMS"\n'
                '  exit 0\n'
                'fi\n'
                'exit 1\n',
            )

            # Fake bridge.py wrapper via PYTHON shim that skips real APK verification for this offline shell test.
            # Quote the native Python path for the Git Bash-compatible shim, including spaces on Windows.
            # Git Bash can execute native Windows tools with forward-slash drive paths.
            python_executable = shlex.quote(Path(sys.executable).as_posix())
            self._write_exec(
                bin_dir / 'python_shim',
                '#!/bin/bash\n'
                'if [[ "${1:-}" == "release/bridge.py" && "${2:-}" == "--verify-frozen" ]]; then exit 0; fi\n'
                f'exec {python_executable} "$@"\n',
            )

            # Fake curl: records flags (verifying --proto =https / timeouts), serves fixture JSON & uploads
            self._write_exec(
                bin_dir / 'curl',
                '#!/bin/bash\n'
                f'printf "%s\\n" "$*" >> "{log_file.as_posix()}"\n'
                f'if [[ "{curl_fail_code}" != "0" ]]; then exit {curl_fail_code}; fi\n'
                'out=""\n'
                'url=""\n'
                'write_code=0\n'
                'is_post=0\n'
                'for arg in "$@"; do\n'
                '  if [[ "$prev" == "-o" ]]; then out="$arg"; fi\n'
                '  if [[ "$arg" == http* ]]; then url="$arg"; fi\n'
                '  if [[ "$prev" == "-X" && "$arg" == "POST" ]]; then is_post=1; fi\n'
                '  if [[ "$arg" == "-w" ]]; then write_code=1; fi\n'
                '  prev="$arg"\n'
                'done\n'
                'if [[ -n "$out" ]]; then\n'
                '  if [[ "$url" == *"/releases/download/"* ]]; then\n'
                f'    name="${{url##*/}}"\n'
                f'    if [[ -f "{existing_dir.as_posix()}/$name" ]]; then cp "{existing_dir.as_posix()}/$name" "$out"; else exit 22; fi\n'
                '  else\n'
                f'    cp "{release_file.as_posix()}" "$out"\n'
                '  fi\n'
                'fi\n'
                'if [[ "$write_code" == "1" ]]; then\n'
                '  if [[ "$is_post" == "1" ]]; then printf "201"; else printf "200"; fi\n'
                'fi\n'
                'exit 0\n',
            )

            env = {
                **os.environ,
                'PATH': os.pathsep.join((str(bin_dir), os.environ.get('PATH', ''))),
                'GITEE_TOKEN': 'offline-test-token',
                'GH': (bin_dir / 'gh').as_posix(),
                'PYTHON': (bin_dir / 'python_shim').as_posix(),
            }
            proc = subprocess.run(
                [os.environ.get('PURE_BASH', 'bash'), SCRIPT.as_posix(), '--bridge'],
                cwd=ROOT,
                env=env,
                capture_output=True,
                text=True,
                encoding='utf-8',
                timeout=30,
            )
            curl_log = log_file.read_text(encoding='utf-8') if log_file.exists() else ''
            return proc, curl_log

    def test_null_assets_and_missing_assets_do_not_crash_and_curl_is_bounded(self):
        for payload in ({'id': 42, 'assets': None}, {'id': 42}):
            proc, curl_log = self._run_fixture(payload)
            self.assertEqual(proc.returncode, 0, proc.stderr or proc.stdout)
            self.assertIn('--proto =https', curl_log)
            self.assertIn('--connect-timeout 20', curl_log)
            self.assertIn('--max-time 600', curl_log)
            self.assertIn('uploaded PureBrowser-v0.27.0-migration.apk', proc.stdout)

    def test_network_failure_exits_nonzero(self):
        proc, _ = self._run_fixture({'id': 42, 'assets': []}, curl_fail_code=28)
        self.assertNotEqual(proc.returncode, 0)

    def test_existing_release_tag_or_prerelease_conflict_blocks_all_upload_posts(self):
        for release in (
            {'id': 42, 'tag_name': 'v0.26.0', 'prerelease': False, 'assets': []},
            {'id': 42, 'tag_name': 'v0.27.0', 'prerelease': True, 'assets': []},
        ):
            with self.subTest(release=release):
                proc, curl_log = self._run_fixture(release)
                self.assertNotEqual(proc.returncode, 0)
                self.assertIn('Gitee release metadata conflicts', proc.stderr)
                self.assertNotIn('/attach_files', curl_log)

    @staticmethod
    def _uploaded_names(curl_log: str):
        names = []
        for line in curl_log.splitlines():
            if '/attach_files' in line:
                match = re.search(r'file=@\S*/([^/\s]+)', line)
                if match:
                    names.append(match.group(1))
        return names

    def test_later_existing_attachment_conflict_causes_zero_uploads(self):
        local_bytes = {
            'PureBrowser-v0.27.0-migration.apk': b'apk-bytes',
            'update.json': b'{"releaseNotes":"notes"}',
            'MIGRATION-SHA256SUMS': b'sum  file\n',
        }
        for present_names, conflict_name in (
            (['update.json'], 'update.json'),
            (['update.json', 'MIGRATION-SHA256SUMS'], 'MIGRATION-SHA256SUMS'),
        ):
            with self.subTest(conflict_name=conflict_name):
                # Earlier asset(s) missing locally, a later same-name asset conflicts remotely.
                payload = {'id': 42, 'assets': [{'name': name} for name in present_names]}
                files = {name: local_bytes[name] for name in present_names}
                files[conflict_name] = b'conflicting-remote-bytes'
                proc, curl_log = self._run_fixture(payload, existing_files=files)
                self.assertNotEqual(proc.returncode, 0, proc.stdout)
                self.assertIn(f'Existing attachment differs: {conflict_name}', proc.stderr)
                self.assertEqual(self._uploaded_names(curl_log), [], curl_log)

    def test_all_existing_matching_attachments_upload_nothing(self):
        files = {
            'PureBrowser-v0.27.0-migration.apk': b'apk-bytes',
            'update.json': b'{"releaseNotes":"notes"}',
            'MIGRATION-SHA256SUMS': b'sum  file\n',
        }
        payload = {'id': 42, 'assets': [{'name': name} for name in files]}
        proc, curl_log = self._run_fixture(payload, existing_files=files)
        self.assertEqual(proc.returncode, 0, proc.stderr or proc.stdout)
        self.assertEqual(self._uploaded_names(curl_log), [], curl_log)
        for name in files:
            self.assertIn(f'verified {name} (already uploaded)', proc.stdout)

    def test_only_missing_attachments_are_uploaded(self):
        files = {'update.json': b'{"releaseNotes":"notes"}'}
        payload = {'id': 42, 'assets': [{'name': 'update.json'}]}
        proc, curl_log = self._run_fixture(payload, existing_files=files)
        self.assertEqual(proc.returncode, 0, proc.stderr or proc.stdout)
        self.assertEqual(self._uploaded_names(curl_log), [
            'PureBrowser-v0.27.0-migration.apk', 'MIGRATION-SHA256SUMS'
        ], curl_log)


if __name__ == '__main__':
    unittest.main()
