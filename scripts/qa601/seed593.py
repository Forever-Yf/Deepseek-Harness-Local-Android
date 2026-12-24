"""Synthetic DSH v4 conversations for disposable Android 15 backup round trips."""
from pathlib import Path
import base64
import hashlib
import json
import re

REGISTRY = "storages/workspace.json"
WID = "ec040d69-9f18-44bb-8169-0d7f808fed9d"
IDS = ["session-593fd4c5-af16-47b4-b7dc-6c24dd4e5671", "session-593fd4c5-af16-47b4-b7dc-6c24dd4e5672"]
PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAMAAAADCAIAAADZSiLoAAAACXBIWXMAAAPoAAAD6AG1e1JrAAAAEElEQVQImWNIWlsBQQxYWADNiQ3AWj4j2QAAAABJRU5ErkJggg==")
FILE = "DSH 593 合成测试文件\n第二行，保留空格 与 Unicode。\n".encode()
NAME = "记录 593.txt"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode(value):
    return (json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


def key(path):
    path = re.sub(r"[/\\:]+", "-", path).lstrip("-") or "root"
    units = path.encode("utf-16-le")
    chars = [chr(int.from_bytes(units[i:i+2], "little")) for i in range(0, len(units), 2)]
    s = "".join(c if re.fullmatch("[A-Za-z0-9._-]", c) else "~%04X" % ord(c) for c in chars)
    return "--" + s[:251] + "--"


def frame(body):
    # Single-segment Zstandard raw block. No external compressor needed.
    assert 0 < len(body) < 65792
    desc = bytes((32,len(body))) if len(body)<256 else b"\x60"+(len(body)-256).to_bytes(2,"little")
    return b"\x28\xb5\x2f\xfd"+desc+(len(body)*8+1).to_bytes(3,"little")+body


def build(root: Path, home: str, workspace: str, *, omit_second_title=False, template=None):
    """Write relative to root. Do not create the legacy dsh-home/workspaces tree."""
    root = Path(root)
    cwd = workspace.rstrip("/")
    assert cwd.startswith("/")
    def put(name, data):
        path = root / name
        path.parent.mkdir(exist_ok=True, parents=True)
        path.write_bytes(data)

    image = sha(PNG)
    doc = sha(FILE)
    blobs = {f"attachments/v1/objects/{image[:2]}/{image}": PNG,
             f"attachments/v1/file-objects/{doc[:2]}/{doc}": FILE,
             f"attachments/v1/files/{doc[:2]}/{doc}/{NAME}": FILE}
    for path, data in blobs.items():
        put(path, data)
    refs = [
        dict(type="image", attachment=dict(attachmentId="sha256:"+image, mediaType="image/png",
             bytes=len(PNG), width=3, height=3, name="图593.png")),
        dict(type="file", attachment=dict(attachmentId="sha256:"+doc, name=NAME, bytes=len(FILE))),
    ]
    group = "备份 593 · 合成工作区"
    info = dict(home=str(home), workspace=cwd, group=group, wid=WID, ids=IDS,
                registry=REGISTRY, sessions=[], attachments={p:sha(v) for p,v in blobs.items()})
    for i, sid in enumerate(IDS):
        created = 1797609600000 + i*60000
        title = ["置顶 593 · 图文附件", "归档 593 · 多帧日志"][i]
        msg = ["请保留图片和文件，正文一。\n换行 593-A sha256:"+sha(b"private file in excluded workspace"), "归档后的第二条消息 593-B，保留中文和 😊。"][i]
        head = dict(type="session", version=4, id=sid, createdAt=created, cwd=cwd, isSeeded=False, delegationDepth=0)
        # Follow the v4 event order in DSH's synthetic-history benchmark.
        # A completed turn always carries a structured completion reason.
        lines = [head] + [dict(x) for x in (template or [])[1:]
                           if x['type'] in ('permission/preset','sandbox/mode','approval/policy')]
        if template: lines[0]={**template[0],**head}
        def append(kind,data,surface=False):
            seq=len(lines)-1
            event=dict(type=kind,seq=seq,time=created+1+seq,data=data)
            if surface: event['surfaceOp']='append'
            lines.append(event)
            return seq
        def mid(n):
            return f'593fd4c5-af16-47b4-b7dc-6c24dd4e56{i}{n}'
        step=dict(turn=1,step=1)
        append('turn/start',dict(turn=1))
        append('step/start',step)
        append('system/message',dict(**step,message=dict(id=mid(0),role='system',content=[],source=dict(kind='system-prompt'))),True)
        user=append('user/message',dict(id=mid(1),role="user",source=dict(kind="user"),
                    content=[dict(type="text",text=msg)] + (refs if i==0 else [])),True)
        append('session/title',dict(title=title,messageSeqs=[user],source=dict(kind='fallback')))
        answer=dict(id=mid(2),role='assistant',source=dict(kind='model',provider='deepseek-official',model='deepseek-v4-flash'),
                    content=[dict(type='text',text='测试回复完整保留')])
        append('assistant/message',dict(**step,stream=[],message=answer,usage=dict(inputTokens=31,outputTokens=7)),True)
        append('step/end',step)
        append('turn/end',dict(turn=1,reason=dict(kind='completed')))
        endseq=lines[-1]['seq']
        prompt=next(line['time'] for line in lines if line['type']=='user/message')
        raw = b"".join(frame(encode(x)) for x in lines) if i else frame(encode(lines[0])) + frame(b"".join(map(encode,lines[1:])))
        log = f"sessions/{key(cwd)}/{sid}/session.v4.jsonl.zstd"
        put(log, raw)
        cache = f"storages/session_projcache/sessions/{sid}.json"
        ident = dict(formatVersion=4, createdAt=created, cwd=cwd, isSeeded=False, inheritedEventCount=0)
        rows = dict(title=dict(ver=1,seq=endseq,val=title),
                    sessionListMetadata=dict(ver=1,seq=endseq,val=dict(blank=False,lastPromptAt=prompt)))
        cached = not (i and omit_second_title)
        if cached:
            put(cache, encode(dict(version=7, record=dict(identity=ident,rows=rows))))
        info["sessions"].append(dict(id=sid,log=log,sha256=sha(raw),cache=cache,cached=cached,
                                     title=title,message=msg,created=created,seq=endseq,prompt=prompt))
    row = dict(path=cwd,title=group,sessionIds=IDS,
               createdAt="2026-12-18T16:00:00.000Z",updatedAt="2026-12-18T16:02:00.000Z")
    flags = dict(initialized=True, workspaceIds=[WID],defaultWorkspaceId=WID,
                 pinnedSessionIds=IDS[:1],archivedSessionIds=IDS[1:])
    put(REGISTRY, encode({"unit":{"name":"workspace","version":2},"global":flags,
                          "tables":{"workspaces":{WID:row}}}))
    return info


def verify(expected, read, *, archive=False, allow_existing=False):
    """read(relative_path) -> bytes. For example verify(expected, zip_file.read, archive=True)."""
    def require(ok, what):
        if not ok:
            raise AssertionError("DSH 593 mismatch: " + what)
    for path, digest in expected["attachments"].items():
        require(sha(read(path)) == digest, "attachment "+path)
    for s in expected["sessions"]:
        require(sha(read(s["log"])) == s["sha256"], "complete v4 log and body "+s["id"])
        if archive and not s["cached"]:
            continue
        cache = json.loads(read(s["cache"]))
        ident = cache["record"]["identity"]
        rows = cache["record"]["rows"]
        require(cache["version"]==7 and ident["formatVersion"]==4 and
                ident["cwd"]==expected["workspace"] and ident["createdAt"]==s["created"], "title identity")
        require(rows["title"]["val"]==s["title"] and rows["title"]["seq"]==s["seq"], "title")
        meta = rows["sessionListMetadata"]["val"]
        require(meta["blank"] is False and meta["lastPromptAt"]==s["prompt"], "list metadata")
    r = json.loads(read(expected["registry"]))
    version = r["unit"]["version"]
    require(r["unit"]["name"]=="workspace" and version in (2,3), "registry version")
    if version == 3:
        environments = r["tables"]["environments"]
        rows = r["tables"]["workspaces"]
        require(set(environments) == {row['defaultEnvironmentId'] for row in rows.values()}, "environment ownership")
        for row in rows.values():
            require('path' not in row, "unmigrated directory")
            env = environments[row["defaultEnvironmentId"]]
            require(all(d["kind"]=="dir" for d in env["resources"]), "resource kinds")
            row["path"] = env["resources"][0]["path"]
    global_ = r["global"]
    table = r["tables"]["workspaces"]
    found = [wid for wid, row in table.items() if row["path"]==expected["workspace"]]
    require(len(found)==1 and global_["workspaceIds"].count(found[0])==1, "workspace path and order")
    row = table[found[0]]
    if not allow_existing:
        require(found[0]==expected["wid"] and row["title"]==expected["group"], "workspace identity")
        require(global_["defaultWorkspaceId"]==expected["wid"], "default workspace")
    first,second=expected["ids"]
    for sid in (first,second):
        require(row["sessionIds"].count(sid)==1 and
                sum(item["sessionIds"].count(sid) for item in table.values())==1, "membership "+sid)
    for key_, sid, other in (("pinnedSessionIds",first,second),("archivedSessionIds",second,first)):
        require(global_[key_].count(sid)==1 and other not in global_[key_], key_)
    return True
