#!/usr/bin/env python3
"""
End-to-end test of Mousedroid+ on an Android emulator.

A fake PC server (same protocol as the real Mousedroid server: TCP for the
connection, UDP for input events) runs on the CI machine, the app connects to
it at 10.0.2.2, and real multi-touch is injected with sendevent.

Checks:
  hold_left_edge / hold_left_center  Left held with one finger while another
                                     finger moves on the touchpad -> the server
                                     must get DOWN, then MOVEs, then UP.
  back / forward                     the two new tiles send Alt+Left / Alt+Right.
  reconnect                          app goes to background, server drops the
                                     connection, app is reopened -> it connects
                                     again by itself and stays on the touchpad.
  scan                               the camera sees ip-poster.png (put in the
                                     emulator's virtual scene by the workflow),
                                     the app reads 10.0.2.2 from it, connects
                                     after a tap and saves it on the list.
  find_nothing / find / find_choice  "Find computer" with 0, 1 and 2 computers
                                     answering in the network.
  find_new_address                   the app is opened, the computer isn't at the
                                     last address anymore -> found by itself.
  network_not_ready                  the network starts to work a moment after
                                     the app was opened.

Usage: e2e_test.py <apk> <label> [--informational]
Results are printed as GitHub annotations.
"""
import base64
import io
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

PKG = "com.darusc.mousedroid.plus"
PORT = 6969
SCAN_TIMEOUT = 150
DOWN, UP, MOVE, KEYPRESS = 0x03, 0x04, 0x05, 0x07
NAMES = {0x01: "LCLICK", 0x02: "RCLICK", DOWN: "DOWN", UP: "UP", MOVE: "MOVE",
         0x06: "SCROLL", KEYPRESS: "KEY", 0x08: "HSCROLL", 0x09: "ZOOM", 0x0A: "MEDIA"}

packets = []      # (time, bytes) received over UDP
connections = []  # (time, socket, device details)
silent = []       # connections closed without sending the device details
lock = threading.Lock()


# ---------------------------------------------------------------- fake server
def tcp_server():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    srv.listen(5)
    while True:
        conn, addr = srv.accept()
        conn.settimeout(3)
        try:
            details = conn.recv(256).decode(errors="replace")
        except Exception:
            details = ""
        if not details:
            silent.append(addr)  # the real server crashes in this situation
        conn.settimeout(None)
        with lock:
            connections.append((time.time(), conn, details))
        print(f"[server] TCP connection #{len(connections)} from {addr}: {details!r}", flush=True)


def udp_server():
    srv = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    while True:
        data, _ = srv.recvfrom(256)
        with lock:
            packets.append((time.time(), data))


# ---------------------------------------------------------------- adb helpers
def adb(*args, timeout=120):
    r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    return r.stdout + r.stderr


def sh(cmd, timeout=120):
    return adb("shell", cmd, timeout=timeout)


def wait_for(cond, timeout, step=0.5):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(step)
    return cond()


def ui_nodes():
    sh("uiautomator dump /sdcard/ui.xml")
    xml = sh("cat /sdcard/ui.xml")
    start = xml.find("<hierarchy")
    nodes = {}
    if start < 0:
        return nodes
    try:
        root = ET.fromstring(xml[start:xml.rfind("</hierarchy>") + len("</hierarchy>")])
    except ET.ParseError:
        return nodes
    for n in root.iter("node"):
        rid = n.get("resource-id", "")
        if ":id/" in rid:
            b = [int(v) for v in re.findall(r"-?\d+", n.get("bounds", ""))]
            if len(b) == 4:
                nodes[rid.split(":id/")[1]] = b
    return nodes


def center(b):
    return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2


