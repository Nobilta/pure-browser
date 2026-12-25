"""Shared Android SDK lookups for builds, releases and device validation.

Every host platform installs the same tools under different file names and directory layouts:
Windows adds .exe/.bat suffixes, and the command-line tools live in a versioned directory. The
callers only want "the newest d8" or "adb", so the search order lives here once.
"""
import os
import re
import shutil
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SEARCH_DIRS = ('platform-tools', 'emulator', 'build-tools/*', 'cmdline-tools/*/bin', 'tools/bin')


def suffixes_for(windows=None):
    is_win = (os.name == 'nt') if windows is None else bool(windows)
    return ('.exe', '.bat', '') if is_win else ('', '.exe', '.bat')


def unescape_property(value):
    """local.properties is a Java properties file: a Windows path arrives as C\\:\\\\Users\\\\me."""
    return re.sub(r'\\(.)', r'\1', value)


def sdk_root(required=True):
    sdk = os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME') or ''
    properties = ROOT / 'local.properties'
    if properties.is_file():
        for line in properties.read_text(encoding='utf-8').splitlines():
            if line.startswith('sdk.dir='):
                configured = unescape_property(line.partition('=')[2].strip())
                if Path(configured).is_dir():
                    sdk = configured
    if not sdk:
        local = os.environ.get('LOCALAPPDATA')
        if local:
            sdk = str(Path(local) / 'Android/Sdk')
    if not sdk or not Path(sdk).is_dir():
        if required:
            raise SystemExit('Android SDK not found: set sdk.dir in local.properties or ANDROID_SDK_ROOT')
        return None
    return Path(sdk)


def find_tool(name, patterns=SEARCH_DIRS, windows=None):
    """Return the newest matching SDK executable, then try PATH."""
    sdk = sdk_root(required=False)
    suffixes = suffixes_for(windows)
    if sdk:
        for pattern in patterns:
            def version(directory):
                name = directory.parent.name if directory.name == 'bin' else directory.name
                return name == 'latest', tuple(map(int, re.findall(r'\d+', name)))
            directories = sorted(sdk.glob(pattern), key=version, reverse=True)
            for directory in directories:
                for suffix in suffixes:
                    candidate = directory / (name + suffix)
                    # A file without the executable bit cannot be run; keep looking and let PATH answer.
                    if candidate.is_file() and os.access(candidate, os.X_OK):
                        return candidate
    found = shutil.which(name)
    return Path(found) if found else None


def newest(directory_pattern, file_name, windows=None):
    version = lambda path: tuple(map(int, re.findall(r'\d+', path.parent.name)))
    suffixes = suffixes_for(windows)
    matches = []
    for rank, suffix in enumerate(suffixes):
        for candidate in sdk_root().glob(f'{directory_pattern}/{file_name}{suffix}'):
            matches.append((candidate, len(suffixes) - rank))
    # Higher suffix priority sorts later so callers taking [-1] get the preferred launcher for the newest version.
    matches.sort(key=lambda item: (version(item[0]), item[1]))
    return [item[0] for item in matches]


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('tool')
    args = parser.parse_args()
    tool = find_tool(args.tool)
    if tool is None:
        parser.error('Android SDK tool not found: ' + args.tool)
    print(tool)
