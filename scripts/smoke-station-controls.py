from contextlib import contextmanager
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import functools
import json
import pathlib
import re
import subprocess
import tempfile
import threading
import time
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


@contextmanager
def test_streams(root):
    first = pathlib.Path(root, "Alpha.wav")
    with wave.open(str(first), "wb") as audio:
        audio.setparams((1, 1, 8000, 0, "NONE", "not compressed"))
        audio.writeframes(bytes([128]) * (8000 * 600))
    for name in NAMES[1:]:
        pathlib.Path(root, name + ".wav").symlink_to(first)
    handler = functools.partial(SimpleHTTPRequestHandler, directory=root)
    with ThreadingHTTPServer(("127.0.0.1", 8765), handler) as server:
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


def main():
    adb("install", "app/build/outputs/apk/debug/app-debug.apk")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    set_test_stations()
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    tap("Слушать")
    expect_station("Gamma")
    tap("Следующая станция")
    expect_station("Alpha")
    tap("Предыдущая станция")
    expect_station("Gamma")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    # Exercise actual Android session routing with the app in the background.
    adb("shell", "cmd", "media_session", "dispatch", "next")
    expect_station("Alpha")
    adb("shell", "cmd", "media_session", "dispatch", "previous")
    expect_station("Gamma")
    print("PASS: Compose next/previous + Android next/previous in background; sorted wraparound", flush=True)


with tempfile.TemporaryDirectory() as root, test_streams(root):
    try:
        main()
    except Exception:
        print(adb("shell", "dumpsys", "media_session"))
        print(adb("logcat", "-d", "-s", "AndroidRuntime:E", "ExoPlayerImplInternal:E"))
        raise
