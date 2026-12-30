"""Unit tests for flipaudit.py, on synthetic snippets only (no real log excerpts, no real names or numbers)."""
import contextlib
import datetime as dt
import io
import json
import os
import re
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import flipaudit as fa   # noqa: E402

STRINGS = fa.load_strings(fa.DEFAULT_RES)
TG = "org.telegram.messenger"
SIG = "org.thoughtcrime.securesms"
DIALER = "com.google.android.dialer"
CARD = "eu.coredo.flipcalls/.CardActivity"
DAY = "03-05"


def text(key, *args, lang="en"):
    """The app's journal message [key] as the app would write it."""
    template = dict(STRINGS["en"], **STRINGS[lang])[key]
    auto = iter(range(len(args)))

    def put(m):
        if m.group(0) == "%%":
            return "%"
        return str(args[int(m.group(1)) - 1 if m.group(1) else next(auto)])

    return fa.PLACEHOLDER.sub(put, template)


def j(time, key, *args, lang="en"):
    return "    %s %s %s" % (DAY, time, text(key, *args, lang=lang))


def state(time, app, phase="incoming", angle=0, lang="en"):
    words = dict(STRINGS["en"], **STRINGS[lang])
    return j(time, "log_call_state", app, words["phase_" + ("incoming" if phase == "incoming" else "in_call")], "",
             "%d°" % angle, '"A", "B"', ", CallStyle", lang=lang)


def pressed(time, app, did):
    return j(time, "log_pressed", app, STRINGS["en"][did], "CallStyle")


def routed(time, key, app, route):
    return j(time, key, app, STRINGS["en"]["route_" + route])


def L(time, tag, msg, level="I", pid=100):
    return "%s %s %s/%s( %4d): %s" % (DAY, time, level, tag, pid, msg)


def lid(time, was, now):
    return L(time, "CLI/Transition_Device", "lid state changed: %s -> %s, device state changed to X" % (was, now))


def closed(time="10:00:00.500"):
    return lid(time, "OPEN", "CLOSED")


def opened(time="10:00:00.500"):
    return lid(time, "CLOSED", "OPEN")


def start(time, component=CARD, display=1, code=0):
    pkg = component.split("/")[0]
    return [L(time, "ActivityTaskManager", "TaskLaunchParamsModifier: phase=3 task=null activity=ActivityRecord{1a u0 "
              "%s t-1} display-id=%d task-display-area-windowing-mode=1" % (component, display), level="V"),
            L(time, "ActivityTaskManager", "START u0 {flg=0x1 cmp=%s} with LAUNCH_SINGLE_TASK from uid 1 (%s) result "
              "code=%d" % (component, pkg, code))]


def card_close(time):
    return L(time, "WindowManagerShell", "Transition requested (#1): x TransitionRequestInfo { type = CLOSE, "
             "triggerTask = TaskInfo{displayId=1 baseIntent=Intent { cmp=%s } }" % CARD, level="V")


def notif(time, what, pkg=TG, channel="calls", category="call", extra=""):
    return L(time, "NotificationListener", "onNotification%s carry out sbn = StatusBarNotification(pkg=%s "
             "user=UserHandle{0} id=7 tag=null key=k: Notification(channel=%s %scategory=%s actions=2))"
             % (what, pkg, channel, extra, category), level="D")


def wake(time, group, details="someapp:full-wakeup"):
    return L(time, "PowerGroup", "Waking up power group from Asleep (groupId=%d, uid=1, "
             "reason=WAKE_REASON_APPLICATION, details=%s)..." % (group, details))


def log(*lines):
    """A logcat that covers 09:00 - 12:00 around the given lines."""
    flat = [L("09:00:00.000", "PowerManagerService", "start", level="D")]
    for line in lines:
        flat.extend(line if isinstance(line, list) else [line])
    flat.append(L("12:00:00.000", "PowerManagerService", "end", level="D"))
    return flat


def telecom(calls=(), car=()):
    """calls: (time, account component, direction, [(event time, name, rest)])."""
    lines = ["  CarModeTracker:"]
    for t, what in car:
        lines.append("        2026-%sT%s.000000 - %sAutomotiveProjection: packageName=x" % (DAY, t, what))
    lines.append("Historical Events:")
    for when, account, direction, events in calls:
        lines.append("  SelfMgd CallTC@1 [5. 3. 2026 %s](%s - x)(User=UserHandle{0})" % (when, direction))
        lines.append("  \t>>>Target PhoneAccount: ComponentInfo{%s}, ***, UserHandle{0} (x)" % account)
        lines.append("  \tTo address: sip:*******")
        lines.extend("    %s - %s (%s):x" % e for e in events)
    return lines


