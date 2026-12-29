#!/usr/bin/env python3
"""Full APK smoke tests for the disposable CI emulator. Never run against a personal device."""
from contextlib import ExitStack
import http.client
import json
import os
from pathlib import Path
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import subprocess as sp
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET

PACKAGE = "app.dsh.mobile"
HOST = "127.0.0.1"


def adb(*args, check=True):
    return sp.run(["adb", *map(str, args)], text=True, stdout=sp.PIPE, timeout=45,
                  errors="replace", check=check).stdout.strip()


class Sentinel(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"existing listener")

    def log_message(self, *args):
        pass


def get(port, path="/"):
    # Forward only to emulator loopback. Never print URLs, response bodies or tokens.
    local = int(adb("forward", "tcp:0", f"tcp:{port}"))
    try:
        conn = http.client.HTTPConnection(HOST, local, timeout=5)
        try:
            conn.request("GET", path)
            result = conn.getresponse()
            return result.status, result.read(2048)
        finally:
            conn.close()
    finally:
        adb("forward", "--remove", f"tcp:{local}")


def resumed(activity):
    top = adb("shell", "dumpsys", "activity", "activities")
    return any(f"{PACKAGE}/.{activity}" in s for s in top.splitlines()
               if "mResumedActivity:" in s or "topResumedActivity=" in s)


def ui_nodes():
    xml = adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
    if "<hierarchy" not in xml or "</hierarchy>" not in xml:
        return []
    root = ET.fromstring(xml[xml.index("<hierarchy"):xml.index("</hierarchy>") + 12])
    return [n for n in root.iter("node") if n.get("package") == PACKAGE]


def by_id(nodes, name):
    return next((n for n in nodes if n.get("resource-id") == f"{PACKAGE}:id/{name}"), None)


