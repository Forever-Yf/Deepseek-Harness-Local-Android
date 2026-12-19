"""Run only in a newly-created, disposable Android 15 CI AVD. No device input or real user data."""
import importlib.util
import hashlib
import json
import os
from pathlib import Path
from shlex import quote as q
import re
import subprocess as sp
SCENARIO = os.environ['BACKUP_SCENARIO']
MERGE = SCENARIO in ('merge','live','rebuild')
import time
import xml.etree.ElementTree as ET
import zipfile

import seed593

PKG = 'app.dsh.mobile'
DATA = '/data/user/0/' + PKG
HOME = DATA + '/files/dsh-home'
EXT = '/storage/emulated/0'
WS = EXT + '/Download/DSH MOBILE/deepseek-harness/default-workspace'
EXTERNAL = EXT + '/Documents/dshdata'
PREF = DATA + '/shared_prefs/native_chat_ui.xml'
WORKFILE = WS + '/QA593/notes 593.txt'
NESTED = WS + '/QA593/nested/sample.bin'
WORKDATA = '工作区验证 593\n备份前的正文。\n'.encode()
BIN = bytes(range(256)) * 257
spec = importlib.util.spec_from_file_location('startup', 'scripts/test-android-startup.py')
startup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(startup)
adb = startup.adb

def shell(command, check=True):
    return adb('shell', command, check=check)

def exists(path):
    return shell(f'test -e {q(path)} && echo yes', False) == 'yes'

def read(path):
    return sp.run(['adb', 'exec-out', 'cat ' + q(path)], check=True, stdout=sp.PIPE, timeout=25).stdout

def write(path, data):
    shell('mkdir -p ' + q(path.rsplit('/', 1)[0]))
    sp.run(['adb', 'shell', '-T', 'cat > ' + q(path)], input=data, check=True, timeout=20)

def idle():
    shell('am force-stop ' + PKG)
    time.sleep(1)

def grant():
    shell('appops set ' + PKG + ' MANAGE_EXTERNAL_STORAGE allow')
    shell('pm grant ' + PKG + ' android.permission.POST_NOTIFICATIONS', False)

def nodes():
    time.sleep(0.8)
    for _ in range(3):
        xml = adb('exec-out', 'uiautomator', 'dump', '/dev/tty', check=False)
        if '<hierarchy' in xml and '</hierarchy>' in xml:
            tree = ET.fromstring(xml[xml.index('<hierarchy'):xml.index('</hierarchy>') + 12])
            return list(tree.iter('node'))
        time.sleep(1)
    return []

def rid(n):
    return n.get('resource-id','').split('/')[-1]

def label(n):
    return (n.get('text') or n.get('content-desc') or '').strip()

def screen(ns):
    return [(rid(n),label(n)[:65]) for n in ns if label(n) or rid(n) in ('rowImportData','rowExportData')][:26]

def hit(n):
    print('Tap', rid(n), label(n)[:42])
    startup.tap(n)

def find(ns, fn):
    return next((n for n in ns if n.get('enabled')=='true' and fn(n)), None)

def page(live=False):
    if not live: idle()
    s = shell('am start -W -n ' + PKG + '/.BackupActivity', False)
    ns = nodes()
    if find(ns, lambda n: rid(n)=='rowExportData') is None:
        print(s[:300], screen(ns))
        raise AssertionError('Native backup page was not reached')
    return ns

def export_zip():
    ns = page()
    hit(find(ns, lambda n: rid(n)=='rowExportData'))
    for attempt in range(5):
        ns = nodes()
        btn = find(ns, lambda n: label(n).lower() in ('save','保存') or rid(n)=='button1')
        if btn is not None:
            hit(btn)
            break
    else:
        raise AssertionError(('Save not found',screen(ns)))
    for _ in range(25):
        time.sleep(0.7)
        logs = adb('logcat','-d','-s','DataExport:I','*:S')
        if 'done: Summary' in logs:
            print(logs[-1300:])
            break
        if 'FAILED:' in logs:
            print(shell("logcat -d | grep -E 'avc: denied.*(dsh|sessions)' | tail -6",False))
            raise AssertionError(logs[-1000:])
    else:
        raise AssertionError(('ZIP creation timed out', screen(nodes()), logs[-600:]))
    paths = shell("find /storage/emulated/0/Download /storage/emulated/0/Documents -type f -name 'dsh-backup-*.zip' 2>/dev/null",False).splitlines()
    assert len(paths)==1, paths
    return paths[0]