LINE = "eu.coredo.flipcalls.testcaller/eu.coredo.flipcalls.testcaller.TestLine"


def run(journal=(), logcat=(), tel=(), audit=()):
    rows, _ = fa.audit_calls(journal, logcat, tel, audit, year=2026, utc_offset=0)
    return rows


class Base(unittest.TestCase):
    def rule(self, rows, name, index=0):
        found = [r for r in rows[index][2] if r.rule == name]
        return found[0] if found else None

    def assertRule(self, verdict, rows, name, index=0):
        result = self.rule(rows, name, index)
        self.assertIsNotNone(result, "%s not judged: %s" % (name, [(r.rule, r.why) for r in rows[index][2]]))
        self.assertEqual(verdict, result.verdict, "%s: %s" % (name, result.why))
        return result


# ---- the journal parser --------------------------------------------------------------------------------------------

class Parser(unittest.TestCase):
    journal = fa.Journal()

    def parse(self, message):
        return self.journal.parse(message, 0.0)

    def test_every_language_of_the_app_is_read(self):
        self.assertEqual({"en", "cs", "de", "es", "fr", "it", "pl", "ru", "uk"}, set(STRINGS))
        for lang in STRINGS:
            words = dict(STRINGS["en"], **STRINGS[lang])
            for key, kind in fa.SIMPLE.items():
                count = len(fa.PLACEHOLDER.findall(words[key]))
                args = ["Signal"] + ["7"] * (count - 1) if words[key].startswith("%1$s") else ["7"] * count
                event = self.parse(text(key, *args, lang=lang))
                self.assertIsNotNone(event, (lang, key))
                self.assertEqual(kind, event.kind, (lang, key, event.get("name")))
                if words[key].startswith("%1$s"):
                    self.assertEqual(SIG, event.app, (lang, key))

    def test_formatted_lines_of_every_language(self):
        for lang in STRINGS:
            words = dict(STRINGS["en"], **STRINGS[lang])
            event = self.parse(text("log_call_state", words["app_phone"], words["phase_incoming"],
                                    words["log_other_account_suffix"], "180°", "x", "", lang=lang))
            self.assertEqual(("RING", DIALER, 180), (event.kind, event.app, event.get("angle")), lang)
            event = self.parse(text("log_call_state", "Telegram", words["phase_in_call"], "", "0°", "x", "", lang=lang))
            self.assertEqual(("INCALL", TG, 0), (event.kind, event.app, event.get("angle")), lang)
            for did, kind in fa.DID.items():
                event = self.parse(text("log_pressed", "WhatsApp", words[did], "x", lang=lang))
                self.assertEqual((kind, "com.whatsapp"), (event.kind, event.app), (lang, did))
                event = self.parse(text("log_press_failed", "WhatsApp", words[did], "x", "y", lang=lang))
                self.assertEqual(("PRESS_FAILED", kind), (event.kind, event.get("action")), (lang, did))
            for why in fa.GIVE_BACK:
                event = self.parse(text("log_app_msg", "Signal", words[why], lang=lang))
                self.assertEqual(("ANSWER_FAIL", why), (event.kind, event.get("why")), (lang, why))
            for key, route in fa.ROUTES.items():
                for name, kind in (("log_kept", "KEPT"), ("log_speaker_on", "SPEAKER_ON"),
                                   ("log_speaker_failed", "SPEAKER_FAIL"), ("log_moved_to", "SPEAKER_ON")):
                    event = self.parse(text(name, "Viber", words[key], lang=lang))
                    self.assertEqual((kind, route), (event.kind, event.get("route")), (lang, name, key))
                event = self.parse(text("log_call_audio", words[key], lang=lang))
                self.assertEqual(("ROUTE", route, None), (event.kind, event.get("route"), event.app), (lang, key))

    def test_czech_lines_as_written_on_the_phone(self):
        for message, kind, app in (
                ("Telegram: příchozí, víko 0°, tlačítka: „X“, „Y“, CallStyle", "RING", TG),
                ("Signal: hovor, víko 180°, tlačítka: „X“, CallStyle", "INCALL", SIG),
                ("Telegram: zobrazena karta volajícího", "CARD_SHOWN", TG),
                ("Telegram: ztišeno režimem Nerušit — bez karty, víko hovor nepřijme ani neodmítne", "DND_HIDDEN", TG),
                ("Telefon: hovor skončil", "ENDED", DIALER),
                ("test: zapnut", "TEST_ON", None),
                ("test: vypnut, testy dlouho neposlaly příkaz", "TEST_OFF", None),
                ("Telefon: zvoní v autě na zavřeném telefonu — otevřena jeho obrazovka hovoru na vnější obrazovce, "
                 "aby fungovalo Přijmout v autě", "CAR_SCREEN", DIALER)):
            event = self.parse(message)
            self.assertEqual((kind, app), (event.kind, event.app), message)

    def test_english_lines(self):
        event = self.parse('Signal: incoming, flip 0°, buttons: "X", "Y", CallStyle')
        self.assertEqual(("RING", SIG, 0), (event.kind, event.app, event.get("angle")))
        self.assertEqual("CARD_SHOWN", self.parse("Telegram: showed the caller card").kind)
        self.assertEqual("TEST_OFF", self.parse("test: off").kind)

    def test_unknown_line(self):
        self.assertIsNone(self.parse("something else entirely"))


