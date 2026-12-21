from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import pathlib
import re
import subprocess
import tempfile
import threading
import time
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

@contextmanager
def test_streams(root):
    sample = pathlib.Path(root, "test.mp3")
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
                    "anullsrc=r=44100:cl=mono", "-t", "120", "-c:a", "libmp3lame",
                    "-b:a", "64k", "-write_xing", "0", "-id3v2_version", "0", str(sample)], check=True)
    data = sample.read_bytes()
    interval = 8192

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            REQUESTS.append(self.path)
            icy = self.path == "/Gamma.mp3"
            self.send_response(200)
            self.send_header("Content-Type", "audio/mpeg")
            if icy:
                self.send_header("icy-metaint", str(interval))
            self.end_headers()
            try:
                for index, offset in enumerate(range(0, len(data), interval)):
                    audio = data[offset:offset + interval]
                    self.wfile.write(audio)
                    if icy and len(audio) == interval:
                        title = "Synth Artist - Intro Signal" if index < 6 else "Synth Artist - Evening Signal"
                        block = ("StreamTitle='" + title + "';").encode("utf8")
                        blocks = (len(block) + 15) // 16
                        self.wfile.write(bytes([blocks]) + block.ljust(blocks * 16, b"\x00"))
                    self.wfile.flush()
                    time.sleep(0.5)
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


def main():
    adb("install", "app/build/outputs/apk/debug/app-debug.apk")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    set_test_stations()
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    tap("Слушать")
    expect_station("Gamma")
    expect_metadata("Intro Signal", "Synth Artist")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    expect_metadata("Evening Signal", "Synth Artist")
    assert REQUESTS.count("/Gamma.mp3") == 1, f"Metadata update reopened stream: {REQUESTS}"
    adb("shell", "cmd", "media_session", "dispatch", "next")
    expect_station("Alpha")
    expect_metadata("Alpha")
    print("PASS: dynamic Android session title/artist, no reconnect, background next, station fallback", flush=True)


with tempfile.TemporaryDirectory() as root, test_streams(root):
    try:
        main()
    except Exception:
        print(adb("shell", "dumpsys", "media_session"))
        print(adb("logcat", "-d", "-s", "AndroidRuntime:E", "ExoPlayerImplInternal:E"))
        raise
