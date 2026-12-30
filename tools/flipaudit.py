#!/usr/bin/env python3
"""flipaudit: judge every REAL call Flip Calls saw, from the phone's own logs.

Usage (stdlib only, works under ``python3 -I``)::

    python3 -I tools/flipaudit.py --logcat logcat.txt --journal journal.txt \\
        [--telecom telecom.txt] [--audit audit.txt] [--year 2026] [--utc-offset 1]

Exit status: 0 no call FAILed, 1 at least one call FAILed, 2 the inputs could not be read
or hold nothing to judge.

Inputs and how to fetch them
----------------------------
``--logcat``   ``adb -s <serial> logcat -d -b main -b system -b crash -v time > logcat.txt``
               System evidence: lid state, display wakes, activity starts and their display,
               our card's window transitions, call notifications posted and removed (as
               Motorola's launcher logs them), and the app's own ``I/FlipCalls`` lines.
``--journal``  ``adb -s <serial> shell dumpsys activity service eu.coredo.flipcalls/.CallListener > journal.txt``
               The app's event log, in any app language (the patterns are built from
               ``app/src/main/res/values*/strings.xml``). 1 s resolution, last 400 lines.
``--telecom``  ``adb -s <serial> shell dumpsys telecom > telecom.txt``
               History of self-managed calls (Signal), test-line
               calls, and the Android Auto projection periods.
``--audit``    ``adb -s <serial> shell dumpsys activity service eu.coredo.flipcalls/.CallListener audit > audit.txt``
               (not produced by the app yet). JSON lines, each with ``t`` (epoch ms) and ``ev``:
               ``notif``, ``gone``, ``env``, ``card``, ``act``, ``test``. Unknown fields and events
               are ignored. Times are turned into local time with this computer's zone, or
               with ``--utc-offset``.

At least one of --journal and --audit is needed: they say which calls there were.
Journal and logcat lines carry no year: it comes from --year, else from the telecom or audit
dates, else from today.

What counts as evidence
-----------------------
* The app's own record of what it DID or failed to do (a button pressed, a failure, a route) is
  taken as true.
* The app's own record of what it SHOWED is only a claim: Android can refuse the screen while
  the journal says "showed the caller card". PASS for a screen needs the system's activity log.
* FAIL needs evidence. Where the logs cannot tell, the rule says INSUFFICIENT EVIDENCE.
* A call's verdict: FAIL if any rule fails, else WARN if any warns, else INSUFFICIENT if the
  call rang and the rule about the ringing screen (А1, А18, Б1, Д9) could not be judged, or if
  no rule passed; else PASS.

Test activity is left out: the journal's "test: on" .. "test: off" windows, the package
eu.coredo.flipcalls.testcaller, the test line's phone account (testcaller/.TestLine) and numbers
+1 555-555-01xx, and audit notifications with ``as`` (a test notification imitating an app).
A test run that left no such trace cannot be told from real use.

Rules (ids are the rows of the matrix in FLIP-CALLS.md) and what each cannot judge
---------------------------------------------------------------------------------
А1   Closed phone rings: our card is on the cover (display 1) within 1 s (0.25 s of log slack);
     a start Android refused, or on another display, is not a card. An app waking display 0
     during the ring is evidence (WARN if the card is there).
     Cannot: see pixels, or anything drawn over the card without an activity start (a pop-up
     banner); judge without the activity log for that time; judge while the lid was moving.
     Not applied to Do Not Disturb (А18), call waiting, or the Phone app in the car (Д9).
А3   "Answer" swiped on the card (also А7's failures): the call goes into "in call".
     Cannot: tell whether sound was heard; see a swipe the app did not record.
А7   Opened fully while ringing closed: answered.
     Cannot: judge without a lid line from the system or the audit; tell who answered.
А12  Caller gives up or answered elsewhere: the card closes within 1 s (0.25 s slack) of the
     call notification's removal (or Telecom's disconnect).
     Cannot: judge without one of those two, or without the window transition log.
А18  Do Not Disturb silences the call: no card, no screen wake, the flip does nothing.
     Cannot: see the Do Not Disturb setting itself. A card after "silenced" in the journal may be
     А19 (a second, allowed call) - a WARN; only the audit's notification key makes it a FAIL.
Б1   Open phone: nothing of ours on screen (no card activity), nothing answered or declined
     without a flip movement. Applied to any call with the lid open.
     Cannot: judge without the activity log or audit; see the car or headset.
Б2   Open phone ringing, closed: declined.
     Cannot: know whether "close to hang up" is switched off (assumed on).
В1   (also Г4) Closed during a call on the earpiece: ends.
     Cannot: judge when the route before the closing was not logged; judge without a lid line
     (then only the app's own actions are checked); tell emergency calls apart beyond the app's
     own line.
В2   (also В3-В6) Closed during a call on speaker, Bluetooth, headset, car or video: not ended.
     Cannot: as В1.
Г1   Closed during a call: the calling app's own call screen is on the cover.
     Cannot: see a screen brought forward without an activity start (INSUFFICIENT).
Г2   Answered closed: sound on speaker or car, not the earpiece. From the app's own route lines.
     Cannot: hear the call; judge when the app wrote no route line.
Д9   Regular call, closed phone, car: the Phone app's own call screen on the cover, not our card.
     Cannot: judge the car's Answer button unless pressed.
И1   One call screen: while ringing with our card up, the calling app does not also put an
     activity on the cover.
     Cannot: see banners, pop-ups or car screens.

The other switches (open to answer, close to hang up, keep speaker calls, the card) are taken
as on unless the audit says ``pref_off``.

Not judged at all: pictures and names on the card, ringtone and vibration, what was on screen
pixel by pixel, calls Flip Calls never saw.
"""
from __future__ import annotations

import argparse
import bisect
import datetime as dt
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

DEFAULT_RES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")

APP = "eu.coredo.flipcalls"
TEST_PKG = APP + ".testcaller"
CARD_CLASS = APP + ".CardActivity"
INNER, COVER = 0, 1

PHONE_PKGS = ("com.google.android.dialer", "com.android.dialer", "com.motorola.dialer")
BRANDS = {
    "WhatsApp": "com.whatsapp",
    "WhatsApp Business": "com.whatsapp.w4b",
    "Telegram": "org.telegram.messenger",
    "Telegram X": "org.thunderdog.challegram",
    "Signal": "org.thoughtcrime.securesms",
    "Viber": "com.viber.voip",
}
ALIASES = {"org.telegram.messenger.web": "org.telegram.messenger", "com.android.dialer": PHONE_PKGS[0],
           "com.motorola.dialer": PHONE_PKGS[0],
           "com.android.phone": PHONE_PKGS[0]}   # the SIM calls' phone account in Telecom

LIMIT = 1.0 + 0.25          # "within 1 s" of the matrix, plus log slack
CONTINUES = 5.0             # a call still going this long after a flip movement was not ended by it
OK_START = (0, 2, 3)        # ActivityManager: started, task brought to front, delivered to top
TEST_NUMBER = re.compile(r"^1?55555501\d{2}$")

PASS, WARN, FAIL, NODATA = "PASS", "WARN", "FAIL", "INSUFFICIENT"
RING_RULES = ("А1", "А18", "Б1", "Д9")


def canon(pkg):
    return ALIASES.get(pkg, pkg)


def secs(d):
    """A naive local datetime as seconds; all sources share this scale."""
    return (d - dt.datetime(1970, 1, 1)).total_seconds()


