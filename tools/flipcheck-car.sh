#!/bin/bash
# Flip Calls in the car, end to end. Android Auto's Desktop Head Unit (the car emulator of the Android SDK) runs on this
# computer and plays the car; the test line rings through the real Phone app; the car's own Answer is pressed — on the
# car's screen and with the steering wheel's call key — and the call must be taken (the test line logs ANSWER).
#
#   tools/flipcheck-car.sh <adb serial>          the phone closed (OPEN=1: the phone open), no call on it
#   SHOTS=<dir>                                  keep the car's screen before and after each press
#
# Once, before the first run:
#   - the emulator: Android SDK Manager → SDK Tools → "Android Auto Desktop Head Unit Emulator" (or the zip
#     desktop-head-unit-<os>_r02.0.zip from dl.google.com/android/repository/) in $ANDROID_HOME/extras/google/auto;
#   - on the phone: Android Auto's settings → tap "Version" 10 times → developer settings; its ⋮ menu → "Start head
#     unit server"; the first connection asks to set up the new car on the phone (once);
#   - the test messenger installed (testcaller/), Flip Calls with notification access.
#
# Why (2026-12-28): on the closed razr the car's Answer did nothing. Android Auto starts the Phone app's own call screen
# for it, on the inner display, which is closed, and Android drops that start ("Cannot launch … on default display",
# result 102). Flip Calls now opens that screen on the cover while the call rings in the car, and the start finds it.
set -u
S=${1:?adb serial}; A="adb -s $S"
DHU_DIR=${ANDROID_HOME:-$HOME/Library/Android/sdk}/extras/google/auto
W=$(mktemp -d -t flipcheck-car); FIFO=$W/dhu.in; LOG=$W/dhu.log; SHOTS=${SHOTS:-}
TAP_ANSWER="207 152"   # the Answer button of the call pop-up on the emulator's 800×480 screen
a(){ perl -e 'alarm 40; exec @ARGV' $A "$@"; }
fc(){ a shell "am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do $*" >/dev/null; }
calls(){ a shell dumpsys telecom | sed -n '/All calls:/,/Active dialing/p' | grep -c "Call TC@\|Call id"; }
ringing(){ a shell dumpsys telecom | sed -n '/Ringing calls:/,/Holding calls:/p' | grep -vc "calls:"; }
dhu(){ echo "$*" >&3; }
DHU_PID=
cleanup(){
  fc tel_cancel; sleep 1; fc tel_unregister
  a shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on false" >/dev/null
  if [ -n "$DHU_PID" ]; then dhu quit 2>/dev/null; sleep 1; kill "$DHU_PID" 2>/dev/null; fi
  exec 3>&- 2>/dev/null; $A forward --remove tcp:5277 >/dev/null 2>&1; rm -rf "$W"; }

[ -x "$DHU_DIR/desktop-head-unit" ] || { echo "no car emulator in $DHU_DIR (see the top of this file)"; exit 2; }
a shell true || { echo "phone $S not reachable"; exit 2; }
[ "$(a shell dumpsys telephony.registry | grep -m1 -o 'mCallState=[0-9]')" = "mCallState=0" ] && [ "$(calls)" = 0 ] ||
  { echo "a call is on the phone: not now"; exit 2; }
a shell dumpsys activity services com.google.android.projection.gearhead | grep -q DeveloperHeadUnitNetworkService ||
  { echo "Android Auto's head unit server is not running (its developer settings, ⋮ → Start head unit server)"; exit 2; }
STATE=$(a shell dumpsys device_state | grep -m1 'mBaseState=' | grep -o "name='[A-Z_]*'")
if [ -z "${OPEN:-}" ] && [ "$STATE" != "name='CLOSED_HALL'" ]; then echo "the phone is not closed ($STATE); OPEN=1 to check it open"; exit 2; fi
trap cleanup EXIT

# The car: the emulator, talking to Android Auto through adb; its console commands come from the pipe.
$A forward tcp:5277 tcp:5277 >/dev/null
mkfifo "$FIFO"; exec 3<>"$FIFO"
( cd "$DHU_DIR" && exec ./desktop-head-unit --adb=5277 <&3 >"$LOG" 2>&1 ) & DHU_PID=$!
for i in $(seq 1 60); do a shell dumpsys telecom | grep -q "PROJECTION SET\] com.google.android.projection.gearhead" && break; sleep 1; done
grep -q "Verify returned: ok" "$LOG" || { echo "the car emulator did not connect:"; tail -5 "$LOG"; exit 1; }
sleep 4   # the car's screen comes up

a shell "am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true" >/dev/null
fc tel_register; sleep 1; a shell telecom set-phone-account-enabled eu.coredo.flipcalls.testcaller/.TestLine flipcheck 0 >/dev/null 2>&1; sleep 1
echo "phone: $STATE, $(a shell dumpsys window | grep -m1 -oE 'isKeyguardShowing=[a-z]+')"

PASS=0; FAIL=0
press(){ # $1 short name (for the pictures), $2 how: key = the steering wheel's call key, tap = Answer on the car's screen; $3 said
  local t; t=$(a shell 'date "+%m-%d %H:%M:%S.000"' | tr -d '\r')
  fc tel_ring; for i in $(seq 1 16); do [ "$(ringing)" -gt 0 ] && break; sleep 0.5; done; sleep 2.5
  [ -n "$SHOTS" ] && { dhu "screenshot $SHOTS/car-$1-ringing.png"; sleep 1.5; }
  if [ "$2" = key ]; then dhu keycode call; else dhu "tap $TAP_ANSWER"; fi
  local ok=; for i in $(seq 1 16); do
    a shell "logcat -d -v time -T '$t' -s FakeCaller:I" | grep -q "line: ANSWER" && { ok=1; break; }; sleep 0.5; done
  [ -n "$SHOTS" ] && { sleep 1; dhu "screenshot $SHOTS/car-$1-after.png"; sleep 1.5; }
  if [ -n "$ok" ]; then echo "  ✓ $3: answered"; PASS=$((PASS+1)); else echo "  ✗ $3: not answered"; FAIL=$((FAIL+1)); fi
  { a shell "logcat -d -v time -T '$t' -s FlipCalls:I" | grep -E "Phone: (ringing in the car|showed the caller card|answered)"
    a shell "logcat -d -v time -T '$t' -s ActivityTaskManager:W" | grep "Cannot launch.*InCallActivity"; } | cut -c19- | sed 's/^/      /'
  fc tel_cancel; for i in $(seq 1 10); do [ "$(calls)" = 0 ] && break; sleep 1; done; sleep 2; }
press screen tap "Answer on the car's screen"
press wheel key "the steering wheel's call key"
echo "car: $PASS answered, $FAIL not"
[ "$FAIL" = 0 ]
