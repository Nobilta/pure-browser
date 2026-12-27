"""Host checks for the FTP fixture, startup benchmark, encodings and shell scripts."""
import ast
import importlib.util
import os
from pathlib import Path
import re
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]


def load_script(relative):
    spec = importlib.util.spec_from_file_location(Path(relative).stem.replace('-', '_'), ROOT / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def free_port():
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        return probe.getsockname()[1]


class FtpFixtureTests(unittest.TestCase):
    def setUp(self):
        self.fixture = load_script('validation/fixtures/ftp-hls-server.py')
        self.original_payload = self.fixture.payload
        self.data = bytes(range(10))
        self.fixture.payload = lambda name, size=None: self.data
        self.files = {'/pub/pure-ftp.bin': len(self.data)}
        self.control_peer = None
        self.reader = None
        self.writer = None

    def tearDown(self):
        self.fixture.payload = self.original_payload
        for item in (self.reader, self.writer, self.control_peer):
            if item is not None:
                try:
                    item.close()
                except OSError:
                    pass

    def start_session(self, port):
        local, self.control_peer = socket.socketpair()
        self.session = self.fixture.FtpSession(local, self.files, port)
        self.session.start()
        self.reader = self.control_peer.makefile('rb')
        self.writer = self.control_peer.makefile('wb')
        self.assertEqual(self.read().split(' ', 1)[0], '220')

    def read(self):
        line = self.reader.readline()
        assert line, 'control connection closed'
        return line.decode('utf-8', 'replace').strip()

    def send(self, command):
        self.writer.write((command + '\r\n').encode('utf-8'))
        self.writer.flush()

    def command(self, line):
        self.send(line)
        return self.read()

    def passive_port(self):
        reply = self.command('PASV')
        self.assertTrue(reply.startswith('227 '), reply)
        inside = reply[reply.index('(') + 1:reply.index(')')]
        numbers = [int(item) for item in inside.split(',')]
        return numbers[4] * 256 + numbers[5]

    def download(self):
        reply = self.command('RETR /pub/pure-ftp.bin')
        self.assertTrue(reply.startswith('150 '), reply)
        port = self._last_port
        chunks = []
        with socket.create_connection(('127.0.0.1', port), timeout=3) as data:
            while True:
                chunk = data.recv(65536)
                if not chunk:
                    break
                chunks.append(chunk)
        self.assertEqual(self.read().split(' ', 1)[0], '226')
        return b''.join(chunks)

    def begin_passive(self):
        self._last_port = self.passive_port()

    def test_rest_offset_applies_to_retr_and_resets_between_transfers(self):
        self.start_session(free_port())
        self.begin_passive()
        self.assertEqual(self.command('REST 4'), '350 restarting at 4')
        self.assertEqual(self.download(), self.data[4:])
        # The next transfer starts at the beginning again.
        self.begin_passive()
        self.assertEqual(self.download(), self.data)
        # Restart from zero is explicitly the whole entity.
        self.begin_passive()
        self.assertEqual(self.command('REST 0'), '350 restarting at 0')
        self.assertEqual(self.download(), self.data)
        # An offset at the end yields no bytes but still completes.
        self.begin_passive()
        self.assertEqual(self.command('REST 10'), '350 restarting at 10')
        self.assertEqual(self.download(), b'')

    def test_failed_transfer_and_disconnect_reset_offset_and_release_passive(self):
        port = free_port()
        self.start_session(port)
        self.begin_passive()
        self.assertEqual(self.command('REST 3'), '350 restarting at 3')
        self.send('RETR /pub/missing.bin')
        self.assertEqual(self.read().split(' ', 1)[0], '550')
        # The offset was consumed by the failed RETR, and its passive listener is gone.
        self.begin_passive()
        self.assertEqual(self._last_port, port)
        self.assertEqual(self.download(), self.data)
        # A client that disconnects mid-command still releases its listener on session end.
        self.begin_passive()
        self.send('REST 2')
        self.assertEqual(self.read().split(' ', 1)[0], '350')
        for item in (self.reader, self.writer, self.control_peer):
            item.close()
        self.reader = self.writer = self.control_peer = None
        self.session.join(3)
        self.assertFalse(self.session.is_alive())
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind(('127.0.0.1', port))

    def test_quit_closes_passive_listener_and_port_is_reusable_immediately(self):
        port = free_port()
        self.start_session(port)
        self.begin_passive()
        self.assertEqual(self._last_port, port)
        self.assertEqual(self.command('QUIT'), '221 bye')
        self.session.join(3)
        self.assertFalse(self.session.is_alive())
        for item in (self.reader, self.writer, self.control_peer):
            item.close()
        self.reader = self.writer = self.control_peer = None
        # No lingering listener: another session can bind the same fixed passive port now.
        self.start_session(port)
        self.assertEqual(self.passive_port(), port)
        self.begin_passive()
        self.assertEqual(self.command('REST 6'), '350 restarting at 6')
        self.assertEqual(self.download(), self.data[6:])
        self.assertTrue(self.command('PASV').startswith('227 '))


class StartupBenchmarkTests(unittest.TestCase):
    def setUp(self):
        self.module = load_script('validation/benchmarks/benchmark-startup.py')

    def test_displayed_from_log_formats(self):
        release = 'I ActivityTaskManager: Displayed com.purebrowser/.MainActivity for user 0: +1s210ms'
        subsecond = 'Displayed com.purebrowser/.MainActivity for user 0: +450ms'
        debug_full = 'Displayed com.purebrowser.debug/com.purebrowser.MainActivity for user 0: +1s210ms'
        self.assertEqual(self.module.displayed_from_log(release, 'com.purebrowser'), 1210)
        self.assertEqual(self.module.displayed_from_log(subsecond, 'com.purebrowser'), 450)
        self.assertEqual(self.module.displayed_from_log(debug_full, 'com.purebrowser.debug'), 1210)

    def test_displayed_from_log_rejects_other_packages_and_activities(self):
        raw = '\n'.join([
            'Displayed com.purebrowser/.OtherActivity for user 0: +1s210ms',
            'Displayed com.other/.MainActivity for user 0: +1s210ms',
            'Displayed com.purebrowser.extra/.MainActivity for user 0: +999ms',
            'Displayed com.purebrowser.debug/com.purebrowser.MainActivity for user 0: +777ms',
        ])
        self.assertIsNone(self.module.displayed_from_log(raw, 'com.purebrowser'))
        self.assertEqual(self.module.displayed_from_log(raw, 'com.purebrowser.debug'), 777)

    def test_missing_display_is_reported_separately_not_zero(self):
        self.assertIsNone(self.module.displayed_from_log('no Displayed line', 'com.purebrowser'))
        self.assertIsNone(self.module.parse_displayed_duration(''))
        self.assertEqual(self.module.parse_displayed_duration('1m2s3ms'), 62003)
        self.assertEqual(self.module.parse_displayed_duration('2ms'), 2)


class RegressionEncodingTests(unittest.TestCase):
    def test_text_io_calls_name_utf8(self):
        missing = []
        for folder in ('validation/regressions', 'validation/tools', 'validation/benchmarks'):
            for path in sorted((ROOT / folder).glob('*.py')):
                source = path.read_text(encoding='utf-8')
                tree = ast.parse(source)
                for node in ast.walk(tree):
                    if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) \
                            and node.func.attr in ('read_text', 'write_text'):
                        if not any(keyword.arg == 'encoding' for keyword in node.keywords):
                            missing.append((f'{folder}/{path.name}', node.lineno))
                    if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) \
                            and node.func.attr in ('run', 'check_output', 'Popen', 'call', 'check_call'):
                        keywords = {keyword.arg: keyword for keyword in node.keywords}
                        text = 'text' in keywords and isinstance(keywords['text'].value, ast.Constant) \
                            and keywords['text'].value.value is True
                        if (text or 'universal_newlines' in keywords) and 'encoding' not in keywords:
                            missing.append((f'{folder}/{path.name}', node.lineno))
        self.assertEqual(missing, [])

    def test_harness_utf8_policy_entry_handles_chinese_under_c_locale(self):
        with tempfile.TemporaryDirectory(prefix='pure-测试-') as directory:
            probe = Path(directory) / '编码检查.py'
            probe.write_text(
                "import sys\n"
                "from pathlib import Path\n"
                f"sys.path.insert(0, {str(ROOT / 'validation' / 'tools')!r})\n"
                "from hostencoding import ensure_utf8\n"
                "ensure_utf8()\n"
                "assert sys.stdout.encoding.lower() in ('utf-8', 'utf8'), sys.stdout.encoding\n"
                "print('无痕与下载')\n",
                encoding='utf-8')
            env = {**os.environ, 'LC_ALL': 'C', 'PYTHONUTF8': '0'}
            env.pop('PYTHONIOENCODING', None)
            result = subprocess.run([sys.executable, str(probe)], cwd=directory, env=env,
                                    capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr.decode('utf-8', 'replace'))
            self.assertEqual(result.stdout, ('无痕与下载' + os.linesep).encode('utf-8'))

            # The localization entry must also read and compare Chinese resources under C locale.
            check = subprocess.run([sys.executable, str(ROOT / 'validation/check-localization.py')],
                                   cwd=directory, env=env, capture_output=True, timeout=30)
            self.assertEqual(check.returncode, 0, check.stderr.decode('utf-8', 'replace'))
            self.assertIn(b'PASS:', check.stdout)