# ---- rules -------------------------------------------------------------------------------------------------------

RING = [j("10:10:00", "log_kept_awake", "Telegram"), state("10:10:00", "Telegram")]
SHOWN = j("10:10:00", "log_card_shown", "Telegram")
OVER = j("10:10:20", "log_call_ended", "Telegram")


class A1(Base):
    def test_pass(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), notif("10:10:00.100", "Posted"), start("10:10:00.200")))
        self.assertRule(fa.PASS, rows, "А1")
        self.assertEqual(fa.PASS, rows[0][1])

    def test_fail_no_card_and_the_inner_screen_woken(self):
        rows = run([state("10:10:00", "Signal"), j("10:10:20", "log_call_ended", "Signal")],
                   log(closed(), wake("10:10:00.100", 0)))
        result = self.assertRule(fa.FAIL, rows, "А1")
        self.assertEqual({"CLI/Transition_Device", "PowerGroup", "ActivityTaskManager", "journal"},
                         {tag for _, tag, _ in result.evidence})

    def test_fail_start_refused_although_the_journal_says_shown(self):
        refused = L("10:10:00.150", "ActivityTaskManager",
                    "Cannot launch ActivityInfo{1a eu.coredo.flipcalls.CardActivity} on default display", level="W")
        rows = run(RING + [SHOWN, OVER], log(closed(), notif("10:10:00.100", "Posted"), refused,
                                             start("10:10:00.200", display=0, code=102)))
        result = self.assertRule(fa.FAIL, rows, "А1")
        self.assertIn("refused", result.why)

    def test_fail_card_on_the_inner_display(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), start("10:10:00.200", display=0)))
        self.assertRule(fa.FAIL, rows, "А1")

    def test_fail_late(self):
        rows = run(RING + [OVER], log(closed(), notif("10:10:00.100", "Posted"), start("10:10:03.000")))
        self.assertIn("2.9 s", self.assertRule(fa.FAIL, rows, "А1").why)

    def test_warn_inner_screen_woken_beside_the_card(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), start("10:10:00.200"), wake("10:10:00.300", 0)))
        self.assertRule(fa.WARN, rows, "А1")

    def test_no_activity_log_is_insufficient_not_a_fail_or_pass(self):
        rows = run(RING + [SHOWN, OVER])
        self.assertRule(fa.NODATA, rows, "А1")
        self.assertEqual(fa.NODATA, rows[0][1])


class A3(Base):
    def test_pass(self):
        rows = run(RING + [SHOWN, pressed("10:10:05", "Telegram", "log_did_answer_card"),
                           state("10:10:05", "Telegram", "in_call"), OVER])
        self.assertRule(fa.PASS, rows, "А3")

    def test_fail(self):
        rows = run(RING + [SHOWN, j("10:10:05", "log_app_msg", "Telegram", STRINGS["en"]["log_screen_not_on_cover"]),
                           OVER])
        self.assertRule(fa.FAIL, rows, "А3")


