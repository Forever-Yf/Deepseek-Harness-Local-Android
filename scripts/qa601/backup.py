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
MERGE = False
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
    adb("logcat", "-c")
    ns = page()
    hit(find(ns, lambda n: rid(n)=='rowExportData'))
    ns = nodes()
    print('Workspace choices',screen(ns))
    private = find(ns,lambda n:'593 本地私有项目' in label(n))
    assert private is not None and private.get('checked')=='true',screen(ns)
    toggle = find(ns, lambda n:'2 of 2' in label(n) or '2/2' in label(n))
    assert toggle is not None,screen(ns)
    hit(toggle)
    ns=nodes()
    toggle=find(ns,lambda n:'0 of 2' in label(n) or '0/2' in label(n))
    assert toggle is not None and find(ns,lambda n:'593 本地私有项目' in label(n)).get('checked')=='false',screen(ns)
    hit(toggle)
    ns=nodes()
    private=find(ns,lambda n:'593 本地私有项目' in label(n))
    assert private is not None and private.get('checked')=='true',screen(ns)
    print('PASS default checked, deselect all and reselect all')
    if SCENARIO=='partial':
        hit(private)
        ns=nodes()
        assert find(ns,lambda n:'593 本地私有项目' in label(n)).get('checked')=='false'
        all_chats=find(ns,lambda n:'include all chats,' in label(n).lower() or '包含全部会话、' in label(n))
        assert all_chats is not None and all_chats.get('checked')=='false',screen(ns)
    btn=find(ns,lambda n: label(n).lower() in ('continue','继续'))
    assert btn is not None,screen(ns)
    hit(btn)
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

def import_zip(path,live=False,mode="normal"):
    decisions=set()
    first_warning=None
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
    for _ in range(160):
        logs = adb('logcat','-d','-s','DataExport:I','*:S')
        if 'import done:' in logs:
            if mode=="recover":
                assert decisions=={"tail","alias"},decisions
            else:
                assert mode=="normal",mode
            print(logs[-630:])
            return logs
        if 'import FAILED:' in logs:
            if mode=="crc" and "backup_crc:sample.bin" in logs:
                return
            if mode=="cancel" or mode=="recover":
                if first_warning is None:
                    first_warning=time.monotonic()
                if time.monotonic()-first_warning>55:
                    raise AssertionError(('Recovery confirmation timed out',decisions,screen(nodes()),logs[-900:]))
                for reason,buttons in [('tail',('restore complete events','只恢复完整事件')),
                                       ('alias',('restore remaining data','恢复其余数据'))]:
                    if reason in decisions or 'backup_'+('session_tail' if reason=='tail' else 'attachment_alias') not in logs:
                        continue
                    ns=nodes()
                    ok=find(ns,lambda n:label(n).lower() in buttons)
                    if ok is None:
                        continue
                    assert 'ZIP' in ' '.join(label(n) for n in ns),screen(ns)
                    if mode=="cancel":
                        hit(find(ns,lambda n:label(n).lower() in ('cancel','取消')))
                        time.sleep(1.5)
                        assert 'import done:' not in adb('logcat','-d','-s','DataExport:I','*:S')
                        return
                    hit(ok)
                    decisions.add(reason)
                time.sleep(.3)
                continue
            raise AssertionError(logs[-1100:])
        time.sleep(0.6)
    raise AssertionError(('Import did not finish', screen(nodes()),logs[-600:]))

