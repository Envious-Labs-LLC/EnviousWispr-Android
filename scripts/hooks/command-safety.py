#!/usr/bin/env python3
"""The Bash guard: the shell write shapes, and the one token that turns git's own hooks off.

THE COMMIT CHECK USED TO LIVE HERE, AND MOVING IT OUT IS THE POINT. It tried to predict, from the TEXT of
a command, whether a commit was about to happen and what it would contain. Five review rounds each found
another form it got wrong — an option value that looked like a flag, `--dry-run`, a bare positional
pathspec, `-S` swallowing `-a`, `git -C.`, `env FOO=1 git`, a bare `&`, a newline splitting two lines.
Those were not eight defects. They were one: git's option grammar and the shell's grammar are not ours,
and a private parser for either has no last divergence. `scripts/githooks/pre-commit` asks git instead, at
the moment the staged set actually exists, and `scripts/githooks/reference-transaction` guards every
update to `refs/heads/main` — including the merges, rebases, fast-forwards and resets that move the
branch without creating a commit for any commit hook to see.

THREAT MODEL, carried over from macOS `git_target.py` because it BOUNDS THE WORK. The only actor here is
Claude, often five or more concurrent instances, and THERE IS NO ADVERSARY. These gates enforce workflow
etiquette so cooperative agents do not corrupt `main`. The failure to prevent is the path-of-least-
resistance mistake, never a deliberately obfuscated evasion. **Do not build an evasion-proof parser.**

WHAT IS LEFT HERE, and why neither piece can move to a git hook.

1. THE WRITE SHAPES. Measured 2026-08-30: every file written during the session that designed this guard
   went through a Bash heredoc, including the design document itself. An Edit/Write matcher would have
   watched that happen and said nothing, and git never sees a write that is not a commit. So `> path`,
   `>> path`, `>| path`, `tee path` and `sed -i` into a ship path on `main` are denied here. The set of
   ways to write a file is open, so this will never be complete, and it does not need to be: to reach
   `main`, a write has to move that ref, and the reference-transaction hook is on it.

2. `--no-verify`, which skips the applicable verification hooks, including the commit check for whichever
   git operation is running. This is GR-NEVER-WEAKEN-GUARDRAILS at the only place that can see it coming.

   **It is matched as a bare token anywhere in a git command, and that has ONE known false positive:
   `git commit -m --no-verify`, where the flag is the commit MESSAGE.** Naming it is the point. Telling
   an option from an option's VALUE is exactly the grammar this file just deleted 150 lines of, and
   reintroducing it for one implausible message is the trade the threat model exists to refuse. The cost
   is bounded and visible: a denial that names the token, on a commit message nobody writes by accident,
   which the author fixes by wording the message differently. Weigh that against what the general parser
   cost — eight false denials of ordinary work across five review rounds — and this is the cheaper side.

Exits 0 silently to allow; emits a deny and exits 0 to block. Fails OPEN on its own error: a broken guard
must not block every command.
"""

import glob
import json
import os
import re
import shlex
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ship_paths import is_ship_path  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

# The shell operators that end one command and begin the next. A bare `&` and a NEWLINE are both here
# because both start a new command, and while either was missing a whole command hid behind an earlier one.
SHELL_BREAKS = {"|", "||", "&", "&&", ";", "\n"}

# A leading `VAR=value` is an environment assignment, not the command.
ASSIGNMENT = re.compile(r"[A-Za-z_]\w*=")


def deny(reason: str) -> None:
    print(json.dumps({"hookSpecificOutput": {"hookEventName": "PreToolUse",
                                             "permissionDecision": "deny",
                                             "permissionDecisionReason": reason}}))
    sys.exit(0)


def branch() -> str:
    try:
        return subprocess.run(["git", "rev-parse", "--abbrev-ref", "HEAD"],
                              cwd=ROOT, capture_output=True, text=True).stdout.strip()
    except Exception:
        # NOT just OSError: `text=True` DECODES git's output, and a branch name carrying bytes the
        # locale cannot decode raises UnicodeDecodeError, which would escape `main`, print a traceback,
        # exit 1 with no decision, and let the command through — the guard disarmed by the thing it uses
        # to decide. Same class as the plan gate's write and read paths.
        return ""


def shell_tokens(command: str) -> list[str]:
    """The command split as SHELL SYNTAX, with operators kept as their own tokens.

    `shlex.split` folds `>` and `|` into whatever word they touch, so it can neither find a redirect nor
    see where one command ends and the next begins. A newline has to be BOTH removed from whitespace and
    added to the operators — removing it alone glues two lines into a single token. A newline inside
    quotes is untouched by this, which the controls assert.
    """
    lexer = shlex.shlex(command, posix=True, punctuation_chars="|&;<>\n")
    lexer.whitespace = " \t\r"
    lexer.whitespace_split = True
    try:
        return list(lexer)
    except ValueError:
        return []


def split_unquoted_commands(command: str) -> list[str]:
    """Split raw shell string on unquoted, unescaped ;, |, ||, |&, &, &&, newline (preserving >&, <&, &>, &>> redirections)."""
    parts: list[str] = []
    buf: list[str] = []
    i, n = 0, len(command)
    single = double = dollar_single = False
    while i < n:
        c = command[i]
        if single:
            buf.append(c)
            if c == "'":
                single = False
            i += 1
            continue
        if dollar_single:
            buf.append(c)
            if c == "\\" and i + 1 < n:
                buf.append(command[i + 1])
                i += 2
                continue
            if c == "'":
                dollar_single = False
            i += 1
            continue
        if double:
            buf.append(c)
            if c == "\\" and i + 1 < n:
                buf.append(command[i + 1])
                i += 2
                continue
            if c == '"':
                double = False
            i += 1
            continue
        if c == "\\" and i + 1 < n:
            buf.append(c)
            buf.append(command[i + 1])
            i += 2
            continue
        if c == "$" and i + 1 < n and command[i + 1] == "'":
            buf.append("$'")
            dollar_single = True
            i += 2
            continue
        if c == "'":
            single = True
            buf.append(c)
            i += 1
            continue
        if c == '"':
            double = True
            buf.append(c)
            i += 1
            continue
        if command.startswith(("&&", "||", "|&"), i):
            seg = "".join(buf).strip()
            if seg:
                parts.append(seg)
            buf = []
            i += 2
            continue
        if c == "|" and i > 0 and command[i - 1] == ">":
            buf.append(c)
            i += 1
            continue
        if c in ";|\n":
            seg = "".join(buf).strip()
            if seg:
                parts.append(seg)
            buf = []
            i += 1
            continue
        if c == "&":
            prev_c = command[i - 1] if i > 0 else ""
            next_c = command[i + 1] if i + 1 < n else ""
            if prev_c in "<>" or next_c == ">":
                buf.append(c)
                i += 1
                continue
            seg = "".join(buf).strip()
            if seg:
                parts.append(seg)
            buf = []
            i += 1
            continue
        buf.append(c)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        parts.append(tail)
    return parts