def touch_devices():
    """All multi-touch input devices (the emulator has one per possible display)."""
    out = sh("getevent -lp")
    devs = []
    for block in out.split("add device")[1:]:
        if "ABS_MT_POSITION_X" not in block:
            continue
        dev = re.search(r"(/dev/input/event\d+)", block).group(1)
        name = (re.search(r'name:\s*"([^"]*)"', block) or [None, "?"])[1]
        mx = int(re.search(r"ABS_MT_POSITION_X[^\n]*?max (\d+)", block).group(1))
        my = int(re.search(r"ABS_MT_POSITION_Y[^\n]*?max (\d+)", block).group(1))
        devs.append((dev, mx, my, "ABS_MT_PRESSURE" in block, "ABS_MT_SLOT" in block, name))
    return devs


def tap(td, size, xy):
    dev, mx, my, has_pressure = td[0], td[1], td[2], td[3]
    w, h = size
    x, y = int(xy[0] * mx / max(w - 1, 1)), int(xy[1] * my / max(h - 1, 1))
    p = f"sendevent {dev} 3 58 60; " if has_pressure else ""
    sh(f"sendevent {dev} 3 47 0; sendevent {dev} 3 57 200; sendevent {dev} 3 53 {x}; "
       f"sendevent {dev} 3 54 {y}; {p}sendevent {dev} 1 330 1; sendevent {dev} 0 0 0; sleep 0.05; "
       f"sendevent {dev} 3 47 0; sendevent {dev} 3 57 -1; sendevent {dev} 1 330 0; sendevent {dev} 0 0 0")


def find_touch_device(size, probe_xy):
    """Tap the Middle button through each device; the one that reaches the app is the screen."""
    devs = touch_devices()
    print("[touch] candidates:", [(d[0], d[5]) for d in devs], flush=True)
    for td in devs:
        t0 = time.time()
        tap(td, size, probe_xy)
        time.sleep(1.0)
        if any(p and p[0] == 0x02 for p in packets_since(t0)):  # Middle -> RCLICK on the server
            return td
    raise RuntimeError("no input device reaches the app: " + str([(d[0], d[5]) for d in devs]))


def screen_size():
    out = sh("wm size")
    m = re.findall(r"(\d+)x(\d+)", out)
    w, h = m[-1]
    return int(w), int(h)


def hold_left_and_drag(td, size, hold_xy, pad_xy, steps=15, dx=25):
    """Finger 0 holds Left, finger 1 moves on the touchpad (multi-touch protocol B)."""
    dev, mx, my, has_pressure = td[0], td[1], td[2], td[3]
    w, h = size

    def sx(x):
        return int(x * mx / max(w - 1, 1))

    def sy(y):
        return int(y * my / max(h - 1, 1))

    cmds = []

    def ev(t, c, v):
        cmds.append(f"sendevent {dev} {t} {c} {v}")

    def syn():
        ev(0, 0, 0)

    hx, hy = hold_xy
    px, py = pad_xy
    # finger 0 down on Left
    ev(3, 47, 0); ev(3, 57, 100); ev(3, 53, sx(hx)); ev(3, 54, sy(hy))
    if has_pressure:
        ev(3, 58, 60)
    ev(1, 330, 1); syn()
    cmds.append("sleep 0.7")  # longer than the side menu's 160 ms "peek" delay
    # finger 1 down on the touchpad
    ev(3, 47, 1); ev(3, 57, 101); ev(3, 53, sx(px)); ev(3, 54, sy(py))
    if has_pressure:
        ev(3, 58, 60)
    syn()
    cmds.append("sleep 0.1")
    for i in range(1, steps + 1):
        ev(3, 47, 1); ev(3, 53, sx(px + i * dx)); syn()
        cmds.append("sleep 0.03")
    cmds.append("sleep 0.2")
    # lift touchpad finger, then Left finger
    ev(3, 47, 1); ev(3, 57, -1); syn()
    cmds.append("sleep 0.2")
    ev(3, 47, 0); ev(3, 57, -1); ev(1, 330, 0); syn()
    out = sh("; ".join(cmds), timeout=180)
    if "Permission denied" in out or "could not open" in out:
        raise RuntimeError("sendevent failed: " + out[:300])


