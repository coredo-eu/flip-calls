"""Runs the scenarios that need the closed phone unlocked, once it is so:
python3 -I tools/bench/unlocked_watch.py <adb-serial> [profile …] [--hours H] [--keep-adb COMMAND]

ring_closed_unlocked_card needs the phone closed and unlocked (touch the fingerprint sensor with the phone closed), which
only a person can do. This waits until the phone is closed, unlocked and free, and has been left so for 15 s, then runs
those scenarios; again for any skipped because the phone locked meanwhile. A failure is tried again, up to 3 times.
Runs started 2 s after closing caught the phone still in the hand (2027-01-01: the cover being touched, the phone reopened
mid-ring) and failed for that. --keep-adb: a command run every 3 h that keeps wireless debugging on.
Results: ~/Library/Logs/flipcheck/unlocked-<time>-<n>."""
import os
import re
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)  # python3 -I leaves the script's folder out
from phone import AdbError, Phone

PROFILES = ("telegram", "signal", "signal_tc", "whatsapp", "viber")
CALM_S = 15
TRIES = 3


def ready(p):
    try:
        return p.device_state()[0] == "CLOSED_HALL" and p.locked() is False and p.call_state() == 0
    except AdbError:
        return False


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__); return 2
    serial, rest = argv[0], argv[1:]
    hours, keep = 12.0, None
    if "--hours" in rest:
        i = rest.index("--hours"); hours = float(rest[i + 1]); del rest[i:i + 2]
    if "--keep-adb" in rest:
        i = rest.index("--keep-adb"); keep = rest[i + 1]; del rest[i:i + 2]
    left = [f"ring_closed_unlocked_card[{x}]" for x in (rest or PROFILES)]
    p, out = Phone(serial), os.path.expanduser(f"~/Library/Logs/flipcheck/unlocked-{time.strftime('%Y%m%d-%H%M')}")
    end, kept, calm, n, fails = time.time() + hours * 3600, time.time(), None, 0, {}
    print("close the phone, touch the fingerprint sensor, and leave it for 15 s", flush=True)
    while left and time.time() < end:
        if keep and time.time() - kept > 3 * 3600:
            subprocess.run(keep, shell=True, capture_output=True, timeout=180)
            kept = time.time()
        if not ready(p):
            calm = None; time.sleep(2); continue
        calm = calm or time.time()
        if time.time() - calm < CALM_S:
            time.sleep(2); continue
        calm, n = None, n + 1
        r = subprocess.run([sys.executable, "-I", os.path.join(HERE, "run.py"), serial, *left, "--out", f"{out}-{n}"],
                           capture_output=True, text=True, timeout=900)
        lines = [l for l in r.stdout.splitlines() if re.match(r"^[✓✗!] ring_closed_unlocked_card\[", l)]
        for l in lines:
            print(time.strftime("%H:%M:%S"), l, flush=True)
            if l[0] != "✓":
                fails[l.split()[1]] = fails.get(l.split()[1], 0) + 1
        if any(v >= TRIES for v in fails.values()):
            print(f"failed {TRIES} times: {[k for k, v in fails.items() if v >= TRIES]}"); return 1
        done = {l.split()[1] for l in lines if l[0] == "✓"}
        left = [x for x in left if x not in done]
        time.sleep(5)
    print("all passed" if not left else f"not run in time: {left}")
    return 0 if not left else 3


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