class A7(Base):
    def test_pass(self):
        rows = run(RING + [pressed("10:10:05", "Telegram", "log_did_answer_open"),
                           state("10:10:06", "Telegram", "in_call", 180), OVER],
                   log(closed(), start("10:10:00.200"), opened("10:10:05.100")))
        self.assertRule(fa.PASS, rows, "А7")

    def test_fail_not_answered(self):
        rows = run(RING + [OVER], log(closed(), start("10:10:00.200"), opened("10:10:05.100")))
        self.assertRule(fa.FAIL, rows, "А7")

    def test_fail_the_app_says_so(self):
        rows = run(RING + [j("10:10:05", "log_app_msg", "Telegram", STRINGS["en"]["log_never_accepted"]), OVER])
        self.assertRule(fa.FAIL, rows, "А7")


class A12(Base):
    def calls(self, close):
        return run(RING + [SHOWN, OVER], log(closed(), notif("10:10:00.100", "Posted"), start("10:10:00.200"),
                                             notif("10:10:10.000", "Removed"), card_close(close)))

    def test_pass(self):
        self.assertRule(fa.PASS, self.calls("10:10:10.900"), "А12")

    def test_fail(self):
        self.assertRule(fa.FAIL, self.calls("10:10:14.000"), "А12")

    def test_a_blinking_notification_is_not_the_end(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), notif("10:10:00.100", "Posted"), start("10:10:00.200"),
                                             notif("10:10:05.000", "Removed"), notif("10:10:05.400", "Posted"),
                                             notif("10:10:10.000", "Removed"), card_close("10:10:10.900")))
        self.assertRule(fa.PASS, rows, "А12")


class A18(Base):
    DND = [j("10:10:00", "log_kept_awake", "Telegram"), j("10:10:00", "log_dnd_hidden", "Telegram")]

    def test_pass(self):
        rows = run(self.DND + [OVER], log(closed()))
        self.assertRule(fa.PASS, rows, "А18")
        self.assertIsNone(self.rule(rows, "А1"))

    def test_card_after_silenced_is_a_warning_in_the_journal(self):
        rows = run(self.DND + [state("10:10:05", "Telegram"), j("10:10:05", "log_card_shown", "Telegram"), OVER],
                   log(closed(), wake("10:10:05.100", 1, "android.server.wm:TURN_ON"), start("10:10:05.200")))
        self.assertRule(fa.WARN, rows, "А18")

    def test_fail_the_flip_acted_on_a_silenced_call(self):
        rows = run(self.DND + [pressed("10:10:05", "Telegram", "log_did_decline_close"), OVER], log(closed()))
        self.assertRule(fa.FAIL, rows, "А18")


class B1(Base):
    OPEN = [state("10:10:00", "Telegram", angle=180), OVER]

    def test_pass(self):
        rows = run(self.OPEN, log(opened()))
        self.assertRule(fa.PASS, rows, "Б1")
        self.assertIsNone(self.rule(rows, "А1"))

    def test_fail_card_on_the_open_phone(self):
        self.assertRule(fa.FAIL, run(self.OPEN, log(opened(), start("10:10:00.200"))), "Б1")

    def test_fail_answered_with_no_movement(self):
        rows = run([self.OPEN[0], pressed("10:10:02", "Telegram", "log_did_answer_open"), OVER], log(opened()))
        self.assertRule(fa.FAIL, rows, "Б1")

    def test_the_apps_angle_alone_is_insufficient(self):
        self.assertRule(fa.NODATA, run(self.OPEN), "Б1")


class B2(Base):
    OPEN = state("10:10:00", "Telegram", angle=180)

    def test_pass(self):
        rows = run([self.OPEN, pressed("10:10:05", "Telegram", "log_did_decline_close"), j("10:10:05", "log_call_ended",
                    "Telegram")], log(opened(), closed("10:10:05.000")))
        self.assertRule(fa.PASS, rows, "Б2")

    def test_fail(self):
        rows = run([self.OPEN, OVER], log(opened(), closed("10:10:05.000")))
        self.assertRule(fa.FAIL, rows, "Б2")


def talk(route, *more, until="10:11:00"):
    """A call in progress on the open phone with sound on [route]."""
    return ([state("10:10:00", "Signal", "in_call", 180), j("10:10:00", "log_call_audio", STRINGS["en"]["route_" + route])]
            + list(more) + [j(until, "log_call_ended", "Signal")])