def import_zip(path,live=False):
    ns = page(live)
    adb('logcat','-c')
    hit(find(ns, lambda n: rid(n)=='rowImportData'))
    filename = path.split('/')[-1]
    opened = False
    for attempt in range(9):
        ns = nodes()
        if opened and any(rid(n)=='rowImportData' or n.get('package')==PKG for n in ns):
            break
        if attempt == 0:
            print('Picker candidates',screen(ns)[:18])
        item = find(ns,lambda n: rid(n)!='preview_icon' and label(n).startswith(filename[:-4]))
        if item is None:
            item = find(ns,lambda n: rid(n)=='title' and label(n).startswith('dsh-backup-'))
        accept = find(ns,lambda n: label(n).lower() in ('open','打开','select','选择'))
        if opened and accept is not None:
            hit(accept)
            continue
        if item is not None:
            hit(item)
            opened=True
            continue
        downloads = find(ns,lambda n: label(n).lower() in ('downloads','下载','download'))
        menu = find(ns,lambda n: 'show roots' in label(n).lower() or 'navigation drawer' in label(n).lower())
        if downloads is not None:
            hit(downloads)
        elif menu is not None:
            hit(menu)
        elif attempt in (1,4,7):
            print('File picker',screen(ns))
            adb('shell','input','swipe',1,680,590,680,340)
    assert opened, ('Cannot select exported ZIP',screen(ns))
    for _ in range(18):
        logs = adb('logcat','-d','-s','DataExport:I','*:S')
        if 'import done:' in logs:
            print(logs[-630:])
            return logs
        if 'import FAILED:' in logs:
            raise AssertionError(logs[-1100:])
        time.sleep(0.6)
    raise AssertionError(('Import did not finish', screen(nodes()),logs[-600:]))

def check_session_format(backup, raw, expected):
    """Run after the clean target's first launch, before the merge and damaged-image cases."""
    from io import BytesIO

    assert os.environ.get('GITHUB_ACTIONS') == 'true' and shell('getprop ro.kernel.qemu') == '1'
    assert read(backup) == raw
    assert not exists(WORKFILE) and not exists(PRIVATE_NOTE)
    page()  # Allow normal activity initialization before snapshotting app data.

    def snapshot():
        # Follow only the app's root links. Include file names and bytes from the existing
        # destination too, so an overwrite or a late partial import cannot pass this check.
        paths = [HOME + '/' + expected['registry'], PREF]
        for root in (HOME + '/workspaces', HOME + '/sessions', HOME + '/storages/session_projcache/sessions',
                     HOME + '/attachments', WS + '/QA593', PRIVATE_ROOT):
            if exists(root):
                paths.extend(shell('find ' + q(root + '/') + ' -type f').splitlines())
        return {p: hashlib.sha256(read(p)).digest() if exists(p) else None for p in paths}

    before = snapshot()
    assert before[HOME + '/' + expected['registry']] is not None
    with zipfile.ZipFile(BytesIO(raw)) as src:
        entries = {k: src.read(k) for k in src.namelist()}
    logs = {k for k in entries if k.startswith('sessions/') and k.endswith('/session.v4.jsonl.zstd')}
    first = expected['sessions'][0]['log']
    assert first in logs and len(logs) >= 2
    try:
        for case, convert in [('mixed', {first}), ('plain', logs), ('renamed', {first}), ('flat', {first})]:
            # Actual uncompressed V4 JSONL, not renamed Zstd bytes. Put these entries
            # last so a streaming implementation that writes earlier files will fail.
            target = BytesIO()
            with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_DEFLATED) as out:
                for key, data in entries.items():
                    if key not in convert:
                        out.writestr(key, data)
                for key in sorted(convert):
                    data = sp.check_output(['zstd', '-dcq'], input=entries[key], timeout=15)
                    assert json.loads(data.splitlines()[0])['version'] == 4
                    if case=='renamed':
                        out.writestr(key, data)
                    elif case=='flat':
                        out.writestr('sessions/flat-test/legacy.jsonl.zstd', entries[key])
                    else:
                        out.writestr(key.removesuffix('.zstd'), data)
            candidate = target.getvalue()
            with zipfile.ZipFile(BytesIO(candidate)) as check:
                assert check.testzip() is None and len(check.namelist()) == len(entries)
            write(backup, candidate)
            assert read(backup) == candidate
            try:
                import_zip(backup)
            except AssertionError as error:
                log = str(error)
                if 'import FAILED:' not in log or 'incompatible_session_format' not in log:
                    raise
            else:
                raise AssertionError('Accepted unsupported session logs: ' + case)
            for _ in range(4):
                note = next((label(n) for n in nodes() if rid(n) == 'txtImportSub'), '')
                if '.jsonl' in note.lower() or 'zstd' in note.lower():
                    break
            else:
                raise AssertionError('No visible session format warning for ' + case)
            after = snapshot()
            changed = [p for p in before.keys() | after.keys() if before.get(p) != after.get(p)]
            assert before == after, ('Partial import for ' + case, changed)
            assert read(backup) == candidate
            print('PASS', case, 'V4 JSONL rejected with visible format warning and unchanged data')
    finally:
        write(backup, raw)
        assert read(backup) == raw


