#!/usr/bin/env bash
# test-hooks.sh — every guard, and every other check that decides something, in BOTH directions.
# A guard never observed failing is a comment.
#
# Each case asserts BOTH that the guard fires on a real violation AND that it stays silent on the
# legitimate case. The second half is the one that matters most: `check-must-not-fire-on-a-clean-tree`
# calls the always-fires failure the more dangerous one, because it looks like protection while training
# the reader to skim past it.
#
# JSON payloads are built with python, never `echo`. An early run of these controls used `echo` with \n
# inside the string, zsh interpreted the escape, the payload stopped being valid JSON, and three guards
# read as silently passing when they had never been reached.

set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.." || exit 2
HOOKS="scripts/hooks"
PASS=0; FAIL=0

payload() { python3 -c "import json,sys; print(json.dumps(json.loads(sys.argv[1])))" "$1"; }

# THREE OUTCOMES, NOT TWO. The first version read empty stdout as `allow` and any stdout as `deny`, with
# stderr sent to /dev/null and the exit status never looked at. A guard that CRASHED therefore passed every
# single allow control, and a traceback printed to stdout would have passed a deny control — the silent
# third answer that `validation-discipline` FACT: silent-empty-traps says always collapses into "no".
# `error` is that third answer, given a name so it can fail. A deny is only a deny when the JSON says so.
assert_at() {
    local dir="$1" name="$2" want="$3" hook="$4" json="$5"
    local out rc got err="$STDERR"
    out=$(payload "$json" | "$dir/$hook" 2>"$err"); rc=$?
    if [ "$rc" -ne 0 ] || [ -s "$err" ]; then
        got="error"
    elif [ -z "$out" ]; then
        got="allow"
    elif printf '%s' "$out" | python3 -c '
import json, sys
try:
    decision = json.load(sys.stdin)["hookSpecificOutput"]["permissionDecision"]
except Exception:
    sys.exit(1)
sys.exit(0 if decision == "deny" else 1)
'; then
        got="deny"
    else
        got="error"
    fi
    if [ "$got" = "$want" ]; then
        PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$name" "$got"
    else
        FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted %s, got %s\n' "$name" "$want" "$got"
        [ -s "$err" ] && sed 's/^/          /' "$err"
    fi
}

# assert <name> <deny|allow> <hook> <json>          — run against this checkout, wherever it happens to be
assert()      { assert_at "$HOOKS" "$@"; }
# assert_branch <name> <deny|allow> <hook> <json>   — run against a throwaway repository that is ON A
# BRANCH, so the answer does not depend on where this checkout is standing
assert_branch() { assert_at "$ON_BRANCH" "$@"; }
# assert_main <name> <deny|allow> <hook> <json>     — run against the throwaway repository that is on main
assert_main() { assert_at "$ON_MAIN" "$@"; }

BRANCH=$(git rev-parse --abbrev-ref HEAD)
echo "Guard controls (branch: $BRANCH)"
echo

# THE DENY HALVES USED TO BE UNREACHABLE FROM A BRANCH, and the suite printed a note saying so. That left
# the blocking behaviour of two guards never once observed, which is precisely the state this file exists
# to prevent: a guard is silent when it allows, so an unexercised deny half is indistinguishable from a
# broken one.
#
# The fix is NOT a test seam. Making `branch()` settable would ship an unlogged bypass anyone could reach
# (validation-discipline RULE: a-test-seam-on-a-GUARD-is-a-bypass). Instead, build a throwaway git
# repository whose current branch really is `main`, copy the guards into it, and run them there. Both
# guards derive their repository root from their own `__file__`, so the copy reads the throwaway repo and
# the SHIPPED BYTES are what gets exercised — no source modification anywhere.
# NOTHING IS ALLOCATED BEFORE THE TRAP THAT REMOVES IT. Two earlier versions fixed this one resource at
# a time — first the scratch index in change-digest.sh, then the plan file here — and each left the
# resources allocated on the lines either side of it. The ordering is a property of the BLOCK, so every
# name is declared empty first, the cleanup is armed once, and allocation happens after. A `[ -n ... ]`
# guard on each means an interruption between any two lines removes exactly what exists.
# EVERY `mktemp` IN THIS FILE, enumerated with `grep mktemp` rather than from the block I happened to be
# editing. The previous version registered the six in this block and left four allocated hundreds of
# lines later, each removed only on its own success path — so an interruption before that line leaked it.
MAINREPO=""; STDERR=""; EDITPLAN=""; DIG_DIR=""; NOHOOKS=""; BRANCHREPO=""; DWT_REPO=""; UNGUARDED=""
GATE_EXP=""; GATE_PAY=""; VICTIM=""; STAGE_B=""; STAGE_A=""
HOOKREPO=""; REMOTE_W=""; NOHOOKS_B=""; DIG_REPO=""; SM_REPO=""; SM_FN=""; SM_SUB=""; SM_NEST=""
RR_FN=""; RR_TMP=""; CODEX_GATE_REPO=""; UNGUARDED_CODEX=""; GLOBAL_GATE_REPO=""
SENTINEL=/tmp/.ew-android-issue-9901-context-read
# A plan basename long enough that its recovery path exceeds the 255-byte filename limit, so the
# preservation write fails for a real reason rather than a simulated one.
LONGNAME="issue-9902-$(python3 -c 'print("n"*240)').md"
SCOPE=$(python3 -c "import hashlib,os;print(hashlib.sha256(os.getcwd().encode()).hexdigest()[:12])")

cleanup() {
    [ -n "$MAINREPO" ]   && rm -rf "$MAINREPO" "$MAINREPO.git"
    [ -n "$BRANCHREPO" ] && rm -rf "$BRANCHREPO"
    [ -n "$HOOKREPO" ]   && rm -rf "$HOOKREPO"
    [ -n "$REMOTE_W" ]   && rm -rf "$REMOTE_W"
    [ -n "$DIG_REPO" ]   && rm -rf "$DIG_REPO"
    # NEVER a `scripts/.digest-control-*` glob here: it would take a concurrent run's directory too.
    [ -n "$DIG_DIR" ]    && rm -rf "$DIG_DIR"
    [ -n "$NOHOOKS" ]    && rm -rf "$NOHOOKS"
    [ -n "$DWT_REPO" ] && rm -rf "$DWT_REPO"
    [ -n "$SM_REPO" ] && rm -rf "$SM_REPO"
    [ -n "$SM_FN" ] && rm -rf "$SM_FN"
    [ -n "$SM_SUB" ] && rm -rf "$SM_SUB"
    [ -n "$SM_NEST" ] && rm -rf "$SM_NEST"
    [ -n "$RR_FN" ] && rm -rf "$RR_FN"
    [ -n "$RR_TMP" ] && rm -rf "$RR_TMP"
    [ -n "$CODEX_GATE_REPO" ] && rm -rf "$CODEX_GATE_REPO"
    [ -n "$UNGUARDED_CODEX" ] && rm -rf "$UNGUARDED_CODEX"
    [ -n "$GLOBAL_GATE_REPO" ] && rm -rf "$GLOBAL_GATE_REPO"
    [ -n "$NOHOOKS_B" ]  && rm -rf "$NOHOOKS_B"
    [ -n "$STDERR" ]     && rm -rf "$STDERR"   # -rf for every mktemp resource, so the check can require it
    [ -n "$EDITPLAN" ]   && rm -f "$EDITPLAN"
    [ -n "$GATE_EXP" ]   && rm -rf "$GATE_EXP"   # -rf for every mktemp resource, as the check requires
    [ -n "$UNGUARDED" ]  && rm -rf "$UNGUARDED"  # the hook copy with the #177 check removed
    [ -n "$GATE_PAY" ]   && rm -rf "$GATE_PAY"
    [ -n "$VICTIM" ]     && rm -rf "$VICTIM"
    [ -n "$STAGE_B" ]    && rm -rf "$STAGE_B"
    [ -n "$STAGE_A" ]    && rm -rf "$STAGE_A"
    # Named in full, never globbed: a `/tmp/.ew-android-*` glob would take a concurrent run's draft.
    rm -f "$SENTINEL" \
        "/tmp/.ew-android-$SCOPE-issue-9901-2026-01-01-control.md.blocked-draft.md"
    # $LONGNAME's draft path is deliberately too long to exist, so removing it only prints an
    # error at exit. Its absence is the assertion, not something to clean up.
    return 0
}
trap cleanup EXIT

MAINREPO=$(mktemp -d) || exit 2
# Deliberately OUTSIDE $MAINREPO: session-end-check.sh is asserted against that repository being CLEAN,
# and a stray file inside it would make the clean control impossible to reach.
STDERR=$(mktemp) || exit 2

# A plan file under a FIXED name would overwrite and then delete a real file of that name, so it must
# only ever create something nothing else owns.
#
# NOT `mktemp`, and the reason is a defect this suite left in the working tree: BSD mktemp requires the
# X's at the END of the template, and the plan-gate regex requires the name to end in `.md`. Given
# `...-XXXXXX.md` it created a file called exactly that, and an early exit left a literal `XXXXXX` file
# behind.
EDITPLAN_CANDIDATE="docs/feature-requests/issue-9902-2026-01-01-control-$$-$RANDOM.md"
[ -e "$EDITPLAN_CANDIDATE" ] && exit 2
EDITPLAN="$EDITPLAN_CANDIDATE"
: > "$EDITPLAN" || exit 2