SELF_CONTAINED_REDIR_RE = re.compile(r"^(?:\d*[<>]&(?:\d+|-))$")
TARGET_REDIR_OP_RE = re.compile(r"^(?:&>>|&>|\d*(?:>>|>\||>&|<&|<>|>|<))$")


def tokenize_shell_segment(raw_seg: str) -> list[str]:
    """Quote-aware POSIX + Bash (`$'...'`) word and redirection tokenizer for one unquoted command segment."""
    tokens: list[str] = []
    i, n = 0, len(raw_seg)
    while i < n:
        while i < n and raw_seg[i] in " \t\r":
            i += 1
        if i >= n:
            break
        m_self = re.match(r"^(\d*[<>]&(?:\d+|-))(?=$|[ \t\r<>])", raw_seg[i:])
        if m_self:
            tokens.append(m_self.group(1))
            i += len(m_self.group(1))
            continue
        m_op = re.match(r"^(&>>|&>|\d*(?:>>|>\||>&|<&|<>|>|<))", raw_seg[i:])
        if m_op and (not raw_seg[i].isdigit() or raw_seg[i + len(m_op.group(1)) - 1] in "<>&|"):
            op_str = m_op.group(1)
            if any(ch in op_str for ch in "<>"):
                tokens.append(op_str)
                i += len(op_str)
                continue
        wbuf: list[str] = []
        while i < n and raw_seg[i] not in " \t\r":
            if raw_seg[i] in "<>" and wbuf and all(ch.isdigit() for ch in wbuf):
                fd_prefix = "".join(wbuf)
                rest_sub = fd_prefix + raw_seg[i:]
                ms2 = re.match(r"^(\d*[<>]&(?:\d+|-))(?=$|[ \t\r<>])", rest_sub)
                if ms2:
                    tokens.append(ms2.group(1))
                    i += len(ms2.group(1)) - len(fd_prefix)
                    wbuf = []
                    break
                mo2 = re.match(r"^(\d*(?:>>|>\||>&|<&|<>|>|<))", rest_sub)
                if mo2:
                    tokens.append(mo2.group(1))
                    i += len(mo2.group(1)) - len(fd_prefix)
                    wbuf = []
                    break
            elif raw_seg[i] in "<>":
                break
            c = raw_seg[i]
            if c == "'":
                i += 1
                while i < n and raw_seg[i] != "'":
                    wbuf.append(raw_seg[i])
                    i += 1
                if i < n:
                    i += 1
                continue
            if c == "$" and i + 1 < n and raw_seg[i + 1] == "'":
                i += 2
                while i < n and raw_seg[i] != "'":
                    if raw_seg[i] == "\\" and i + 1 < n:
                        nxt = raw_seg[i + 1]
                        esc_map = {"n": "\n", "t": "\t", "r": "\r", "\\": "\\", "'": "'", '"': '"'}
                        wbuf.append(esc_map.get(nxt, nxt))
                        i += 2
                        continue
                    wbuf.append(raw_seg[i])
                    i += 1
                if i < n:
                    i += 1
                continue
            if c == '"':
                i += 1
                while i < n and raw_seg[i] != '"':
                    if raw_seg[i] == "\\" and i + 1 < n and raw_seg[i + 1] in ('"', "\\", "$", "`", "\n"):
                        if raw_seg[i + 1] != "\n":
                            wbuf.append(raw_seg[i + 1])
                        i += 2
                        continue
                    wbuf.append(raw_seg[i])
                    i += 1
                if i < n:
                    i += 1
                continue
            if c == "\\" and i + 1 < n:
                if raw_seg[i + 1] != "\n":
                    wbuf.append(raw_seg[i + 1])
                i += 2
                continue
            wbuf.append(c)
            i += 1
        if wbuf:
            tokens.append("".join(wbuf))
    return tokens


def command_segments_from_raw(command: str) -> list[list[str]]:
    segs: list[list[str]] = []
    for raw_seg in split_unquoted_commands(command):
        toks = tokenize_shell_segment(raw_seg)
        if toks:
            segs.append(toks)
    return segs


def parse_segment_prefix(segment: list[str]) -> "tuple[str | None, list[str], dict[str, str]]":
    env_map: dict[str, str] = {}
    index = 0
    while index < len(segment):
        tok = segment[index]
        if SELF_CONTAINED_REDIR_RE.match(tok):
            index += 1
            continue
        if TARGET_REDIR_OP_RE.match(tok):
            index += 2
            continue
        if ASSIGNMENT.match(tok):
            k, v = tok.split("=", 1)
            env_map[k] = v
            index += 1
            continue
        break
    if index >= len(segment):
        return None, [], env_map
    name = os.path.basename(segment[index])
    rest = segment[index + 1:]
    if name == "env":
        while rest and (ASSIGNMENT.match(rest[0]) or rest[0] in ("-i", "--ignore-environment")):
            if ASSIGNMENT.match(rest[0]):
                k, v = rest[0].split("=", 1)
                env_map[k] = v
            rest = rest[1:]
        if not rest:
            return None, [], env_map
        name, rest = os.path.basename(rest[0]), rest[1:]
    return name, rest, env_map


def executable(segment: list[str]) -> "tuple[str, list[str]] | None":
    """The command being RUN and its arguments, or None when the segment runs nothing."""
    name, rest, _ = parse_segment_prefix(segment)
    return (name, rest) if name is not None else None
    return name, segment[index + 1:]


def redirect_targets(tokens: list[str]) -> set[str]:
    """`> p`, `>> p` and `>| p` as SHELL SYNTAX, never as characters inside a quoted string.

    A regex over the raw command text cannot tell the two apart, so `printf 'see > app/src/Foo.kt'` —
    ordinary correct work — was denied as a write to a ship path.
    """
    return {tokens[i + 1] for i, tok in enumerate(tokens[:-1]) if tok in (">", ">>", ">|")}


