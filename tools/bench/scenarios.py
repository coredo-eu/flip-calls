"""Scenarios of the rebuilt bench. Each names its matrix rows (FLIP-CALLS.md) and runs once per messenger profile of the
test messenger (testcaller Profiles.kt: the real apps' notification, buttons and behaviour, 12-29).

The phone is physically closed for this bench (its hinge says CLOSED_HALL); "open" is the system's device state.
The app's settings are taken as their defaults (all on: answer on open, end on close, the card, keep a call on the
speaker, the speaker when answered closed); the app does not report them yet.
"""
import time

from bench import APP, BenchError, CARD, LABEL, scenario
from phone import TC

# signal_tc: Signal with Core-Telecom (a self-managed Telecom call), as Signal runs on the owner's phone.
MESSENGERS = ("telegram", "signal", "signal_tc", "whatsapp", "viber")


def tc_screen_on(c, display):
    """The test messenger's own call screen (its answer screen) is up on a display."""
    acts = c.p.activities()
    return any(d == display and vis and pkg == TC and not comp.endswith(".Home") for d, vis, comp, pkg in acts)


def no_card_now(c):
    if any(a[2] == CARD and a[1] for a in c.p.activities()):
        c.fail("our card is on the screen")


def nothing_of_ours_left(c):
    no_card_now(c)
    ours = c.p.notifications({APP})
    if ours:
        c.fail(f"a notification of ours is left: id {ours[0][1]} on {ours[0][2]}")


def route(c, want, within=4.0, why=""):
    """The call sounds through `want` (speaker / earpiece) within `within` s: the audio service's active device."""
    end = time.time() + within
    r = {}
    while time.time() < end:
        r = c.p.audio_route()
        if r["mode"] == 3 and r["device"] == want:
            c.note(f"sound: {want}")
            return r
        time.sleep(0.5)
    c.fail(f"the call is not on the {want}{why}: mode {r.get('mode')}, device {r.get('device')}")


def released(c, within=3.0):
    """After the call nothing of ours holds the sound: no route request of Flip Calls, no call mode it owns."""
    ours = c.p.uid(APP)
    end = time.time() + within
    r = {}
    while time.time() < end:
        r = c.p.audio_route()
        if ours not in r["clients"] and not (r["mode"] and r["owner"] == ours):
            return
        time.sleep(0.5)
    c.fail(f"Flip Calls still holds the call sound after the call (mode {r.get('mode')}, owner is us: "
           f"{r.get('owner') == ours}, our route request: {ours in r.get('clients', [])})")


def ended_by_us(c, since, timeout=4):
    """The running call was ended by Flip Calls: the app's hang-up, or its Decline during the call (real Telegram's
    end button, the orphan path), followed by the call's end."""
    ln = c.wait(lambda l: c.is_event(l, "hangup") or c.is_event(l, "decline"), since, timeout,
                "the call was not ended")
    c.fc_event("ended", ln.t, timeout=4)


def answered(c, since):
    """The app really took the call: its answer, then its call sound on (after connecting, as the real apps), and no
    refusal by it or by Android (a call screen not in front, a microphone service refused). Returns the phone time
    the sound came on."""
    first = c.wait(lambda l: c.is_event(l, "answer") or c.is_event(l, "answer_failed"), since, 6,
                   "the test messenger saw no answer")
    if c.is_event(first, "answer_failed"):
        if "mic_permission" in first.msg:
            raise BenchError("the test messenger has no microphone permission (pm grant … RECORD_AUDIO)")
        c.fail(f"the app refused the answer: {first.msg.split('event=', 1)[1][:80]}")
    end = c.wait(lambda l: c.is_event(l, "audio_on") or c.is_event(l, "answer_failed") or c.is_event(l, "fgs_refused"),
                 since, 7, "the call's sound never came on after the answer")
    if not c.is_event(end, "audio_on"):
        c.fail(f"the call failed after the answer: {end.msg.split('event=', 1)[1][:80]}")
    return end.t


def speaker_from_start(c, on, why=""):
    """Г2: the call is on the speaker from the moment its sound starts (0.7 s for the route to apply) through 2.7 s;
    judged from samples the phone takes itself (route_sampler, started before the answer), so adb's delay cannot
    hide a call that starts at the ear and moves later (О21)."""
    time.sleep(max(0.0, on + 3.0 - c.p.now()))
    samples = [s for s in c.p.route_samples() if on + 0.7 <= s[0] <= on + 2.7]
    if len(samples) < 3:
        raise BenchError(f"too few sound samples from the phone ({len(samples)}) to judge the speaker")
    bad = [s for s in samples if s[1] != 3 or s[2] != "speaker"]
    if bad:
        c.fail(f"the call was not on the speaker {bad[0][0] - on:.1f} s after its sound started{why}: "
               f"mode {bad[0][1]}, device {bad[0][2]} ({len(bad)} of {len(samples)} samples)")
    c.note(f"sound: speaker from the start ({len(samples)} samples)")