PRIVATE_ID='private-593-added'
PRIVATE_ROOT=DATA+'/files/native-workspaces/fixture593'
PRIVATE_NOTE=PRIVATE_ROOT+'/qa-private.txt'
PRIVATE_CONTENT='Another project in private storage.\n'.encode()
def real_template():
    name=shell("find "+HOME+"/sessions/ -type f -name 'session.v4.jsonl.zstd' | head -1")
    assert name.startswith(HOME)
    return [json.loads(line) for line in sp.check_output(['zstd','-dcq'],input=read(name)).splitlines()]


def main():
    assert os.environ.get('GITHUB_ACTIONS')=='true' and os.environ.get('GITHUB_REPOSITORY')=='Forever-Yf/Deepseek-Harness-Local-Android'
    assert adb('get-serialno').startswith('emulator-') and shell('getprop ro.kernel.qemu')=='1'
    assert shell('getprop ro.build.version.sdk')=='35'
    assert shell('pm path '+PKG,False)=='', 'requires a new empty AVD'
    if SCENARIO=='external':
        shell('mkdir -p '+EXTERNAL+'/sessions '+EXTERNAL+'/workspaces')
    upgrading=SCENARIO=='upgrade'
    print(adb('install','previous.apk' if upgrading else 'candidate.apk'))
    assert ('versionCode=593 ' if upgrading else 'versionCode=592 ') in shell('dumpsys package '+PKG)
    grant()
    startup.launch((),first=True)
    for _ in range(20):
        if exists(WS): break
        time.sleep(1)
    assert exists(WS)
    print(adb('root'))
    adb('wait-for-device')
    assert shell('id -u')=='0', 'requires SDK userdebug emulator for synthetic fixture setup'
    # A newly created project and the Web UI may be ready before the initial
    # blank session is fully written, especially on a busy CI host.
    for _ in range(35):
        name=shell("find "+HOME+"/sessions/ -type f -name 'session.v4.jsonl.zstd' | head -1",False)
        if name.startswith(HOME) and name.split('/')[-2].encode() in read(HOME+'/'+seed593.REGISTRY):
            break
        time.sleep(1)
    else:
        raise AssertionError('web onboarding did not finish creating its first session')
    time.sleep(2)
    idle()
    print('Storage setup',shell("logcat -d | grep -E 'externalise sessions|workspaces=false|dsh-home/sessions|publicDataRoot:|externalise failed:|public storage NOT writable' | tail -10",False))
    adb('logcat','-c')
    # Build a valid Zstd archive using the actual engine's initial metadata,
    # independent of the older upstream exporter's external-folder support.
    import io
    fixture=Path('fixture593')
    expected=seed593.build(fixture,HOME,WS,template=real_template())
    backup=export_zip()
    archive=io.BytesIO()
    ordinary='workspaces/format-probe/session.v4.jsonl'
    with zipfile.ZipFile(archive,'w',compression=zipfile.ZIP_DEFLATED) as out:
        out.writestr(ordinary,WORKDATA)
        for s in expected['sessions']:
            out.writestr(s['log'],(fixture/s['log']).read_bytes())
    raw=archive.getvalue()
    write(backup,raw)
    check_session_format(backup,raw,expected)
    assert not exists(HOME+'/'+ordinary)
    for s in expected['sessions']:
        assert not exists(HOME+'/'+s['log'])
    print('PASS unsupported backups left no partial files')
    import_zip(backup)
    assert read(HOME+'/'+ordinary)==WORKDATA
    for s in expected['sessions']:
        assert read(HOME+'/'+s['log'])==(fixture/s['log']).read_bytes()
    print('PASS normal Zstd logs and ordinary workspace JSONL')
    idle()
    startup.launch((),first=True)
    print('PASS upstream PR APK starts after successful import')

if __name__=='__main__':
    main()