def check_no_verify(segments: list[list[str]]) -> None:
    """A bare token match, accepting one named false positive rather than parsing git's options again.

    `--no-verify` turns off `scripts/githooks/pre-commit`, which is where the real commit check lives now.
    Denied on EVERY branch, not only `main`: skipping a hook is never the fix for what the hook says.

    `git commit -m --no-verify` is denied although the flag is the message. See the module docstring for
    why that is accepted and not fixed: distinguishing an option from its value is the grammar this file
    deleted, and it cost eight false denials of ordinary work while it was here.
    """
    for segment in segments:
        found = executable(segment)
        if found is None or found[0] != "git":
            continue
        if "--no-verify" in found[1]:
            deny(
                "BLOCKED: `--no-verify` turns off scripts/githooks/pre-commit, which is the check that "
                "keeps ship-path work off `main`.\n\n"
                "GR-NEVER-WEAKEN-GUARDRAILS has no local exception. If the hook is wrong, fix the hook; "
                "if it is right, take the work to a branch.\n\n"
                "  git checkout -b <type>/<issue>-<slug>"
            )


def check_connected_android_test(segments: list[list[str]]) -> None:
    """Gradle's connected-test tasks UNINSTALL the app, and the phone is the founder's daily driver.

    Measured twice, 2026-08-30 and 2026-08-31: one `./gradlew :app:connectedDebugAndroidTest` removed the
    app, both models, the dictation history, the custom words, and the accessibility, microphone and
    notification permissions granted by hand. Restoring it is 1.1 GB over the wire. Both times the rule
    saying so was already written in `.claude/knowledge/device-testing.md`, which is how we know a
    knowledge file is not the control.

    An EMULATOR target is allowed and needs no argument: there is nothing on it to lose. That is what
    makes this a road rather than a wall — the correct command is the one that still runs.
    """
    for segment in segments:
        found = executable(segment)
        if found is None:
            continue
        name, args = found
        # `bash ./gradlew ...` runs the same destructive task while presenting `bash` as the command.
        # Unwrapping one interpreter is not option grammar; it is the same executable one level down.
        #
        # Take the script as the FIRST non-flag and keep everything after it in order. Filtering all
        # flags out instead dropped Gradle's own, so `bash ./gradlew --dry-run :app:connected…` — which
        # executes nothing — was denied. `bash -c "<script>"` is NOT unwrapped: the command is one
        # string argument, and picking it apart is the grammar this file refuses to own.
        if name in ("bash", "sh", "zsh"):
            wrapper = next((i for i, arg in enumerate(args) if not arg.startswith("-")), None)
            if wrapper is None:
                continue
            name, args = os.path.basename(args[wrapper]), args[wrapper + 1:]
        if name not in ("gradlew", "gradle", "gradlew.bat"):
            continue
        # `--dry-run` prints the task graph and executes nothing, so it cannot uninstall. A bare token
        # test, deliberately: it can produce a false ALLOW only for a command that runs nothing.
        if any(arg in ("--dry-run", "-m") for arg in args):
            continue
        # `:app:connectedDebugAndroidTest`, `connectedAndroidTest` and `connectedCheck` all run the
        # instrumented suite and all uninstall. Read the task after the last colon so a `-P` flag whose
        # VALUE happens to contain the word is not a task.
        #
        # KNOWN AND ACCEPTED FALSE POSITIVE: `./gradlew help --task connectedDebugAndroidTest`, where
        # the task name is an option's VALUE and nothing runs. Telling an option from its value is the
        # grammar this file deleted 150 lines of, and review proposed reintroducing it as a list of
        # value-taking flags. That list's failure direction is a MISS, and a miss here wipes the
        # founder's phone while a false denial costs one retype. The cheaper side is to deny and name
        # it, exactly as `--no-verify` on a commit MESSAGE is named above.
        if not any(arg.rsplit(":", 1)[-1].lower().startswith("connected") for arg in args):
            continue
        serial = next((tok.split("=", 1)[1] for tok in segment
                       if tok.startswith("ANDROID_SERIAL=")), "")
        if serial.startswith("emulator-"):
            continue
        deny(
            "BLOCKED: a Gradle connected-test task uninstalls the app when it finishes, and uninstalling "
            "takes app-private storage with it — both models, the dictation history, the custom words, "
            "and the permissions granted by hand. Measured on the S26 on 2026-08-30 and again on "
            "2026-08-31; restoring it is 1.1 GB over the wire.\n\n"
            "Run the same tests with `am instrument`, which does not uninstall:\n\n"
            "  ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest\n"
            "  $ADB -s $D install -r app/build/outputs/apk/debug/app-debug.apk\n"
            "  $ADB -s $D install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk\n"
            "  $ADB -s $D shell 'am instrument -w -e class <fully.qualified.TestClass> "
            "com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner'\n\n"
            "Owner: .claude/knowledge/device-testing.md RULE: "
            "drive-the-instrumented-tests-with-am-instrument-not-gradle.\n\n"
            "On a throwaway emulator there is nothing to lose, so that target is allowed:\n\n"
            "  ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest"
        )


# THE ONE FRONT DOOR ONTO THE DEVICE (#177). The shapes below DRIVE a phone or the emulator, and each has
# a harness call that reads the result back and puts the device back afterwards. Reads (`logcat`,
# `dumpsys`, `getprop`, `pm`, `install`, `devices`, `screenrecord`) are not here: the guard is a road,
# and the road has to leave every read open or the reader routes around the wall. Founder 2026-09-20:
# a rule alone did not make the harness the first choice; this is the tool boundary Astra asked for.
RAW_DRIVING = {
    "input": "tap('label'), set_switch(...), nav(...) or unlock_emulator()",
    "uiautomator": "look(), find('label') or tree()",
    "screencap": "shot()",
    "monkey": "tap('label') or nav('page')",
}
ADB_VARIABLE = re.compile(r"^\$(?:ADB|\{ADB\}|A)$")


