"""Run only in a newly-created, disposable Android 15 CI AVD. No device input or real user data."""
import importlib.util
import hashlib
import json
import os
from pathlib import Path
from shlex import quote as q
import re
import subprocess as sp
import time
import io
import zipfile
import xml.etree.ElementTree as ET
PKG="app.dsh.mobile"
spec = importlib.util.spec_from_file_location('startup', 'scripts/test-android-startup.py')
startup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(startup)
adb = startup.adb

def shell(command, check=True):
    return adb('shell', command, check=check)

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


assert os.getenv("GITHUB_REPOSITORY")=="Forever-Yf/Deepseek-Harness-Local-Android"
assert adb("get-serialno").startswith("emulator-") and shell("getprop ro.kernel.qemu")=="1"
assert shell("getprop ro.build.version.sdk")=="35" and not shell("pm path "+PKG, False)
print(adb("root"))
adb("wait-for-device")
assert shell("id -u")=="0"
out=Path('screens')
out.mkdir(exist_ok=True)
def capture(name):
    data=sp.check_output(['adb','exec-out','screencap','-p'])
    assert data.startswith(bytes.fromhex('89504e47'))
    (out/(name+'.png')).write_bytes(data)
def value(ns,key):
    return next((n for n in ns if key in label(n)),None)
def documents():
    for i in range(5):
        ns=nodes()
        save=find(ns,lambda n:label(n).lower() in ('save','保存') or rid(n)=='button1')
        if save is not None and any('documentsui' in n.get('package','') for n in ns): return save
    raise AssertionError(screen(ns))
for mode in ('before','after'):
    # Separate CI jobs use independent debug certificates. Compare fresh installs
    # in the disposable AVD with the same two synthetic workspaces.
    if mode=='after':
        assert 'Success' in adb('uninstall',PKG)
    assert 'Success' in adb('install',mode+'.apk')
    grant()
    for name in ('Alpha','Bravo'):
        sub='files/dsh-home/workspaces/'+name
        shell('run-as '+PKG+' mkdir -p '+sub)
        shell('run-as '+PKG+' sh -c '+q('echo '+name+' > '+sub+'/note.txt'))
        assert shell('run-as '+PKG+' cat '+sub+'/note.txt')==name
    for width in (320,412):
        print(mode,width)
        idle()
        shell('wm size '+str(width*2)+'x1600')
        time.sleep(1)
        ns=page()
        hit(find(ns, lambda n: rid(n)=='rowExportData'))
        if mode=='before':
            documents()
            capture(str(width)+'-before')
            shell('input keyevent 4')
            continue
        ns=nodes()
        print(screen(ns))
        assert any(label(n).lower() in ('continue','继续') for n in ns)
        capture(str(width)+'-after')
        for item in ('Alpha','Bravo'):
            row=value(ns,item)
            if row is None:
                shell('input swipe 300 980 300 600 420')
                ns=nodes()
                row=value(ns,item)
            assert row is not None and row.get('checked')=='true',screen(ns)
        hit(value(ns,'Bravo'))
        ns=nodes()
        assert value(ns,'Bravo').get('checked')=='false',screen(ns)
        if width==320:
            capture('320-selected')
            shell('input keyevent 4')
            continue
        capture('412-selected')
        hit(find(ns, lambda n:label(n).lower() in ('continue','继续')))
        hit(documents())
        for _ in range(20):
            time.sleep(1)
            found=shell("find /storage/emulated/0/Download /storage/emulated/0/Documents -name 'dsh-backup-*.zip' 2>/dev/null",False).splitlines()
            if not found: continue
            data=sp.check_output(['adb','exec-out','cat '+q(found[0])])
            if zipfile.is_zipfile(io.BytesIO(data)):break
        else:
            raise AssertionError((screen(nodes()),adb('logcat','-d','-s','DataExport:I','*:S')[-600:]))
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            print('ZIP entries',z.namelist())
            assert z.testzip() is None
            assert z.read('workspaces/Alpha/note.txt').strip()==b'Alpha'
            assert not any('Bravo' in path for path in z.namelist())
        print('PASS narrow and regular UI, default selection, one selected workspace exported and the other excluded.')
