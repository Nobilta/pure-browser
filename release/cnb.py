#!/usr/bin/env python3
"""Prepare CNB release materials and perform read-only checks; never upload or publish."""
from __future__ import annotations

import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
import subprocess
import urllib.error
import urllib.request
from urllib.parse import urlsplit

from prepare import ROOT, prepare, verify_prepared
from source import require_source

REPO = 'pure-browser/pure-browser-release'
WEB = 'https://cnb.cool/' + REPO
API = 'https://api.cnb.cool/' + REPO
RELEASES = WEB + '/-/releases'
LATEST = RELEASES + '/download/update-channel/latest.json'
MAX_METADATA = 128 * 1024


class PublicRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, url):
        parsed = urlsplit(url)
        if (parsed.scheme != 'https' or parsed.hostname not in {'cnb.cool', 'asset.cnb.cool'} or
                parsed.username is not None or parsed.port not in {None, 443}):
            raise ValueError('Unexpected CNB download redirect')
        return super().redirect_request(request, fp, code, msg, headers, url)


class NoRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        raise ValueError('Authenticated API must not redirect')


def public_open(url):
    return urllib.request.build_opener(PublicRedirects()).open(
        urllib.request.Request(url, headers={'User-Agent': 'PureBrowser-Release-Check'}), timeout=15)


def small_body(response):
    data = response.read(MAX_METADATA + 1)
    if len(data) > MAX_METADATA:
        raise ValueError('Release metadata exceeds the client limit')
    return data


def api_json(path, token):
    # Only fixed CNB API paths are supplied by this module; credentials stay in the header.
    request = urllib.request.Request('https://api.cnb.cool/' + path,
                                     headers={'Authorization': 'Bearer ' + token,
                                              'Accept': 'application/vnd.cnb.api+json'})
    with urllib.request.build_opener(NoRedirects()).open(request, timeout=15) as response:
        data = json.loads(small_body(response))
    if not isinstance(data, dict):
        raise ValueError('Unexpected CNB API response')
    return data


def manifest(info, notes):
    return dict(schemaVersion=1, packageName='com.purebrowser', versionName=info['versionName'],
                versionCode=info['versionCode'], minSdk=info['minSdk'], abi=info['abi'],
                name=Path(info['apk']).name, size=info['size'], sha256=info['sha256'], notes=notes)