def check_raw_device_driving(segments: list[list[str]]) -> None:
    """Deny raw `adb shell input|uiautomator|screencap|monkey`, `adb emu`, and gRPC against the emulator.

    Same threat model as the rest of this file: cooperative agents, no adversary, no option grammar. The
    adb executable may be spelled as a path, as `$ADB` (the shell variable every recipe in this repo
    uses; the tokenizer keeps it literal), or as the emulator's own gRPC client. The subcommand is read
    after `-s <serial>`, `-d`, `-e` and `-t <id>`, the four target selectors adb has.
    """
    for segment in segments:
        found = executable(segment)
        if found is None:
            continue
        name, args = found
        if name == "grpcurl":
            # A METHOD target (`…EmulatorController/<method>`) is driving; the bare service name is what
            # `list` and `describe` take, and those read. Keying on the verb let `-authority describe
            # …/setMicrophoneState` through (review round 2).
            if any("EmulatorController/" in arg for arg in args):
                deny(
                    "BLOCKED: this drives the emulator's control service by hand. The harness owns that "
                    "endpoint and puts the emulator back afterwards:\n\n"
                    "  set_host_mic(False) / set_host_mic(True)   # the microphone switch, journaled\n"
                    "  inject_audio('utt.pcm')                    # inside `with open_recorder():`\n"
                    "  dictate_emulator('a sentence')             # one spoken take, judged by the editor\n"
                    "  launch_emulator()                          # boots with -grpc 8554\n\n"
                    "python3 -c \"import sys; sys.path.insert(0, 'scripts/uat'); from wispr_eyes import *; "
                    "print(dictate_emulator('and I will send the deck tomorrow'))\"\n\n"
                    "Owner: .claude/skills/wispr-eyes/SKILL.md."
                )
            continue
        if not (name == "adb" or ADB_VARIABLE.match(name)):
            continue
        rest = list(args)
        while rest and rest[0] in ("-s", "-t", "-d", "-e", "-H", "-P"):
            rest = rest[2:] if rest[0] in ("-s", "-t", "-H", "-P") else rest[1:]
        if not rest:
            continue
        if rest[0] == "emu":
            deny(
                "BLOCKED: the emulator console is driven by hand here. The harness owns the emulator:\n\n"
                "  launch_emulator(restart=True)   # the only place `emu kill` is sent\n"
                "  set_host_mic(False)             # replaces `emu avd hostmicoff`, over gRPC, journaled\n\n"
                "Owner: .claude/skills/wispr-eyes/SKILL.md, section \"The emulator\"."
            )
        if rest[0] != "shell":
            continue
        words = rest[1:]
        # `adb shell 'input tap 1 2'` arrives as one quoted word; split it the way the device shell will.
        if len(words) == 1:
            words = words[0].split()
        if not words or words[0] not in RAW_DRIVING:
            continue
        deny(
            f"BLOCKED: `adb shell {words[0]}` drives the device by hand, and nothing reads the result back "
            f"or puts the device back afterwards. Use the harness call instead: {RAW_DRIVING[words[0]]}.\n\n"
            "python3 -c \"import sys; sys.path.insert(0, 'scripts/uat'); from wispr_eyes import *; "
            "print(look())\"\n\n"
            "Every read (logcat, dumpsys, getprop, pm, install, screenrecord) is still allowed. A need the "
            "harness cannot meet is one more call in scripts/uat/wispr_eyes.py, never a raw command.\n"
            "Owner: .claude/skills/wispr-eyes/SKILL.md; rule: tools-and-apps.md RULE: "
            "drive-the-phone-through-wispr-eyes-before-any-raw-adb."
        )


def check_writes(tokens: list[str], segments: list[list[str]]) -> None:
    if branch() != "main":
        return  # the branch IS the protection
    targets = redirect_targets(tokens)
    for segment in segments:
        found = executable(segment)
        if found is None:
            continue
        name, args = found
        if name == "tee":
            targets.update(t for t in args if not t.startswith("-"))
        elif name == "sed" and any(a == "-i" or a == "--in-place" or a.startswith("-i.")
                                   or (a.startswith("-") and not a.startswith("--") and "i" in a[1:])
                                   for a in args):
            # `-i`, `-i.bak`, `--in-place`, and `-i` inside a cluster like `-Ei` are all in-place edits.
            targets.update(t for t in args if not t.startswith("-") and "/" in t)
    for raw in targets:
        rel = os.path.relpath(raw, ROOT) if os.path.isabs(raw) else raw
        if rel.startswith("..") or not is_ship_path(rel):
            continue
        deny(
            f"BLOCKED: this command writes to {rel}, a ship path, and you are on `main`.\n\n"
            f"An Edit/Write matcher cannot see a shell write, which is why this check exists here. "
            f"Measured 2026-08-30: every file written by the session that designed this guard went "
            f"through a Bash heredoc.\n\n"
            f"  git checkout -b <type>/<issue>-<slug>"
        )


CODEX_PROD_PATHS = ("app/src/main", "llama-android/src/main", "mnn-android/src/main", "native")
CODEX_SCRATCH_PREFIXES = (".codex-attachments/", ".wrangler/", ".validation/")
CODEX_EXEMPT_RE = re.compile(
    r"(?:^|[-_.])(refuter|consult|coverage|baseline|probe|design[-_]reset)(?:[-_.]|$)", re.I
)
CODEX_PAT_SUFFIX = re.compile(
    r"^(?P<stem>(?:.*(?:review|verify|chunk).*|whole-diff|diff|phase\d+[-_]code))[-_](?:r|round[-_]?)(?P<num>\d+)(?:[-_](?:full|delta|verify|review))?(?:\.[^.]+)?$",
    re.I,
)
CODEX_PAT_INFIX = re.compile(
    r"^(?P<prefix>[a-z0-9._-]+?)[-_](?:r|round[-_]?)(?P<num>\d+)[-_](?P<tag>review|verify|diff|code|chunk)(?:[-_]full)?(?:\.[^.]+)?$",
    re.I,
)
CODEX_PAT_PREFIX = re.compile(
    r"^(?:r|round[-_]?)(?P<num>\d+)[-_](?P<tag>review|verify|diff|code|whole-diff)(?:[-_]full)?(?:\.[^.]+)?$",
    re.I,
)
CODEX_TOP_VALUE_OPTS = {
    "-c", "--config", "--enable", "--disable", "-i", "--image",
    "-m", "--model", "-p", "--profile", "--local-provider",
    "-s", "--sandbox", "-C", "--cd", "--add-dir", "-a", "--ask-for-approval",
    "--output-schema", "--color", "-o", "--output-last-message",
    "--remote", "--remote-auth-token-env",
}
CODEX_TRIAGE_LINE_RE = re.compile(
    r"(?m)^[ \t]*(?:[-*][ \t]*)?\*{0,2}(?:(?i:Finding-triage|Triage|Class))\*{0,2}:\*{0,2}[ \t]*\*{0,2}`?(REPRODUCIBLE|HYPOTHETICAL|KNOWN[- ]LIMIT)\b([^\n]*)$"
)
CODEX_SCOPE_APPROVED_RE = re.compile(r"(?im)^[ \t]*(?:[-*][ \t]*)?Scope-approved:[ \t]*(\S.{11,})$")
CODEX_SCOPE_EXC_RE = re.compile(r"(?im)^[ \t]*(?:[-*][ \t]*)?Scope-exception:[ \t]*(\S.{11,})$")
CODEX_REVIEW_FIX_RE = re.compile(
    r"\b(?:review\s+r\d+|r\d+\s+fix(?:es)?|codex\s+r\d+|address(?:ed|ing)?\s+review)\b", re.I
)


