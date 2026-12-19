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

def stage(root):
    uid = shell('stat -c %u ' + DATA)
    assert uid.isdigit() and int(uid)>=10000
    # The app has already configured managed storage in the disposable emulator.
    session_dir = shell('readlink -f ' + HOME + '/sessions')
    assert session_dir in (HOME+'/sessions', EXTERNAL+'/sessions', EXT+'/Android/data/'+PKG+'/files/dshdata/sessions'),session_dir
    print('Session root',session_dir)
    if SCENARIO=='external':
        assert session_dir==EXTERNAL+'/sessions', 'Expected the app to make the managed link itself'
    expected=seed593.build(root,HOME,WS,omit_second_title=SCENARIO=='rebuild',template=real_template())
    stage_private(root,uid)
    pref = ET.fromstring(read(PREF)) if exists(PREF) else ET.Element('map')
    for node in list(pref):
        if node.get('name') in ('mode','fixture_unlisted'): pref.remove(node)
    ET.SubElement(pref,'string',name='mode').text='dark'
    ET.SubElement(pref,'string',name='fixture_unlisted').text='EXCLUDED_593'
    write(PREF, ET.tostring(pref,encoding='utf-8',xml_declaration=True))
    for p in sorted(root.rglob('*'),key=lambda p: ('session_projcache' in str(p),str(p))):
        if p.is_file():
            write(HOME + '/' + p.relative_to(root).as_posix(),p.read_bytes())
    write(WORKFILE, WORKDATA)
    write(WS+'/QA593/session.v4.jsonl', WORKDATA)
    write(NESTED, BIN)
    write(WS+'/QA593/node_modules/omit.txt',b'EXCLUDED_593')
    write(EXT+'/Download/DSH MOBILE/unrelated.txt',b'EXCLUDED_593')
    write(HOME+'/profiles/web/fixture-omit.txt',b'EXCLUDED_593')
    write(HOME+'/engine/extensions/fixture-omit.txt',b'EXCLUDED_593')
    for path in [HOME+'/storages', HOME+'/attachments', HOME+'/profiles/web/fixture-omit.txt',PREF]:
        shell(f'chown -R {uid}:{uid} {q(path)} && restorecon -RF {q(path)}')
    if session_dir.startswith(DATA+'/'):
        shell(f'chown -R {uid}:{uid} {q(session_dir)} && restorecon -RF {q(session_dir)}')
    return expected

def verify_disk(expected, work, *, before_clear=False):
    registry = json.loads(read(HOME+'/storages/workspace.json'))
    print('Workspace shape',[(wid,len(row['sessionIds']),row['title'][:42]) for wid,row in registry['tables']['workspaces'].items()])
    check_private(registry)
    seed593.verify(expected,lambda rel:read(HOME+'/'+rel),allow_existing=MERGE)
    if MERGE:
        current=expected['local_default']
        assert current==registry['global']['defaultWorkspaceId']
        assert expected['local_title']==registry['tables']['workspaces'][current]['title']
        assert set(expected['local_ids'])<=set(registry['tables']['workspaces'][current]['sessionIds'])
    assert read(WORKFILE)==work, 'workspace note mismatch'
    assert read(WS+'/QA593/session.v4.jsonl')==WORKDATA, 'ordinary JSONL project file was lost'
    assert read(NESTED)==BIN,'binary file mismatch'
    # Package updates preserve local-only data. Only a subsequent wipe + ZIP
    # restore must omit these excluded files and nonportable settings.
    for path in [WS+'/QA593/node_modules/omit.txt', HOME+'/profiles/web/fixture-omit.txt']:
        if before_clear:
            assert read(path)==b'EXCLUDED_593', ('Upgrade changed excluded local file',path)
        else:
            assert not exists(path), ('A local-only file was exported or restored',path)
    prefs=ET.fromstring(read(PREF))
    assert any(x.get('name')=='mode' and x.text=='dark' for x in prefs)
    private=[x.text for x in prefs if x.get('name')=='fixture_unlisted']
    assert private==(['EXCLUDED_593'] if before_clear else [])
    print('PASS disk check, workspace note and 65792-byte binary, selected preferences, exclusions')


