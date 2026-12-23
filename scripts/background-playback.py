from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import pathlib
import re
import subprocess
import tempfile
import threading
import time
import sys
import math
import wave
import xml.etree.ElementTree as ET

PACKAGE = "io.github.abukarenko.androidradio"
PREF = "shared_prefs/androidradio.xml"
NAMES = ("Alpha", "Beta", "Gamma")
# The persisted original order intentionally differs from the sorted playback order.
IDS = ("Gamma", "Alpha", "Beta")


def adb(*args, stdin=None, check=True):
    return subprocess.run(
        ["adb", *args], input=stdin, text=True, check=check,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30,
    ).stdout


def eventually(fn, reason, seconds=35):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = fn()
        if value:
            return value
        time.sleep(0.8)
    raise AssertionError(reason)


REQUESTS = []
SENT = {}
FAULT = threading.Event()
LABEL = sys.argv[1]
LONG = int(sys.argv[2])

@contextmanager
def test_streams(root):
    sample = pathlib.Path(root, "test.wav")
    with wave.open(str(sample), "wb") as audio:
        audio.setparams((1, 1, 8000, 0, "NONE", "not compressed"))
        tone = bytes(round(128 + 22 * math.sin(2 * math.pi * 440 * n / 8000)) for n in range(8000))
        audio.writeframes(tone * (LONG + 600))
    data = sample.read_bytes()
    interval = 8192

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            REQUESTS.append(self.path)
            icy = self.path == "/Gamma.wav"
            self.send_response(200)
            self.send_header("Content-Type", "audio/wav")
            if icy:
                self.send_header("icy-metaint", str(interval))
            self.end_headers()
            try:
                for index, offset in enumerate(range(0, len(data), interval)):
                    audio = data[offset:offset + interval]
                    self.wfile.write(audio)
                    if icy and len(audio) == interval:
                        title = f"Synth Artist - Signal {index // 4}"
                        block = ("StreamTitle='" + title + "';").encode("utf8")
                        blocks = (len(block) + 15) // 16
                        self.wfile.write(bytes([blocks]) + block.ljust(blocks * 16, b"\x00"))
                    self.wfile.flush()
                    SENT[self.path] = SENT.get(self.path, 0) + len(audio)
                    if FAULT.is_set():
                        FAULT.clear()
                        print("Induced socket read timeout: withholding data for 20 seconds", flush=True)
                        time.sleep(20)
                        return
                    time.sleep(0.9)
            except (BrokenPipeError, ConnectionResetError):
                pass

    with ThreadingHTTPServer(("127.0.0.1", 8765), Handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        adb("reverse", "tcp:8765", "tcp:8765")
        try:
            yield
        finally:
            server.shutdown()


def set_test_stations():
    adb("shell", "run-as", PACKAGE, "mkdir", "-p", "shared_prefs")
    root = ET.Element("map")
    ET.SubElement(root, "boolean", {"name": "online_art", "value": "false"})
    ET.SubElement(root, "string", {"name": "station_sort"}).text = "NAME_ASC"
    ET.SubElement(root, "string", {"name": "stations"}).text = json.dumps([
        {"id": name.lower(), "name": name, "url": f"http://127.0.0.1:8765/{name}.wav"}
        for name in IDS
    ])
    adb("shell", f"run-as {PACKAGE} sh -c 'cat > {PREF}'", stdin=ET.tostring(root, encoding="unicode"))


def expect_station(name):
    def current():
        data = adb("shell", "run-as", PACKAGE, "cat", PREF, check=False)
        if not data:
            return None
        try:
            return ET.fromstring(data).findtext("./string[@name='last_station']") == name.lower()
        except ET.ParseError:
            return None
    eventually(current, f"Station {name} did not become selected")
    print(f"Selected {name}", flush=True)


def tap(label):
    def bounds():
        adb("shell", "uiautomator", "dump", "/sdcard/radio.xml", check=False)
        xml = adb("shell", "cat", "/sdcard/radio.xml", check=False)
        try:
            for n in ET.fromstring(xml).iter("node"):
                if label in (n.get("text"), n.get("content-desc")) and n.get("enabled") == "true":
                    return [int(k) for k in re.findall(r"[0-9]+", n.get("bounds", ""))]
        except ET.ParseError:
            pass
        return None
    x1, y1, x2, y2 = eventually(bounds, f"Could not find enabled control: {label}")
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def expect_metadata(title, extra=None):
    def has_title():
        output = adb("shell", "dumpsys", "media_session")
        return any("metadata:" in line.lower() and title in line and
                   (extra is None or extra in line) for line in output.splitlines())
    eventually(has_title, f"Platform media session did not show {title} / {extra}")
    print(f"Android media session metadata: {title} / {extra}", flush=True)


def session_snapshot():
    output = adb("shell", "dumpsys", "media_session")
    lines = output.splitlines()
    hit = next((i for i, line in enumerate(lines) if "package=" + PACKAGE in line), None)
    if hit is None:
        hit = next((i for i, line in enumerate(lines) if PACKAGE in line and "Radio" in line), None)
    if hit is None:
        return None
    section = "\n".join(lines[hit:hit + 11])
    match = re.search(r"state=PlaybackState\s*\{state=(?:[A-Z_]+\()?\s*(\d+)\)?, position=(\d+),.*?updated=(\d+)", section)
    if not match:
        match = re.search(r"state=PlaybackState\s*\{state=(?:[A-Z_]+\()?\s*(\d+)\)?, position=(\d+)", section)
    if not match:
        return None
    metadata = next((x.strip() for x in section.splitlines() if "metadata:" in x.lower()), "")
    return (int(match[1]), int(match[2]), metadata, section)


def foreground():
    out = adb("shell", "dumpsys", "activity", "services", PACKAGE)
    return "RadioService" in out and "isForeground=true" in out


def playing():
    snap = session_snapshot()
    return snap if snap and snap[0] == 3 and foreground() else None


def sleeping():
    out = adb("shell", "dumpsys", "power")
    return bool(re.search(r"mWakefulness=(Asleep|Dozing)", out))


def checkpoint(label, duration, require_sleep=False, metadata=False):
    first = eventually(playing, f"{label}: playback/foreground missing", 40)
    initial = SENT.get("/Gamma.wav", 0)
    number_connections = REQUESTS.count("/Gamma.wav")
    begin = time.monotonic()
    latest = first
    while time.monotonic() - begin < duration:
        if require_sleep:
            assert sleeping(), f"{label}: device did not remain asleep"
        latest = playing()
        assert latest, f"{label}: system session stopped or service not foreground"
        time.sleep(min(4, max(0.25, duration - (time.monotonic() - begin))))
    assert SENT.get("/Gamma.wav", 0) > initial, f"{label}: no further stream bytes"
    print(f"{label}: {duration}s state PLAYING, service foreground; stream bytes advancing;"
          f" position {first[1]} -> {latest[1]}; {latest[2]}", flush=True)
    assert REQUESTS.count("/Gamma.wav") == number_connections, f"{label}: stream was reopened during playback"
    if metadata:
        assert latest[1] > first[1], f"{label}: published playback position did not advance"
        assert first[2] != latest[2], f"{label}: dynamic metadata not advancing"


def main():
    adb("install", "app/build/outputs/apk/debug/app-debug.apk")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "svc", "power", "stayon", "false")
    adb("shell", "settings", "put", "system", "screen_off_timeout", "120000")
    set_test_stations()
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    tap("Слушать")
    expect_station("Gamma")
    eventually(playing, "Initial session not playing/foreground", 45)
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    checkpoint("HOME", 15)
    adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    eventually(sleeping, "Manual lock did not sleep")
    checkpoint("Manual lock", 20, True, LABEL != "previous-1.1.1")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "settings", "put", "system", "screen_off_timeout", "10000")
    eventually(sleeping, "Natural timeout did not sleep", 40)
    checkpoint("Natural screen timeout", LONG, True, LABEL != "previous-1.1.1")
    adb("shell", "dumpsys", "battery", "unplug")
    adb("shell", "dumpsys", "deviceidle", "force-idle")
    checkpoint("Forced Doze", 20, True)
    adb("shell", "dumpsys", "deviceidle", "unforce")
    adb("shell", "dumpsys", "battery", "reset")
    before = len(REQUESTS)
    FAULT.set()
    eventually(lambda: len(REQUESTS) > before and playing(), "No reconnect while screen off", 90)
    adb("shell", "cmd", "media_session", "dispatch", "next")
    expect_station("Alpha")
    eventually(playing, "Background next not playing")
    adb("shell", "cmd", "media_session", "dispatch", "previous")
    expect_station("Gamma")
    eventually(playing, "Background previous not playing")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    eventually(playing, "Not playing when returning")
    expect_station("Gamma")
    print("PASS: HOME, lock, timeout, forced Doze, reconnect, media controls and return", flush=True)


with tempfile.TemporaryDirectory() as root, test_streams(root):
    try:
        main()
    except Exception:
        print(adb("shell", "dumpsys", "media_session"))
        print(adb("shell", "dumpsys", "activity", "services", PACKAGE))
        print(adb("shell", "dumpsys", "power"))
        print(adb("logcat", "-d", "-s", "AndroidRuntime:E", "ExoPlayerImplInternal:E", "RadioService:D", "MediaSessionService:D"))
        raise
