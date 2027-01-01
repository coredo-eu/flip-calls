"""The Flip Calls bench, rebuilt (2026-12-29): scenarios judged by what is really on the phone, not by the app's own log.

  python3 -I tools/bench/run.py <adb-serial> [scenario-or-row …] [--out DIR] [--list]

Rules every check here keeps (the review of the old bench, 12-29):
- A pass is an effect seen outside Flip Calls: an activity resumed on a given display (the system's event log and its
  activity list), a picture on the screen, a button press received by the test messenger, Telecom's call state. The
  app's own journal is never the proof of a "must".
- Times are the phone's own clock: "within 1 s" is measured between two of the phone's log lines.
- A scenario that cannot run here (phone locked when it needs unlocked, Do Not Disturb, …) is SKIPPED, counted apart,
  never as passed.
- The flip is driven as the hardware does it: the system's device state (cmd device_state) switches the displays and
  the lock screen, and Flip Calls gets the angle (in test mode only the angle's source is ours).
- Nothing vibrates (the test messenger never does); the owner's settings are read before and put back after.
"""
import json
import os
import re
import shlex
import struct
import time
import traceback
import unicodedata

from phone import APP, CARD, TC, AdbError, Phone

ROWS = {}        # matrix row → [scenario ids]
SCENARIOS = []   # (id, fn, meta)


class Skip(Exception):
    pass


class Fail(Exception):
    pass


class BenchError(Exception):
    """The bench could not set up what the scenario is about: neither a pass nor a fail of the app."""


def plain(s):
    """Without accents and case: what two readings of the same word share."""
    return "".join(ch for ch in unicodedata.normalize("NFKD", s) if not unicodedata.combining(ch)).lower().strip()


def fix(txt):
    """A word of the card read with an accent lost or gained is that word; anything else stays as read."""
    known = CARD_WORDS + VIDEO_WORDS + tuple(x for pair in BUTTONS for x in pair)
    return next((k for k in known if plain(k) == plain(txt)), txt)


class Stop(Exception):
    """The phone is the owner's again (a real call, opened, car): stop the whole run."""


def scenario(*rows, profiles=(None,), needs=(), only=None):
    """Registers a scenario for matrix rows; one run per profile. `only` = {row: profiles}: a row the scenario checks
    for these profiles only (the others' runs do not count for it)."""
    def reg(fn):
        for p in profiles:
            sid = fn.__name__ + (f"[{p}]" if p else "")
            mine = tuple(r for r in rows if not only or r not in only or p in only[r])
            SCENARIOS.append((sid, fn, dict(rows=mine, profile=p, needs=set(needs), doc=(fn.__doc__ or "").strip())))
            for r in mine:
                ROWS.setdefault(r, []).append(sid)
        return fn
    return reg


# The razr's device states (cmd device_state print-states). Checked 12-29: TENT (2) and HALF_OPENED_QVD (3) keep the cover
# lit and the inner screen off; HALF_OPENED_MAIN (4) and OPENED (5) light the inner screen and turn the cover off.
STATE = dict(closed=0, tent=2, half=4, open=5)
LABEL = dict(telegram="Telegram", signal="Signal", signal_tc="Signal", whatsapp="WhatsApp", viber="Viber")
FACE = (0x2F, 0x80, 0xED)   # the test caller's picture: a blue disc (testcaller Caller.face)
VIDEO_WORDS = ("Videohovor", "Video call", "Видеозвонок")
CARD_WORDS = ("Příchozí hovor", "Incoming call", "Входящий")
BUTTONS = (("Odmítnout", "Decline", "Отклонить"), ("Přijmout", "Answer", "Принять"))
DEADMAN = "/data/local/tmp/flipcheck-deadman"


def shown(act):
    """An activity for a report: ours and the test messenger's in full, anyone else's by package only."""
    if not act:
        return "nothing"
    return act[2] if act[3].startswith(APP) else f"{act[3]} (another app)"