class InCall(Base):
    CLOSE = [opened(), closed("10:10:30.000")]

    def test_B1_pass(self):
        rows = run(talk("earpiece_call", pressed("10:10:30", "Signal", "log_did_hang_up_close"), until="10:10:30"),
                   log(*self.CLOSE))
        self.assertRule(fa.PASS, rows, "В1")

    def test_B1_fail(self):
        self.assertRule(fa.FAIL, run(talk("earpiece_call"), log(*self.CLOSE)), "В1")

    def test_B1_speaker_switched_on_by_motorola_at_the_closing_does_not_count(self):
        rows = run(talk("earpiece_call", j("10:10:30", "log_call_audio", STRINGS["en"]["route_speaker"]),
                        pressed("10:10:30", "Signal", "log_did_hang_up_close"), until="10:10:30"), log(*self.CLOSE))
        self.assertRule(fa.PASS, rows, "В1")

    def test_B2_pass(self):
        rows = run(talk("speaker", routed("10:10:30", "log_kept", "Signal", "speaker")), log(*self.CLOSE))
        self.assertRule(fa.PASS, rows, "В2")

    def test_B2_fail(self):
        rows = run(talk("bluetooth", pressed("10:10:30", "Signal", "log_did_hang_up_close"), until="10:10:30"),
                   log(*self.CLOSE))
        self.assertRule(fa.FAIL, rows, "В2")

    def test_B2_car_from_telecom_without_a_route_line(self):
        rows = run([state("10:10:00", "Signal", "in_call", 180), j("10:11:00", "log_call_ended", "Signal")],
                   log(*self.CLOSE), telecom(car=[("10:00:00", "set")]))
        self.assertRule(fa.PASS, rows, "В2")

    def test_unknown_route_is_insufficient(self):
        rows = run([state("10:10:00", "Signal", "in_call", 180), j("10:11:00", "log_call_ended", "Signal")],
                   log(*self.CLOSE))
        self.assertRule(fa.NODATA, rows, "В1")

    def test_a_call_with_no_ended_line_is_not_failed(self):
        rows = run(talk("earpiece_call")[:-1], log(*self.CLOSE))
        self.assertRule(fa.NODATA, rows, "В1")


ANSWERED = RING + [SHOWN, pressed("10:10:05", "Telegram", "log_did_answer_card"),
                   state("10:10:05", "Telegram", "in_call")]
TG_SCREEN = "org.telegram.messenger/org.telegram.ui.LaunchActivity"


class G(Base):
    def test_G1_pass(self):
        rows = run(ANSWERED + [OVER], log(closed(), start("10:10:00.200"), start("10:10:05.200", TG_SCREEN)))
        self.assertRule(fa.PASS, rows, "Г1")

    def test_G1_fail(self):
        rows = run(ANSWERED + [OVER], log(closed(), start("10:10:00.200"),
                                          start("10:10:05.200", TG_SCREEN, display=0, code=102)))
        self.assertRule(fa.FAIL, rows, "Г1")

    def test_G2_pass(self):
        rows = run(ANSWERED + [routed("10:10:06", "log_speaker_on", "Telegram", "speaker"), OVER])
        self.assertRule(fa.PASS, rows, "Г2")

    def test_G2_fail(self):
        rows = run(ANSWERED + [routed("10:10:06", "log_speaker_failed", "Telegram", "earpiece_call"), OVER])
        self.assertRule(fa.FAIL, rows, "Г2")


class I1(Base):
    def test_pass(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), start("10:10:00.200")))
        self.assertRule(fa.PASS, rows, "И1")

    def test_fail(self):
        rows = run(RING + [SHOWN, OVER], log(closed(), start("10:10:00.200"), start("10:10:02.000", TG_SCREEN)))
        self.assertRule(fa.FAIL, rows, "И1")


class Car(Base):
    CAR = [("10:00:00", "set")]
    PHONE = [state("10:10:00", "Phone"), j("10:10:00", "log_car_ring_screen", "Phone"),
             j("10:10:20", "log_call_ended", "Phone")]
    INCALL_UI = "com.google.android.dialer/com.android.incallui.InCallActivity"

    def test_D9_pass(self):
        rows = run(self.PHONE, log(closed(), start("10:10:00.300", self.INCALL_UI)), telecom(car=self.CAR))
        self.assertRule(fa.PASS, rows, "Д9")
        self.assertIsNone(self.rule(rows, "А1"))

    def test_D9_fail(self):
        rows = run(self.PHONE, log(closed(), start("10:10:00.300", self.INCALL_UI, display=0, code=102)),
                   telecom(car=self.CAR))
        self.assertRule(fa.FAIL, rows, "Д9")