def stage_subagent(root,expected):
    # A selected session owns a hidden subagent. Only its log refers to this
    # file. Another unregistered child in the same directory lacks a catalog
    # entry and must stay out of a selective backup.
    parent=expected['sessions'][0]
    source=root/parent['log']
    rows=[json.loads(line) for line in sp.check_output(['zstd','-dcq'],input=source.read_bytes()).splitlines()]
    header,*events=rows
    child='session-593fd4c5-af16-47b4-b7dc-6c24dd4e5674'
    other='session-593fd4c5-af16-47b4-b7dc-6c24dd4e5675'
    created=events[-1]['time']+1
    edge=dict(version=3,childId=child,childCreatedAt=created,mode='continuable',label='task',name='task')
    seq=parent['seq']+1
    assert seq==len(events)
    event=dict(type='subagent/catalog',seq=seq,time=created,data=edge)
    source.write_bytes(source.read_bytes()+seed593.frame(seed593.encode(event)))
    parent.update(sha256=seed593.sha(source.read_bytes()),seq=seq)
    cache=root/parent['cache']
    checkpoint=json.loads(cache.read_bytes())
    for row in checkpoint['record']['rows'].values():
        row['seq']=seq
    cache.write_bytes(seed593.encode(checkpoint))

    data=b'only the selected subagent refers to this object'
    name='child 601.txt'
    digest=seed593.sha(data)
    for suffix in (f'file-objects/{digest[:2]}/{digest}',f'files/{digest[:2]}/{digest}/{name}'):
        rel='attachments/v1/'+suffix
        (root/rel).parent.mkdir(parents=True,exist_ok=True)
        (root/rel).write_bytes(data)
        expected['attachments'][rel]=digest
    header.update(id=child,origin='subagent',parentSession=parent['id'],delegationDepth=1,createdAt=created)
    for entry in events:
        entry['time']=created+entry['seq']+1
        if entry['type']=='user/message':
            attachment=dict(attachmentId='sha256:'+digest,name=name,bytes=len(data))
            entry['data']['content']=[dict(type='text',text='subagent 601'),dict(type='file',attachment=attachment)]
        if entry['type']=='session/title':
            entry['data']['title']='Hidden subagent 601'
    log=parent['log'].replace(parent['id'],child)
    other_log=parent['log'].replace(parent['id'],other)
    for rel in (log,other_log):
        (root/rel).parent.mkdir(parents=True,exist_ok=True)
    raw=seed593.frame(seed593.encode(header))+seed593.frame(b''.join(map(seed593.encode,events)))
    (root/log).write_bytes(raw)
    (root/other_log).write_bytes(seed593.frame(seed593.encode(dict(header,id=other))))
    expected['child']=(child,log,seed593.sha(raw),other,other_log)


def check_subagent(expected,registry,reader,contains,before_clear=False):
    child,log,digest,other,other_log=expected['child']
    assert seed593.sha(reader(log))==digest,log
    assert contains(other_log)==before_clear,other_log
    for row in registry['tables']['workspaces'].values():
        assert not {child,other}.intersection(row['sessionIds'])
    for key in ('pinnedSessionIds','archivedSessionIds'):
        assert not {child,other}.intersection(registry['global'][key])
    print('PASS matching child and exclusive attachments, no top-level registration, unrelated log scoped')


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
    if SCENARIO=='partial':
        stage_subagent(root,expected)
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
    if SCENARIO=='partial' and not before_clear:
        assert PRIVATE_ID not in registry['tables']['workspaces'] and not exists(PRIVATE_NOTE)
    else:
        check_private(registry)
    seed593.verify(expected,lambda rel:read(HOME+'/'+rel),allow_existing=MERGE)
    if SCENARIO=='partial':
        check_subagent(expected,registry,lambda n:read(HOME+'/'+n),lambda n:exists(HOME+'/'+n),before_clear)
    if MERGE:
        current=expected['local_default']
        assert current==registry['global']['defaultWorkspaceId']
        assert expected['local_title']==registry['tables']['workspaces'][current]['title']
        assert set(expected['local_ids'])<=set(registry['tables']['workspaces'][current]['sessionIds'])
    if SCENARIO!='legacy' and registry["unit"]["version"]==3:
        row=registry["tables"]["workspaces"][seed593.WID]
        env=registry["tables"]["environments"][row["defaultEnvironmentId"]]
        assert env["resources"]==[dict(kind="dir",path=WS), dict(kind="dir",path=EXTRA)]
        assert read(EXTRA+"/secondary.txt")==b"second directory on 0.4"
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


