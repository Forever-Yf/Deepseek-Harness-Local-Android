#!/usr/bin/env python3
"""Full APK smoke tests for the disposable CI emulator. Never run against a personal device."""
from contextlib import ExitStack
import http.client
import json
from pathlib import Path
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import subprocess as sp
import sys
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
    xml = adb("shell", "p=/data/local/tmp/dsh-rc6-ui.xml; rm -f $p; "
              "uiautomator dump $p >/dev/null && cat $p; rm -f $p", check=False)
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


def onboard():
    # On a fresh emulator the model wizard defaults to opening a browser
    # for sign-in. Select "later" and test Web before the Flutter handoff.
    # The previous APK has neither of these pages.
    for i in range(22):
        time.sleep(1.5)
        if i and resumed("MainActivity"):
            return
        if not resumed("OnboardingActivity"):
            print("Wizard waiting for activity", i, "native", resumed("NativeChatActivity"))
            continue
        nodes = ui_nodes()
        def matches(n, label):
            return any(n.get(attr, "").strip().casefold().split(",")[0] == label.casefold()
                       for attr in ("text", "content-desc"))
        later = next((n for n in nodes if matches(n, "Set up later") or matches(n, "稍后设置")), None)
        web = next((n for n in nodes if matches(n, "Web interface") or matches(n, "网页界面")), None)
        visible = [n.get("resource-id", "").split("/")[-1] for n in nodes if n.get("resource-id")]
        print("Wizard", i, "nodes", len(nodes), visible[:24], "later", later is not None,
              "web", web is not None, "checked", web.get("checked") if web is not None else None)
        if later is not None:
            tap(later)
            continue
        if web is not None:
            tap(web)
            time.sleep(0.5)
        elif any(by_id(nodes, name) is not None for name in
                 ("pageModel", "modelContainer", "pageInterface", "uiContainer")):
            # The bottom action may be below the fold on the 720x1600 AVD.
            adb("shell", "input", "swipe", 360, 1180, 360, 440, 350)
            continue
        button = by_id(nodes, "btnNext")
        if button is not None:
            print("Tap next", button.get("bounds"))
            tap(button)
        elif not nodes and i >= 2:
            # The cover may not return an idle window on a slow emulator.
            adb("shell", "input", "tap", 535, 1470)
    raise AssertionError("onboarding did not return to MainActivity")


def verify_native_chat():
    for _ in range(8):
        button = by_id(ui_nodes(), "btnNativeChat")
        if button is not None:
            print("Native chat action", button.get("bounds"))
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
        if _ % 10 == 0:
            print("Native ready", _, resumed("NativeChatActivity"), "fade events", logs.count("NativeChatFade"))
        if "backdrop released by flutter" in logs and resumed("NativeChatActivity"):
            print("PASS Web to Flutter chat handoff and content-ready callback", flush=True)
            return
    raise AssertionError("Flutter chat did not confirm its first content frame")


def assert_previous(occupied):
    for port in occupied:
        assert get(port) == (200, b"existing listener"), f"listener {port} was displaced"


def launch(occupied, first=False):
    print(f"Cold start, occupied ports {occupied}", flush=True)
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    if first:
        onboard()
    for _ in range(100 if first else 55):
        logs = adb("logcat", "-d", "-s", "EngineSupervisor", "AgentBridge", "DshWebView", "AndroidRuntime")
        ports = re.search(r"local ports: web=(\d+) bridge=(\d+)", logs)
        if _ % 10 == 0:
            print("Health poll", _, {s: logs.count(s) for s in ("local ports:", "plugin health: ok=true",
                  "engine healthy on :", "WebUI finished on :", "Process: app.dsh.mobile,", "engine exited")},
                  "native", resumed("NativeChatActivity"))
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


def main():
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "requires the CI emulator"
    candidate = sys.argv[1]
    previous = sys.argv[2] if len(sys.argv) > 2 else None
    workspace = "/sdcard/Download/DSH MOBILE/deepseek-harness/default-workspace"
    marker = f"'{workspace}/rc-upgrade-check.txt'"
    adb("install", "-r", previous or candidate)
    adb("shell", "appops", "set", PACKAGE, "MANAGE_EXTERNAL_STORAGE", "allow")
    adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
    if previous:
        launch((), first=True)
        for _ in range(30):
            if adb("shell", f"test -d '{workspace}' && echo ready", check=False) == "ready":
                break
            time.sleep(1)
        else:
            raise AssertionError("previous release failed to create a default workspace")
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", f"echo preserved > {marker}")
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
                    selected = launch(occupied, first=(i == 0))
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
                        verify_native_chat()
                    if previous and i == 1:
                        assert adb("shell", f"cat {marker}") == "preserved"
                        log = adb("logcat", "-d", "-s", "RuntimeInstaller")
                        assert f"runtime {version} already installed" in log, "bundled runtime not retained"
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
