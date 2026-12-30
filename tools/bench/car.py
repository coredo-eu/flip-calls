"""The car: Android Auto's Desktop Head Unit (the car emulator of the Android SDK) on this computer, talking to the
real Android Auto on the phone through adb. The phone then projects as in a car: Android Auto makes its virtual display
for the car's screen, binds its in-call service, and Telecom puts the phone in car mode.

Once, before the first run (12-28, tools/flipcheck-car.sh): the emulator in $ANDROID_HOME/extras/google/auto; on the
phone Android Auto's developer settings (tap "Version" 10 times) → ⋮ → "Start head unit server".

Why: the real car call at 12-29 15:27 (О31) — the card was started on Android Auto's display, not on the cover, and
the app logged that it had shown it. Only a real projection makes that display.
"""
import os
import re
import subprocess
import tempfile
import time


class CarError(Exception):
    pass


class Car:
    def __init__(self, phone):
        self.p = phone
        self.dir = os.path.join(os.environ.get("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk")),
                                "extras", "google", "auto")
        self.proc = None
        self.log = None

    def server_running(self):
        return "DeveloperHeadUnitNetworkService" in self.p.sh(
            "dumpsys activity services com.google.android.projection.gearhead")

    def projecting(self):
        return "PROJECTION SET] com.google.android.projection.gearhead" in self.p.sh("dumpsys telecom")

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def start(self, timeout=60):
        exe = os.path.join(self.dir, "desktop-head-unit")
        if not os.access(exe, os.X_OK):
            raise CarError(f"no car emulator in {self.dir}")
        if not self.server_running():
            raise CarError("Android Auto's head unit server is not running on the phone "
                           "(Android Auto developer settings, ⋮ → Start head unit server)")
        self.p.adb("forward", "tcp:5277", "tcp:5277")
        self.log = tempfile.NamedTemporaryFile("w+", prefix="dhu-", suffix=".log", delete=False)
        self.proc = subprocess.Popen([exe, "--adb=5277"], cwd=self.dir, stdin=subprocess.PIPE,
                                     stdout=self.log, stderr=subprocess.STDOUT, text=True)
        end = time.time() + timeout
        while time.time() < end:
            if not self.alive():
                raise CarError(f"the car emulator quit: {self.tail()}")
            if self.projecting() and "Verify returned: ok" in self.text():
                time.sleep(4)   # the car's screen comes up
                return
            time.sleep(1)
        raise CarError(f"the car emulator did not connect in {timeout} s: {self.tail()}")

    def text(self):
        if not self.log:
            return ""
        with open(self.log.name) as f:
            return f.read()

    def tail(self, n=4):
        return " | ".join(self.text().strip().splitlines()[-n:])

    def cmd(self, line):
        """A console command of the emulator: 'keycode call', 'tap X Y', 'screenshot FILE', 'quit'."""
        if not self.alive():
            raise CarError("the car emulator is not running")
        self.proc.stdin.write(line + "\n")
        self.proc.stdin.flush()

    def answer_key(self):
        self.cmd("keycode call")

    def end_key(self):
        self.cmd("keycode endcall")

    def car_display(self):
        """Android Auto's virtual-device display on the phone (where it starts apps for the car; О31 was display 180 of
        this kind: "Virtual device activity launch disallowed"), or None. Seen 12-29: "CarVirtualDeviceActivityVD",
        FLAG_PRIVATE, lit while projecting; the other gearhead displays (GhFacetBar, Dashboard …) are its surfaces."""
        d = self.p.sh("dumpsys display")
        found = re.findall(r'DisplayInfo\{"([^"]*)", displayId (\d+)', d)
        for name, did in found:
            if name == "CarVirtualDeviceActivityVD":
                return int(did)
        return None

    def stop(self):
        if self.alive():
            try:
                self.cmd("quit")
                self.proc.wait(timeout=5)
            except Exception:
                self.proc.kill()
        self.proc = None
        try:
            self.p.adb("forward", "--remove", "tcp:5277")
        except Exception:
            pass
        end = time.time() + 20
        while time.time() < end and self.projecting():
            time.sleep(1)
