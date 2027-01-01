"""The phone, as the Flip Calls bench sees it: adb with time limits, the phone's own clock and log, and readers of what is
really on the phone (displays, activities, Telecom, notifications, lock, Do Not Disturb, car). Nothing here judges; the
checks are in checks.py.

Every adb call has a time limit (over Wi-Fi a dead connection once waited 8 hours, 12-24). Times are the phone's own
clock (epoch seconds, $EPOCHREALTIME), so the Mac's clock never enters a measurement.
"""
import calendar
import re
import shlex
import os
import tempfile
import struct
import subprocess
import time

APP = "eu.coredo.flipcalls"
TC = "eu.coredo.flipcalls.testcaller"
CARD = "eu.coredo.flipcalls.CardActivity"
DIALER = "com.google.android.dialer"
# Call channels of the real apps, to recognise a real call between scenarios (the test messenger's own are skipped).
REAL_CALL_CHANNEL = re.compile(r"channel=(voip_notification|incoming_call|calls_v\d|phone_incoming_call|phone_ongoing_call)")


INT_EXTRAS = {"endafter"}


class AdbError(Exception):
    pass


class Line:
    __slots__ = ("t", "pid", "level", "tag", "msg")

    def __init__(self, t, pid, level, tag, msg):
        self.t, self.pid, self.level, self.tag, self.msg = t, pid, level, tag, msg

    def __repr__(self):
        return f"{self.t:.3f} {self.tag}: {self.msg}"


# logcat -v epoch: "  1798559586.723 31609 31609 I wm_on_resume_called: [...]"
LOG = re.compile(r"^\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+([VDIWEF])\s+(.+?)\s*: (.*)$")