def drag_only(td, size, pad_xy, steps=15, dx=25):
    """Control: one finger moving on the touchpad, nothing held."""
    dev, mx, my, has_pressure = td[0], td[1], td[2], td[3]
    w, h = size
    sx = lambda x: int(x * mx / max(w - 1, 1))
    sy = lambda y: int(y * my / max(h - 1, 1))
    px, py = pad_xy
    c = [f"sendevent {dev} 3 47 0", f"sendevent {dev} 3 57 300", f"sendevent {dev} 3 53 {sx(px)}",
         f"sendevent {dev} 3 54 {sy(py)}"] + ([f"sendevent {dev} 3 58 60"] if has_pressure else []) + \
        [f"sendevent {dev} 1 330 1", f"sendevent {dev} 0 0 0", "sleep 0.1"]
    for i in range(1, steps + 1):
        c += [f"sendevent {dev} 3 47 0", f"sendevent {dev} 3 53 {sx(px + i * dx)}", f"sendevent {dev} 0 0 0", "sleep 0.03"]
    c += [f"sendevent {dev} 3 47 0", f"sendevent {dev} 3 57 -1", f"sendevent {dev} 1 330 0", f"sendevent {dev} 0 0 0"]
    sh("; ".join(c), timeout=180)


def timed(t0):
    with lock:
        return " ".join(f"{NAMES.get(p[0], hex(p[0]))}@{t - t0:.2f}" for t, p in packets if t >= t0 and p)[:400]


def mdlog():
    out = adb("logcat", "-d", "-s", "MDTEST:D")
    lines = [l.split("MDTEST", 1)[-1].lstrip(": ") for l in out.splitlines() if "MDTEST" in l]
    # collapse repeated MOVE lines
    res = []
    for l in lines:
        key = l.split(" id")[0] if l.startswith("win ACTION_MOVE") else l.split(" dx=")[0] if l.startswith("scroll") else l
        if res and res[-1][0] == key:
            res[-1][1] += 1
        else:
            res.append([key, 1, l])
    return "\n".join(f"  {r[2]}" + (f"   (x{r[1]})" if r[1] > 1 else "") for r in res)


def packets_since(t0):
    with lock:
        return [p for t, p in packets if t >= t0]


def summarize(pk):
    seq = []
    for p in pk:
        name = NAMES.get(p[0], hex(p[0])) if p else "?"
        if seq and seq[-1][0] == name:
            seq[-1][1] += 1
        else:
            seq.append([name, 1])
    return " ".join(n if c == 1 else f"{n}x{c}" for n, c in seq)


def analyze_drag(pk):
    codes = [p[0] for p in pk if p]
    if DOWN not in codes:
        return False, "no DOWN"
    i = codes.index(DOWN)
    rest = codes[i + 1:]
    j = rest.index(UP) if UP in rest else len(rest)
    moves_while_down = sum(1 for c in rest[:j] if c == MOVE)
    ok = moves_while_down >= 5 and UP in rest
    return ok, f"moves while held={moves_while_down}, released={'yes' if UP in rest else 'NO'}"


def seed_prefs(address="10.0.2.2"):
    xml = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
           f'    <string name="wifi_address">{address}</string>\n'
           '    <string name="wifi_name">CI-PC</string>\n'
           '    <boolean name="auto_reconnect" value="true" />\n</map>\n')
    b64 = base64.b64encode(xml.encode()).decode()
    return sh(f"run-as {PKG} sh -c 'mkdir -p shared_prefs && echo {b64} | base64 -d > shared_prefs/reconnect.xml && ls -l shared_prefs'")


def ui_texts(rid):
    """[(text, bounds)] of all the views with this id."""
    sh("uiautomator dump /sdcard/ui.xml")
    xml = sh("cat /sdcard/ui.xml")
    return [(m[0], [int(v) for v in re.findall(r"-?\d+", m[1])]) for m in
            re.findall(r'<node [^>]*?text="([^"]*)"[^>]*?resource-id="[^"]*:id/' + rid + r'"[^>]*?bounds="([^"]*)"', xml)]