def _codex_round_name(fname: str) -> "tuple[str, int] | None":
    if not fname or CODEX_EXEMPT_RE.search(fname) or re.search(r"(?:plan|grounded)", fname, re.I):
        return None
    base = fname[:-5] if fname.lower().endswith(".last") else fname
    for pat, mode in ((CODEX_PAT_SUFFIX, "s"), (CODEX_PAT_INFIX, "i"), (CODEX_PAT_PREFIX, "p")):
        m = pat.match(base)
        if m:
            if mode == "s":
                raw = m.group("stem").lower()
                fam = re.sub(r"[-_](?:review|verify)$", "", raw) or "code-review"
                if fam in ("review", "verify"):
                    fam = "code-review"
            elif mode == "i":
                raw = f"{m.group('prefix').lower()}-{m.group('tag').lower()}"
                fam = re.sub(r"[-_](?:review|verify)$", "", raw) or "code-review"
            else:
                raw = m.group("tag").lower()
                fam = "code-review"
            return fam, int(m.group("num"))
    return None


def _is_codex_launcher(name: str) -> bool:
    if name == "codex":
        return True
    if not name.startswith("codex-"):
        return False
    if name in ("codex-verdict", "codex-had-web", "codex-verify-prompt"):
        return False
    return not name.endswith((".py", ".sh", ".mjs", ".js", ".md", ".txt"))


def _git_in(repo: str, args: list[str]) -> "tuple[int, str]":
    res = subprocess.run(
        ["git", "--no-optional-locks", "-C", repo] + args,
        capture_output=True,
        text=True,
    )
    return res.returncode, res.stdout


CODEX_PLACEHOLDER_RE = re.compile(
    r"<(?:\.{2,}|…|N|n)>"
    r"|<(?:TODO|TBD|PLACEHOLDER|YYYY-MM-DD|Short\s+Title|SMALL\s*\||DRAFT\s*\|)[^>\n]{0,160}>"
    r"|<(?!(?:in|out|reified)\s+[A-Z])"
    r"(?:one\s+|real\s+|user\s+|your\s+|specific\s+|concrete\s+|observable\s+|the\s+|trivial\s+|"
    r"actual\s+|exact\s+|named\s+|numeric\s+|insert\s+|fill\s+|replace\s+|measurable\s+|"
    r"reason\b|path\b|input\b|metric\b|number\b|issue\b|slug\b|worktree\b|"
    r"prev\.|adjudication|clean\.|uat\.|run\b|artifact\b)[^>\n]{0,240}>"
)
CODEX_CELL_CLASS_RE = re.compile(r"^[ \t]*\*{0,2}`?(REPRODUCIBLE|HYPOTHETICAL|KNOWN[- ]LIMIT)\b")
CODEX_FIELD_CLASS_RE = re.compile(
    r"^[ \t]*(?:[-*][ \t]*)?\*{0,2}(?:(?i:Finding-triage|Triage|Class))\*{0,2}:\*{0,2}[ \t]*\*{0,2}`?(REPRODUCIBLE|HYPOTHETICAL|KNOWN[- ]LIMIT)\b"
)
CODEX_BULLET_CLASS_RE = re.compile(
    r"^[ \t]*[-*][ \t]+\*{0,2}[A-Za-z0-9_#.-]+\*{0,2}[ \t]*:[ \t]*\*{0,2}`?(REPRODUCIBLE|HYPOTHETICAL|KNOWN[- ]LIMIT)\b"
)


def _split_md_row(s: str) -> list[str]:
    body = s[1:] if s.startswith("|") else s
    if body.endswith("|") and not body.endswith("\\|"):
        body = body[:-1]
    return [c.strip() for c in re.split(r"(?<!\\)\|", body)]


def _is_delim_row(cells: list[str], expected_len: "int | None" = None) -> bool:
    if len(cells) < 2:
        return False
    if expected_len is not None and len(cells) != expected_len:
        return False
    return all(bool(c) and re.match(r"^:?-{2,}:?$", c) for c in cells)


def _extract_structured_triage(txt: str) -> list[str]:
    found: list[str] = []
    class_col: "int | None" = None
    lines = txt.splitlines()
    n_lines = len(lines)
    i = 0
    while i < n_lines:
        ln = lines[i]
        s = ln.strip()
        if s.startswith("|") and "|" in s[1:]:
            cells = _split_md_row(s)
            if _is_delim_row(cells):
                i += 1
                continue
            if i + 1 < n_lines:
                ns = lines[i + 1].strip()
                if ns.startswith("|") and "|" in ns[1:]:
                    ncells = _split_md_row(ns)
                    if _is_delim_row(ncells, expected_len=len(cells)):
                        hdr_cols = [
                            idx for idx, c in enumerate(cells)
                            if re.match(
                                r"(?i)^(?:class|triage|finding[- ]triage)(?:\s*\([^)]*\))?$",
                                re.sub(r"[*`_~]", "", c).strip(),
                            )
                        ]
                        class_col = hdr_cols[0] if hdr_cols else None
                        i += 2
                        continue
            if class_col is not None and class_col < len(cells):
                cm = CODEX_CELL_CLASS_RE.match(cells[class_col])
                if cm:
                    found.append(cm.group(1).upper().replace(" ", "-"))
            i += 1
            continue
        class_col = None
        fm = CODEX_FIELD_CLASS_RE.match(ln) or CODEX_BULLET_CLASS_RE.match(ln)
        if fm:
            found.append(fm.group(1).upper().replace(" ", "-"))
        i += 1
    return found


def _has_non_placeholder_marker(pattern: "re.Pattern[str]", text: str) -> bool:
    for m in pattern.finditer(text):
        val = m.group(1).strip()
        if len(val) >= 12 and not CODEX_PLACEHOLDER_RE.search(val):
            return True
    return False