# --- closed, it rings ------------------------------------------------------------------------------------------------
@scenario("А1", "А12", "И1", profiles=MESSENGERS, needs=("locked",))
def ring_closed_card(c, profile):
    """Closed, locked: the card on the cover within 1 s of the ring (Signal lights the inner screen as it really
    does), reading the caller's name, the messenger, "incoming call", both buttons, the picture if the caller has one,
    and nothing over it; the caller gives up: the card is gone within 1 s."""
    t = c.ring()
    if profile in ("signal", "signal_tc"):
        time.sleep(1.0)
        if not c.inner_woken(t - 0.5, "signal:full-wakeup"):
            raise BenchError("the Signal imitation did not light the inner screen: not the situation of 12-29 09:29")
    c.card_up(t, within=1.0)
    c.card_reads(photo=(profile == "telegram"), img=c.last_cover)
    if any(a[0] == 0 and a[3] == APP for a in c.p.activities()):
        c.fail("something of ours is on the inner screen of the closed phone")
    t2 = c.p.now()
    c.cancel()
    # The test messenger's own moment the caller gave up (its ringing notification goes right after), not the Mac's
    # command and not `ended` (Signal's comes 0.5 s later, after its "Stopping" notification).
    if c.lines(t, lambda l: c.is_event(l, "decline") or c.is_event(l, "answer")):
        c.fail("the app pressed a button of a call nobody touched")
    gave_up = c.wait(lambda l: c.is_event(l, "caller_gave_up"), t2, 4, "the test messenger did not end the call", bench=True).t
    c.card_gone(gave_up, within=1.0)


@scenario("А1", profiles=("whatsapp", "viber"), needs=("locked",))
def ring_closed_card_photo(c, profile):
    """Closed, locked, the caller has a picture: the card shows it."""
    t = c.ring(avatar=True)
    c.card_up(t, within=1.0)
    c.card_reads(photo=True, img=c.last_cover)
    c.cancel()


@scenario("А3", "Г1", "Г2", profiles=MESSENGERS, needs=("locked",), only={"Г1": ("telegram", "signal", "signal_tc")})
def answer_on_card(c, profile):
    """Closed, locked: a swipe up on Answer answers the call in the app (not refused by it), the call is on the
    speaker, Telegram's and Signal's own call screen is on the cover; after the call Flip Calls lets the sound go."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.p.route_sampler(9.0)
    c.swipe("answer")
    on = answered(c, t2)
    speaker_from_start(c, on, " after answering on the closed phone")
    no_card_now(c)   # in the call: the app's own screen, never our card (the owner, О3)
    if profile in ("telegram", "signal", "signal_tc") and not tc_screen_on(c, 1):
        c.fail("the app's own call screen is not on the cover after answering")
    c.cancel()
    c.fc_event("ended", t2, timeout=6)
    released(c)


@scenario("А4", profiles=MESSENGERS, needs=("locked",))
def decline_on_card(c, profile):
    """Closed, locked: a swipe up on Decline declines it in the app; nothing answered."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.swipe("decline")
    c.fc_event("decline", t2, timeout=4)
    c.no_fc_event("answer", t2, 1.0)
    c.card_gone(t2, within=1.5)


@scenario("А5", profiles=("telegram", "whatsapp"), needs=("locked",))
def tap_is_nothing(c, profile):
    """Closed, locked: a tap (not a swipe) on Answer and on Decline does nothing (a pocket)."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.p.sh("input -d 1 tap 777 737; sleep 0.4; input -d 1 tap 302 737; sleep 0.4; input -d 1 swipe 777 737 777 700 120")
    c.no_fc_event("answer", t2, 2.0)
    c.no_fc_event("decline", t2, 0.1)
    c.cancel()


@scenario("А14", profiles=("whatsapp", "viber"), needs=("locked",))
def blink_keeps_card(c, profile):
    """Closed: the call's notification is withdrawn and posted again 0.4 s later: the card stays on top, not re-opened."""
    t = c.ring()
    c.card_up(t, within=1.0)
    before = c.p.card_above()
    t2 = c.p.now()
    c.p.tc("blink")
    c.setup_event("blink", t2, timeout=3)
    time.sleep(2.0)
    ev = c.p.log(t2, "events")
    again = [l for l in ev if l.tag in ("wm_on_resume_called", "wm_on_destroy_called") and CARD in l.msg]
    # The card drawn above other apps' windows ("display over other apps"): a window that comes over the card's own
    # screen comes up under it, and the user sees the card throughout - if that window was there before and after the
    # blink, on the cover, and Android never hid it in between (the app says so, and moves the card into its own screen).
    after = c.p.card_above()
    fc = [l.msg for l in c.p.log(t, "main") if l.tag == "FlipCalls"]
    above = (before is not None and after is not None and before["display"] == after["display"] == 1 and
             before["visible"] and after["visible"] and after["on_screen"] and
             any("card drawn above other apps" in m for m in fc) and
             not any("card above other apps not shown by the system" in m for m in fc))
    if again:
        # How long another window was over it: from the card's pause to its being on top again
        off = next((l.t for l in ev if l.tag == "wm_on_paused_called" and CARD in l.msg), None)
        back = next((l.t for l in again if l.tag == "wm_on_resume_called" and (off is None or l.t > off)), None)
        took = f"; covered {back - off:.2f} s" if off and back else ""
        if above and not any(l.tag == "wm_on_destroy_called" for l in again):
            c.note(f"the messenger's screen came up under the card above other apps (its own screen{took or ' covered'})")
        else:
            c.fail(f"the card was closed or opened again by the blink ({again[0].tag} at +{again[0].t - t2:.2f} s{took}"
                   f"{'' if above else '; not drawn above other apps'})")
    elif above:
        c.note("drawn above other apps")
    acts = c.p.activities()
    if not any(a[2] == CARD and a[1] and a[0] == 1 for a in acts):
        top = next((a for a in acts if a[0] == 1 and a[1]), None)
        c.fail(f"the card is not on top of the cover after the blink (on top: {top[2] if top and top[3].startswith(APP) else 'another app'})")
    c.cancel()


