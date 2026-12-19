"""Publish the tested rc.6 refresh while keeping the 579 and 580 installers and source tag."""
import hashlib
import json
import os
from pathlib import Path
import subprocess as sp
import time

REPO = 'Forever-Yf/Deepseek-Harness-Local-Android'
TAG = 'v1.7.0-rc.6'
RELEASE = f'repos/{REPO}/releases/488889147'
URL = f'https://github.com/{REPO}'
BASE = f'dsh-android-{TAG}-build593-arm64-v8a-release'
ORIGINAL = {
    'update-index.json': (905165108, '3291f47d02ed6d6c4c2d992a9a19024827af12936814c0dac15c124fd6ce574e'),
    'update-index.json.sig': (905165204, '17470205f3ad14a67119416342fd858bbebf88d3901c3c5040b2690abe00d08b'),
}


def api(route, *args):
    return json.loads(sp.check_output(['gh', 'api', route, *args]))


def snapshot():
    release = api(RELEASE)
    if release['tag_name'] != TAG or release.get('immutable', False) or not release['prerelease']:
        raise RuntimeError('Unexpected target release')
    return release['body'], {a['name']: a for a in release['assets']}


def digest(path):
    with path.open('rb') as stream:
        return 'sha256:' + hashlib.file_digest(stream, 'sha256').hexdigest()


def upload(path, name):
    expected = digest(path)
    _, assets = snapshot()
    if name not in assets:
        local = path.with_name(name)
        if local != path:
            local.write_bytes(path.read_bytes())
        sp.run(['gh', 'release', 'upload', TAG, str(local), '--repo', REPO], check=True)
    for _ in range(5):
        asset = snapshot()[1].get(name)
        if asset and asset['state'] == 'uploaded' and asset['digest'] == expected:
            return asset['id']
        time.sleep(2)
    raise RuntimeError(f'Could not confirm uploaded digest of {name}')


def rename(asset_id, name):
    endpoint = f'repos/{REPO}/releases/assets/{asset_id}'
    try:
        result = api(endpoint, '-X', 'PATCH', '-f', f'name={name}')
    except sp.CalledProcessError:
        # A timeout can happen after GitHub has committed the rename.
        result = api(endpoint)
    if result['id'] != asset_id or result['name'] != name:
        raise RuntimeError(f'Unexpected asset name for {asset_id}')


def main():
    if os.environ['GITHUB_REPOSITORY'] != REPO or os.environ['TAG'] != TAG:
        raise RuntimeError('Wrong repository or tag')
    manifest = json.loads(Path('release/update-index.json').read_text())
    latest = manifest['latest']
    if (latest['versionCode'], latest['versionName'], latest['tag']) != (593, TAG[1:], TAG):
        raise RuntimeError('Unexpected version')
    files = {x['name']: x['sha256'] for x in manifest['assets']}
    if set(files) != {BASE + '.apk'} or len(manifest['assets']) != 1:
        raise RuntimeError('Unexpected installer set')
    package = manifest['assets'][0]
    if (package['abi'], package['variant'], package['package']) != ('arm64-v8a', 'release', 'full'):
        raise RuntimeError('Incorrect ABI, build or package type')
    if latest['channel'] != 'stable' or package['runtimeSha256'] != '12e44bce58d4d50f9164354a4d52941cfc485562c6ff3628db4d7c689f498a10':
        raise RuntimeError('Channel or runtime mismatch')
    body, assets = snapshot()
    marker = '<!-- rc6-build593 -->'
    if marker in body:
        if all(assets[name]['digest'] == 'sha256:' + sha for name, sha in files.items()):
            return
        raise RuntimeError('Build 593 is already listed with other artifacts')
    pending_suffix = 'index-build593-' + os.environ['GITHUB_RUN_ATTEMPT'] + '.'
    for name, (asset_id, sha) in ORIGINAL.items():
        if assets[name]['id'] != asset_id or assets[name]['digest'] != 'sha256:' + sha:
            raise RuntimeError('Old index changed since preflight')
    for name, sha in files.items():
        path = Path('apk') / name
        if digest(path) != 'sha256:' + sha:
            raise RuntimeError('APK differs from signed index')
        upload(path, name)
    # Stage and verify both objects before changing either live name. No deletions.
    staged = {}
    for name in ORIGINAL:
        pending = name.replace('index.', pending_suffix)
        staged[name] = upload(Path('release') / name, pending)
    if snapshot()[0] != body:
        raise RuntimeError('Release notes changed while staging')
    if api(f'repos/{REPO}/git/ref/heads/main')['object']['sha'] != os.environ['SOURCE']:
        raise RuntimeError('Main changed since preflight')
    notes = Path('docs/releases/v1.7.0-rc.6-build593.md').read_text().rstrip()
    notes += f"\n\n完整包 SHA-256 为 `{files[BASE + '.apk']}`。\n\n"
    notes += f'<details>\n<summary>历史构建 580、579 及发布记录</summary>\n\n{body}\n\n</details>\n{marker}'
    undo = []
    try:
        for name, (old_id, _) in ORIGINAL.items():
            rename(old_id, name.replace('index.', 'index-build580.'))
            undo.append((old_id, name))
            rename(staged[name], name)
            undo.append((staged[name], name.replace('index.', pending_suffix)))
        _, live = snapshot()
        for name in ORIGINAL:
            if live[name]['digest'] != digest(Path('release') / name):
                raise RuntimeError('Live index verification failed')
        if snapshot()[0] != body:
            raise RuntimeError('Release notes changed during promotion')
        try:
            api(RELEASE, '-X', 'PATCH', '-f', 'body=' + notes)
        except sp.CalledProcessError:
            if marker not in snapshot()[0]:
                raise
    except Exception:
        for asset_id, name in reversed(undo):
            try:
                rename(asset_id, name)
            except Exception as error:
                print(f'Unable to restore {asset_id} to {name}: {error}', file=sys.stderr)
        raise
    if marker not in snapshot()[0]:
        raise RuntimeError('Release notes not updated')


if __name__ == '__main__':
    main()
