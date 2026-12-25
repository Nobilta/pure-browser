"""Match the APK's versioned Rust notices to the locked Android runtime graph."""
import json
from pathlib import Path
import re
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


def cargo(command, *options):
    return subprocess.check_output(
        ['cargo', command, '--locked', '--manifest-path', 'rust/Cargo.toml', *options],
        cwd=ROOT, encoding='utf-8',
    )


class RuntimeNoticesTest(unittest.TestCase):
    def test_android_dependencies_have_matching_notices(self):
        workspace = json.loads(cargo('metadata', '--no-deps', '--format-version', '1'))
        local = {(p['name'], p['version']) for p in workspace['packages']}
        runtime = set()
        for target in ('aarch64-linux-android', 'x86_64-linux-android'):
            tree = cargo('tree', '-p', 'browser_native', '--target', target,
                         '-e', 'normal,no-proc-macro', '--prefix', 'none')
            runtime.update(re.findall(r'^(\S+) v(\S+)', tree, re.MULTILINE))
        notice = (ROOT / 'app/src/main/assets/runtime-NOTICE.txt').read_text(encoding='utf-8')
        listed = set(re.findall(r'^([\w-]+) (\d+\.\d+\.\d+\S*)$', notice, re.MULTILINE))
        self.assertSetEqual(runtime - local, listed)