@scenario("А25", profiles=("telegram", "whatsapp"), needs=("locked",))
def back_keeps_card(c, profile):
    """Closed, locked: a back gesture from either edge of the cover, and the back key, while it rings: the card stays
    (12-31 08:45, a real call: picking the phone up, a thumb on the cover's edge made a back gesture, which closed the
    card; the call rang on behind the lock screen). Android's own call screen does nothing on back while a call rings."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.p.sh("input -d 1 swipe 2 636 420 636 160; sleep 0.6; input -d 1 swipe 1077 636 660 636 160; sleep 0.6; "
           "input -d 1 keyevent KEYCODE_BACK")
    time.sleep(1.5)
    ev = c.p.log(t2, "events")
    left = [l for l in ev if l.tag in ("wm_finish_activity", "wm_on_destroy_called") and CARD in l.msg]
    if left:
        c.fail(f"back closed the card ({left[0].tag} at +{left[0].t - t2:.2f} s)")
    acts = c.p.activities()
    if not any(a[2] == CARD and a[1] and a[0] == 1 for a in acts):
        top = next((a for a in acts if a[0] == 1 and a[1]), None)
        c.fail(f"the card is not on top of the cover after back (on top: {top[2] if top and top[3].startswith(APP) else 'another app'})")
    bright, colours = c.p.stats(c.p.screen(1))
    if bright < 25 or colours < 4:
        c.fail(f"the cover shows no card after back (brightness {bright:.0f}, {colours} colours)")
    c.no_fc_event("answer", t2, 0.1)
    c.no_fc_event("decline", t2, 0.1)
    c.note("back gestures and the back key left the card as it was")
    c.cancel()


@scenario("А21", profiles=("whatsapp",), needs=("locked",))
def other_account_no_answer(c, profile):
    """Closed: WhatsApp rings for the account not in use: the card offers no Answer, and a swipe there neither answers
    nor declines (it must be opened)."""
    t = c.ring(otheraccount=True)
    c.card_up(t, within=1.0)
    texts = [w[4] for w in c.p.read_screen(c.last_cover)]
    if any(x in ("Přijmout", "Answer", "Принять") for x in texts):
        c.fail("the card offers Answer for the other account's call")
    # The matrix: no Answer, "open the phone" in its place. The account line under the name is the app's own wording
    # ("Hovor na účet <number>" when the notification names the account, else "Hovor na jiný účet").
    if not any(x in ("Otevřete telefon", "Open the phone", "Откройте телефон") for x in texts):
        c.fail("the card does not say to open the phone")
    if not any(x.startswith(p) for x in texts for p in ("Hovor na", "Call to", "Звонок на")):
        c.fail("the card does not say which account the call is for")
    t2 = c.p.now()
    c.swipe("answer")
    c.no_fc_event("answer", t2, 2.5)
    c.no_fc_event("decline", t2, 0.1)
    c.no_fc_event("switch_account", t2, 0.1)
    c.cancel()


# --- the flip moves while it rings ----------------------------------------------------------------------------------
@scenario("А7", profiles=MESSENGERS, needs=("locked",))
def open_answers(c, profile):
    """Closed, it rings; opened: the call is answered (not refused by the app), and nothing of ours is on the open
    phone."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.move(0, 180, ms=800)
    answered(c, t2)
    time.sleep(1.5)
    if any(a[2] == CARD for a in c.p.activities()):
        c.fail("our card is still there on the open phone")
    c.cancel()