# ---- test activity -----------------------------------------------------------------------------------------------

class Excluded(unittest.TestCase):
    def test_between_test_on_and_off(self):
        rows = run([j("10:05:00", "log_test_on")] + RING + [OVER, j("10:15:00", "log_test_off"),
                    state("10:20:00", "Signal"), j("10:20:10", "log_call_ended", "Signal")])
        self.assertEqual([SIG], [r[0].app for r in rows])

    def test_log_cut_off_inside_a_test_and_a_lease_running_out(self):
        app = STRINGS["en"]["app_test"]
        rows = run([state("10:09:00", app), j("10:09:30", "log_call_ended", app)] + RING
                   + [OVER, j("10:15:00", "log_test_lease_over")])
        self.assertEqual([], rows)

    def test_a_stray_test_off_hides_nothing(self):
        self.assertEqual(1, len(run(RING + [OVER, j("10:15:00", "log_test_off")])))

    def test_a_real_call_that_ends_the_test_is_kept(self):
        rows = run([j("10:05:00", "log_test_on"), j("10:10:00", "log_test_off")] + RING + [OVER])
        self.assertEqual(1, len(rows))

    def test_test_messenger(self):
        app = STRINGS["en"]["app_test"]
        self.assertEqual([], run([state("10:10:00", app), j("10:10:09", "log_call_ended", app)]))

    def test_test_line_account_and_number(self):
        journal = [state("10:10:00", "Phone"), j("10:10:09", "log_call_ended", "Phone")]
        self.assertEqual([], run(journal, tel=telecom([("10:10:00", LINE, "MT", [])])))
        numbered = telecom([("10:10:00", "com.android.phone/x.Sim", "MT", [])])
        numbered = [s.replace("sip:*******", "tel:+1555-555-0142") for s in numbered]
        self.assertEqual([], run(journal, tel=numbered))
        self.assertEqual(1, len(run(journal)))


# ---- the structured record -----------------------------------------------------------------------------------------

def rec(time, ev, **fields):
    h, m, s = time.split(":")
    at = dt.datetime(2026, 3, 5, int(h), int(m)) + dt.timedelta(seconds=float(s))
    fields.update(t=int((at - dt.datetime(1970, 1, 1)).total_seconds() * 1000), ev=ev)
    return json.dumps(fields)


def notice(time, phase, key="k1", pkg=TG, **more):
    return rec(time, "notif", pkg=pkg, key=key, phase=phase, summary=False, extra_unknown=[1], **more)


def env(time, lid_="closed", **more):
    return rec(time, "env", lid=lid_, **more)


END = [rec("10:10:20", "gone", key="k1", reason="cancel"), env("10:10:30")]


