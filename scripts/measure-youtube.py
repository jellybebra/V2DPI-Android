#!/usr/bin/env python3
"""Measure starts or observe playback in the official YouTube app on a dedicated Android emulator.

Requires adb, the release APK with the built-in profile connected, mobile data
off and a YouTube installation that has already completed first-run prompts.
Does not read account data, inspect packets or change any VPN settings.
"""

import argparse
import csv
import re
import subprocess
import sys
import time

YOUTUBE = "com.google.android.youtube"
VPN = "app.v2dpi.mobile"
LAYER = re.compile(
    r"RequestedLayerState\{((?:[0-9a-f]+ )?SurfaceView\[com\.google\.android\.youtube/"
    r"[\w.$]+\]\(BLAST\)#\d+)"
)


class Device:
    def __init__(self, serial):
        if not re.fullmatch(r"emulator-\d+", serial):
            raise SystemExit("Use the serial of a dedicated Android emulator.")
        self.serial = serial
        if self.shell("getprop ro.kernel.qemu") != "1":
            raise SystemExit("Physical devices are not supported by this test.")
        if self.shell("settings get global mobile_data") != "0":
            raise SystemExit("Disable mobile data on the test emulator first.")
        if not self.shell(f"pm path {YOUTUBE}"):
            raise SystemExit("Install the official YouTube app first.")
        self.check_vpn()

    def shell(self, command):
        return subprocess.check_output(
            ["adb", "-s", self.serial, "shell", command], text=True, timeout=12
        ).strip()

    def check_vpn(self):
        active = self.shell("dumpsys connectivity | grep 'VPN CONNECTED' || true")
        if not re.search(r"\bapp\.v2dpi\.mobile(?![\w.])", active):
            raise SystemExit(f"Connect the release build of {VPN} first.")
        if not self.shell("pidof libv2dpi.so || true"):
            raise SystemExit("The local engine is not running.")

    def uptime(self):
        return round(float(self.shell("cat /proc/uptime").split()[0]) * 1000)

    def session(self):
        # Do not log descriptions. They distinguish the new video from the
        # previous one when a new intent reuses the same player activity.
        data = self.shell(
            "dumpsys media_session | awk '/^[[:space:]]*package=/{"
            "ok=($0~/package=com[.]google[.]android[.]youtube[[:space:]]*$/)}"
            "ok' | grep -E 'PlaybackState |metadata: size=' | head -2"
        )
        title = re.search(r"description=([^\r\n]+)", data)
        state = re.search(r"state=([A-Z_]+)\(\d+\), position=(-?\d+)", data)
        return (state[1] if state else "NONE", state[2] if state else "",
                title[1] if title else "")

    def frames(self, layer):
        if not layer:
            found = LAYER.search(self.shell(
                "dumpsys SurfaceFlinger --list | grep 'SurfaceView.*youtube' || true"
            ))
            if not found:
                return "", [], self.uptime()
            layer = found[1]
        rows = self.shell(
            f"cat /proc/uptime; dumpsys SurfaceFlinger --latency '{layer}'"
        ).splitlines()
        now = round(float(rows[0].split()[0]) * 1000)
        presented = []
        for row in rows[1:]:
            cols = row.split()
            if len(cols) == 3 and cols[1].isdigit():
                timestamp = int(cols[1]) // 1_000_000
                if 0 < timestamp <= now + 20:
                    presented.append(timestamp)
        return layer if presented else "", presented, now

    def source_size(self):
        # Read the active video source, not screen size or cached decoder buffers.
        line = self.shell(
            "dumpsys SurfaceFlinger | awk '/Output Layer .*SurfaceView.*youtube.*BLAST/"
            "{sv=1} sv&&!shown&&/sourceCrop=/{print;shown=1}'"
        )
        crop = re.search(r"sourceCrop=\[([0-9. ]+)\]", line)
        if crop:
            edges = crop[1].split()
            if len(edges) == 4:
                left, top, right, bottom = map(float, edges)
                return round(right - left), round(bottom - top)
        return "", ""

    def observe(self, seconds, output):
        """Passively sample the active player. Do not start or stop any app."""
        output.writerow(("elapsed_ms", "state", "position_anchor_ms", "frame_age_ms",
                         "new_frames_seen", "source_width", "source_height"))
        layer, last = "", 0
        start = self.uptime()
        while True:
            self.check_vpn()
            state, position, _ = self.session()
            layer, frames, now = self.frames(layer)
            newest = max(frames, default=0)
            age = max(0, now - newest) if newest else ""
            fresh = len({t for t in frames if t > max(start, last)})
            last = max(last, newest)
            output.writerow((now - start, state, position, age, fresh, *self.source_size()))
            sys.stdout.flush()
            if now - start >= seconds * 1000:
                return
            time.sleep(0.65)

    def stop_player(self):
        self.shell(f"am force-stop {YOUTUBE}")

    def measure(self, video, limit=30_000, window=5_300):
        _, _, old = self.session()
        layer = ""
        first = playing = 0
        seen = set()
        start = self.uptime()
        self.shell(
            "am start -a android.intent.action.VIEW "
            f"-d 'https://www.youtube.com/watch?v={video}' {YOUTUBE}"
        )
        while True:
            state, _, title = self.session()
            layer, frames, now = self.frames(layer)
            elapsed = now - start
            if state == "PLAYING" and title and title != old and not title.startswith("null"):
                playing = playing or elapsed
                seen.update(t - start for t in frames if t - start >= max(250, playing - 550))
                if seen:
                    first = min(seen)
                if (0 < first <= limit and len(seen) >= 8 and elapsed - max(seen) < 1250
                        and elapsed - playing >= window and max(seen) - first >= window - 750):
                    return "ok", first, playing, elapsed, len(seen)
            if elapsed > limit and (not playing or first > limit or elapsed > limit + window + 1200):
                return "incomplete", first, playing, elapsed, len(seen)
            time.sleep(0.28)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="emulator-NNNN")
    parser.add_argument("--observe-seconds", type=int, help="sample the current video without launching or stopping YouTube")
    parser.add_argument("videos", nargs="*", help="distinct, public YouTube video IDs")
    args = parser.parse_args()
    if args.observe_seconds is not None:
        if args.observe_seconds <= 0 or args.videos:
            parser.error("Use --observe-seconds with a positive duration and no video IDs.")
        Device(args.serial).observe(args.observe_seconds, csv.writer(sys.stdout, lineterminator="\n"))
        return 0
    if not args.videos:
        parser.error("Pass at least one video ID or --observe-seconds.")
    if any(not re.fullmatch(r"[a-zA-Z0-9_-]{11}", v) for v in args.videos):
        parser.error("Pass 11-character video IDs only.")
    if len(set(args.videos)) != len(args.videos):
        parser.error("Choose different videos for successive launches.")
    device = Device(args.serial)
    output = csv.writer(sys.stdout, lineterminator="\n")
    output.writerow(("id", "status", "frame_ms", "playing_ms", "elapsed_ms", "frames"))
    failed = False
    device.stop_player()
    try:
        for video in args.videos:
            device.check_vpn()
            row = device.measure(video)
            device.check_vpn()
            output.writerow((video, *row))
            sys.stdout.flush()
            failed |= row[0] != "ok"
    finally:
        device.stop_player()
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