@scenario("А9", profiles=("telegram", "signal"), needs=("locked",))
def half_open_and_back(c, profile):
    """Closed, it rings; opened half-way and closed again: nothing pressed, and the card is back on the cover."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.flip("half")
    time.sleep(1.0)
    t3 = c.p.now()
    c.flip("closed")
    c.no_fc_event("answer", t2, 2.0)
    c.no_fc_event("decline", t2, 0.1)
    c.card_up(t3, within=1.5)
    c.cancel()


@scenario("А8", profiles=("telegram", "whatsapp"), needs=("locked",))
def half_open_stays(c, profile):
    """Closed, it rings; opened to half and left: nothing of ours (as open), nothing pressed, and the inner screen
    shows who calls (the app's notification or its call screen)."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.flip("half")
    c.no_fc_event("answer", t2, 3.0)
    c.no_fc_event("decline", t2, 0.1)
    no_card_now(c)
    if c.p.displays().get(0) != "ON":
        c.fail("the inner screen is not on, half open")
    img = c.p.screen(0)
    texts = [w[4] for w in c.p.read_screen(img)]
    label = LABEL[profile]
    # The app's call screen, or its notification on the lock screen: the caller's name, or — when the owner's lock
    # screen hides notification content — the messenger's name with the call.
    if tc_screen_on(c, 0):
        c.note("inner: the app's call screen")
    elif any("Test Caller" in x for x in texts):
        c.note("inner: the caller's name")
    elif any("Test messenger" in x for x in texts):
        # The lock screen names the posting package; the real messenger's other notifications do not count.
        c.note("inner: the app's notification (content hidden by the lock screen)")
    else:
        c.fail(f"the inner screen does not show the call ({len(texts)} texts, none is the caller or the app)")
    channel_shown(c)
    c.cancel()


@scenario("Б6", profiles=("telegram", "whatsapp"), needs=("locked",))
def standing_half_open_as_open(c, profile):
    """It stands half open (it was closed; the inner screen lit, as А8): as open — nothing of ours on any screen,
    nothing pressed, the app's call visible (matrix Б6, "see А8"). Motorola's TENT posture (the cover lit, the inner
    screen off) is not this row: there the app shows its card on the cover by design ("what is lit counts")."""
    c.flip("half", 100.0)
    t = c.ring()
    c.no_card(t, 3.0)
    c.no_fc_event("answer", t, 0.1)
    c.no_fc_event("decline", t, 0.1)
    channel_shown(c)
    c.cancel()


def channel_shown(c):
    """The ringing call's channel is on the lock screen again (Flip Calls hides it only while closed)."""
    ringing = {ch for pkg, _, ch, _ in c.p.notifications({TC})}
    vis = c.p.channel_visibility(TC)
    if not ringing or not (ringing & set(vis)):
        raise BenchError(f"could not find the ringing notification's channel (notifications {sorted(ringing)}, channels {len(vis)})")
    hidden = [ch for ch, v in vis.items() if v == -1 and ch in ringing]
    if hidden:
        c.fail(f"the app's call channel is still hidden from the lock screen: {hidden}")


# --- open ------------------------------------------------------------------------------------------------------------
@scenario("Б1", profiles=MESSENGERS)
def open_rings_nothing(c, profile):
    """Open: it rings; Flip Calls shows nothing, posts nothing and presses nothing; the app's call notification is
    on the lock screen again (its channel no longer hidden)."""
    c.flip("open")
    t = c.ring()
    c.no_card(t, 3.0)
    c.no_fc_event("answer", t, 0.1)
    c.no_fc_event("decline", t, 0.1)
    if c.p.notifications({APP}):
        c.fail("Flip Calls posted a notification of its own on the open phone")
    ringing = {ch for pkg, _, ch, _ in c.p.notifications({TC})}
    vis = c.p.channel_visibility(TC)
    if not ringing or not (ringing & set(vis)):
        raise BenchError(f"could not find the ringing notification's channel (notifications {sorted(ringing)}, channels {len(vis)})")
    hidden = [ch for ch, v in vis.items() if v == -1 and ch in ringing]
    if hidden:
        c.fail(f"the app's call channel is still hidden from the lock screen on the open phone: {hidden}")
    c.cancel()


@scenario("Б2", profiles=MESSENGERS)
def open_ringing_closed_declines(c, profile):
    """Open, it rings; closed: declined."""
    c.flip("open")
    t = c.ring()
    time.sleep(1.5)
    t2 = c.p.now()
    c.flip("closed")
    c.fc_event("decline", t2, timeout=4)
    c.no_fc_event("answer", t, 0.1)


@scenario("Б4", profiles=MESSENGERS)
def open_caller_gives_up(c, profile):
    """Open, it rings, the caller gives up: nothing of ours left anywhere."""
    c.flip("open")
    c.ring()
    time.sleep(1.5)
    c.cancel()
    time.sleep(2.0)
    nothing_of_ours_left(c)


# --- a call in progress ----------------------------------------------------------------------------------------------
@scenario("В1", profiles=MESSENGERS)
def close_at_ear_ends(c, profile):
    """Open, answered in the app, on the earpiece; closed: the call is ended."""
    c.flip("open")
    t = c.ring()
    c.p.tc("answered")
    c.in_call(t)
    time.sleep(1.0)
    r = c.p.audio_route()
    if r["device"] != "earpiece":
        if c.p.uid(APP) in r["clients"]:
            c.fail("Flip Calls put the call on the open phone on the speaker")
        raise BenchError(f"the call is not at the ear before closing (device {r['device']})")
    t2 = c.move(180, 0, ms=800)
    c.flipped = False
    ended_by_us(c, t2)


@scenario("В2", profiles=("telegram", "whatsapp"))
def close_on_speaker_keeps(c, profile):
    """Open, answered, on the speaker; closed: the call goes on."""
    c.flip("open")
    t = c.ring(speaker=True)
    c.p.tc("answered")
    c.in_call(t)
    end = time.time() + 4
    while c.p.audio_route()["device"] != "speaker":
        if time.time() > end:
            raise BenchError("the test messenger could not put its call on the speaker (Android may refuse it in the background)")
        time.sleep(0.5)
    time.sleep(2.0)   # on the speaker a while before closing: a switch within 0.8 s of the closing is Motorola's own
    t2 = c.p.now()
    c.flip("closed")
    c.no_fc_event("hangup", t2, 4.0)
    c.no_fc_event("decline", t2, 0.1)
    c.cancel()


@scenario("Г3", "Г4", profiles=("telegram", "signal_tc", "whatsapp"), needs=("locked",))
def answered_closed_then_open_close(c, profile):
    """Answered on the card (closed); opened: the call goes on, at the ear; closed again: ended."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.swipe("answer")
    answered(c, t2)
    time.sleep(2.5)
    t3 = c.move(0, 180, ms=800)
    c.no_fc_event("hangup", t3, 3.0)
    c.no_fc_event("decline", t3, 0.1)
    route(c, "earpiece", within=3.0, why=" after opening")
    t4 = c.move(180, 0, ms=800)
    c.flipped = False
    ended_by_us(c, t4)
    released(c)


@scenario("Г6", profiles=("telegram", "signal_tc", "whatsapp"), needs=("locked",))
def answered_closed_caller_ends(c, profile):
    """Answered on the card (closed); the other side ends: nothing of ours is left, the sound is let go."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.swipe("answer")
    answered(c, t2)
    time.sleep(3.0)
    c.cancel()
    c.fc_event("ended", t2, timeout=6)
    time.sleep(2.0)
    nothing_of_ours_left(c)
    released(c)


# --- closed and unlocked (the owner touches the fingerprint sensor: a guided run) -----------------------------------
@scenario("А2", profiles=MESSENGERS, needs=("unlocked",))
def ring_closed_unlocked_card(c, profile):
    """Closed, unlocked by the fingerprint: as А1, and no banner of the app over the card (the cover reads only the card)."""
    t = c.ring()
    c.card_up(t, within=1.0)
    time.sleep(1.0)   # a heads-up banner comes a moment after the post
    c.card_reads(photo=(profile == "telegram"))
    c.cancel()


# --- calls one after another, without the bench's reset between them -----------------------------------------------
@scenario("А1", "А4", profiles=("telegram", "whatsapp"), needs=("locked",))
def declined_then_next_call(c, profile):
    """Closed: a call declined on the card, the next one rings right after (the same app): its card comes and reads right."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.swipe("decline")
    c.fc_event("decline", t2, timeout=4)
    c.fc_event("ended", t2, timeout=4)
    time.sleep(1.0)
    t3 = c.ring(name="Second Caller")
    c.card_up(t3, within=1.0)
    c.card_reads(name="Second Caller", photo=(profile == "telegram"), img=c.last_cover)
    c.cancel()


@scenario("А1", "Г6", profiles=("telegram", "signal_tc"), needs=("locked",))
def answered_then_next_call(c, profile):
    """Closed: a call answered on the card and ended by the other side; the next call right after gets its card."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.swipe("answer")
    answered(c, t2)
    time.sleep(2.0)
    c.cancel()
    c.fc_event("ended", t2, timeout=6)
    time.sleep(1.5)
    t3 = c.ring(name="Second Caller")
    c.card_up(t3, within=1.5)
    c.card_reads(name="Second Caller", photo=(profile == "telegram"), img=c.last_cover)
    c.cancel()


# --- the caller or another device ends it -----------------------------------------------------------------------------
@scenario("А12", profiles=("telegram",), needs=("locked",))
def long_ring_then_gives_up(c, profile):
    """Closed, it rings 36 s (Android freezes an app it thinks idle after 30 s: Telegram rings from such a process);
    the call then ends inside the app by its own timer (as when it learns the call was taken elsewhere or given
    up), which a frozen app cannot run — no broadcast from the bench, which would thaw it: the end comes on time
    and the card is gone within 1 s of it."""
    t = c.ring(endafter=36)   # seconds (getInt)
    c.card_up(t, within=1.0)
    ln = c.wait(lambda l: c.is_event(l, "app_ended") or c.is_event(l, "caller_gave_up"), t, 45,
                "the call's end never came: the app was frozen")
    if ln.t - t > 38.0:
        c.fail(f"the call's end came {ln.t - t:.1f} s after the ring, not 36 s: the app was frozen meanwhile")
    c.card_gone(ln.t, within=1.0)


@scenario("А13", profiles=MESSENGERS, needs=("locked",))
def ended_in_app_card_goes(c, profile):
    """Closed, it rings; the call ends inside the app without anyone touching the phone (answered on another device:
    the app takes its ringing notification away, no missed call): the card is gone within 1 s."""
    # 7 s: the card check itself (settle, window list, picture) takes up to 4 s; at 4 s the call ended while it looked
    t = c.ring(endafter=7)
    c.card_up(t, within=1.0)
    ln = c.wait(lambda l: c.is_event(l, "app_ended"), t, 8, "the test messenger did not end the call itself", bench=True)
    c.no_fc_event("decline", t, 0.1)
    c.card_gone(ln.t, within=1.0)


@scenario("А12", "П-env")
def env_keep_awake_target(c):
    """The service Flip Calls binds to keep Telegram awake while it rings exists in the installed Telegram (the app's
    environment check): a renamed or wrong class would let real Telegram freeze and its card hang (12-22)."""
    t = c.p.now()
    c.p.app(do="envcheck")
    ln = c.wait(lambda l: l.tag == "FlipCalls" and "envcheck" in l.msg and "keep_awake" in l.msg and "org.telegram.messenger" in l.msg,
                t, 8, "the environment check gave no keep-awake line for Telegram (old build, or Telegram not installed)", bench=True)
    if "resolves=true" not in ln.msg.replace(" ", "").replace('"resolves":true', "resolves=true"):
        c.fail("the keep-awake service Flip Calls would bind does not exist in the installed Telegram")
    c.note("Telegram's keep-awake service resolves")


# --- the flip moves as the call comes --------------------------------------------------------------------------------
@scenario("А10", profiles=("telegram", "whatsapp"), needs=("locked",))
def call_while_closing(c, profile):
    """Being closed from open: the call comes as the flip passes 100°, it is shut 0.3 s later. Nobody saw that call:
    it is not declined (and not answered); its card is on the cover."""
    c.p.tc("sysstr", name="ok")   # wakes the test messenger (it only logs), so the ring is not a cold start
    c.flip("open")
    time.sleep(1.2)   # it stood open (longer than the hinge's still time)
    # A slow closing (1.2 s), the ring sent as it starts to move: the broadcast and the post take ~0.5 s (12-29 20:30).
    t = c.move(180, 0, ms=1200, ring_at=150.0, profile=profile)
    c.flipped = False
    ring = c.wait(lambda l: c.is_event(l, "ring"), t, 4, "the test messenger did not ring", bench=True).t
    posted = [l for l in c.p.log(t, "events") if l.tag == "notification_enqueue" and f",{TC}," in l.msg]
    at = posted[0].t if posted else ring
    if at > c.last_move["closed_at"] - 0.1:
        raise BenchError(f"the call came {at - c.last_move['closed_at']:+.2f} s from the closing: not while it moved")
    c.note(f"the call came {c.last_move['closed_at'] - at:.2f} s before it shut")
    c.no_fc_event("decline", t, 2.5)
    c.no_fc_event("answer", t, 0.1)
    c.card_up(t, within=2.0)
    c.cancel()


# --- Do Not Disturb, switched on by the bench for the scenario and back off -----------------------------------------
@scenario("А18", profiles=("telegram", "whatsapp"), needs=("locked", "set_dnd"))
def dnd_silenced_call(c, profile):
    """"Do not disturb" (priority only) silences this caller: no card, no screen lit for it, and opening the flip
    neither answers nor declines it."""
    was = c.p.zen()
    c.p.sh("cmd notification set_dnd priority")
    try:
        time.sleep(1.5)
        if not c.p.zen():
            raise BenchError("Do Not Disturb did not come on")
        t = c.ring(who=f"dnd{int(time.time())}")   # never rang before: not a "repeat caller" DND lets through
        time.sleep(0.8)
        if c.p.intercepted(TC, c.ring_id) is not True:
            raise BenchError("Do Not Disturb did not hold this call back (the owner's priority rules let it through)")
        c.no_card(t, 3.2)
        woke = [l for l in c.p.log(t, "system") if l.tag == "PowerGroup" and "Waking up power group" in l.msg]
        if woke:
            c.fail(f"a screen was lit for a call Do Not Disturb silenced ({len(woke)} wake-ups, first at +{woke[0].t - t:.2f} s)")
        t2 = c.p.now()
        c.flip("open")
        c.no_fc_event("answer", t2, 3.0)
        c.no_fc_event("decline", t2, 0.1)
        c.cancel()
    finally:
        c.p.sh("cmd notification set_dnd off" if not was else "true")


# --- more of the matrix (12-29, review round 3: rows nothing proved) -------------------------------------------------
def at_ear_or_error(c, why):
    r = c.p.audio_route()
    if r["mode"] != 3 or r["device"] != "earpiece":
        if c.p.uid(APP) in r["clients"]:
            c.fail("Flip Calls moved the call's sound on the open phone")
        raise BenchError(f"the call is not at the ear {why} (mode {r['mode']}, device {r['device']})")


@scenario("А23", profiles=("telegram", "whatsapp"), needs=("locked",))
def video_call_card(c, profile):
    """Closed, locked, a video call rings: the card says "video call" (not "incoming call"), with both buttons."""
    t = c.ring(video=True)
    c.card_up(t, within=1.0)
    c.card_reads(photo=(profile == "telegram"), img=c.last_cover, video=True)
    c.cancel()


@scenario("В6", profiles=("telegram", "whatsapp"))
def video_at_ear_close_keeps(c, profile):
    """Open, a video call answered in the messenger, its sound at the ear; closed: the call is not ended (a video call
    is never ended by the closing)."""
    c.flip("open")
    t = c.ring(video=True)
    c.p.tc("answered")
    c.in_call(t)
    time.sleep(2.0)
    at_ear_or_error(c, "before closing")
    t2 = c.move(180, 0, ms=800)
    c.flipped = False
    c.no_fc_event("hangup", t2, 3.0)
    c.no_fc_event("decline", t2, 0.1)
    c.cancel()


@scenario("А15", profiles=("telegram", "whatsapp"), needs=("locked",))
def late_name_updates_card(c, profile):
    """Closed, locked: the call comes with one name and the app learns the real one a moment later: the same card
    shows the new name (not a second card, not the card closed and opened again)."""
    t = c.ring(name="Late Name")
    c.card_up(t, within=1.0)
    c.card_reads(name="Late Name", photo=(profile == "telegram"), img=c.last_cover)
    t2 = c.p.now()
    c.p.tc("rename", name="Test Caller")
    c.setup_event("rename", t2)
    time.sleep(1.5)
    gone = [l for l in c.p.log(t2, "events") if l.tag in ("wm_finish_activity", "wm_on_destroy_called") and CARD in l.msg]
    if gone:
        c.fail("the card was closed when the name changed, not updated in place")
    c.card_reads(photo=(profile == "telegram"))
    c.cancel()


def second_call_shown(c):
    """Which of two ringing calls the cover's card shows: 'first', 'second'; both or neither is a failure."""
    texts = [w[4] for w in c.p.read_screen(c.p.screen(1))]
    first = any("Test Caller" in x for x in texts)
    second = any("Second Caller" in x for x in texts)
    if first and second:
        c.fail("the card shows both callers")
    if not (first or second):
        c.fail("the card shows neither caller")
    return "second" if second else "first"


def end_second(c):
    c.p.sh(f"am broadcast -n {TC}/.Act -a decline2 >/dev/null")


@scenario("А16", profiles=("whatsapp", "viber"), needs=("locked",))
def two_ringing_answer_shown(c, profile):
    """Closed, locked, two calls ring at once (the same messenger; Telegram declines a second one itself): the card
    shows one of them, and Answer on the card answers that one and not the other."""
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.p.tc("ring2")
    c.wait(lambda l: l.tag == "FakeCaller" and l.msg.strip() == "ring2", t2, 5, "the second call did not ring", bench=True)
    try:
        time.sleep(1.5)
        shown = second_call_shown(c)
        c.note(f"the card shows the {shown} call")
        t3 = c.p.now()
        c.swipe("answer")
        if shown == "second":
            c.wait(lambda l: l.tag == "FakeCaller" and "SECOND ANSWER" in l.msg, t3, 5, "the shown (second) call was not answered")
            c.no_fc_event("answer", t3, 0.5)
        else:
            c.fc_event("answer", t3, timeout=5)
            if c.lines(t3, lambda l: l.tag == "FakeCaller" and "SECOND ANSWER" in l.msg):
                c.fail("Answer on the card answered the other call as well")
    finally:
        end_second(c)
        c.cancel()


@scenario("А17", profiles=("whatsapp",), needs=("locked",))
def ghost_then_new_call(c, profile):
    """Closed, locked: a call's notification stays long after the call (the messenger froze; older than 150 s) and a
    new call rings: the card is the new call's, and opening answers the new one, never the ghost. Takes 3 minutes."""
    t = c.ring()
    c.card_up(t, within=1.0)
    time.sleep(155.0)   # RING_MAX_MS 150 s: from here it is a ghost
    t2 = c.p.now()
    c.p.tc("ring2")
    c.wait(lambda l: l.tag == "FakeCaller" and l.msg.strip() == "ring2", t2, 5, "the new call did not ring", bench=True)
    try:
        c.card_up(t2 - 0.5, within=1.5) if not any(a[2] == CARD and a[1] for a in c.p.activities()) else time.sleep(1.5)
        if second_call_shown(c) != "second":
            c.fail("the card shows the ghost, not the new call")
        t3 = c.move(0, 180, ms=800)
        c.wait(lambda l: l.tag == "FakeCaller" and "SECOND ANSWER" in l.msg, t3, 5, "opening did not answer the new call")
        c.no_fc_event("answer", t3, 0.5)
    finally:
        end_second(c)
        c.cancel()


@scenario("Б3", profiles=MESSENGERS)
def open_answered_by_hand(c, profile):
    """Open, the call answered in the messenger by hand: nothing of ours — no card, no notification, the sound not
    touched — and after the call nothing held."""
    c.flip("open")
    t = c.ring()
    c.p.tc("answered")
    c.in_call(t)
    time.sleep(2.0)
    nothing_of_ours_left(c)
    r = c.p.audio_route()
    if c.p.uid(APP) in r["clients"] or (r["mode"] and r["owner"] == c.p.uid(APP)):
        c.fail("Flip Calls took the call's sound on the open phone")
    c.cancel()
    released(c)


@scenario("В7", profiles=("telegram", "whatsapp"))
def in_call_half_open_and_back(c, profile):
    """Open, in a call at the ear; half closed (to 90°) and opened again: nothing — the call goes on, at the ear."""
    c.flip("open")
    t = c.ring()
    c.p.tc("answered")
    c.in_call(t)
    time.sleep(2.0)
    at_ear_or_error(c, "before the movement")
    t2 = c.move(180, 90, ms=500)
    time.sleep(1.5)
    c.move(90, 180, ms=500)
    c.no_fc_event("hangup", t2, 2.0)
    c.no_fc_event("decline", t2, 0.1)
    route(c, "earpiece", within=2.0, why=" after the movement")
    c.cancel()


@scenario("В10")
def dialing_closed_cancels(c):
    """Open, the messenger is dialling out (its call in progress, at the ear); closed: the call is ended, as Motorola
    ends a regular call on closing."""
    c.flip("open")
    t = c.p.now()
    c.p.tc("dial")
    c.wait(lambda l: l.tag == "FakeCaller" and l.msg.strip() == "dialing", t, 5, "the test messenger did not dial", bench=True)
    time.sleep(2.0)
    t2 = c.move(180, 0, ms=800)
    c.flipped = False
    c.wait(lambda l: l.tag == "FakeCaller" and "HANGUP" in l.msg, t2, 4, "closing did not end the outgoing call")
    c.cancel()


@scenario("И2", "А22", needs=("locked",))
def line_closed_card_answers(c):
    """Closed, locked, a regular call (the bench's test line through the real Phone app): our card and no window of
    the Phone app over it; Answer on the card answers it through Android, then the Phone app's own call screen is on
    the cover."""
    t = line_ring(c)
    try:
        c.card_up(t, within=1.5)
        time.sleep(1.0)
        dialer = c.p.sh("telecom get-default-dialer").strip()
        top = [a for a in c.p.activities() if a[0] == 1 and a[1]]
        if any(a[3] == dialer for a in top) and not any(a[2] == CARD for a in top):
            c.fail("the Phone app's window is on the cover instead of the card")
        t2 = c.p.now()
        c.swipe("answer")
        c.wait(lambda l: l.tag == "FakeCaller" and "line: ANSWER" in l.msg, t2, 6, "the card did not answer the regular call")
        time.sleep(2.0)
        no_card_now(c)
        if not any(a[0] == 1 and a[1] and a[3] == dialer for a in c.p.activities()):
            c.fail("after answering, the Phone app's call screen is not on the cover")
    finally:
        c.p.tc("tel_cancel")
        time.sleep(1.5)


# --- in the car: Android Auto projecting to the car emulator (run with --car) ---------------------------------------
def line_ring(c):
    """The bench's test line (a regular call through the real Phone app, like a SIM call): rings; returns phone time."""
    c.p.tc("tel_register")
    c.p.sh("telecom set-phone-account-enabled eu.coredo.flipcalls.testcaller/.TestLine flipcheck 0")
    time.sleep(1.0)

    def ring_once():
        t = c.p.now()
        c.p.tc("tel_ring")
        end = time.time() + 8
        while time.time() < end:
            if any(s == "RINGING" for _, s in c.p.telecom_calls()):
                return t
            time.sleep(0.5)
        raise BenchError("the test line did not ring")

    if c.p.zen():
        # The owner's night mode lets a number through that rang within 15 minutes (repeat callers; Telecom asks
        # Do Not Disturb with the caller's number): one ring first, so the scenario's call is let through (12-29 22:14:
        # without it the regular call was rightly kept quiet, and the scenario judged nothing).
        ring_once()
        time.sleep(1.0)
        c.p.tc("tel_cancel")
        time.sleep(2.0)
    t = ring_once()
    time.sleep(1.0)
    if c.lines(t, lambda l: l.tag == "FlipCalls" and "kept quiet by Do Not Disturb" in l.msg):
        raise BenchError("Do Not Disturb held the regular call back (not let through as a repeat caller)")
    return t


@scenario("И11", "А1", profiles=MESSENGERS, needs=("car", "locked"), only={"И11": ("telegram", "whatsapp")})
def car_ring_closed_card(c, profile):
    """In the car (Android Auto projecting), closed and locked, a messenger rings: the card is on the cover, not on the
    car's display (О31, 12-29 15:27: started on display 180, refused, logged as shown), and leaves with the call.
    О31 happened with the cover asleep and the car's screen lit; the cover's state at the ring is noted."""
    car = c.car.car_display()
    d = c.p.displays()
    if car is None or d.get(car) != "ON":
        raise BenchError(f"the car's screen is not lit on the phone (display {car}: {d.get(car)}): not the situation of О31")
    c.note(f"cover at the ring: {d.get(1)}, car display {car}: {d.get(car)}")
    t = c.ring()
    c.card_up(t, within=1.0)
    t2 = c.p.now()
    c.cancel()
    c.fc_event("ended", t2, timeout=5)
    c.card_gone(t2, within=1.5)


def no_call_of_ours(c, when):
    ours = c.p.telecom_calls_of(APP)
    if ours:
        c.fail(f"must not: Telecom has a call of Flip Calls {when} (state {ours[0]})")


def messenger_ring_then_line(c):
    """A messenger rings on the closed phone: Flip Calls puts no call into Telecom, so the regular call that comes while
    it still rings gets Telecom's ringer. With a call of Flip Calls ringing there, the second got no NEW_RINGING_CALL and
    rang silently (the owner's phone, 12-30 00:03)."""
    def new_ringing_call(l):
        return l.tag == "Telecom" and "CallAudioModeStateMachine: Message received: NEW_RINGING_CALL" in l.msg

    t = c.ring()
    c.card_up(t, within=1.5)   # Flip Calls has taken the ring up: a call of its own would be added from here on
    for _ in range(3):         # the old one was added again about every 1.3 s when Telecom would not take it
        time.sleep(1.0)
        no_call_of_ours(c, "while the messenger rings")
    if c.lines(t, new_ringing_call):
        c.fail("must not: Telecom took a ringing call while only the messenger rang")
    if not c.p.notifications({TC}):
        raise BenchError("the messenger's call no longer rings: the regular call would not come on top of it")
    t2 = line_ring(c)
    c.wait(new_ringing_call, t2, 5, "the regular call got no ringer from Telecom (no NEW_RINGING_CALL)")
    no_call_of_ours(c, "while the regular call rings")


@scenario("Д5", profiles=("telegram", "whatsapp"), needs=("car", "locked"))
def car_messenger_ring_leaves_line_ringing(c, profile):
    """In the car (Android Auto projecting), closed: a ringing messenger adds no call to Telecom, and the regular call
    that comes meanwhile rings."""
    messenger_ring_then_line(c)


@scenario("Д5", profiles=("telegram", "whatsapp"), needs=("locked",))
def messenger_ring_leaves_line_ringing(c, profile):
    """Closed, no car emulator (Bluetooth headphones are the same case): a ringing messenger adds no call to Telecom, and
    the regular call that comes meanwhile rings."""
    messenger_ring_then_line(c)


@scenario("Д10", needs=("car", "locked"))
def car_wheel_answers_line(c):
    """In the car, closed: the wheel's call key answers a regular call (the test line through the Phone app)."""
    line_ring(c)
    time.sleep(2.5)
    t2 = c.p.now()
    c.car.answer_key()
    c.wait(lambda l: l.tag == "FakeCaller" and "line: ANSWER" in l.msg, t2, 8, "the regular call was not answered")


@scenario("Д9", needs=("car", "locked"))
def car_screen_answers_line(c):
    """In the car, closed: Answer on the car's screen answers a regular call (12-28: the start of the Phone app's
    call screen on the closed inner display was dropped, result 102)."""
    line_ring(c)
    time.sleep(2.5)
    t2 = c.p.now()
    c.car.cmd("tap 207 152")   # Answer of the call pop-up on the emulator's 800×480 screen (flipcheck-car.sh)
    c.wait(lambda l: l.tag == "FakeCaller" and "line: ANSWER" in l.msg, t2, 8, "the regular call was not answered")


@scenario("В5", profiles=("telegram", "whatsapp"), needs=("car",))
def car_closed_in_call_keeps(c, profile):
    """In the car (Android Auto projecting), open, answered; closed: the call goes on (the car has the sound)."""
    c.flip("open")
    t = c.ring()
    c.p.tc("answered")
    c.in_call(t)
    time.sleep(1.0)
    t2 = c.p.now()
    c.flip("closed")
    c.no_fc_event("hangup", t2, 4.0)
    c.no_fc_event("decline", t2, 0.1)
    c.cancel()