PRIVATE_ID='private-593-added'
EXTRA=DATA+'/files/native-workspaces/second'
PRIVATE_ROOT=DATA+'/files/native-workspaces/fixture593'
PRIVATE_NOTE=PRIVATE_ROOT+'/qa-private.txt'
PRIVATE_CONTENT='Another project in private storage.\n'.encode()
def stage_private(root,uid):
    registry=root/seed593.REGISTRY
    doc=json.loads(registry.read_bytes())
    doc['global']['workspaceIds'].append(PRIVATE_ID)
    template=dict(doc['tables']['workspaces'][seed593.WID])
    secret=b'private file in excluded workspace'
    sha=seed593.sha(secret)
    sid='session-593fd4c5-af16-47b4-b7dc-6c24dd4e5673'
    template.update(path=PRIVATE_ROOT,title='593 本地私有项目',sessionIds=[sid])
    attachment=root/f'attachments/v1/file-objects/{sha[:2]}/{sha}'
    attachment.parent.mkdir(parents=True,exist_ok=True)
    attachment.write_bytes(secret)
    digest=seed593.sha(seed593.FILE)
    alias=root/f'attachments/v1/files/{digest[:2]}/{digest}/excluded-alias.txt'
    alias.write_bytes(seed593.FILE)
    source=root/f'sessions/{seed593.key(WS)}/{seed593.IDS[0]}/session.v4.jsonl.zstd'
    log=root/f'sessions/{seed593.key(PRIVATE_ROOT)}/{sid}/session.v4.jsonl.zstd'
    log.parent.mkdir(parents=True,exist_ok=True)
    events=sp.check_output(['zstd','-dcq'],input=source.read_bytes()).splitlines()
    header=json.loads(events[0])
    header.update(id=sid,cwd=PRIVATE_ROOT)
    log.write_bytes(seed593.frame(seed593.encode(header))+seed593.frame(b'\n'.join(events[1:])+b'\n'))
    doc['tables']['workspaces'][PRIVATE_ID]=template
    registry.write_bytes(seed593.encode(doc))
    write(PRIVATE_NOTE,PRIVATE_CONTENT)
    shell(f'chown -R {uid}:{uid} {DATA}/files/native-workspaces && restorecon -RF {DATA}/files/native-workspaces')

def check_private(registry):
    row = registry['tables']['workspaces'][PRIVATE_ID]
    if 'defaultEnvironmentId' in row:
        assert registry['tables']['environments'][row['defaultEnvironmentId']]['resources'][0]['path']==PRIVATE_ROOT
    else:
        assert row['path']==PRIVATE_ROOT
    assert registry['global']['workspaceIds'].count(PRIVATE_ID)==1
    assert read(PRIVATE_NOTE)==PRIVATE_CONTENT
    print('PASS registered private project contents and location')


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