def verify_titles_ui(expected):
    # Verify that Flutter can actually discover the restored records.
    startup.verify_native_chat()
    for i in range(6):
        ns = nodes()
        button=find(ns, lambda n: any(x in label(n).lower() for x in ('open session drawer', 'show session sidebar','打开会话抽屉','展开会话侧栏')))
        if button is not None:
            hit(button)
            break
        if i==2:
            print('Session menu lookup',screen(ns)[:15])
            adb('shell','input','swipe',1,700,540,700,340)
    for i in range(6):
        ns=nodes()
        text=' '.join(label(n) for n in ns)
        if '图文附件' in text: break
        if i==3: print('Restored drawer',screen(ns))
    state('in drawer')
    if '图文附件' not in text:
        print('No pinned title',screen(ns))
        toggle=find(ns,lambda n: '归档' in label(n))
        if toggle is not None:
            hit(toggle)
            print('Archive status',screen(nodes()))
        raise AssertionError('pinned session missing in drawer')
    print('PASS restored pinned title in Flutter drawer')
    toggle=find(ns,lambda n: re.search(r'归档\s*1\b',label(n)) is not None)
    if toggle is None:
        toggle=find(ns,lambda n: label(n).strip() in ('归档','Archived','Archive'))
    assert toggle is not None, ('archive tab unavailable',screen(ns))
    hit(toggle)
    for i in range(5):
        ns=nodes()
        if any('多帧日志' in label(n) for n in ns): break
    assert any('多帧日志' in label(n) for n in ns), ('archive session missing',screen(ns))
    print('PASS restored multi-frame title in Flutter archive view')