def screenshot(name):
    """Put a small screenshot in the log as base64 (SHOT <name> <part>)."""
    try:
        from PIL import Image
        png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout
        img = Image.open(io.BytesIO(png)).convert("RGB")
        img.thumbnail((540, 1170))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=70)
        data = base64.b64encode(buf.getvalue()).decode()
        for i in range(0, len(data), 4000):
            print(f"SHOT {name} {data[i:i + 4000]}", flush=True)
    except Exception as e:
        print(f"[screenshot] {name}: {e}", flush=True)


def tap_id(rid, timeout=20):
    """Wait for a view and tap it."""
    found = {}

    def look():
        found.update(ui_nodes())
        return rid in found

    if not wait_for(look, timeout):
        raise RuntimeError(f"{rid} not on the screen: {sorted(ui_nodes())}")
    time.sleep(0.5)
    sh("input tap %d %d" % center(ui_nodes().get(rid, found[rid])))


def scan_ip(apk):
    """Fresh install, screen like on a real phone, camera permission not granted yet."""
    adb("uninstall", PKG)
    sh("wm size 1080x2340; wm density 480")
    adb("install", apk)
    sh(f"pm grant {PKG} android.permission.BLUETOOTH_CONNECT")
    sh("setprop log.tag.Mousedroid VERBOSE")
    time.sleep(3)
    launch()
    n0 = len(connections)
    try:
        tap_id("btnConnectSV", 30)
        tap_id("btnAddDevice")  # the old way still opens
        time.sleep(1)
        tap_id("cancelAdd")
        time.sleep(1)
        screenshot("list")
        tap_id("btnScanIp")
        tap_id("permission_allow_foreground_only_button")
        time.sleep(3)
        screenshot("camera")
        t0 = time.time()
        # The text recognition needs a while to start on a slow emulator
        if not wait_for(lambda: ui_texts("btnScannedAddress"), SCAN_TIMEOUT, 1):
            screenshot("not_found")
            print("[scan] app log:\n" + "\n".join(adb("logcat", "-d", "-s", "Mousedroid").splitlines()[-40:]), flush=True)
            return False, "the address was not found in the camera image"
        print(f"[scan] address found after {time.time() - t0:.0f} s", flush=True)
        screenshot("found")
        found = ui_texts("btnScannedAddress")
        if [t for t, _ in found] != ["10.0.2.2"]:
            return False, f"found {found}"
        sh("input tap %d %d" % center(found[0][1]))
        connected = wait_for(lambda: len(connections) > n0, 20)
        time.sleep(3)
        on_touchpad = "btnLeftClick" in ui_nodes()
        screenshot("connected")
        saved = sh(f"run-as {PKG} cat shared_prefs/devices.xml")
        is_saved = '<string name="Scanned computer">10.0.2.2</string>' in saved
        return (connected and on_touchpad and is_saved,
                f"read 10.0.2.2, connected={connected}, on touchpad={on_touchpad}, saved on the list={is_saved}")
    except RuntimeError as e:
        screenshot("error")
        return False, str(e)


def answering(*addresses):
    """Only these addresses answer on the Mousedroid port (in the emulator all of them could)."""
    sh("iptables -N e2e 2>/dev/null; iptables -F e2e")
    for a in addresses:
        sh(f"iptables -A e2e -d {a} -j ACCEPT")
    sh("iptables -A e2e -d 10.0.2.0/24 -j DROP")
    rule = f"OUTPUT -p tcp --dport {PORT} -j e2e"
    print("[iptables]", sh(f"iptables -C {rule} 2>/dev/null || iptables -I {rule}; iptables -S e2e").replace("\n", "; "), flush=True)


def fresh_start(address=None):
    """The app without any data (or with the last computer), on the main screen."""
    sh(f"am force-stop {PKG}")
    sh(f"pm clear {PKG}")
    sh(f"pm grant {PKG} android.permission.BLUETOOTH_CONNECT")
    if address:
        seed_prefs(address)
    time.sleep(2)
    n = len(connections)
    launch()
    return n


