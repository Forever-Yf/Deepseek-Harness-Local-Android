"""Run only in a newly-created, disposable Android 15 CI AVD. No device input or real user data."""
import importlib.util
import hashlib
import json
import os
from pathlib import Path
from shlex import quote as q
import re
import subprocess as sp
import sys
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

def page():
    idle()
    s = shell('am start -W -n ' + PKG + '/.BackupActivity', False)
    ns = nodes()
    if not find(ns, lambda n: rid(n)=='rowExportData'):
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
            raise AssertionError(logs[-1000:])
    else:
        raise AssertionError(('ZIP creation timed out', screen(nodes()), logs[-600:]))
    paths = shell("find /storage/emulated/0/Download /storage/emulated/0/Documents -type f -name 'dsh-backup-*.zip' 2>/dev/null",False).splitlines()
    assert len(paths)==1, paths
    return paths[0]

def import_zip(path):
    ns = page()
    adb('logcat','-c')
    hit(find(ns, lambda n: rid(n)=='rowImportData'))
    filename = path.split('/')[-1]
    opened = False
    for attempt in range(9):
        ns = nodes()
        if opened and any(n.get('package')==PKG for n in ns):
            break
        item = find(ns,lambda n: filename in label(n) or filename[:-4] in label(n))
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
    expected=seed593.build(root,HOME,WS)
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

def verify_disk(expected, work):
    seed593.verify(expected,lambda rel:read(HOME+'/'+rel))
    assert read(WORKFILE)==work, 'workspace note mismatch'
    assert read(NESTED)==BIN,'binary file mismatch'
    assert not exists(WS+'/QA593/node_modules/omit.txt')
    assert not exists(HOME+'/profiles/web/fixture-omit.txt')
    prefs=ET.fromstring(read(PREF))
    assert any(x.get('name')=='mode' and x.text=='dark' for x in prefs)
    assert all(x.get('name')!='fixture_unlisted' for x in prefs)
    print('PASS disk check, workspace note and 65792-byte binary, selected preferences, exclusions')

def main():
    assert os.environ.get('GITHUB_ACTIONS')=='true' and os.environ.get('GITHUB_REPOSITORY')=='Forever-Yf/Deepseek-Harness-Local-Android'
    assert adb('get-serialno').startswith('emulator-') and shell('getprop ro.kernel.qemu')=='1'
    assert shell('getprop ro.build.version.sdk')=='35'
    assert shell('pm path '+PKG,False)=='', 'requires a new empty AVD'
    print(adb('install','candidate.apk'))
    grant()
    startup.launch((),first=True)
    for _ in range(20):
        if exists(WS): break
        time.sleep(1)
    assert exists(WS)
    idle()
    print(adb('root'))
    adb('wait-for-device')
    assert shell('id -u')=='0', 'requires SDK userdebug emulator for synthetic fixture setup'
    adb('logcat','-c')
    expected=stage(Path('fixture593'))
    backup=export_zip()
    raw=read(backup)
    file=Path('export593.zip')
    file.write_bytes(raw)
    print('ZIP',len(raw),'bytes',hashlib.sha256(raw).hexdigest())
    with zipfile.ZipFile(file) as z:
        assert z.testzip() is None
        manifest=json.loads(z.read('manifest.json'))
        print('Counts',manifest['counts'])
        print('Entries',z.namelist()[:42])
        assert manifest['schemaVersion']==2
        assert len(set(z.namelist()))==len(z.namelist())
        seed593.verify(expected, z.read, archive=True)
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/notes 593.txt')==WORKDATA
        assert z.read('workspaces/deepseek-harness/default-workspace/QA593/nested/sample.bin')==BIN
        assert json.loads(z.read('app-preferences.json'))['native_chat_ui']['mode']=='dark'
        assert not any(b'EXCLUDED_593' in z.read(n) or 'node_modules/' in n or n.startswith('profiles/') for n in z.namelist())
    print('PASS native export, ZIP CRC, exact bytes, metadata and exclusions')
    idle()
    assert 'Success' in shell('pm clear '+PKG)
    # Quarantine only this run's external fixtures, which survive pm clear.
    for directory in (EXT+'/Download/DSH MOBILE', EXTERNAL):
        if exists(directory):
            assert not exists(directory+'-qa593-before')
            shell('mv '+q(directory)+' '+q(directory+'-qa593-before'))
    for path in (HOME,WS,EXTERNAL,PREF):
        assert not exists(path),path
    assert read(backup)==raw
    print('PASS empty destination verified, ZIP unchanged')
    grant()
    import_zip(backup)
    verify_disk(expected, WORKDATA)
    print('PASS clean restore')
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
    verify_disk(expected,local)
    print('PASS cold engine startup, workspace registry and all samples still present')
    print('ALL BACKUP 593 CHECKS PASSED')

if __name__=='__main__':
    main()