def stamp(t, ms=True):
    d = dt.datetime(1970, 1, 1) + dt.timedelta(seconds=t + (0.0005 if ms else 0))
    return d.strftime("%m-%d %H:%M:%S") + (".%03d" % (d.microsecond // 1000) if ms else "")


class Event:
    """Something the app recorded (journal, its logcat lines, audit). [res]: time resolution."""

    def __init__(self, t, kind, app=None, src="journal", res=1.0, **data):
        self.t, self.kind, self.app, self.src, self.res, self.data = t, kind, app, src, res, data

    def get(self, name, default=None):
        return self.data.get(name, default)


# ---- the app's journal, in any language ----------------------------------------------------------------------

def android_text(raw):
    """A string resource's text as Android shows it."""
    raw = raw or ""
    if len(raw) >= 2 and raw[0] == '"' and raw[-1] == '"':
        raw = raw[1:-1]
    return re.sub(r"\\(u[0-9a-fA-F]{4}|.)", lambda m: chr(int(m.group(1)[1:], 16)) if len(m.group(1)) > 1
                  else {"n": "\n", "t": "\t"}.get(m.group(1), m.group(1)), raw)


def load_strings(res_dir):
    """{language: {name: text}}; "en" is the default values folder."""
    out = {}
    for folder in sorted(os.listdir(res_dir)):
        if folder != "values" and not re.match(r"^values-[a-z]{2}(-r[A-Z]{2})?$", folder):
            continue
        path = os.path.join(res_dir, folder, "strings.xml")
        if not os.path.isfile(path):
            continue
        strings = {}
        for node in ET.parse(path).getroot().findall("string"):
            strings[node.get("name")] = android_text("".join(node.itertext()))
        out["en" if folder == "values" else folder[len("values-"):]] = strings
    if "en" not in out:
        raise ValueError("no values/strings.xml under the res folder")
    return out


PLACEHOLDER = re.compile(r"%(?:(\d+)\$)?([sd])|%%")


def template_regex(template, groups):
    """A format string as a regex; [groups] {argument number: pattern}, else any text / digits."""
    out, pos, auto, literal = [], 0, 0, 0
    for m in PLACEHOLDER.finditer(template):
        text = template[pos:m.start()]
        out.append(re.escape(text))
        literal += len(text)
        pos = m.end()
        if m.group(0) == "%%":
            out.append("%")
            literal += 1
            continue
        auto += 1
        n = int(m.group(1) or auto)
        pattern = groups.get(n, r"-?\d+" if m.group(2) == "d" else r".*?")
        out.append("(?P<a%d>%s)" % (n, pattern))
    out.append(re.escape(template[pos:]))
    literal += len(template) - pos
    return "".join(out), literal


DID = {"log_did_switch_account": "SWITCH_ACCOUNT", "log_did_answer_open": "ANSWER_OPEN",
       "log_did_answer_card": "ANSWER_CARD", "log_did_decline_card": "DECLINE_CARD",
       "log_did_decline_close": "DECLINE_CLOSE", "log_did_hang_up_close": "HANGUP_CLOSE",
       "log_did_hang_up_orphan": "HANGUP_CLOSE"}
GIVE_BACK = ("log_inner_off", "log_never_accepted", "log_screen_not_shown", "log_screen_not_on_cover",
             "log_no_usage_cover")
ROUTES = {"route_speaker": "speaker", "route_bluetooth": "bluetooth", "route_headset": "headset",
          "route_car": "car", "route_android_auto": "car", "route_earpiece_call": "earpiece",
          "route_earpiece_near": "earpiece", "notif_video": "video"}
SIMPLE = {
    "log_call_ended": "ENDED", "log_kept_awake": "KEPT_AWAKE", "log_card_shown": "CARD_SHOWN",
    "log_card_shown_open": "CARD_SHOWN", "log_card_shown_inner": "CARD_SHOWN_INNER",
    "log_motorola_answered": "MOTOROLA_ANSWERED", "log_retry": "RETRY", "log_opened_call_screen": "OPENED_SCREEN",
    "log_call_screen_failed": "SCREEN_FAIL", "log_screen_guess": "SCREEN_FIRST", "log_screen_shown": "SCREEN_SHOWN",
    "log_screen_first": "SCREEN_FIRST", "log_other_account": "OTHER_ACCOUNT", "log_dnd_hidden": "DND_HIDDEN",
    "log_own_popup": "OWN_POPUP", "log_waiting_in_app": "WAITING", "log_ring_silenced": "SILENCED",
    "log_ring_silence_failed": "APP_ERROR", "log_came_while_moving": "CAME_MOVING",
    "log_emergency_kept": "EMERGENCY", "log_speaker_phone_app": "PHONE_SPEAKER",
    "log_opened_call_screen_cover": "COVER_SCREEN", "log_car_ring_screen": "CAR_SCREEN",
    "log_audio_retaken": "AUDIO_RETAKEN", "log_speaker_not_needed": "SPEAKER_NOT_NEEDED",
    "log_card_call_gone": "CARD_CALL_GONE", "log_card_answer_failed": "ANSWER_FAIL",
    "log_card_failed": "CARD_FAIL", "log_screen_failed": "SCREEN_FAIL", "log_error": "APP_ERROR",
    "log_audio_hold_failed": "APP_ERROR", "log_audio_released": "AUDIO_RELEASED",
    "log_test_on": "TEST_ON", "log_test_off": "TEST_OFF", "log_test_lease_over": "TEST_OFF",
    "log_test_no_service": "TEST_OFF", "log_service_on": "SERVICE_ON", "log_button_gone": "BUTTON_GONE",
    "log_no_answer_button": "NO_ANSWER_BUTTON", "log_no_decline_button": "NO_DECLINE_BUTTON",
    "log_no_hang_up_button": "NO_HANGUP_BUTTON",
}


class Journal:
    """Matches journal messages of every language the app has."""

    def __init__(self, res_dir=DEFAULT_RES):
        self.strings = load_strings(res_dir)
        self.patterns = []   # (literal length, language, name, compiled)
        for lang, own in self.strings.items():
            strings = dict(self.strings["en"], **own)
            names = list(BRANDS) + [strings["app_phone"], strings["app_test"]]
            app = "(?:%s|[a-z][a-z0-9_]*(?:\\.[a-z0-9_]+)+)" % "|".join(
                re.escape(n) for n in sorted(set(names), key=len, reverse=True))
            alt = lambda keys: "|".join(re.escape(strings[k]) for k in keys)
            route = "(?:%s|\\?)" % alt(ROUTES)
            special = {
                "log_call_state": {1: app, 2: alt(("phase_incoming", "phase_in_call")),
                                   3: "(?:%s)?" % alt(("log_other_account_suffix",))},
                "log_pressed": {1: app, 2: alt(DID)},
                "log_press_failed": {1: app, 2: alt(DID)},
                "log_app_msg": {1: app, 2: alt(GIVE_BACK)},
                "log_kept": {1: app, 2: route},
                "log_speaker_on": {1: app, 2: route},
                "log_speaker_failed": {1: app, 2: route},
                "log_moved_to": {1: app, 2: route},
                "log_call_audio": {1: route},
            }
            for name, text in strings.items():
                if not name.startswith("log_"):
                    continue
                groups = special.get(name)
                if groups is None:
                    groups = {1: app} if text.startswith("%1$s:") else {}
                regex, literal = template_regex(text, groups)
                self.patterns.append((literal, lang, name, re.compile(regex, re.S)))
        self.patterns.sort(key=lambda p: -p[0])
        self.app_of = {}
        for lang, own in self.strings.items():
            strings = dict(self.strings["en"], **own)
            self.app_of[strings["app_phone"]] = PHONE_PKGS[0]
            self.app_of[strings["app_test"]] = TEST_PKG
        self.app_of.update(BRANDS)

    def word(self, lang, value, keys):
        strings = dict(self.strings["en"], **self.strings[lang])
        return next((k for k in keys if strings[k] == value), None)

    def parse(self, message, t, src="journal", res=1.0):
        """The message as an [Event], or None if no language's pattern fits."""
        for _, lang, name, regex in self.patterns:
            m = regex.fullmatch(message)
            if not m:
                continue
            args = m.groupdict()
            app = None
            if name != "log_call_audio" and args.get("a1") is not None and self.strings["en"][name].startswith("%1$s:"):
                app = canon(self.app_of.get(args["a1"], args["a1"]))
            data = {"name": name}
            kind = SIMPLE.get(name, "OTHER")
            if name == "log_call_state":
                kind = "RING" if self.word(lang, args["a2"], ("phase_incoming",)) else "INCALL"
                angle = re.match(r"\s*(-?\d+)", args.get("a4") or "")
                data["angle"] = int(angle.group(1)) if angle else None
            elif name == "log_pressed":
                kind = DID[self.word(lang, args["a2"], DID)]
            elif name == "log_press_failed":
                kind, data["action"] = "PRESS_FAILED", DID[self.word(lang, args["a2"], DID)]
            elif name == "log_app_msg":
                kind, data["why"] = "ANSWER_FAIL", self.word(lang, args["a2"], GIVE_BACK)
            elif name in ("log_kept", "log_speaker_on", "log_speaker_failed", "log_moved_to", "log_call_audio"):
                value = args["a1" if name == "log_call_audio" else "a2"]
                key = self.word(lang, value, ROUTES)
                data["route"] = ROUTES[key] if key else None
                kind = {"log_kept": "KEPT", "log_speaker_on": "SPEAKER_ON", "log_speaker_failed": "SPEAKER_FAIL",
                        "log_moved_to": "SPEAKER_ON", "log_call_audio": "ROUTE"}[name]
            return Event(t, kind, app, src, res, **data)
        return None


class Years:
    """Dates without a year: in the year of the latest known date, or the one before it."""

    def __init__(self, year=None, reference=None):
        self.year = year
        self.reference = reference or dt.datetime.now()

    def at(self, month, day, hour, minute, second, ms=0):
        try:
            year = self.year
            if year is None:
                year = self.reference.year
                ahead = (dt.datetime(year, month, day) - self.reference).days
                year += -1 if ahead > 180 else 1 if ahead < -180 else 0
            return secs(dt.datetime(year, month, day, hour, minute, second, ms * 1000))
        except ValueError:
            return None


JOURNAL_LINE = re.compile(r"^\s*(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d) (.*)$")


def read_journal(lines, journal, years):
    """([events], number of dated lines no pattern knows)."""
    events, unknown = [], 0
    for line in lines:
        m = JOURNAL_LINE.match(line.rstrip("\n"))
        if not m:
            continue
        t = years.at(*(int(g) for g in m.groups()[:5]))
        if t is None:
            continue
        message = m.group(6)
        event = journal.parse(message, t)
        if event:
            events.append(event)
        else:
            unknown += 1
    return events, unknown


# ---- logcat ----------------------------------------------------------------------------------------------------

class Start:
    def __init__(self, t, pkg, cls, code, display):
        self.t, self.pkg, self.cls, self.code, self.display = t, pkg, cls, code, display

    @property
    def ok(self):
        return self.code in OK_START


class System:
    """What Android and Motorola logged."""

    def __init__(self):
        self.lid = []        # (t, "closed" | "open", was)
        self.wakes = []      # (t, display group, reason, details)
        self.starts = []     # Start
        self.refusals = []   # (t, tag, class, phrase)
        self.card_closes = []
        self.notifs = []     # (t, "posted" | "removed", package, id, channel, category)
        self.sys_span = None
        self.main_span = None

    def covers(self, t0, t1):
        """The activity log runs from before [t0] to after [t1]."""
        return self.sys_span is not None and self.sys_span[0] <= t0 and self.sys_span[1] >= t1

    def lid_at(self, t):
        if not self.lid or self.sys_span is None or t < self.sys_span[0] or t > self.sys_span[1] + 1:
            return None
        i = bisect.bisect_right([e[0] for e in self.lid], t) - 1
        return self.lid[i][1] if i >= 0 else self.lid[0][2]

    def lid_edges(self, t0, t1):
        return [(t, state) for t, state, was in self.lid if t0 <= t <= t1 and state != was]


LOG_LINE = re.compile(r"^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d\d\d) ([VDIWEF])/(.*?)\s*\(\s*(\d+)\): (.*)$")
SYS_TAGS = ("CLI/Transition_Device", "PowerGroup", "ActivityTaskManager", "GenericWindowPolicyController",
            "WindowManagerShell", "PowerManagerService")
SPAN_SYS = ("CLI/Transition_Device", "PowerGroup", "ActivityTaskManager", "PowerManagerService")
SPAN_MAIN = ("FlipCalls", "NotificationListener")
WANTED = frozenset(SYS_TAGS + SPAN_MAIN)
RE_LID = re.compile(r"lid state changed: (OPEN|CLOSED) -> (OPEN|CLOSED)")
RE_WAKE = re.compile(r"Waking up power group from \w+ \(groupId=(\d+), uid=\d+, reason=(\w+), details=(.*?)\)\.\.\.")
RE_LAUNCH = re.compile(r"phase=3 .*?activity=ActivityRecord\{\w+ u\d+ ([\w.]+)/([\w.$]+) .*?display-id=(\d+)")
RE_START = re.compile(r"^START u\d+ \{.*?\bcmp=([\w.]+)/([\w.$]+).*result code=(-?\d+)")
RE_CANNOT = re.compile(r"Cannot launch ActivityInfo\{\w+ ([\w.]+)\} on (default display|display \d+)")
RE_DISALLOWED = re.compile(r"launch disallowed on display (\d+).*ComponentInfo\{[\w.]+/([\w.$]+)\}")
RE_NOTIF = re.compile(r"onNotification(Posted|Removed)\b.*?StatusBarNotification\(pkg=([\w.]+) user=\S+ id=(-?\d+) .*?"
                      r"Notification\(channel=(\S+)(?:.*?\bcategory=(\w+))?")


def full_class(pkg, cls):
    return pkg + cls if cls.startswith(".") else cls


def read_logcat(lines, journal, years):
    """(System, [the app's own events from its I/FlipCalls lines])."""
    system, events, launches = System(), [], {}
    spans = {"sys_span": [None, None], "main_span": [None, None]}
    for line in lines:
        if len(line) < 22 or line[2] != "-" or line[18] != " " or line[20] != "/":
            continue
        slash = line.find("(", 21)
        tag = line[21:slash].rstrip() if slash > 0 else ""
        if tag not in WANTED:
            continue
        m = LOG_LINE.match(line.rstrip("\n"))
        if not m:
            continue
        month, day, hour, minute, second, ms = (int(g) for g in m.groups()[:6])
        t = years.at(month, day, hour, minute, second, ms)
        if t is None:
            continue
        msg = m.group(10)
        name = "sys_span" if tag in SPAN_SYS else "main_span" if tag in SPAN_MAIN else None
        if name:
            span = spans[name]
            span[0] = t if span[0] is None else min(span[0], t)
            span[1] = t if span[1] is None else max(span[1], t)
        if tag == "FlipCalls":
            event = journal.parse(msg, t, "logcat", 0.001)
            if event:
                events.append(event)
        elif tag == "CLI/Transition_Device":
            hit = RE_LID.search(msg)
            if hit:
                system.lid.append((t, hit.group(2).lower(), hit.group(1).lower()))
        elif tag == "PowerGroup":
            hit = RE_WAKE.search(msg)
            if hit:
                system.wakes.append((t, int(hit.group(1)), hit.group(2), hit.group(3)))
        elif tag == "ActivityTaskManager":
            if "TaskLaunchParamsModifier" in msg:
                hit = RE_LAUNCH.search(msg)
                if hit:
                    launches[(hit.group(1), full_class(hit.group(1), hit.group(2)))] = (t, int(hit.group(3)))
            elif msg.startswith("START "):
                hit = RE_START.search(msg)
                if hit:
                    pkg, cls = hit.group(1), full_class(hit.group(1), hit.group(2))
                    seen = launches.pop((pkg, cls), None)
                    display = seen[1] if seen and t - seen[0] <= 0.1 else None
                    system.starts.append(Start(t, pkg, cls, int(hit.group(3)), display))
            else:
                hit = RE_CANNOT.search(msg)
                if hit:
                    system.refusals.append((t, tag, hit.group(1), "Android: cannot launch on " + hit.group(2)))
        elif tag == "GenericWindowPolicyController":
            hit = RE_DISALLOWED.search(msg)
            if hit:
                system.refusals.append((t, tag, hit.group(2), "launch refused on virtual display " + hit.group(1)))
        elif tag == "WindowManagerShell":
            if "Transition requested" in msg and "type = CLOSE" in msg and APP + "/.CardActivity" in msg:
                system.card_closes.append(t)
        elif tag == "NotificationListener":
            hit = RE_NOTIF.search(msg)
            if hit:
                system.notifs.append((t, hit.group(1).lower(), canon(hit.group(2)), hit.group(3), hit.group(4),
                                      hit.group(5)))
    for name, span in spans.items():
        setattr(system, name, tuple(span) if span[0] is not None else None)
    for items in (system.lid, system.wakes, system.refusals, system.card_closes, system.notifs):
        items.sort(key=lambda x: x[0] if isinstance(x, tuple) else x)
    system.starts.sort(key=lambda s: s.t)
    events.sort(key=lambda e: e.t)
    return system, events


# ---- dumpsys telecom ---------------------------------------------------------------------------------------------

class TelecomCall:
    def __init__(self, start, pkg, direction):
        self.start, self.pkg, self.direction = start, pkg, direction
        self.cls, self.created, self.ringing, self.active, self.end, self.cause = "", None, None, None, None, None
        self.test = False


class Telecom:
    def __init__(self):
        self.calls, self.car = [], []   # car: (from, to or None)
        self.latest = None

    def car_at(self, t):
        """Android Auto projecting: True, False, or None before the history begins."""
        if not self.car or t < self.car[0][0]:
            return None
        return any(a <= t and (b is None or t <= b) for a, b in self.car)

    def covers(self, t):
        return bool(self.calls) and self.calls[0].start <= t <= self.calls[-1].start


RE_TC_HEAD = re.compile(r"^  \S.*?\[(?P<date>[^\]]+)\]\((?P<dir>MT|MO)\b")
RE_TC_DATE = (
    (re.compile(r"(\d{1,2})\. ?(\d{1,2})\. ?(\d{4}),? (\d{1,2}):(\d\d):(\d\d)"), (2, 1, 0)),
    (re.compile(r"(\d{4})-(\d\d)-(\d\d)[ T](\d{1,2}):(\d\d):(\d\d)"), (0, 1, 2)),
)
RE_TC_ACCOUNT = re.compile(r"Target PhoneAccount: ComponentInfo\{([\w.]+)/([\w.$]+)\}")
RE_TC_EVENT = re.compile(r"^\s+(\d\d):(\d\d):(\d\d)\.(\d{3}) - (\w+)(.*)$")
RE_CAR = re.compile(r"^\s+(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d)\.(\d{3})\d* - (set|release)AutomotiveProjection")


def read_telecom(lines):
    out, call = Telecom(), None
    car_from = None
    for line in lines:
        head = RE_TC_HEAD.match(line)
        if head:
            call = None
            for regex, order in RE_TC_DATE:
                m = regex.search(head.group("date"))
                if m:
                    g = [int(x) for x in m.groups()]
                    day = dt.datetime(g[order[0]], g[order[1]], g[order[2]], g[3], g[4], g[5])
                    call = TelecomCall(secs(day), "", "in" if head.group("dir") == "MT" else "out")
                    out.calls.append(call)
                    break
            continue
        car = RE_CAR.match(line)
        if car:
            g = [int(x) for x in car.groups()[:7]]
            t = secs(dt.datetime(g[0], g[1], g[2], g[3], g[4], g[5], g[6] * 1000))
            if car.group(8) == "set":
                car_from = t
            else:
                out.car.append((car_from if car_from is not None else t, t))
                car_from = None
            continue
        if call is None:
            continue
        account = RE_TC_ACCOUNT.search(line)
        if account:
            call.pkg, call.cls = canon(account.group(1)), account.group(2)
            if call.pkg == TEST_PKG:
                call.test = True
            continue
        if "To address:" in line:
            # Only to tell the test line: the number is never kept.
            address = line.split("To address:", 1)[1].split()
            digits = re.sub(r"\D", "", address[0]) if address else ""
            call.test = call.test or bool(TEST_NUMBER.match(digits))
            continue
        event = RE_TC_EVENT.match(line)
        if event:
            day = dt.datetime(1970, 1, 1) + dt.timedelta(seconds=call.start)
            h, m, s, ms = (int(x) for x in event.groups()[:4])
            t = secs(day.replace(hour=h, minute=m, second=s, microsecond=ms * 1000))
            if t < call.start - 2:
                t += 86400
            name = event.group(5)
            if name == "CREATED":
                call.created = t
            elif name == "SET_RINGING":
                call.ringing = t
            elif name == "SET_ACTIVE":
                call.active = t
            elif name == "SET_DISCONNECTED":
                call.end = t
                cause = re.search(r"Code: \((\w+)\)", event.group(6))
                call.cause = cause.group(1) if cause else None
    if car_from is not None:
        out.car.append((car_from, None))
    out.calls.sort(key=lambda c: c.start)
    out.car.sort(key=lambda p: p[0])
    return out


# ---- the structured record ---------------------------------------------------------------------------------------

class Env:
    """The audit's env snapshots: what the app saw, over time."""

    def __init__(self):
        self.items = []   # (t, dict)

    def at(self, t, name):
        value = None
        for when, data in self.items:
            if when > t:
                break
            if name in data:
                value = data[name]
        return value

    def covers(self, t):
        return bool(self.items) and self.items[0][0] <= t

    def lid_edges(self, t0, t1):
        out, last = [], None
        for when, data in self.items:
            state = data.get("lid")
            if state not in ("open", "closed"):
                continue
            if last is not None and state != last and t0 <= when <= t1:
                out.append((when, state))
            last = state
        return out


ROUTE_WORDS = (("earpiece", "earpiece"), ("speaker", "speaker"), ("bluetooth", "bluetooth"), ("bt", "bluetooth"),
               ("headset", "headset"), ("wired", "headset"), ("usb", "headset"), ("car", "car"), ("auto", "car"),
               ("video", "video"))


def route_word(value):
    text = str(value or "").lower()
    return next((route for word, route in ROUTE_WORDS if word in text), None)


def truthy(value):
    return bool(value) and str(value).lower() not in ("false", "no", "none", "off", "0", "unknown")


def read_audit(lines, utc_offset=None):
    """([events], Env)."""
    events, env, records = [], Env(), []
    for line in lines:
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            record = json.loads(line)
            ms = float(record["t"])
            record["ev"]
            if utc_offset is None:
                t = secs(dt.datetime.fromtimestamp(ms / 1000.0))
            else:
                t = ms / 1000.0 + utc_offset * 3600
        except (ValueError, KeyError, TypeError, OverflowError, OSError):
            continue
        records.append((t, record))
    records.sort(key=lambda r: r[0])
    apps, tests = {}, set()
    for t, r in records:
        ev, key = r["ev"], r.get("key")
        key = None if key is None else str(key)

        def add(kind, app=None, **data):
            data.setdefault("key", key)
            events.append(Event(t, kind, app, "audit", 0.001, **data))

        if ev == "notif":
            if r.get("summary"):
                continue
            pkg = canon(str(r.get("pkg") or ""))
            if r.get("as") or pkg == TEST_PKG:
                tests.add(key)
                continue
            phase = str(r.get("phase") or "").upper()
            kind = {"INCOMING": "RING", "ONGOING": "INCALL", "ENDED": "ENDED"}.get(phase)
            if kind and pkg:
                apps[key] = pkg
                add(kind, pkg)
        elif key in tests:
            continue
        elif ev == "gone":
            if key in apps:
                add("GONE", apps[key], reason=str(r.get("reason") or ""))
        elif ev == "env":
            env.items.append((t, r))
        elif ev == "card":
            app, action, reason = apps.get(key), r.get("action"), r.get("reason")
            if not app:
                continue
            if reason == "dnd_hidden":
                add("DND_HIDDEN", app)
            elif action in ("show", "keep"):
                add("CARD_SHOWN", app, display=r.get("display"), action=action, reason=reason)
            elif action == "hide":
                add("CARD_HIDDEN", app, reason=reason)
        elif ev == "act":
            app, what, by = apps.get(key), r.get("what"), r.get("by")
            if not app:
                continue
            result = str(r.get("result", "")).lower()
            failed = any(w in result for w in ("fail", "refus", "error", "gone", "not_", "false", "no_"))
            kind = {("answer", "open"): "ANSWER_OPEN", ("answer", "card"): "ANSWER_CARD",
                    ("decline", "card"): "DECLINE_CARD", ("decline", "close"): "DECLINE_CLOSE",
                    ("end", "close"): "HANGUP_CLOSE"}.get((what, by))
            if what == "speaker":
                add("SPEAKER_FAIL" if failed else "SPEAKER_ON", app, route="earpiece" if failed else "speaker")
            elif what == "open_screen":
                if failed:
                    add("SCREEN_FAIL", app)
                else:
                    add("CAR_SCREEN" if by == "car" else "COVER_SCREEN", app)
            elif kind and failed:
                add("ANSWER_FAIL" if what == "answer" else "PRESS_FAILED", app, action=kind)
            elif kind:
                add(kind, app)
        elif ev == "test":
            events.append(Event(t, "TEST_ON" if r.get("on") else "TEST_OFF", None, "audit", 0.001))
    env.items.sort(key=lambda x: x[0])
    return events, env


# ---- calls ------------------------------------------------------------------------------------------------------

class Call:
    def __init__(self, app, start):
        self.app, self.start, self.end, self.events = app, start, None, []
        self.telecom = None

    def of(self, *kinds):
        return [e for e in self.events if e.kind in kinds]

    def first(self, *kinds):
        return next((e for e in self.events if e.kind in kinds), None)

    @property
    def ringing(self):
        ring = self.first("RING", "KEPT_AWAKE", "DND_HIDDEN", "CARD_SHOWN", "INCALL")
        return ring is not None and ring.kind != "INCALL"

    @property
    def direction(self):
        if self.telecom:
            return self.telecom.direction
        return "in" if self.ringing else "out?"

    @property
    def talk(self):
        e = self.first("INCALL")
        if e:
            return e.t
        return self.telecom.active if self.telecom else None

    @property
    def ring_over(self):
        """When the ringing stopped, as far as the app or Telecom say."""
        times = [t for t in (self.talk, self.end) if t is not None]
        return min(times) if times else None


def merge_events(journal_events, logcat_events, audit_events):
    """One stream: a logcat line replaces the journal's same line (it has milliseconds)."""
    out = list(journal_events)
    used = set()
    by_key = {}
    for i, e in enumerate(out):
        by_key.setdefault((e.kind, e.app), []).append(i)
    for e in logcat_events:
        match = next((i for i in by_key.get((e.kind, e.app), ())
                      if i not in used and -0.2 <= e.t - out[i].t < 1.5), None)
        if match is None:
            out.append(e)
        else:
            used.add(match)
            out[match] = e
    out.extend(audit_events)
    # The journal's whole seconds: keep its own order among equal times (sort is stable).
    out.sort(key=lambda e: int(e.t))
    return out


STARTS_RINGING = ("RING", "KEPT_AWAKE", "DND_HIDDEN", "CARD_SHOWN", "CAR_SCREEN", "OWN_POPUP",
                  "WAITING")


def build_calls(events):
    calls, current, last = [], {}, {}
    for e in events:
        if e.kind == "SERVICE_ON":   # a restarted service forgets its call without logging its end
            current.clear()
            last.clear()
        if e.kind in ("TEST_ON", "TEST_OFF", "SERVICE_ON"):
            continue
        if e.app is None:   # route and audio lines: the newest call going
            going = sorted(current.values(), key=lambda c: c.start)
            if going:
                going[-1].events.append(e)
            continue
        call = current.get(e.app)
        closed = last.get(e.app)
        just_closed = closed is not None and e.t - closed.end <= 5
        if e.kind in ("ENDED", "GONE"):
            if call:
                call.end = e.t
                call.events.append(e)
                last[e.app] = current.pop(e.app)
            elif just_closed:
                closed.events.append(e)
            continue
        if call and e.kind == "KEPT_AWAKE" and call.talk is not None and e.t - call.talk > 10:
            call.end = e.t
            last[e.app], call = current.pop(e.app), None
        if call is None:
            if e.kind == "INCALL":
                if just_closed:   # the ringing notification withdrawn a moment before the "in call" one
                    call = current[e.app] = last.pop(e.app)
                    call.end = None
                else:
                    call = current[e.app] = Call(e.app, e.t)
                    calls.append(call)
            elif e.kind in STARTS_RINGING and not (just_closed and e.kind != "RING" and e.kind != "KEPT_AWAKE"):
                call = current[e.app] = Call(e.app, e.t)
                calls.append(call)
            elif just_closed:
                closed.events.append(e)
                continue
            else:
                continue
        call.events.append(e)
    for call in calls:
        call.events.sort(key=lambda x: int(x.t))
    calls.sort(key=lambda c: c.start)
    return calls


def test_windows(events, journal_start):
    """[(from, to or None)] while test mode was on."""
    windows, on, seen, tested = [], None, False, False
    for e in events:
        tested = tested or e.app == TEST_PKG
        if e.kind == "TEST_ON":
            if on is None:
                on = e.t
            seen = True
        elif e.kind == "TEST_OFF":
            if on is not None:
                windows.append((on, e.t))
                on = None
            elif not seen and tested and journal_start is not None:
                # The log's beginning was cut off inside a test: the test messenger rang before this "off".
                windows.append((journal_start, e.t))
            seen = True
    if on is not None:
        windows.append((on, None))
    return windows


def attach_telecom(calls, telecom):
    used = set()
    for call in calls:
        for tc in telecom.calls:
            if id(tc) in used:
                continue
            if tc.pkg in (call.app, TEST_PKG if call.app in PHONE_PKGS else call.app) and abs(tc.start - call.start) <= 3:
                call.telecom = tc
                used.add(id(tc))


def real_calls(calls, windows):
    """(real calls, number left out as tests)."""
    real = []
    for c in calls:
        in_test = any(a <= c.start and (b is None or c.start < b) for a, b in windows)
        if not (in_test or c.app == TEST_PKG or (c.telecom and c.telecom.test)):
            real.append(c)
    return real, len(calls) - len(real)


# ---- judging ----------------------------------------------------------------------------------------------------

class Result:
    def __init__(self, rule, verdict, why, evidence=()):
        self.rule, self.verdict, self.why, self.evidence = rule, verdict, why, list(evidence)


class Judge:
    def __init__(self, system=None, telecom=None, env=None, events=()):
        self.sys = system or System()
        self.tel = telecom or Telecom()
        self.env = env or Env()
        self.audit_latest = max([e.t for e in events if e.src == "audit"] or [0])

    # -- facts --

    def lid(self, t):
        """(state, source) from the system, else the audit."""
        state = self.sys.lid_at(t)
        if state:
            return state, "system"
        state = self.env.at(t, "lid")
        if state in ("open", "closed"):
            return state, "audit"
        return None, None

    def lid_of(self, call):
        ring = self.ring_start(call)[0] if call.ringing else call.start
        state, source = self.lid(ring)
        if state:
            return state, source
        angle = next((e.get("angle") for e in call.events if e.get("angle") is not None), None)
        if angle is not None and angle <= 15:
            return "closed", "app"
        if angle is not None and angle >= 150:
            return "open", "app"
        return None, None

    def lid_edges(self, t0, t1):
        if self.sys.lid and self.sys.covers(t0, t0):
            return self.sys.lid_edges(t0, t1)
        return self.env.lid_edges(t0, t1)

    def lid_line(self, t):
        before = [e for e in self.sys.lid if e[0] <= t and e[1] != e[2]]
        if before and self.sys.lid_at(t):
            e = before[-1]
            return (e[0], "CLI/Transition_Device", "lid %s -> %s" % (e[2].upper(), e[1].upper()))
        state, source = self.lid(t)
        return (t, "audit env", "lid " + state) if source == "audit" else None

    def ring_start(self, call):
        """(time, resolution, evidence) of the ringing's start: the earliest precise source."""
        found = []
        for n in self.sys.notifs:
            if n[1] == "posted" and n[2] == call.app and n[5] == "call" and call.start - 3 <= n[0] <= call.start + 2:
                found.append((n[0], 0.001, (n[0], "NotificationListener", "call notification posted")))
        tc = call.telecom
        if tc and tc.created is not None and call.start - 3 <= tc.created <= call.start + 2:
            found.append((tc.created, 0.001, (tc.created, "Telecom", "incoming call created")))
        if found:
            return min(found, key=lambda x: x[0])
        e = call.first("RING", "KEPT_AWAKE", "DND_HIDDEN", "CARD_SHOWN") or (call.events[0] if call.events else None)
        if e is None:
            return call.start, 1.0, (call.start, "journal", "ringing")
        return e.t, e.res, (e.t, e.src, "app saw the call ringing")

    def ring_until(self, call):
        """End of the ringing (answer, decline, end); None if unknown."""
        times = [call.ring_over] if call.ring_over is not None else []
        times += [e.t for e in call.of("ANSWER_CARD", "ANSWER_OPEN", "DECLINE_CARD", "DECLINE_CLOSE",
                                       "SCREEN_FIRST")]
        removed = self.removal(call)
        if removed is not None:
            times.append(removed)
        return min(times) if times else None

    def removal(self, call):
        """When the system saw the ringing end: the call notification gone, or Telecom's disconnect."""
        limit = (call.end if call.end is not None else call.start + 150) + 3
        for n in self.sys.notifs:
            if n[1] == "removed" and n[2] == call.app and n[5] == "call" and call.start - 1 < n[0] <= limit:
                again = any(m[1] == "posted" and m[2] == call.app and m[5] == "call" and n[0] <= m[0] <= n[0] + 2
                            for m in self.sys.notifs)
                if not again:
                    return n[0]
        gone = call.first("GONE")
        if gone:
            return gone.t
        tc = call.telecom
        if tc and tc.end is not None and tc.active is None:
            return tc.end
        return None

    def starts(self, t0, t1, pkg=None, cls=None):
        return [s for s in self.sys.starts if t0 <= s.t <= t1
                and (pkg is None or canon(s.pkg) == pkg) and (cls is None or s.cls == cls)]

    def card_starts(self, t0, t1):
        return self.starts(t0, t1, APP, CARD_CLASS)

    def start_line(self, s):
        what = s.cls.rsplit(".", 1)[-1]
        where = "display ?" if s.display is None else "display %d" % s.display
        return (s.t, "ActivityTaskManager", "START %s %s on %s, result %d%s" % (
            canon(s.pkg), what, where, s.code, "" if s.ok else " (not started)"))

    def wake_lines(self, t0, t1, group):
        out = []
        for t, g, reason, details in self.sys.wakes:
            if t0 <= t <= t1 and g == group and reason == "WAKE_REASON_APPLICATION":
                # A wake lock's tag ("app:purpose"); anything else is the app's free text and is not printed.
                safe = details if len(details) <= 60 and re.fullmatch(r"[A-Za-z_.-]+(:[A-Za-z_.-]+){1,3}", details) \
                    else "app wake lock"
                out.append((t, "PowerGroup", "app woke display %d (%s)" % (group, safe)))
        return out

    def car(self, call, t):
        if self.tel.car_at(t):
            return True
        return truthy(self.env.at(t, "car"))

    # -- rules --

    def judge(self, call):
        results = []
        for rule in (self.a1, self.a18, self.a12, self.i1, self.b1, self.b2, self.a7, self.a3, self.g1, self.g2,
                     self.close_in_call, self.d9):
            results.extend(rule(call))
        return results

    def a1(self, call):
        if not call.ringing:
            return []
        ring, res, ring_line = self.ring_start(call)
        state, source = self.lid_of(call)
        if state == "open":
            return []
        if state is None:
            return [Result("А1", NODATA, "lid position unknown")]
        if call.first("DND_HIDDEN") or call.first("WAITING"):
            return []
        if call.app in PHONE_PKGS and (call.first("CAR_SCREEN") or self.car(call, ring)):
            return []
        if call.first("OWN_POPUP"):
            return [Result("А1", NODATA, "the app left the call to the messenger's own pop-up; pop-ups are not logged")]
        hidden = call.of("CARD_HIDDEN")
        if any(e.get("reason") == "pref_off" for e in hidden):
            return [Result("А1", NODATA, "the caller card is switched off in the app")]
        inner = call.first("CARD_SHOWN_INNER")
        if inner:
            return [Result("А1", FAIL, "card on the inner screen of a closed phone",
                           [(inner.t, inner.src, "app: showed the card on the inner screen")])]
        if self.lid_edges(ring - 1, ring + 1):
            return [Result("А1", NODATA, "the lid was moving as the call came in")]
        over = self.ring_until(call)
        if over is not None and over - ring <= 1.0 and not self.card_starts(ring - 3, ring + 2):
            return [Result("А1", NODATA, "the ringing lasted under 1 s")]
        until = ring + 10 if over is None else min(ring + 10, over + 1)
        base = [self.lid_line(ring), ring_line]
        claims = call.of("CARD_SHOWN")
        if self.sys.covers(ring - 1, ring + LIMIT + 1):
            tries = self.card_starts(ring - 3, until)
            good = [s for s in tries if s.ok and s.display == COVER]
            wakes = self.wake_lines(ring - 1, ring + 5, INNER)
            if good:
                delay = good[0].t - ring
                evidence = base + [self.start_line(good[0])]
                if delay > LIMIT:
                    if delay - res > LIMIT:
                        return [Result("А1", FAIL, "card came %.1f s after the ringing began" % delay, evidence)]
                    return [Result("А1", NODATA, "card about %.1f s late, the journal's whole seconds cannot tell" % delay,
                                   evidence)]
                if wakes:
                    return [Result("А1", WARN, "card on the cover, but an app woke the inner screen", evidence + wakes)]
                return [Result("А1", PASS, "card on the cover in %.2f s" % max(delay, 0), evidence)]
            if any(s.ok and s.display is None for s in tries):
                return [Result("А1", NODATA, "card started, its display is not in the log")]
            evidence = base + wakes + [self.start_line(s) for s in tries]
            evidence += [(t, tag, phrase) for t, tag, cls, phrase in self.sys.refusals
                         if cls == CARD_CLASS and ring - 3 <= t <= until]
            evidence += [(n[0], "NotificationListener", "our back-up pop-up posted: the card screen did not come up")
                         for n in self.sys.notifs if n[1] == "posted" and n[2] == APP and n[4] == "caller_card"
                         and ring <= n[0] <= until + 2]
            evidence += [(e.t, e.src, "app says it showed the card") for e in claims[:1]]
            seen = call.first("RING")
            if seen and not claims and not hidden and seen.get("angle") is not None:
                evidence.append((seen.t, seen.src, "app saw it ringing at %d degrees; no card line, no reason" % seen.get("angle")))
            evidence += self.hidden_lines(hidden)
            if tries:
                return [Result("А1", FAIL, "the card never came up on the cover: its start was refused", evidence)]
            evidence.append((ring + LIMIT, "ActivityTaskManager", "no START of our CardActivity on display 1 within 1 s"))
            return [Result("А1", FAIL, "closed phone rang, no card on the cover", evidence)]
        shown = [e for e in claims if e.src == "audit"]
        if self.env.covers(ring) and self.audit_latest >= ring + LIMIT:
            in_time = [e for e in shown if e.t - ring <= LIMIT]
            right = [e for e in in_time if e.get("display") in (COVER, str(COVER))]
            if right:
                return [Result("А1", NODATA, "the audit says shown; only the activity log can confirm a screen")]
            if in_time:
                return [Result("А1", FAIL, "card sent to the wrong display", base + [
                    (in_time[0].t, "audit card", "show on display %s" % safe_word(in_time[0].get("display")))])]
            if shown:
                return [Result("А1", FAIL, "card came %.1f s after the ringing began" % (shown[0].t - ring),
                               base + [(shown[0].t, "audit card", "show")])]
            reasons = [e for e in hidden if e.get("reason") not in ("handled", "no_ringing")]
            return [Result("А1", FAIL, "closed phone rang, the app showed no card",
                           base + self.hidden_lines(reasons) or base)]
        return [Result("А1", NODATA, "no system activity log for this time")]

    def hidden_lines(self, hidden):
        return [(e.t, "audit card", "not shown, reason %s" % safe_word(e.get("reason"))) for e in hidden[:2]]

    def a18(self, call):
        dnd = call.first("DND_HIDDEN")
        if not dnd:
            return []
        end = call.end if call.end is not None else dnd.t + 30
        base = [(dnd.t, dnd.src, "silenced by Do Not Disturb, no card")]
        cards = [self.start_line(s) for s in self.card_starts(dnd.t - 1, end) if s.ok]
        cards += [(e.t, e.src, "app: showed the caller card") for e in call.of("CARD_SHOWN") if e.t >= dnd.t]
        wakes = self.wake_lines(dnd.t - 1, max(end, dnd.t + 8), COVER)
        same_key = [e for e in call.of("CARD_SHOWN") if e.src == "audit" and dnd.get("key") is not None
                    and e.get("key") == dnd.get("key") and e.t >= dnd.t]
        if same_key:
            return [Result("А18", FAIL, "a card for the very call Do Not Disturb silenced",
                           base + [(same_key[0].t, "audit card", "show, same notification")])]
        if cards:
            return [Result("А18", WARN, "silenced, then a card for the same app: either Do Not Disturb was not obeyed "
                                        "(А18), the card was late (А1), or a second call was let through (А19)",
                           base + wakes[:2] + cards[:3])]
        acted = call.of("ANSWER_OPEN", "DECLINE_CLOSE", "ANSWER_CARD", "DECLINE_CARD")
        if acted:
            return [Result("А18", FAIL, "the flip or card acted on a silenced call",
                           base + [(acted[0].t, acted[0].src, "app: " + acted[0].kind.lower())])]
        if wakes and self.card_starts(dnd.t - 1, end):
            return [Result("А18", FAIL, "our screen woke the cover for a silenced call", base + wakes)]
        if self.sys.covers(dnd.t - 1, dnd.t + 3):
            return [Result("А18", PASS, "no card", base)]
        return [Result("А18", NODATA, "no system activity log for this time", base)]

    def a12(self, call):
        if not call.ringing or call.of("ANSWER_CARD", "ANSWER_OPEN", "DECLINE_CARD", "DECLINE_CLOSE",
                                       "DND_HIDDEN"):
            return []
        ring = self.ring_start(call)[0]
        shown = [s for s in self.card_starts(ring - 3, ring + 30) if s.ok and s.display == COVER]
        if not shown or self.lid_edges(ring, (self.removal(call) or ring) + 2):
            return []
        gone = self.removal(call)
        if gone is None:
            return [Result("А12", NODATA, "no system record of when the ringing ended")]
        why = "call notification removed" if any(n[0] == gone for n in self.sys.notifs) else "call disconnected"
        base = [self.start_line(shown[0]), (gone, "NotificationListener" if "notification" in why else "Telecom", why)]
        close = next((t for t in self.sys.card_closes if t >= shown[0].t), None)
        if close is None:
            if not self.sys.covers(gone, gone + 5):
                return [Result("А12", NODATA, "the log ends before the card closed")]
            return [Result("А12", WARN, "no closing of the card window in the log", base)]
        delay = close - gone
        line = (close, "WindowManagerShell", "card window closing")
        if delay > LIMIT:
            return [Result("А12", FAIL, "card stayed %.1f s after the ringing ended" % delay, base + [line])]
        if delay < -1.0:
            return [Result("А12", WARN, "card closed %.1f s before the ringing ended" % -delay, base + [line])]
        return [Result("А12", PASS, "card gone %.2f s after" % max(delay, 0), base + [line])]

    def i1(self, call):
        if not call.ringing:
            return []
        ring = self.ring_start(call)[0]
        over = self.ring_until(call)
        until = ring + 30 if over is None else over
        cards = [s for s in self.card_starts(ring - 3, until) if s.ok and s.display == COVER]
        if not cards or not self.sys.covers(ring, ring + 2):
            return []
        other = [s for s in self.starts(ring - 0.5, until - 0.001, call.app) if s.ok and s.display == COVER]
        if other:
            return [Result("И1", FAIL, "two call screens: our card and the calling app's own on the cover",
                           [self.start_line(cards[0]), self.start_line(other[0])])]
        return [Result("И1", PASS, "no other screen of the calling app on the cover")]

    def b1(self, call):
        state, source = self.lid_of(call)
        if state != "open":
            return []
        t0 = self.ring_start(call)[0] if call.ringing else call.start
        end = call.end if call.end is not None else t0 + 60
        line = self.lid_line(t0)
        cards = [s for s in self.card_starts(t0 - 1, end) if self.lid(s.t)[0] == "open"]
        cards_audit = [e for e in call.of("CARD_SHOWN") if e.src == "audit" and self.lid(e.t)[0] == "open"]
        if cards or cards_audit:
            evidence = [line] + [self.start_line(s) for s in cards[:2]]
            evidence += [(e.t, "audit card", "show") for e in cards_audit[:2]]
            return [Result("Б1", FAIL, "our card on the open phone", evidence)]
        acts = call.of("ANSWER_OPEN", "DECLINE_CLOSE", "HANGUP_CLOSE")
        known = source in ("system", "audit")
        if acts and known and not self.lid_edges(t0 - 3, end + 3):
            return [Result("Б1", FAIL, "answered or ended with no flip movement",
                           [line, (acts[0].t, acts[0].src, "app: " + acts[0].kind.lower())])]
        if source == "system" and self.sys.covers(t0 - 1, t0 + 2):
            return [Result("Б1", PASS, "nothing of ours on the open phone", [line])]
        if source == "audit" and self.audit_latest >= t0 + 2:
            return [Result("Б1", PASS, "nothing of ours on the open phone", [line])]
        return [Result("Б1", NODATA, "no system activity log for this time (the app says open)")]

    def b2(self, call):
        if not call.ringing:
            return []
        ring = self.ring_start(call)[0]
        if self.lid(ring)[0] != "open" or call.first("DND_HIDDEN") or call.first("CAME_MOVING"):
            return []
        stop = call.ring_over
        closing = [t for t, s in self.lid_edges(ring, stop if stop is not None else ring + 60) if s == "closed"]
        if not closing:
            return []
        t = closing[0]
        base = [self.lid_line(t)]
        done = call.first("DECLINE_CLOSE")
        if done:
            return [Result("Б2", PASS, "declined on closing", base + [(done.t, done.src, "app: declined on closing")])]
        failed = [e for e in call.of("PRESS_FAILED", "NO_DECLINE_BUTTON") if e.t >= t - 1]
        if failed:
            return [Result("Б2", FAIL, "declining on closing failed", base + [(failed[0].t, failed[0].src, "app: decline failed")])]
        gone = self.removal(call)
        ends = [x for x in (stop, gone) if x is not None]
        if ends and min(ends) - t >= CONTINUES:
            return [Result("Б2", FAIL, "closed while ringing, the call went on", base + [(min(ends), "journal", "ringing ended only now")])]
        return [Result("Б2", NODATA, "the ringing ended too soon after closing to tell")]

    def a7(self, call):
        if not call.ringing or call.first("DND_HIDDEN") or call.first("CAME_MOVING"):
            return []
        ring = self.ring_start(call)[0]
        failed = [e for e in call.of("ANSWER_FAIL", "NO_ANSWER_BUTTON", "PRESS_FAILED")
                  if e.get("why") in ("log_inner_off", "log_never_accepted") or e.get("action") == "ANSWER_OPEN"]
        if failed:
            return [Result("А7", FAIL, "answering on opening failed",
                           [(failed[0].t, failed[0].src, "app: " + (failed[0].get("why") or "answer failed"))])]
        if self.lid(ring)[0] != "closed":
            return []
        stop = call.ring_over
        opened = [t for t, s in self.lid_edges(ring, stop if stop is not None else ring + 60) if s == "open"]
        if not opened:
            return []
        t = opened[0]
        base = [self.lid_line(t)]
        done = call.first("ANSWER_OPEN")
        if done and call.talk is not None:
            return [Result("А7", PASS, "answered on opening", base + [(done.t, done.src, "app: answered on opening")])]
        if call.talk is not None and call.talk - t < CONTINUES:
            return [Result("А7", PASS, "in call after opening", base + [(call.talk, "journal", "in call")])]
        gone = self.removal(call)
        ends = [x for x in (stop, gone) if x is not None]
        if ends and min(ends) - t >= CONTINUES:
            return [Result("А7", FAIL, "opened while ringing, not answered", base + [(min(ends), "journal", "ringing ended only now")])]
        return [Result("А7", NODATA, "the ringing ended too soon after opening to tell")]

    def a3(self, call):
        press = call.first("ANSWER_CARD")
        failed = [e for e in call.of("ANSWER_FAIL", "NO_ANSWER_BUTTON", "PRESS_FAILED")
                  if e.get("why") not in ("log_inner_off", "log_never_accepted") and e.get("action") != "ANSWER_OPEN"
                  and e.get("action") in (None, "ANSWER_CARD")]
        if failed:
            return [Result("А3", FAIL, "Answer did not take the call",
                           [(failed[0].t, failed[0].src, "app: %s" % (failed[0].get("why") or "answer failed"))])]
        if not press:
            return []
        line = (press.t, press.src, "app: answered from the card")
        talk = call.talk
        if talk is not None and -1.5 <= talk - press.t <= 10:
            return [Result("А3", PASS, "in call after Answer", [line])]
        return [Result("А3", NODATA, "no 'in call' record after Answer", [line])]

    def closed_talk(self, call):
        talk = call.talk
        if talk is None:
            return None
        state = self.lid(talk)[0]
        if state is None:
            state = self.lid_of(call)[0]
        return talk if state == "closed" else None

    def g1(self, call):
        talk = self.closed_talk(call)
        if talk is None:
            kept = call.first("KEPT", "COVER_SCREEN")
            if not kept:
                return []
            talk = kept.t
        press = call.first("SCREEN_FIRST", "ANSWER_CARD")
        t0 = min(talk, press.t if press else talk) - 3
        t1 = talk + 10
        starts = self.starts(t0, t1, call.app)
        on_cover = [s for s in starts if s.ok and s.display == COVER]
        if on_cover:
            return [Result("Г1", PASS, "the calling app's screen on the cover", [self.start_line(on_cover[0])])]
        failed = call.of("SCREEN_FAIL")
        refused = [s for s in starts if not s.ok]
        if failed or refused:
            evidence = [(e.t, e.src, "app: call screen did not open") for e in failed[:1]]
            return [Result("Г1", FAIL, "the call screen did not open on the closed phone",
                           evidence + [self.start_line(s) for s in refused[:2]])]
        if starts:
            return [Result("Г1", WARN, "the call screen started, but not on the cover", [self.start_line(starts[0])])]
        return [Result("Г1", NODATA, "no activity start seen; the screen may have been in front already")]

    def g2(self, call):
        lines = call.of("SPEAKER_ON", "SPEAKER_FAIL", "SPEAKER_NOT_NEEDED")
        if not lines:
            return []
        evidence = [(e.t, e.src, "app: " + {"SPEAKER_ON": "speaker or car now", "SPEAKER_FAIL": "speaker did not turn on",
                                            "SPEAKER_NOT_NEEDED": "car or headphones connected"}[e.kind]
                     + ("" if not e.get("route") else ", audio on " + e.get("route"))) for e in lines[:3]]
        bad = [e for e in lines if e.kind == "SPEAKER_FAIL" and e.get("route") in ("earpiece", None)]
        if bad:
            if lines[-1].kind != "SPEAKER_FAIL":
                return [Result("Г2", WARN, "sound stayed in the earpiece for a while", evidence)]
            return [Result("Г2", FAIL, "answered closed, sound left in the earpiece", evidence)]
        return [Result("Г2", PASS, "sound not left in the earpiece", evidence)]

    def route_before(self, call, t):
        """The audio route a moment before [t]: Motorola itself switches to speaker as the flip closes."""
        route = None
        for e in call.events:
            if e.kind in ("ROUTE", "SPEAKER_ON", "SPEAKER_FAIL") and e.t <= t - 1.0 and e.get("route"):
                route = e.get("route"), e
        if route:
            return route
        value = route_word(self.env.at(t - 0.5, "route"))
        return (value, None) if value else (None, None)

    def close_in_call(self, call):
        talk = call.talk
        if talk is None:
            return []
        end = call.end
        if end is None and call.telecom:
            end = call.telecom.end
        horizon = talk + 4 * 3600 if end is None else end + 1
        if end is None:   # no 'ended' line: the call is only known to have lasted as far as its own lines
            end = max(e.t for e in call.events)
        out = []
        edges = [t for t, s in self.lid_edges(talk, horizon) if s == "closed"]
        for t in edges:
            out.append(self.one_close(call, t, end, known_lid=True))
        if not edges:   # no lid line: the app's own account of a closing
            said = call.first("KEPT", "HANGUP_CLOSE")
            if said:
                out.append(self.one_close(call, said.t, end, known_lid=False))
        out = [r for r in out if r]
        best = {}
        order = {FAIL: 3, WARN: 2, PASS: 1, NODATA: 0}
        for r in out:
            if r.rule not in best or order[r.verdict] > order[best[r.rule].verdict]:
                best[r.rule] = r
        return list(best.values())

    def one_close(self, call, t, end, known_lid):
        base = [self.lid_line(t)] if known_lid else []
        hung = next((e for e in call.of("HANGUP_CLOSE") if -1.5 <= e.t - t <= 5), None)
        kept = next((e for e in call.of("KEPT") if -1.5 <= e.t - t <= 5), None)
        route, said = self.route_before(call, t)
        if kept and kept.get("route"):
            route, said = kept.get("route"), kept
        car = self.car(call, t)
        keeps = route in ("speaker", "bluetooth", "headset", "car", "video") or car
        if said:
            base.append((said.t, said.src, "app: audio on " + route))
        elif car:
            base.append((t, "Telecom", "Android Auto connected"))
        went_on = not hung and end - t >= CONTINUES
        later = []
        tc = call.telecom
        if tc and tc.end is not None and tc.end - t >= CONTINUES:
            later = [(tc.end, "Telecom", "call disconnected only now (%s)" % safe_word(tc.cause))]
        elif call.end is not None and went_on:
            later = [(call.end, "journal", "call ended only now")]
        if keeps:
            if hung:
                return Result("В2", FAIL, "closing ended a call that was on speaker, Bluetooth, headset or car",
                              base + [(hung.t, hung.src, "app: hung up on closing")])
            if went_on:
                return Result("В2", PASS, "call kept on closing", base + later)
            return Result("В2", NODATA, "the call ended too soon after closing to tell", base)
        if route == "earpiece":
            if hung:
                return Result("В1", PASS, "hung up on closing", base + [(hung.t, hung.src, "app: hung up on closing")])
            failed = [e for e in call.of("PRESS_FAILED", "NO_HANGUP_BUTTON") if -1.5 <= e.t - t <= 5]
            if failed:
                return Result("В1", FAIL, "hanging up on closing failed", base + [(failed[0].t, failed[0].src, "app: hang-up failed")])
            if went_on and known_lid and not call.first("EMERGENCY"):
                return Result("В1", FAIL, "closed on the earpiece, the call went on", base + later)
            return Result("В1", NODATA, "the call ended too soon after closing to tell", base)
        if hung:
            return Result("В1", NODATA, "hung up on closing; the route before it is not logged", base)
        return Result("В1", NODATA, "the audio route before closing is not logged", base)

    def d9(self, call):
        if not call.ringing or call.app not in PHONE_PKGS or call.first("DND_HIDDEN", "WAITING"):
            return []
        ring, _, ring_line = self.ring_start(call)
        said = call.first("CAR_SCREEN")
        if self.lid_of(call)[0] != "closed" or not (said or self.car(call, ring)):
            return []
        base = [self.lid_line(ring), ring_line]
        if not self.sys.covers(ring - 1, ring + 3):
            return [Result("Д9", NODATA, "no system activity log for this time")]
        screens = self.starts(ring - 2, ring + 5, call.app)
        good = [s for s in screens if s.ok and s.display == COVER]
        cards = [s for s in self.card_starts(ring - 2, ring + 5) if s.ok and s.display == COVER]
        if good and cards:
            return [Result("Д9", FAIL, "two screens: the Phone app's and our card",
                           base + [self.start_line(good[0]), self.start_line(cards[0])])]
        if good:
            return [Result("Д9", PASS, "the Phone app's call screen on the cover", [self.start_line(good[0])])]
        return [Result("Д9", FAIL, "car call on the closed phone without the Phone app's screen on the cover",
                       base + [self.start_line(s) for s in (screens + cards)[:3]])]


def safe_word(value):
    """An identifier from a log, printed only if it is plainly one."""
    text = str(value)
    return text if re.fullmatch(r"[A-Za-z_-]{1,30}|\d", text) else "?"


def package(name):
    return name if re.fullmatch(r"[a-z][a-z0-9_]*(\.[A-Za-z0-9_]+)+", name) else "?"


def overall(results, rang=True):
    verdicts = [r.verdict for r in results]
    if FAIL in verdicts:
        return FAIL
    if WARN in verdicts:
        return WARN
    ringing = [r for r in results if rang and r.rule in RING_RULES]
    if ringing and all(r.verdict == NODATA for r in ringing):
        return NODATA
    return PASS if PASS in verdicts else NODATA


# ---- report -----------------------------------------------------------------------------------------------------

def audit_calls(journal_lines=(), logcat_lines=(), telecom_lines=(), audit_lines=(), res_dir=DEFAULT_RES,
                year=None, utc_offset=None):
    """The whole analysis: ([(call, verdict, results, lid)], info)."""
    journal = Journal(res_dir)
    telecom = read_telecom(telecom_lines)
    audit_events, env = read_audit(audit_lines, utc_offset)
    known = [c.start for c in telecom.calls] + [e.t for e in audit_events]
    reference = dt.datetime(1970, 1, 1) + dt.timedelta(seconds=max(known)) if known else None
    years = Years(year, reference)
    journal_events, unknown = read_journal(journal_lines, journal, years)
    system, logcat_events = read_logcat(logcat_lines, journal, years)
    events = merge_events(journal_events, logcat_events, audit_events)
    calls = build_calls(events)
    attach_telecom(calls, telecom)
    first = journal_events[0].t if journal_events else None
    windows = test_windows(events, first)
    calls, excluded = real_calls(calls, windows)
    judge = Judge(system, telecom, env, events)
    rows = []
    for call in calls:
        results = judge.judge(call)
        for r in results:
            r.evidence = [e for e in r.evidence if e]
        rows.append((call, overall(results, call.ringing), results, judge.lid_of(call)))
    info = {"excluded": excluded, "unknown": unknown, "system": system, "events": len(events), "windows": windows}
    return rows, info


def report(rows, info):
    out = ["Flip Calls audit: %d real call(s), %d test call(s) left out" % (len(rows), info["excluded"])]
    system = info["system"]
    for label, span in (("activity log", system.sys_span), ("app and notification log", system.main_span)):
        out.append("%s: %s" % (label, "%s .. %s" % (stamp(span[0], False), stamp(span[1], False)) if span else "none"))
    if info["windows"]:
        out.append("test mode on: " + ", ".join(
            "%s-%s" % (stamp(a, False)[:-3], stamp(b, False)[6:-3] if b is not None else "end") for a, b in info["windows"]))
    if info["unknown"]:
        out.append("journal lines not recognised: %d" % info["unknown"])
    out.append("")
    head = ("#", "call", "package", "dir", "lid", "verdict", "rules")
    table = [head]
    for i, (call, verdict, results, (lid, source)) in enumerate(rows, 1):
        table.append((str(i), stamp(call.start, False), package(call.app), call.direction,
                      "?" if lid is None else lid + (" (app)" if source == "app" else ""), verdict,
                      " ".join("%s=%s" % (r.rule, "n/a" if r.verdict == NODATA else r.verdict) for r in results) or "-"))
    widths = [max(len(row[i]) for row in table) for i in range(len(head))]
    out += ["  ".join(c.ljust(w) for c, w in zip(row, widths)).rstrip() for row in table]
    out.append("(n/a: that rule has insufficient evidence)")
    for i, (call, verdict, results, _) in enumerate(rows, 1):
        notes = [r for r in results if r.verdict != PASS]
        if not notes and verdict != NODATA:
            continue
        out += ["", "#%d %s %s: %s" % (i, stamp(call.start, False), package(call.app), verdict)]
        if not notes:
            out.append("  no rule applies to what was logged")
        for r in notes:
            out.append("  %s %s: %s" % (r.rule, r.verdict, r.why))
            if r.verdict in (FAIL, WARN):
                for t, tag, phrase in sorted(r.evidence, key=lambda e: e[0]):
                    ms = tag != "journal"
                    out.append("      %s  %s: %s" % (stamp(t, ms), tag, phrase))
    counts = {v: sum(1 for row in rows if row[1] == v) for v in (PASS, WARN, FAIL, NODATA)}
    out += ["", "total: " + ", ".join("%s %d" % (v, counts[v]) for v in (FAIL, WARN, PASS, NODATA))]
    return "\n".join(out)


def read_lines(path):
    if path:
        with open(path, encoding="utf-8", errors="replace") as lines:
            yield from lines


def main(argv=None):
    parser = argparse.ArgumentParser(description="Judge every real call Flip Calls saw, from the phone's logs.",
                                     epilog="See the top of the file for the rules and how to fetch the inputs.")
    parser.add_argument("--logcat")
    parser.add_argument("--journal")
    parser.add_argument("--telecom")
    parser.add_argument("--audit")
    parser.add_argument("--res", default=DEFAULT_RES, help="the app's res folder (journal languages)")
    parser.add_argument("--year", type=int, help="year of the journal and logcat dates")
    parser.add_argument("--utc-offset", type=float, help="phone's zone for audit times, hours (default: this computer's)")
    args = parser.parse_args(argv)
    if not (args.journal or args.audit):
        parser.error("--journal or --audit is needed: they say which calls there were")
    try:
        rows, info = audit_calls(read_lines(args.journal), read_lines(args.logcat), read_lines(args.telecom),
                                 read_lines(args.audit), args.res, args.year, args.utc_offset)
    except (OSError, ValueError, ET.ParseError) as error:
        print("flipaudit: %s" % error, file=sys.stderr)
        return 2
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if not info["events"]:
        print("flipaudit: no app events in the journal or audit: nothing to judge", file=sys.stderr)
        return 2
    print(report(rows, info))
    return 1 if any(row[1] == FAIL for row in rows) else 0


if __name__ == "__main__":
    sys.exit(main())