def find_tests(results):
    def on_touchpad():
        return "btnLeftClick" in ui_nodes()

    def run(name, test):
        try:
            results[name] = test()
        except RuntimeError as e:
            screenshot("error_" + name)
            results[name] = (False, str(e))

    def nothing():
        answering()
        # The last computer isn't there either: the app gives up and shows the main screen
        n = fresh_start("10.0.2.77")
        time.sleep(12)
        nodes, bottom = ui_nodes(), screen_size()[1]
        screenshot("last_computer")
        last = nodes.get("btnReconnectLast", [0, 0, 0, 0])
        if last[3] - last[1] < 120 or last[3] >= bottom:
            return False, f"the button with the last computer doesn't fit: {last}, screen height {bottom}"
        tap_id("btnFindComputer", 30)
        shown = wait_for(lambda: "btnOK" in ui_nodes(), 15)
        screenshot("find_nothing")
        tap_id("btnOK")
        return shown and len(connections) == n, f"message shown={shown}, connections={len(connections) - n}"

    def one():
        answering("10.0.2.2")
        n = fresh_start()
        wait_for(lambda: "btnFindComputer" in ui_nodes(), 30)
        screenshot("main")
        t0 = time.time()
        tap_id("btnFindComputer")
        connected = wait_for(lambda: len(connections) > n, 15, 0.1)
        took = connections[-1][0] - t0 if connected else -1
        time.sleep(3)
        pad = on_touchpad()
        # Exactly one: the connection opened by the search is the one that is used
        count = len(connections) - n
        t1 = time.time()
        nodes = ui_nodes()
        if "btnMiddleClick" in nodes:
            sh("input tap %d %d" % center(nodes["btnMiddleClick"]))
            time.sleep(1.5)
        clicks = summarize(packets_since(t1))
        return connected and pad and count == 1 and "RCLICK" in clicks, \
            f"connected={connected} ({took:.1f} s after the tap), connections={count}, on touchpad={pad}, middle click -> {clicks}"

    def choice():
        answering("10.0.2.2")
        # The second computer: another address that leads to the same server
        nat = f"OUTPUT -p tcp --dport {PORT} -d 10.0.2.100 -j DNAT --to-destination 10.0.2.2:{PORT}"
        print("[nat]", sh(f"iptables -t nat -I {nat}"), flush=True)
        try:
            return choose_one()
        finally:
            sh(f"iptables -t nat -D {nat}")

    def choose_one():
        n = fresh_start()
        tap_id("btnFindComputer", 30)
        wait_for(lambda: "btnLeftClick" in ui_nodes() or len(texts()) >= 2, 15)
        found = texts()
        screenshot("find_choice")
        if "10.0.2.2" not in found or "10.0.2.100" not in found:
            return False, f"on the screen: {found}"
        sh("input tap %d %d" % center(found["10.0.2.2"]))
        time.sleep(4)
        pad = on_touchpad()
        return pad and len(connections) - n == 3, f"both shown, on touchpad={pad}, connections={len(connections) - n} (2 found + 1 chosen)"

    def new_address():
        answering("10.0.2.2")
        n = fresh_start("10.0.2.77")
        t0 = time.time()
        connected = wait_for(lambda: len(connections) > n, 30, 0.2)
        time.sleep(3)
        pad = on_touchpad()
        saved = "10.0.2.2<" in sh(f"run-as {PKG} cat shared_prefs/reconnect.xml")
        return connected and pad and saved, \
            f"connected={connected}, {time.time() - t0 - 3:.0f} s after opening the app, on touchpad={pad}, new address remembered={saved}"

    def network_not_ready():
        # Every attempt fails immediately until the app has looked around once
        sh("iptables -N e2e 2>/dev/null; iptables -F e2e; iptables -A e2e -p tcp -j REJECT --reject-with tcp-reset")
        adb("logcat", "-c")
        n = fresh_start("10.0.2.2")
        sh("for i in $(seq 200); do logcat -d -s Mousedroid | grep -q Search: && break; sleep 0.1; done; iptables -F e2e")
        early = len(connections) - n
        connected = wait_for(lambda: len(connections) > n, 10, 0.2)
        time.sleep(2)
        log = [l.split("Mousedroid: ")[-1] for l in adb("logcat", "-d", "-s", "Mousedroid").splitlines() if "Search:" in l]
        return connected and early == 0 and len(log) >= 2, f"connected={connected} after {len(log)} attempts: {log}"

    def texts():
        sh("uiautomator dump /sdcard/ui.xml")
        xml = sh("cat /sdcard/ui.xml")
        return {t: [int(v) for v in re.findall(r"-?\d+", b)] for t, b in
                re.findall(r'<node [^>]*?text="(10\.0\.2\.\d+)"[^>]*?bounds="([^"]*)"', xml)}

    for name, test in (("find_nothing", nothing), ("find", one), ("find_choice", choice), ("find_new_address", new_address),
                       ("network_not_ready", network_not_ready)):
        run(name, test)
    results["introduced"] = (not silent, f"connections closed without the device details: {len(silent)}")
    sh("iptables -F e2e")


