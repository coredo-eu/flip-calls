"""Starts Android Auto's head unit server on the phone, which run.py --car needs:
python3 -I tools/bench/car_server.py <adb-serial> [--wait MINUTES]

The server cannot be started over adb: its service (DeveloperHeadUnitNetworkService) is not exported. It starts only
from Android Auto's developer menu (developer mode: tap "Version" 10 times in Android Auto's settings). On 2027-01-01 it
was found not running after a day of real drives.

This waits until the phone is open and unlocked (by hand), opens Android Auto's settings, taps its menu and "Start head
unit server" by their exact labels, checks that the server runs and goes to the home screen. Nothing else is tapped. If
a label is not where it should be, it stops and says so."""
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # python3 -I leaves the script's folder out
from phone import AdbError, Phone

AA = "com.google.android.projection.gearhead"
# The Czech labels were checked on the phone on 2027-01-01. The English ones are Android's and Android Auto's usual words,
# not checked on a phone.
MORE = ("Další možnosti", "More options")
START = ("Spustit server řídicí jednotky", "Start head unit server")
STOP = ("Zastavit server řídicí jednotky", "Stop head unit server")


def running(p):
    return "DeveloperHeadUnitNetworkService" in p.sh(f"dumpsys activity services {AA}")


def nodes(p):
    """(text, description, x, y) of what the inner screen shows. The dump goes through exec-out: through `adb shell`
    a dump to /dev/tty comes back empty."""
    x = p.adb("exec-out", "uiautomator dump /dev/tty", timeout=40)
    return [(t, d, (int(a) + int(c)) // 2, (int(b) + int(e)) // 2) for t, d, a, b, c, e in
            re.findall(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)]


def tap(p, names, by_text):
    for t, d, x, y in nodes(p):
        if (t if by_text else d) in names:
            p.sh(f"input -d 0 tap {x} {y}")
            return True
    return False


def ready(p):
    try:
        return p.device_state()[0] == "OPENED" and p.locked() is False and p.call_state() == 0
    except AdbError:
        return False


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__); return 2
    p, wait = Phone(argv[0]), 60.0
    if "--wait" in argv:
        wait = float(argv[argv.index("--wait") + 1])
    if running(p):
        print("the head unit server is running already"); return 0
    end = time.time() + wait * 60
    print("open the phone and unlock it; then leave it for 10 s", flush=True)
    while not ready(p):
        if time.time() > end:
            print("the phone was not open and unlocked in time"); return 3
        time.sleep(3)
    if AA not in p.sh("dumpsys activity activities | grep -m1 topResumedActivity"):
        p.sh(f"am start -W --display 0 -a {AA}.SETTINGS -p {AA}")
        time.sleep(2.5)
    if not tap(p, MORE, by_text=False):
        print("Android Auto's settings show no menu (is it open, is developer mode on?)"); return 4
    time.sleep(1.5)
    texts = [t for t, _, _, _ in nodes(p) if t]
    if any(t in STOP for t in texts):
        print("the menu says the server runs"); return 0
    if not tap(p, START, by_text=True):
        print(f"no 'Start head unit server' in the menu (developer mode off?): {texts[:8]}"); return 5
    time.sleep(3)
    ok = running(p)
    p.sh("input -d 0 keyevent KEYCODE_HOME")
    print("the head unit server runs" if ok else "the head unit server did not start")
    return 0 if ok else 6


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
