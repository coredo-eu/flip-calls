#!/bin/bash
# End-to-end check of Flip Calls on the phone: the test messenger (testcaller) posts real call notifications,
# the flip is driven through Flip Calls' own code path (TestReceiver), and the log must show the right button
# pressed. Usage: tools/flipcheck.sh <adb-serial> [scenario…]. Shots of the cover go to $SHOTS (optional).
# The app writes every journal line to logcat in English (tag FlipCalls) whatever language the app is set to, so the
# patterns below do not depend on the phone owner's per-app locale.
D="$1"; shift
# Every adb call has a time limit: over Wi-Fi a dead connection made one wait from 00:25 until the phone came back at
# 08:36, and the run then went on by itself in the morning (12-24). A call that hits it fails, and the next check
# between scenarios stops the run (guard: the phone does not answer).
adbt(){ perl -e 'alarm shift; exec @ARGV' "${ADB_LIMIT:-90}" adb -s "$D" "$@"; }
A=adbt
alive(){ ADB_LIMIT=15 adbt get-state >/dev/null 2>&1; }
SHOTS="${SHOTS:-}"; [ -z "$SHOTS" ] || mkdir -p "$SHOTS"
# A large log, or a long scenario loses its own mark (after a reboot the phone keeps only 256 KiB: o_unfold_mic 12-21).
$A logcat -G 16M >/dev/null 2>&1
COVER_ID=$($A shell dumpsys SurfaceFlinger --display-id 2>/dev/null | awk 'NR==2{print $2}')
pass=0; fail=0; failed=()