def prepare_cnb(apk, output, notes_file=None):
    require_source(apk)
    info = prepare(apk, output, notes_file)
    notes = Path(info['releaseNotes']).read_text(encoding='utf-8')
    data = manifest(info, notes)
    folder = output / 'cnb'
    folder.mkdir(parents=True, exist_ok=True)
    encoded = (json.dumps(data, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    if len(encoded) > MAX_METADATA:
        raise ValueError('CNB manifest exceeds the client limit')
    (folder / 'latest.json').write_bytes(encoded)
    (folder / 'README.md').write_text('''# Pure Browser Releases

此仓库仅分发 Pure Browser 安装包和校验文件；源码、问题反馈与开发协作均在 GitHub。
This repository distributes release APKs and checksums. Source code and issue tracking are on GitHub.

- [CNB releases](https://cnb.cool/pure-browser/pure-browser-release/-/releases)
- [GitHub releases / 备用下载](https://github.com/Nobilta/pure-browser/releases)
- [Source code / 源码](https://github.com/Nobilta/pure-browser)
- [Issues / 问题反馈](https://github.com/Nobilta/pure-browser/issues)

下载具体稳定版本的 `PureBrowser-v版本-release.apk`，用同版本 `SHA256SUMS` 校验。
CNB 与 GitHub 提供相同的正式 APK。旧版用户请先查看[迁移指南](https://github.com/Nobilta/pure-browser/releases/tag/v0.27.0)。
Download the APK from a stable version and verify it against that version's SHA256SUMS.
Both platforms distribute identical APKs. For older installations, see the [migration guide](https://github.com/Nobilta/pure-browser/releases/tag/v0.27.0).
''', encoding='utf-8')
    version_assets = [apk, output / 'SHA256SUMS']
    plan = {
        'repository': WEB, 'sourceRepository': 'https://github.com/Nobilta/pure-browser',
        'remoteWritesPerformed': False,
        'release': {'tag_name': info['tag'], 'name': 'Pure Browser ' + info['tag'],
                    'body': notes, 'draft': True, 'prerelease': False, 'make_latest': 'true'},
        'versionAssets': [{'file': str(p.resolve()), 'name': p.name, 'size': p.stat().st_size,
                           'sha256': hashlib.sha256(p.read_bytes()).hexdigest(), 'overwrite': False}
                          for p in version_assets],
        'channel': {'tag_name': 'update-channel', 'name': 'Update channel',
                    'prerelease': True, 'make_latest': 'false',
                    'file': str((folder / 'latest.json').resolve()), 'overwrite': True, 'url': LATEST},
        'uploadProtocol': {'create': API + '/-/releases',
                           'authorize': API + '/-/releases/{release_id}/asset-upload-url',
                           'steps': ['POST asset_name, size, overwrite; choose permanent retention',
                                     'PUT file bytes to returned upload_url (no API bearer header)',
                                     'POST to returned verify_url to confirm the upload',
                                     'Confirm expired_at is empty and anonymously verify each attachment']},
        'order': ['Initialize README-only public repository and select its commit',
                  'Publish the verified GitHub bridge and ordinary release',
                  'Create CNB version draft; upload APK and SHA256SUMS without overwrite',
                  'Publish CNB version; verify anonymous APK bytes and checksums',
                  'Create or update update-channel/latest.json LAST; keep channel non-latest',
                  'Run verify-public from mainland and overseas networks'],
    }
    (folder / 'upload-plan.json').write_text(json.dumps(plan, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    return folder


def readiness(token=None):
    report = {'repository': WEB, 'remoteWritesPerformed': False}
    refs = subprocess.run(['git', '-c', 'credential.helper=', 'ls-remote', WEB],
                          env={**os.environ, 'GIT_TERMINAL_PROMPT': '0'}, capture_output=True, text=True, timeout=30)
    report['anonymousGitReadable'] = refs.returncode == 0
    report['hasRefs'] = bool(refs.stdout.strip()) if refs.returncode == 0 else None
    try:
        with public_open(LATEST) as response:
            data = json.loads(small_body(response))
        report['manifest'] = {'httpStatus': 200, 'versionName': data.get('versionName')}
    except urllib.error.HTTPError as error:
        report['manifest'] = {'httpStatus': error.code}
        error.close()
    except (OSError, ValueError):
        report['manifest'] = {'error': 'Cannot read a valid public manifest'}
    report['tokenPermissions'] = {'checked': False}
    if token:
        # Token never enters a URL, subprocess argument, generated file or error message.
        try:
            details = api_json('user/token/introspect', token)
            scopes = set(details.get('scopes', []))
            report['tokenPermissions'] = {'checked': True, 'releaseWrite': 'repo-release:rw' in scopes,
                                          'codeWrite': 'repo-code:rw' in scopes,
                                          'resource': details.get('resource')}
        except urllib.error.HTTPError as error:
            report['tokenPermissions'] = {'checked': True, 'httpStatus': error.code}
            error.close()
            return report
        except (OSError, ValueError) as error:
            report['tokenPermissions'] = {'checked': False, 'error': type(error).__name__}
            return report
        for name, scope, path, fields in (
            ('repositoryInfo', 'repo-basic-info:r', REPO, ('path', 'access', 'freeze', 'visibility_level')),
            ('storageQuota', 'group-resource:r', REPO.split('/')[0] + '/-/charge/quota', ('object_in_byte',)),
            ('storageUsage', 'group-resource:r', REPO.split('/')[0] + '/-/charge/volume', ('object_in_byte',)),
        ):
            if scope not in scopes:
                report[name] = {'checked': False, 'requiredScope': scope}
                continue
            try:
                data = api_json(path, token)
                report[name] = {'checked': True, **{field: data[field] for field in fields if field in data}}
            except urllib.error.HTTPError as error:
                report[name] = {'checked': True, 'httpStatus': error.code}
                error.close()
            except (OSError, ValueError) as error:
                report[name] = {'checked': False, 'error': type(error).__name__}
    return report


def verify_public(output):
    info = json.loads((output / 'package-info.json').read_text(encoding='utf-8'))
    verify_prepared(Path(info['apk']), output, require_notes_body=True)
    notes = Path(info['releaseNotes']).read_text(encoding='utf-8')
    expected = manifest(info, notes)
    with public_open(LATEST) as response:
        if json.loads(small_body(response)) != expected:
            raise ValueError('Public channel does not match this prepared release')
    for name, expected_hash, size in (
        (Path(info['apk']).name, info['sha256'], info['size']),
        ('SHA256SUMS', hashlib.sha256((output / 'SHA256SUMS').read_bytes()).hexdigest(),
         (output / 'SHA256SUMS').stat().st_size),
    ):
        digest = hashlib.sha256()
        total = 0
        with public_open(RELEASES + '/download/' + info['tag'] + '/' + name) as response:
            while block := response.read(64 * 1024):
                total += len(block)
                if total > size:
                    raise ValueError('Public attachment is larger than the prepared file')
                digest.update(block)
        if total != size or digest.hexdigest() != expected_hash:
            raise ValueError('Public attachment differs: ' + name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['prepare', 'check', 'verify-public'])
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--output', type=Path, default=ROOT / 'outputs/release')
    parser.add_argument('--release-notes', type=Path,
                        help='public change list without a version heading; required for prepare')
    parser.add_argument('--token-prompt', action='store_true', help='read a CNB token without echo for read-only introspection')
    args = parser.parse_args()
    try:
        if args.action == 'prepare':
            if args.apk is None:
                parser.error('prepare requires --apk')
            if args.release_notes is None:
                parser.error('prepare requires --release-notes')
            print(prepare_cnb(args.apk.resolve(), args.output.resolve(), args.release_notes))
        elif args.action == 'check':
            token = getpass.getpass('CNB token: ') if args.token_prompt else os.environ.get('CNB_TOKEN')
            report = readiness(token)
            args.output.mkdir(parents=True, exist_ok=True)
            (args.output / 'cnb-readiness.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
            print(json.dumps(report, ensure_ascii=False, indent=2))
        else:
            verify_public(args.output.resolve())
            print('Anonymous channel, APK and checksums match the prepared release')
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        # HTTP failures may contain signed CDN URLs; do not echo request objects or response bodies.
        reason = type(error).__name__
        if isinstance(error, urllib.error.HTTPError):
            reason += f' (HTTP {error.code})'
        elif isinstance(error, subprocess.CalledProcessError):
            reason += f' (exit {error.returncode})'
        parser.exit(1, f'CNB {args.action} failed: {reason}\n')


if __name__ == '__main__':
    main()