# Every setup step is checked. A half-built repository makes controls fail for a reason that has nothing
# to do with the guards, which is the slowest kind of red to read.
git init -q -b main "$MAINREPO" || exit 2
[ "$(git -C "$MAINREPO" symbolic-ref --short HEAD)" = "main" ] || exit 2
mkdir -p "$MAINREPO/scripts/hooks" "$MAINREPO/app/src/main" || exit 2
cp "$HOOKS"/*.py "$HOOKS"/session-end-check.sh "$MAINREPO/scripts/hooks/" || exit 2
git -C "$MAINREPO" -c user.email=t@t -c user.name=t commit -q --allow-empty -m base || exit 2
ON_MAIN="$MAINREPO/scripts/hooks"

# THE ALLOW HALF NEEDS ITS OWN REPOSITORY TOO, and the reason is a defect this suite caught on the day
# the branch merged. `assert` ran against THIS checkout, so "a ship-path edit on a branch is allowed"
# passed only while the checkout happened to be on a branch — and went red the moment the work landed on
# `main`. A control whose answer depends on where you are standing is not a control.
BRANCHREPO=$(mktemp -d) || exit 2
git init -q -b main "$BRANCHREPO" || exit 2
mkdir -p "$BRANCHREPO/scripts/hooks" "$BRANCHREPO/app/src/main" || exit 2
cp "$HOOKS"/*.py "$BRANCHREPO/scripts/hooks/" || exit 2
git -C "$BRANCHREPO" -c user.email=t@t -c user.name=t commit -q --allow-empty -m base || exit 2
git -C "$BRANCHREPO" checkout -q -b work || exit 2
[ "$(git -C "$BRANCHREPO" rev-parse --abbrev-ref HEAD)" = "work" ] || exit 2
ON_BRANCH="$BRANCHREPO/scripts/hooks"

echo "check-protected-paths.py — edit time"
assert_branch "ship-path edit on a branch"     allow check-protected-paths.py '{"tool_input":{"file_path":"app/src/main/Foo.kt"}}'
assert_main "ship-path edit on main"           deny  check-protected-paths.py '{"tool_input":{"file_path":"app/src/main/Foo.kt"}}'
assert_main "Room schema on main"              deny  check-protected-paths.py '{"tool_input":{"file_path":"app/schemas/1.json"}}'
assert_main "submodule pointer on main"        deny  check-protected-paths.py '{"tool_input":{"file_path":".gitmodules"}}'
assert_main "the ignore file on main"          deny  check-protected-paths.py '{"tool_input":{"file_path":".gitignore"}}'
assert_main "local-only path on main"          allow check-protected-paths.py '{"tool_input":{"file_path":"docs/internal/x.md"}}'
assert_main "the benchmark is not a ship path" allow check-protected-paths.py '{"tool_input":{"file_path":"accelerator-benchmark/src/main/B.kt"}}'
echo

echo "command-safety.py — the shell writes, which no git hook can see"
assert_branch "an ordinary read command"       allow command-safety.py '{"tool_input":{"command":"git status --short"}}'
assert_main "an ordinary read command"         allow command-safety.py '{"tool_input":{"command":"git status --short"}}'
assert_main "heredoc into a ship path on main" deny  command-safety.py '{"tool_input":{"command":"cat > app/src/main/Foo.kt <<EOF"}}'
assert_main "append into a ship path on main"  deny  command-safety.py '{"tool_input":{"command":"echo x >> app/src/main/Foo.kt"}}'
assert_main "the >| redirection on main"       deny  command-safety.py '{"tool_input":{"command":"echo x >| app/src/main/Foo.kt"}}'
assert_main "tee into a ship path on main"     deny  command-safety.py '{"tool_input":{"command":"printf x | tee app/src/main/Foo.kt"}}'
assert_main "sed -i into a ship path on main"  deny  command-safety.py '{"tool_input":{"command":"sed -i \"\" s/a/b/ app/src/main/AndroidManifest.xml"}}'
assert_main "sed -i.bak into a ship path"      deny  command-safety.py '{"tool_input":{"command":"sed -i.bak s/a/b/ app/src/main/Foo.kt"}}'
assert_main "a bare & starts a new command"    deny  command-safety.py '{"tool_input":{"command":"ls & echo x > app/src/main/Foo.kt"}}'
assert_main "env wrapping a real tee"          deny  command-safety.py '{"tool_input":{"command":"env FOO=1 tee app/src/main/Foo.kt"}}'
assert_main "write to a local-only path"       allow command-safety.py '{"tool_input":{"command":"cat > docs/internal/x.md <<EOF"}}'
# The false-positive half, which decides whether a guard survives contact with ordinary work.
assert_main "a quoted redirect is not a write" allow command-safety.py '{"tool_input":{"command":"printf %s \"see > app/src/main/Foo.kt\""}}'
assert_main "a later pipeline stage"           allow command-safety.py '{"tool_input":{"command":"printf x | tee /tmp/log | cat app/src/main/Foo.kt"}}'
assert_main "printing the word tee"            allow command-safety.py '{"tool_input":{"command":"printf %s tee app/src/main/Foo.kt"}}'
assert_main "a newline inside quotes"          allow command-safety.py '{"tool_input":{"command":"printf \"a\nb\" app/src/main/Foo.kt"}}'
# `--no-verify` is denied on EVERY branch, because skipping a hook is never the fix for what it says.
assert_branch "--no-verify on a branch"        deny  command-safety.py '{"tool_input":{"command":"git commit --no-verify -m x"}}'
assert_main "--no-verify on main"              deny  command-safety.py '{"tool_input":{"command":"git commit --no-verify -m x"}}'
assert_branch "an ordinary commit on a branch" allow command-safety.py '{"tool_input":{"command":"git commit -m x"}}'
echo

# A Gradle connected-test task UNINSTALLS the app, which takes both models, the history, the custom words
# and the hand-granted permissions with it. Measured on the S26 2026-08-30 and again 2026-08-31.
# Denied on EVERY branch: the branch is not the protection here, the phone is.
assert_branch "connected test, default target"  deny  command-safety.py '{"tool_input":{"command":"./gradlew :app:connectedDebugAndroidTest"}}'
assert_main   "connected test on main"          deny  command-safety.py '{"tool_input":{"command":"./gradlew :app:connectedDebugAndroidTest"}}'
assert_branch "the unqualified task name"       deny  command-safety.py '{"tool_input":{"command":"./gradlew connectedAndroidTest"}}'
assert_branch "connectedCheck runs them too"    deny  command-safety.py '{"tool_input":{"command":"./gradlew :app:connectedCheck"}}'
assert_branch "with a runner argument"          deny  command-safety.py '{"tool_input":{"command":"./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.envi.wispr.history.TranscriptRepositoryTest"}}'
assert_branch "aimed at the founder phone"      deny  command-safety.py '{"tool_input":{"command":"ANDROID_SERIAL=100.94.206.47:5555 ./gradlew :app:connectedDebugAndroidTest"}}'
assert_branch "hidden behind a && "             deny  command-safety.py '{"tool_input":{"command":"./gradlew :app:assembleDebug && ./gradlew :app:connectedDebugAndroidTest"}}'
# The guard is a ROAD, not a wall: on a throwaway emulator there is nothing to lose, so it still runs.
assert_branch "the emulator target is allowed"  allow command-safety.py '{"tool_input":{"command":"ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest"}}'
# Controls in the allow direction, because a guard that fires on correct work trains the reader past it.
assert_branch "the ordinary unit-test gate"     allow command-safety.py '{"tool_input":{"command":"./gradlew :app:testDebugUnitTest"}}'
assert_branch "assembling the test APK"         allow command-safety.py '{"tool_input":{"command":"./gradlew :app:assembleDebugAndroidTest"}}'
assert_branch "am instrument, the way to run"   allow command-safety.py '{"tool_input":{"command":"adb shell am instrument -w -e class com.envi.wispr.history.TranscriptRepositoryTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner"}}'
assert_branch "printing the task name"          allow command-safety.py '{"tool_input":{"command":"printf %s connectedAndroidTest"}}'
assert_branch "wrapped in bash"                 deny  command-safety.py '{"tool_input":{"command":"bash ./gradlew :app:connectedDebugAndroidTest"}}'
assert_branch "wrapped in sh -c is still bash"  deny  command-safety.py '{"tool_input":{"command":"sh ./gradlew connectedAndroidTest"}}'
assert_branch "--dry-run executes nothing"      allow command-safety.py '{"tool_input":{"command":"./gradlew --dry-run :app:connectedDebugAndroidTest"}}'
assert_branch "a wrapper keeps gradle's flags"  allow command-safety.py '{"tool_input":{"command":"bash ./gradlew --dry-run :app:connectedDebugAndroidTest"}}'
# NAMED FALSE POSITIVE, asserted so it is a decision and not a surprise: `help --task <name>` runs
# nothing, and denying it is the cheap side of a trade whose other side is a wiped phone.
assert_branch "help --task is denied, named"    deny  command-safety.py '{"tool_input":{"command":"./gradlew help --task connectedDebugAndroidTest"}}'
echo

echo "command-safety.py — one front door onto the device (#177): raw driving is refused, every read stays open"
assert_branch "adb shell input tap"             deny  command-safety.py '{"tool_input":{"command":"adb shell input tap 540 1200"}}'
assert_branch "with a serial, uiautomator dump" deny  command-safety.py '{"tool_input":{"command":"adb -s emulator-5554 shell uiautomator dump /sdcard/x.xml"}}'
assert_branch "screencap"                       deny  command-safety.py '{"tool_input":{"command":"adb shell screencap -p /sdcard/s.png"}}'
assert_branch "the emulator console"            deny  command-safety.py '{"tool_input":{"command":"adb -s emulator-5554 emu avd hostmicoff"}}'
assert_branch "the \$ADB variable"               deny  command-safety.py '{"tool_input":{"command":"$ADB shell input text 1234"}}'
assert_branch "the \${ADB} variable"             deny  command-safety.py '{"tool_input":{"command":"${ADB} -s emulator-5554 shell input keyevent KEYCODE_ENTER"}}'
assert_branch "a full path to adb"              deny  command-safety.py '{"tool_input":{"command":"~/Android/sdk/platform-tools/adb shell input swipe 1 2 3 4"}}'
assert_branch "one quoted shell word"           deny  command-safety.py '{"tool_input":{"command":"adb shell \"input tap 1 2\""}}'
assert_branch "grpcurl at the emulator"         deny  command-safety.py '{"tool_input":{"command":"grpcurl -plaintext -d @ localhost:8554 android.emulation.control.EmulatorController/injectAudio < p.jsonl"}}'
assert_branch "hidden behind a &&"              deny  command-safety.py '{"tool_input":{"command":"adb logcat -c && adb shell input tap 1 2"}}'
# Controls in the allow direction: the road has to stay open or the reader routes around the wall.
assert_branch "reading the log"                 allow command-safety.py '{"tool_input":{"command":"adb -s emulator-5554 logcat -d | grep insertion"}}'
assert_branch "dumpsys"                         allow command-safety.py '{"tool_input":{"command":"adb shell dumpsys window windows"}}'
assert_branch "installing a build"              allow command-safety.py '{"tool_input":{"command":"adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk"}}'
assert_branch "listing packages"                allow command-safety.py '{"tool_input":{"command":"adb shell pm list packages"}}'
assert_branch "listing devices"                 allow command-safety.py '{"tool_input":{"command":"adb devices"}}'
assert_branch "getprop"                         allow command-safety.py '{"tool_input":{"command":"$ADB shell getprop sys.boot_completed"}}'
assert_branch "a screen recording"              allow command-safety.py '{"tool_input":{"command":"adb shell screenrecord --time-limit 10 /sdcard/r.mp4"}}'
assert_branch "grpcurl listing the service"     allow command-safety.py '{"tool_input":{"command":"grpcurl -plaintext localhost:8554 list android.emulation.control.EmulatorController"}}'
assert_branch "grpcurl describing the service"  allow command-safety.py '{"tool_input":{"command":"grpcurl -plaintext localhost:8554 describe android.emulation.control.EmulatorController"}}'
assert_branch "a read verb beside a method target" deny command-safety.py '{"tool_input":{"command":"grpcurl -plaintext -authority describe localhost:8554 android.emulation.control.EmulatorController/setMicrophoneState"}}'
assert_branch "the harness itself"              allow command-safety.py '{"tool_input":{"command":"python3 scripts/uat/wispr_eyes.py look"}}'
assert_branch "printing the word input"         allow command-safety.py '{"tool_input":{"command":"printf %s \"adb shell input tap\""}}'
# THE GUARD REMOVED (validation-discipline RULE: a-guard-control-needs-the-guard-REMOVED): the same
# command against a copy of the hook whose new check is gone must be ALLOWED, so the deny rows above are
# the check's doing and not some other check's.
UNGUARDED=$(mktemp -d) || exit 2
mkdir -p "$UNGUARDED/scripts/hooks" || exit 2
cp "$HOOKS"/*.py "$UNGUARDED/scripts/hooks/" || exit 2
git -C "$UNGUARDED" init -q -b work || exit 2
python3 - "$UNGUARDED/scripts/hooks/command-safety.py" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1]); s = p.read_text()
s = s.replace("    try:\n        check_raw_device_driving(segments)\n", "    try:\n        pass\n", 1)
p.write_text(s)
PY
assert_at "$UNGUARDED/scripts/hooks" "with the check removed, input tap is allowed" allow command-safety.py '{"tool_input":{"command":"adb shell input tap 540 1200"}}'
# THE CHECK CRASHING fails OPEN AND SILENT: exit 0, no decision, nothing on stderr (the suite reads a
# traceback as `error`).
python3 - "$UNGUARDED/scripts/hooks/command-safety.py" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1]); s = p.read_text()
s = s.replace("    try:\n        pass\n", "    try:\n        raise RuntimeError('forced')\n", 1)
p.write_text(s)
PY
assert_at "$UNGUARDED/scripts/hooks" "a crashing check fails open and silent" allow command-safety.py '{"tool_input":{"command":"adb shell input tap 540 1200"}}'
echo

echo "command-safety.py — check_codex_review_gate (anti-Hydra & Round 2+ triage)"
CODEX_GATE_REPO=$(mktemp -d) || exit 2
mkdir -p "$CODEX_GATE_REPO/scripts/hooks" "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr" \
    "$CODEX_GATE_REPO/docs/feature-requests" "$CODEX_GATE_REPO/run" || exit 2
cp "$HOOKS"/*.py "$CODEX_GATE_REPO/scripts/hooks/" || exit 2
chmod +x "$CODEX_GATE_REPO/scripts/hooks/command-safety.py" || exit 2
printf '__pycache__/\n*.pyc\nrun/\n' > "$CODEX_GATE_REPO/.gitignore" || exit 2
printf 'rootProject.name = "EnviousWispr"\n' > "$CODEX_GATE_REPO/settings.gradle.kts" || exit 2
git -C "$CODEX_GATE_REPO" init -q -b main || exit 2
git -C "$CODEX_GATE_REPO" config user.email "t@t" || exit 2
git -C "$CODEX_GATE_REPO" config user.name "t" || exit 2
printf 'class Planned {\n    fun ok() = 1\n}\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "base" >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" update-ref refs/remotes/origin/main HEAD || exit 2

git -C "$CODEX_GATE_REPO" checkout -q -b feat/101-lean >/dev/null 2>&1 || exit 2
cat > "$CODEX_GATE_REPO/docs/feature-requests/issue-101-2026-12-12-lean.md" <<'EOF'
# Feature Plan
User Rubric: N/A — internal test fixture
**Lane:** Code
## 10. File-Level Implementation Plan
- `app/src/main/java/com/envi/wispr/Planned.kt` & `Sibling.kt`
## 13. Acceptance Criteria
**Target:** Peak UID RssAnon+VmSwap under 1,192 MiB on 6 GB emulator
## 13b. Known limits
- Cold model reload takes 102 ms (measured).
EOF
printf 'class Planned {\n    fun ok() = 2\n}\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
printf 'class Sibling\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Sibling.kt" || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "feat: lean planned change" >/dev/null 2>&1 || exit 2

cg_json() {
    python3 -c 'import json,sys; print(json.dumps({"cwd": sys.argv[1], "tool_input": {"command": sys.argv[2]}}))' \
        "$CODEX_GATE_REPO" "$1"
}
assert_cg() { assert_at "$CODEX_GATE_REPO/scripts/hooks" "$1" "$2" command-safety.py "$(cg_json "$3")"; }

# 1. Clean Round 1 review, non-review commands, and quoted punctuation (`printf '%s\n' '|;' codex review`) allow.
assert_cg "Round 1 clean committed branch review" allow \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "ordinary probe exec is untouched" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/probe-r2.txt exec --sandbox read-only"
printf '// dirty for quoted-punctuation check\n' >> "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
assert_cg "quoted punctuation in printf does not fabricate codex review" allow \
    "printf '%s\n' '|;' codex review"
git -C "$CODEX_GATE_REPO" checkout -q -- app/src/main/java/com/envi/wispr/Planned.kt || exit 2

# 2. Dirty working tree denied on `codex review --base` (including leading `2>&1`, `&> log`, and `$'...'` env),
#    allowed on `--uncommitted` and `.validation/` scratch.
printf '// uncommitted edit\n' >> "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
assert_cg "dirty working tree on codex review --base" deny \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with leading 2>&1 redirect" deny \
    "printf '' | 2>&1 ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with spaced 2>& 1 redirect" deny \
    "printf '' | 2>& 1 ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with clobber 2>| /dev/null redirect" deny \
    "printf '' | 2>| /dev/null ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with leading &> file redirect" deny \
    "printf '' | &> $CODEX_GATE_REPO/run/rev.log ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with ANSI-C $'it\\'s' env prefix" deny \
    "printf '' | NOTE=\$'it\\'s ready' ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
assert_cg "dirty working tree with --uncommitted" allow \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --uncommitted"
git -C "$CODEX_GATE_REPO" checkout -q -- app/src/main/java/com/envi/wispr/Planned.kt || exit 2
mkdir -p "$CODEX_GATE_REPO/.validation/runs/1" && printf 'ok\n' > "$CODEX_GATE_REPO/.validation/runs/1/note.txt"
assert_cg "untracked .validation/ scratch does not trip dirty check" allow \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
rm -rf "$CODEX_GATE_REPO/.validation"

# 3. Unplanned production file outside active plan §10 denied; Scope-exception unlocks.
printf 'class Unplanned\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Unplanned.kt" || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "add unplanned prod file" >/dev/null 2>&1 || exit 2
assert_cg "unplanned production file outside plan section 10" deny \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
git -C "$CODEX_GATE_REPO" commit -q --amend -m $'add unplanned prod file\n\nScope-exception: shared helper required by Planned.kt' >/dev/null 2>&1 || exit 2
assert_cg "Scope-exception unlocks unplanned production file" allow \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
git -C "$CODEX_GATE_REPO" reset -q --hard HEAD~1 >/dev/null 2>&1 || exit 2

# Planned git mv rename and multi-plan parent + amendment resolution must not false-block §10 scope.
cat > "$CODEX_GATE_REPO/docs/feature-requests/issue-101-2026-12-13-amendment.md" <<'EOF'
# Amendment Plan
GitHub issue: `#101`. Status: APPROVED. Parent plan: `issue-101-2026-12-12-lean.md`.
User Rubric: N/A — internal test fixture
**Lane:** Code
## 10. File-Level Implementation Plan
- `app/src/main/java/com/envi/wispr/RenamedSibling.kt`
## 13. Acceptance Criteria
**Target:** Peak UID RssAnon+VmSwap under 1,192 MiB on 6 GB emulator
## 13b. Known limits
- None.
EOF
git -C "$CODEX_GATE_REPO" mv app/src/main/java/com/envi/wispr/Sibling.kt app/src/main/java/com/envi/wispr/RenamedSibling.kt || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "rename sibling under amendment plan" >/dev/null 2>&1 || exit 2
assert_cg "planned git mv rename across parent + amendment plan" allow \
    "printf '' | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r1-review.txt review --base origin/main"
git -C "$CODEX_GATE_REPO" reset -q --hard HEAD~1 >/dev/null 2>&1 || exit 2

# 4. Round 2+ finding-triage & Anti-Hydra new-mechanism block.
printf 'round 1 output\n' > "$CODEX_GATE_REPO/run/lean-r1-review.txt.last" || exit 2
# Rejecting all R1 findings as HYPOTHETICAL in adjudication.md with NO new code commit must ALLOW Round 2
# (even though the original feature commit added Sibling.kt).
cat > "$CODEX_GATE_REPO/run/adj.md" <<'EOF'
- R1-1: HYPOTHETICAL - `fun <State : RecorderState>` race recorded under Known limits.
EOF
assert_cg "Round 2 verify with no new commit and HYPOTHETICAL adjudication" allow \
    "cat p.md | CODEX_ADJUDICATION_FILE=$CODEX_GATE_REPO/run/adj.md ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
cat > "$CODEX_GATE_REPO/run/prose-only.md" <<'EOF'
We checked the logs and confirmed there is no reproducible crash on startup.
EOF
assert_cg "Round 2 prose mentioning 'no reproducible crash' is NOT triage" deny \
    "cat p.md | CODEX_ADJUDICATION_FILE=$CODEX_GATE_REPO/run/prose-only.md ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

printf 'class Planned {\n    fun ok() = 3\n}\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "fix review nit without triage" >/dev/null 2>&1 || exit 2
assert_cg "Round 2 without Finding-triage" deny \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
assert_cg "Round 2 multiline semicolon+newline still gated" deny \
    $'git status;\ncat p.md | ~/.claude/bin/codex-run '"$CODEX_GATE_REPO"$'/run/lean-r2-verify.txt exec --sandbox read-only'
assert_cg "Round 2 refuter exec stays exempt" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-refuter-r2.txt exec --sandbox read-only"

# Guard-removed control (validation-discipline RULE: a-guard-control-needs-the-guard-REMOVED) + crash fail-open.
UNGUARDED_CODEX=$(mktemp -d) || exit 2
mkdir -p "$UNGUARDED_CODEX/scripts/hooks" || exit 2
cp "$HOOKS"/*.py "$UNGUARDED_CODEX/scripts/hooks/" || exit 2
chmod +x "$UNGUARDED_CODEX/scripts/hooks/command-safety.py" || exit 2
python3 - "$UNGUARDED_CODEX/scripts/hooks/command-safety.py" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1]); s = p.read_text()
assert "        check_codex_review_gate(segments, command, payload)\n" in s
s = s.replace("        check_codex_review_gate(segments, command, payload)\n", "        pass\n", 1)
p.write_text(s)
PY
assert_at "$UNGUARDED_CODEX/scripts/hooks" "with check_codex_review_gate removed, Round 2 untriaged allows" allow command-safety.py \
    "$(cg_json "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only")"
python3 - "$UNGUARDED_CODEX/scripts/hooks/command-safety.py" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1]); s = p.read_text()
s = s.replace("        pass\n", "        raise RuntimeError('forced codex gate failure')\n", 1)
p.write_text(s)
PY
assert_at "$UNGUARDED_CODEX/scripts/hooks" "crashing check_codex_review_gate fails open and silent" allow command-safety.py \
    "$(cg_json "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only")"

# Trivial HYPOTHETICAL guard (<=40 lines, 0 new prod files) allows; REPRODUCIBLE fix allows;
# HYPOTHETICAL adding >40 prod lines is denied (Anti-Hydra block).
git -C "$CODEX_GATE_REPO" commit -q --amend -m $'fix null callback\n\nFinding-triage: HYPOTHETICAL - trivial null check prevents silent drop' >/dev/null 2>&1 || exit 2
assert_cg "Round 2 small HYPOTHETICAL silent-failure guard (<=40 lines)" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

python3 -c 'print("class Planned {\n" + "".join(f"    val f{i} = {i}\n" for i in range(45)) + "}")' \
    > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am $'add giant state machine\n\nFinding-triage: HYPOTHETICAL - multi-fault race if binder dies mid-stop' >/dev/null 2>&1 || exit 2
assert_cg "Anti-Hydra: HYPOTHETICAL commit adding >40 prod lines" deny \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

git -C "$CODEX_GATE_REPO" commit -q --amend -m $'fix double-tap stop race\n\nFinding-triage: REPRODUCIBLE - user double-taps stop button within 200ms' >/dev/null 2>&1 || exit 2
assert_cg "Round 2 REPRODUCIBLE commit (>40 prod lines allowed)" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

# Record reviewed_sha before the 60-line REPRODUCIBLE fix, then add a 1-line HYPOTHETICAL fix commit on top:
# per-commit walk must allow the 60-line REPRODUCIBLE commit + 1-line HYPOTHETICAL commit!
PRE_FIX_SHA=$(git -C "$CODEX_GATE_REPO" rev-parse HEAD~1)
printf '{"exit_code":0,"head_sha_after":"%s"}\n' "$PRE_FIX_SHA" > "$CODEX_GATE_REPO/run/lean-r1-review.txt.meta.json"
printf '// 1-line hypothetical guard\n' >> "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am $'1-line null guard\n\nFinding-triage: HYPOTHETICAL - fun <Input : RecorderState> silent callback check' >/dev/null 2>&1 || exit 2
assert_cg "60-line REPRODUCIBLE commit + 1-line HYPOTHETICAL commit both allow" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

# Table `Class rationale` column mentioning REPRODUCIBLE cannot override `Class` column saying HYPOTHETICAL,
# AND an earlier classified commit cannot let a later unclassified production fix commit through without adjudication!
printf '// second untriaged prod commit\n' >> "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "address review - move session reset into callback" >/dev/null 2>&1 || exit 2
assert_cg "second unclassified post-review prod commit is denied" deny \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
git -C "$CODEX_GATE_REPO" reset -q --hard HEAD~1 >/dev/null 2>&1 || exit 2

cat > "$CODEX_GATE_REPO/run/table-hypo.md" <<'EOF'
| ID | Class | Action |
|---|---|---|
|| HYPOTHETICAL | REPRODUCIBLE in a different workflow |
EOF
python3 -c 'print("class Planned {\n" + "".join(f"    val h{i} = {i}\n" for i in range(50)) + "}")' \
    > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "untrailered 50-line post-review commit" >/dev/null 2>&1 || exit 2
assert_cg "Empty leading table cell preserves Class: HYPOTHETICAL column on 50-line commit" deny \
    "cat p.md | CODEX_ADJUDICATION_FILE=$CODEX_GATE_REPO/run/table-hypo.md ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
git -C "$CODEX_GATE_REPO" reset -q --hard HEAD~1 >/dev/null 2>&1 || exit 2

# Clean `git merge origin/main` (including same-file non-conflicting auto-merge right after R1 with zero triage trailers!)
# allows, whereas a dirty merge commit introducing its own unclassified production edit beyond auto-merge is denied!
FEAT_TIP=$(git -C "$CODEX_GATE_REPO" rev-parse HEAD)
ORIG_MAIN_SHA=$(git -C "$CODEX_GATE_REPO" rev-parse main)
git -C "$CODEX_GATE_REPO" checkout -q -b feat/101-samefile-merge main || exit 2
printf 'line1\nline2\nline3\nline4\nline5\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "seed 5 lines" >/dev/null 2>&1 || exit 2
BASE_5=$(git -C "$CODEX_GATE_REPO" rev-parse HEAD)
git -C "$CODEX_GATE_REPO" checkout -q main || exit 2
git -C "$CODEX_GATE_REPO" merge -q --ff-only "$BASE_5" || exit 2
printf 'line1\nline2\nline3\nline4\nMAIN5\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "upstream bottom edit" >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" update-ref refs/remotes/origin/main HEAD || exit 2
git -C "$CODEX_GATE_REPO" checkout -q feat/101-samefile-merge || exit 2
printf 'FEAT1\nline2\nline3\nline4\nline5\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am "feature top edit" >/dev/null 2>&1 || exit 2
R1_SF_SHA=$(git -C "$CODEX_GATE_REPO" rev-parse HEAD)
mkdir -p "$CODEX_GATE_REPO/run-sf" || exit 2
printf 'r1\n' > "$CODEX_GATE_REPO/run-sf/sf-r1-review.txt.last" || exit 2
printf '{"exit_code":0,"head_sha_after":"%s"}\n' "$R1_SF_SHA" > "$CODEX_GATE_REPO/run-sf/sf-r1-review.txt.meta.json" || exit 2
git -C "$CODEX_GATE_REPO" merge -q --no-ff -m "merge origin/main auto-merging Planned.kt" origin/main >/dev/null 2>&1 || exit 2
assert_cg "clean same-file merge of origin/main after R1 with no triage allows" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run-sf/sf-r2-verify.txt exec --sandbox read-only"
rm -rf "$CODEX_GATE_REPO/run-sf"
git -C "$CODEX_GATE_REPO" checkout -q main || exit 2
git -C "$CODEX_GATE_REPO" reset -q --hard "$ORIG_MAIN_SHA" >/dev/null 2>&1 || exit 2
mkdir -p "$CODEX_GATE_REPO/docs" || exit 2
printf 'upstream doc\n' > "$CODEX_GATE_REPO/docs/upstream.md" || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "upstream docs update" >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" update-ref refs/remotes/origin/main HEAD || exit 2
git -C "$CODEX_GATE_REPO" checkout -q feat/101-lean || exit 2
git -C "$CODEX_GATE_REPO" reset -q --hard "$FEAT_TIP" >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" merge -q --no-commit --no-ff origin/main >/dev/null 2>&1 || exit 2
printf 'class SneakedInMerge\n' > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
git -C "$CODEX_GATE_REPO" commit -q -m "merge with sneaked unclassified prod edit" >/dev/null 2>&1 || exit 2
assert_cg "merge commit introducing its own unclassified prod edit is denied" deny \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
git -C "$CODEX_GATE_REPO" reset -q --hard "$FEAT_TIP" >/dev/null 2>&1 || exit 2

# 5. Diff-growth Hydra tripwire (>+1,500 prod lines) denied without Scope-approved, allowed with Scope-approved.
python3 -c 'print("class Planned {\n" + "".join(f"    val big{i} = {i}\n" for i in range(1520)) + "}")' \
    > "$CODEX_GATE_REPO/app/src/main/java/com/envi/wispr/Planned.kt" || exit 2
git -C "$CODEX_GATE_REPO" commit -q -am $'huge growth\n\nFinding-triage: REPRODUCIBLE - user dictates 10-min note' >/dev/null 2>&1 || exit 2
assert_cg "Diff-growth Hydra tripwire (>+1,500 prod lines)" deny \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"
git -C "$CODEX_GATE_REPO" commit -q --amend -m $'huge growth\n\nFinding-triage: REPRODUCIBLE - user dictates 10-min note\nScope-approved: founder approved single-PR migration 2026-12-12' >/dev/null 2>&1 || exit 2
assert_cg "Scope-approved unlocks diff-growth Hydra tripwire" allow \
    "cat p.md | ~/.claude/bin/codex-run $CODEX_GATE_REPO/run/lean-r2-verify.txt exec --sandbox read-only"

# 6. Global ~/.claude/scripts/check-codex-review-gate.py enforces when checkout lacks updated command-safety.py,
#    and defers silently when checkout's command-safety.py + .claude/settings.json already own check_codex_review_gate.
if [ -x "$HOME/.claude/scripts/check-codex-review-gate.py" ]; then
    GLOBAL_GATE_REPO=$(mktemp -d) || exit 2
    mkdir -p "$GLOBAL_GATE_REPO/app/src/main/java/com/envi/wispr" "$GLOBAL_GATE_REPO/scripts/hooks" "$GLOBAL_GATE_REPO/.claude" || exit 2
    printf '__pycache__/\n*.pyc\n.claude/\n' > "$GLOBAL_GATE_REPO/.gitignore" || exit 2
    printf 'rootProject.name = "EnviousWispr"\n' > "$GLOBAL_GATE_REPO/settings.gradle.kts" || exit 2
    printf '# legacy hook without gate\n' > "$GLOBAL_GATE_REPO/scripts/hooks/command-safety.py" || exit 2
    printf '{"hooks":{}}\n' > "$GLOBAL_GATE_REPO/.claude/settings.json" || exit 2
    git -C "$GLOBAL_GATE_REPO" init -q -b main || exit 2
    git -C "$GLOBAL_GATE_REPO" config user.email "t@t" || exit 2
    git -C "$GLOBAL_GATE_REPO" config user.name "t" || exit 2
    printf 'class A\n' > "$GLOBAL_GATE_REPO/app/src/main/java/com/envi/wispr/A.kt" || exit 2
    git -C "$GLOBAL_GATE_REPO" add -A >/dev/null 2>&1 || exit 2
    git -C "$GLOBAL_GATE_REPO" commit -q -m "base" >/dev/null 2>&1 || exit 2
    git -C "$GLOBAL_GATE_REPO" checkout -q -b feat/dirty >/dev/null 2>&1 || exit 2
    printf 'dirty\n' >> "$GLOBAL_GATE_REPO/app/src/main/java/com/envi/wispr/A.kt" || exit 2
    GG_PAY=$(python3 -c 'import json,sys; print(json.dumps({"cwd": sys.argv[1], "tool_input": {"command": "git status;\nprintf \"\" | ~/.claude/bin/codex-run /tmp/r1.txt review --base main"}}))' "$GLOBAL_GATE_REPO")
    assert_at "$HOME/.claude/scripts" "global gate blocks dirty multiline review in unmigrated worktree" deny check-codex-review-gate.py "$GG_PAY"
    cp "$HOOKS/command-safety.py" "$GLOBAL_GATE_REPO/scripts/hooks/command-safety.py" || exit 2
    assert_at "$HOME/.claude/scripts" "global gate still enforces while project settings.json is unarmed" deny check-codex-review-gate.py "$GG_PAY"
    cat > "$GLOBAL_GATE_REPO/.claude/settings.json" <<'EOF'
{"hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"scripts/hooks/command-safety.py"}]}]}}
EOF
    assert_at "$HOME/.claude/scripts" "global gate defers once repo command-safety.py is armed for Bash" allow check-codex-review-gate.py "$GG_PAY"
fi
echo

# THE COMMIT CHECK IS A REAL GIT HOOK NOW, so it is exercised by RUNNING COMMITS rather than by feeding
# command strings to a parser. Every form below was a separate defect while this was a parser. Here they
# are one code path, because git computes the staged set before it calls the hook.
echo "githooks/pre-commit — arming"
# WITHOUT THIS ASSERTION THE WHOLE SUITE CAN PASS IN A CLONE WHERE NO COMMIT IS PROTECTED, because every
# control below arms its own throwaway repository. The hook files are tracked; git does not arm them.
ARMED=$(git config --local --get core.hooksPath 2>/dev/null || true)
if [ "$ARMED" = "scripts/githooks" ]; then
    PASS=$((PASS+1)); echo "  ok    this checkout has the commit hook armed"
else
    FAIL=$((FAIL+1)); echo "  FAIL  this checkout is NOT armed. Run: git config core.hooksPath scripts/githooks"
fi
# One setting arms BOTH hooks. An earlier design needed a second, forcing a merge commit so a
# fast-forward could not slip past; the ref hook sees the fast-forward itself, so that is gone.
echo

echo "githooks — every way \`main\` can move, by actually moving it"
HOOKREPO=$(mktemp -d) || exit 2
mkdir -p "$HOOKREPO/app/src/main" "$HOOKREPO/docs" "$HOOKREPO/scripts/hooks" "$HOOKREPO/scripts/githooks" || exit 2
git init -q -b main "$HOOKREPO" || exit 2
cp "$HOOKS/ship_paths.py" "$HOOKREPO/scripts/hooks/" || exit 2
cp scripts/githooks/pre-commit scripts/githooks/reference-transaction "$HOOKREPO/scripts/githooks/" || exit 2
gitc() { git -C "$HOOKREPO" -c user.email=t@t -c user.name=t "$@"; }
# FIXTURE MANAGEMENT, NOT A SEAM IN THE GUARD. Putting `main` back where a control found it is itself a
# forward ref move onto ship-path content, so the hook refuses it and the suite cannot clean up after
# itself. This restores with hooks pointed at an empty directory. The shipped hook is untouched: only
# this harness's own housekeeping bypasses it, and every assertion above runs against the armed repo.
NOHOOKS=$(mktemp -d) || exit 2
gitraw() { git -C "$HOOKREPO" -c user.email=t@t -c user.name=t -c core.hooksPath="$NOHOOKS" "$@"; }
restore_main() {
    gitraw rebase --abort >/dev/null 2>&1; gitraw merge --abort >/dev/null 2>&1
    gitraw am --abort >/dev/null 2>&1
    gitraw checkout -q -f main >/dev/null 2>&1 || return 1
    gitraw update-ref refs/heads/main "$FF_BEFORE" >/dev/null 2>&1 || return 1
    gitraw reset -q --hard "$FF_BEFORE" >/dev/null 2>&1 || return 1
}
# THE SHIP FIXTURE IS COMMITTED FIRST, and this is the difference between a control that proves the hook
# refused and one that passes for the wrong reason. While `Foo.kt` was untracked, `git commit -a` had
# nothing to include and failed because git found NOTHING TO COMMIT — which reads as `deny` and says
# nothing at all about the hook.
printf '__pycache__/\n*.pyc\n' > "$HOOKREPO/.gitignore" || exit 2
printf 'base\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
: > "$HOOKREPO/docs/ok.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2
gitc commit -q -m base >/dev/null 2>&1 || exit 2
git -C "$HOOKREPO" config core.hooksPath scripts/githooks || exit 2

commit_case() {  # commit_case <name> <allow|deny> <git args...>
    local name="$1" want="$2"; shift 2
    printf 'changed %s\n' "$RANDOM" > "$HOOKREPO/app/src/main/Foo.kt"
    gitc reset -q >/dev/null 2>&1
    local got="deny"
    if gitc "$@" >/dev/null 2>&1; then got="allow"; fi
    gitc reset -q --hard HEAD >/dev/null 2>&1
    if [ "$got" = "$want" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$name" "$got"
    else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted %s, got %s\n' "$name" "$want" "$got"; fi
}
# THE CONTROL ON THE CONTROLS, and it is permanent because a probe run once by hand is not a control.
# While the ship fixture was untracked, `git commit -a` failed for having NOTHING TO COMMIT and four
# controls read as `deny` while proving nothing about the hook. The pair below is what makes that
# impossible to repeat: the same commit must SUCCEED with the hook unarmed and FAIL once it is armed.
printf 'unarmed %s\n' "$RANDOM" > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
git -C "$HOOKREPO" config --unset core.hooksPath || exit 2
if gitc commit -q -am unarmed >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "the same commit, hook deliberately unarmed" "allow"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s it never reached a real commit\n' "the same commit, hook unarmed"
fi
gitc reset -q --hard HEAD >/dev/null 2>&1
git -C "$HOOKREPO" config core.hooksPath scripts/githooks || exit 2

commit_case "git commit -am"                   deny commit -am wip
commit_case "git commit -a -m, separated"      deny commit -a -m wip
commit_case "an explicit -- pathspec"          deny commit -m wip -- app/src/main/Foo.kt
commit_case "a bare positional pathspec"       deny commit -m wip app/src/main/Foo.kt
# A DELETION is a ship-path commit. `--diff-filter=ACMRT` omitted `D`, so removing a ship path from
# `main` was allowed while changing one was refused.
gitc rm -q app/src/main/Foo.kt >/dev/null 2>&1 || exit 2
if gitc commit -q -m del >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "deleting a ship path"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "deleting a ship path" "deny"; fi
gitc reset -q --hard HEAD >/dev/null 2>&1
# A RENAME reported only by its destination would hide the ship path it came from.
gitc mv app/src/main/Foo.kt docs/moved.md >/dev/null 2>&1 || exit 2
if gitc commit -q -m mv >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "renaming a ship path into docs"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "renaming a ship path into docs" "deny"; fi
gitc reset -q --hard HEAD >/dev/null 2>&1
# `--amend` needs its own setup: commit_case unstages first, and amending an EMPTY index rewrites only a
# message, which touches no file and is correctly allowed.
printf 'amended\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc add app/src/main/Foo.kt >/dev/null 2>&1 || exit 2
if gitc commit -q --amend -m x >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "git commit --amend, ship path staged"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "git commit --amend, ship path staged" "deny"; fi
gitc reset -q --hard HEAD >/dev/null 2>&1
if gitc commit -q --amend -m "reworded" >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "git commit --amend, message only" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "git commit --amend, message only"; fi
# A MERGE COMMIT raises a different event from `pre-commit`, so this went unexamined until the ref hook
# existed. A delegating `pre-merge-commit` was written for it and later deleted: `reference-transaction`
# sees the ref move whatever event produced it.
gitc checkout -q -b side >/dev/null 2>&1 || exit 2
printf 'on the side\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc commit -q -am side >/dev/null 2>&1 || exit 2
gitc checkout -q main >/dev/null 2>&1 || exit 2
: > "$HOOKREPO/docs/diverge.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2
gitc commit -q -m diverge >/dev/null 2>&1 || exit 2
if gitc merge --no-ff -m merge side >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "a merge carrying a ship path"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a merge carrying a ship path" "deny"; fi
gitc merge --abort >/dev/null 2>&1; gitc reset -q --hard HEAD >/dev/null 2>&1
# The allow half for a merge. Two deny controls and no proof an ordinary merge goes through is the half
# that decides whether a guard survives contact.
gitc checkout -q -b docmerge >/dev/null 2>&1 || exit 2
: > "$HOOKREPO/docs/merged.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2; gitc commit -q -m "docs on a branch" >/dev/null 2>&1 || exit 2
gitc checkout -q main >/dev/null 2>&1 || exit 2
if gitc merge -m merge docmerge >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a merge carrying only docs" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "a merge carrying only docs"; fi
gitc merge --abort >/dev/null 2>&1; gitc reset -q --hard HEAD >/dev/null 2>&1 || exit 2

# EVERY FORM BELOW CREATES NO COMMIT, so no commit hook of any kind sees it. Each one moved `main` onto
# ship-path work until `reference-transaction` was added, and each was found in a separate review round
# while the design was still adding commit-event hooks.
# TWO BRANCHES WITH DIFFERENT RELATIONSHIPS TO MAIN, and the ORDER matters. `ffside` must be a
# DESCENDANT so a fast-forward is actually possible; `divergent` must share only an older ancestor. An
# earlier version built ffside first and then advanced main, which left ffside un-fast-forwardable — so
# the fast-forward control passed as `deny` because git refused the merge, not because the hook did. The
# causal pair below is what caught that, which is the whole reason it exists.
ANCESTOR=$(gitc rev-parse main) || exit 2
: > "$HOOKREPO/docs/onmain.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2
gitc commit -q -m onmain >/dev/null 2>&1 || exit 2
FF_BEFORE=$(gitc rev-parse main) || exit 2

gitc checkout -q -b ffside >/dev/null 2>&1 || exit 2
printf 'fast forward\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc commit -q -am ff >/dev/null 2>&1 || exit 2

gitc checkout -q -b divergent "$ANCESTOR" >/dev/null 2>&1 || exit 2
printf 'divergent\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc commit -q -am divergent >/dev/null 2>&1 || exit 2
gitc checkout -q main >/dev/null 2>&1 || exit 2
# Prove the two relationships are what the controls below assume, rather than assuming them.
gitc merge-base --is-ancestor "$FF_BEFORE" ffside || exit 2
gitc merge-base --is-ancestor "$FF_BEFORE" divergent && exit 2

refmove_case() {  # refmove_case <name> <git args...>
    local name="$1"; shift
    # The baseline must be true BEFORE the case, or a stale ref makes "it did not move" meaningless.
    [ "$(gitc rev-parse main)" = "$FF_BEFORE" ] || exit 2
    local got="deny"
    gitc "$@" >/dev/null 2>&1
    [ "$(gitc rev-parse main)" = "$FF_BEFORE" ] || got="allow"
    restore_main || exit 2
    if [ "$got" = "deny" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$name" "deny"
    else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "$name"; fi
}
refmove_case "a fast-forward merge"            merge --ff-only ffside
refmove_case "git reset --hard onto a descendant" reset --hard ffside
refmove_case "git checkout -B main"            checkout -B main ffside
refmove_case "git update-ref refs/heads/main"  update-ref refs/heads/main ffside
# The three DIVERGENT shapes, which the reversed ancestry test used to wave through.
refmove_case "git rebase onto a ship branch"   rebase divergent
refmove_case "git reset --hard onto a divergent branch" reset --hard divergent
refmove_case "git checkout -B main, divergent" checkout -B main divergent
# A move BACKWARD is how a mistake is undone and must stay allowed.
ROOT_COMMIT=$(gitc rev-list --max-parents=0 main | tail -1) || exit 2
if gitc reset --hard "$ROOT_COMMIT" >/dev/null 2>&1 && [ "$(gitc rev-parse main)" = "$ROOT_COMMIT" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "resetting main backwards" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "resetting main backwards"; fi
restore_main || exit 2
# THE CAUSAL PAIR for the ref hook, the same shape the commit hook already has. Without it every deny
# above could be a command that simply failed.
mv "$HOOKREPO/scripts/githooks/reference-transaction" "$HOOKREPO/rt.hidden" || exit 2
gitc merge --ff-only ffside >/dev/null 2>&1
if [ "$(gitc rev-parse main)" != "$FF_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "the same fast-forward with the ref hook removed" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s it never reached a real ref move\n' "the same fast-forward, hook removed"; fi
mv "$HOOKREPO/rt.hidden" "$HOOKREPO/scripts/githooks/reference-transaction" || exit 2
restore_main || exit 2

# `git am` raises a third event again, and a `pre-applypatch` hook written for it was also deleted once
# the ref hook existed. Installing a hook is never evidence it runs, so this builds a real patch on a
# branch and applies it to `main`.
gitc checkout -q -b patchside >/dev/null 2>&1 || exit 2
printf 'via a patch\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc commit -q -am "patch" >/dev/null 2>&1 || exit 2
PATCHDIR="$HOOKREPO/.patches"
gitc format-patch -1 -o "$PATCHDIR" >/dev/null 2>&1 || exit 2
gitc checkout -q main >/dev/null 2>&1 || exit 2
if gitc am "$PATCHDIR"/*.patch >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "git am applying a ship path"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "git am applying a ship path" "deny"; fi
gitc am --abort >/dev/null 2>&1; gitc reset -q --hard HEAD >/dev/null 2>&1 || exit 2
# The allow half for the same hook: a docs-only patch must apply.
gitc checkout -q -b docpatch >/dev/null 2>&1 || exit 2
printf 'doc change\n' > "$HOOKREPO/docs/patched.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2; gitc commit -q -m "doc patch" >/dev/null 2>&1 || exit 2
gitc format-patch -1 -o "$HOOKREPO/.docpatches" >/dev/null 2>&1 || exit 2
gitc checkout -q main >/dev/null 2>&1 || exit 2
if gitc am "$HOOKREPO/.docpatches"/*.patch >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "git am applying a docs-only patch" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "git am applying a docs-only patch"; fi
gitc am --abort >/dev/null 2>&1; gitc reset -q --hard HEAD >/dev/null 2>&1 || exit 2
# The direction that matters more: a commit touching nothing shipped must go straight through.
: > "$HOOKREPO/docs/two.md" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2
if gitc commit -q -m docs >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a docs-only commit on main" "allow"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "a docs-only commit on main"; fi
# AND IT FAILS CLOSED. Unlike the PreToolUse guards, a broken check here must not answer "yes": it is the
# check that cannot judge a commit must not approve it, and it runs once, on one commit. It is the FIRST
# fail-closed check on the common commit path, not the only one: `reference-transaction` is the ref-level
# backstop, and it fails OPEN because it runs inside `fetch` and `pull`.
mv "$HOOKREPO/scripts/hooks/ship_paths.py" "$HOOKREPO/ship_paths.hidden" || exit 2
printf 'broken classifier\n' > "$HOOKREPO/app/src/main/Foo.kt" || exit 2
gitc add -A >/dev/null 2>&1 || exit 2
if gitc commit -q -m x >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "a broken classifier does not approve"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a broken classifier does not approve" "deny"; fi
mv "$HOOKREPO/ship_paths.hidden" "$HOOKREPO/scripts/hooks/ship_paths.py" || exit 2
rm -rf "$HOOKREPO"
echo

echo "githooks/reference-transaction — must not break fetch, pull or an ordinary merge"
REMOTE_W=$(mktemp -d) || exit 2
git init -q --bare -b main "$REMOTE_W/origin.git" || exit 2
mkdir -p "$REMOTE_W/a/app/src/main" "$REMOTE_W/a/docs" "$REMOTE_W/a/scripts/hooks" "$REMOTE_W/a/scripts/githooks" || exit 2
git init -q -b main "$REMOTE_W/a" || exit 2
cp "$HOOKS/ship_paths.py" "$REMOTE_W/a/scripts/hooks/" || exit 2
cp scripts/githooks/pre-commit scripts/githooks/reference-transaction "$REMOTE_W/a/scripts/githooks/" || exit 2
ga() { git -C "$REMOTE_W/a" -c user.email=t@t -c user.name=t "$@"; }
printf '__pycache__/\n*.pyc\n' > "$REMOTE_W/a/.gitignore" || exit 2
printf 'shipped\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
: > "$REMOTE_W/a/docs/ok.md" || exit 2
ga add -A >/dev/null 2>&1 || exit 2
ga commit -q -m "base carrying ship paths" >/dev/null 2>&1 || exit 2
ga remote add origin "$REMOTE_W/origin.git" || exit 2
ga push -q -u origin main >/dev/null 2>&1 || exit 2

refallow() {  # refallow <name> <dir> <ref-to-watch> <git args...>
    local name="$1" dir="$2" watch="$3"; shift 3
    local before after
    before=$(git -C "$dir" rev-parse --verify --quiet "$watch" || echo none)
    git -C "$dir" -c user.email=t@t -c user.name=t "$@" >/dev/null 2>&1
    after=$(git -C "$dir" rev-parse --verify --quiet "$watch" || echo none)
    # Exit status alone proves nothing: a command that did nothing also exits 0.
    if [ "$before" != "$after" ]; then
        PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$name" "allow"
    else
        FAIL=$((FAIL+1)); printf '  FAIL  %-58s the ref did not move\n' "$name"
    fi
}
# A SMOKE TEST, not a hook control: an ordinary clone is not armed, because the setting is local and does
# not exist until after the clone. It is here because a clone that broke would be the loudest failure.
if git clone -q "$REMOTE_W/origin.git" "$REMOTE_W/b" >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "cloning the repository at all (smoke test)" "ok"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s the clone itself failed\n' "cloning the repository"
fi
git -C "$REMOTE_W/b" config core.hooksPath scripts/githooks || exit 2
printf 'shipped again\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
ga commit -q -am "upstream ship change" >/dev/null 2>&1 || exit 2
ga push -q origin main >/dev/null 2>&1 || exit 2
refallow "fetching upstream ship-path work"    "$REMOTE_W/b" refs/remotes/origin/main fetch
refallow "pulling it into main"                "$REMOTE_W/b" refs/heads/main pull --ff-only
# The remote does not have to be called `origin`. A first version tested `refs/remotes/origin/main` by
# name and refused a legitimate pull in any checkout whose remote is named anything else.
git clone -q --origin upstream "$REMOTE_W/origin.git" "$REMOTE_W/c" >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" config core.hooksPath scripts/githooks || exit 2
printf 'third upstream change\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
ga commit -q -am "third" >/dev/null 2>&1 || exit 2
ga push -q origin main >/dev/null 2>&1 || exit 2
refallow "pulling from a remote NOT called origin" "$REMOTE_W/c" refs/heads/main pull --ff-only
# `git pull --rebase` REPLAYS local commits on top of the upstream, so the upstream sits INSIDE the new
# history and `NEW` is not reachable from it. Judging from the old `main` would count the upstream's own
# ship-path changes as local and refuse an ordinary pull. Both directions, because the fix has to keep
# refusing the local half.
printf 'fourth upstream ship change\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
ga commit -q -am fourth >/dev/null 2>&1 || exit 2
ga push -q origin main >/dev/null 2>&1 || exit 2
: > "$REMOTE_W/b/docs/local-notes.md" || exit 2
git -C "$REMOTE_W/b" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/b" -c user.email=t@t -c user.name=t commit -q -m "local docs" >/dev/null 2>&1 || exit 2
refallow "pull --rebase, upstream ship plus local docs" "$REMOTE_W/b" refs/heads/main pull --rebase
# The same shape with LOCAL ship work must still be refused. It is committed with hooks pointed at an
# empty directory, because pre-commit would stop it earlier and this control is about the REF hook.
NOHOOKS_B=$(mktemp -d) || exit 2
printf 'fifth upstream\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
ga commit -q -am fifth >/dev/null 2>&1 || exit 2
ga push -q origin main >/dev/null 2>&1 || exit 2
printf 'local ship work\n' > "$REMOTE_W/b/app/src/main/Bar.kt" || exit 2
git -C "$REMOTE_W/b" -c core.hooksPath="$NOHOOKS_B" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/b" -c core.hooksPath="$NOHOOKS_B" -c user.email=t@t -c user.name=t \
    commit -q -m "local ship" >/dev/null 2>&1 || exit 2
RB_BEFORE=$(git -C "$REMOTE_W/b" rev-parse main) || exit 2
git -C "$REMOTE_W/b" -c user.email=t@t -c user.name=t pull --rebase >/dev/null 2>&1
if [ "$(git -C "$REMOTE_W/b" rev-parse main)" = "$RB_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "pull --rebase, upstream ship plus local SHIP" "deny"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "pull --rebase, upstream ship plus local SHIP"
fi
git -C "$REMOTE_W/b" rebase --abort >/dev/null 2>&1
rm -rf "$NOHOOKS_B"
# A DIVERGENT history that changes a ship path, reverts it, and ends at a tree identical to main's. Tree
# equality alone would wave this through as if it were an amend; the exception requires the PARENTS to
# match too, which pins it to a rewrite of exactly one commit.
git -C "$REMOTE_W/c" checkout -q -b divergent-revert HEAD~1 >/dev/null 2>&1 || \
    git -C "$REMOTE_W/c" checkout -q -b divergent-revert >/dev/null 2>&1 || exit 2
DR_ORIG=$(cat "$REMOTE_W/c/app/src/main/Foo.kt" 2>/dev/null || echo x)
printf 'divergent change\n' > "$REMOTE_W/c/app/src/main/Foo.kt" || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent -c user.email=t@t -c user.name=t \
    commit -q -am "divergent change" >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q main -- . >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent -c user.email=t@t -c user.name=t \
    commit -q -am "back to main's content" >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q main >/dev/null 2>&1 || exit 2
# ASSERT THE FIXTURE IS THE SHAPE THE CONTROL NAMES. With `|| true` on the revert, a failed second commit
# left a branch carrying an UNREVERTED ship change — which the hook denies for an entirely different
# reason, and the control would have reported success for testing nothing it claimed.
[ "$(git -C "$REMOTE_W/c" rev-parse 'divergent-revert^{tree}')" = \
  "$(git -C "$REMOTE_W/c" rev-parse 'main^{tree}')" ] || exit 2
[ "$(git -C "$REMOTE_W/c" show -s --format='%P' divergent-revert)" != \
  "$(git -C "$REMOTE_W/c" show -s --format='%P' main)" ] || exit 2
DV_BEFORE=$(git -C "$REMOTE_W/c" rev-parse main) || exit 2
git -C "$REMOTE_W/c" reset --hard divergent-revert >/dev/null 2>&1
if [ "$(git -C "$REMOTE_W/c" rev-parse main)" = "$DV_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a divergent history ending at main's own tree" "deny"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "a divergent history ending at main's own tree"
    git -C "$REMOTE_W/c" reset -q --hard "$DV_BEFORE" >/dev/null 2>&1
fi
git -C "$REMOTE_W/c" checkout -q -f main >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" reset -q --hard "$DV_BEFORE" >/dev/null 2>&1 || exit 2

# A MERGE COMMIT's own conflict resolution. `git log --name-only` shows nothing at all for a merge, and `--cc`
# so a resolution that edits a ship path only in the merge commit was invisible even though both sides
# touched nothing but docs.
git -C "$REMOTE_W/c" checkout -q -b sideA >/dev/null 2>&1 || exit 2
printf 'A\n' > "$REMOTE_W/c/docs/conflict.md" || exit 2
git -C "$REMOTE_W/c" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c user.email=t@t -c user.name=t commit -q -m sideA >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q main >/dev/null 2>&1 || exit 2
printf 'B\n' > "$REMOTE_W/c/docs/conflict.md" || exit 2
git -C "$REMOTE_W/c" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c user.email=t@t -c user.name=t commit -q -m sideB >/dev/null 2>&1 || exit 2
MG_BEFORE=$(git -C "$REMOTE_W/c" rev-parse main) || exit 2
# The merge is built ON A BRANCH with hooks off, then main is fast-forwarded onto it. Committing the
# merge on main directly would be answered by `pre-commit`, whose staged set does contain the resolution
# — and this control is about whether the REF hook can SEE a merge commit's own changes, which
# `git log --name-only` does not show for a merge at all, and `--cc` is what makes it visible.
git -C "$REMOTE_W/c" checkout -q -b mergeside >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent merge --no-commit sideA >/dev/null 2>&1
# The merge is EXPECTED to exit non-zero on the conflict, so its status proves nothing. MERGE_HEAD proves
# a merge is genuinely in progress; without it a different setup failure would be followed by an ordinary
# ship-path commit, and the control would report the right answer for the wrong reason.
[ -f "$REMOTE_W/c/.git/MERGE_HEAD" ] || exit 2
printf 'resolved\n' > "$REMOTE_W/c/docs/conflict.md" || exit 2
printf 'sneaked in during the resolution\n' > "$REMOTE_W/c/app/src/main/Resolved.kt" || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent -c user.email=t@t -c user.name=t \
    commit -q -m "merge with a ship path in the resolution" >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q main >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" merge --ff-only mergeside >/dev/null 2>&1
if [ "$(git -C "$REMOTE_W/c" rev-parse main)" = "$MG_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a ship path added only in a merge resolution" "deny"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "a ship path added only in a merge resolution"
fi
git -C "$REMOTE_W/c" merge --abort >/dev/null 2>&1
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent reset -q --hard "$MG_BEFORE" >/dev/null 2>&1 || exit 2

# THE ALLOW HALF OF THE MERGE QUESTION, and the reason the enumeration uses `--cc` rather than `-m`. An
# ordinary merge of reviewed upstream ship work into a local docs branch has the upstream's ship paths in
# its diff against the LOCAL parent, so a per-parent listing calls them local and refuses the merge.
# A FRESH CLONE, because `b` already carries a local ship commit from the control above and the range
# would legitimately contain it — the control would then fail for a reason that has nothing to do with
# merges, which is the same "passes/fails for the wrong cause" trap one step along.
git clone -q "$REMOTE_W/origin.git" "$REMOTE_W/d" >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/d" config core.hooksPath scripts/githooks || exit 2
printf 'sixth upstream ship change\n' > "$REMOTE_W/a/app/src/main/Foo.kt" || exit 2
ga commit -q -am sixth >/dev/null 2>&1 || exit 2
ga push -q origin main >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/d" fetch -q >/dev/null 2>&1 || exit 2
: > "$REMOTE_W/d/docs/before-merge.md" || exit 2
git -C "$REMOTE_W/d" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/d" -c user.email=t@t -c user.name=t commit -q -m "local docs" >/dev/null 2>&1 || exit 2
MB_BEFORE=$(git -C "$REMOTE_W/d" rev-parse main) || exit 2
git -C "$REMOTE_W/d" -c user.email=t@t -c user.name=t merge --no-ff -m "merge upstream" origin/main \
    >/dev/null 2>&1
if [ "$(git -C "$REMOTE_W/d" rev-parse main)" != "$MB_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "merging upstream ship work into local docs" "allow"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "merging upstream ship work into local docs"
fi
git -C "$REMOTE_W/d" merge --abort >/dev/null 2>&1

# A branch that changes a ship path and then REVERTS it has no endpoint difference at all, so a hook
# diffing two endpoints let both of those commits into main's history.
git -C "$REMOTE_W/c" checkout -q -b revertside >/dev/null 2>&1 || exit 2
ORIG=$(cat "$REMOTE_W/c/app/src/main/Foo.kt") || exit 2
printf 'temporarily changed\n' > "$REMOTE_W/c/app/src/main/Foo.kt" || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent -c user.email=t@t -c user.name=t commit -q -am change >/dev/null 2>&1 || exit 2
printf '%s\n' "$ORIG" > "$REMOTE_W/c/app/src/main/Foo.kt" || exit 2
git -C "$REMOTE_W/c" -c core.hooksPath=/nonexistent -c user.email=t@t -c user.name=t commit -q -am revert >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q main >/dev/null 2>&1 || exit 2
RV_BEFORE=$(git -C "$REMOTE_W/c" rev-parse main) || exit 2
git -C "$REMOTE_W/c" merge --ff-only revertside >/dev/null 2>&1
if [ "$(git -C "$REMOTE_W/c" rev-parse main)" = "$RV_BEFORE" ]; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a branch that changes a ship path and reverts it" "deny"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "a branch that changes a ship path and reverts it"
fi
# And a `main` deleted and recreated at local ship work is judged, not waved through as a clone.
git -C "$REMOTE_W/c" checkout -q -b recreate >/dev/null 2>&1 || exit 2
printf 'recreated local\n' > "$REMOTE_W/c/app/src/main/Baz.kt" || exit 2
git -C "$REMOTE_W/c" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" -c user.email=t@t -c user.name=t commit -q -m recreate >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" branch -q -D main >/dev/null 2>&1 || exit 2
if git -C "$REMOTE_W/c" branch main recreate >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "recreating a deleted main at local ship work"
    git -C "$REMOTE_W/c" branch -q -D main >/dev/null 2>&1
else
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "recreating a deleted main at local ship work" "deny"
fi
# A LOCAL SHIP BRANCH THAT HAS BEEN PUSHED is on a remote-tracking ref, and "has been pushed somewhere"
# is not "has been reviewed into main". No remote is inferred as canonical either: a pushed feature branch
# and a fork's own default branch are both untrusted unless `workflow.mainUpstream` names the ref.
git -C "$REMOTE_W/c" checkout -q -b feature recreate >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" push -q upstream feature:feature >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" fetch -q upstream >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/c" checkout -q --detach feature >/dev/null 2>&1 || exit 2
if git -C "$REMOTE_W/c" branch main refs/remotes/upstream/feature >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "recreating main at a PUSHED feature branch"
    git -C "$REMOTE_W/c" branch -q -D main >/dev/null 2>&1
else
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "recreating main at a PUSHED feature branch" "deny"
fi
# THE FORK CASE, which is why a remote's default branch is not trusted either. In a fork workflow
# `origin` is the user's OWN fork and its default branch is `main`, so pushing unreviewed ship work there
# and recreating local `main` at it must not be authorised by the fact that a remote calls it `main`.
# With nothing durable to trust, the creation is judged.
UPSTREAM_TIP=$(git -C "$REMOTE_W/c" rev-parse refs/remotes/upstream/main) || exit 2
if git -C "$REMOTE_W/c" branch main "$UPSTREAM_TIP" >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "recreating main with no trusted upstream set"
    git -C "$REMOTE_W/c" branch -q -D main >/dev/null 2>&1
else
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "recreating main with no trusted upstream set" "deny"
fi
# And the allow half: ONE optional setting, not tied to the branch, so it survives `git branch -D main`.
git -C "$REMOTE_W/c" config workflow.mainUpstream refs/remotes/upstream/main || exit 2
if git -C "$REMOTE_W/c" branch main "$UPSTREAM_TIP" >/dev/null 2>&1; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "recreating main with workflow.mainUpstream set" "allow"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted allow, got deny\n' "recreating main with workflow.mainUpstream set"
fi
# And the discriminator still holds: LOCAL ship-path work cannot ride the same route.
git -C "$REMOTE_W/b" checkout -q -b localwork >/dev/null 2>&1 || exit 2
printf 'local only\n' > "$REMOTE_W/b/app/src/main/Bar.kt" || exit 2
git -C "$REMOTE_W/b" add -A >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/b" -c user.email=t@t -c user.name=t commit -q -m local >/dev/null 2>&1 || exit 2
git -C "$REMOTE_W/b" checkout -q main >/dev/null 2>&1 || exit 2
if git -C "$REMOTE_W/b" merge --ff-only localwork >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted deny, got allow\n' "local work still cannot fast-forward main"
else
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "local work still cannot fast-forward main" "deny"
fi
rm -rf "$REMOTE_W"
echo

echo "check-plan-gates.py — the Tier 0 plan gates"
PLAN='docs/feature-requests/issue-9901-2026-01-01-control.md'
rm -f "$SENTINEL"
assert "a non-plan file"                       allow check-plan-gates.py '{"tool_input":{"file_path":"app/src/main/Foo.kt","content":"x"}}'
assert "new plan, prior context not attested"  deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"body\"}}"
touch "$SENTINEL"
assert "attested, but no User Rubric"          deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"**Lane:** Code\"}}"
assert "rubric present, no lane"               deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"User Rubric: N/A — internal tooling only\"}}"
assert "bare N/A rubric is not an answer"      deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"User Rubric: N/A\n**Lane:** Code\"}}"
assert "unknown lane spelling"                 deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"User Rubric: N/A — internal only\n**Lane:** docs\"}}"
assert "attested, rubric, valid lane"          allow check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"User Rubric: N/A — internal only\n**Lane:** Code\"}}"
LONG=$(python3 -c "print('User Rubric: N/A — internal only\n**Lane:** Code\n' + 'x '*2200)")
assert "long plan naming no consolidation"     deny  check-plan-gates.py "$(python3 -c "
import json,sys; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':sys.argv[1]}}))" "$LONG")"
# The FALSE-POSITIVE half of the plan gate, and it is the one that was wrong. The hook judged the
# fragment a call carries rather than the document the call produces, so fixing a single typo in a
# finished plan arrived as a "body" with no rubric and no lane, and all three gates fired on a plan that
# satisfied every one of them.
printf 'User Rubric: N/A — internal only\n**Lane:** Code\n\nteh design is fine.\n' > "$EDITPLAN"
assert "typo fix in a complete plan"           allow check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$EDITPLAN','old_string':'teh','new_string':'the'}}))")"
printf 'no rubric here\n' > "$EDITPLAN"
assert "edit leaving a plan incomplete"        deny  check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$EDITPLAN','old_string':'no rubric here','new_string':'still no rubric'}}))")"
# An empty Write is an exactly-known document, not a failure to reconstruct one. The gates must judge it.
assert "an empty plan is still judged"         deny  check-plan-gates.py "{\"tool_input\":{\"file_path\":\"$PLAN\",\"content\":\"\"}}"
# Gate 5 (anti-loop, Status: APPROVED): requires a concrete measurable §13 Target: and a ## Known limits section.
touch "$SENTINEL"
TMPL_TARGET=$(grep -E '^\*\*Target:\*\*' docs/feature-requests/TEMPLATE.md | head -1)
assert "DRAFT plan mentioning Status: APPROVED in header & body stays draft" allow check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'Status: DRAFT\nYou may later set Status: APPROVED after sign-off.\nUser Rubric: N/A — internal only\n**Lane:** Code\n\n## 3. Notes\nSet Status: APPROVED after Gate 2 sign-off.\n'}}))")"
assert "APPROVED plan missing Target and Known limits" deny check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'**Status:** **APPROVED**\nUser Rubric: N/A — internal only\n**Lane:** Code\n'}}))")"
assert "APPROVED plan keeping literal TEMPLATE.md Target placeholder" deny check-plan-gates.py "$(python3 -c "
import json,sys; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n'+sys.argv[1]+'\n## 13b. Known limits\n- None.\n'}}))" "$TMPL_TARGET")"
assert "APPROVED plan with Target outside section 13" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 4. Architecture\n**Target:** Peak RssAnon < 1,192 MiB | Verify: `SustainedDictationDeviceTest`\n## 13. Ship criteria\n- [ ] Done\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with 'Onboarding works on the 6 GB emulator'" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Onboarding works on the 6 GB emulator.\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with 'Under 2 seconds in normal use'" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Under 2 seconds in normal use\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with 'Pass if onboarding works as expected on the emulator'" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Pass if onboarding works as expected on the emulator. | Verify: `wispr_eyes.py`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with 'Pass if performance looks better'" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Pass if performance looks better | Verify: `dumpsys meminfo`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with malformed double Verify: TBD | Verify: ..." deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Under 2 seconds | Verify: TBD | Verify: `RecorderTest`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with triple-backtick empty Verify: \`\`\`" deny check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Under 2 seconds | Verify: ```\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with Unicode <= (≤) numeric Target + Verify" allow check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Cold start ≤ 500 ms | Verify: `StartupBenchmark`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with concise Pass if + sh -n Verify command" allow check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Pass if recorder closes | Verify: `sh -n scripts/hooks/test-hooks.sh`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with structured Pass if + Verify command" allow check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"Status: APPROVED\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** Pass if tapping outside the recorder overlay closes it on the emulator | Verify: `scripts/uat/wispr_eyes.py`\n## 13b. Known limits\n- None.\n"}}))' "$PLAN")"
assert "APPROVED plan with structured numeric Target + Verify in section 13" allow check-plan-gates.py "$(python3 -c '
import json,sys; print(json.dumps({"tool_input":{"file_path":sys.argv[1],"content":"**Status:** **APPROVED**\nUser Rubric: N/A — internal only\n**Lane:** Code\n## 13. Ship criteria\n**Target:** StateFlow<RecorderState> peak < 1,192 MiB and > 0 sessions on 6 GB emulator | Verify: `SustainedDictationDeviceTest`\n## 13b. Known limits\n- Reload takes 102 ms (measured).\n"}}))' "$PLAN")"
rm -f "$SENTINEL"
echo

echo "check-plan-gates.py — one denial carries every failure, and never costs the draft"
# The hook scopes each rescue copy to the author, so two sessions denied on the same plan filename
# cannot truncate each other. With no session id in the payload it falls back to the working
# directory, which is also what keeps two concurrent runs of this suite apart.
DRAFT="/tmp/.ew-android-$SCOPE-$(basename "$PLAN").blocked-draft.md"
GATE_EXP=$(mktemp) || exit 2
GATE_PAY=$(mktemp) || exit 2
rm -f "$SENTINEL" "$DRAFT"

# reason_of <hook> <json> — the denial text itself. Empty for anything that is not a deny, so a hook that
# starts allowing cannot pass a content assertion by accident.
reason_of() {
    payload "$2" | "$HOOKS/$1" 2>/dev/null | python3 -c '
import json, sys
try:
    out = json.load(sys.stdin)["hookSpecificOutput"]
    print(out["permissionDecisionReason"] if out.get("permissionDecision") == "deny" else "")
except Exception:
    print("")
'
}
check() {
    if [ "$2" = "$3" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$1" "$2"
    else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted %s, got %s\n' "$1" "$3" "$2"; fi
}
mentions() {  # mentions <name> <haystack> <needle> <yes|no>
    case "$2" in *"$3"*) got=yes;; *) got=no;; esac
    check "$1" "$got" "$4"
}

# The measured case. A new plan with no attestation, no rubric, no lane, and over the consolidation
# threshold fails FOUR gates. Refusing at the first one is what made the #47 plan cost three full sends
# of the same 28,847 characters; the middle send was byte-identical to the first and bought nothing.
FOURBAD=$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'x'*4100}}))")
R=$(reason_of check-plan-gates.py "$FOURBAD")
mentions "four failures are counted in one denial"  "$R" "BLOCKED: 4 plan gates" yes
mentions "  ...and Gate 0 is named"                 "$R" "Gate 0"                yes
mentions "  ...and the rubric is named"             "$R" "User Rubric"           yes
mentions "  ...and the lane is named"               "$R" "Lane"                  yes
mentions "  ...and consolidation is named"          "$R" "Consolidation"         yes

# The gate that refused the #47 plan is not Gate 0, and it is the one that preserved nothing.
touch "$SENTINEL"
rm -f "$DRAFT"
ONEBAD=$(python3 -c "
import json
body = 'User Rubric: N/A — internal only\n**Lane:** Code\n' + 'x '*2200
print(json.dumps({'tool_input':{'file_path':'$PLAN','content':body}}))")
R=$(reason_of check-plan-gates.py "$ONEBAD")
mentions "a lone consolidation failure says so"     "$R" "BLOCKED: 1 plan gate " yes
mentions "  ...and reports the draft was preserved" "$R" "DRAFT PRESERVED"       yes
mentions "  ...and refuses to teach cp into place"  "$R" "Never cp or mv"        yes
if [ -f "$DRAFT" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...and the draft is really on disk" "exists"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...and the draft is really on disk" "missing"; fi

# Byte-for-byte, trailing newlines included. A shell `$(...)` capture drops them, which is how a rescue
# copy can differ from what the author wrote while every other assertion still passes.
rm -f "$DRAFT"
python3 -c "
import json, sys
body = 'User Rubric: N/A — internal only\n**Lane:** Code\n' + 'x '*2200 + '\n\n\n'
open('$GATE_EXP', 'w', encoding='utf-8').write(body)
sys.stdout.write(json.dumps({'tool_input':{'file_path':'$PLAN','content':body}}))" > "$GATE_PAY"
"$HOOKS/check-plan-gates.py" < "$GATE_PAY" >/dev/null 2>&1
if cmp -s "$GATE_EXP" "$DRAFT"; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...byte-identical, trailing newlines kept" "same"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...byte-identical, trailing newlines kept" "differs"
fi

# An Edit is preserved as the WHOLE resulting plan, never as the fragment the call carried. A fragment
# saved under a plan's name is what invites someone to paste it over a finished document.
printf 'User Rubric: N/A — internal only\n**Lane:** Code\n\nteh body.\n' > "$EDITPLAN"
EDRAFT="/tmp/.ew-android-$SCOPE-$(basename "$EDITPLAN").blocked-draft.md"
rm -f "$EDRAFT"
python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$EDITPLAN','old_string':'User Rubric: N/A — internal only\n','new_string':''}}))" \
  | "$HOOKS/check-plan-gates.py" >/dev/null 2>&1
if [ -f "$EDRAFT" ] && grep -q '^\*\*Lane:\*\* Code' "$EDRAFT" && grep -q 'teh body' "$EDRAFT"; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "an edit preserves the whole document" "whole"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "an edit preserves the whole document" "fragment or missing"
fi
rm -f "$EDRAFT"

# The half that matters more: a plan that PASSES must leave nothing behind. A preserver that always fires
# looks like insurance while quietly littering /tmp with copies of finished plans.
rm -f "$DRAFT"
CLEAN=$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'User Rubric: N/A — internal only\n**Lane:** Code\n'}}))")
assert "a passing plan is allowed"              allow check-plan-gates.py "$CLEAN"
if [ -f "$DRAFT" ]; then FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...and writes no draft" "wrote one"
else PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...and writes no draft" "none"; fi

# A denial that CLAIMED a rescue copy it never made would be worse than one that admits it. Forced with a
# real unwritable path, not a stubbed function.
LONGPLAN="docs/feature-requests/$LONGNAME"
R=$(reason_of check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$LONGPLAN','content':'x'*4100}}))")")
mentions "an unwritable rescue path admits it"      "$R" "DRAFT NOT PRESERVED"   yes
mentions "  ...and never claims preservation"       "$R" "DRAFT PRESERVED"       no

# Two authors denied on the SAME plan filename must not truncate each other's rescue copy. Plan names
# carry an issue number, a date and a slug, so two sessions replanning one issue on one day collide
# exactly, and the loser loses the text this whole mechanism exists to keep.
rm -f "$DRAFT"
ALICE=$(python3 -c "
import json; print(json.dumps({'session_id':'alice','tool_input':{'file_path':'$PLAN','content':'ALICE-BODY '+'x'*4100}}))")
BOB=$(python3 -c "
import json; print(json.dumps({'session_id':'bob','tool_input':{'file_path':'$PLAN','content':'BOB-BODY '+'x'*4100}}))")
payload "$ALICE" | "$HOOKS/check-plan-gates.py" >/dev/null 2>&1
payload "$BOB"   | "$HOOKS/check-plan-gates.py" >/dev/null 2>&1
A=$(python3 -c "import hashlib;print(hashlib.sha256(b'alice').hexdigest()[:12])")
B=$(python3 -c "import hashlib;print(hashlib.sha256(b'bob').hexdigest()[:12])")
ADRAFT="/tmp/.ew-android-$A-$(basename "$PLAN").blocked-draft.md"
BDRAFT="/tmp/.ew-android-$B-$(basename "$PLAN").blocked-draft.md"
if grep -q 'ALICE-BODY' "$ADRAFT" 2>/dev/null && grep -q 'BOB-BODY' "$BDRAFT" 2>/dev/null; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a second author does not truncate the first draft" "both kept"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "a second author does not truncate the first draft" "one was lost"
fi
rm -f "$ADRAFT" "$BDRAFT"

# The expiry has to run somewhere a normal session actually reaches. Sweeping only from inside the
# preserve path meant it ran on denials alone, so after the last denial a draft stayed forever and the
# constant named a bound nothing enforced. A PASSING write is the common case, so it sweeps there.
STALE="/tmp/.ew-android-deadbeefdead-issue-9903-2026-01-01-old.md.blocked-draft.md"
FRESH="/tmp/.ew-android-deadbeefdead-issue-9904-2026-01-01-new.md.blocked-draft.md"
printf 'ancient plan text\n' > "$STALE"; printf 'somebody else is mid-retry\n' > "$FRESH"
touch -t "$(python3 -c "
import time; print(time.strftime('%Y%m%d%H%M', time.localtime(time.time() - 8*24*3600)))")" "$STALE"
assert "a passing plan write still runs"          allow check-plan-gates.py "$CLEAN"
if [ ! -e "$STALE" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...and sweeps a week-old draft" "gone"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...and sweeps a week-old draft" "still there"; fi
# The half that would make the sweep dangerous: it must never take a draft somebody is coming back for.
if [ -e "$FRESH" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...and leaves a fresh one alone" "kept"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...and leaves a fresh one alone" "deleted"; fi
rm -f "$STALE" "$FRESH"

# /tmp is world-writable, so the rescue path is a predictable name anyone can occupy first. A plain
# open(path,"w") writes straight THROUGH a symlink sitting there and overwrites whatever it points at;
# that was demonstrated against this hook before the staging-file rewrite. The draft is also a whole
# internal plan, so it has no business being world-readable.
VICTIM=$(mktemp) || exit 2
STAGE_B=$(mktemp) || exit 2
STAGE_A=$(mktemp) || exit 2
printf 'ORIGINAL VICTIM CONTENT\n' > "$VICTIM"
rm -f "$DRAFT"; ln -s "$VICTIM" "$DRAFT"
# The staging file carries the same scope as the draft, so this looks ONLY at files the tested
# invocation could have made. A count over the whole shared prefix was wrong twice over: it is nonzero
# whenever any other run is between its mkstemp and its replace, and a before/after delta is no better,
# because the delta names files created during the WINDOW rather than files created by this call.
ls /tmp/.ew-android-staging-"$SCOPE"-* 2>/dev/null | sort > "$STAGE_B"
payload "$ONEBAD" | "$HOOKS/check-plan-gates.py" >/dev/null 2>&1
ls /tmp/.ew-android-staging-"$SCOPE"-* 2>/dev/null | sort > "$STAGE_A"
if grep -q 'ORIGINAL VICTIM CONTENT' "$VICTIM"; then
    PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "a symlink at the rescue path is not followed" "intact"
else
    FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "a symlink at the rescue path is not followed" "overwritten"
fi
MODE=$(stat -f "%Lp" "$DRAFT" 2>/dev/null)
check "  ...and the draft is not world-readable" "$MODE" "600"
# A failed move must not leave its staging file behind. Only files THIS call added count.
LEFT=$(comm -13 "$STAGE_B" "$STAGE_A" | wc -l | tr -d ' ')
check "  ...and no staging file is left behind" "$LEFT" "0"
rm -f "$DRAFT" "$VICTIM"

# A crash while trying to SAVE the author's work must never disarm the gate. Content carrying a lone
# surrogate is valid JSON and is not encodable as UTF-8, so the write raised UnicodeEncodeError, which
# no OSError clause caught: the hook exited 1 with no permission decision, the harness let the write
# through, and a staging file stayed behind. Every gate was bypassed by one character.
rm -f /tmp/.ew-android-staging-"$SCOPE"-* 2>/dev/null
SURR=$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$PLAN','content':'\ud800'+'s'*4100}}))")
assert "content that cannot be encoded still denies" deny check-plan-gates.py "$SURR"
R=$(reason_of check-plan-gates.py "$SURR")
mentions "  ...and admits the draft was not saved"  "$R" "DRAFT NOT PRESERVED" yes
# The failure text must not echo the document back: repr of a UnicodeEncodeError carries the whole
# offending string, which would re-send the plan this change exists to stop re-sending.
if [ "${#R}" -lt 3000 ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "  ...without echoing the plan back" "${#R} chars"
else FAIL=$((FAIL+1)); printf '  FAIL  %-58s %s\n' "  ...without echoing the plan back" "${#R} chars"; fi
SLEFT=$(ls /tmp/.ew-android-staging-"$SCOPE"-* 2>/dev/null | wc -l | tr -d ' ')
check "  ...and leaves no staging file behind" "$SLEFT" "0"

# The SAME disarm at the site that runs BEFORE the one above. A plan file holding a byte that is not
# valid UTF-8 raised out of the file READ, so an ordinary edit to it exited 1 with no decision and every
# gate was skipped. Two sites carried this class; fixing only the one a reviewer named would have left
# this one, which no test reached.
printf 'User Rubric: N/A \377\376 bad bytes\n' > "$EDITPLAN"
assert "a plan file with undecodable bytes"        allow check-plan-gates.py "$(python3 -c "
import json; print(json.dumps({'tool_input':{'file_path':'$EDITPLAN','old_string':'bad','new_string':'worse'}}))")"
printf 'User Rubric: N/A — internal only\n**Lane:** Code\n' > "$EDITPLAN"
rm -f "$SENTINEL" "$DRAFT"
echo


# The README carries a copy of the live hook registration, because `.claude/` is gitignored and that copy
# is the only thing a fresh clone can restore the wiring from. A copy nothing compares is how the two
# drift apart silently, so compare them here. The README says this check exists; that sentence is only
# true while this block is.
# THE MISTAKE MADE IMPOSSIBLE TO MISS, rather than a fourth reminder. Three review rounds found the same
# unregistered-resource defect, the last one four allocations away from the block being edited. This
# reads the file itself: every `NAME=$(mktemp ...)` must appear inside `cleanup()`, so adding a
# temporary resource without registering it goes red instead of leaking on the next interrupted run.
echo "the suite's own temporaries — all registered for cleanup"
if python3 - <<'PY'
import re, sys
s = open("scripts/hooks/test-hooks.sh", encoding="utf-8").read()
# The allocator pattern accepts the ordinary variants, not just the one spelling used today: a quoted
# substitution, `local`/`export`/`readonly`, spacing around `=`, and `command mktemp`.
allocated = set(re.findall(
    r'^(?:export |readonly |local )?([A-Za-z_]\w*)\s*=\s*"?\$\(\s*(?:command\s+)?mktemp\b', s, re.M))
body = re.search(r'^cleanup\(\) \{(.*?)^\}', s, re.S | re.M)
if not body:
    print("  cleanup() not found"); sys.exit(1)
# A NAME APPEARING IN cleanup() IS NOT A REMOVAL. A comment mentioning it, or a `: "$NAME"`, satisfied a
# search for the name and removed nothing — the check would have been green while the resource leaked.
# `rm -f` is not accepted either: it does nothing at all to a directory, so a `mktemp -d` paired with it
# was another green that leaked. The requirement is a guarded RECURSIVE removal.
removed = {name for name in allocated if re.search(
    rf'^\s*\[ -n "\${name}" \]\s*&&\s*rm -(?:rf|fr) "\${name}"(?:\s|$)', body.group(1), re.M)}
missing = sorted(allocated - removed)
if missing:
    print("  never removed on an interrupted run:", ", ".join(missing)); sys.exit(1)
sys.exit(0 if allocated else 1)
PY
then PASS=$((PASS+1)); echo "  ok    every mktemp in this file is registered in cleanup()"
else FAIL=$((FAIL+1)); echo "  FAIL  a temporary resource is not registered in cleanup()"; fi
echo

echo "registration mirror — README against the live settings"
if [ -f .claude/settings.json ]; then
    if python3 - <<'PY'
import json, re, sys
readme = open("scripts/hooks/README.md", encoding="utf-8").read()
block = re.search(r"```json\n(.*?)```", readme, re.S)
if not block:
    print("  FAIL  README carries no json block to compare"); sys.exit(1)
mirrored = json.loads("{" + block.group(1).strip() + "}")
live = json.load(open(".claude/settings.json", encoding="utf-8"))
if mirrored.get("hooks") == live.get("hooks"):
    sys.exit(0)
print("  the README block and .claude/settings.json disagree:")
print("  README:", json.dumps(mirrored.get("hooks"), sort_keys=True))
print("  live:  ", json.dumps(live.get("hooks"), sort_keys=True))
sys.exit(1)
PY
    then PASS=$((PASS+1)); echo "  ok    README mirrors the armed registration"
    else FAIL=$((FAIL+1)); echo "  FAIL  README and .claude/settings.json disagree"; fi
else
    echo "  note  .claude/settings.json is absent, so no guard is armed in this checkout"
fi
echo

echo "session-end-check.sh — both directions, in a repository whose state we control"
# The silent half needs a genuinely clean, genuinely pushed repository, and both halves of that matter:
# with no remote at all, `HEAD --not --remotes` counts every commit as unpushed, which is correct and
# would make the clean case unreachable. So give the throwaway repo a real bare origin and push to it.
git init -q --bare "$MAINREPO.git" || exit 2
git -C "$MAINREPO" remote add origin "$MAINREPO.git" || exit 2
git -C "$MAINREPO" add -A >/dev/null 2>&1 || exit 2
git -C "$MAINREPO" -c user.email=t@t -c user.name=t commit -q -m fixtures >/dev/null 2>&1 || exit 2
git -C "$MAINREPO" push -q -u origin main >/dev/null 2>&1 || exit 2
CLEAN_OUT=$("$MAINREPO/scripts/hooks/session-end-check.sh" 2>&1)
if [ -z "$CLEAN_OUT" ]; then
    PASS=$((PASS+1)); echo "  ok    a clean tree is completely silent"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a clean tree printed ${#CLEAN_OUT} chars: $CLEAN_OUT"
fi
: > "$MAINREPO/app/src/main/Leftover.kt"
DIRTY_OUT=$("$MAINREPO/scripts/hooks/session-end-check.sh" 2>&1)
if printf '%s' "$DIRTY_OUT" | grep -q "1 file(s) dirty"; then
    PASS=$((PASS+1)); echo "  ok    one untracked file is reported"
else
    FAIL=$((FAIL+1)); echo "  FAIL  one untracked file reported: ${DIRTY_OUT:-nothing}"
fi
rm -f "$MAINREPO/app/src/main/Leftover.kt"
echo

echo "session-end-check.sh — against this checkout"
OUT=$("$HOOKS/session-end-check.sh" 2>&1)
DIRTY=$(( $(git status --porcelain | wc -l) ))
AHEAD=$(git rev-list --count '@{u}'..HEAD 2>/dev/null || git rev-list --count origin/main..HEAD 2>/dev/null || echo 0)
if [ "$DIRTY" -eq 0 ] && [ "$AHEAD" -eq 0 ]; then
    if [ -z "$OUT" ]; then PASS=$((PASS+1)); echo "  ok    clean tree is completely silent"
    else FAIL=$((FAIL+1)); echo "  FAIL  clean tree printed ${#OUT} chars"; fi
else
    if [ -n "$OUT" ]; then PASS=$((PASS+1)); echo "  ok    leftovers reported ($DIRTY dirty, $AHEAD unpushed)"
    else FAIL=$((FAIL+1)); echo "  FAIL  $DIRTY dirty and $AHEAD unpushed, reported nothing"; fi
fi
echo
echo "post-sync-cleanup.sh — reports on fetch/pull, silent otherwise, and NEVER removes"
# Silent on a command that is not a fetch/pull.
PSC_OUT=$(printf '%s' '{"tool_input":{"command":"ls -la"}}' | "$HOOKS/post-sync-cleanup.sh" 2>&1); PSC_RC=$?
if [ -z "$PSC_OUT" ] && [ "$PSC_RC" -eq 0 ]; then
    PASS=$((PASS+1)); echo "  ok    a non-git command is silent and exits 0"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a non-git command printed '${PSC_OUT}' rc=$PSC_RC"
fi
# A pull is handled and must never block (exit 0). Output depends on repo state, so it is not asserted.
printf '%s' '{"tool_input":{"command":"git pull"}}' | "$HOOKS/post-sync-cleanup.sh" >/dev/null 2>&1; PSC_RC=$?
if [ "$PSC_RC" -eq 0 ]; then
    PASS=$((PASS+1)); echo "  ok    a git pull is handled and never blocks (exit 0)"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a git pull payload exited $PSC_RC"
fi
# THE SAFETY PROPERTY: a fetch/pull is a READ, so the hook must leave every worktree in place. Count the
# registered worktrees around a pull payload; the report path may print, but it may not remove.
WT_BEFORE=$(git worktree list 2>/dev/null | wc -l | tr -d ' ')
printf '%s' '{"tool_input":{"command":"git fetch --prune"}}' | "$HOOKS/post-sync-cleanup.sh" >/dev/null 2>&1 || true
WT_AFTER=$(git worktree list 2>/dev/null | wc -l | tr -d ' ')
if [ "$WT_BEFORE" = "$WT_AFTER" ]; then
    PASS=$((PASS+1)); echo "  ok    a fetch/pull removes no worktree ($WT_BEFORE before and after)"
else
    FAIL=$((FAIL+1)); echo "  FAIL  worktree count moved from $WT_BEFORE to $WT_AFTER across a fetch payload"
fi
echo

echo "cleanup-merged-worktrees.sh — an unproven worktree is REFUSED, never deleted (end to end)"
# The destructive path, exercised for real: a genuine worktree in a throwaway repo with NO GitHub remote,
# so the merged-PR proof cannot pass. --apply must refuse and the worktree must survive. This is the
# property that matters most, and read-only unit assertions could not reach it.
DWT_REPO=$(mktemp -d) || exit 2
git init -q -b main "$DWT_REPO" >/dev/null 2>&1 || exit 2
( cd "$DWT_REPO" && git -c user.email=t@t -c user.name=t commit -q --allow-empty -m base ) >/dev/null 2>&1 || exit 2
DWT_WT="$DWT_REPO/.claude/worktrees/task"
git -C "$DWT_REPO" worktree add -q "$DWT_WT" -b feat/task >/dev/null 2>&1 || exit 2
# cwd here is this checkout (not inside the throwaway worktree), so the self-guard does not fire; the
# refusal must come from the merged-PR proof failing on a repo with no remote.
"$PWD/scripts/cleanup-merged-worktrees.sh" --repo "$DWT_REPO" --apply "$DWT_WT" >/dev/null 2>&1 || true
if [ -d "$DWT_WT" ]; then
    PASS=$((PASS+1)); echo "  ok    a worktree with no merged PR survives --apply"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a worktree with no merged PR was DELETED by --apply"
fi
# And an unscoped --apply is refused with a nonzero usage exit, deleting nothing.
if "$PWD/scripts/cleanup-merged-worktrees.sh" --repo "$DWT_REPO" --apply >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); echo "  FAIL  an unscoped --apply was accepted"
else
    PASS=$((PASS+1)); echo "  ok    an unscoped --apply is refused"
fi
echo

echo "cleanup-merged-worktrees.sh — rescues go to the agent artifact library, never the checkout"
RR_FN=$(mktemp "${TMPDIR:-/tmp}/rr-fn.XXXXXX")
sed -n '/^rescue_root() {/,/^}/p' "$PWD/scripts/cleanup-merged-worktrees.sh" > "$RR_FN"
RR_TMP=$(mktemp -d "${TMPDIR:-/tmp}/rr-lib.XXXXXX")
rr_call() { bash -c '. "$1"; rescue_root' _ "$RR_FN"; }
rr_got=$(AGENT_ARTIFACTS_ROOT="$RR_TMP" rr_call)
# TMPDIR ends in "/", so mktemp returns a "//" path the CLI normalises: compare the normalised form.
rr_want="$(cd "$RR_TMP" && pwd)/enviouswispr-android/rescued-worktrees"
if [ -s "$RR_FN" ] && [ -x "$HOME/.claude/bin/artifact" ] && [ "$rr_got" = "$rr_want" ]; then
    PASS=$((PASS+1)); echo "  ok    the rescue destination is the library's enviouswispr-android/rescued-worktrees"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the rescue destination is not the library folder"
fi
if HOME="$RR_TMP" rr_call >/dev/null 2>&1; then
    FAIL=$((FAIL+1)); echo "  FAIL  a missing artifact CLI still produced a rescue destination"
else
    PASS=$((PASS+1)); echo "  ok    a missing artifact CLI refuses (no checkout fallback)"
fi
if grep -q '_rescued-worktrees' "$PWD/scripts/cleanup-merged-worktrees.sh"; then
    FAIL=$((FAIL+1)); echo "  FAIL  the cleanup engine still names the in-checkout rescue folder"
else
    PASS=$((PASS+1)); echo "  ok    the cleanup engine no longer names the in-checkout rescue folder"
fi

echo "cleanup-merged-worktrees.sh — the submodule objection is overridden ONLY on a clean, unlocked tree"
# A gitlink in HEAD makes `git worktree remove` refuse every tree that lists it. The predicate that
# answers that objection is exercised both ways in a throwaway repo with a real gitlink: clean tree →
# true; a modified file, a lock, or any other refusal text → false. The --force it gates is what
# reclaims a merged worktree in this repo (llama.cpp), so both directions matter.
SM_REPO=$(mktemp -d) || exit 2
SM_SUB=$(mktemp -d) || exit 2
SM_NEST=$(mktemp -d) || exit 2
# A real upstream for the submodule, so the gitlink is a commit the module repository can sit on. The
# submodule itself lists a nested submodule (Codex 2026-09-18 reproduced a nested embedded repository
# lost by an inventory that read only the top-level index).
git init -q -b main "$SM_NEST" >/dev/null 2>&1 || exit 2
( cd "$SM_NEST" && printf 'n\n' > deep && git add deep && git -c user.email=t@t -c user.name=t commit -q -m nest ) >/dev/null 2>&1 || exit 2
SM_NESTSHA=$(git -C "$SM_NEST" rev-parse HEAD)
git init -q -b main "$SM_SUB" >/dev/null 2>&1 || exit 2
( cd "$SM_SUB" && printf 's\n' > lib && git add lib \
    && git update-index --add --cacheinfo "160000,$SM_NESTSHA,nested" \
    && git -c user.email=t@t -c user.name=t commit -q -m sub ) >/dev/null 2>&1 || exit 2
SM_SUBSHA=$(git -C "$SM_SUB" rev-parse HEAD)
git init -q -b main "$SM_REPO" >/dev/null 2>&1 || exit 2
( cd "$SM_REPO" && printf 'x\n' > tracked && git add tracked \
    && git update-index --add --cacheinfo "160000,$SM_SUBSHA,third_party/sub" \
    && git -c user.email=t@t -c user.name=t commit -q -m base ) >/dev/null 2>&1 || exit 2
SM_WT="$SM_REPO/.claude/worktrees/task"
git -C "$SM_REPO" worktree add -q "$SM_WT" -b feat/task >/dev/null 2>&1 || exit 2
# git refuses when the worktree's own git dir has a `modules/` directory (left behind by `submodule
# update --init` inside the worktree and NOT removed by `submodule deinit`), or when the gitlink's path
# is populated. The first is the state every worktree in this repo is left in (git's own source calls
# it a known false positive), so that is what is staged here.
# The module repository as `submodule update --init` then `deinit` leave it: detached at the pinned
# gitlink. Work of its own is added further down, where the move-aside is asserted.
# A module repository under `modules/` IS a git dir (HEAD, config, objects at its top), so it is built
# bare and addressed with --git-dir, exactly as the script reads it.
SM_MOD="$SM_REPO/.git/worktrees/task/modules/third_party/sub"
git init -q --bare "$SM_MOD" >/dev/null 2>&1 || exit 2
git --git-dir="$SM_MOD" fetch -q "$SM_SUB" main >/dev/null 2>&1 || exit 2
git --git-dir="$SM_MOD" update-ref --no-deref HEAD "$SM_SUBSHA" >/dev/null 2>&1 || exit 2
# git's porcelain listing prints the REAL path (macOS mktemp lives under a /var symlink); the lock
# helper compares strings against that listing, so the test hands it the same spelling.
SM_WT=$(cd "$SM_WT" && pwd -P)
SM_ERR=$(git -C "$SM_REPO" worktree remove "$SM_WT" 2>&1 >/dev/null) || true
SM_FN=$(mktemp) || exit 2
sed -n '/^submodule_only_refusal() {/,/^}/p; /^rescue_submodule_repositories() {/,/^}/p; /^worktree_is_locked() {/,/^}/p' "$PWD/scripts/cleanup-merged-worktrees.sh" > "$SM_FN"
sm_check() { ( cd "$SM_REPO" && . "$SM_FN" && submodule_only_refusal "$1" "$2" ); }
sm_rescue() { ( cd "$SM_REPO" && . "$SM_FN" && rescue_submodule_repositories "$1" feat/task "$2" ); }
case "$SM_ERR" in
    *"working trees containing submodules cannot be moved or removed"*)
        PASS=$((PASS+1)); echo "  ok    git refuses a gitlinked worktree with the submodule message (the regression is real)" ;;
    *)
        FAIL=$((FAIL+1)); echo "  FAIL  git did not refuse the gitlinked worktree: $SM_ERR" ;;
esac
if sm_check "$SM_WT" "$SM_ERR"; then
    PASS=$((PASS+1)); echo "  ok    a clean, unlocked tree: the objection is answered"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a clean, unlocked tree was not recognised"
fi
if sm_check "$SM_WT" "fatal: '$SM_WT' contains modified or untracked files, use --force to delete it"; then
    FAIL=$((FAIL+1)); echo "  FAIL  a different refusal text was accepted"
else
    PASS=$((PASS+1)); echo "  ok    any other refusal text is honored"
fi
printf 'y\n' >> "$SM_WT/tracked"
if sm_check "$SM_WT" "$SM_ERR"; then
    FAIL=$((FAIL+1)); echo "  FAIL  a modified file did not block the override"
else
    PASS=$((PASS+1)); echo "  ok    a modified file blocks the override"
fi
git -C "$SM_WT" checkout -q -- tracked
git -C "$SM_REPO" worktree lock "$SM_WT" >/dev/null 2>&1
if sm_check "$SM_WT" "$SM_ERR"; then
    FAIL=$((FAIL+1)); echo "  FAIL  a locked tree did not block the override"
else
    PASS=$((PASS+1)); echo "  ok    a lock blocks the override"
fi
git -C "$SM_REPO" worktree unlock "$SM_WT" >/dev/null 2>&1
# An untracked file hidden by config (Codex 2026-09-18 reproduced the deletion): the flags are pinned.
printf 'w\n' > "$SM_WT/scratch.txt"
git -C "$SM_WT" config status.showUntrackedFiles no
if sm_check "$SM_WT" "$SM_ERR"; then
    FAIL=$((FAIL+1)); echo "  FAIL  an untracked file hidden by status.showUntrackedFiles=no did not block the override"
else
    PASS=$((PASS+1)); echo "  ok    an untracked file blocks the override even when config hides it"
fi
rm -f "$SM_WT/scratch.txt"
git -C "$SM_WT" config --unset status.showUntrackedFiles
# --force deletes the submodule repositories with the tree, and what one holds cannot be judged (Codex
# 2026-09-18 reproduced a local branch, then a stored repository no gitlink names, then a local tag and
# an embedded repository, each passing an inspection). So they are moved aside WHOLE. Stage every
# reproduced hiding place at once and assert each survives under the rescue destination.
git --git-dir="$SM_MOD" branch wip "$SM_SUBSHA" >/dev/null 2>&1
git --git-dir="$SM_MOD" tag keep-tag "$SM_SUBSHA" >/dev/null 2>&1
SM_OLD="$SM_REPO/.git/worktrees/task/modules/old/sub"
git init -q --bare "$SM_OLD" >/dev/null 2>&1 || exit 2
git --git-dir="$SM_OLD" fetch -q "$SM_SUB" main >/dev/null 2>&1 || exit 2
git --git-dir="$SM_OLD" branch keep "$SM_SUBSHA" >/dev/null 2>&1
# A repository embedded at <submodule>/.git (a plain clone at the pinned commit): the tree stays clean,
# and `modules/` is not where this one lives.
git clone -q "$SM_SUB" "$SM_WT/third_party/sub" >/dev/null 2>&1 || exit 2
git -C "$SM_WT/third_party/sub" branch emb "$SM_SUBSHA" >/dev/null 2>&1
# ...and a submodule nested inside it, also embedded, with a tag of its own.
git clone -q "$SM_NEST" "$SM_WT/third_party/sub/nested" >/dev/null 2>&1 || exit 2
git -C "$SM_WT/third_party/sub/nested" tag deep-tag "$SM_NESTSHA" >/dev/null 2>&1
if [ -d "$SM_WT/third_party/sub/.git" ] && [ -d "$SM_WT/third_party/sub/nested/.git" ] && sm_check "$SM_WT" "$SM_ERR"; then
    PASS=$((PASS+1)); echo "  ok    clean embedded and nested submodule repositories keep the tree answered (the override would run)"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the embedded or nested submodule repository was not staged or blocked the override"
fi
# A destination inside the tree about to be deleted is refused and nothing moves.
if sm_rescue "$SM_WT" "$SM_WT/rescued" >/dev/null 2>&1 || [ ! -d "$SM_MOD" ] || [ ! -d "$SM_WT/third_party/sub/.git" ]; then
    FAIL=$((FAIL+1)); echo "  FAIL  a rescue destination inside the worktree was accepted or something moved"
else
    PASS=$((PASS+1)); echo "  ok    a rescue destination inside the worktree is refused and nothing moves"
fi
SM_RESCUE_ROOT="$SM_REPO/.claude/_rescued-worktrees"
if sm_rescue "$SM_WT" "$SM_RESCUE_ROOT" >/dev/null 2>&1; then
    PASS=$((PASS+1)); echo "  ok    the submodule repositories are moved aside"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the submodule repositories could not be moved aside"
fi
SM_DEST=$(ls -d "$SM_RESCUE_ROOT"/feat-task-*-submodules.* 2>/dev/null | head -1)
if [ -n "$SM_DEST" ] && git --git-dir="$SM_DEST/modules/third_party/sub" rev-parse --verify -q refs/heads/wip >/dev/null \
    && git --git-dir="$SM_DEST/modules/third_party/sub" rev-parse --verify -q refs/tags/keep-tag >/dev/null; then
    PASS=$((PASS+1)); echo "  ok    the module repository, its local branch and its local tag survive whole"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the module repository's branch or tag did not survive the move"
fi
if [ -n "$SM_DEST" ] && git --git-dir="$SM_DEST/modules/old/sub" rev-parse --verify -q refs/heads/keep >/dev/null; then
    PASS=$((PASS+1)); echo "  ok    a stored repository no gitlink names survives whole"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the stored repository no gitlink names did not survive the move"
fi
if [ -n "$SM_DEST" ] && git --git-dir="$SM_DEST/embedded/third_party/sub/.git" rev-parse --verify -q refs/heads/emb >/dev/null; then
    PASS=$((PASS+1)); echo "  ok    an embedded submodule repository survives whole"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the embedded submodule repository did not survive the move"
fi
if [ -n "$SM_DEST" ] && git --git-dir="$SM_DEST/embedded/third_party/sub/nested/.git" rev-parse --verify -q refs/tags/deep-tag >/dev/null; then
    PASS=$((PASS+1)); echo "  ok    a submodule nested inside a submodule survives whole"
else
    FAIL=$((FAIL+1)); echo "  FAIL  the nested submodule repository did not survive the move"
fi
if [ ! -e "$SM_MOD" ] && [ ! -e "$SM_OLD" ] && [ ! -e "$SM_WT/third_party/sub/.git" ] && [ ! -e "$SM_WT/third_party/sub/nested/.git" ]; then
    PASS=$((PASS+1)); echo "  ok    nothing that was moved is left behind for --force to delete"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a moved repository is still in the tree"
fi
# With nothing left to move the rescue succeeds and makes no second destination.
if sm_rescue "$SM_WT" "$SM_RESCUE_ROOT" >/dev/null 2>&1 && [ "$(ls -d "$SM_RESCUE_ROOT"/feat-task-*-submodules.* 2>/dev/null | wc -l | tr -d ' ')" = 1 ]; then
    PASS=$((PASS+1)); echo "  ok    nothing to move is success with no new destination"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a rescue with nothing to move failed or made a second destination"
fi
# The override itself: --force on the clean tree removes it, which plain remove could not.
if git -C "$SM_REPO" worktree remove --force "$SM_WT" >/dev/null 2>&1 && [ ! -d "$SM_WT" ]; then
    PASS=$((PASS+1)); echo "  ok    --force removes the clean gitlinked tree"
else
    FAIL=$((FAIL+1)); echo "  FAIL  --force did not remove the clean gitlinked tree"
fi
echo

echo "change-digest.sh — the fingerprint a validation receipt is pinned to"
# Every digest invocation is checked. Comparing two EMPTY strings reports "same", so a script that had
# stopped working entirely would pass the two controls that assert sameness.
# It RETURNS NON-ZERO on failure rather than printing anything. An earlier version printed a unique
# marker so two failures could not compare equal — but a unique marker also DIFFERS from a valid digest,
# so every control expecting "differs" passed when its second invocation failed. Both directions have to
# be unsatisfiable by a broken script, and the only value that manages that is no value at all.
digest() {
    local out
    out=$(scripts/change-digest.sh 2>/dev/null) || return 2
    [ -n "$out" ] || return 2
    printf '%s' "$out"
}
check() {  # check <name> <same|differs> <before> <after>
    local got="differs"; [ "$3" = "$4" ] && got="same"
    if [ "$got" = "$2" ]; then PASS=$((PASS+1)); printf '  ok    %-58s %s\n' "$1" "$got"
    else FAIL=$((FAIL+1)); printf '  FAIL  %-58s wanted %s, got %s\n' "$1" "$2" "$got"; fi
}
# A FIXED path in the real working tree would overwrite and then delete a real file of that name, and
# every mutation below is checked, because a `git add` that silently failed would make the control that
# matters most — "staging does not move it" — pass without staging anything.
# A DIRECTORY reserved by mktemp, with the probe inside it. `mktemp -u` reserved nothing, so another
# process could take the name first; creating the file instead put an empty probe INTO the baseline, and
# then "removing it returns to the baseline" compared against a tree that already contained it. A
# reserved directory that is empty at baseline avoids both.
DIG_DIR=$(mktemp -d "scripts/.digest-control-XXXXXX") || exit 2
DIG_PROBE="$DIG_DIR/probe"
BASE_DIGEST=$(digest) || exit 2
THIS=$(digest) || exit 2
check "the same tree twice"                    same    "$BASE_DIGEST" "$THIS"
printf 'probe\n' > "$DIG_PROBE" || exit 2
UNTRACKED_DIGEST=$(digest) || exit 2
check "one new untracked file"                 differs "$BASE_DIGEST" "$UNTRACKED_DIGEST"
git add "$DIG_PROBE" >/dev/null 2>&1 || exit 2
# THE ONE THAT MATTERS. `git add` is the next step of the normal Phase 3 route to a commit, so a digest
# that moved here would fail correct runs and be disabled rather than fixed.
THIS=$(digest) || exit 2
check "staging that file does not move it"     same    "$UNTRACKED_DIGEST" "$THIS"
chmod +x "$DIG_PROBE" || exit 2
THIS=$(digest) || exit 2
check "the executable bit moves it"            differs "$UNTRACKED_DIGEST" "$THIS"
# Staging a DELETION was the other half of the same defect, so it gets the same control.
git rm -q --cached -f "$DIG_PROBE" >/dev/null 2>&1 || exit 2
rm -f "$DIG_PROBE" || exit 2
THIS=$(digest) || exit 2
check "removing it returns to the baseline"    same    "$BASE_DIGEST" "$THIS"
# The real object database must not grow. `git add -A` writes a blob per file and `write-tree` writes the
# trees; sent to the real store they would be unreachable garbage after every validation run.
# The content must be UNIQUE and must exist only between the two counts. Measuring after the probe was
# removed counted a tree whose blobs the object database already had, so a digest writing into the real
# store would have shown no growth at all.
LEAK_PROBE="$DIG_DIR/object-leak-$RANDOM-$RANDOM"
printf 'unique %s %s\n' "$RANDOM" "$RANDOM" > "$LEAK_PROBE" || exit 2
OBJ_BEFORE=$(find .git/objects -type f | wc -l | tr -d " ")
digest >/dev/null || exit 2
OBJ_AFTER=$(find .git/objects -type f | wc -l | tr -d " ")
rm -f "$LEAK_PROBE" || exit 2
if [ "$OBJ_BEFORE" = "$OBJ_AFTER" ]; then
    PASS=$((PASS+1)); echo "  ok    hashing new content leaves no loose objects behind"
else
    FAIL=$((FAIL+1)); echo "  FAIL  hashing new content left $((OBJ_AFTER - OBJ_BEFORE)) loose object(s)"
fi
# A repository with NO COMMITS has no HEAD to read, which is the enumeration failing. The point of the
# control is that a failure produces no digest at all: a well-formed hash of an unknown subset would be
# the most confident-looking wrong answer this script could give.
DIG_REPO=$(mktemp -d) || exit 2
git init -q -b main "$DIG_REPO" || exit 2
mkdir -p "$DIG_REPO/scripts" || exit 2
cp scripts/change-digest.sh "$DIG_REPO/scripts/" || exit 2
DIG_OUT=$("$DIG_REPO/scripts/change-digest.sh" 2>/dev/null); DIG_RC=$?
if [ "$DIG_RC" -eq 2 ] && [ -z "$DIG_OUT" ]; then
    PASS=$((PASS+1)); echo "  ok    a failed enumeration exits 2 and prints nothing"
else
    FAIL=$((FAIL+1)); echo "  FAIL  a failed enumeration gave exit $DIG_RC and '${DIG_OUT}'"
fi
rm -rf "$DIG_REPO"
echo

echo "$PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