class Phone:
    def __init__(self, serial, limit=60):
        self.serial, self.limit = serial, limit
        sf = self.sh("dumpsys SurfaceFlinger --display-id")
        # "Display 4630947043778501779 (HWC display 0): …": screencap wants these, not the logical ids 0 and 1.
        self.phys = {int(h): d for d, h in re.findall(r"^Display (\d+) \(HWC display (\d+)\)", sf, re.M)}

    # --- adb -------------------------------------------------------------------------------------------------------
    def adb(self, *args, timeout=None, binary=False, check=True):
        t0 = time.time()
        try:
            r = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, timeout=timeout or self.limit)
            if time.time() - t0 > 4:
                print(f"    (slow adb, {time.time() - t0:.0f} s: {' '.join(args)[:70]})", flush=True)
        except subprocess.TimeoutExpired:
            raise AdbError(f"adb gave no answer in {timeout or self.limit} s: {' '.join(args)[:80]}")
        if check and r.returncode != 0 and not r.stdout:
            err = r.stderr.decode(errors="replace").strip()
            if any(k in err for k in ("offline", "not found", "error: closed", "waiting for device")):
                # Wireless debugging drops now and then (12-29 21:40). Connected again, but this command may or may not
                # have run: the scenario it belongs to is an ERROR, the run goes on.
                for _ in range(8):
                    subprocess.run(["adb", "reconnect", "offline"], capture_output=True, timeout=30)
                    time.sleep(5)
                    s = subprocess.run(["adb", "-s", self.serial, "get-state"], capture_output=True, timeout=15)
                    if s.stdout.decode(errors="replace").strip() == "device":
                        raise AdbError(f"the connection to the phone dropped and came back ({err[:60]})")
            raise AdbError((err or f"adb exit {r.returncode}")[:200])
        return r.stdout if binary else r.stdout.decode(errors="replace")

    def sh(self, cmd, timeout=None):
        return self.adb("shell", cmd, timeout=timeout)

    def alive(self):
        try:
            return self.adb("get-state", timeout=15).strip() == "device"
        except AdbError:
            return False

    def now(self):
        return float(self.sh("echo $EPOCHREALTIME").strip())

    # --- commands to the apps --------------------------------------------------------------------------------------
    @staticmethod
    def _extras(kw):
        out = []
        for k, v in kw.items():
            if isinstance(v, bool):
                out += ["--ez", k, "true" if v else "false"]
            elif isinstance(v, int):
                # The receivers read most numbers as long; `endafter` (seconds) with getInt, which gives 0 for a long.
                out += ["--ei" if k in INT_EXTRAS else "--el", k, str(v)]
            elif isinstance(v, float):
                out += ["--ef", k, str(v)]
            else:
                out += ["--es", k, shlex.quote(str(v))]   # the phone's shell would split "Test Caller" in two
        return " ".join(out)

    def tc(self, do, **kw):
        """A command to the test messenger (testcaller .Cmd)."""
        self.sh(f"am broadcast -n {TC}/.Cmd --es do {do} {self._extras(kw)}")

    def app(self, **kw):
        """A test command to Flip Calls (TestReceiver); works only while its test mode is on, except `on`."""
        self.sh(f"am broadcast -n {APP}/.TestReceiver {self._extras(kw)}")

    # --- the log ---------------------------------------------------------------------------------------------------
    def mark(self, text):
        self.sh(f"log -t FlipCheck {text}")

    def log(self, since, buffers="main,system,events,crash"):
        """Every log line from `since` (phone epoch seconds) on, all buffers."""
        out = self.adb("logcat", "-d", "-v", "epoch", "-b", buffers, "-T", f"{since:.3f}", timeout=90)
        lines = []
        for raw in out.splitlines():
            m = LOG.match(raw)
            if m:
                t = float(m.group(1))
                if t >= since:
                    lines.append(Line(t, int(m.group(2)), m.group(3), m.group(4), m.group(5)))
        return lines

    # --- what is on the phone --------------------------------------------------------------------------------------
    def call_state(self):
        m = re.search(r"mCallState=(\d)", self.sh("dumpsys telephony.registry"))
        return int(m.group(1)) if m else None

    def device_state(self):
        """(base, committed): the hinge's own state and the one the system acts on (an override changes only the latter)."""
        d = self.sh("dumpsys device_state")
        b = re.search(r"mBaseState=Optional\[DeviceState\{identifier=(\d+), name='(\w+)'", d)
        c = re.search(r"mCommittedState=Optional\[DeviceState\{identifier=(\d+), name='(\w+)'", d)
        return (b.group(2) if b else None), (c.group(2) if c else None)

    def locked(self):
        m = re.search(r"isKeyguardShowing=(true|false)", self.sh("dumpsys window"))
        return None if not m else m.group(1) == "true"

    def zen(self):
        v = self.sh("settings get global zen_mode").strip()
        return int(v) if v.isdigit() else None

    def vibrations(self, since):
        """[(phone time, usage, package)] of the vibrations from `since` that a notification or a ringtone caused, as
        the vibrator service records them ("reason: Notification (pkg uid)"); only times, usages and packages."""
        if not hasattr(self, "_tz"):
            y, z = self.sh("date '+%Y %z'").split()
            self._tz = (int(y), (1 if z[0] == "+" else -1) * (int(z[1:3]) * 3600 + int(z[3:5]) * 60))
        year, off = self._tz
        out = []
        for ln in self.sh("dumpsys vibrator_manager").splitlines():
            m = re.match(r"^\s+(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d+) \|\s*\w+ \|\s*(\w+) \|.*\busage: (\w+) \|.*?"
                         r"(?:\| ([\w.]+) \(uid=\d+.*?)?reason: (\w+)(?: \(([\w.]+) )?", ln)
            if not m:
                continue
            mo, d, h, mi, s, ms, status, usage, caller, why, pkg = m.groups()
            if status.startswith("ignored"):
                continue   # refused by the system (e.g. ignored_app_ops, 0 ms): it never vibrated
            pkg = pkg or caller
            when = calendar.timegm((year, int(mo), int(d), int(h), int(mi), int(s))) - off + int(ms) / 10 ** len(ms)
            # The list gives no year: one from before New Year is last year's (01-01 00:51: a real call of 12-31,
            # read as this year's, lay in the future and stopped the run as a test that vibrated).
            if when > since + 2 * 86400:
                when = calendar.timegm((year - 1, int(mo), int(d), int(h), int(mi), int(s))) - off + int(ms) / 10 ** len(ms)
            if when >= since and usage in ("RINGTONE", "NOTIFICATION", "COMMUNICATION_REQUEST", "ALARM"):
                out.append((when, usage, pkg or why))
        return out

    def ringer(self):
        v = self.sh("settings get global mode_ringer").strip()
        return int(v) if v.isdigit() else None

    def displays(self):
        """{0: 'ON', 1: 'OFF'}: each display's state, from the display service's "Display States" list."""
        d = self.sh("dumpsys display")
        part = d.split("Display States:", 1)[1][:2000] if "Display States:" in d else ""
        return {int(i): s for i, s in re.findall(r"Display Id=(\d+)\s+Display State=(\w+)", part)}

    def wakefulness(self):
        """{power group: 0 asleep, 1 awake, 2 dreaming, 3 dozing}; group 0 is the inner display, 1 the cover."""
        return {int(g): int(w) for g, w in re.findall(r"powerGroupId: (\d+)\s+current wakefulness: (\d+)", self.sh("dumpsys power"))}

    def card_above(self):
        """The card's window above other apps (title "Flip Calls card"), or None: {display, on_screen, visible}."""
        d = self.sh("dumpsys window windows")
        m = re.search(r"Window #\d+ Window\{[0-9a-f]+ u\d+ Flip Calls card\}:(.*?)(?=\n  Window #|\Z)", d, re.S)
        if not m:
            return None
        b = m.group(1)
        disp = re.search(r"mDisplayId=(\d+)", b)
        return {"display": int(disp.group(1)) if disp else None, "on_screen": "isOnScreen=true" in b,
                "visible": re.search(r"mViewVisibility=0x0\b", b) is not None and "mHasSurface=true" in b}

    def activities(self):
        """[(display, task_visible, component, package)] from top to bottom of each display."""
        res, disp, vis = [], None, None
        for ln in self.sh("dumpsys activity activities").splitlines():
            m = re.match(r"^Display #(\d+)", ln)
            if m:
                disp = int(m.group(1)); continue
            m = re.match(r"^\s+\* Task\{.*?visible=(true|false)", ln)
            if m:
                vis = m.group(1) == "true"; continue
            m = re.match(r"^\s+\* Hist +#\d+: ActivityRecord\{\S+ u\d+ (\S+) t\d+", ln)
            if m and disp is not None:
                comp = m.group(1)
                pkg, cls = comp.split("/", 1)
                res.append((disp, vis, pkg + cls if cls.startswith(".") else cls, pkg))
        return res

    def telecom_calls(self):
        d = self.sh("dumpsys telecom")
        block = d.split("mCalls:", 1)[1].split("mCallAudioManager:", 1)[0] if "mCalls:" in d else ""
        return [("TestLine" in ln, re.search(r"state=(\w+)", ln).group(1)) for ln in block.splitlines() if "state=" in ln]

    def telecom_calls_of(self, pkg):
        """The states of the calls in Telecom that come from a phone account of this package."""
        d = self.sh("dumpsys telecom")
        block = d.split("mCalls:", 1)[1].split("mCallAudioManager:", 1)[0] if "mCalls:" in d else ""
        return [re.search(r"state=(\w+)", ln).group(1) for ln in block.splitlines() if "state=" in ln and f"{pkg}/" in ln]

    def notifications(self, pkgs=None):
        """[(pkg, id, channel, key)] of the posted notifications; only the packages asked for (others' content is theirs)."""
        res = []
        d = self.sh("dumpsys notification")
        part = d.split("Notification List:", 1)[1].split("attention state:", 1)[0] if "Notification List:" in d else d
        for ln in part.splitlines():
            m = re.search(r"NotificationRecord\(\S+: pkg=(\S+) user=\S+ id=(-?\d+) tag=(\S*) importance=\d+ key=(\S+?): Notification\(channel=(\S+)", ln)
            if m and (pkgs is None or m.group(1) in pkgs):
                res.append((m.group(1), int(m.group(2)), m.group(5), m.group(4)))
        return res

    def channel_visibility(self, pkg):
        """{channel id: lock-screen visibility} of a package's notification channels (-1 = hidden, the app's own
        setting otherwise); only channel ids and numbers, nothing of the content."""
        d = self.sh("dumpsys notification --noredact")
        part = d.split(f"AppSettings: {pkg} (", 1)
        if len(part) < 2:
            return {}
        block = part[1].split("AppSettings:", 1)[0]
        return {m.group(1): int(m.group(2)) for m in
                re.finditer(r"NotificationChannel\{mId='([^']+)'.*?mLockscreenVisibility=(-?\d+)", block)}

    def real_call_now(self):
        """A real call going on: a Telecom call not of the test line, or a call notification of a real app."""
        if any(not test for test, _ in self.telecom_calls()):
            return True
        d = self.sh("dumpsys notification")
        part = d.split("Notification List:", 1)[1].split("attention state:", 1)[0] if "Notification List:" in d else ""
        for ln in part.splitlines():
            if "NotificationRecord" in ln and TC not in ln and f"pkg={DIALER} " not in ln and REAL_CALL_CHANNEL.search(ln):
                return True
        return False

    def car_projection(self):
        """Android Auto projecting now (the car's screen): Telecom's car-mode apps, or UI mode car."""
        t = self.sh("dumpsys telecom")
        m = re.search(r"Current car mode apps:\s*\n(.*?)\n\s*Car mode history:", t, re.S)
        apps = m.group(1).strip() if m else ""
        car = re.search(r"mCarModeEnabled=(true|false)", self.sh("dumpsys uimode"))
        return bool(apps) or (car is not None and car.group(1) == "true")

    # --- sound -----------------------------------------------------------------------------------------------------
    def audio_route(self):
        """What the call sounds through, from the audio service: mode (3 = in communication), the mode owner's uid,
        the active communication device type (earpiece / speaker / bluetooth …) and the uids holding a route request."""
        d = self.sh("dumpsys audio")
        m = re.search(r"mAudioModeOwner: \S*AudioModeInfo\[mMode=(-?\d+), mPid=(\d+), mUid=(\d+)", d)
        dev = re.search(r"Active communication device: AudioDeviceAttributes: role:output type:(\w+)", d)
        # The current requests are lines of their own; the history lines (addClient/removeClient) start with a date.
        clients = [int(u) for u in re.findall(r"(?m)^\s*\[RouteClient: (\d+)\(", d)]
        return dict(mode=int(m.group(1)) if m else None, owner=int(m.group(3)) if m else None,
                    device=dev.group(1) if dev else None, clients=clients)

    ROUTE_LOG = "/data/local/tmp/flipcheck-route.txt"

    def route_sampler(self, secs=6.0):
        """Samples the call's sound route on the phone itself for `secs`, every ~0.2 s, each with the phone's clock:
        adb's own delay cannot hide a call that starts at the ear (Г2, О21). Read with route_samples()."""
        n = int(secs / 0.2)
        self.sh(f"nohup sh -c 'i=0; : > {self.ROUTE_LOG}; while [ $i -lt {n} ]; do "
                f"echo \"T $EPOCHREALTIME\" >> {self.ROUTE_LOG}; "
                f"dumpsys audio | grep -E \"mAudioModeOwner|Active communication device\" >> {self.ROUTE_LOG}; "
                f"i=$((i+1)); sleep 0.15; done' >/dev/null 2>&1 &")

    def route_samples(self):
        """[(phone time, mode, device)] from the last route_sampler(): one per sample, whatever order dumpsys prints."""
        out, cur = [], None
        for ln in self.sh(f"cat {self.ROUTE_LOG}").splitlines() + ["T end"]:
            if ln.startswith("T "):
                if cur and cur[0] is not None:
                    out.append(tuple(cur))
                cur = [None if ln == "T end" else float(ln[2:]), None, None]
            elif cur is not None and "mAudioModeOwner" in ln:
                m = re.search(r"mMode=(-?\d+)", ln); cur[1] = int(m.group(1)) if m else None
            elif cur is not None and "Active communication device" in ln:
                m = re.search(r"type:(\w+)", ln); cur[2] = m.group(1) if m else None
        return out

    def intercepted(self, pkg, nid):
        """Do Not Disturb holds back this notification (the notification service's record)."""
        d = self.sh("dumpsys notification --noredact")
        m = re.search(rf"NotificationRecord\(\S+: pkg={re.escape(pkg)} user=\S+ id={nid} [^\n]*\n((?:\s{{6,}}[^\n]*\n){{0,80}})", d)
        if not m:
            return None
        return "mIntercept=true" in m.group(1)

    def granted(self, pkg, perm):
        return f"{perm}: granted=true" in self.sh(f"dumpsys package {pkg}")

    def uid(self, pkg):
        m = re.search(r"\b(?:userId|appId)=(\d+)", self.sh(f"dumpsys package {pkg}"))
        return int(m.group(1)) if m else None

    # --- what the cover says ---------------------------------------------------------------------------------------
    OCR = os.path.expanduser("~/Library/Caches/flipcheck/ocr")
    OCR_SRC = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ocr.swift")

    def read_screen(self, img):
        """[(x, y, w, h, text)] on a screenshot, read on this Mac by Apple's Vision (tools/bench/ocr.swift)."""
        if not os.access(self.OCR, os.X_OK) or os.path.getmtime(self.OCR) < os.path.getmtime(self.OCR_SRC):
            os.makedirs(os.path.dirname(self.OCR), exist_ok=True)
            subprocess.run(["swiftc", "-O", "-o", self.OCR, self.OCR_SRC], check=True, capture_output=True, timeout=300)
        w, h, px = img
        with tempfile.NamedTemporaryFile(suffix=".raw", delete=False) as f:
            f.write(px)
        try:
            out = subprocess.run([self.OCR, str(w), str(h), f.name], capture_output=True, text=True, timeout=60).stdout
        finally:
            os.unlink(f.name)
        res = []
        for ln in out.splitlines():
            box, _, text = ln.partition("\t")
            x, y, bw, bh = (int(v) for v in box.split())
            res.append((x, y, bw, bh, text))
        return res

    @staticmethod
    def colour_share(img, rgb, tol=20, box=None):
        """Share of sampled pixels (every 4th) within `tol` of a colour: finds the test caller's known photo."""
        w, h, px = img
        x0, y0, x1, y1 = box or (0, 0, w, h)
        hit = n = 0
        for y in range(y0, y1, 4):
            row = y * w * 4
            for x in range(x0, x1, 4):
                i = row + x * 4
                n += 1
                if abs(px[i] - rgb[0]) <= tol and abs(px[i + 1] - rgb[1]) <= tol and abs(px[i + 2] - rgb[2]) <= tol:
                    hit += 1
        return hit / n if n else 0.0

    # --- pictures --------------------------------------------------------------------------------------------------
    def screen(self, display):
        """(width, height, rgba bytes) of a display, raw (no PNG to decode)."""
        raw = self.adb("exec-out", "screencap", "-d", self.phys[display], binary=True, timeout=60)
        w, h, fmt = struct.unpack_from("<III", raw, 0)
        px = w * h * 4
        head = len(raw) - px          # 12 or 16 bytes (a colour space field on newer Android)
        if head not in (12, 16) or fmt != 1:
            raise AdbError(f"screencap: unexpected format {fmt}, header {head}")
        return w, h, raw[head:]

    @staticmethod
    def stats(img, box=None):
        """Mean brightness (0–255) and how many distinct coarse colours a region has: black = 0 and 1."""
        w, h, px = img
        x0, y0, x1, y1 = box or (0, 0, w, h)
        total, n, colours = 0, 0, set()
        for y in range(y0, y1, 8):
            row = y * w * 4
            for x in range(x0, x1, 8):
                i = row + x * 4
                r, g, b = px[i], px[i + 1], px[i + 2]
                total += (r + g + b) // 3; n += 1
                colours.add((r >> 5, g >> 5, b >> 5))
        return (total / n if n else 0), len(colours)