def _plan_sec10_prod_targets(plan_text: str, repo_dir: str = "") -> set[str]:
    m = re.search(r"(?m)^##\s+10\b.*$", plan_text)
    if not m:
        return set()
    rest = plan_text[m.end():]
    m_next = re.search(r"(?m)^##\s+(?!10\b)\d+", rest)
    sec = rest[:m_next.start()] if m_next else rest
    targets: set[str] = set()
    bare_names: set[str] = set()
    for ln in sec.splitlines():
        line_paths = [
            pm.group(0).rstrip(".,:;)`'\"")
            for pm in re.finditer(r"(?:app|llama-android|mnn-android|native)/[A-Za-z0-9_./*-]+", ln)
        ]
        targets.update(line_paths)
        sibling_dirs = {os.path.dirname(p) for p in line_paths if "/" in p and not p.endswith("/")}
        for bm in re.finditer(r"`([A-Za-z0-9_]+\.(?:kt|java|xml|cpp|c|h|hpp|aidl))`", ln):
            bname = bm.group(1)
            if any(p.endswith("/" + bname) or p == bname for p in line_paths):
                continue
            if len(sibling_dirs) == 1:
                targets.add(next(iter(sibling_dirs)) + "/" + bname)
            else:
                bare_names.add(bname)
    if bare_names and repo_dir:
        for bname in bare_names:
            rc_ls, ls_out = _git_in(repo_dir, ["ls-files", "-z", "--", f"*/{bname}", bname] + list(CODEX_PROD_PATHS))
            if rc_ls == 0:
                cands = [
                    p for p in ls_out.split("\0")
                    if p.endswith("/" + bname) and any(p.startswith(pp + "/") for pp in CODEX_PROD_PATHS)
                ]
                if len(cands) == 1:
                    targets.add(cands[0])
    return targets


def _load_issue_plan_texts(repo_dir: str, issue_num: str, base_sha: str) -> list[str]:
    matches = sorted(glob.glob(os.path.join(repo_dir, "docs", "feature-requests", f"issue-{issue_num}-*.md")))
    if not matches:
        return []
    by_base = {os.path.basename(p): p for p in matches}
    texts: dict[str, str] = {}
    for p in matches:
        try:
            texts[p] = open(p, encoding="utf-8", errors="replace").read()
        except OSError:
            texts[p] = ""
    if len(matches) == 1:
        return [texts[matches[0]]]

    selected: list[str] = []
    if base_sha:
        rc_d, d_out = _git_in(repo_dir, ["diff", "-z", "--name-only", f"{base_sha}..HEAD", "--", "docs/feature-requests"])
        if rc_d == 0:
            touched = {os.path.join(repo_dir, rel) for rel in d_out.split("\0") if rel}
            selected = [p for p in matches if p in touched]
    if not selected:
        non_superseded = [
            p for p in matches
            if not re.search(r"(?i)\bamended\b[^\n]{0,120}\bsupersedes\s+this\s+plan\b", texts[p][:1500])
        ]
        pool = non_superseded or matches
        selected = [pool[-1]]
    expanded = list(selected)
    for p in list(selected):
        for pm in re.finditer(rf"issue-{re.escape(issue_num)}-[\w.-]+\.md", texts[p][:1500]):
            parent = by_base.get(pm.group(0))
            if parent and parent not in expanded:
                expanded.append(parent)
    return [texts[p] for p in expanded if texts.get(p)]


def _prod_path_covered(rel_path: str, targets: set[str]) -> bool:
    import fnmatch
    for t in targets:
        if t == rel_path or (t.endswith("/") and rel_path.startswith(t)):
            return True
        if "*" in t and fnmatch.fnmatch(rel_path, t):
            return True
    return False


