#!/bin/bash
# Checks of the bench's own oracles on made-up logs, without a phone: a check of the bench that is wrong makes a run
# say "failed" for nothing, or worse "passed" for nothing. Usage: tools/flipcheck-selftest.sh [bench file].
B="${1:-$(dirname "$0")/flipcheck.sh}"
fails=0
ok(){ if [ "$2" = "$3" ]; then echo "✓ $1"; else echo "✗ $1: $3, expected $2"; fails=$((fails+1)); fi; }

# --- popup_with_card: the app's pop-up and our card on the cover at the same time (12-24 11:45, s_repost_after_answer)
eval "$(sed -n '/^popup_with_card(){/,/exit !hit }'"'"'; }/p' "$B")"
POPPKG=testcaller; T0=10:00:00; A=fake
since(){ printf '%s\n' "12-24 10:00:01.000 I/FlipCalls( 1): Test: showed the caller card" \
  "12-24 10:00:05.000 I/FlipCalls( 1): Test: answered on opening (CallStyle)"; }
hu(){ echo "12-24 $1 I/sysui_heads_up_status( 2): [0|$2|1|null|10740,$3]"; }
pwc(){ EV=("$@"); fake(){ printf '%s\n' "${EV[@]}"; }; popup_with_card && echo overlap || echo none; }
P=eu.coredo.flipcalls.testcaller
ok "pop-up while the card is up" overlap "$(pwc "$(hu 10:00:03.000 $P 1)" "$(hu 10:00:04.000 $P 0)")"
ok "pop-up before the card, still up when it came" overlap "$(pwc "$(hu 10:00:00.500 $P 1)" "$(hu 10:00:02.000 $P 0)")"
ok "pop-up never gone" overlap "$(pwc "$(hu 10:00:03.000 $P 1)")"
ok "pop-up after the card went (repost after answering)" none "$(pwc "$(hu 10:00:06.000 $P 1)" "$(hu 10:00:07.000 $P 0)")"
ok "pop-up of a scenario before" none "$(pwc "$(hu 09:59:59.000 $P 1)" "$(hu 09:59:59.500 $P 0)")"
ok "another app's pop-up" none "$(pwc "$(hu 10:00:03.000 com.other 1)")"

# --- vis: the helper exists (s_channel_returns failed on its absence, 12-24 11:23)
grep -q '^vis(){' "$B" && echo "✓ vis is defined" || { echo "✗ vis is not defined"; fails=$((fails+1)); }

# --- every scenario named in the lists exists
n=0; for s in $(grep -E '^ *(ALL|OPEN_ALL|DND_ALL)="' "$B" | sed 's/^ *[A-Z_]*="//; s/".*//' | tr ' ' '\n' | grep -E '^[so]_'); do
  n=$((n+1)); grep -q "^$s()" "$B" || { echo "✗ $s is in a list but not defined"; fails=$((fails+1)); }; done
echo "✓ $n listed scenarios checked for a definition"

# --- every command the bench calls exists: a function of the bench, a shell builtin or keyword, or a program here
# (vis and resync went out by mistake in 25c10c5 and two scenarios failed on them, 12-24)
miss=$(python3 -I - "$B" <<'PY'
import re, sys, shutil, subprocess
src = open(sys.argv[1], encoding="utf-8").read()
# the code with quoted text and comments blanked (a small scan: single quotes, double quotes with escapes, # at a word start)
out, q, i = [], None, 0
while i < len(src):
    c = src[i]
    if q == "'":
        if c == "'": q = None; out.append("''")
        i += 1; continue
    if q == '"':
        if c == "\\": i += 2; continue
        if c == '"': q = None; out.append('""')
        i += 1; continue
    if c == "\\": out.append(src[i:i+2]); i += 2; continue
    if c in "'\"": q = c; i += 1; continue
    if c == "#" and (i == 0 or src[i-1] in " \t\n;"):
        while i < len(src) and src[i] != "\n": i += 1
        continue
    out.append(c); i += 1
code = "".join(out)
defined = set(re.findall(r"(?:^|;)\s*([A-Za-z_][A-Za-z0-9_]*)\(\)\s*\{", src, re.M))
words = set(re.findall(r"(?:^|[;&|{(]|\bthen\b|\bdo\b|\belse\b|\$\()\s*([a-z_][a-z0-9_]*)(?=[\s;)]|$)", code, re.M))
builtin = set(subprocess.run(["bash", "-c", "compgen -bk"], capture_output=True, text=True).stdout.split())
print(" ".join(sorted(w for w in words - defined - builtin - {"in"} if not shutil.which(w))))
PY
)
[ -z "$miss" ] && echo "✓ every command the bench calls is defined" || { echo "✗ not defined anywhere: $miss"; fails=$((fails+1)); }
bash -n "$B" || { echo "✗ syntax"; fails=$((fails+1)); }
[ $fails = 0 ] && echo "all bench self-checks passed" || { echo "$fails failed"; exit 1; }
