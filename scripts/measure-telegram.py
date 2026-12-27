#!/usr/bin/env python3
"""Measure public video starts in an already signed-in Telegram Android app.

Use a dedicated emulator. Accept only simple public post URLs, open each in
the selected native app and read Android's video-layer presentation times.
No account data, UI dumps, message text, screenshots or network payloads.
Opening public posts may affect the account's view history and cache.
"""

import argparse
import csv
import re
import shlex
import subprocess
import sys
import time

PACKAGES = ("org.telegram.messenger.web", "org.telegram.messenger")
POST = re.compile(r"https://t\.me/([a-zA-Z][a-zA-Z0-9_]{3,31})/([1-9]\d{0,8})", re.ASCII)


class Device:
    def __init__(self, serial, package):
        if not re.fullmatch(r"emulator-[0-9]+", serial) or package not in PACKAGES:
            raise SystemExit("Pass a dedicated Android emulator and official Telegram package.")
        self.serial = serial
        self.package = package
        self.surface = re.compile(
            r"(?:[a-f0-9]{5,12} )?SurfaceView\[" + re.escape(package)
            + r"/[a-zA-Z0-9_.$]+\]\(BLAST\)#[0-9]+"
        )
        if self.shell("getprop ro.kernel.qemu") != "1":
            raise SystemExit("Physical devices are not supported.")
        if not self.shell(f"pm path {package}"):
            raise SystemExit("Install and sign in to Telegram on the test emulator first.")
        self.engine = self.check_network()

    def shell(self, command):
        return subprocess.check_output(
            ["adb", "-s", self.serial, "shell", command], text=True, timeout=12
        ).strip()

    def check_network(self):
        data = self.shell(
            "settings get global mobile_data; "
            "dumpsys connectivity | awk '"
            "/NetworkAgentInfo.*WIFI CONNECTED/{w=1} "
            "/NetworkAgentInfo.*VPN CONNECTED/&&/app[.]v2dpi[.]mobile/{v=1} "
            "/NetworkAgentInfo.*(MOBILE|CELLULAR) CONNECTED/{c=1} "
            "END{print 0+w,0+v,0+c}'; pidof libv2dpi.so || true"
        ).split()
        if len(data) != 5 or data[:4] != ["0", "1", "1", "0"]:
            raise SystemExit("Connect V2DPI over Wi-Fi and turn off mobile data first.")
        return data[4]

    def in_telegram(self):
        return self.shell(
            f"dumpsys window | grep 'mCurrentFocus' | grep -Fc '{self.package}/' || true"
        ) == "1"

    def layers(self):
        data = self.shell(
            "dumpsys SurfaceFlinger --list | grep -F 'SurfaceView[' "
            f"| grep -F '{self.package}/' | grep -F '(BLAST)' || true"
        )
        return set(self.surface.findall(data))

    def sample(self, layer):
        cmd = "cat /proc/uptime"
        if layer:
            cmd += "; dumpsys SurfaceFlinger --latency " + shlex.quote(layer)
        data = self.shell(cmd).splitlines()
        now = round(float(data[0].split()[0]) * 1000)
        times = set()
        for row in data[1:]:
            cols = row.split()
            if len(cols) == 3 and cols[1].isdigit():
                presented = int(cols[1]) // 1_000_000
                if 0 < presented <= now + 40:
                    times.add(presented)
        return now, times

    def measure(self, post, timeout, observe):
        if not POST.fullmatch(post):
            raise ValueError("Expected a public Telegram post.")
        if self.check_network() != self.engine:
            raise SystemExit("V2DPI restarted between measurements.")
        if self.layers():
            raise SystemExit("Close the existing video player first.")
        # Telegram's timestamp link requests the full-screen player from 0:00.
        data = self.shell(
            "cat /proc/uptime; am start -a android.intent.action.VIEW "
            f"-d {shlex.quote(post + '?t=0s')} -p {self.package} 2>&1"
        )
        if "Error:" in data or "Exception" in data:
            raise SystemExit("Telegram did not accept the post link.")
        start = round(float(data.split()[0]) * 1000)
        frames = set()
        surface = None
        interrupted = False
        while True:
            layers = self.layers()
            if len(layers) > 1:
                raise SystemExit("Multiple Telegram video surfaces, cannot attribute frames.")
            layer = next(iter(layers), None)
            now, presented = self.sample(layer)
            elapsed = now - start
            if layer:
                surface = elapsed if surface is None else surface
                frames.update(t - start for t in presented if t >= start)
            if (not frames and elapsed >= timeout) or (frames and elapsed >= min(frames) + observe):
                break
            if elapsed > 1400 and not self.in_telegram():
                interrupted = True
                break
            time.sleep(0.18)
        if self.check_network() != self.engine:
            raise SystemExit("V2DPI restarted during the measurement.")
        if interrupted or not self.in_telegram():
            raise SystemExit("Telegram lost focus. Finish any system prompts, then retry.")
        times = sorted(frames)
        status, first, gap = summarize(times, surface, elapsed, timeout)
        # Never press Back on an unknown screen. The next measurement also
        # refuses to launch if a previous video is still presenting frames.
        if layer and self.layers() == {layer} and self.in_telegram():
            self.shell("input keyevent KEYCODE_BACK")
            time.sleep(0.65)
        return status, surface, first, elapsed, len(frames), gap


def summarize(times, surface, elapsed, timeout):
    if not times:
        return ("no_surface" if surface is None else "no_frame"), None, None
    gap = max([b - a for a, b in zip(times, times[1:])] + [max(0, elapsed - times[-1])])
    if times[0] > timeout:
        status = "late"
    elif len(times) < 8:
        status = "incomplete"
    elif gap >= 1000:
        status = "gap"
    else:
        status = "ok"
    return status, times[0], gap


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="emulator-NNNN")
    parser.add_argument("--package", choices=PACKAGES, default=PACKAGES[0])
    parser.add_argument("--timeout", type=int, default=20, help="seconds to wait for first frame")
    parser.add_argument("--observe", type=int, default=6, help="seconds after first frame")
    parser.add_argument("posts", nargs="+", help="public https://t.me/channel/123 video posts")
    args = parser.parse_args()
    if not 2 <= args.timeout <= 120 or not 2 <= args.observe <= 120:
        parser.error("Choose intervals between 2 and 120 seconds.")
    if not all(POST.fullmatch(p) for p in args.posts):
        parser.error("Only public channel/post links without query parameters are supported.")
    if len(set(p.lower() for p in args.posts)) != len(args.posts):
        parser.error("Use distinct posts. Run a second pass separately to measure cached videos.")
    device = Device(args.serial, args.package)
    out = csv.writer(sys.stdout, lineterminator="\n")
    out.writerow(("post", "status", "surface_seen_ms", "frame_ms", "elapsed_ms", "frames", "max_gap_ms"))
    failed = False
    for post in args.posts:
        row = device.measure(post, args.timeout * 1000, args.observe * 1000)
        out.writerow((post, *row))
        sys.stdout.flush()
        failed |= row[0] != "ok"
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