def verify_messages():
    # Checks only on the post-restore emulator, after byte comparisons. Opening
    # sessions can append events. Archived rows have no onTap until unarchived.
    def wait_row(phrase):
        for _ in range(5):
            ns=nodes()
            n=find(ns, lambda n: phrase in label(n))
            if n is not None: return n
        raise AssertionError(('missing row',phrase,screen(ns)))
    words=['正文一','593-A','图593.png','记录 593.txt']
    row='图文附件'
    if SCENARIO=='archive':
        hit(wait_row('会话操作'))
        hit(wait_row('取消归档'))
        for _ in range(5):
            ns=nodes()
            if any('没有已归档的会话' in label(n) for n in ns): break
            confirm=find(ns,lambda n: label(n) in ('确认','确定','取消归档'))
            if confirm is not None:hit(confirm)
        doc=state('unarchive')
        assert seed593.IDS[1] not in doc['global']['archivedSessionIds']
        print('PASS unarchive via Flutter session menu')
        words=['593-B','保留中文']
        row='多帧日志'
    ns=nodes()
    back=find(ns, lambda n: label(n)=='返回会话')
    if back is not None:hit(back)
    words.append('测试回复完整保留')
    btn=wait_row(row)
    hit(btn)
    for attempt in range(18):
        ns=nodes()
        text=' '.join(label(n) for n in ns)
        if 'DshRpcException' in text:
            print('Synthetic conversation error',next(label(n)[:850] for n in ns if 'DshRpcException' in label(n)))
        if attempt in (1,5,10):print('Synthetic view',[(rid(n),label(n)[:160]) for n in ns if label(n)][:32])
        if all(w in text for w in words):
            print('PASS Flutter rendered user text and all expected labels for',row,words)
            return
    print('Synthetic chat screen',screen(ns))
    raise AssertionError(('unrendered chat elements',row,[w for w in words if w not in text]))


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
        for root in (HOME + '/sessions', HOME + '/storages/session_projcache/sessions',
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


def check_damaged(backup, raw, expected):
    from io import BytesIO
    broken = BytesIO()
    target = next(k for k in expected['attachments'] if '/objects/' in k)
    with zipfile.ZipFile(BytesIO(raw)) as src, zipfile.ZipFile(broken,'w',compression=zipfile.ZIP_DEFLATED) as out:
        for rel in src.namelist():
            content = src.read(rel)
            if rel == target:
                content = bytes([content[0] ^ 1]) + content[1:]
            out.writestr(rel,content)
    old = read(HOME+'/'+expected['registry'])
    write(backup,broken.getvalue())
    try:
        import_zip(backup)
    except AssertionError as error:
        if 'Invalid attachment:' not in str(error):
            raise
    else:
        raise AssertionError('App accepted a damaged image')
    assert not exists(WORKFILE) and not exists(PRIVATE_NOTE) and read(HOME+'/'+expected['registry'])==old
    for session in expected['sessions']:
        assert not exists(HOME+'/'+session['log'])
    for path in expected['attachments']:
        assert not exists(HOME+'/'+path)
    write(backup,raw)
    assert read(backup)==raw
    print('PASS invalid attachment rejected before writing any session, project file or registry')



PRIVATE_ID='private-593-added'
PRIVATE_ROOT=DATA+'/files/native-workspaces/fixture593'
PRIVATE_NOTE=PRIVATE_ROOT+'/qa-private.txt'
PRIVATE_CONTENT='Another project in private storage.\n'.encode()
def stage_private(root,uid):
    registry=root/seed593.REGISTRY
    doc=json.loads(registry.read_bytes())
    doc['global']['workspaceIds'].append(PRIVATE_ID)
    template=dict(doc['tables']['workspaces'][seed593.WID])
    template.update(path=PRIVATE_ROOT,title='593 本地私有项目',sessionIds=[])
    doc['tables']['workspaces'][PRIVATE_ID]=template
    registry.write_bytes(seed593.encode(doc))
    write(PRIVATE_NOTE,PRIVATE_CONTENT)
    shell(f'chown -R {uid}:{uid} {DATA}/files/native-workspaces && restorecon -RF {DATA}/files/native-workspaces')

def check_private(registry):
    assert registry['tables']['workspaces'][PRIVATE_ID]['path']==PRIVATE_ROOT
    assert registry['global']['workspaceIds'].count(PRIVATE_ID)==1
    assert read(PRIVATE_NOTE)==PRIVATE_CONTENT
    print('PASS registered private project contents and location')


def active_import(backup,expected):
    startup.launch((), first=True)
    time.sleep(2)
    assert shell('pidof '+PKG)
    assert startup.get(3080)[0]==401
    print('PASS live Web engine connected before native restore')
    import_zip(backup,live=True)
    verify_disk(expected, WORKDATA)
    print('PASS initial merged registry before engine shutdown')
    ns=nodes()
    restart=find(ns,lambda n: label(n).lower() in ('restart now','立即重启','重启引擎','马上重启'))
    assert restart is not None,('restart button missing',screen(ns))
    hit(restart)
    for i in range(66):
        time.sleep(1.5)
        logs=adb('logcat','-d','-s','EngineSupervisor:I','*:S')
        if 'restart: previous engine stopped' in logs and 'engine healthy on :' in logs:
            break
    else:
        raise AssertionError('no healthy restart')
    time.sleep(4)
    state('hot restart')
    verify_disk(expected,WORKDATA)
    print('PASS workspace membership, titles and files survived live restore + Restart now')



def diagnostic():
    # This AVD contains only local, offline fixtures. Keep diagnostics restricted
    # to explicit health messages and schema errors, never raw application logs.
    text=read(DATA+'/files/engine/engine.log').decode('utf-8','replace')
    lines=[l for l in text.splitlines() if re.search(
        r'plugin health:|warn.*session|corrupt|orphan|damaged|unreadable|invalid |corrupt|unexpected|error:|failed to|could not|invalid_|rejected|unsupported|EACCES|ENOENT|expected |ZodError|stacktrace|unable to|error code',l,re.I)]
    for l in lines[-27:]:
        if re.search(r'authorization|token|cookie|api.key|https?://|bearer|credential|secret|password|provider key',l,re.I):continue
        print('Diagnostic',l[:370])
    print('Health',shell("logcat -d -s EngineSupervisor:I | grep 'plugin health:' | tail -2",False)[:600])

def describe_original():
    print('Original registry',read(HOME+'/storages/workspace.json').decode('utf8','replace')[:860])
    names=shell("find "+HOME+"/sessions/ -type f -name 'session.v4.jsonl.zstd' | head -1", False)
    if not names.startswith(HOME):return
    print('Original storage path',names)
    body=read(names)
    proc=sp.run(['zstd','-dcq'],input=body,capture_output=True)
    print('Engine frames', body.count(bytes.fromhex('28b52ffd')), 'rows',len(proc.stdout.splitlines()))
    for line in proc.stdout.splitlines()[:5]:
        obj=json.loads(line)
        if obj.get('type')=='session':
            print('Engine header', {k: v if k in ('type','version','id','cwd','createdAt','isSeeded','delegationDepth','inheritedEventCount') else type(v).__name__ for k,v in obj.items()})
        else:print('Engine row',list(obj.keys()),obj.get('type'),list(obj.get('data',{}).keys())[:12])

def state(note):
    doc=json.loads(read(HOME+'/'+seed593.REGISTRY))
    print('Snapshot',note,'pins',doc['global'].get('pinnedSessionIds'),'archive',doc['global'].get('archivedSessionIds'),'workspaces',[r['sessionIds'] for r in doc['tables']['workspaces'].values()])
    print('Current cache file names',shell('ls '+HOME+'/storages/session_projcache/sessions | head',False))
    return doc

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
    assert ('versionCode=593 ' if upgrading else 'versionCode=594 ') in shell('dumpsys package '+PKG)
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
    describe_original()
    expected=stage(Path('fixture593'))
    state('seeded')
    if SCENARIO=='initial':
        startup.launch((), first=True)
        time.sleep(3)
        state('before any import')
        verify_titles_ui(expected)
        idle()
        adb('logcat','-c')
    backup=export_zip()
    raw=read(backup)
    file=Path('export593.zip')
    file.write_bytes(raw)
    print('ZIP',len(raw),'bytes',hashlib.sha256(raw).hexdigest())
    with zipfile.ZipFile(file) as z:
        assert z.testzip() is None
        manifest=json.loads(z.read('manifest.json'))
        print('Counts',manifest['counts'])
        print('ZIP checked',len(z.namelist()),'entries')
        assert manifest['schemaVersion']==2
        assert len(set(z.namelist()))==len(z.namelist())
        seed593.verify(expected, z.read, archive=True)
        if SCENARIO=='rebuild':
            assert expected['sessions'][1]['cache'] not in z.namelist()
            print('PASS intentionally absent archive cache in ZIP')
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/notes 593.txt')==WORKDATA
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/session.v4.jsonl')==WORKDATA
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/nested/sample.bin')==BIN
        assert json.loads(z.read('app-preferences.json'))['native_chat_ui']['mode']=='dark'
        assert not any(b'EXCLUDED_593' in z.read(n) or 'node_modules/' in n or n.startswith('profiles/') for n in z.namelist())
    print('PASS native export, ZIP CRC, exact bytes, metadata and exclusions')
    idle()
    if upgrading:
        print('Upgrading signed Build 593 in place to 594 before restore testing')
        assert 'Success' in adb('install','-r','candidate.apk')
        assert 'versionCode=594 ' in shell('dumpsys package '+PKG)
        verify_disk(expected,WORKDATA,before_clear=True)
        assert read(backup)==raw
        startup.launch((), first=True)
        verify_titles_ui(expected)
        verify_disk(expected,WORKDATA,before_clear=True)
        print('PASS signed 593 to 594 in-place upgrade, prior conversation hashes, files and visible titles')
        idle()
    assert 'Success' in shell('pm clear '+PKG)
    # Quarantine only this run's external fixtures, which survive pm clear.
    for directory in (EXT+'/Download/DSH MOBILE', EXTERNAL):
        if exists(directory):
            assert not exists(directory+'-qa593-before')
            shell('mv '+q(directory)+' '+q(directory+'-qa593-before'))
    for path in (HOME,WS,EXTERNAL,PREF,PRIVATE_NOTE):
        assert not exists(path),path
    assert read(backup)==raw
    print('PASS empty destination verified, ZIP unchanged')
    grant()
    if MERGE:
        startup.launch((), first=True)
        time.sleep(3)
        idle()
        before=json.loads(read(HOME+'/storages/workspace.json'))
        existing=before['global']['defaultWorkspaceId']
        row=before['tables']['workspaces'][existing]
        expected.update(local_default=existing,local_title=row['title'],local_ids=row['sessionIds'])
        print('New default group',existing,row['title'],len(row['sessionIds']))
        if SCENARIO=='merge':
            check_session_format(backup,raw,expected)
            check_damaged(backup,raw,expected)
    if SCENARIO=='live':
        active_import(backup,expected)
    else:
        import_zip(backup)
    if SCENARIO=='rebuild':
        for _ in range(10):
            if exists(HOME+'/'+expected['sessions'][1]['cache']): break
            time.sleep(1)
    verify_disk(expected, WORKDATA)
    print('PASS restore',SCENARIO)
    local='本地新增内容，不允许被覆盖'.encode()
    write(WORKFILE,local)
    write(WS+'/QA593/local-only.txt', b'created after import')
    import_zip(backup)
    verify_disk(expected,local)
    assert read(WS+'/QA593/local-only.txt')==b'created after import'
    print('PASS repeat import kept local edits and new file')
    idle()
    startup.launch((), first=True)
    time.sleep(4)
    state('after restart')
    verify_titles_ui(expected)
    verify_disk(expected,local)
    print('PASS cold engine startup, workspace registry and all samples still present')
    if SCENARIO in ('messages','archive','upgrade'): verify_messages()
    print('ALL BACKUP 594 CHECKS PASSED',SCENARIO)

if __name__=='__main__':
    try:
        main()
    except Exception:
        if os.environ.get('GITHUB_ACTIONS')=='true' and shell('getprop ro.kernel.qemu')=='1':
            try: diagnostic()
            except Exception as e: print('health unavailable',type(e).__name__)
        raise