def check_codex_review_gate(segments: list[list[str]], command: str, payload: dict) -> None:
    """Stop Hydra scope bloat and untriaged Round 2+ review loops before Codex launches.

    Measured 2026-12-11 on #621: 241 stateless `codex review` rounds grew a memory fix to +26,000 lines
    across 241 commits with 0% finding rejection; restarting around the measurable target with written
    Known limits and verify-only Round 2-3 prompts shipped in 4 commits (+355/-22) and 3 rounds.
    """
    if "codex" not in command.lower():
        return
    cur_cwd = payload.get("cwd") if isinstance(payload.get("cwd"), str) and os.path.isdir(payload.get("cwd")) else ROOT

    for segment in segments:
        name, args, seg_env = parse_segment_prefix(segment)
        if name is None:
            continue
        if name == "cd" and args:
            cand = os.path.expanduser(args[0])
            cand = cand if os.path.isabs(cand) else os.path.join(cur_cwd, cand)
            if os.path.isdir(cand):
                cur_cwd = os.path.realpath(cand)
            continue
        if name in ("bash", "sh", "zsh"):
            wrapper = next((i for i, a in enumerate(args) if not a.startswith("-")), None)
            if wrapper is None:
                continue
            name, args = os.path.basename(args[wrapper]), args[wrapper + 1:]

        out_arg = ""
        if name == "codex-run":
            if len(args) < 2:
                continue
            out_arg, cargs = args[0], args[1:]
        elif _is_codex_launcher(name):
            cargs = args
        else:
            continue

        cmd_cwd = cur_cwd
        subcmd = None
        skip_check = False
        i = 0
        while i < len(cargs):
            tok = cargs[i]
            if tok == "--":
                break
            if tok in ("--help", "-h", "--version", "-V"):
                skip_check = True
                break
            if tok in ("-C", "--cd") and i + 1 < len(cargs):
                cand = os.path.expanduser(cargs[i + 1])
                cmd_cwd = cand if os.path.isabs(cand) else os.path.join(cur_cwd, cand)
                i += 2
                continue
            if tok.startswith("--cd="):
                cand = os.path.expanduser(tok.split("=", 1)[1])
                cmd_cwd = cand if os.path.isabs(cand) else os.path.join(cur_cwd, cand)
                i += 1
                continue
            if tok.startswith("-C") and len(tok) > 2:
                cand = os.path.expanduser(tok[2:])
                cmd_cwd = cand if os.path.isabs(cand) else os.path.join(cur_cwd, cand)
                i += 1
                continue
            if tok in ("-o", "--output-last-message") and i + 1 < len(cargs):
                if not out_arg:
                    out_arg = cargs[i + 1]
                i += 2
                continue
            if tok.startswith("--output-last-message=") and not out_arg:
                out_arg = tok.split("=", 1)[1]
                i += 1
                continue
            if tok in CODEX_TOP_VALUE_OPTS and i + 1 < len(cargs):
                i += 2
                continue
            if subcmd is None and tok in ("review", "exec", "e"):
                subcmd = "exec" if tok == "e" else tok
                i += 1
                continue
            i += 1

        if skip_check or subcmd not in ("review", "exec"):
            continue
        if subcmd == "exec" and _codex_round_name(os.path.basename(out_arg)) is None:
            continue

        repo_dir = ROOT
        if os.path.isdir(cmd_cwd):
            rc_t, top_out = _git_in(cmd_cwd, ["rev-parse", "--show-toplevel"])
            if rc_t == 0 and top_out.strip():
                repo_dir = os.path.realpath(top_out.strip())

        rc_b, br_out = _git_in(repo_dir, ["rev-parse", "--abbrev-ref", "HEAD"])
        cur_branch = br_out.strip() if rc_b == 0 else ""
        if cur_branch in ("", "main", "master"):
            continue

        problems: list[str] = []

        # 1. Clean working tree on `codex review` (unless --uncommitted).
        if subcmd == "review" and "--uncommitted" not in cargs:
            rc_st, st_out = _git_in(
                repo_dir, ["status", "--porcelain", "--untracked-files=normal", "--ignore-submodules=dirty"]
            )
            if rc_st == 0:
                dirty = []
                for ln in st_out.splitlines():
                    if len(ln) < 4:
                        continue
                    rel = ln[3:].strip().strip('"')
                    if " -> " in rel:
                        rel = rel.split(" -> ", 1)[1].strip().strip('"')
                    if any(rel.startswith(p) for p in CODEX_SCRATCH_PREFIXES):
                        continue
                    dirty.append(ln.strip())
                if dirty:
                    problems.append(
                        f"Dirty working tree — `codex review` requires a clean committed snapshot so the "
                        f"reviewed tree matches HEAD (dirty: {', '.join(dirty[:4])}). Commit or stash first."
                    )

        # 2. Branch diff-growth & plan-scope Hydra tripwire.
        base_sha = ""
        for cand in ("origin/main", "main"):
            rc_mb, mb_out = _git_in(repo_dir, ["merge-base", cand, "HEAD"])
            if rc_mb == 0 and mb_out.strip():
                base_sha = mb_out.strip()
                break

        commit_count = 0
        prod_added = 0
        changed_prod: list[str] = []
        log_body = ""
        if base_sha:
            rc_cnt, cnt_out = _git_in(repo_dir, ["rev-list", "--count", f"{base_sha}..HEAD"])
            if rc_cnt == 0 and cnt_out.strip().isdigit():
                commit_count = int(cnt_out.strip())
            rc_ns, ns_out = _git_in(repo_dir, ["diff", "--numstat", f"{base_sha}..HEAD", "--"] + list(CODEX_PROD_PATHS))
            if rc_ns == 0:
                for ln in ns_out.splitlines():
                    parts = ln.split("\t")
                    if len(parts) >= 3 and parts[0].isdigit():
                        prod_added += int(parts[0])
            rc_nm, nm_out = _git_in(repo_dir, ["diff", "-z", "--name-only", f"{base_sha}..HEAD", "--"] + list(CODEX_PROD_PATHS))
            if rc_nm == 0:
                changed_prod = [p for p in nm_out.split("\0") if p]
            _, log_body = _git_in(repo_dir, ["log", "--format=%B", f"{base_sha}..HEAD"])

        plan_texts: list[str] = []
        m_iss = re.search(r"(?:^|[/-])(?:issue-)?(\d+)(?:[/-]|$)", cur_branch)
        if m_iss:
            plan_texts = _load_issue_plan_texts(repo_dir, m_iss.group(1), base_sha)
        plan_body = "\n".join(plan_texts)

        combined_auth = log_body + "\n" + plan_body
        scope_approved = _has_non_placeholder_marker(CODEX_SCOPE_APPROVED_RE, combined_auth)
        scope_exc = scope_approved or _has_non_placeholder_marker(CODEX_SCOPE_EXC_RE, combined_auth)

        if not scope_approved and (commit_count > 25 or prod_added > 1500):
            problems.append(
                f"Diff-growth Hydra tripwire — branch '{cur_branch}' has {commit_count} commits and +{prod_added} "
                f"added production lines since base (limits: 25 commits, +1,500 production lines). Split the PR, "
                f"reset to a lean branch scoped to the measurable target, or record founder approval via "
                f"`Scope-approved: <reason>`."
            )
        if plan_texts and changed_prod and not scope_exc:
            sec10: set[str] = set()
            for pt in plan_texts:
                sec10.update(_plan_sec10_prod_targets(pt, repo_dir))
            if sec10:
                unplanned = [f for f in changed_prod if not _prod_path_covered(f, sec10)]
                if unplanned:
                    problems.append(
                        f"Unplanned production scope — modified production file(s) outside active plan §10 "
                        f"({', '.join(unplanned[:5])}). Revert out-of-scope Hydra additions, update §10 with "
                        f"founder approval, or record `Scope-exception: <reason>`."
                    )

        # 3. Round 2+ Finding-triage & Anti-Hydra mechanism block.
        _, head_msg = _git_in(repo_dir, ["log", "-1", "--format=%B"])
        _, head_sha_out = _git_in(repo_dir, ["rev-parse", "HEAD"])
        cur_head_sha = head_sha_out.strip()
        is_round_2_plus = False
        reviewed_sha = ""
        if out_arg:
            out_abs = os.path.expanduser(out_arg)
            if not os.path.isabs(out_abs):
                out_abs = os.path.join(cmd_cwd, out_abs)
            out_base = os.path.basename(out_abs)
            out_dir = os.path.dirname(os.path.realpath(out_abs))
            parsed = _codex_round_name(out_base)
            if parsed is not None:
                fam, rnum = parsed
                if rnum >= 2:
                    is_round_2_plus = True
                if os.path.isdir(out_dir):
                    best_round = -1
                    for entry in os.listdir(out_dir):
                        if not entry.lower().endswith(".last"):
                            continue
                        full = os.path.join(out_dir, entry)
                        if not (os.path.isfile(full) and os.path.getsize(full) > 0):
                            continue
                        ep = _codex_round_name(entry)
                        if ep is None or ep[0] != fam:
                            continue
                        if entry != out_base + ".last":
                            is_round_2_plus = True
                        mp = full[:-5] + ".meta.json"
                        if os.path.isfile(mp):
                            try:
                                md = json.load(open(mp, encoding="utf-8"))
                                msha = str(md.get("head_sha_after") or md.get("head_sha_before") or "")
                                if md.get("exit_code") == 0 and msha and ep[1] >= best_round:
                                    rc_anc, _ = _git_in(repo_dir, ["merge-base", "--is-ancestor", msha, "HEAD"])
                                    if rc_anc == 0:
                                        best_round = ep[1]
                                        reviewed_sha = msha
                            except Exception:
                                pass
        if not is_round_2_plus and commit_count >= 2 and CODEX_REVIEW_FIX_RE.search(head_msg):
            is_round_2_plus = True

        if is_round_2_plus:
            adj_file = seg_env.get("CODEX_ADJUDICATION_FILE") or os.environ.get("CODEX_ADJUDICATION_FILE") or ""
            adj_text = ""
            if adj_file:
                ap = os.path.expanduser(adj_file)
                ap = ap if os.path.isabs(ap) else os.path.join(cmd_cwd, ap)
                if os.path.isfile(ap) and 40 <= os.path.getsize(ap) <= 524288:
                    try:
                        cand_txt = open(ap, encoding="utf-8", errors="replace").read()
                        if not CODEX_PLACEHOLDER_RE.search(cand_txt):
                            adj_text = cand_txt
                    except OSError:
                        adj_text = ""

            def _commit_triage(msg: str) -> list[str]:
                res: list[str] = []
                for tm in CODEX_TRIAGE_LINE_RE.finditer(msg):
                    cls_tok = tm.group(1).upper().replace(" ", "-")
                    rest_tok = tm.group(2).strip(" \t:—-*`")
                    if len(rest_tok) >= 8 and not CODEX_PLACEHOLDER_RE.search(rest_tok):
                        res.append(cls_tok)
                return res

            head_classes = _commit_triage(head_msg)
            adj_classes = _extract_structured_triage(adj_text)

            post_commits: list[str] = []
            if reviewed_sha:
                if reviewed_sha != cur_head_sha:
                    rl_args = ["rev-list", f"{reviewed_sha}..HEAD"]
                    if base_sha:
                        rl_args.append(f"^{base_sha}")
                    rc_rl, rl_out = _git_in(repo_dir, rl_args)
                    if rc_rl == 0:
                        post_commits = [s.strip() for s in rl_out.splitlines() if s.strip()]
            elif head_classes or (commit_count >= 2 and CODEX_REVIEW_FIX_RE.search(head_msg)):
                post_commits = [cur_head_sha]

            commit_classes_map: dict[str, list[str]] = {}
            commit_prod_files_map: dict[str, list[str]] = {}
            for csha in post_commits:
                if csha == cur_head_sha:
                    commit_classes_map[csha] = head_classes
                else:
                    _, cmsg = _git_in(repo_dir, ["log", "-1", "--format=%B", csha])
                    commit_classes_map[csha] = _commit_triage(cmsg)
                rc_rm, p_out = _git_in(
                    repo_dir,
                    ["show", "--remerge-diff", "--pretty=format:", "--name-only", "-z", csha, "--"]
                    + list(CODEX_PROD_PATHS),
                )
                if rc_rm != 0:
                    _, p_out = _git_in(
                        repo_dir,
                        ["diff-tree", "--cc", "--root", "--no-commit-id", "-r", "-z", "--name-only", csha, "--"]
                        + list(CODEX_PROD_PATHS),
                    )
                commit_prod_files_map[csha] = [p for p in p_out.split("\0") if p]

            any_triage = bool(head_classes or adj_classes or any(commit_classes_map.values()))
            unclassified_prod_sha = ""
            for csha in post_commits:
                if not commit_prod_files_map.get(csha):
                    continue
                c_classes = commit_classes_map.get(csha) or adj_classes
                if not c_classes:
                    unclassified_prod_sha = csha
                    break

            missing_triage = (
                bool(unclassified_prod_sha)
                if (reviewed_sha and post_commits)
                else (not any_triage or bool(unclassified_prod_sha))
            )
            if missing_triage:
                sha_note = (
                    f" (unclassified post-review production commit {unclassified_prod_sha[:8]})"
                    if unclassified_prod_sha
                    else ""
                )
                problems.append(
                    f"Missing finding triage on Round 2+{sha_note} — classify every post-review fix commit "
                    "before launching another Codex round (`validation-discipline.md` RULE: "
                    "classify-every-finding-before-fixing-it):\n"
                    "  Finding-triage: REPRODUCIBLE - <real user input>\n"
                    "  Finding-triage: HYPOTHETICAL - <trivial silent-failure guard | recorded in Known limits>\n"
                    "(Or supply `CODEX_ADJUDICATION_FILE=<path>` with explicit classifications.)"
                )
            else:
                for csha in post_commits:
                    own_prod = commit_prod_files_map.get(csha) or []
                    if not own_prod:
                        continue
                    c_classes = commit_classes_map.get(csha) or adj_classes
                    if "HYPOTHETICAL" in c_classes and "REPRODUCIBLE" not in c_classes:
                        rc_a, added_out = _git_in(
                            repo_dir,
                            ["show", "--remerge-diff", "--pretty=format:", "--diff-filter=A", "--name-only", "-z", csha, "--"]
                            + own_prod,
                        )
                        if rc_a != 0:
                            _, added_out = _git_in(
                                repo_dir,
                                ["diff-tree", "-m", "--first-parent", "--root", "--no-commit-id", "-r", "-z", "--diff-filter=A", "--name-only", csha, "--"]
                                + own_prod,
                            )
                        new_prod = [p for p in added_out.split("\0") if p]
                        rc_n, hns_out = _git_in(
                            repo_dir,
                            ["show", "--remerge-diff", "--pretty=format:", "--numstat", csha, "--"] + own_prod,
                        )
                        if rc_n != 0:
                            _, hns_out = _git_in(
                                repo_dir,
                                ["diff-tree", "-m", "--first-parent", "--root", "--no-commit-id", "-r", "--numstat", csha, "--"]
                                + own_prod,
                            )
                        c_added = 0
                        for ln in hns_out.splitlines():
                            parts = ln.split("\t")
                            if len(parts) >= 3 and parts[0].isdigit():
                                c_added += int(parts[0])
                        if new_prod or c_added > 40:
                            problems.append(
                                f"Anti-Hydra block — post-review commit {csha[:8]} is classified HYPOTHETICAL yet adds "
                                f"{len(new_prod)} new production file(s) and +{c_added} production lines (limit for a "
                                f"trivial silent-failure hypothetical guard: 0 new production files, <= 40 production "
                                f"lines). Revert the extra state/mechanism and record the item under Known limits."
                            )
                            break

        if problems:
            numbered = "\n\n".join(f"{n}. {p}" for n, p in enumerate(problems, 1))
            deny(f"BLOCKED Codex review launch ({len(problems)} anti-loop gate(s) failed):\n\n{numbered}")


def main() -> int:
    try:
        payload = json.load(sys.stdin)
        command = (payload.get("tool_input") or {}).get("command") or ""
        if not command:
            return 0
        tokens = shell_tokens(command)
        segments = command_segments_from_raw(command)
    except Exception:
        return 0  # fail open

    check_no_verify(segments)
    check_connected_android_test(segments)
    try:
        check_raw_device_driving(segments)
    except SystemExit:
        raise
    except Exception:
        pass  # fail open, silently: a broken guard must not block or spam every command
    try:
        check_codex_review_gate(segments, command, payload)
    except SystemExit:
        raise
    except Exception:
        pass  # fail open, silently
    check_writes(tokens, segments)
    return 0


if __name__ == "__main__":
    sys.exit(main())
