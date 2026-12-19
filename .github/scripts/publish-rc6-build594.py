"""Publish the tested rc.6 refresh while keeping the 579, 580 and 593 installers and source tag."""
import hashlib
import json
import os
from pathlib import Path
import subprocess as sp
import sys
import time

REPO = 'Forever-Yf/Deepseek-Harness-Local-Android'
TAG = 'v1.7.0-rc.6'
RELEASE = f'repos/{REPO}/releases/488889147'
URL = f'https://github.com/{REPO}'
BASE = f'dsh-android-{TAG}-build594-arm64-v8a-release'
ORIGINAL = {
    'update-index.json': (906142323, 'e62b58eeb8a18ada731a06f5ece85f54fe502d923c4eeac938a8e7495e301171'),
    'update-index.json.sig': (906142407, '8a667c061e63c3063dabfff2f8b21b5cc51030e52391c8f10afaeaf9e1d3d640'),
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
    if (latest['versionCode'], latest['versionName'], latest['tag']) != (594, TAG[1:], TAG):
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
    previous = f'dsh-android-{TAG}-build593-arm64-v8a-release.apk'
    if assets[previous]['digest'] != 'sha256:96938641e14f33187a1fd0607b71b227d303e7539f1ef14fa77f23289026367b':
        raise RuntimeError('Unexpected build 593 APK')
    marker = '<!-- rc6-build594 -->'
    if marker in body:
        if (all(assets[name]['digest'] == 'sha256:' + sha for name, sha in files.items())
                and all(assets[name.replace('index.', 'index-build593.')]['id'] == value[0]
                        and assets[name]['state'] == 'uploaded' for name, value in ORIGINAL.items())):
            return
        raise RuntimeError('Build 594 is already listed with other artifacts')
    pending_suffix = 'index-build594-' + os.environ['GITHUB_RUN_ATTEMPT'] + '.'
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
    current, live = snapshot()
    if current != body:
        raise RuntimeError('Release notes changed while staging')
    for name, (asset_id, sha) in ORIGINAL.items():
        if (live[name]['id'], live[name]['digest']) != (asset_id, 'sha256:' + sha):
            raise RuntimeError('Live index changed while staging')
        if name.replace('index.', 'index-build593.') in live:
            raise RuntimeError('Refusing to replace a historical index')
    if api(f'repos/{REPO}/git/ref/tags/{TAG}')['object']['sha'] != '81b78ac3732f9e6266e1bcd7c1777f03b90f6db6':
        raise RuntimeError('Tag changed since preflight')
    if api(f'repos/{REPO}/git/ref/heads/main')['object']['sha'] != os.environ['SOURCE']:
        raise RuntimeError('Main changed since preflight')
    notes = f"""## DSH Mobile 1.7.0-rc.6 · 构建 594

[下载 ARM64 完整签名包]({URL}/releases/download/{TAG}/{BASE}.apk) · [构建 594 源码]({URL}/tree/{os.environ['SOURCE']}) · [覆盖升级和备份恢复测试]({URL}/actions/runs/{os.environ['TEST_RUN']})

使用本仓库构建 593 的用户可以直接覆盖安装。请先备份重要数据，保留原始 ZIP。版本名仍为 `1.7.0-rc.6`，请认准文件名中的 `build594`。

- 导入备份前检查会话日志格式。备份中含有不兼容的未压缩 `session.v4.jsonl` 时，会在写入数据前中止导入，避免重启后工作区无法加载。
- 如遇格式提示，请保留原包，不要直接修改文件后缀。此次更新不会自动修复之前导入的不兼容日志。
- 已在 Android 15 x86_64 模拟器上验证 593 → 594 覆盖升级、备份恢复和工作区合并。ARM64 完整包沿用原签名和构建 593 的内置运行时。

原始标签及 GitHub 自动生成的源码包仍对应构建 579。构建 594 的源码见上方链接。

完整包 SHA-256 为 `{files[BASE + '.apk']}`。

<details>
<summary>历史构建 593、580、579 及发布记录</summary>

{body}

</details>
{marker}"""
    undo = []
    try:
        for name, (old_id, _) in ORIGINAL.items():
            rename(old_id, name.replace('index.', 'index-build593.'))
            undo.append((old_id, name))
            rename(staged[name], name)
            undo.append((staged[name], name.replace('index.', pending_suffix)))
        _, live = snapshot()
        for name, (old_id, old_sha) in ORIGINAL.items():
            old = live[name.replace('index.', 'index-build593.')]
            if (old['id'], old['digest']) != (old_id, 'sha256:' + old_sha):
                raise RuntimeError('Historical index verification failed')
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
    final_body, final_assets = snapshot()
    if marker not in final_body:
        raise RuntimeError('Release notes not updated')
    for name, item in assets.items():
        if name not in ORIGINAL and final_assets[name]['id'] != item['id']:
            raise RuntimeError('Existing release asset changed')
    print(f"Published {BASE}.apk with SHA-256 {files[BASE + '.apk']}")


if __name__ == '__main__':
    main()