class ShellScriptTests(unittest.TestCase):
    SCRIPTS = ('build-and-test.sh', 'rust/build.sh', 'release/publish.sh', 'release/sync-gitee.sh')

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.tmp = Path(self.directory.name)

    def write_exec(self, path, content):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content.encode('utf-8'))
        path.chmod(path.stat().st_mode | stat.S_IXUSR)
        return path

    def test_scripts_parse_and_help_and_usage_entries(self):
        for relative in self.SCRIPTS:
            with self.subTest(script=relative):
                result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), '-n', (ROOT / relative).as_posix()], capture_output=True,
                                        text=True, encoding='utf-8')
                self.assertEqual(result.returncode, 0, result.stderr)

        help_result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'build-and-test.sh').as_posix(), '--help'],
                                     capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.assertEqual(help_result.returncode, 0, help_result.stderr)
        self.assertIn('--quick', help_result.stdout)
        self.assertIn('--release', help_result.stdout)

        bad_mode = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'build-and-test.sh').as_posix(), 'unknown-mode'],
                                  capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.assertEqual(bad_mode.returncode, 1, bad_mode.stderr)

        install_guard = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'build-and-test.sh').as_posix(), '--quick'],
                                       env={**os.environ, 'INSTALL': '1'},
                                       capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.assertEqual(install_guard.returncode, 1)

    def test_publish_sh_strips_crlf_and_exports_utf8_to_python_children(self):
        sha = 'a' * 40
        bin_dir = self.tmp / 'bin'
        self.write_exec(bin_dir / 'git',
                        '#!/bin/bash\n'
                        'case "${1:-}" in\n'
                        f'  rev-parse) printf "{sha}\\r\\n" ;;\n'
                        '  ls-files) exit 0 ;;\n'
                        '  diff) exit 0 ;;\n'
                        '  *) exit 1 ;;\n'
                        'esac\n')
        gh_log = self.tmp / 'gh-create.log'
        gh = self.write_exec(self.tmp / 'gh',
                             '#!/bin/bash\n'
                             'if [[ "$1" == "api" ]]; then printf "' + sha + '\\r\\n"; exit 0; fi\n'
                             'if [[ "$1" == "release" && "$2" == "view" ]]; then printf "false\\r\\n"; exit 0; fi\n'
                             'if [[ "$1" == "release" && "$2" == "download" ]]; then exit 0; fi\n'
                             'if [[ "$1" == "release" && "$2" == "create" ]]; then\n'
                             f'  printf "%s\\n" "$@" > "{gh_log.as_posix()}"\n'
                             '  exit 0\n'
                             'fi\n'
                             'exit 1\n')
        env_log = self.tmp / 'python-env.log'
        python_shim = self.write_exec(self.tmp / 'python_shim',
                                      '#!/bin/bash\n'
                                      'printf "%s|%s\\n" "${PYTHONUTF8:-}" "${PYTHONIOENCODING:-}" >> "$ENV_LOG"\n'
                                      'if [[ "$1" == "-c" ]]; then printf "v1.1.0\\r\\n"; fi\n'
                                      'exit 0\n')

        env = {**os.environ, 'PATH': str(bin_dir) + os.pathsep + os.environ.get('PATH', ''),
               'GH': gh.as_posix(), 'PYTHON': python_shim.as_posix(), 'ENV_LOG': env_log.as_posix()}
        result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'release/publish.sh').as_posix(), '/tmp/signed.apk', '/tmp/notes.txt'],
                                env=env, capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        create_args = gh_log.read_text(encoding='utf-8').splitlines()
        self.assertIn('--target', create_args)
        target = create_args[create_args.index('--target') + 1]
        self.assertEqual(target, sha)
        env_lines = env_log.read_text(encoding='utf-8').splitlines()
        self.assertTrue(env_lines)
        self.assertEqual(set(env_lines), {'1|utf-8'})

    def test_sync_gitee_sh_strips_crlf_and_exports_utf8_to_python_children(self):
        curl_log = self.tmp / 'curl.log'
        curl = self.write_exec(self.tmp / 'bin' / 'curl',
                               '#!/bin/bash\n'
                               'set -eu\n'
                               'printf "%s\\n" "$*" >> "$CURL_LOG"\n'
                               'out=""; is_post=0; prev=""\n'
                               'for arg in "$@"; do\n'
                               '  [[ "$prev" == "-o" ]] && out="$arg"\n'
                               '  [[ "$prev" == "-X" && "$arg" == "POST" ]] && is_post=1\n'
                               '  prev="$arg"\n'
                               'done\n'
                               'if [[ -n "$out" && "$is_post" == "0" ]]; then\n'
                               '  printf \'%s\' \'{"id":42,"tag_name":"v0.27.0","prerelease":false,"assets":[]}\' > "$out"\n'
                               'fi\n'
                               'case " $* " in\n'
                               '  *" -w "*) if [[ "$is_post" == "1" ]]; then printf "201\\r\\n"; else printf "200\\r\\n"; fi ;;\n'
                               'esac\n')
        gh_log = self.tmp / 'gh-view.log'
        gh = self.write_exec(self.tmp / 'gh',
                             '#!/bin/bash\n'
                             'if [[ "$1" == "release" && "$2" == "view" ]]; then\n'
                             f'  printf "view\\n" >> "{gh_log.as_posix()}"; printf "false\\r\\n"; exit 0\n'
                             'fi\n'
                             'if [[ "$1" == "release" && "$2" == "download" ]]; then\n'
                             '  dir=""; prev=""\n'
                             '  for arg in "$@"; do [[ "$prev" == "--dir" ]] && dir="$arg"; prev="$arg"; done\n'
                             '  printf "apk-bytes" > "$dir/PureBrowser-v0.27.0-migration.apk"\n'
                             '  printf \'{"releaseNotes":"notes"}\' > "$dir/update.json"\n'
                             '  printf "sum file\\n" > "$dir/MIGRATION-SHA256SUMS"\n'
                             '  exit 0\n'
                             'fi\n'
                             'exit 1\n')
        real_python = Path(sys.executable).as_posix().replace("'", "'\\''")
        env_log = self.tmp / 'python-env.log'
        python_shim = self.write_exec(
            self.tmp / 'python_shim',
            '#!/bin/bash\n'
            'printf "%s|%s\\n" "${PYTHONUTF8:-}" "${PYTHONIOENCODING:-}" >> "$ENV_LOG"\n'
            'if [[ "${1:-}" == release/bridge.py ]]; then exit 0; fi\n'
            f"exec '{real_python}' \"$@\"\n")

        env = {**os.environ, 'PATH': str(self.tmp / 'bin') + os.pathsep + os.environ.get('PATH', ''),
               'GH': gh.as_posix(), 'PYTHON': python_shim.as_posix(), 'GITEE_TOKEN': 'offline-token',
               'ENV_LOG': env_log.as_posix(), 'CURL_LOG': curl_log.as_posix()}
        result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'release/sync-gitee.sh').as_posix(), '--bridge'],
                                env=env, capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(gh_log.exists(), 'release view result was not accepted after CR stripping')
        self.assertIn('Gitee release:', result.stdout)
        curl_entries = curl_log.read_text(encoding='utf-8').splitlines()
        uploads = [line for line in curl_entries if 'attach_files' in line]
        self.assertEqual(len(uploads), 3, uploads)
        env_lines = env_log.read_text(encoding='utf-8').splitlines()
        self.assertTrue(env_lines)
        self.assertEqual(set(env_lines), {'1|utf-8'})

    def test_rust_build_sh_strips_crlf_from_cygpath_toolchain_and_target_paths(self):
        catalog = (ROOT / 'gradle/libs.versions.toml').read_text(encoding='utf-8')
        android_api = re.search(r'^minSdk\s*=\s*"(\d+)"', catalog, re.M).group(1)
        ndk = self.tmp / 'ndk'
        linker_name = f'aarch64-linux-android{android_api}-clang'
        for host_tag in ('darwin-aarch64', 'darwin-x86_64', 'linux-x86_64', 'linux-aarch64'):
            tool_bin = ndk / 'toolchains/llvm/prebuilt' / host_tag / 'bin'
            self.write_exec(tool_bin / linker_name, '#!/bin/bash\nexit 0\n')
            self.write_exec(tool_bin / 'llvm-ar', '#!/bin/bash\nexit 0\n')
            self.write_exec(tool_bin / 'llvm-strip',
                            '#!/bin/bash\nprintf "%s\\n" "$*" >> "$STRIP_LOG"\n')

        bin_dir = self.tmp / 'bin'
        self.write_exec(bin_dir / 'cygpath',
                        '#!/bin/bash\nprintf "%s\\r\\n" "$2"\n')
        cargo_log = self.tmp / 'cargo.log'
        self.write_exec(bin_dir / 'cargo',
                        '#!/bin/bash\n'
                        'printf "%s|%s\\n" "$CARGO_TARGET_DIR" '
                        '"${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-}" >> "$CARGO_LOG"\n'
                        'mkdir -p "$CARGO_TARGET_DIR/aarch64-linux-android/release"\n'
                        'printf "elf-bytes" > "$CARGO_TARGET_DIR/aarch64-linux-android/release/libbrowser_native.so"\n')
        self.write_exec(bin_dir / 'rustup', '#!/bin/bash\nexit 0\n')

        strip_log = self.tmp / 'strip.log'
        jni_out = self.tmp / 'jni-output'
        env = {**os.environ, 'PATH': str(bin_dir) + os.pathsep + os.environ.get('PATH', ''),
               'ANDROID_NDK_HOME': ndk.as_posix(), 'CARGO_HOME': str(self.tmp / 'cargo-home'),
               'PURE_JNI_OUTPUT_ROOT': jni_out.as_posix(), 'CARGO_LOG': cargo_log.as_posix(), 'STRIP_LOG': strip_log.as_posix(),
               'TARGET': 'aarch64-linux-android', 'ABI': 'arm64-v8a'}
        result = subprocess.run([os.environ.get('PURE_BASH', 'bash'), (ROOT / 'rust/build.sh').as_posix()], cwd=str(ROOT),
                                env=env, capture_output=True, text=True, encoding='utf-8', timeout=60)
        self.assertEqual(result.returncode, 0, result.stderr)
        staged = jni_out / 'arm64-v8a/libbrowser_native.so'
        self.assertEqual(staged.read_bytes(), b'elf-bytes')
        cargo_entries = cargo_log.read_text(encoding='utf-8').splitlines()
        self.assertTrue(cargo_entries)
        self.assertNotIn('\r', ''.join(cargo_entries))
        strip_args = strip_log.read_text(encoding='utf-8').splitlines()
        self.assertTrue(strip_args)
        self.assertNotIn('\r', strip_args[-1])
        self.assertTrue(strip_args[-1].replace('\\', '/').endswith(staged.as_posix()))


if __name__ == '__main__':
    unittest.main()