fc()  { $A shell "am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do $*" >/dev/null; }
lid() { $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle $1" >/dev/null; sleep 0.4; }
pref(){ $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --es pref $1 --ez value $2" >/dev/null; }
# Log marks: unique (the Mac's clock in seconds and two random numbers) and closed by "-end", so one is never the start
# of an older one still in the log ("NEVER-208" matched "NEVER-20855" from 45 min before, 12-23 10:54: a false failure).
# Only letters, digits and "-": the marks are sed patterns.
newmark(){ echo "$1-$(date +%s)$RANDOM$RANDOM-end"; }
mark(){ M=$(newmark "FLIPCHECK-$1"); $A shell log -t FlipCheck "$M"; }
since(){ $A logcat -d -v time -s FlipCalls:I FakeCaller:I FlipCheck:I AndroidRuntime:E | sed -n "/$M/,\$p"; }
# expect <regex> [seconds]: the log after the mark matches within the time
# How often a pattern is in the scenario's log, and waiting until it is there more often (the mark stays, for the
# checks after the scenario).
cnt(){ since | grep -cE "$1"; }
# Waits count looks (t×4, as ever) and are bounded in real time too: over a dropping Wi-Fi each look can take up to the
# adb limit, and one scenario took 21 min (12-24 10:37–10:58).
more(){ local t=${3:-6} end=$((SECONDS + ${3:-6}*3 + 5)); for _ in $(seq 1 $((t*4))); do [ "$(cnt "$1")" -gt "$2" ] && return 0; [ $SECONDS -ge $end ] && break; sleep 0.25; done
  echo "    ✗ timed out waiting for it again: $1"; return 1; }
expect(){ local t=${2:-6} end=$((SECONDS + ${2:-6}*3 + 5)); for _ in $(seq 1 $((t*4))); do since | grep -qE "$1" && return 0; [ $SECONDS -ge $end ] && break; sleep 0.25; done; echo "    ✗ timed out waiting for: $1"; return 1; }
never(){ local m; m=$(newmark NEVER); $A shell log -t FlipCheck "$m"; sleep ${2:-2}
  if $A logcat -d -v time -s FlipCalls:I FakeCaller:I FlipCheck:I | sed -n "/$m/,\$p" | grep -qE "$1"; then echo "    ✗ must not appear: $1"; since | grep -E "$1" | head -2 | sed 's/^/      /'; return 1; fi; }
shot(){ [ -z "$SHOTS" ] || $A exec-out screencap -p -d "$1" > "$SHOTS/$2.png"; }
# The card's buttons act on a swipe up, not a tap (pockets, 2026-12-22). Their centres on the razr 60 ultra cover
# (1080×1272, cameras 495×349 bottom-right): Decline 302,737 and Answer 777,737.
swipe_answer(){ $A shell input -d 1 swipe 777 737 777 460 300; }
swipe_decline(){ $A shell input -d 1 swipe 302 737 302 460 300; }
ringer(){ $A shell settings get global mode_ringer | tr -d '\r'; }   # 2 normal, 1 vibrate, 0 silent
RINGER0=; ringer_back(){ [ -z "$RINGER0" ] || [ "$(ringer)" = "$RINGER0" ] ||
  $A shell cmd audio set-ringer-mode "$(echo "$RINGER0" | sed 's/2/NORMAL/;s/1/VIBRATE/;s/0/SILENT/')" >/dev/null 2>&1; }
tap_answer(){ $A shell input -d 1 tap 777 737; }
# The card goes 0.9 s after its call's notification (GONE_GRACE_MS: a notification may blink out and back), and its
# window leaves the task history after the closing animation: ~1.0–1.5 s in all (12-24 09:59:56.018 call ended, 57.024
# closing). Checked once after 1 s that raced it; now up to 4 s.
nocard(){ local i; for i in 1 2 3 4 5 6 7 8; do sleep 0.5
    $A shell dumpsys notification | sed -n '/Notification List:/,/attention state:/p' | grep -q "eu.coredo.flipcalls|7001" && continue
    # Our screen too (the call-in-progress screen has no notification of its own).
    our_screen_up && continue; return 0; done
  if $A shell dumpsys notification | sed -n '/Notification List:/,/attention state:/p' | grep -q "eu.coredo.flipcalls|7001"
  then echo "    ✗ the card is still there after 4 s"; else echo "    ✗ our screen is still up after 4 s"; fi; return 1; }
# A live screen of ours: one in a task's history ("Hist #n"). Android names closed ones elsewhere too — the input
# method's parent ("t-1 f", 12-22 23:10) and the cover's rotation history ("source=… CardActivity t4252", 12-23 10:01:
# twelve false failures) — which are no screens.
our_screen_up(){ $A shell dumpsys activity activities | grep -qE "Hist +#[0-9]+: ActivityRecord\{[^}]* eu\.coredo\.flipcalls/\.CardActivity t[0-9]+"; }
DIALER=com.google.android.dialer   # the default dialer (Telecom's incoming-call screen and notification)
# Calls of Telecom now (its "mCalls" list), not its history further down the dump: the history keeps lines like
# "STATE_TIMEOUT … state=RINGING" of calls long gone (12-24 08:40: a run stopped on "a real call" that was not one).
calls_now(){ $A shell dumpsys telecom | sed -n '/^  mCalls:/,/^  mCallAudioManager:/p' | grep -E 'state=(RINGING|DIALING|ANSWERED|ACTIVE|ON_HOLD|NEW|CONNECTING)'; }
# Between scenarios no call of the test line may be left: Telecom rejects a new incoming call while one still rings
# ("Exceeds maximum number of ringing calls", 12-24 08:38:21: a failed scenario had left its call ringing).
reset(){ fc cancel; fc tel_cancel; local i; for i in 1 2 3 4 5 6; do calls_now | grep -q 'testcaller.TestLine' || break; sleep 1; done
  [ -n "$OPEN" ] && sim_off || lid 0; sleep 1.5; lit_for "$NEXT"; }
# Closed and unlocked: the cover's timeout of a few seconds would lock the phone before the next scenario (12-24 13:53,
# the unlocked ones skipped). The test messenger holds it lit up to 30 s, let go at the next call. Only before a
# scenario for the unlocked phone: held for any, an unlock by the owner in the middle of a run (12-24 14:56:49) kept the
# phone unlocked to the end, and the scenarios for the locked phone ran on an unlocked one.
UNLOCKED_SC="s_unlocked_single s_next_call_same_key s_dialer_like_unlocked s_dialer_like_then_locked s_line_unlocked s_line_unlocked_then_locked"
lit_for(){ case " $UNLOCKED_SC " in *" $1 "*) [ -z "$OPEN" ] && ! keyguard_on && fc lit --ez on true;; esac; return 0; }
sim_off(){ $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez sensor true" >/dev/null; sleep 0.5; }
# Physically open: the hinge's own (base) state of Android's device state service, CLOSED_HALL when closed. Not the
# window manager's copy (FoldController mDeviceState of the first display): read during a call on the test line it
# once said open with the phone closed on the table (12-23 23:45:27, no fold event in the log). No answer: not open.
physically_open(){ local s; s=$($A shell dumpsys device_state 2>/dev/null | grep -m1 'mBaseState=' | sed -n "s/.*name='\([^']*\)'.*/\1/p")
  [ -n "$s" ] && [ "${s#CLOSED}" = "$s" ]; }
# A real call, or the owner opening / closing the phone: stop at once, the phone is theirs.
# A call on the bench's test line (Telecom names its phone account) is not one; the dialer's call notifications are left
# to Telecom's list (a real SIM call is always in it), so the test line's own do not count.
real_call(){ calls_now | grep -vq 'testcaller.TestLine' ||
  $A shell dumpsys notification | sed -n '/Notification List:/,/attention state:/p' | grep NotificationRecord | grep -vE "testcaller|pkg=$DIALER " |
    grep -qE 'channel=(voip_notification|incoming_call|calls_v[0-9]|phone_incoming_call|phone_ongoing_call)'; }
# Do Not Disturb silences the test messenger's calls as any call from someone not starred, and Flip Calls follows it
# (2026-12-22: "Noční klid" from 20:00 to 7:30 stopped the whole run). Only the DND scenarios run while it is on.
dnd_on(){ [ "$($A shell settings get global zen_mode | tr -d '\r')" != 0 ]; }
dnd_rules(){ $A shell dumpsys notification | sed -n '/mConfig=ZenModeConfig/,/Zen Log:/p' |   # the current rules, not the log's
  grep -oE 'ZenRule\[id=[^,]*,state=STATE_TRUE,[^,]*,[^,]*,name=[^,]+,zenMode=ZEN_MODE_[A-Z_]+' | grep -v ZEN_MODE_OFF |
  sed 's/.*name=//; s/,zenMode.*//' | sort -u | paste -sd, -; }
DND_ALL="s_dnd_quiet"
# The night mode need not stop the run: the test messenger rings as one caller (Caller.kt who=NAME, "flipcheck:bench"),
# and Do Not Disturb lets a repeat caller through when its policy allows repeat callers (ZenModeFiltering.RepeatCallers:
# Android records a call notification's callers when it goes, and passes a call from one of them within 15 min). One
# call to record the caller, then every test call passes; each call ending records it again. Real callers stay
# silenced, and nothing is changed on the phone, so nothing is left to put back. (2026-12-23 22:45, "Noční klid".)
dnd_repeat_ok(){ $A shell dumpsys notification | grep -m1 'mConsolidatedPolicy=' | grep -q PRIORITY_CATEGORY_REPEAT_CALLERS; }
dnd_pass(){ fc ring --es who bench; sleep 1.5; fc cancel; sleep 1.5; mark dnd-probe; lid 0; fc ring --es who bench
  if expect "Test: showed the caller card|Test: incoming" 6 && never "Test: kept quiet by Do Not Disturb" 1; then fc cancel; sleep 1.5; return 0; fi
  fc cancel; sleep 1.5; return 1; }
# The same for the test line's two fictional numbers: one call each to record them as callers (the dialer's notification
# going records its people; Telecom asks Do Not Disturb with the number, ZenModeFiltering.matchesCallFilter → repeat).
dnd_pass_line(){ local n; for n in 0 1 112; do if [ $n = 112 ]; then fc tel_ring --es from 112; else fc tel_ring --es n $n; fi
  sleep 2.5; fc tel_cancel; sleep 2; done; }
# A real call between two scenarios: the app itself leaves test mode ("test: off"), and every later scenario would
# fail for that (2026-12-22 22:04, a Telegram call during the run). Stop instead.
app_left_test(){ [ -n "$RUN_M" ] && $A logcat -d -v time -s FlipCalls:I FlipCheck:I | sed -n "/$RUN_M/,\$p" | grep -q "test: off"; }
guard(){ local why=""; alive || { echo "STOPPED: the phone does not answer over adb (Wi-Fi debugging off or the connection lost)"; echo "result: stopped after $pass passed, $fail failed ${failed[*]}"; exit 3; }
  real_call && why="a real call is going on"
  app_left_test && why="a real call came between scenarios (the app left test mode)"
  [ -z "$DND_RUN" ] && [ -z "$DND_PASS" ] && dnd_on && why="Do Not Disturb came on ($(dnd_rules))"
  [ -n "$DND_PASS" ] && dnd_on && ! dnd_repeat_ok && why="Do Not Disturb no longer lets repeat callers through ($(dnd_rules))"
  if physically_open; then [ -n "$OPEN" ] || why="the phone was opened"; else [ -z "$OPEN" ] || why="the phone was closed"; fi
  [ -z "$why" ] && return; echo "STOPPED: $why"; stop_test; echo "result: stopped after $pass passed, $fail failed"; exit 3; }
stop_test(){ fc cancel; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez sensor true --ez on false" >/dev/null; }
# Android's own pop-up (heads-up) of the test messenger since the scenario began: SystemUI logs each one shown
# (sysui_heads_up_status […|pkg|id|tag|uid,1]). The phone's clock, so that the Mac's does not matter.
popped(){ $A logcat -b events -d -v time -t 4000 | awk -v t="$T0" '$2>=t' | grep 'sysui_heads_up_status' | grep "${1:-$POPPKG}" | grep -q ',1\]'; }
# The app's pop-up and our card on the cover at the same time, not only both in one scenario: s_repost_after_answer
# (12-24 11:45) failed on a pop-up at 37.851 of the call reposted after the opening, our card gone since the answer at
# 37.419. Our card's times: from "showed the caller card" to the next answer, decline, end or opening (the journal);
# the pop-up's: from its shown to its gone in SystemUI's log (sysui_heads_up_status …,1] / …,0]). Any overlap counts.
popup_with_card(){ local w
  w=$(since | awk '/showed the caller card/ && s=="" {s=$2; next} s!="" && /answered|declined|call ended|flip open|hung up|opened its call screen/ {printf "%s %s ", s, $2; s=""} END {if (s!="") printf "%s 99:99:99", s}')
  [ -n "$w" ] || return 1
  $A logcat -b events -d -v time -t 4000 | awk -v t="$T0" -v W="$w" -v pkg="${1:-$POPPKG}" '
    function chk(a, b,  i) { for (i = 1; i <= n; i += 2) if (a <= w[i+1] && b >= w[i]) hit = 1 }
    BEGIN { n = split(W, w, " ") }
    $2 >= t && /sysui_heads_up_status/ && index($0, pkg) { k = $0; sub(/.*\[/, "", k); st = substr(k, length(k) - 1, 1); sub(/,[01]\]$/, "", k)
      if (st == "1") on[k] = $2; else if (k in on) { chk(on[k], $2); delete on[k] } }
    END { for (k in on) chk(on[k], "99:99:99"); exit !hit }'; }
# Seconds between the first lines matching $1 and $2 since the scenario's mark (the phone's own log times).
secs_between(){ since | awk -v a="$1" -v b="$2" 'function s(x){split(x,q,":"); return q[1]*3600+q[2]*60+q[3]}
  ta=="" && $0~a {ta=s($2)} ta!="" && $0~b {print s($2)-ta; exit}'; }
# The speaker came on soon after Answer on the card: the start of the call not on the earpiece inside the closed phone
# (12-23 22:09, real Telegram: 2 s). Also says what the audio chip itself switched to since Answer (its log, not
# Android's view of it): evidence, not judged — the test messenger's stream may use another output than a real call's.
speaker_fast(){ local d; d=$(secs_between "Test: answered from the card" "Test: flip closed — speaker turned on")
  echo "    (speaker $d s after Answer; audio chip: $($A logcat -d -v time | sed -n '/card-answer/,$p' | grep -oE 'setAudioPatch: updated from \[[a-z_]+ +-> [a-z_]+' | sed 's/.*\[//' | tr -s ' ' | sort -u | tr '\n' ';'))"
  [ -n "$d" ] && awk -v d="$d" 'BEGIN{exit !(d<=1.5)}' || { echo "    ✗ the speaker came on only $d s after Answer (at most 1.5 s)"; false; }; }
# Up right now: the screen is on and the last pop-up event of the ringing notification (testcaller, id 1) since the
# scenario began says shown (…,1]). Screen off counts as none: SystemUI may drop pop-ups then without a ",0".
# (The time filter does not cross midnight.)
popup_up(){ $A shell dumpsys power | grep -q 'mWakefulness=Awake' &&
  $A logcat -b events -d -v time -t 4000 | awk -v t="$T0" '$2>=t' | grep 'sysui_heads_up_status' | grep "$POPKEY" | tail -1 | grep -q ',1\]'; }
# The app whose pop-up counts as a call screen in this scenario: the test messenger's ringing notification (id 1), or
# the dialer's for a call on the test line (set by line_ring).
POPPKG=testcaller; POPKEY='testcaller|1|'
# The dialer's own in-call screen in front (Telecom's incoming-call screen, a full-screen intent): a call screen too.
dialer_screen_up(){ $A shell dumpsys activity activities | grep -E 'ResumedActivity' | grep -q 'InCallActivity'; }
# Exactly one call screen on the cover, sampled N times over the ring (review 12-23: "none" must fail too).
one_screen(){ local n=${1:-4} k c p d; for k in $(seq 1 $n); do
    our_screen_up && c=1 || c=0; popup_up && p=1 || p=0; d=0; [ "$POPPKG" = testcaller ] || { dialer_screen_up && d=1; }
    [ $((c+p+d)) = 1 ] || { echo "    ✗ $((c+p+d)) call screens on the cover (card $c, the app's pop-up $p, the dialer's call screen $d)"; return 1; }; sleep 0.5; done; }
# The owner takes the phone in the middle of a scenario: its test calls end at once — a call on the test line is a
# regular call to the dialer, and Motorola answers it on opening (12-23 23:30:15: answered, the dialer's call screen on
# the inner display until the next scenario's check 8 s later) — the scenario does not count and the run stops.
WD=$(mktemp -t flipcheck-watch); WDPID=
watch_open(){ : > "$WD"; [ -n "$OPEN" ] && return
  ( while sleep 0.4; do physically_open && { fc tel_cancel; fc cancel; $A shell dumpsys device_state | grep -m1 'mBaseState=' | cut -c1-90 > "$WD"; exit 0; }; done ) >/dev/null 2>&1 & WDPID=$!; }
unwatch(){ [ -n "$WDPID" ] && kill "$WDPID" 2>/dev/null; WDPID=; }
# The phone never vibrates for a test call: only real calls do (the owner, 12-24). Vibrations Android played since the
# scenario began (dumpsys vibrator_manager, "Recent vibrations": played, not ignored). A call's ring (usage RINGTONE,
# from Telecom): a test call, as a real call stops the run. A notification's (usage NOTIFICATION, played by Android
# itself, so no app name): only if a notification of the test apps buzzed since then (events log notification_alert,
# [key,buzz,…]) — a real message of the owner's buzzing meanwhile is not the test's.
vibrated(){ local d; d=$($A shell date +%m-%d | tr -d '\r')
  local ours; ours=$($A logcat -b events -d -v time -s notification_alert:I | awk -v t="$T0" -v d="$d" '
    $1 == d && substr($2,1,8) >= t && /testcaller|flipcalls/ { s=$0; sub(/.*\[/, "", s); split(s, f, ","); if (f[2] == 1) { print $2; exit } }')
  $A shell dumpsys vibrator_manager | awk -F'|' -v t="$T0" -v d="$d" -v ours="$ours" '
  /Recent vibrations/ {on=1} /Aggregated vibration history/ {on=0}
  on && NF > 10 { s=$1; gsub(/^ +| +$/, "", s); split(s, a, " "); if (a[1] != d || a[2] < t || $3 ~ /ignored/) next
    if (($0 ~ /usage: (RINGTONE|COMMUNICATION_REQUEST)/ && $0 ~ /com.android.server.telecom|testcaller/) || ($0 ~ /usage: NOTIFICATION/ && ours != "")) { print s " " $11; exit } }'; }
run(){ local name="$1" res; shift; lit_for "$name"; guard; echo "• $name";
  [ -n "$OPEN" ] || keyguard_on || case " $UNLOCKED_SC " in *" $name "*) ;; *) echo "    (the phone is unlocked now)";; esac
  mark "$name"; RESTORE_OK=; BOTH_OK=; POPPKG=testcaller; POPKEY='testcaller|1|'; local pid0=$($A shell pidof eu.coredo.flipcalls)
  watch_open
  T0=$($A shell date +%H:%M:%S | tr -d '\r')
  # Physically closed: the apps' call banners must stay off the cover's lock screen, simulated opening or not (12-17 13:54).
  # And never two call screens at once, in any scenario: the app's own pop-up and our card (12-23 16:02, in the car).
  # (BOTH_OK: the scenario wants the pop-up first and the card after it, and checks the moment with one_screen.)
  if "$@" && [ "$($A shell pidof eu.coredo.flipcalls)" = "$pid0" ] && ! since | grep -qE "error:|FATAL" &&
     { [ -n "$OPEN" ] || [ -n "$BOTH_OK" ] || ! popup_with_card || { echo "    ✗ two call screens at once: the messenger's own pop-up and our card"; false; }; } &&
     { [ -n "$OPEN" ] || [ -n "$RESTORE_OK" ] || ! since | grep -q "lock screen: restored" || { echo "    ✗ gave the calls back to the lock screen of the closed phone"; false; }; } &&
     { v=$(vibrated); [ -z "$v" ] || { echo "    ✗ the phone vibrated for a test call:$v"; false; }; }; then res=ok; else res=bad; fi; unwatch
  if [ -s "$WD" ]; then echo "    (not counted: the phone was opened during it; its test calls were ended at once — $(tr -d '\r\n' < "$WD" | sed 's/^ *//'))"
  elif [ $res = ok ]; then echo "    ✓"; pass=$((pass+1))
  else echo "    ✗ FAILED"; since | grep -E "FlipCalls|FakeCaller|FATAL|Exception" | tail -12 | sed 's/^/      /'; fail=$((fail+1)); failed+=("$name"); fi
  reset; }

# ---- scenarios ------------------------------------------------------------------------------------------------
s_signal_like(){   # CallStyle, the same notification becomes the call [matrix А1 А7 В1 И1]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && shot "$COVER_ID" signal_like_card &&
  lid 180 && expect "FakeCaller.*ANSWER \(button\)" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && expect "Test: call ended" && nocard; }
s_telegram_like(){ # CallStyle, the call gets a new notification; no ghost ringing call afterwards [matrix А1 А7 В1 И1]
  lid 0; fc ring --es style callstyle --ez newid true
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && expect "Test: call ended" && never "Test: incoming" 3 && nocard; }
s_whatsapp_plain(){ # old WhatsApp: plain notification, buttons by label [matrix А1 А7 В1]
  lid 0; fc ring --es style plain
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" &&
  lid 0 && expect "FakeCaller.*HANGUP" && nocard; }
s_close_declines(){ # rings on the open phone, closing declines [matrix Б2]
  lid 180; fc ring --es style callstyle
  expect "Test: incoming" && lid 0 && expect "FakeCaller.*DECLINE" && nocard; }
s_open_fail_then_close(){ # opening does not answer (app ignores it), closing declines and stops the retries — Signal 13:35 [matrix А7 Б2]
  lid 0; fc ring --es style callstyle --ei fail 9
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER ignored" &&
  lid 0 && expect "FakeCaller.*DECLINE" && never "FakeCaller.*ANSWER" 4; }
s_no_ongoing(){ # answered, the app posts no "in progress" notification (Telegram 15:30): closing still ends the call [matrix В11]
  lid 0; fc ring --es style callstyle --ez noongoing true; expect "Test: showed the caller card" && lid 180 &&
  expect "FakeCaller.*ANSWER" && sleep 1.5 && lid 0 && expect "FakeCaller.*DECLINE \\(in call\\)" 4; }
s_repost_after_answer(){ # the app reposts the answered call as "incoming" (WhatsApp 15:31): no card, no jumping [matrix Б5]
  lid 0; fc ring --es style callstyle --ez repost true; expect "Test: showed the caller card" && lid 180 &&
  expect "FakeCaller.*ANSWER" && never "on the inner screen|showed the caller card" 3 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_half_open(){ # a half-open flip during a call is no edge: neither ends the call; closing fully does [matrix А9 В7]
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 180 && expect "Test: in call" &&
  lid 90 && lid 180 && never "FakeCaller.*HANGUP" 2 && lid 90 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_wobble_answer(){ # opening that wobbles around 150° still answers once [matrix А9]
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 155 && lid 148 && lid 160 &&
  expect "FakeCaller.*ANSWER" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_back_to_back(){ # a new call right after the previous one ended (same notification id, as WhatsApp): shown at once [matrix А1]
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" &&
  lid 0 && expect "FakeCaller.*HANGUP" && fc ring --es style callstyle --es name Next && expect "Test: showed the caller card" 2 &&
  shot "$COVER_ID" back_to_back_card; }
s_retry(){ # first answer ignored: retried, then picked up [matrix А7]
  lid 0; fc ring --es style callstyle --ei fail 1
  expect "Test: showed the caller card" && lid 180 && expect "pressing again" 8 && expect "FakeCaller.*ANSWER \(button\)" 8 &&
  expect "Test: in call" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_gives_back(){ # app never answers: card handed back on the open phone, no crash (13:58) [matrix А7]
  lid 0; fc ring --es style callstyle --ei fail 9
  expect "Test: showed the caller card" && lid 180 && expect "never accepted" 12 &&
  lid 0 && expect "FakeCaller.*DECLINE"; }
s_answer_off(){ # answering on open switched off: opening answers nothing and leaves nothing of ours on the inner screen [matrix А7]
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
o_locked_mic(){ # (flip simulated) locked open phone; Answer goes to the app's own screen, which takes the microphone at
  # once (Telegram 12-18 12:57: refused behind the lock screen, Telegram crashed). The full-screen intent is denied so that
  # Android does not show the call screen by itself, as on the closed phone. Must end with the microphone allowed.
  $A shell pm grant eu.coredo.flipcalls.testcaller android.permission.RECORD_AUDIO
  $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT deny
  sim_off; lockit; lid 0; sleep 1; fc ring --es style callstyle --es answer screen --ez mic true
  expect "Test: incoming, flip 0" && lid 180 && expect "mic FGS (allowed|DENIED)" 8 &&
    { ! since | grep -q "mic FGS DENIED" || { echo "    ✗ the app was refused the microphone (Telegram would crash)"; false; }; }
  local r=$?; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return $r; }
o_wake_mic(){ # (flip simulated) the call rings with the screen off, the screen comes on and the flip "opens" at once, as
  # when the flip is opened (Telegram 12-18 12:57: Answer 0.4 s after opening, Android still took the display as asleep,
  # "top sleeping", and refused the microphone). Must end with the microphone allowed.
  $A shell pm grant eu.coredo.flipcalls.testcaller android.permission.RECORD_AUDIO
  $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT deny
  sim_off; lid 0; $A shell input keyevent 223; sleep 2; fc ring --es style callstyle --es answer screen --ez mic true
  expect "Test: incoming, flip 0" && $A shell "input keyevent 224; am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 180" >/dev/null &&
    expect "mic FGS (allowed|DENIED)" 8 &&
    { ! since | grep -q "mic FGS DENIED" || { echo "    ✗ the app was refused the microphone (Telegram would crash)"; false; }; }
  local r=$?; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return $r; }
o_unfold_mic(){ # Android's device state says closed, then open again (cmd device_state), with the flip simulated alike: as
  # opening the real flip (Telegram 12-18 12:57: Answer 0.4 s after opening, while Motorola was still switching to the inner
  # display; Android took the app as "top sleeping" and refused the microphone). Must end with the microphone allowed.
  $A shell pm grant eu.coredo.flipcalls.testcaller android.permission.RECORD_AUDIO
  $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT deny
  # Its screen alive in the background, untouched for over 10 s: Android lets an app that has just shown a screen take the
  # microphone from the background for 10 s (ACTIVITY_STARTER); Telegram's had been idle for long.
  sim_off; lockit; lid 0; $A shell am start -n eu.coredo.flipcalls.testcaller/.TgScreen -a idle >/dev/null; sleep 1
  $A shell dumpsys activity activities | grep -q "testcaller/.TgScreen" || echo "    (its screen did not stay in the background)"
  $A shell cmd device_state state 1; sleep 3; fc ring --es style callstyle --es answer screen --ez mic true
  expect "Test: incoming, flip 0" && sleep 8 && $A shell "cmd device_state state reset; am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 180" >/dev/null &&
    expect "mic FGS (allowed|DENIED)" 8 &&
    { ! since | grep -q "mic FGS DENIED" || { echo "    ✗ the app was refused the microphone (Telegram would crash)"; false; }; }
  local r=$?; $A shell cmd device_state state reset; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return $r; }
o_caller_hangs_up(){ # rings on the open phone, the caller gives up: nothing left behind
  sim_off; fc ring --es style callstyle --ez ownscreen true; expect "Test: incoming" && sleep 1 && fc cancel &&
  expect "Test: call ended" && mine 2 && nocard; }
o_answered_elsewhere(){ # answered in the app (by hand): nothing of ours during the call
  sim_off; fc ring --es style callstyle --ez ownscreen true; expect "Test: incoming" && fc answered &&
  expect "Test: in call" && mine 3 && shot "$INNER" o_in_call && nocard; }
o_ends_in_app(){ # rings on the open phone, the app itself ends the call 40 s in (see s_ends_in_app): not frozen meanwhile
  sim_off; fc ring --es style callstyle --ei endafter 40
  expect "Test: kept awake while it rings" 3 && expect "FakeCaller.*ended by the app itself" 50 && mine 1 && nocard; }
o_repost(){ # answered, the app reposts it as "incoming" (WhatsApp): nothing of ours
  sim_off; fc ring --es style callstyle --ez repost true; expect "Test: incoming" && fc answered && mine 4 && nocard; }
o_close_declines(){ # (flip simulated) rings on the open phone, closing declines; still nothing shown on the lit inner screen
  lid 180; fc ring --es style callstyle; expect "Test: incoming" && lid 0 && expect "FakeCaller.*DECLINE" && mine 2 && nocard; }
o_close_hangs_up(){ # (flip simulated) answered on the open phone, closing ends it
  lid 180; fc ring --es style callstyle; expect "Test: incoming" && fc answered && expect "Test: in call" && sleep 2 &&
  lid 0 && expect "FakeCaller.*HANGUP" && mine 2 && nocard; }
o_simulated_closed(){ # a test says "closed" but the inner screen is lit: still no card of ours on it
  lid 0; fc ring --es style callstyle; expect "Test: incoming" && mine 4 && nocard; }
s_open_nothing(){ # (physically OPEN phone, real hinge) a call rings: nothing of ours, the app's notification untouched [matrix Б1]
  sim_off; fc ring --es style callstyle
  expect "FakeCaller.*ring|Test: incoming" && never "showed the caller card|lock screen: hid" 4 && nocard; local r=$?; fc cancel; return $r; }
s_speaker_call(){ # a call on the speaker from its start (video call): closing keeps it, and its own call screen goes on the cover [matrix А23 В2 Г1]
  lid 0; fc ring --es style callstyle --ez speaker true
  expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" && sleep 3 &&
  lid 0 && expect "not hanging up" && never "FakeCaller.*HANGUP" 3 && expect "Test: call in progress on the closed phone — opened its call screen on the cover" 8 &&
  fc cancel && nocard; }
s_blink(){ # the ringing notification is withdrawn and posted again: the cover screen stays, no reopening [matrix А14]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc blink && never "Test: showed the caller card" 3 &&
  lid 180 && expect "FakeCaller.*ANSWER" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_caller_hangs_up(){ # the caller gives up while the app's notification is hidden: our screen must go [matrix А12 Б4]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc cancel && expect "Test: call ended" 4 && nocard; }
s_answered_elsewhere(){ # answered on another device while hidden: the card goes, closing then hangs up only if opened [matrix А13]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc answered && expect "Test: in call" 4 && nocard &&
  lid 0 && never "FakeCaller.*HANGUP" 2; }
s_ends_in_app(){ # the app itself ends the ringing call 40 s in, as Telegram does when the call was answered on another [matrix А12 Б4]
  # device or given up (12-22 12:28): Android must not have frozen the app by then, and the card goes with the call
  lid 0; fc ring --es style callstyle --ei endafter 40
  expect "Test: showed the caller card" && expect "Test: kept awake while it rings" 3 &&
  expect "FakeCaller.*ended by the app itself" 50 && expect "Test: call ended" 4 && nocard; }
s_card_buttons(){ # tap Answer on the cover screen, then open and close: hung up [matrix А3 Г4]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && swipe_answer &&
  expect "FakeCaller.*ANSWER" && expect "Test: in call" && lid 180 && lid 0 && expect "FakeCaller.*HANGUP"; }
s_card_mic(){ # (locked closed phone) Answer on our cover card for an app whose Answer goes to its own screen and takes the [matrix А3]
  # microphone at once (as Telegram): its call screen first, then Answer; never a refused microphone, no second card
  $A shell pm grant eu.coredo.flipcalls.testcaller android.permission.RECORD_AUDIO
  $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT deny
  # Needs the test messenger allowed on the cover screen (Vnější displej → Nastavení aplikací), as Telegram is: else
  # Motorola holds its screen and even the idle start below never reaches it.
  lid 0; $A shell am start -n eu.coredo.flipcalls.testcaller/.TgScreen -a idle >/dev/null; sleep 2
  if ! since | grep -q "tg screen idle"; then echo "    (skipped: Test messenger is not allowed on the cover screen)"
    $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return 0; fi
  sleep 9; fc ring --es style callstyle --es answer screen --ez mic true
  expect "Test: showed the caller card" && sleep 2.5 && swipe_answer &&
    expect "mic FGS (allowed|DENIED)|did not come up" 8 &&
    { ! since | grep -q "mic FGS DENIED" || { echo "    ✗ the app was refused the microphone (Telegram would crash)"; false; }; } &&
    { [ "$(since | grep -c 'Test: showed the caller card')" = 1 ] || { echo "    ✗ our card came back while waiting"; false; }; }
  local r=$?; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return $r; }
s_card_in_call(){ # (closed phone) Answer on our cover card: the call is heard (the speaker: Flip Calls leads the call audio, [matrix А3 Г1 Г2 Г6]
  # as the test messenger now plays call audio like a real one — 12-22 22:04 Telegram stayed on the earpiece), and on the
  # cover the messenger's own call screen, never one of Flip Calls (the user, 12-22); the call ending gives the audio back
  lid 0; fc ring --es style callstyle --ez ownscreen true
  expect "Test: showed the caller card" && sleep 2.5 && $A shell "log -t FlipCheck card-answer" && swipe_answer &&
    expect "Test: answered from the card" 6 && expect "FakeCaller.*call audio playing" 4 &&
    expect "Test: call in progress on the closed phone — opened its call screen on the cover" 6 &&
    { for _ in $(seq 1 16); do since | sed -n '/card-answer/,$p' | grep -q "own call screen shown" && break; sleep 0.25; done
      since | sed -n '/card-answer/,$p' | grep -q "own call screen shown" || { echo "    ✗ the app's own call screen did not come up after Answer"; false; }; } &&
    expect "Test: flip closed — speaker turned on" 6 && speaker_fast && sleep 1 && shot "$COVER_ID" in_call &&
    { ! our_screen_up ||
      { echo "    ✗ a screen of Flip Calls is up during the call"; false; }; } &&
    fc cancel && expect "The messenger leads its call audio again" 6 && nocard; }
s_card_in_call_again(){ # (closed phone) a second call answered on the card with the flip not moved since the first: its [matrix А3 Г1]
  # call screen on the cover too (12-23 09:06: the screen was marked per app and flip move, the second call got none)
  s_card_in_call; }
s_elsewhere_twice(){ # (closed phone) two calls in a row answered elsewhere (the car, a headset: not by Flip Calls), the [matrix Г1]
  # flip not moved: each gets the app's call screen on the cover (review 12-23: the second got none until the flip moved)
  local got='opened its call screen on the cover'
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 1 && fc answered && expect "Test: in call" 4 &&
    expect "Test: call in progress on the closed phone — $got" 8 &&
    fc cancel && expect "Test: call ended" 6 && sleep 1 && $A shell "log -t FlipCheck second-call" &&
    fc ring --es style callstyle && sleep 2 && fc answered &&
    { for _ in $(seq 1 40); do since | sed -n '/second-call/,$p' | grep -q "$got" && break; sleep 0.25; done
      since | sed -n '/second-call/,$p' | grep -q "$got" || { echo "    ✗ no call screen on the cover for the second call"; false; }; } &&
    fc cancel && nocard; }
s_card_no_ongoing(){ # (closed phone) answered on the card, the app posts no call in progress at all (Telegram 15:30): [matrix А3 В11 Г2 Г4]
  # Flip Calls leads the call audio (speaker) and still follows the call by its call recording, past the 6 s an answered
  # call without a notification is otherwise given; opening gives the audio back, closing then ends the call
  $A shell pm grant eu.coredo.flipcalls.testcaller android.permission.RECORD_AUDIO
  lid 0; fc ring --es style callstyle --ez noongoing true
  expect "Test: showed the caller card" && sleep 2.5 && swipe_answer && expect "FakeCaller.*call mic recording" 4 &&
    expect "Test: flip closed — speaker turned on" 8 && never "The messenger leads its call audio again" 8 &&
    lid 180 && expect "The messenger leads its call audio again" 3 && sleep 1.5 &&
    lid 0 && expect "FakeCaller.*DECLINE \\(in call\\)" 4; }
s_in_call_open(){ # answered on the cover, on the speaker by Flip Calls; opening gives the audio back (earpiece at the ear) [matrix Г3]
  # and puts nothing of ours on the inner screen; closing again ends the call
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && swipe_answer && expect "Test: flip closed — speaker turned on" 6 &&
    lid 180 && expect "The messenger leads its call audio again" 3 && never "opened its call screen on the cover" 3 &&
    lid 0 && expect "FakeCaller.*HANGUP"; }
s_ghost_ignored(){ # a ringing notification left from a call long gone (a frozen app, 12-22 12:28) and then a real call: the [matrix А17]
  # flip and the card are for the real one, the leftover is never answered
  lid 0; fc ring --es style callstyle --es name Ghost
  expect "Test: showed the caller card" && expect "taken as a leftover" 165 && nocard &&
    fc ring2 && expect "FakeCaller.*ring2" && expect "Test: showed the caller card" 4 && sleep 1.5 &&
    lid 180 && expect "SECOND ANSWER" 6 && never "FakeCaller.*: ANSWER \(" 2; }
s_moving_call(){ # a call that comes in while the flip is moving is not declined by that movement; the next [matrix А10]
  # movement decides: opening then answers it
  lid 180; sleep 1.5
  $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 120 >/dev/null; am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do ring --es style callstyle >/dev/null; am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 60 >/dev/null; am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 0 >/dev/null"
  never "FakeCaller.*DECLINE" 3 && lid 180 && expect "FakeCaller.*ANSWER" && lid 0 && expect "FakeCaller.*HANGUP"; }
s_volume_silences(){ # a volume key on the ringing card silences the ring (vibrate while it rings) and leaves the volume; the [matrix А11]
  # ringer is back to normal once it stops ringing
  # The phone is on vibrate all day: the ringer goes to normal for this scenario only (the test calls make no sound,
  # their channel has none) and back as it was, here and on any exit of the bench (RINGER0).
  # Do Not Disturb on: Android tells apps the phone is silent (ringer mode, external: SILENT, whatever the ringer is
  # set to), so there is no ring for Flip Calls to silence and it rightly does nothing (12-24 21:45 and 21:50, night).
  if dnd_on; then echo "    (skipped: Do Not Disturb is on — the phone is silent for apps, nothing to silence)"; return 0; fi
  [ "$(ringer)" = 2 ] || $A shell cmd audio set-ringer-mode NORMAL >/dev/null 2>&1; sleep 0.5
  [ "$(ringer)" = 2 ] || { echo "    (skipped: the ringer could not be put on normal)"; return 0; }
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && $A shell input keyevent KEYCODE_VOLUME_DOWN &&
    expect "Test: ring silenced" 3 && { [ "$(ringer)" = 1 ] || { echo "    ✗ the ringer did not go to vibrate"; false; }; } &&
    fc cancel && sleep 2 && { [ "$(ringer)" = 2 ] || { echo "    ✗ the ringer was not put back to normal"; false; }; }
  local r=$?; ringer_back; return $r; }

s_card_open_hint(){ # (locked closed phone) Answer on our card for an app whose screen cannot come up on the cover (not [matrix А3]
  # allowed there, as the dialer is not): nothing pressed, the card comes back saying to open the phone, its button
  # does nothing; the next call (same notification key) has Answer again (12-19 08:09)
  $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT deny
  lid 0; $A shell am start -n eu.coredo.flipcalls.testcaller/.TgScreen -a idle >/dev/null; sleep 2
  if since | grep -q "tg screen idle"; then echo "    (skipped: Test messenger is allowed on the cover screen, s_card_mic covers that)"
    $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return 0; fi
  keyguard_on || { echo "    (skipped: the closed phone is unlocked)"; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return 0; }
  plain(){ since | grep -cE 'Test: showed the caller card[[:space:]]*$'; }
  fc ring --es style callstyle --es answer screen
  expect "Test: showed the caller card" && sleep 2.5 && swipe_answer &&
    expect "cannot come up on the closed phone" 6 && expect "Test: showed the caller card — open the phone to answer" 4 &&
    sleep 1.5 && shot "$COVER_ID" open_hint && tap_answer && sleep 3 &&
    { ! since | grep -q "Test: answered from the card" || { echo "    ✗ Answer was pressed although its screen was not up"; false; }; } &&
    fc cancel && sleep 2.5 && fc ring --es style callstyle --es answer screen && sleep 4 &&
    { [ "$(plain)" = 2 ] || { echo "    ✗ the next call's card did not offer Answer again (the hint stuck to the key)"; false; }; }
  local r=$?; $A shell appops set eu.coredo.flipcalls.testcaller USE_FULL_SCREEN_INTENT allow; return $r; }
s_card_tap_nothing(){ # a touch in a pocket: a tap on Answer or Decline does nothing, the call keeps ringing; a swipe up answers [matrix А5]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && tap_answer && $A shell input -d 1 tap 302 737 &&
    never "Test: answered from the card|Test: declined from the card|FakeCaller.*(ANSWER|DECLINE)" 3 &&
    swipe_answer && expect "FakeCaller.*ANSWER" && expect "Test: in call"; }
# A call of Flip Calls ringing in Android's call service (the registered account alone does not count).
bridged_ringing(){ $A shell dumpsys telecom | grep -E "Call id=TC@[0-9]+, state=RINGING" | grep -q "eu.coredo.flipcalls/eu.coredo.flipcalls.BridgeService"; }
s_bridge_sim(){ # a call of another app (as a SIM call) rings at the same time: the car shows neither as ours [matrix Д5]
  lid 0; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge true" >/dev/null
  fc ring --es style callstyle && expect "Test: shown to the car" 6 && fc ring2 && expect "FakeCaller.*ring2" &&
    expect "Test: no longer shown to the car" 4
  local r=$?; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge false" >/dev/null; return $r; }
s_bridge(){ # a car or Bluetooth headphones connected (simulated): the ringing call is also put in Android's call service as [matrix Д1]
  # Flip Calls' own, so the car can show and answer it; it stays while it rings (Telecom does not drop it) and goes with it
  lid 0; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge true" >/dev/null
  fc ring --es style callstyle
  expect "Test: shown to the car" 6 && never "Test: no longer shown to the car" 8 &&
    { bridged_ringing || { echo "    ✗ no ringing call of Flip Calls in Android's call service"; false; }; } &&
    fc blink && never "Test: no longer shown to the car" 2 &&
    fc cancel && expect "Test: no longer shown to the car" 4 && sleep 1 &&
    { ! bridged_ringing || { echo "    ✗ a call of Flip Calls stayed in Android's call service"; false; }; }
  local r=$?; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge false" >/dev/null; return $r; }
s_bridge_answer(){ # Answer from the car: the messenger's Answer is pressed, ours leaves Android's call service [matrix Д3]
  lid 0; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge true" >/dev/null
  fc ring --es style callstyle
  # As the car's Answer arrives: Telecom calls our call's onAnswer (a test hook; the Bluetooth path itself needs a car).
  expect "Test: shown to the car" 6 && sleep 1 && $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge_answer true" >/dev/null &&
    expect "Test: answered from the car" 4 && expect "Test: no longer shown to the car" 4 && expect "FakeCaller.*ANSWER" 8 &&
    never "Test: shown to the car" 3 && { ! bridged_ringing || { echo "    ✗ a call of Flip Calls stayed in Android's call service"; false; }; }
  local r=$?; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge false" >/dev/null; return $r; }
s_dnd_quiet(){ # (Do Not Disturb on, the test messenger not let through) a call it silences: no card, no car, the flip [matrix А18]
  # neither answers nor declines it — as the system leaves it
  if ! dnd_on; then echo "    (skipped: Do Not Disturb is off)"; return 0; fi
  lid 0; fc ring --es style callstyle --es who "quiet-$RANDOM$RANDOM"   # a caller of its own: no repeat caller
  expect "Test: kept quiet by Do Not Disturb" 6 && never "Test: showed the caller card|Test: shown to the car" 3 &&
  lid 180 && never "FakeCaller.*(ANSWER|DECLINE)" 3 && lid 0 && never "FakeCaller.*(ANSWER|DECLINE)" 2; }
s_photo_app(){ # (as Telegram) the caller's picture in the call's person, adaptive, 160 px: the card has that picture, [matrix З1 З4]
  # whole (not cut by the icon mask) — not a contact's with the same name (12-22 22:04)
  lid 0; fc ring --es style callstyle --ez avatar true
  expect "Test: photo — person: adaptive 160px.*result: 160px, source: app" 6 && expect "Test: showed the caller card" &&
    sleep 1.5 && shot "$COVER_ID" photo_app; }
s_photo_plain(){ # (as old WhatsApp) the picture as the notification's large icon: on the card. Android shrinks a large [matrix З5]
  # icon to its own size (Notification.reduceImageSizes: 48 dp, 144 px here; 12-23 00:05 the 160 px came as 144 px)
  lid 0; fc ring --es style plain --ez avatar true
  expect "Test: photo — person: none, largeIcon: bitmap.*result: 1[0-9][0-9]px, source: app" 6 && expect "Test: showed the caller card"; }
s_photo_none(){ # no picture from the app, no contact of that name: no photo (letters), nothing borrowed [matrix З3 З10]
  lid 0; fc ring --es style callstyle --es name "Nobody Here"
  expect "Test: photo — person: none.*result: no photo, source: none" 6 && expect "Test: showed the caller card"; }
s_card_decline(){   # [matrix А4]
  lid 0; fc ring --es style callstyle
  expect "Test: showed the caller card" && sleep 2.5 && swipe_decline && expect "FakeCaller.*DECLINE" && nocard; }
s_two_calls(){ # a second call replaces the first; buttons act on the shown one [matrix А16]
  lid 0; fc ring --es style callstyle --es name First; expect "Test: showed the caller card" &&
  fc ring --es style plain --es name Second && sleep 2 && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" && lid 0 && expect "FakeCaller.*HANGUP"; }

s_two_ringing_open(){ # two calls ring at the same time: opening answers the one on the screen, not the other (12-18) [matrix А16]
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" && fc ring2 && expect "FakeCaller.*ring2" && sleep 1.5 &&
  lid 180 && expect "FakeCaller.*: ANSWER \(button\)" && expect "Test: in call" && never "SECOND ANSWER" 2 &&
  lid 0 && expect "FakeCaller.*HANGUP"; }
s_two_ringing_close(){ # two calls ring on the open phone: closing declines the first, the second gets the cover screen [matrix А16 Б2]
  lid 180; fc ring --es style callstyle; expect "Test: incoming" && fc ring2 && expect "FakeCaller.*ring2" && sleep 1.5 &&
  lid 0 && expect "FakeCaller.*: DECLINE" && expect "Test: showed the caller card" && never "SECOND DECLINE" 2; }
s_late_name(){ # the name arrives after the number, same notification: the card is made again [matrix А15]
  lid 0; fc ring --es style callstyle --es name 5550100; expect "Test: showed the caller card" && sleep 1.5 && mark late_name &&
  fc rename --es name Jane && expect "Test: showed the caller card" && shot "$COVER_ID" late_name_card && lid 180 && expect "FakeCaller.*ANSWER" && lid 0; }
s_video_earpiece(){ # a video call whose sound is on the earpiece: closing keeps it all the same [matrix А23 В6]
  lid 0; fc ring --es style callstyle --ez video true; expect "Test: showed the caller card" && lid 180 && expect "FakeCaller.*ANSWER" &&
  expect "Test: in call" && sleep 3 && lid 0 && expect "not hanging up" && never "FakeCaller.*HANGUP" 2 && fc cancel; }

keyguard_on(){ $A shell dumpsys window policy | tr -d '\r' | grep -m1 -E '^ *showing=' | grep -q true; }
s_unlocked_single(){ # closed but unlocked by fingerprint (12-18 10:47): only our screen, the app's own banner must not pop up [matrix А2 И3]
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  lid 0; sleep 8; fc ring --es style callstyle; expect "Test: showed the caller card" && sleep 2 && shot "$COVER_ID" unlocked_single &&
  { ! popped || { echo "    ✗ the messenger's own banner popped up"; false; }; } && one_screen 3; }
s_dialer_like_unlocked(){ # (closed, unlocked: the Phone app left on the cover, 12-23 16:02 in the car) a call on a channel [matrix И6]
  # nobody can quiet, as the default dialer's: Android pops it up whatever we do, so only that, no card of ours. The flip
  # still answers.
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  lid 0; sleep 8; fc ring --es style callstyle --es channel locked
  expect "Test: the phone is unlocked and the app shows its own call pop-up" && sleep 1 && shot "$COVER_ID" dialer_like_unlocked &&
  never "showed the caller card" 2 && { popped || { echo "    ✗ no call screen at all: neither our card nor the app's pop-up"; false; }; } &&
  lit_through && one_screen 4 && lid 180 && expect "FakeCaller.*ANSWER" && expect "Test: in call" && lid 0 && expect "FakeCaller.*HANGUP"; }
# The app's own pop-up holds the call on the closed, unlocked phone: the cover stays lit past its timeout of a few seconds
# (12-24 13:47:40 and 13:48:50 it went dark 4-6 s into the ring, and the phone locked: no call screen to see).
lit_through(){ expect "cover kept lit while the app's pop-up rings" 2 && sleep 12 &&
  { $A shell dumpsys power | grep -q 'mWakefulness=Awake' || { echo "    ✗ the cover went dark while the call rang"; false; }; }; }
s_next_call_same_key(){ # (closed, unlocked) a call with our card, then the next call on the same notification key, [matrix И6 А2]
  # one the app pops up itself: no card from the last call's stay beside the app's pop-up (12-24 13:40:20: both)
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  lid 0; sleep 8; fc ring --es style callstyle; expect "Test: showed the caller card" 8 && fc cancel && expect "Test: call ended" 8 &&
    sleep 5 && fc ring --es style callstyle --es channel locked &&
    expect "Test: the phone is unlocked and the app shows its own call pop-up" 8 && never "Test: showed the caller card" 3 &&
    one_screen 3 && fc cancel && expect "Test: call ended" 8 && nocard; }
s_dialer_like_then_locked(){ # (closed, unlocked) the same call, then the phone locks while it rings (power, a timeout): [matrix И8]
  # the app's pop-up stays through the lock (12-24 13:30:51: it stood above our card come back, two call screens, О26),
  # so it stays the one call screen: no card beside it
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  lid 0; sleep 8; fc ring --es style callstyle --es channel locked
  expect "Test: the phone is unlocked and the app shows its own call pop-up" && sleep 1 && $A shell input keyevent 223 && sleep 1.5 &&
  { keyguard_on || { echo "    (skipped: the power key did not lock the phone)"; fc cancel; return 0; }; } &&
  $A shell input keyevent 224 && sleep 1 && shot "$COVER_ID" dialer_like_then_locked && one_screen 2 &&
  never "Test: showed the caller card" 5 && fc cancel && expect "Test: call ended" 8 && nocard; }
# Lock-screen visibility of the test messenger's call channel (-1 hidden, -1000 as the app set it). Taken out by
# mistake with s_dialer_like_locked in 25c10c5, and s_channel_returns failed on the missing helper (12-24 11:23).
resync(){ $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true" >/dev/null; sleep 1; }   # syncLockscreen again (out by mistake with vis)
vis(){ $A shell dumpsys notification | tr -d '\r' | grep -oE "mId='fake_calls'[^}]*mLockscreenVisibility=[-0-9]+" | grep -oE '[-0-9]+$' | sort -u | paste -sd, -; }
s_test_lease(){ # Test mode ends by itself when the bench stops sending, as when adb is lost in the middle of a run (12-24
  # 16:14: it stayed on until 21:36). A lease of 6 s here: then a call of the test messenger is no longer followed, and
  # the alarm turns test mode off — the test messenger's call channel goes back to the lock screen (RESTORE_OK). On after.
  RESTORE_OK=1
  $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true --el lease 6000" >/dev/null && sleep 8 &&
    fc ring --es style callstyle && never "Test: showed the caller card" 4 &&
    expect "test: off, no command from the bench in time" 30
  local r=$?; fc cancel; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true" >/dev/null; sleep 1; return $r; }
s_channel_returns(){ # WhatsApp 12-18 10:54: channel deleted while hidden, made again when nothing is hidden: must not stay hidden
  # On the physically closed phone a simulated "open" keeps the channels hidden (the cover is lit, see syncLockscreen),
  # so hiding is ended here the other way the app ends it — caller card off — through the same sync(on = false).
  RESTORE_OK=1   # giving the channels back is this scenario's point (the run() guard forbids it otherwise)
  fc channel; lid 0; sleep 1; local v; v=$(vis); [ "$v" = "-1" ] || { echo "    ✗ closed: visibility $v, not hidden"; return 1; }
  fc nochannel; sleep 0.5; pref caller_card false; resync; fc channel; sleep 1.5; v=$(vis); pref caller_card true; resync
  [ "$v" = "-1000" ] || { echo "    ✗ hiding over: visibility $v, still hidden"; return 1; }; }

LISTENER=eu.coredo.flipcalls/eu.coredo.flipcalls.CallListener
# Flip Calls loses and gets back its notification access, as when the user turns it off and on or Android rebinds it
# (restart of the listener, the process stays).
relisten(){ access_off; sleep ${1:-2}; listener_back; }
s_dnd_then_allowed(){ # (Do Not Disturb on) a call it silences, then one it lets through: the card and the [matrix А19]
  # flip are for the second
  [ -n "$DND_PASS" ] || { echo "    (skipped: Do Not Disturb is off)"; return 0; }
  lid 0; fc ring --es style callstyle --es who "quiet-$RANDOM$RANDOM"; expect "Test: kept quiet by Do Not Disturb" 6 &&
    fc ring2 && expect "FakeCaller.*ring2" && expect "Test: showed the caller card" 6 && sleep 1.5 && lid 180 &&
    expect "SECOND ANSWER" 6 && never "FakeCaller.*: ANSWER" 2 && lid 0; }
s_access_off_closed(){ # (closed) Flip Calls' notification access is turned off: it tries to give the messengers' [matrix Е4]
  # call channels back (else they stay hidden on the open phone) — Android may already have taken the right to (12-23
  # 23:49:08: SecurityException), then the journal says so — and once on again it is connected. The access comes back
  # whatever happens (LISTENER_OFF: also on any exit of the bench).
  RESTORE_OK=1; lid 0; sleep 1; access_off
  expect "lock screen: restored|cannot give the calls back to the lock screen" 6; local r=$?
  since | grep -q "cannot give the calls back" && echo "    (Android took the access first: the calls stay off the lock screen until it is on again)"
  sleep 1; listener_back; [ $r = 0 ] && expect "service on" 12 && sleep 2 && settings_has_listener; }
# Flip Calls in the list of apps with notification access, as the user set it.
settings_has_listener(){ $A shell settings get secure enabled_notification_listeners | tr ':' '\n' | grep -q "^$LISTENER$" ||
  { echo "    ✗ Flip Calls is not in the notification access list"; false; }; }
# Flip Calls' notification access off, and back. The phone itself gives it back after 15 s, whatever happens to adb:
# a timer left on the phone (setsid: it outlives the adb connection). 12-24 10:18 the connection dropped as the bench
# gave it back, the command never arrived, and Flip Calls was without access until 10:21:39. Given back here too,
# checked in the settings, tried again until it is there.
LISTENER_OFF=
access_off(){ LISTENER_OFF=1
  $A shell "setsid nohup sh -c 'sleep 15; cmd notification allow_listener $LISTENER' >/dev/null 2>&1 < /dev/null &"
  $A shell cmd notification disallow_listener $LISTENER; }
listener_back(){ [ -z "$LISTENER_OFF" ] && return 0; local i
  for i in 1 2 3 4 5 6; do $A shell cmd notification allow_listener $LISTENER >/dev/null 2>&1
    settings_has_listener >/dev/null 2>&1 && { LISTENER_OFF=; return 0; }; sleep 5; done
  echo "    ✗ could not give Flip Calls its notification access back (the phone's own timer gives it back 15 s after it went off)"; return 1; }
s_restart_ringing(){ # (closed, locked) Flip Calls restarts while a call rings: one call screen again — the card [matrix И15]
  local n; lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" 6 && n=$(cnt "Test: showed the caller card") &&
    RESTORE_OK=1 && relisten 2 && more "Test: showed the caller card" "$n" 12 && sleep 1 && one_screen 3 && fc cancel && nocard; }
s_restart_in_call(){ # (closed) Flip Calls restarts during a call answered on the card: the call is not touched [matrix Е2]
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" 6 && sleep 2.5 && swipe_answer &&
    expect "FakeCaller.*ANSWER" 6 && sleep 2 && RESTORE_OK=1 && relisten 2 &&
    never "FakeCaller.*(HANGUP|DECLINE)" 6 && fc cancel; }

s_dial_close(){ # (open → closed) closing during an outgoing call of a messenger, still being dialled, cancels it as a call [matrix В10]
  # in progress — as Motorola does with a regular call
  lid 180; sleep 1; fc dial; expect "FakeCaller.*dialing" 4 && expect "Test: in call" 6 && sleep 1.5 && lid 0 &&
    expect "FakeCaller.*HANGUP" 6 && nocard; }
s_message_nothing(){ # (closed, locked) a message of the same app, not a call: nothing of ours, its channels untouched [matrix Е7]
  lid 0; fc message; expect "FakeCaller.*message" 4 && never "Test: (incoming|showed the caller card)" 4 && nocard; local r=$?
  fc cancel; return $r; }
COVER_HOME=com.motorola.launcher.secondarydisplay/.SecondaryDisplayLauncher
s_card_over_app(){ # (closed) another app open on the cover screen (maps, a camera) when a call rings: our card on top of it, [matrix А24]
  # and the app is back once the call is gone
  lid 0; $A shell am start --display 1 -n eu.coredo.flipcalls.testcaller/.Home >/dev/null 2>&1; sleep 2
  if ! $A shell dumpsys activity activities | grep -E 'ResumedActivity' | grep -q 'testcaller/.Home'; then
    echo "    (skipped: the cover screen keeps its lock screen over apps)"; $A shell am start --display 1 -n $COVER_HOME >/dev/null 2>&1; return 0; fi
  fc ring --es style callstyle; expect "Test: showed the caller card" 6 && sleep 1 && our_screen_up && one_screen 3 &&
    shot "$COVER_ID" card_over_app && fc cancel && nocard; local r=$?; $A shell am start --display 1 -n $COVER_HOME >/dev/null 2>&1; return $r; }

s_vibrate_card(){ # (closed, the ringer on vibrate, as on this phone all day) a call: the card, no sound of ours, the ringer
  # left on vibrate [matrix А20]
  [ "$(ringer)" = 1 ] || { echo "    (skipped: the ringer is not on vibrate)"; return 0; }
  lid 0; fc ring --es style callstyle; expect "Test: showed the caller card" 6 && sleep 1 && our_screen_up &&
    { [ "$(ringer)" = 1 ] || { echo "    ✗ the ringer left vibrate"; false; }; } && fc cancel && nocard; }
s_second_same_app(){ # (opened → answered) the same messenger rings again during the call, past the first seconds: call
  # waiting, not the answered call reposted — closing ends the call in progress, never declines the new one [matrix В8]
  lid 0; fc ring --es style callstyle --ez newid true; expect "Test: showed the caller card" 6 && lid 180 &&
    expect "FakeCaller.*ANSWER" 6 && expect "Test: in call" 6 && sleep 9.5 && fc ring2 && expect "FakeCaller.*ring2" 4 &&
    sleep 1.5 && never "showed the caller card" 1 && lid 0 && expect "FakeCaller.*HANGUP" 6 && never "SECOND (DECLINE|ANSWER)" 3; }

# ── The test line (testcaller TestLine): a regular call through Android's call service and the default dialer, from a
# fictional number (+1 555-555-0100…0199), never in the call log. Registered and enabled for the run, removed at its
# end: nothing is left on the phone. Flip Calls takes it for a test call while tests are on (CallListener.testLine).
line_on(){ fc tel_register; sleep 1; $A shell telecom set-phone-account-enabled eu.coredo.flipcalls.testcaller/.TestLine flipcheck 0 >/dev/null 2>&1; sleep 1; }
line_off(){ fc tel_cancel; sleep 1; fc tel_unregister; }
line_ring(){ POPPKG=$DIALER; POPKEY="$DIALER|"; fc tel_ring ${1:+--es n $1}; }
# The test line's calls left nothing in the call log (count of its numbers there).
line_logged(){ $A shell content query --uri content://call_log/calls --projection _id --where "number LIKE '%5555550_0%' OR number LIKE '%555-555-01%'" 2>/dev/null | grep -c '^Row'; }
s_line_locked(){ # (closed, locked) a regular call through the real dialer: our card only — never the dialer's pop-up or [matrix А22 И2 З8 Г1]
  # its incoming-call screen next to it (the dialer's call channel is hidden on the lock screen; its importance Android
  # does not let anyone lower, 12-23 16:02); Answer on the card → Telecom's call is on, the dialer's call screen on the
  # cover (О16); the caller hangs up → all gone, and nothing in the call log
  if ! keyguard_on; then echo "    (skipped: the phone is unlocked)"; return 0; fi
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && one_screen 4 && shot "$COVER_ID" line_locked_card &&
    swipe_answer && expect "Phone: answered from the card" 6 && expect "FakeCaller.*line: ANSWER" 6 &&
    expect "Phone: call in progress on the closed phone — opened its call screen on the cover" 8 && sleep 1 &&
    shot "$COVER_ID" line_locked_in_call && { ! our_screen_up || { echo "    ✗ a screen of Flip Calls is up during the call"; false; }; } &&
    fc tel_cancel && expect "Phone: call ended" 8 && nocard &&
    { [ "$(line_logged)" = 0 ] || { echo "    ✗ the test call is in the call log"; false; }; }; }
s_line_decline(){ # (closed) Decline on the card ends the regular call (Telecom rejects it) [matrix А4 А22]
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && sleep 2.5 && swipe_decline &&
    expect "FakeCaller.*line: (DECLINE|HANGUP)" 6 && nocard; }
s_line_open_answers(){ # (closed → opened) opening answers the regular call (Motorola's rule [M1]), by Flip Calls itself [matrix А7 А22]
  # (О23). Closing at the ear then is o_line_close_hangs_up: the phone stays shut here, so Android keeps the call on the
  # speaker and puts it back there at once if moved (12-24 10:59:04), where closing rightly never ends a call.
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && sleep 1.5 && lid 180 &&
    expect "Phone: answered on opening" 8 && expect "FakeCaller.*line: ANSWER" 4 && sleep 1 && fc tel_cancel &&
    expect "Phone: call ended" 8 && lid 0 && nocard; }
s_line_caller_hangs_up(){ # (closed) the caller gives up: the card goes, no missed-call notice, nothing in the call log [matrix А12 А22]
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && sleep 2 && fc tel_cancel && expect "Phone: call ended" 8 && nocard &&
    { [ "$(line_logged)" = 0 ] || { echo "    ✗ the test call is in the call log"; false; }; }; }
s_line_waiting(){ # (closed, locked) a second regular call while the first is on: the dialer shows it on its own call
  # screen, brought to the front of the cover (12-24 00:17) — no card of ours at all, not even hidden under it [matrix И14]
  if ! keyguard_on; then echo "    (skipped: the phone is unlocked)"; return 0; fi
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && sleep 2 && swipe_answer && expect "FakeCaller.*line: ANSWER" 6 &&
    sleep 3 && line_ring 1 && expect "FakeCaller.*line: ringing \+15555550101" 6 &&
    expect "Phone: a second call while a call is in progress" 6 && sleep 1 && one_screen 4 &&
    { ! our_screen_up || { echo "    ✗ our card was made for the waiting call (hidden under the dialer's screen or not)"; false; }; } &&
    shot "$COVER_ID" line_waiting; local r=$?; fc tel_cancel; expect "Phone: call ended" 8; return $r; }
s_line_car(){ # (closed, locked) in the car (simulated): a regular call gets the dialer's own call screen on the cover, [matrix Д9]
  # not our card — the car's Answer button starts that very screen; not there already, the start goes to the closed inner
  # display and is dropped (car emulator 12-28 13:45:18; answered at 13:53:00 with it there). The car's own Answer and
  # steering-wheel key: tools/flipcheck-car.sh with the Android Auto car emulator.
  if ! keyguard_on; then echo "    (skipped: the phone is unlocked)"; return 0; fi
  lid 0; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge true" >/dev/null
  line_ring; expect "Phone: ringing in the car on the closed phone — opened its call screen on the cover" 8 &&
    never "Phone: showed the caller card" 3 && one_screen 4 && shot "$COVER_ID" line_car &&
    { dialer_screen_up || { echo "    ✗ the dialer's call screen is not up"; false; }; }
  local r=$?; $A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge false" >/dev/null
  fc tel_cancel; expect "Phone: call ended" 8; nocard; return $r; }
o_line_close_hangs_up(){ # (physically open phone, flip simulated) a regular call taken at the ear: closing ends it [M2] [matrix В1 А22]
  lid 180; line_ring; expect "Phone: incoming" 8 && fc tel_answer && expect "Phone: in call" 8 && sleep 1 &&
    fc tel_earpiece && expect "call audio: earpiece" 6 && sleep 1.5 && lid 0 && expect "FakeCaller.*line: HANGUP" 8 && nocard; local r=$?
  fc tel_cancel; return $r; }
o_line_emergency(){ # (physically open phone, flip simulated) a call from an emergency number (an incoming call shown as from [matrix В9]
  # 112 — nothing is dialled, the call exists only in the test messenger), taken at the ear: closing never ends it
  lid 180; POPPKG=$DIALER; POPKEY="$DIALER|"; fc tel_ring --es from 112; expect "Phone: incoming" 8 && fc tel_answer &&
    expect "Phone: in call" 8 && sleep 1 && fc tel_earpiece && expect "call audio: earpiece" 6 && sleep 1.5 && lid 0 &&
    expect "Phone: emergency call — Flip Calls never ends it" 6 && never "FakeCaller.*line: HANGUP" 3; local r=$?
  fc tel_cancel; expect "Phone: call ended" 8; return $r; }
s_probe_waiting(){ # diagnostic, not in ALL: what the dialer, the windows and the audio are during call waiting on the
  # test line (12-24: the review found the call-waiting rule cannot fire as written) — dumps into the run's log
  local d=${SHOTS:-.}/probe-waiting; mkdir -p "$d"
  lid 0; line_ring; expect "Phone: showed the caller card" 8 && sleep 2.5 && swipe_answer && expect "FakeCaller.*line: ANSWER" 6 &&
    expect "Phone: call in progress on the closed phone" 8 && sleep 3 && probe_dump "$d" 1-in-call && line_ring 1 &&
    expect "FakeCaller.*line: ringing \+15555550101" 6 && sleep 3 && probe_dump "$d" 2-waiting; local r=$?
  fc tel_cancel; expect "Phone: call ended" 8; return $r; }
probe_dump(){ local d=$1 n=$2
  $A shell dumpsys notification --noredact | sed -n '/Notification List:/,/attention state:/p' |
    awk '/NotificationRecord\(/{p=/pkg=com.google.android.dialer|pkg=eu.coredo.flipcalls /} p' |
    grep -E "NotificationRecord|key=|channel=|android\.(title|text)=|flags=|category=|fullscreenIntent|mIntercept" > "$d/$n-notif.txt"
  $A shell dumpsys activity activities | grep -E "Display #|ResumedActivity|topResumedActivity|Hist +#[0-9]+:.*(dialer|flipcalls)" > "$d/$n-act.txt"
  $A shell dumpsys audio | grep -E "^ *(mode|Mode)|mMode|setMode|audio mode" | head -8 > "$d/$n-audio.txt"
  $A exec-out screencap -p -d "$COVER_ID" > "$d/$n-cover.png"
  echo "    (dumped $n: $(grep -c NotificationRecord "$d/$n-notif.txt") notifications, $(grep -c ResumedActivity "$d/$n-act.txt") resumed)"; }
s_line_unlocked(){ # (closed, unlocked) a regular call: only the dialer's own pop-up, never our card (О20); the flip still [matrix И4 И6]
  # answers it on opening
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  # Not closed at the ear after it: on the physically closed phone Android moves the call to the speaker at once, and
  # on the speaker closing rightly keeps the call (12-24 13:28:52) — o_line_close_hangs_up proves that on the open phone.
  lid 0; sleep 8; line_ring; expect "Phone: the phone is unlocked and the app shows its own call pop-up" 8 &&
    never "Phone: showed the caller card" 3 && lit_through && one_screen 4 && lid 180 && expect "FakeCaller.*line: ANSWER" 8 &&
    fc tel_cancel && expect "Phone: call ended" 8; }
s_line_unlocked_then_locked(){ # (closed, unlocked) as s_line_unlocked, then the phone locks while it rings (the power [matrix И8]
  # key, the cover's timeout): still exactly one call screen, never two, never none. The dialer's pop-up stays through
  # the lock, with its buttons: up to 2ca5ec5 our card came back under it (12-24 13:35:53, О26). Counted at once after
  # waking: the lock screen turns the cover off again some 8 s after the power key, whatever holds it (14:24:57)
  if keyguard_on; then echo "    (skipped: the closed phone is locked; touch the fingerprint sensor first)"; return 0; fi
  lid 0; sleep 8; line_ring; expect "Phone: the phone is unlocked and the app shows its own call pop-up" 8 &&
    never "Phone: showed the caller card" 2 && $A shell input keyevent 223 && sleep 1.5 &&
    { keyguard_on || { echo "    (skipped: the power key did not lock the phone)"; fc tel_cancel; return 0; }; } &&
    $A shell input keyevent 224 && sleep 1 && shot "$COVER_ID" line_unlocked_then_locked && one_screen 2 &&
    never "Phone: showed the caller card" 5 &&
    fc tel_cancel && expect "Phone: call ended" 8 && nocard; }

ALL="s_unlocked_single s_next_call_same_key s_dialer_like_unlocked s_dialer_like_then_locked s_channel_returns s_test_lease s_line_locked s_line_decline s_line_open_answers s_line_caller_hangs_up s_line_waiting s_line_car s_line_unlocked s_line_unlocked_then_locked s_dnd_then_allowed s_access_off_closed s_restart_ringing s_restart_in_call s_dial_close s_message_nothing s_card_over_app s_vibrate_card s_second_same_app s_signal_like s_telegram_like s_whatsapp_plain s_close_declines s_open_fail_then_close s_retry s_gives_back s_answer_off s_caller_hangs_up s_answered_elsewhere s_ends_in_app s_card_buttons s_card_decline s_two_calls s_back_to_back s_no_ongoing s_repost_after_answer s_half_open s_wobble_answer s_speaker_call s_blink s_two_ringing_open s_two_ringing_close s_late_name s_video_earpiece s_card_mic s_card_open_hint s_card_in_call s_card_in_call_again s_elsewhere_twice s_card_no_ongoing s_in_call_open s_card_tap_nothing s_photo_app s_photo_plain s_photo_none s_moving_call s_volume_silences s_bridge s_bridge_answer s_bridge_sim s_ghost_ignored"
# The scenarios move a simulated flip; on a physically open phone they would put the cover screen on the inner one.
OPEN_ALL="s_open_nothing o_ring_heads_up o_ring_own_screen o_caller_hangs_up o_answered_elsewhere o_ends_in_app o_repost o_close_declines o_close_hangs_up o_simulated_closed o_locked_heads_up o_locked_own_screen o_locked_mic o_wake_mic o_unfold_mic o_line_close_hangs_up o_line_emergency"
if dnd_on && dnd_repeat_ok && [ -z "$NO_DND_PASS" ]; then DND_PASS=1; ALL="$ALL $DND_ALL"
  echo "Do Not Disturb is on ($(dnd_rules)): the test calls ring as a repeat caller, which it lets through"
elif dnd_on; then DND_RUN=1
  for s in "${@:-all}"; do case " $DND_ALL " in *" $s "*) ;; *) echo "Do Not Disturb is on ($(dnd_rules)): it silences the test messenger's calls like any call, and Flip Calls follows it. Run when it is off, or only: $DND_ALL"; exit 2;; esac; done
fi
if physically_open; then OPEN=1; set -- ${@:-$OPEN_ALL}
  for s in "$@"; do case " $OPEN_ALL " in *" $s "*) ;; *) echo "phone is open: $s is a closed-flip scenario, close the phone"; exit 2;; esac; done
else for s in "$@"; do case " $OPEN_ALL " in *" $s "*) echo "phone is closed: $s is for the open phone"; exit 2;; esac; done
fi
# Interrupted or not: the app goes back to the real hinge and test mode goes off.
RINGER0=$(ringer)
trap 'fc lit >/dev/null 2>&1; unwatch; listener_back >/dev/null 2>&1; line_off >/dev/null 2>&1; stop_test >/dev/null 2>&1; ringer_back; rm -f "$WD"' EXIT
trap 'exit 130' INT TERM
$A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true" >/dev/null
sleep 0.5; RUN_M=$(newmark FLIPCHECK-RUN); $A shell log -t FlipCheck "$RUN_M"
for p in answer_on_open hang_up_on_close caller_card keep_on_speaker; do pref $p true; done
line_on
set -- ${@:-$ALL}; NEXT=${1:-}
reset
if [ -n "$DND_PASS" ] && ! dnd_pass; then echo "STOPPED: Do Not Disturb silenced the test call although it lets repeat callers through"; exit 3; fi
[ -n "$DND_PASS" ] && dnd_pass_line
while [ $# -gt 0 ]; do s=$1; shift; NEXT=${1:-}; run "$s" "$s"; done
$A shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on false --ez sensor true" >/dev/null
fc cancel
echo; echo "result: $pass passed, $fail failed ${failed[*]}"
[ $fail = 0 ]