def tap(node):
    a, b, c, d = map(int, re.findall(r"-?\d+", node.attrib["bounds"]))
    assert a < c and b < d, "control is not visible"
    adb("shell", "input", "tap", (a + c) // 2, (b + d) // 2)


def view_bounds(node):
    if node is None:
        return None
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if match:
        left, top, right, bottom = map(int, match.groups())
        if right > left and bottom > top:
            return left, top, right, bottom
    return None


def tap_onboarding(page_id, target_id, *, timeout=30, scroll=False, selected_id=None):
    deadline = time.monotonic() + timeout
    state = {}
    while time.monotonic() < deadline:
        raw = adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        xml = re.search(r"<hierarchy\b.*?</hierarchy>", raw, re.S)
        nodes = {}
        if xml:
            try:
                nodes = {n.get("resource-id"): n for n in ET.fromstring(xml[0]).iter("node")}
            except ET.ParseError:
                pass

        page = nodes.get(f"{PACKAGE}:id/{page_id}")
        target = nodes.get(f"{PACKAGE}:id/{target_id}")
        selected = nodes.get(f"{PACKAGE}:id/{selected_id}")
        verified = selected_id is None or (selected is not None and selected.get("selected") == "true")
        enabled = target is not None and target.get("enabled") == "true"
        state = {"page_visible": page is not None, "target_enabled": enabled, "selection_ok": verified}
        if page is not None:
            bounds = view_bounds(target)
            if bounds and verified and enabled:
                left, top, right, bottom = bounds
                adb("shell", "input", "tap", (left + right) // 2, (top + bottom) // 2)
                return
            if target is None and scroll and page.get("scrollable") == "true":
                bounds = view_bounds(page)
                if bounds:
                    left, top, right, bottom = bounds
                    x, span = (left + right) // 2, bottom - top
                    adb("shell", "input", "swipe", x, top + span * 4 // 5, top + span // 4, 350)
        time.sleep(1)
    raise AssertionError(f"Onboarding did not reach enabled control {page_id}/{target_id}: {state}")


def onboard():
    # A WebUI document load alone does not prove the web client was selected or initialized.
    tap_onboarding("pageWelcome", "btnNext")
    tap_onboarding("pagePermissions", "btnNext")
    tap_onboarding("pageModel", "obModelLater", scroll=True)
    tap_onboarding("pageInterface", "obUiWeb", scroll=True)
    tap_onboarding("pageInterface", "btnNext", selected_id="obUiWeb")
    tap_onboarding("obDoneOverlay", "obDoneEnter", timeout=270)
    for _ in range(25):
        top = adb("shell", "dumpsys", "activity", "activities")
        resumed = (line for line in top.splitlines()
                   if "mResumedActivity:" in line or "topResumedActivity=" in line)
        if any(f"{PACKAGE}/.MainActivity " in line for line in resumed):
            print("Completed web onboarding without model sign-in", flush=True)
            return
        time.sleep(1)
    raise AssertionError("MainActivity did not take the foreground after web onboarding")


def onboard_legacy():
    # Previously shipped APKs lack obModelLater and obUiWeb IDs.
    # On a fresh emulator skip provider sign-in and select Web before the
    # Flutter handoff. Older releases leave the wizard automatically.
    for i in range(22):
        time.sleep(1.5)
        if i and resumed("MainActivity"):
            return
        if not resumed("OnboardingActivity"):
            continue
        nodes = ui_nodes()
        # beta.217 stays on the completion screen until a user explicitly
        # enters. Ignore the wizard controls underneath this overlay.
        enter = by_id(nodes, "obDoneEnter")
        if enter is not None:
            action = enter if enter.get("enabled") == "true" else by_id(nodes, "obDoneLater")
            if action is not None and action.get("enabled") == "true":
                tap(action)
            continue
        later = next((n for n in nodes if any(n.get(attr, "").strip().casefold() in
                      ("set up later", "稍后设置") for attr in ("text", "content-desc"))), None)
        web = next((n for n in nodes if n.get("content-desc", "").startswith(
                    ("Web interface,", "网页界面,"))), None)
        button = by_id(nodes, "btnNext")
        print(f"Wizard {i}: nodes={len(nodes)}, later={later is not None}, "
              f"web={web is not None}, next={button is not None}", flush=True)
        if later is not None:
            tap(later)  # also advances to the next page
            continue
        if web is not None:
            # markCard sets isSelected. MaterialCardView's own checked flag
            # is independent. Selecting Web again is idempotent.
            if web.get("selected") != "true":
                tap(web)
                time.sleep(0.5)
        elif any(by_id(nodes, name) is not None for name in
                 ("pageModel", "modelContainer", "pageInterface", "uiContainer")):
            # The bottom action may be below the fold on the 720x1600 AVD.
            adb("shell", "input", "swipe", 360, 1180, 360, 440, 350)
            continue
        if button is not None:
            tap(button)
    raise AssertionError("onboarding did not return to MainActivity")


def verify_native_chat():
    for _ in range(8):
        button = by_id(ui_nodes(), "btnNativeChat")
        if button is not None:
            tap(button)
            break
        time.sleep(1)
    else:
        raise AssertionError("native chat entry missing from the web toolbar")
    for _ in range(45):
        time.sleep(1)
        logs = adb("logcat", "-d", "-s", "NativeChatFade", "AndroidRuntime", "EngineSupervisor")
        for error in ("launch handoff failed:", "Process: app.dsh.mobile,", "engine exited"):
            assert error not in logs, error
        if "backdrop released by flutter" in logs and resumed("NativeChatActivity"):
            print("PASS Web to Flutter chat handoff and content-ready callback", flush=True)
            return
    raise AssertionError("Flutter chat did not confirm its first content frame")


def assert_previous(occupied):
    for port in occupied:
        assert get(port) == (200, b"existing listener"), f"listener {port} was displaced"


def launch(occupied, first=False, legacy=False):
    print(f"Cold start, occupied ports {occupied}", flush=True)
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    if first:
        if legacy:
            onboard_legacy()
        else:
            onboard()
    for _ in range(100 if first else 55):
        logs = adb("logcat", "-d", "-s", "EngineSupervisor", "AgentBridge", "DshWebView", "AndroidRuntime")
        ports = re.search(r"local ports: web=(\d+) bridge=(\d+)", logs)
        if ports and "plugin health: ok=true" in logs and "engine healthy on :" in logs and "WebUI finished on :" in logs:
            break
        if "Process: app.dsh.mobile," in logs or "plugin health: ok=false" in logs:
            break
        time.sleep(2)
    # Report only safe diagnostic counters, never raw logcat or UI contents.
    print("Boot diagnostics", {s: logs.count(s) for s in (
        "local ports:", "plugin health: ok=true", "plugin health: ok=false",
        "engine healthy on :", "WebUI finished on :", "boot step", "Process: app.dsh.mobile,",
        "render process gone", "supervision failure", "engine exited", "EADDRINUSE")}, flush=True)
    assert ports, "engine did not launch"
    web, bridge = map(int, ports.groups())
    print(f"Effective web={web}, bridge={bridge}", flush=True)
    assert web != bridge and web not in occupied and bridge not in occupied
    assert (web == 3080) == (3080 not in occupied)
    assert (bridge == 3083) == (3083 not in occupied)
    assert "plugin health: ok=true" in logs and "plugin health: ok=false" not in logs
    assert f"engine healthy on :{web}" in logs
    assert f"WebUI finished on :{web}" in logs
    assert get(web)[0] == 401, "web endpoint did not require authentication"
    assert get(bridge, "/dev/ping")[0] == 403, "device bridge did not require its token"
    assert_previous(occupied)
    time.sleep(4)
    assert adb("shell", "pidof", PACKAGE)
    logs = adb("logcat", "-d", "-s", "EngineSupervisor", "DshWebView", "AndroidRuntime")
    for problem in ("engine exited", "render process gone: crashed=true", "Process: app.dsh.mobile,"):
        assert problem not in logs, problem
    return web, bridge


def registry_snapshot(version):
    """Read only the synthetic account on a disposable CI emulator."""
    assert os.environ.get("GITHUB_ACTIONS") == "true" and adb("get-serialno").startswith("emulator-")
    path = f"/data/user/0/{PACKAGE}/files/dsh-home/storages/workspace.json"
    for _ in range(30):
        raw = adb("shell", f"test -f {path} && cat {path}", check=False)
        if raw:
            doc = json.loads(raw)
            if (doc["unit"]["version"] == version and doc.get("global") and
                    doc["global"].get("workspaceIds") and not doc["global"].get("pendingMutation")):
                return doc
        time.sleep(1)
    raise AssertionError(f"Workspace v{version} was not initialized")


def verify_workspace_upgrade(before, after):
    assert before["unit"]["version"] in (2, 3) and after["unit"]["version"] == 3
    order = before["global"]["workspaceIds"]
    assert order and [wid for wid in after["global"]["workspaceIds"] if wid in order] == order
    environments = set()
    for wid in order:
        old = before["tables"]["workspaces"][wid]
        new = after["tables"]["workspaces"][wid]
        env = new["defaultEnvironmentId"]
        assert env and env not in environments
        environments.add(env)
        resources = after["tables"]["environments"][env]["resources"]
        if before["unit"]["version"] == 3:
            assert env == old["defaultEnvironmentId"]
            assert resources == before["tables"]["environments"][env]["resources"]
        else:
            assert resources[0] == {"kind": "dir", "path": old["path"]}
        assert set(old["sessionIds"]) <= set(new["sessionIds"])
    print("PASS workspace upgrade to v3, retained directories and membership", len(order), flush=True)


PATCH_DATA = f"/data/user/0/{PACKAGE}"
PATCH_PATH = "engine/lib/node_modules/ci-local-patch-599.txt"
PATCH_TEXT = "example-local-engine-change"


def seed_engine_patch(source_code):
    """Only use the synthetic account in the signed 599 through 605 upgrade emulator jobs."""
    assert os.environ.get("GITHUB_ACTIONS") == "true" and adb("get-serialno").startswith("emulator-")
    assert adb("shell", "id", "-u") == "0"
    assert source_code in ("599", "600", "601", "602", "603", "604", "605")
    assert f"versionCode={source_code} " in adb("shell", "dumpsys", "package", PACKAGE)
    baseline = f"{PATCH_DATA}/files/engine/.runtime-fingerprints-v1.gz"
    has_baseline = adb("shell", f"if test -s {baseline}; then echo yes; else echo no; fi")
    assert has_baseline == ("yes" if source_code in ("600", "601", "602", "603", "604", "605") else "no"), (source_code, has_baseline)
    path = f"{PATCH_DATA}/files/{PATCH_PATH}"
    adb("shell", f"test ! -e {path} && echo {PATCH_TEXT} > {path} && chmod 644 {path}")
    assert adb("shell", "cat", path) == PATCH_TEXT


def verify_engine_patch(version, source_code, previous_version):
    """Check the archive after the replacement runtime has passed its health check."""
    root = f"{PATCH_DATA}/files/engine"
    assert adb("shell", f"test -f {root}/.runtime-fingerprints-v1.gz && "
               f"test ! -e {PATCH_DATA}/files/{PATCH_PATH} && echo clean") == "clean"
    directory = f"{PATCH_DATA}/no_backup/runtime-patches"
    files = adb("shell", "ls", "-1", directory).splitlines()
    archives = [f for f in files if re.fullmatch(r"dsh-engine-[A-Za-z0-9_-]{43}\.zip", f)]
    assert len(archives) == 1, "expected one saved set of engine edits"
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "changes.zip"
        adb("pull", f"{directory}/{archives[0]}", path)
        with zipfile.ZipFile(path) as saved:
            assert saved.read(PATCH_PATH) == (PATCH_TEXT + "\n").encode()
            manifest = json.loads(saved.read("manifest.json"))
            strategy = {"599": "incoming", "600": "installed", "601": "installed", "602": "installed", "603": "installed", "604": "installed", "605": "installed"}[source_code]
            assert manifest["source"] == previous_version and manifest["target"] == version
            assert manifest["comparedTo"] == strategy, (source_code, manifest["comparedTo"])
            assert all(name == "manifest.json" or name.startswith("engine/") for name in saved.namelist())
    print(f"PASS preserved a {source_code} local engine edit without activating it ({strategy})", flush=True)


def visible_splash_actions(view_dump):
    """Read the activity's live view bounds without waiting for timer ticks to stop."""
    bounds = {}
    stack = []
    for line in view_dump.splitlines():
        if "View Hierarchy:" in line:
            stack.clear()
            continue
        node = re.match(r"^(\s*)[^ ]+\{[0-9a-fA-F]+ ([VIG]).*? (-?\d+),(-?\d+)-(-?\d+),(-?\d+)(?: |})", line)
        if node is None:
            continue
        indent = len(node[1])
        while stack and stack[-1][0] >= indent:
            stack.pop()
        _, left, top, visible = stack[-1] if stack else (0, 0, 0, True)
        x, y, r, b = map(int, node.groups()[2:])
        visible = visible and node[2] == "V" and x < r and y < b
        stack.append((indent, left+x, top+y, visible))
        key = re.search(r":id/(splashLogs|splashMaintenance)\b", line)
        if visible and key is not None:
            bounds[key[1]] = (left+(x+r)//2, top+(y+b)//2)
    return bounds


def verify_cold_start_recovery():
    """Exercise real pre-HTTP failures only on the disposable signed upgrade emulator."""
    assert os.environ.get("GITHUB_ACTIONS") == "true" and adb("get-serialno").startswith("emulator-")
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1" and adb("shell", "id", "-u") == "0"
    root = f"{PATCH_DATA}/files/engine"
    entry = f"{root}/lib/node_modules/@deepseek-ai/dsh/lib/bin.js"
    saved = f"{PATCH_DATA}/cache/ci-631-original.js"
    adb("shell", "am", "force-stop", PACKAGE)
    adb("logcat", "-c")
    adb("shell", f"test -s {entry} && test ! -e {saved} && cp {entry} {saved}")
    # Fail once. The next attempt will stay alive without opening a port, so
    # the log button and the 45 s watchdog can be checked before auto-recovery.
    exited = "engine stopped before HTTP readiness: exitCode=77"
    timeout = "engine HTTP readiness timeout after 45000ms"
    def wait_log(marker, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            lines = adb("logcat", "-d", "-s", "EngineSupervisor", "DshWebView", "AndroidRuntime")
            assert "Process: app.dsh.mobile," not in lines, "Android app crashed"
            if marker in lines:
                return lines
            time.sleep(0.2)
        raise AssertionError("Missing startup event: " + marker)

    try:
        adb("shell", f"echo 'process.exit(77)' > {entry}")
        adb("shell", "am", "start", "-n", PACKAGE + "/.MainActivity")
        wait_log(exited, 50)
        adb("shell", f"echo 'setInterval(() => {{}}, 1000)' > {entry}")
        wait_log("startup retry visible attempt=", 15)
        # uiautomator dump requires a quiet UI. The splash clock ticks every
        # 250 ms; use the actual on-screen Android view tree during this phase.
        for _ in range(15):
            view_dump = adb("shell", "dumpsys", "activity", "top")
            controls = visible_splash_actions(view_dump)
            if "splashLogs" in controls and "splashMaintenance" in controls:
                break
            time.sleep(0.4)
        else:
            for line in view_dump.splitlines():
                if ":id/splash" in line:
                    print("Startup view", line.strip().split("}", 1)[0][:175])
            raise AssertionError("Expected recovery controls on the cold-start screen")
        print("PASS visible recovery actions", controls, flush=True)
        adb("shell", "input", "tap", *controls["splashLogs"])
        for _ in range(15):
            if resumed("LogViewerActivity"):
                break
            time.sleep(0.4)
        else:
            raise AssertionError("Could not open startup diagnostics")
        # ActivityManager can report resumed before the window receives input focus.
        # Wait for the log viewer to be drawn, then use its own Back control.
        for _ in range(8):
            back = by_id(ui_nodes(), "btnBack")
            if back is not None and resumed("LogViewerActivity"):
                tap(back)
                break
        else:
            raise AssertionError("Log viewer did not draw its Back button")
        for _ in range(30):
            if resumed("MainActivity"):
                break
            time.sleep(0.3)
        else:
            raise AssertionError("Log viewer did not return to the startup screen")
        print("PASS opened diagnostics and returned to MainActivity", flush=True)
        wait_log(timeout, 85)
    finally:
        # Keep the original inode, mode and SELinux label.
        adb("shell", f"cat {saved} > {entry} && cmp {saved} {entry} && rm {saved}")
    lines = wait_log("WebUI finished on :", 90)
    assert lines.index(exited) < lines.index(timeout) < lines.index("WebUI finished on :")
    assert lines.count("startup retry visible attempt=") >= 2
    assert "engine healthy on :" in lines and "plugin health: ok=true" in lines
    for name in ("boot.log", "engine.log"):
        for reason in (exited, timeout):
            assert adb("shell", f"grep -Fq '{reason}' {root}/{name} && echo ok") == "ok"
    time.sleep(4)
    if not resumed("MainActivity"):
        active = adb("shell", "dumpsys", "activity", "activities")
        print("Foreground after recovery", [x[:155] for x in active.splitlines()
            if "mResumedActivity:" in x or "topResumedActivity=" in x])
        raise AssertionError("MainActivity lost focus after startup recovery")
    assert not visible_splash_actions(adb("shell", "dumpsys", "activity", "top"))
    print("PASS cold exit and HTTP timeout: visible recovery, logs and automatic WebUI restart", flush=True)


def main():
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "requires the CI emulator"
    candidate = sys.argv[1]
    previous = sys.argv[2] if len(sys.argv) > 2 else None
    workspace = "/sdcard/Download/DSH MOBILE/deepseek-harness/default-workspace"
    marker = f"'{workspace}/rc-upgrade-check.txt'"
    adb("install", "-r", previous or candidate)
    adb("shell", "appops", "set", PACKAGE, "MANAGE_EXTERNAL_STORAGE", "allow")
    adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
    original = None
    source_code = os.environ.get("VERIFY_ENGINE_PATCH", "")
    verify_patch = bool(source_code)
    assert not verify_patch or (previous and source_code in ("599", "600", "601", "602", "603", "604", "605")), "expected signed 599 through 605 APK"
    if previous:
        from597 = os.environ.get("VERIFY_WORKSPACE_04") == "from597" or verify_patch
        launch((), first=True, legacy=not from597)
        for _ in range(30):
            if adb("shell", f"test -d '{workspace}' && echo ready", check=False) == "ready":
                break
            time.sleep(1)
        else:
            raise AssertionError("previous release failed to create a default workspace")
        if os.environ.get("VERIFY_WORKSPACE_04") == "1" or from597:
            assert os.environ.get("GITHUB_ACTIONS") == "true" and adb("get-serialno").startswith("emulator-")
            adb("root")
            adb("wait-for-device")
            assert adb("shell", "id", "-u") == "0"
            original = registry_snapshot(3 if from597 else 2)
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", f"echo preserved > {marker}")
        if verify_patch:
            with zipfile.ZipFile(previous) as apk:
                previous_version = json.loads(apk.read("assets/runtime/MANIFEST.json"))["runtime"]["version"]
            seed_engine_patch(source_code)
        adb("install", "-r", candidate)
        with zipfile.ZipFile(candidate) as apk:
            manifest = json.loads(apk.read("assets/runtime/MANIFEST.json"))
            version = manifest["runtime"]["version"]
        gradle = (Path(__file__).resolve().parents[1] / "app/build.gradle.kts").read_text(encoding="utf-8")
        code = re.search(r"^\s*versionCode\s*=\s*(\d+)\b", gradle, re.MULTILINE)
        assert code and f"versionCode={code[1]} " in adb("shell", "dumpsys", "package", PACKAGE)
    with ThreadingHTTPServer((HOST, 0), Sentinel) as httpd:
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        cases = ((), (3080,), (3083,), (3080, 3083), (3080, 3083, 13080, 13083))
        try:
            for i, occupied in enumerate(cases):
                adb("shell", "am", "force-stop", PACKAGE)
                time.sleep(2)
                with ExitStack() as listeners:
                    for port in occupied:
                        adb("reverse", "--no-rebind", f"tcp:{port}", f"tcp:{httpd.server_port}")
                        listeners.callback(adb, "reverse", "--remove", f"tcp:{port}", check=False)
                    assert_previous(occupied)
                    selected = launch(occupied, first=(i == 0 and not previous))
                    if i == 0:
                        # The web client itself must call initializeDefault, beyond a 401 probe.
                        directory = f"'{workspace}'"
                        for _ in range(30):
                            if adb("shell", f"test -d {directory} && echo populated", check=False) == "populated":
                                print("Web client created the default workspace", flush=True)
                                break
                            time.sleep(1)
                        else:
                            raise AssertionError("default workspace not found")
                        if original:
                            verify_workspace_upgrade(original, registry_snapshot(3))
                        if verify_patch:
                            verify_engine_patch(version, source_code, previous_version)
                        # Opening native chat changes the persisted default. Exercise the
                        # Web recovery path first, then verify the native handoff.
                        if source_code == "605":
                            verify_cold_start_recovery()
                        verify_native_chat()
                    if previous and i == 1:
                        assert adb("shell", f"cat {marker}") == "preserved"
                        log = adb("logcat", "-d", "-s", "RuntimeInstaller")
                        assert f"runtime {version} already installed" in log, "bundled runtime not retained"
                        if original:
                            verify_workspace_upgrade(original, registry_snapshot(3))
                        print("PASS signed upgrade, workspace file and bundled runtime retained", version)
                    if occupied == (3080, 3083):
                        adb("shell", "am", "force-stop", PACKAGE)
                        time.sleep(2)
                        assert_previous(occupied)
                        assert launch(occupied) == selected, "restart changed the origin"
                    print("PASS", occupied, flush=True)
        finally:
            httpd.shutdown()


if __name__ == "__main__":
    main()
