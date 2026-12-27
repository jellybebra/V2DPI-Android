#!/usr/bin/env python3
"""Exercise live finder updates on a dedicated portrait emulator.

Connect V2DPI, open the free server search and start a search manually first.
Only vertical swipes are sent. The script does not add a server or change routes.
Check the result screen to confirm that servers moved between sections.
"""

import argparse
import re
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="emulator-NNNN")
    parser.add_argument("--swipes", type=int, default=88)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial) or not 1 <= args.swipes <= 200:
        parser.error("Pass an emulator serial and 1 to 200 swipes.")

    def shell(command):
        return subprocess.check_output(
            ["adb", "-s", args.serial, "shell", command], text=True, timeout=12
        ).strip()

    if shell("getprop ro.kernel.qemu") != "1" or shell("settings get global mobile_data") != "0":
        raise SystemExit("Use a dedicated emulator with mobile data disabled.")
    width, height = map(int, re.findall(r"(\d+)x(\d+)", shell("wm size"))[-1])
    if height <= width:
        raise SystemExit("Use portrait orientation.")

    def session():
        current = shell("dumpsys activity activities | grep 'topResumedActivity=' | head -1")
        if "app.v2dpi.mobile/.MainActivity" not in current:
            raise SystemExit("V2DPI is no longer in the foreground.")
        pid = shell("pidof app.v2dpi.mobile || true")
        vpn = shell("dumpsys connectivity | grep 'VPN CONNECTED' | grep -F 'app.v2dpi.mobile' | head -1")
        network = re.search(r"network\{(\d+)\}", vpn)
        if not (pid.isdigit() and network and shell("pidof libv2dpi.so || true")):
            raise SystemExit("The release VPN must stay connected.")
        return pid, network.group(1)

    start = time.monotonic()
    expected = session()
    x, bottom, top = width // 2, height * 81 // 100, height * 27 // 100
    for i in range(args.swipes):
        if session() != expected:
            raise SystemExit(f"Process or VPN changed after {i} swipes.")
        first, last = (bottom, top) if i % 2 == 0 else (top, bottom)
        shell(f"input swipe {x} {first} {x} {last} 305")
        time.sleep(0.28)
    if session() != expected:
        raise SystemExit("Process or VPN changed during the last swipe.")
    print(f"PASS {args.swipes} swipes in {time.monotonic()-start:.1f} s, same process and VPN")


if __name__ == "__main__":
    main()