def check_interrupted_retry(backup,raw,expected):
    # The app is stopped. Reproduce pre-601 imports killed in the middle of
    # existing writes. Touch only previously verified synthetic files here.
    import io
    log=expected['sessions'][1]['log']
    image=next(name for name in expected['attachments'] if '/objects/' in name)
    doc=next(name for name in expected['attachments'] if '/file-objects/' in name)
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        private=next(n for n in z.namelist() if n.endswith('593fd4c5-af16-47b4-b7dc-6c24dd4e5673/session.v4.jsonl.zstd'))
        alias=next(n for n in z.namelist() if n.endswith('/excluded-alias.txt'))
        original={name:z.read(name) for name in (log,image,doc,private,alias)}
    header=sp.check_output(['zstd','-dcq'],input=original[private]).splitlines(keepends=True)[0]
    complete=seed593.frame(header)
    assert original[private].startswith(complete) and len(complete)<len(original[private])
    # Copy with a changed filename and interrupted objects are separate paths.
    repair={log:original[log][:-7],image:b'',doc:original[doc][:11],alias:b'local edit'}
    assert not original[alias].startswith(repair[alias])
    keep={private:complete}
    for name,block in {**repair,**keep}.items():
        path=HOME+'/'+name
        assert exists(path) and read(path)==original[name],name
        write(path,block)
        assert exists(path) and read(path)==block,name
    import_zip(backup)
    assert read(backup)==raw
    for name in original:
        path=HOME+'/'+name
        assert read(path)==keep.get(name,original[name]),name
        parent=path.rsplit('/',1)[0]
        assert not shell('find '+q(parent)+" -maxdepth 1 -name '.dsh-restore-*.part'"),name
        prior=shell('find '+q(parent)+" -maxdepth 1 -name '.dsh-prior-*.part'").splitlines()
        if name==log:
            assert len(prior)==1 and read(prior[0])==repair[name],(name,prior)
        else:
            assert not prior,(name,prior)
    area=HOME+'/attachments/.dsh-restore'
    def retained():
        result={}
        for entry in shell('find '+q(area)+" -name entry.txt").splitlines():
            key=read(entry).decode()
            assert key not in result,key
            old=shell('find '+q(entry.rsplit('/',1)[0])+" -name '.dsh-prior-*.part'").splitlines()
            assert len(old)==1,(key,old)
            result[key]=read(old[0])
        return result
    assert retained()=={name:repair[name] for name in (image,doc,alias)}
    print('PASS repaired interrupted log and objects, preserved prior bytes, complete local frame and differing alias')
    # The first attempt intentionally excluded the named user file. After it
    # is installed, truncate it and require a second complete recovery.
    logical=next(name for name in expected['attachments'] if '/files/' in name)
    assert read(HOME+'/'+logical)==seed593.FILE
    idle()
    write(HOME+'/'+logical,seed593.FILE[:9])
    import_zip(backup)
    assert read(HOME+'/'+logical)==seed593.FILE
    assert retained()[logical]==seed593.FILE[:9]
    print('PASS repaired a named attachment and retained its old prefix')
    idle()
    # Keep the first archive outside the document picker during the second pass.
    assert read(backup)==raw
    original_copy=backup.rsplit('/',1)[0]+'/.qa604-first-export.dat'
    assert not exists(original_copy)
    shell('mv '+q(backup)+' '+q(original_copy))
    assert read(original_copy)==raw
    fresh=export_zip()
    second=read(fresh)
    with zipfile.ZipFile(io.BytesIO(second)) as z:
        assert z.testzip() is None
        assert not any('/.dsh-restore' in n or '/.dsh-prior-' in n for n in z.namelist())
        for name,value in original.items():
            assert z.read(name)==keep.get(name,value),name
        assert z.read(logical)==seed593.FILE
        seed593.verify(expected, z.read, archive=True)
    idle()
    assert shell('getprop ro.kernel.qemu')=='1'
    assert 'Success' in shell('pm clear '+PKG)
    for directory in (EXT+'/Download/DSH MOBILE', EXTERNAL):
        if exists(directory):
            assert not exists(directory+'-qa604-second')
            shell('mv '+q(directory)+' '+q(directory+'-qa604-second'))
    assert not exists(WORKFILE) and not exists(HOME+'/'+logical)
    assert read(fresh)==second
    grant()
    import_zip(fresh)
    verify_disk(expected,WORKDATA)
    for name,value in original.items():
        assert read(HOME+'/'+name)==keep.get(name,value),name
    assert read(fresh)==second and read(original_copy)==raw
    print('PASS full export after two repairs, clean restore and exact attachment checks')


def verify_recovery(backup,raw,expected):
    import io
    log=expected['sessions'][0]['log']
    logical=next(name for name in expected['attachments'] if '/files/' in name)
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        good=z.read(log)
        body=io.BytesIO()
        with zipfile.ZipFile(body,'w',compression=zipfile.ZIP_DEFLATED) as repl:
            for e in z.infolist():
                if e.filename==logical:
                    continue
                block=z.read(e)
                if e.filename==log:
                    block+=seed593.frame(b'incomplete\n')[:9]
                repl.writestr(e.filename,block)
    # Damage a late ordinary workspace entry in the central directory, keeping lengths intact.
    crc=bytearray(raw)
    name=b'workspaces/deepseek-harness/default-workspace/QA593/nested/sample.bin'
    pos=crc.rindex(name)-46
    assert crc[pos:pos+4]==b'PK\x01\x02'
    crc[pos+16]^=1
    write(backup,crc)
    import_zip(backup,mode="crc")
    assert not exists(WORKFILE) and not exists(HOME+'/'+log) and not exists(HOME+'/'+seed593.REGISTRY)
    print('PASS bad CRC rejected before first user file')
    broken=body.getvalue()
    write(backup,broken)
    import_zip(backup,mode="cancel")
    assert read(backup)==broken and not exists(WORKFILE) and not exists(HOME+'/'+log) and not exists(HOME+'/'+seed593.REGISTRY)
    print('PASS declined recovery left all user files untouched')
    import_zip(backup,mode="recover")
    assert read(backup)==broken and read(WORKFILE)==WORKDATA and read(HOME+'/'+log)==good
    assert not exists(HOME+'/'+logical)
    print('PASS two explicit decisions, verified prefix, missing named copy and unchanged ZIP')
    idle()
    write(backup,raw)
    assert read(backup)==raw
    check_interrupted_retry(backup,raw,expected)
    assert read(HOME+'/'+logical)==seed593.FILE and read(HOME+'/'+log)==good
    print('PASS clean retry fills the missing attachment without modifying the recovered log')


