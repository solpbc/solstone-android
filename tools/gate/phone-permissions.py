"""Install a clean phone build and check runtime grants around each smoke flow."""

import re
import subprocess
import sys
import time

PACKAGE = "app.solstone.observer.phone"
SMOKE = {"RECORD_AUDIO", "POST_NOTIFICATIONS"}
DENIED = {"READ_CALENDAR", "CAMERA", "ACCESS_COARSE_LOCATION", "ACCESS_MEDIA_LOCATION",
          "READ_MEDIA_VISUAL_USER_SELECTED"}


def adb(*args, check=True):
    return subprocess.run(
        ["adb", "-s", serial, *args], check=check, stdout=subprocess.PIPE,
        text=True, timeout=180,
    ).stdout


def check_grants(expected):
    for attempt in range(10):
        if attempt:
            time.sleep(1)
        dump = adb("shell", "dumpsys", "package", PACKAGE)
        block = re.search(r"(?m)^ *runtime permissions:[ \t]*\n((?: +[^\n]+: granted=[^\n]*\n?)+)", dump)
        if not block:
            continue
        permissions = dict(re.findall(r"(?m)^ *([^ :]+): granted=(true|false)\b", block[1]))
        granted = {name for name, value in permissions.items() if value == "true"}
        allowed = {"android.permission." + p for p in expected}
        if granted - allowed:
            sys.exit(f"Unexpected runtime grants: {sorted(granted - allowed)}")
        if granted == allowed and all(
            "android.permission." + p in permissions for p in DENIED | SMOKE
        ):
            print("Phone runtime grants verified", sorted(granted))
            return
    sys.exit("Incomplete phone permission state or missing required grant")


if __name__ == "__main__":
    serial, flow, *apk = sys.argv[1:]
    expected = {"smoke": SMOKE, "fresh": set()}[flow]
    if apk:
        adb("uninstall", PACKAGE, check=False)
        # A failed uninstall must not turn this into an upgrade with old grants.
        packages = adb("shell", "pm", "list", "packages").splitlines()
        if "package:android" not in packages or f"package:{PACKAGE}" in packages:
            sys.exit("Cannot confirm a clean install")
        adb("install", *apk)
        for permission in sorted(expected):
            adb("shell", "pm", "grant", PACKAGE, "android.permission." + permission)
    check_grants(expected)