class Ctx:
    """What a scenario works with."""

    def __init__(self, phone: Phone, profile, keep=None):
        self.p, self.profile, self.notes = phone, profile, []
        self.flipped = False
        self.keep = keep   # where a picture the verdict came from is kept (PNG), or None

    def keep_picture(self, img, name):
        """The cover as the check saw it, as a PNG beside the results: a failure can be looked at afterwards (01-01 13:30:
        "it reads 1 texts", and nothing to look at). Only the bench's own test caller is on it."""
        if not self.keep:
            return None
        import zlib
        w, h, px = img
        rows = b"".join(b"\0" + px[y * w * 4:(y + 1) * w * 4] for y in range(h))
        def chunk(k, d):
            return struct.pack(">I", len(d)) + k + d + struct.pack(">I", zlib.crc32(k + d) & 0xffffffff)
        path = os.path.join(self.keep, name + ".png")
        with open(path, "wb") as f:
            f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)) +
                    chunk(b"IDAT", zlib.compress(rows, 6)) + chunk(b"IEND", b""))
        return path

    # --- notes ---------------------------------------------------------------------------------------------------
    def note(self, s):
        self.notes.append(s)

    def fail(self, s):
        raise Fail(s)

    # --- the flip ------------------------------------------------------------------------------------------------
    def flip(self, where, angle=None):
        """closed / tent / half / open: the system's device state, and the angle for Flip Calls."""
        a = {"closed": 0.0, "tent": 40.0, "half": 90.0, "open": 180.0}[where] if angle is None else float(angle)
        ang = f"am broadcast -n {APP}/.TestReceiver --ef angle {a} >/dev/null; "
        # The order of a real hinge: opening, the lid's state changes in the first degrees and the open angle comes at
        # the end; closing, the angle falls and the lid's state comes last. (12-29 18:50: the angle first on opening
        # made the app open the messenger's screen on the inner display while it was still off: refused.)
        if where == "closed":
            self.p.sh(ang + "cmd device_state state reset")
        else:
            # A safety net on the phone itself: if the bench dies, the phone is "closed" again in 2 minutes. A newer
            # flip rewrites the token, so an older net never fires in the middle of a later scenario.
            tok = f"{time.time():.0f}{os.getpid()}"
            self.p.sh(f"cmd device_state state {STATE[where]}; sleep 0.3; " + ang + f"echo {tok} > {DEADMAN}; "
                      f"nohup sh -c 'sleep 120; [ \"$(cat {DEADMAN})\" = {tok} ] && cmd device_state state reset' "
                      f">/dev/null 2>&1 &")
            self.flipped = True
        time.sleep(0.6)

    def move(self, frm, to, ms=800, ring_at=None, profile=None):
        """The flip moved as a hand moves it: the app's angle trace from `frm` to `to` degrees over `ms` (a report
        every 40 ms, as the hinge sensor), the system's device state switched where the razr switches it (at 15° the
        lid, at 150° fully open), all on the phone in one shell so adb adds no delay. ring_at: an angle at which the
        test messenger rings (a call that comes while the flip moves). Returns the phone time the movement began.
        Needs an app with the trace command (12-29); an older one is a bench ERROR, not a verdict."""
        steps = max(2, ms // 40)
        pts = [(round(i * ms / steps), frm + (to - frm) * i / steps) for i in range(steps + 1)]
        trace = ",".join(f"{t_}:{a:.1f}" for t_, a in pts)
        def state_of(a):
            return 5 if a >= 150 else (4 if a > 15 else 0)
        cmds, last_t, cur = [], 0, state_of(frm)
        rung = ring_at is None
        for t_, a in pts:
            want = state_of(a)
            hit_ring = not rung and ((frm < to and a >= ring_at) or (frm > to and a <= ring_at))
            if want != cur or hit_ring:
                if t_ > last_t:
                    cmds.append(f"sleep {(t_ - last_t) / 1000:.2f}")
                last_t = t_
                if want != cur:
                    cmds.append("cmd device_state state reset" if want == 0 else f"cmd device_state state {want}")
                    cur = want
                if hit_ring:
                    # In the background: a cold start of the messenger must not hold up the rest of the movement.
                    cmds.append(f"(am broadcast -n {TC}/.Cmd --es do ring --es profile {profile or self.profile} >/dev/null &)")
                    rung = True
                    self.last_move_ring_ms = t_
        if to > 15:
            tok = f"{time.time():.0f}{os.getpid()}"
            cmds.append(f"echo {tok} > {DEADMAN}; nohup sh -c 'sleep 120; [ \"$(cat {DEADMAN})\" = {tok} ] && "
                        f"cmd device_state state reset' >/dev/null 2>&1 &")
            self.flipped = True
        closed_ms = next((t_ for t_, a in pts if a <= 15), None) if to <= 15 else None
        t0 = self.p.now()
        self.p.sh(f"am broadcast -n {APP}/.TestReceiver --es trace {shlex.quote(trace)} >/dev/null; " + "; ".join(cmds))
        self.last_move = dict(t0=t0, closed_at=None if closed_ms is None else t0 + closed_ms / 1000)
        self.wait(lambda l: l.tag == "FlipCalls" and "test trace:" in l.msg and "angles" in l.msg, t0 - 0.2, 3,
                  "this app build has no angle trace (older than 12-29)", bench=True)
        time.sleep(max(0.0, ms / 1000 - (self.p.now() - t0)) + 0.3)
        return t0

    def asleep(self, timeout=12):
        """Puts the phone to sleep as it is when a real call comes: both power groups asleep or dozing, the inner one
        asleep (only then an app's wake lock lights the inner screen, as Signal's did at 12-29 09:29; right after an
        emulated flip Motorola leaves it awake with the screen off)."""
        if self.p.wakefulness().get(0) != 0:
            # The inner group goes back to asleep only by the lid closing (Motorola's lid path); dozing after an app
            # woke it, it would not light again. An emulated open and close, a second, as the phone in a hand.
            self.p.sh("cmd device_state state 5; sleep 1.2; cmd device_state state reset; sleep 1.5")
        self.p.sh("input keyevent 223")   # KEYCODE_SLEEP
        end = time.time() + timeout
        w = {}
        while time.time() < end:
            w = self.p.wakefulness()
            if w.get(0) == 0 and w.get(1, 0) in (0, 3):
                time.sleep(1.0)
                return
            time.sleep(0.7)
        raise BenchError(f"the phone did not go to sleep (power groups {w}, displays {self.p.displays()})")

    def inner_woken(self, since, by=None):
        """Something woke the inner display's power group after `since` (system log)."""
        return [l for l in self.p.log(since, "system") if l.tag == "PowerGroup" and "Waking up power group" in l.msg
                and "groupId=0" in l.msg and (by is None or by in l.msg)]

    # --- the test messenger --------------------------------------------------------------------------------------
    def ring(self, profile=None, timeout=6, **kw):
        """Rings; returns the phone time of the test messenger's "event=ring" (or the legacy line)."""
        t = self.p.now()
        prof = profile or self.profile
        if prof == "signal_tc":   # Signal with Core-Telecom, as on the owner's phone (doc 2 §2)
            prof, kw["telecom"] = "signal", True
        if prof:
            kw["profile"] = prof
        self.p.tc("ring", **kw)
        ln = self.wait(lambda l: l.tag == "FakeCaller" and ("event=ring " in l.msg or l.msg.startswith("ringing")), t, timeout,
                       "the test messenger did not ring", bench=True)
        if kw.get("telecom"):
            self.wait(lambda l: self.is_event(l, "telecom_added"), t, timeout,
                      "Telecom did not take the Signal call: it rang without Core-Telecom", bench=True)
        m = re.search(r"\bid=(\d+)", ln.msg)
        self.ring_id = int(m.group(1)) if m else None
        if "who" not in kw and self.ring_id is not None and self.p.zen():
            time.sleep(0.3)
            if self.p.intercepted(TC, self.ring_id):
                raise BenchError("Do Not Disturb held the test call back (not let through as a repeat caller)")
        posted = [l for l in self.p.log(t, "events") if l.tag == "notification_enqueue" and f",{TC}," in l.msg
                  and (self.ring_id is None or f",{TC},{self.ring_id}," in l.msg)]
        return posted[0].t if posted and posted[0].t <= ln.t else ln.t

    def cancel(self):
        self.p.tc("cancel")

    # --- waiting on the log --------------------------------------------------------------------------------------
    def wait(self, pred, since, timeout, why, bench=False):
        """The first log line from `since` that `pred` accepts. Not there in time: the app failed (Fail), or, with
        bench=True, the bench's own setup did not happen (BenchError: neither pass nor fail)."""
        end = time.time() + timeout
        while True:
            for ln in self.p.log(since):
                if pred(ln):
                    return ln
            if time.time() > end:
                raise (BenchError if bench else Fail)(why)
            time.sleep(0.4)

    @staticmethod
    def is_event(ln, name):
        """The test messenger's event `name`, the exact word: `answer` is not `answer_ignored` or `answer_failed`."""
        return ln.tag == "FakeCaller" and re.search(rf"\bevent={re.escape(name)}(\s|$)", ln.msg) is not None

    def in_call(self, since, timeout=8):
        """The test messenger's call is in progress (connected, or the in-call notification is up): the setup of a
        scenario about a running call; missing = ERROR."""
        return self.wait(lambda l: any(self.is_event(l, e) for e in ("connected", "ongoing_posted", "audio_on")), since,
                         timeout, "the test messenger's call did not get going", bench=True)

    def setup_event(self, name, since, timeout=6):
        """An event the scenario's setup needs from the test messenger (connected, speaker on): missing = ERROR."""
        return self.wait(lambda l: self.is_event(l, name), since, timeout, f"the test messenger gave no {name}", bench=True)

    def lines(self, since, pred):
        return [l for l in self.p.log(since) if pred(l)]

    def fc_event(self, name, since, timeout=6):
        return self.wait(lambda l: self.is_event(l, name), since, timeout, f"the test messenger saw no {name}")

    def no_fc_event(self, name, since, secs):
        time.sleep(secs)
        bad = self.lines(since, lambda l: self.is_event(l, name))
        if bad:
            raise Fail(f"must not happen: test messenger {name} at +{bad[0].t - since:.2f} s")

    # --- the card, judged by the system ----------------------------------------------------------------------------
    CARD_WIN = "eu.coredo.flipcalls/eu.coredo.flipcalls.CardActivity"

    def _resumes(self, since):
        return [l for l in self.p.log(since, "events") if l.tag == "wm_on_resume_called" and CARD in l.msg]

    def card_up(self, since, within=1.0, settle=2.5):
        """The card came up on the cover within `within` s of `since`: resumed (system event log), on display 1
        (activity list), and a lit picture there."""
        time.sleep(min(settle, within + 1.5))
        r = self._resumes(since)
        if not r:
            self.fail("no caller card: the card screen was never resumed")
        dt = r[0].t - since
        acts = self.p.activities()
        on = [a for a in acts if a[2] == CARD]
        elsewhere = sorted({a[0] for a in on if a[0] > 1})
        if elsewhere:
            self.fail(f"the card screen was put on display {elsewhere}, not the cover (a virtual display: the car's?)")
        if not any(a[0] == 1 and a[1] for a in on):
            top = next((a for a in acts if a[0] == 1 and a[1]), None)
            self.fail(f"the card screen is not visible on the cover (it is on: {sorted({a[0] for a in on}) or 'none'}; "
                      f"on top of the cover: {shown(top)})")
        d, w = self.p.displays(), self.p.wakefulness()
        if d.get(1) != "ON" or w.get(1) != 1:
            self.fail(f"the cover is not on (display {d.get(1)}, power group {w.get(1)}): the card is there but dark")
        img = self.p.screen(1)
        bright, colours = self.p.stats(img)
        if bright < 25 or colours < 4:
            self.fail(f"the cover shows no card (brightness {bright:.0f}, {colours} colours)")
        if dt > within:
            self.fail(f"the card came {dt:.2f} s after the ring, more than {within} s")
        # Shown, not only started: the window manager may start the card and never show it (12-29 23:20: dark cover
        # after closing again from half-open). Its taking the input focus is when it is really on the screen.
        seen = [l for l in self.p.log(since, "events") if l.tag == "input_focus" and "Focus entering" in l.msg and self.CARD_WIN in l.msg]
        if seen and seen[0].t - since > within + 1.4:
            self.fail(f"the card was started in {dt:.2f} s but shown only {seen[0].t - since:.2f} s after the ring")
        self.note(f"card up in {dt:.2f} s" + (f", shown in {seen[0].t - since:.2f} s" if seen else ""))
        self.last_cover = img
        return dt

    def card_reads(self, name="Test Caller", app=None, photo=None, buttons=True, img=None, video=False):
        """What the cover really shows, read from its picture on this Mac: the caller's name, the messenger's name,
        "incoming call", both buttons (or none, for a call this card must not answer), the caller's picture (the
        test caller's blue disc) or its initial, and nothing else on the screen — a banner or another app's window
        over the card shows as text the card does not have. Text that is not ours is never printed (others' content)."""
        img = img or self.p.screen(1)
        words = self.p.read_screen(img)
        # Read as the eye reads it: the recogniser drops a háček now and then ("Prichozí hovor" on a dark card, 12-29)
        words = [(x, y, w_, h, fix(txt)) for x, y, w_, h, txt in words]
        texts = [w[4] for w in words]
        app = app or LABEL.get(self.profile)
        missing = []
        if not any(name == x or name in x for x in texts):
            missing.append(f"the name {name!r}")
        if app and not any(app == x for x in texts):
            missing.append(f"the messenger {app!r}")
        kind = VIDEO_WORDS if video else CARD_WORDS
        if not any(x in kind for x in texts):
            missing.append("'video call'" if video else "'incoming call'")
        have_buttons = [any(x in pair for x in texts) for pair in BUTTONS]
        if buttons and not all(have_buttons):
            missing.append("both buttons")
        if not buttons and any(have_buttons):
            self.fail("the card offers a button it must not have")
        if missing:
            kept = self.keep_picture(img, f"cover-{self.profile}-{int(time.time())}")
            self.fail("the cover does not show " + ", ".join(missing) + f" (it reads {len(texts)} texts"
                      + (f"; picture {os.path.basename(kept)}" if kept else "") + ")")
        share = self.p.colour_share(img, FACE)
        if photo is True and share < 0.01:
            self.fail(f"no caller picture on the card (its colour on {share:.1%} of the cover)")
        if photo is False and share > 0.002:
            self.fail(f"a picture on the card where the caller has none ({share:.1%})")
        known = set(kind) | {name, app} | {x for pair in BUTTONS for x in pair}
        initials = "".join(p[:1] for p in name.split()[:2]).upper()   # CardActivity.initials(): "TC" for Test Caller
        other = [w for w in words if not (w[4] in known or name in w[4] or w[4].upper() in (initials, initials[:1]))]
        if other:
            self.fail(f"something else is on the cover: {len(other)} texts that are not the card's "
                      f"(at y = {', '.join(str(w[1]) for w in other[:4])})")
        self.note(f"card reads: name, {app}, buttons={buttons}, picture {share:.1%}")

    def no_card(self, since, secs=3.0):
        time.sleep(secs)
        r = self._resumes(since)
        if r:
            self.fail(f"must not: our card came up at +{r[0].t - since:.2f} s")
        if any(a[2] == CARD for a in self.p.activities()):
            self.fail("must not: our card screen is there")

    def card_gone(self, since, within=1.0):
        """The card left within `within` s of `since` (the system's activity events, then the activity list)."""
        time.sleep(within + 1.0)
        gone = [l for l in self.p.log(since, "events")
                if l.tag in ("wm_on_paused_called", "wm_on_stop_called", "wm_on_destroy_called", "wm_finish_activity") and CARD in l.msg]
        if any(a[2] == CARD and a[1] for a in self.p.activities()):
            self.fail("the card is still on the screen")
        if gone and gone[0].t - since > within:
            self.fail(f"the card left {gone[0].t - since:.2f} s after the call ended, more than {within} s")
        if gone:
            self.note(f"card gone in {gone[0].t - since:.2f} s")

    # --- buttons on the card ---------------------------------------------------------------------------------------
    # The card's buttons act on a swipe up (pockets, 2026-12-22). Centres on the razr 60 ultra cover (1080×1272):
    # Decline 302,737 and Answer 777,737.
    def swipe(self, which):
        x = {"answer": 777, "decline": 302}[which]
        self.p.sh(f"input -d 1 swipe {x} 737 {x} 460 300")


# --- the run -------------------------------------------------------------------------------------------------------
class Run:
    def __init__(self, phone: Phone, out, car=False):
        self.p, self.out = phone, out
        os.makedirs(out, exist_ok=True)
        self.results = []
        self.want_car = car     # --car: the car scenarios run, last, with the car emulator this run starts
        self.car = None

    def snapshot(self):
        return dict(ringer=self.p.ringer(), zen=self.p.zen(), state=self.p.device_state())

    def guard(self):
        if not self.p.alive():
            raise Stop("the phone does not answer over adb")
        if self.p.call_state() != 0 or self.p.real_call_now():
            raise Stop("a real call is going on")
        base, _ = self.p.device_state()
        if base != "CLOSED_HALL":
            raise Stop(f"the phone was opened (its hinge says {base})")
        if self.p.car_projection() and not (self.car and self.car.alive()):
            raise Stop("Android Auto is projecting: the phone is in a car")

    def precheck(self, meta):
        if not getattr(self, "_mic_ok", False):
            if not self.p.granted(TC, "android.permission.RECORD_AUDIO"):
                raise BenchError("the test messenger has no microphone permission (pm grant … RECORD_AUDIO)")
            self._mic_ok = True
        z = self.p.zen()
        if z and not meta["needs"] & {"dnd", "set_dnd"}:
            # The owner's night mode (Noční klid, 20:00-7:30) is left as it is. It lets a repeat caller through, and the
            # bench's caller is one once it rang within 15 minutes (ZenModeFiltering.RepeatCallers): each ring is then
            # checked not held back (Ctx.ring). Without repeat callers allowed, nothing can ring: skip.
            if "PRIORITY_CATEGORY_REPEAT_CALLERS" not in self.p.sh("dumpsys notification | grep -m1 mConsolidatedPolicy="):
                raise Skip(f"Do Not Disturb is on (zen {z}) and lets no repeat caller through")
            if time.time() - getattr(self, "_repeat_seeded", 0) > 600:
                self.p.tc("ring", profile="telegram")
                time.sleep(1.5)
                self.p.tc("cancel")
                time.sleep(1.5)
                self.p.sh("am force-stop eu.coredo.flipcalls.testcaller")
                self._repeat_seeded = time.time()
        if "dnd" in meta["needs"] and not z:
            raise Skip("needs Do Not Disturb on")
        lk = self.p.locked()
        if "locked" in meta["needs"] and lk is False:
            raise Skip("needs the phone locked")
        if "unlocked" in meta["needs"] and lk is not False:
            raise Skip("needs the phone unlocked (touch the fingerprint sensor)")

    def tidy(self, ctx):
        for cmd in ("cancel", "tel_cancel"):
            try:
                self.p.tc(cmd)
            except AdbError:
                pass
        if ctx is None or ctx.flipped:
            self.p.sh("cmd device_state state reset")
        self.p.app(angle=0.0)
        time.sleep(1.5)

    # A test call never vibrates (the owner, 12-24): only real calls may. Ours, the test line's dialer and Telecom.
    QUIET = (APP, TC, "com.google.android.dialer", "com.android.server.telecom", "com.android.dialer")

    def one(self, sid, fn, meta):
        t0 = time.time()
        ctx = None
        try:
            buzz_from = self.p.now()
        except AdbError:
            buzz_from = time.time()
        try:
            self.guard()
            # The messenger as a push finds it: its process started by the call, no window of it anywhere. A test
            # messenger left running with its task on the cover is not how a real one is (12-29 17:2x: its leftover
            # call screen came over the card; a running one with a window on the cover lit the cover, not the inner
            # screen, so Signal's 09:29 case did not happen). Only our own test app is stopped.
            self.p.sh("am force-stop eu.coredo.flipcalls.testcaller")
            self.p.app(on=True, lease=180000)
            self.precheck(meta)
            ctx = Ctx(self.p, meta["profile"], keep=self.out)
            ctx.car = self.car
            ctx.last_cover = None
            self.p.app(angle=0.0)
            time.sleep(0.8)
            if not meta["needs"] & {"unlocked", "awake"}:
                ctx.asleep()
            fn(ctx) if meta["profile"] is None else fn(ctx, meta["profile"])
            verdict, why = "PASS", ""
        except Skip as e:
            verdict, why = "SKIP", str(e)
        except Fail as e:
            verdict, why = "FAIL", str(e)
        except BenchError as e:
            verdict, why = "ERROR", f"bench: {e}"
        except Stop:
            raise
        except AdbError as e:
            verdict, why = "ERROR", f"adb: {e}"
        except Exception as e:
            verdict, why = "ERROR", f"{type(e).__name__}: {e}\n{traceback.format_exc(limit=3)}"
        finally:
            try:
                self.tidy(ctx)
            except AdbError:
                pass
        try:
            buzz = [v for v in self.p.vibrations(buzz_from) if v[2] in self.QUIET or v[1] == "RINGTONE"]
        except AdbError:
            buzz = []
        if buzz:
            self.record(sid, meta, "ERROR", f"bench: the phone vibrated during the test ({buzz[0][1]} by {buzz[0][2]}): "
                        "the run stops (test calls must never vibrate)", ctx.notes if ctx else [], time.time() - t0)
            raise Stop("a test vibrated")
        # Opened by hand while the test ran, and closed again before its end (Motorola logs "lid state changed: CLOSED ->
        # OPEN"). What the test saw was the owner's doing, not the app's: not counted (01-01 15:33: reopened mid-ring, two
        # false failures). Only in a test that never flips the phone itself: the bench's own flips log the same line.
        moved = []
        if ctx is not None and not ctx.flipped:
            try:
                moved = [l for l in self.p.log(buzz_from, "system") if "lid state changed: CLOSED -> OPEN" in l.msg]
            except AdbError:
                pass
        if moved:
            self.record(sid, meta, "ERROR", f"bench: the phone was opened by hand during the test (+{moved[0].t - buzz_from:.1f} s):"
                        f" not counted ({verdict.lower()}: {why[:80]})", ctx.notes if ctx else [], time.time() - t0)
            raise Stop("the phone was opened during the test")
        return self.record(sid, meta, verdict, why, ctx.notes if ctx else [], time.time() - t0)

    def record(self, sid, meta, verdict, why, notes=(), secs=0.0):
        res = dict(id=sid, rows=list(meta["rows"]), profile=meta["profile"], verdict=verdict, why=why,
                   notes=list(notes), secs=round(secs, 1), at=time.strftime("%Y-%m-%d %H:%M:%S"))
        self.results.append(res)
        with open(os.path.join(self.out, "results.jsonl"), "a") as f:
            f.write(json.dumps(res, ensure_ascii=False) + "\n")
        mark = {"PASS": "✓", "FAIL": "✗", "SKIP": "–", "ERROR": "!"}[verdict]
        print(f"{mark} {sid:40s} {verdict:5s} {why.splitlines()[0] if why else '; '.join(res['notes'])}", flush=True)
        return res

    def all(self, chosen):
        before = self.snapshot()
        stopped = None
        try:
            plain = [c for c in chosen if "car" not in c[2]["needs"]]
            in_car = [c for c in chosen if "car" in c[2]["needs"]]
            for sid, fn, meta in plain:
                self.one(sid, fn, meta)
            if in_car and not self.want_car:
                for sid, fn, meta in in_car:
                    self.record(sid, meta, "SKIP", "the car scenarios run with --car (the car emulator on this computer)")
            elif in_car:
                self.guard()
                from car import Car, CarError
                self.car = Car(self.p)
                try:
                    self.car.start()
                except CarError as e:
                    for sid, fn, meta in in_car:
                        self.record(sid, meta, "ERROR", f"bench: {e}")
                    in_car = []
                for sid, fn, meta in in_car:
                    if not self.car.alive() or not self.car.projecting():
                        self.record(sid, meta, "ERROR", "bench: the car emulator lost its connection")
                        continue
                    self.one(sid, fn, meta)
        except Stop as e:
            stopped = str(e)
            print(f"STOPPED: {e}")
        finally:
            try:
                self.p.sh("cmd device_state state reset; echo done > " + DEADMAN)
                self.p.app(sensor=True, on=False)
            except AdbError:
                pass
            if self.car:
                self.car.stop()
        after = self.snapshot()
        changed = {k: (before[k], after[k]) for k in before if before[k] != after[k]}
        summary = self.summary(stopped, changed)
        with open(os.path.join(self.out, "summary.txt"), "w") as f:
            f.write(summary)
        print(summary)
        if stopped:
            return 3
        return 1 if any(r["verdict"] in ("FAIL", "ERROR") for r in self.results) else 0

    def summary(self, stopped, changed):
        n = {v: sum(r["verdict"] == v for r in self.results) for v in ("PASS", "FAIL", "SKIP", "ERROR")}
        s = [f"result: {n['PASS']} passed, {n['FAIL']} failed, {n['ERROR']} errors, {n['SKIP']} skipped (not counted as passed)"]
        if stopped:
            s.append(f"stopped early: {stopped}")
        if changed:
            s.append(f"!! the phone's settings differ after the run: {changed}")
        rows = {}
        for r in self.results:
            for row in r["rows"]:
                rows.setdefault(row, []).append(r["verdict"])
        s.append("rows: " + " ".join(f"{k}={'/'.join(sorted(set(v)))}" for k, v in sorted(rows.items())))
        return "\n".join(s) + "\n"


def choose(names):
    if not names:
        return list(SCENARIOS)
    out = []
    for sid, fn, meta in SCENARIOS:
        base = sid.split("[")[0]
        if any(n in (sid, base) or n in meta["rows"] for n in names):
            out.append((sid, fn, meta))
    return out
