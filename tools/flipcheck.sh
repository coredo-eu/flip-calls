#!/bin/bash
# End-to-end check of Flip Calls on the phone: the test messenger (testcaller) posts real call notifications,
# the flip is driven through Flip Calls' own code path (TestReceiver), and the log must show the right button
# pressed. Usage: tools/flipcheck.sh <adb-serial> [scenario…]. Shots of the cover go to $SHOTS (optional).
# The app writes every journal line to logcat in English (tag FlipCalls) whatever language the app is set to, so the
# patterns below do not depend on the phone owner's per-app locale.
D="$1"; shift
A="adb -s $D"
SHOTS="${SHOTS:-}"
COVER_ID=$($A shell dumpsys SurfaceFlinger --display-id 2>/dev/null | awk 'NR==2{print $2}')
pass=0; fail=0; failed=()

fc()  { $A shell "am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do $*" >/dev/null; }
lid() { $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle $1" >/dev/null; sleep 0.4; }
pref(){ $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --es pref $1 --ez value $2" >/dev/null; }
mark(){ M="FLIPCHECK-$1-$RANDOM"; $A shell log -t FlipCheck "$M"; }
since(){ $A logcat -d -v time -s FlipCalls:I FakeCaller:I FlipCheck:I AndroidRuntime:E | sed -n "/$M/,\$p"; }
# expect <regex> [seconds]: the log after the mark matches within the time
expect(){ local t=${2:-6}; for _ in $(seq 1 $((t*4))); do since | grep -qE "$1" && return 0; sleep 0.25; done; echo "    ✗ timed out waiting for: $1"; return 1; }
never(){ local m="NEVER-$RANDOM"; $A shell log -t FlipCheck "$m"; sleep ${2:-2}
  if $A logcat -d -v time -s FlipCalls:I FakeCaller:I FlipCheck:I | sed -n "/$m/,\$p" | grep -qE "$1"; then echo "    ✗ must not appear: $1"; since | grep -E "$1" | head -2 | sed 's/^/      /'; return 1; fi; }
shot(){ [ -z "$SHOTS" ] || $A exec-out screencap -p -d "$1" > "$SHOTS/$2.png"; }
nocard(){ sleep 1; if $A shell dumpsys notification | sed -n '/Notification List:/,/attention state:/p' | grep -q "eu.coredo.flipcalls|7001"; then echo "    ✗ the card is still there"; return 1; fi; }
reset(){ fc cancel; [ -n "$OPEN" ] && sim_off || lid 0; sleep 1.5; }
sim_off(){ $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez sensor true" >/dev/null; sleep 0.5; }
physically_open(){ $A shell dumpsys window | grep -m1 -q 'mDeviceState=OPEN\|mDeviceState=HALF'; }
run(){ local name="$1"; shift; echo "• $name"; mark "$name"; local pid0=$($A shell pidof eu.coredo.flipcalls)
  # Physically closed: the apps' call banners must stay off the cover's lock screen, simulated opening or not (12-17 13:54).
  if "$@" && [ "$($A shell pidof eu.coredo.flipcalls)" = "$pid0" ] && ! since | grep -qE "error:|FATAL" &&
     { [ -n "$OPEN" ] || ! since | grep -q "lock screen: restored" || { echo "    ✗ gave the calls back to the lock screen of the closed phone"; false; }; }; then echo "    ✓"; pass=$((pass+1))
  else echo "    ✗ FAILED"; since | grep -E "FlipCalls|FakeCaller|FATAL|Exception" | tail -12 | sed 's/^/      /'; fail=$((fail+1)); failed+=("$name"); fi
  reset; }

# ---- scenarios ------------------------------------------------------------------------------------------------
s_signal_like(){   # CallStyle, the same notification becomes the call
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && shot "$COVER_ID" signal_like_card &&
  lid 180 && expect "FakeCaller.*ANSWER \(button\)" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && expect "Test: call ended" && nocard; }
s_telegram_like(){ # CallStyle, the call gets a new notification; no ghost ringing call afterwards
  lid 0; fc ring --es style callstyle --ez newid true
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && expect "Test: call ended" && never "Test: incoming" 3 && nocard; }
s_whatsapp_plain(){ # old WhatsApp: plain notification, buttons by label
  lid 0; fc ring --es style plain
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && nocard; }
s_close_declines(){ # rings on the open phone, closing declines
  lid 180; fc ring --es style callstyle
  expect "Test: incoming" && lid 0 && expect "FakeCaller.*DECLINE" && nocard; }
s_open_fail_then_close(){ # opening does not answer (app ignores it), closing declines and stops the retries — Signal 13:35
  lid 0; fc ring --es style callstyle --ei fail 9
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER ignored" &&
  lid 0 && expect "FakeCaller.*DECLINE" && never "FakeCaller.*ANSWER" 4; }
s_no_ongoing(){ # answered, the app posts no "in progress" notification (Telegram 15:30): closing still ends the call
  lid 0; fc ring --es style callstyle --ez noongoing true; expect "Test: showed the caller card" && lid 180 &&
  expect "FakeCaller.*ANSWER" && sleep 1.5 && lid 0 && expect "FakeCaller.*DECLINE \\(in call\\)" 4; }
s_repost_after_answer(){ # the app reposts the answered call as "incoming" (WhatsApp 15:31): no card, no jumping
  lid 0; fc ring --es style callstyle --ez repost true; expect "Test: showed the caller card" && lid 180 &&
  expect "FakeCaller.*ANSWER" && never "on the inner screen|showed the caller card" 3 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_half_open(){ # a half-open flip during a call is no edge: neither ends the call; closing fully does
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 180 && expect "Test: in call" &&
  lid 90 && lid 180 && never "FakeCaller.*HANGUP" 2 && lid 90 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_wobble_answer(){ # opening that wobbles around 150° still answers once
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 155 && lid 148 && lid 160 &&
  expect "FakeCaller.*ANSWER" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_back_to_back(){ # a new call right after the previous one ended (same notification id, as WhatsApp): shown at once
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" &&
  lid 0 && expect "FakeCaller.*HANGUP" && fc ring --es style callstyle --es name Next && expect "Test: showed the caller card" 2 &&
  shot "$COVER_ID" back_to_back_card; }
s_retry(){ # first answer ignored: retried, then picked up
  lid 0; fc ring --es style callstyle --ei fail 1
  expect "Test: showed the caller card" && lid 180 && expect "pressing again" 8 && expect "FakeCaller.*ANSWER \(button\)" 8 &&
  expect "Test: in call" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_gives_back(){ # app never answers: card handed back on the open phone, no crash (13:58)
  lid 0; fc ring --es style callstyle --ei fail 9
  expect "Test: showed the caller card" && lid 180 && expect "never accepted" 12 &&
  lid 0 && expect "FakeCaller.*DECLINE"; }
s_answer_off(){ # answering on open switched off: opening answers nothing and leaves nothing of ours on the inner screen
  pref answer_on_open false; lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && lid 180 && never "FakeCaller.*ANSWER|on the inner screen" 2 && nocard &&
  lid 0 && expect "FakeCaller.*DECLINE"; local r=$?; pref answer_on_open true; return $r; }
# ---- physically OPEN phone (run with the phone open: these are the default there) -----------------------------
# Inner-display shots go to $SHOTS as o_*.png. "nothing of ours": no card logged, none in the notification list.
INNER=$($A shell dumpsys SurfaceFlinger --display-id 2>/dev/null | awk 'NR==1{print $2}')
mine(){ never "showed the caller card|on the inner screen|lock screen: hid" ${1:-3}; }
locked(){ $A shell dumpsys window | grep -q "mDreamingLockscreen=true\|isKeyguardShowing=true\|mShowingLockscreen=true"; }
lockit(){ $A shell input keyevent 223; sleep 1.5; $A shell input keyevent 224; sleep 1.5
  $A shell dumpsys window | grep -q "isKeyguardShowing=true\\|mShowingLockscreen=true\\|KeyguardShowing=true" || echo "    (the screen did not lock — checking on the unlocked phone)"; }   # sleep, wake: keyguard
o_ring_heads_up(){ # a call without a call screen of its own (Telegram, Signal): the app's notification, nothing of ours
  sim_off; fc ring --es style callstyle; expect "Test: incoming" && mine 3 && shot "$INNER" o_ring_heads_up && nocard; }
o_ring_own_screen(){ # unlocked phone in use, app with its own call screen: Android shows its pop-up, not the screen; nothing of ours
  sim_off; fc ring --es style callstyle --ez ownscreen true; expect "Test: incoming" && mine 3 &&
  shot "$INNER" o_ring_own_screen && nocard; }
o_locked_heads_up(){ # locked open phone, call without own screen: the app's (redacted) notification on the lock screen
  sim_off; lockit; fc ring --es style callstyle; expect "Test: incoming" && mine 3 && shot "$INNER" o_locked_heads_up && nocard; }
o_locked_own_screen(){ # locked open phone, own call screen over the lock screen; nothing of ours
  sim_off; lockit; fc ring --es style callstyle --ez ownscreen true; expect "own call screen shown" && mine 3 &&
  shot "$INNER" o_locked_own_screen && nocard; }
o_caller_hangs_up(){ # rings on the open phone, the caller gives up: nothing left behind
  sim_off; fc ring --es style callstyle --ez ownscreen true; expect "Test: incoming" && sleep 1 && fc cancel &&
  expect "Test: call ended" && mine 2 && nocard; }
o_answered_elsewhere(){ # answered in the app (by hand): nothing of ours during the call
  sim_off; fc ring --es style callstyle --ez ownscreen true; expect "Test: incoming" && fc answered &&
  expect "Test: in call" && mine 3 && shot "$INNER" o_in_call && nocard; }
o_repost(){ # answered, the app reposts it as "incoming" (WhatsApp): nothing of ours
  sim_off; fc ring --es style callstyle --ez repost true; expect "Test: incoming" && fc answered && mine 4 && nocard; }
o_close_declines(){ # (flip simulated) rings on the open phone, closing declines; still nothing shown on the lit inner screen
  lid 180; fc ring --es style callstyle; expect "Test: incoming" && lid 0 && expect "FakeCaller.*DECLINE" && mine 2 && nocard; }
o_close_hangs_up(){ # (flip simulated) answered on the open phone, closing ends it
  lid 180; fc ring --es style callstyle; expect "Test: incoming" && fc answered && expect "Test: in call" && sleep 2 &&
  lid 0 && expect "FakeCaller.*HANGUP" && mine 2 && nocard; }
o_simulated_closed(){ # a test says "closed" but the inner screen is lit: still no card of ours on it
  lid 0; fc ring --es style callstyle; expect "Test: incoming" && mine 4 && nocard; }
s_open_nothing(){ # (physically OPEN phone, real hinge) a call rings: nothing of ours, the app's notification untouched
  sim_off; fc ring --es style callstyle
  expect "FakeCaller.*ring|Test: incoming" && never "showed the caller card|lock screen: hid" 4 && nocard; local r=$?; fc cancel; return $r; }
s_speaker_call(){ # a call on the speaker from its start (video call): closing keeps it
  lid 0; fc ring --es style callstyle --ez speaker true
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" && sleep 3 &&
  lid 0 && expect "not hanging up" && never "FakeCaller.*HANGUP" 3 && fc cancel; }
s_blink(){ # the ringing notification is withdrawn and posted again: the cover screen stays, no reopening
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc blink && never "Test: showed the caller card" 3 &&
  lid 180 && expect "FakeCaller.*ANSWER" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_caller_hangs_up(){ # the caller gives up while the app's notification is hidden: our screen must go
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc cancel && expect "Test: call ended" 4 && nocard; }
s_answered_elsewhere(){ # answered on another device while hidden: the card goes, closing then hangs up only if opened
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc answered && expect "Test: in call" 4 && nocard &&
  lid 0 && never "FakeCaller.*HANGUP" 2; }
s_card_buttons(){ # tap Answer on the cover screen, then open and close: hung up
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && $A shell input -d 1 tap 789 728 &&
  expect "FakeCaller.*ANSWER" && expect "Test: in call" && lid 180 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_card_decline(){
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && $A shell input -d 1 tap 290 728 && expect "FakeCaller.*DECLINE" && nocard; }
s_two_calls(){ # a second call replaces the first; buttons act on the shown one
  lid 0; fc ring --es style callstyle --es name First; expect "Test: showed the caller card" &&
  fc ring --es style plain --es name Second && sleep 2 && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" && lid 0 && expect "FakeCaller.*HANGUP"; }

ALL="s_signal_like s_telegram_like s_whatsapp_plain s_close_declines s_open_fail_then_close s_retry s_gives_back s_answer_off s_caller_hangs_up s_answered_elsewhere s_card_buttons s_card_decline s_two_calls s_back_to_back s_no_ongoing s_repost_after_answer s_half_open s_wobble_answer s_speaker_call s_blink"
# The scenarios move a simulated flip; on a physically open phone they would put the cover screen on the inner one.
OPEN_ALL="s_open_nothing o_ring_heads_up o_ring_own_screen o_caller_hangs_up o_answered_elsewhere o_repost o_close_declines o_close_hangs_up o_simulated_closed o_locked_heads_up o_locked_own_screen"
if physically_open; then OPEN=1; set -- ${@:-$OPEN_ALL}
  for s in "$@"; do case " $OPEN_ALL " in *" $s "*) ;; *) echo "phone is open: $s is a closed-flip scenario, close the phone"; exit 2;; esac; done
else for s in "$@"; do case " $OPEN_ALL " in *" $s "*) echo "phone is closed: $s is for the open phone"; exit 2;; esac; done
fi
# Interrupted or not: the app goes back to the real hinge and test mode goes off.
trap '$A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on false --ez sensor true" >/dev/null 2>&1; fc cancel >/dev/null 2>&1' EXIT INT TERM
$A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true" >/dev/null
for p in answer_on_open hang_up_on_close caller_card keep_on_speaker; do pref $p true; done
reset
for s in ${@:-$ALL}; do run "$s" "$s"; done
$A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on false --ez sensor true" >/dev/null
fc cancel
echo; echo "result: $pass passed, $fail failed ${failed[*]}"
[ $fail = 0 ]