class Audit(Base):
    def test_A1_fail_with_the_apps_reason(self):
        rows = run(audit=[env("10:00:00"), notice("10:10:00", "INCOMING"),
                          rec("10:10:00.1", "card", key="k1", action="hide", reason="inner_lit")] + END)
        result = self.assertRule(fa.FAIL, rows, "А1")
        self.assertIn("inner_lit", " ".join(phrase for _, _, phrase in result.evidence))

    def test_A1_shown_needs_the_activity_log_to_pass(self):
        audit = [env("10:00:00"), notice("10:10:00", "INCOMING"),
                 rec("10:10:00.1", "card", key="k1", action="show", display=1)] + END
        self.assertRule(fa.NODATA, run(audit=audit), "А1")
        self.assertRule(fa.PASS, run(audit=audit, logcat=log(closed(), start("10:10:00.100"))), "А1")

    def test_A1_fail_wrong_display(self):
        rows = run(audit=[env("10:00:00"), notice("10:10:00", "INCOMING"),
                          rec("10:10:00.1", "card", key="k1", action="show", display=0)] + END)
        self.assertRule(fa.FAIL, rows, "А1")

    def test_B1_pass_and_fail(self):
        base = [env("10:00:00", "open"), notice("10:10:00", "INCOMING")]
        self.assertRule(fa.PASS, run(audit=base + END), "Б1")
        card = rec("10:10:00.1", "card", key="k1", action="show", display=1)
        self.assertRule(fa.FAIL, run(audit=base + [card] + END), "Б1")

    def test_A18_same_call_shown_is_a_fail_another_call_is_not(self):
        def calls(key):
            return run(audit=[env("10:00:00"), notice("10:10:00", "INCOMING"),
                              rec("10:10:00.1", "card", key="k1", action="hide", reason="dnd_hidden"),
                              notice("10:10:02", "INCOMING", key=key),
                              rec("10:10:02.1", "card", key=key, action="show", display=1)] + END)
        self.assertRule(fa.FAIL, calls("k1"), "А18")
        self.assertRule(fa.WARN, calls("k2"), "А18")

    def test_in_call_closing(self):
        def calls(route, acts):
            return run(audit=[env("10:00:00", "open", route=route), notice("10:10:00", "ONGOING"),
                              env("10:10:30", "closed", route=route)] + acts + [env("10:11:00", "closed")])
        ended = [rec("10:10:30.2", "act", key="k1", what="end", by="close", result="ok"),
                 rec("10:10:30.5", "gone", key="k1", reason="cancel")]
        later = [rec("10:11:00", "gone", key="k1", reason="cancel")]
        self.assertRule(fa.PASS, calls("earpiece", ended), "В1")
        self.assertRule(fa.FAIL, calls("earpiece", later), "В1")
        self.assertRule(fa.PASS, calls("speaker", later), "В2")
        self.assertRule(fa.FAIL, calls("speaker", ended), "В2")

    def test_test_notifications_and_test_windows_are_left_out(self):
        rows = run(audit=[rec("10:10:00", "notif", pkg="eu.coredo.flipcalls.testcaller", key="t", phase="INCOMING",
                              **{"as": TG}),
                          rec("10:12:00", "test", on=True), notice("10:12:01", "INCOMING"),
                          rec("10:13:00", "test", on=False)])
        self.assertEqual([], rows)

    def test_junk_is_ignored(self):
        rows = run(audit=["SERVICE x", "{broken", "{}", json.dumps({"t": "no", "ev": "env"}), rec("10:00:00", "new_thing"),
                          notice("10:10:00", "INCOMING"), notice("10:10:00", "OTHER", key="z")])
        self.assertEqual([TG], [r[0].app for r in rows])


# ---- the program ---------------------------------------------------------------------------------------------------

class Program(unittest.TestCase):
    def main(self, journal, logcat):
        with tempfile.TemporaryDirectory() as folder:
            paths = []
            for name, lines in (("j.txt", journal), ("l.txt", logcat)):
                paths.append(os.path.join(folder, name))
                with open(paths[-1], "w", encoding="utf-8") as out:
                    out.write("\n".join(lines) + "\n")
            printed = io.StringIO()
            with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed):
                code = fa.main(["--journal", paths[0], "--logcat", paths[1], "--year", "2026"])
        return code, printed.getvalue()

    def test_exit_codes(self):
        self.assertEqual(1, self.main(RING + [OVER], log(closed()))[0])
        self.assertEqual(0, self.main(RING + [OVER], log(closed(), start("10:10:00.200")))[0])
        self.assertEqual(2, self.main(["nothing here"], log())[0])

    def test_nothing_personal_is_printed(self):
        journal = RING + [j("10:10:00", "log_unrecognized", "Telegram", "Zed Placeholder", "Zed Placeholder", ""),
                          "    %s 10:10:01 Zed Placeholder +000 111" % DAY, OVER]
        noisy = log(closed(), notif("10:10:00.100", "Posted", extra="title=Zed Placeholder "),
                    wake("10:10:00.200", 0, "Zed Placeholder 000111"), wake("10:10:00.300", 0, "ZedPlaceholder"))
        code, printed = self.main(journal, noisy)
        self.assertEqual(1, code)
        self.assertNotIn("Zed", printed)
        self.assertNotIn("000111", printed)
        self.assertIn("app wake lock", printed)

    def test_the_docstring_names_every_rule(self):
        for rule in ("А1", "А3", "А7", "А12", "А18", "Б1", "Б2", "В1", "В2", "Г1", "Г2", "Д9", "И1"):
            self.assertTrue(re.search(r"^%s " % rule, fa.__doc__, re.M), rule)

    def test_dates_without_a_year(self):
        years = fa.Years(reference=dt.datetime(2027, 1, 2))
        self.assertEqual("12-31 10:00:00", fa.stamp(years.at(12, 31, 10, 0, 0), False))
        self.assertEqual(fa.secs(dt.datetime(2026, 12, 31, 10)), years.at(12, 31, 10, 0, 0))


if __name__ == "__main__":
    unittest.main()