PATCH_NAME = 'engine/lib/node_modules/qa601-local-note.txt'
PATCH_PAYLOAD = b'synthetic engine changes for 601'

def verify_patch_export():
    assert not exists(DATA+'/files/'+PATCH_NAME)
    private = shell("find " + DATA + "/no_backup/runtime-patches -type f -name 'dsh-engine-*.zip'").splitlines()
    assert len(private) == 1
    digest = shell("sha256sum " + q(private[0])).split()[0]
    ns = page()
    button = find(ns, lambda n: rid(n)=='rowRuntimePatches')
    assert button is not None, screen(ns)
    hit(button)
    for _ in range(7):
        ns = nodes()
        save = find(ns, lambda n: label(n).lower() in ('save','保存') or rid(n)=='button1')
        if save is not None:
            hit(save)
            break
    else:
        raise AssertionError(('Engine patch document missing',screen(ns)))
    for _ in range(45):
        time.sleep(1)
        paths = shell("find /storage/emulated/0/Download /storage/emulated/0/Documents -type f -name 'dsh-engine-changes*.zip' 2>/dev/null",False).splitlines()
        if len(paths)==1 and shell("sha256sum " + q(paths[0]),False).split()[:1] == [digest]:
            adb('pull', paths[0], 'saved-changes.zip')
            with zipfile.ZipFile('saved-changes.zip') as archive:
                assert archive.testzip() is None
                assert archive.read(PATCH_NAME)==PATCH_PAYLOAD
                assert json.loads(archive.read('manifest.json'))['comparedTo']=='incoming'
            print('PASS separate engine export via system file picker, byte-identical archive and inert 417 edit')
            return
    raise AssertionError('Could not verify exported engine changes ZIP')