def diagnose(name):
    log = [l for l in adb("logcat", "-d").splitlines()
           if re.search(r"Mousedroid|" + PKG + r"|ANR in|FATAL|monkey", l)]
    print(f"[{name}] log:\n" + "\n".join(log[-60:])[-9000:], flush=True)
    screenshot(name + "_failed")


def launch():
    sh(f"monkey -p {PKG} -c android.intent.category.LAUNCHER 1")


def crashes():
    """Crashes of this app only: the emulator's own apps (e.g. the launcher) crash sometimes too."""
    lines = [l.split(None, 5) for l in adb("logcat", "-d", "-b", "crash").splitlines()]
    lines = [l for l in lines if len(l) == 6 and l[2].isdigit()]  # date time pid tid level message
    ours = {l[2] for l in lines if PKG in l[5]}
    return "\n".join(l[5] for l in lines if l[2] in ours and
                     (PKG in l[5] or "FATAL" in l[5] or "Exception" in l[5]))[:600]


# ---------------------------------------------------------------- main
def main():
    apk, label = sys.argv[1], sys.argv[2]
    informational = "--informational" in sys.argv
    results = {}

    threading.Thread(target=tcp_server, daemon=True).start()
    threading.Thread(target=udp_server, daemon=True).start()

    adb("wait-for-device")
    print("[root]", adb("root"), flush=True)  # sendevent needs root on emulator images
    time.sleep(3)
    adb("wait-for-device")
    sh("svc wifi enable; svc data disable")
    sh("cmd overlay enable com.android.internal.systemui.navbar.gestural")  # like most phones today
    sh("settings put system screen_off_timeout 1800000")
    adb("logcat", "-c", "-b", "all")
    time.sleep(5)

    if os.environ.get("E2E_ONLY") == "scan":
        results["scan"] = scan_ip(apk)
        find_tests(results)
        c = crashes()
        results["no_crash"] = (not c, c.replace("\n", " | "))
        return report(label, results, informational)

    adb("uninstall", PKG)
    print(adb("install", "-g", apk), flush=True)
    print("[prefs]", seed_prefs(), flush=True)
    launch()

    if not wait_for(lambda: len(connections) >= 1, 45):
        print(sh("dumpsys connectivity | grep -i -m5 'NetworkAgentInfo'"))
        diagnose("connect")
        results["connect"] = (False, "app did not connect to the server")
        return report(label, results, informational)
    results["connect"] = (True, connections[0][2])
    time.sleep(3)

    nodes = ui_nodes()
    print("[ui]", json.dumps(nodes), flush=True)
    left = nodes.get("btnLeftClick")
    pad = nodes.get("touchpadSensor") or nodes.get("touchpadContainer")
    if not left or not pad:
        results["ui"] = (False, f"touchpad screen not found: {sorted(nodes)}")
        return report(label, results, informational)

    size = screen_size()
    td = find_touch_device(size, center(nodes["btnMiddleClick"]))
    print(f"[touch] device={td} screen={size}", flush=True)
    lcx, lcy = center(left)
    pad_start = (pad[0] + (pad[2] - pad[0]) // 4, (pad[1] + pad[3]) // 2)

    # Control: plain one-finger drag on the touchpad
    adb("logcat", "-c")
    t0 = time.time()
    drag_only(td, size, pad_start)
    time.sleep(1.5)
    pk = packets_since(t0)
    moves = sum(1 for p in pk if p and p[0] == MOVE)
    results["drag_only"] = (moves >= 5, f"moves={moves}; server got: {summarize(pk)}")
    print("[drag_only] app log:\n" + mdlog(), flush=True)
    time.sleep(1)

    # "edge": the left part of the button, inside the side menu's edge-swipe zone
    for name, hold in (("hold_left_edge", (left[0] + 2, lcy)), ("hold_left_center", (lcx, lcy))):
        adb("logcat", "-c")
        t0 = time.time()
        hold_left_and_drag(td, size, hold, pad_start)
        time.sleep(1.5)
        pk = packets_since(t0)
        ok, why = analyze_drag(pk)
        results[name] = (ok, f"{why}; server got: {timed(t0)}")
        print(f"[{name}] app log:\n" + mdlog(), flush=True)
        time.sleep(1)

    # Back / Forward tiles
    nodes = ui_nodes()
    if "btnBack" not in nodes and "btnToggleMedia" in nodes:
        sh("input tap %d %d" % center(nodes["btnToggleMedia"]))
        time.sleep(1)
        nodes = ui_nodes()
    for name, rid, key in (("back", "btnBack", 0x50), ("forward", "btnForward", 0x4F)):
        if rid not in nodes:
            results[name] = (None, "tile not in this build")
            continue
        t0 = time.time()
        sh("input tap %d %d" % center(nodes[rid]))
        time.sleep(1.5)
        pk = packets_since(t0)
        hit = any(len(p) >= 3 and p[0] == KEYPRESS and p[1] == key and p[2] == 0x04 for p in pk)
        results[name] = (hit, f"server got: {summarize(pk)} {[list(p) for p in pk if p and p[0] == KEYPRESS]}")

    # Reconnect after the app was in the background and the connection dropped
    n0 = len(connections)
    sh("input keyevent KEYCODE_HOME")
    time.sleep(2)
    try:
        connections[-1][1].shutdown(socket.SHUT_RDWR)
        connections[-1][1].close()
    except OSError:
        pass
    time.sleep(4)
    launch()
    reconnected = wait_for(lambda: len(connections) > n0, 20)
    time.sleep(3)
    on_touchpad = "btnLeftClick" in ui_nodes()
    results["reconnect"] = (reconnected and on_touchpad,
                            f"reconnected={reconnected}, back on touchpad={on_touchpad}")

    results["scan"] = scan_ip(apk)
    find_tests(results)

    c = crashes()
    if c:
        results["no_crash"] = (False, c.replace("\n", " | "))
    return report(label, results, informational)


def report(label, results, informational):
    failed = [k for k, (ok, _) in results.items() if ok is False]
    for k, (ok, why) in results.items():
        status = "PASS" if ok else ("SKIP" if ok is None else "FAIL")
        level = "notice" if ok is not False else ("warning" if informational else "error")
        msg = f"[{label}] {k}: {status} - {why}".replace("\n", " ")[:900]
        print(f"::{level} title={label} {k}::{msg}", flush=True)
    if failed and not informational:
        sys.exit(1)


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:
        print(f"::error title=e2e crashed::{type(e).__name__}: {e}".replace("\n", " ")[:900], flush=True)
        raise
