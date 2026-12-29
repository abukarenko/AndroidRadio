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
MODE = "normal"

@contextmanager
def test_streams(root):
    global MODE
    sample = pathlib.Path(root, "signal.mp3")
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                    "-i", "sine=frequency=440:sample_rate=44100", "-t", "180",
                    "-ac", "1", "-c:a", "libmp3lame", "-b:a", "64k", "-write_xing", "0",
                    "-id3v2_version", "0", "-f", "mp3", str(sample)], check=True)
    audio = sample.read_bytes()
    chunk = 8000  # about one second of 64-kbps MP3, no finite Content-Length.

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            REQUESTS.append(self.path)
            self.send_response(200)
            self.send_header("Content-Type", "audio/mpeg")
            self.end_headers()
            try:
                for idx, start in enumerate(range(0, len(audio), chunk)):
                    self.wfile.write(audio[start:start+chunk])
                    self.wfile.flush()
                    # Initial reservoir, then simulate variable network throughput.
                    if idx < 20:
                        time.sleep(0.02)
                    else:
                        time.sleep({"normal": 0.95, "slow": 3.0, "fast": 0.12}[MODE])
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
        {"id": name.lower(), "name": name, "url": f"http://127.0.0.1:8765/{name}.mp3"}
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




def reserve():
    adb("shell", "rm", "-f", "/sdcard/radio.xml", check=False)
    adb("shell", "uiautomator", "dump", "/sdcard/radio.xml", check=False)
    raw = adb("shell", "cat", "/sdcard/radio.xml", check=False)
    try:
        for node in ET.fromstring(raw).iter("node"):
            label = node.get("content-desc", "")
            if label.startswith("Аудиобуфер:"):
                match = re.search(r"(\d+) с аудио", label)
                value = int(match[1]) if match else "unavailable"
                print(f"Gauge: {label}", flush=True)
                return value
    except ET.ParseError:
        pass
    return None


def gauge_when(predicate, reason, seconds=60):
    def check():
        value = reserve()
        return (value,) if predicate(value) else None
    return eventually(check, reason, seconds)[0]


def main():
    global MODE
    adb("install", "app/build/outputs/apk/debug/app-debug.apk")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "settings", "put", "system", "screen_off_timeout", "120000")
    set_test_stations()
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    gauge_when(lambda v: v == "unavailable", "Inactive gauge did not clear")
    tap("Слушать")
    expect_station("Gamma")
    eventually(playing, "Initial session not playing", 45)
    initial = gauge_when(lambda v: isinstance(v, int) and v >= 10, "Initial reservoir not shown")
    MODE = "slow"
    low = gauge_when(lambda v: isinstance(v, int) and v <= initial - 4, "Gauge did not drain when stream slowed", 70)
    MODE = "fast"
    high = gauge_when(lambda v: isinstance(v, int) and v >= low + 5, "Gauge did not refill when stream recovered", 70)
    print(f"PASS: measured initial={initial}s, drained={low}s, recovered={high}s", flush=True)
    MODE = "normal"
    tap("Пауза")
    gauge_when(lambda v: v == "unavailable", "Paused gauge should have no reserve reading")
    tap("Слушать")
    eventually(playing, "Playback did not resume")
    gauge_when(lambda v: isinstance(v, int), "Gauge did not restore on resume")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(10)
    assert playing(), "Playback stopped while UI hidden"
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    gauge_when(lambda v: isinstance(v, int), "Gauge did not restore after returning")
    adb("exec-out", "screencap", "-p", check=False) if False else None
    with open("buffer-screenshot.png", "wb") as screenshot:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=screenshot, check=True)
    print("PASS: pause/resume and HOME/return", flush=True)

with tempfile.TemporaryDirectory() as root, test_streams(root):
    try:
        main()
    except Exception:
        print(adb("shell", "dumpsys", "media_session"))
        print(adb("logcat", "-d", "-s", "AndroidRuntime:E", "ExoPlayerImplInternal:E", "RadioService:D"))
        raise