def main():
    assert os.environ.get('GITHUB_ACTIONS')=='true' and os.environ.get('GITHUB_REPOSITORY')=='Forever-Yf/Deepseek-Harness-Local-Android'
    assert adb('get-serialno').startswith('emulator-') and shell('getprop ro.kernel.qemu')=='1'
    assert shell('getprop ro.build.version.sdk')=='35'
    assert shell('pm path '+PKG,False)=='', 'requires a new empty AVD'
    if SCENARIO=='external':
        shell('mkdir -p '+EXTERNAL+'/sessions '+EXTERNAL+'/workspaces')
    print(adb('install','previous.apk'))
    assert 'versionCode=417 ' in shell('dumpsys package '+PKG)
    grant()
    startup.launch((),first=True,legacy=True)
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
    if SCENARIO == 'full':
        path=DATA+'/files/'+PATCH_NAME
        assert not exists(path)
        write(path, PATCH_PAYLOAD)
        shell('chmod 644 '+q(path))
    assert 'Success' in adb('install','-r','candidate.apk')
    assert 'versionCode=604 ' in shell('dumpsys package '+PKG)
    verify_disk(expected,WORKDATA,before_clear=True)
    if SCENARIO!='legacy':
        # Exercise real DSH's v2 to v3 migration before a v3 backup.
        startup.launch(())
        time.sleep(4)
        idle()
        fresh=state("migrated")
        assert fresh["unit"]["version"]==3
        row=fresh["tables"]["workspaces"][seed593.WID]
        env=fresh["tables"]["environments"][row["defaultEnvironmentId"]]
        assert env["resources"]==[dict(kind="dir",path=WS)]
        env["resources"].append(dict(kind="dir",path=EXTRA))
        write(EXTRA+"/secondary.txt",b"second directory on 0.4")
        write(HOME+"/"+seed593.REGISTRY,seed593.encode(fresh))
        uid=shell("stat -c %u "+DATA)
        shell(f"chown -R {uid}:{uid} {DATA}/files/native-workspaces && restorecon -RF {DATA}/files/native-workspaces")
        verify_disk(expected,WORKDATA,before_clear=True)
    print('PASS signed 417 to 604 in-place upgrade with chat hashes, titles, prefs and projects')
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
        assert manifest['sessionsFiltered']==(SCENARIO=='partial')
        assert manifest['workspaceFilesFiltered']==(SCENARIO=='partial')
        registry=json.loads(z.read(seed593.REGISTRY))
        assert registry["unit"]["version"]==(2 if SCENARIO=="legacy" else 3)
        assert sum(k.endswith("/secondary.txt") for k in z.namelist())==int(SCENARIO!="legacy")
        assert (PRIVATE_ID in registry['tables']['workspaces'])==(SCENARIO!='partial')
        assert any(k.endswith('/qa-private.txt') for k in z.namelist())==(SCENARIO!='partial')
        assert any('593fd4c5-af16-47b4-b7dc-6c24dd4e5673' in k for k in z.namelist())==(SCENARIO!='partial')
        secret=seed593.sha(b'private file in excluded workspace')
        assert any(secret in k for k in z.namelist())==(SCENARIO!='partial')
        assert any(k.endswith('/excluded-alias.txt') for k in z.namelist())==(SCENARIO!='partial')
        print('PASS alias and literal checksum scope',SCENARIO)
        seed593.verify(expected, z.read, archive=True)
        if SCENARIO=='partial':
            check_subagent(expected,registry,z.read,lambda n:n in z.namelist())
        if SCENARIO=='rebuild':
            assert expected['sessions'][1]['cache'] not in z.namelist()
            print('PASS intentionally absent archive cache in ZIP')
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/notes 593.txt')==WORKDATA
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/session.v4.jsonl')==WORKDATA
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/nested/sample.bin')==BIN
        assert json.loads(z.read('app-preferences.json'))['native_chat_ui']['mode']=='dark'
        assert not any(b'EXCLUDED_593' in z.read(n) or 'node_modules/' in n or n.startswith('profiles/') for n in z.namelist())
        assert not any('runtime-patches/' in n or PATCH_PAYLOAD in z.read(n) for n in z.namelist())
    if SCENARIO == 'full':
        verify_patch_export()
    print('PASS native export, ZIP CRC, exact bytes, metadata and exclusions')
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
    if SCENARIO=='recovery':
        verify_recovery(backup,raw,expected)
        print('ALL BACKUP 604 CHECKS PASSED',SCENARIO)
        return
    import_zip(backup)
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
    assert state('after restart')['unit']['version']==3
    verify_titles_ui(expected)
    verify_disk(expected,local)
    print('PASS cold engine startup, workspace registry and all samples still present')
    if SCENARIO == 'full':
        # The legacy Android screen must take the same maintenance lock as Flutter.
        # Import while the real service is live and verify it reloads the registry.
        import_zip(backup,live=True)
        for _ in range(75):
            log = adb('logcat','-d','-s','EngineSupervisor:I','*:S')
            if 'engine healthy on :' in log:
                break
            time.sleep(1)
        else:
            raise AssertionError('Engine did not resume after live import')
        verify_disk(expected,local)
        print('PASS running-engine restore and resume')
    print('ALL BACKUP 604 CHECKS PASSED',SCENARIO)

if __name__=='__main__':
    try:
        main()
    except Exception:
        if os.environ.get('GITHUB_ACTIONS')=='true' and shell('getprop ro.kernel.qemu')=='1':
            try: diagnostic()
            except Exception as e: print('health unavailable',type(e).__name__)
        raise
