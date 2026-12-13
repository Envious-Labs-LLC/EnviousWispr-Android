#!/usr/bin/env python3
"""The Tier 0 plan-file gates, in one hook because they share one trigger and one parse.

macOS runs these as four separate hooks. One file here, four checks, for a reason worth stating: they all
fire on the same event (a write to a plan file), all need the same payload, and splitting them would mean
four processes doing the same JSON parse and the same path test to answer four questions about one
document. Splitting is right when the triggers differ; these do not.

THE FOUR CHECKS

1. PRIOR CONTEXT (Gate 0). For an Edit, Write or MultiEdit call this hook can reconstruct, creating an
   issue plan is refused until prior context has been read and posted. It sees no other way of writing a
   file, so this is an objection, not a prohibition. Prose
   posted in chat is NOT MECHANICALLY OBSERVABLE, so this is sentinel-armed exactly as macOS does it:
   summarise prior context, `touch /tmp/.ew-android-issue-<N>-context-read`, then write.
   **The sentinel is issue-scoped and reusable for 30 minutes, not one-shot.** Nothing removes it, so any
   plan file naming the same issue passes while it is fresh, and it is not evidence of WHICH plan body was
   reviewed. Calling it one-shot would be a claim the code does not keep. Making it truly one-shot needs a
   PostToolUse hook to remove it after the write SUCCEEDS; removing it here would spend the attestation
   before knowing whether the write happened, and a denial would then cost the session its own gate.
   Draft preservation is no longer Gate 0's business; `preserve` runs on every denial and says so in the
   denial either way. The write can fail — `/tmp` full or read-only — and a denial that claimed a recovery
   copy it never made would be worse than one that admits it.

2. USER RUBRIC (Gate 0.5). Every plan carries the rubric or `User Rubric: N/A — <reason>`. **Structural
   completeness only.** Whether the reason is honest is a job for grounded review; a hook cannot infer
   user-visibility, and a pipeline change reaches the user without touching any screen.

3. LANE. The plan declares one of the four exact-case lanes. `check-validation.sh` dispatches on the
   spelling, so a lane it will later reject must not pass here.

4. CONSOLIDATION. A plan over a size threshold names what it consolidates, or says none.

ALL FOUR RUN BEFORE ANYTHING IS REFUSED, and one denial carries every failure. Refusing at the first
failure is what makes a plan expensive: a file that does not exist yet can only be created by sending the
whole document again, so each gate that stays silent until the next attempt costs one more full re-send.
Measured on the #47 plan (2026-08-31): 28,847 characters sent three times, the middle one byte-identical
to the first, because Gate 0 and Consolidation reported one at a time.

Exits 0 silently for any file that is not a plan. On malformed or unreadable input it emits NO permission
decision, which the harness treats as no objection.
"""

import glob
import hashlib
import json
import os
import re
import sys
import tempfile
import time

SENTINEL_TTL = 30 * 60
DRAFT_STALE_AFTER = 7 * 24 * 60 * 60
LANES = ["Code", "Benchmark", "CI/workflow", "Docs/dev-tooling"]
PLAN = re.compile(r"docs/feature-requests/(issue-(\d+)|plan)-[\w.-]+\.md$")


# Quoted: the hook can run under macOS /usr/bin/python3 3.9, where an unquoted `str | None` raises.
def resulting_document(tool_input: dict, full_path: str) -> "str | None":
    """The document as it will EXIST after this call, never the fragment the call carries.

    Write hands over the whole file in `content`. Edit and MultiEdit hand over pieces, and judging a piece
    denies ordinary work: replacing one typo in a finished plan yields a `new_string` with no rubric and
    no lane, so checks 2-4 all fire on a plan that satisfies every one of them.

    `None` means "I could not reconstruct this", and it is a SEPARATE value from `""` on purpose. An
    earlier version returned `""` for both, and `""` is also the exact, correct result of writing an empty
    plan file — so `if not body: return 0` waved an empty plan past every gate while looking like the
    careful branch. A guess is a worse input to a gate than no input; an empty document is neither.
    """
    if isinstance(tool_input.get("content"), str):
        return tool_input["content"]
    try:
        body = open(full_path, encoding="utf-8").read()
    except (OSError, ValueError):
        # ValueError covers UnicodeDecodeError: a plan file holding a byte that is not valid UTF-8 used
        # to raise straight past `main`, printing a traceback and exiting 1 with NO decision, which the
        # harness reads as no objection — the same disarm the preservation write had, at the site that
        # runs BEFORE it. Reconstruction genuinely failed here, and `None` is already that answer.
        return None
    edits = tool_input.get("edits")
    if not isinstance(edits, list):
        old, new = tool_input.get("old_string"), tool_input.get("new_string")
        if not isinstance(old, str) or not isinstance(new, str):
            return None
        edits = [{"old_string": old, "new_string": new}]
    for edit in edits:
        if not isinstance(edit, dict):
            return None
        old, new = edit.get("old_string"), edit.get("new_string")
        if not isinstance(old, str) or not isinstance(new, str) or body.count(old) != 1:
            return None
        body = body.replace(old, new, 1)
    return body


def deny(reason: str) -> None:
    print(json.dumps({"hookSpecificOutput": {"hookEventName": "PreToolUse",
                                             "permissionDecision": "deny",
                                             "permissionDecisionReason": reason}}))
    sys.exit(0)


def draft_scope(payload: dict) -> str:
    """A short discriminator so two authors denied on the SAME plan filename do not overwrite each other.

    Plan basenames carry an issue number, a date and a slug, so two sessions replanning one issue on one
    day collide exactly. Without this the second denial truncates the first author's rescue copy, which
    is the one failure this whole function exists to prevent.

    The session id is the right key because it names WHO was denied. Where the payload carries none, the
    working directory is the next most stable stand-in: two worktrees differ, and two denials from one
    worktree SHOULD share a file, since the later draft is the same author's newer text.
    """
    session = payload.get("session_id")
    key = session if isinstance(session, str) and session.strip() else os.getcwd()
    return hashlib.sha256(key.encode("utf-8")).hexdigest()[:12]


def sweep_old_drafts() -> None:
    """Delete rescue copies old enough that nobody is coming back for them.

    OPPORTUNISTIC, and the name says so rather than promising a lifetime. This runs on every invocation
    of the hook against a plan file, refused or not, so an ordinary passing plan write clears what earlier
    refusals left. It is NOT a timer: if nobody writes a plan for a month, a draft sits for a month. An
    earlier version swept only from inside `preserve`, which runs on denials alone, so the constant named
    a bound that nothing enforced.

    Deleting a plan's own draft the moment that plan PASSES is a different thing and is deliberately not
    done: this hook runs BEFORE the write, so a call that passes here can still be refused by another
    hook, and the draft would already be gone. That needs a PostToolUse hook firing after the write
    actually succeeds, and none is registered.
    """
    cutoff = time.time() - DRAFT_STALE_AFTER
    try:
        entries = glob.glob("/tmp/.ew-android-*.blocked-draft.md")
    except OSError:
        return
    for entry in entries:
        try:
            if os.path.getmtime(entry) < cutoff:   # never a fresh file, so never a concurrent author's
                os.unlink(entry)
        except OSError:
            pass


def preserve(body: str, path: str, scope: str) -> str:
    """Write the resulting document aside, and report honestly whether that worked.

    Called on EVERY denial, not only Gate 0's. A gate that destroys work teaches its own bypass. The
    author's text also survives in the session transcript, so this is insurance against the transcript
    being compacted between the denial and the retry, not the primary copy.

    The body written here is the RESULTING document from `resulting_document`, so an Edit is preserved as
    a whole plan rather than as the fragment the call carried. A fragment saved under a plan's name is the
    shape that invites someone to paste it over a finished document.
    """
    recovery = f"/tmp/.ew-android-{scope}-{os.path.basename(path)}.blocked-draft.md"
    # Written to a private temporary file and MOVED into place, which closes three properties of a
    # predictable path in a world-writable directory in one move, rather than one guard each:
    #   mkstemp creates 0600, so the plan is not world-readable the way a plain open() left it at 0644;
    #   os.replace swaps the DIRECTORY ENTRY, so a symlink already sitting at `recovery` is replaced
    #     rather than followed — a plain open(..., "w") wrote straight THROUGH such a symlink and
    #     overwrote whatever it pointed at, demonstrated against this hook before the fix;
    #   the move is atomic, so a reader never sees a half-written draft the way truncate-in-place allows.
    # EVERY failure in here is caught, including ones that are not OSError. Preservation is best effort
    # and the gate is not: an exception escaping this function reaches main, prints a traceback, exits 1
    # with NO permission decision, and the harness lets the write through — so a crash while trying to
    # save the author's work DISARMS the gate it was helping. Measured: a payload whose content carries
    # a lone surrogate ("\ud800") raises UnicodeEncodeError from `handle.write`, which no OSError clause
    # catches, and that input walked past all four gates while leaving a staging file behind.
    # The staging name carries `scope` so a concurrent invocation's file is distinguishable from this
    # one's; a bare shared prefix cannot be told apart by any observer, including our own suite.
    staging = None
    try:
        fd, staging = tempfile.mkstemp(prefix=f".ew-android-staging-{scope}-", dir="/tmp")
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(body)
        os.replace(staging, recovery)
    except Exception as exc:   # noqa: BLE001 — deliberately broad; see the paragraph above
        if staging is not None:
            try:
                os.unlink(staging)   # never leave the staging file behind on a failed write or move
            except OSError:
                pass
        # `{exc}` not `{exc!r}`: the repr of a UnicodeEncodeError carries the ENTIRE offending string,
        # which would echo the whole plan back into the denial — the one cost this change exists to cut.
        return (f"DRAFT NOT PRESERVED: could not write {recovery}: "
                f"{type(exc).__name__}: {exc}. Do not claim it was saved.")
    # Never suggest `cp` into place: that reaches the plan path without passing these gates, so a gate
    # that preserves work would also be teaching the way around itself.
    return (f"DRAFT PRESERVED at {recovery} ({len(body)} chars). Do NOT regenerate it from memory: read "
            f"that file, fix it there, then re-issue the SAME call so every gate runs again. Never cp or "
            f"mv it over {path}.")


def main() -> int:
    try:
        payload = json.load(sys.stdin)
    except Exception:
        return 0

    tool_input = payload.get("tool_input") or {}
    path = tool_input.get("file_path")
    if not isinstance(path, str):
        return 0
    match = PLAN.search(path.replace(os.sep, "/"))
    if not match:
        return 0  # not a plan file: silent, which is every other write in the repository

    full_path = path if os.path.isabs(path) else os.path.join(os.getcwd(), path)
    body = resulting_document(tool_input, full_path)
    if body is None:
        return 0  # an edit we cannot reconstruct is not a plan we can judge

    issue = match.group(2)
    sweep_old_drafts()   # every invocation, so a PASSING write clears what earlier refusals left behind

    # EVERY gate is evaluated before anything is refused, and all failures are reported together.
    # Refusing at the FIRST failure costs the author one full re-send of the document per gate, because
    # a file that does not exist yet can only be created by sending the whole thing again. Measured on
    # the #47 plan (2026-08-31): a 28,847-character plan was sent three times — refused by Gate 0, sent
    # again byte-identical, refused by Consolidation, sent a third time with both fixed. Two of those
    # three sends bought nothing. Order is preserved so the numbering reads as a checklist.
    problems: list[str] = []

    # --- 1. Prior context
    sentinel = f"/tmp/.ew-android-issue-{issue}-context-read" if issue else ""
    if issue and not os.path.exists(full_path):  # only a NEW plan; edits to an existing one are not Gate 0
        fresh = os.path.exists(sentinel) and (time.time() - os.path.getmtime(sentinel)) < SENTINEL_TTL
        if not fresh:
            problems.append(
                f"Gate 0 — prior context has not been attested for issue #{issue}.\n"
                f"Read the issue AND .claude/knowledge/session-log.md, plus the PAR rows and the owning "
                f"knowledge file, then post `Prior context for #{issue}: ...` in chat.\n"
                f"Prose in chat is not mechanically observable, so attest it:\n"
                f"  touch {sentinel}      # issue-scoped, reusable for 30 minutes"
            )

    # --- 2. User Rubric, structural only
    has_rubric = re.search(r"User Rubric:\s*N/A\s*[-—]\s*\S", body) or "## Preface — User Rubric" in body
    if not has_rubric:
        problems.append(
            "User Rubric — the plan carries neither the rubric nor a reasoned N/A.\n"
            "Answer it against a named persona, or state\n"
            "  User Rubric: N/A — <specific internal-only reason>\n"
            "A bare `N/A` is not an answer. This check is structural only: whether the reason is honest "
            "is for grounded review, because a hook cannot infer user-visibility and a pipeline change "
            "reaches the user without touching any screen."
        )

    # --- 3. Lane. The two branches are mutually exclusive, so at most one lane problem is reported.
    declared = re.search(r"\*\*Lane:\*\*\s*`?([A-Za-z/-]+)`?", body)
    if not declared:
        problems.append("Lane — the plan declares none.\nWrite the lane token first on the line:\n"
                        f"  **Lane:** {' | '.join(LANES)}")
    elif declared.group(1).strip() not in LANES:
        problems.append(
            f"Lane — unknown spelling {declared.group(1)!r}.\n"
            f"check-validation.sh dispatches on the exact spelling, so a lane it will later reject must "
            f"not pass here. One of: {', '.join(LANES)}. `Mixed` is not a lane; declare a primary lane "
            f"and add `mixed_pr: true` on its own line."
        )

    # --- 4. Consolidation, only once a plan is big enough for the question to mean anything
    if len(body) > 4000 and not re.search(r"(?i)consolidat", body):
        problems.append(
            "Consolidation — this plan is long enough to be consolidating something and does not say "
            "what.\nName the dominant root, its one owner, and the consolidation sites, or write "
            "`Consolidation: none` and say why."
        )

    # --- 5. Gate 2 sign-off (`Status: APPROVED`) requires a structured §13 done target and Known limits section
    # Measured 2026-12-11 (#621): without a single measurable target + instrument and a Known limits home,
    # Codex review rounds drifted into an open-ended 241-round redesign. Draft plans stay unconstrained.
    # Structural completeness only (identical to Gate 0.5 User Rubric above): validates the closed 2-part
    # schema `<numeric bound or Pass-if state transition> | Verify: \`<command/test/script>\`` inside §13;
    # whether the chosen threshold and check are the right ones for the feature is for Step 5 grounded review.
    header_block = re.split(r"(?m)^##\s+", body, maxsplit=1)[0]
    header_lines = [ln for ln in header_block.splitlines()[:25] if not ln.lstrip().startswith(">")]
    header_meta = re.sub(r"[*_`~]", "", "\n".join(header_lines))
    status_m = re.search(
        r"(?im)(?:^|[.|·]\s+)Status:[ \t]*(DRAFT|APPROVED|SHIPPED|BUILT|IN[- ]PROGRESS)\b"
        r"(?=[ \t]*(?:$|[.()|·—-]))",
        header_meta,
    )
    if status_m and status_m.group(1).upper() == "APPROVED":
        placeholder_re = re.compile(
            r"<(?:\.{2,}|…|N|n)>"
            r"|<(?:TODO|TBD|PLACEHOLDER|YYYY-MM-DD|Short\s+Title|SMALL\s*\||DRAFT\s*\|)[^>\n]{0,160}>"
            r"|<(?!(?:in|out|reified)\s+[A-Z])"
            r"(?:one\s+|real\s+|user\s+|your\s+|specific\s+|concrete\s+|observable\s+|the\s+|trivial\s+|"
            r"actual\s+|exact\s+|named\s+|numeric\s+|insert\s+|fill\s+|replace\s+|measurable\s+|"
            r"reason\b|path\b|input\b|metric\b|number\b|issue\b|slug\b|worktree\b|"
            r"prev\.|adjudication|clean\.|uat\.|run\b|artifact\b)[^>\n]{0,240}>"
        )
        sec13_m = re.search(r"(?m)^##\s+13(?:\.|\b).*$", body)
        sec13_text = ""
        if sec13_m:
            after_13 = body[sec13_m.end():]
            next_h2 = re.search(r"(?m)^##\s+", after_13)
            raw_13 = after_13[:next_h2.start()] if next_h2 else after_13
            sec13_text = "\n".join(ln for ln in raw_13.splitlines() if not ln.lstrip().startswith(">"))

        target_m = re.search(
            r"(?im)^[ \t]*(?:[-*][ \t]*)?\*{0,2}(?:Measurable\s+target|Target)\*{0,2}:\*{0,2}[ \t]*(\S.*)$",
            sec13_text,
        )
        target_val = target_m.group(1).strip() if target_m else ""

        # Closed 2-part structural schema: `<numeric bound or Pass-if state transition> | Verify: \`<check>\``
        parts_v = re.split(r"\s*\|\s*Verify:\s*", target_val, maxsplit=1, flags=re.I)
        criterion_part = parts_v[0].strip() if len(parts_v) == 2 else ""
        verify_part = parts_v[1].strip() if len(parts_v) == 2 else ""

        vague_pred = bool(
            re.search(
                r"(?i)\b(?:works?(?:\s+as\s+expected)?|looks?\s+better|is\s+(?:good|clean|fine|working|fast|better)|confirm\s+it\s+works)\b",
                criterion_part,
            )
        )
        has_bound = bool(
            re.search(
                r"(?:(?:[<>]=?|[≤≥])\s*\d"
                r"|\b(?:under|below|above|within|at\s+most|at\s+least|max|min|equals?)\s+\d"
                r"|\b(?:0|zero)\s+(?:blocking|failures?|errors?|leaks?|crashes?|regressions?|[A-Za-z_]+)\b)",
                criterion_part,
                re.I,
            )
        )
        has_pass_if = bool(re.match(r"(?i)^Pass\s+if\s+\S.*$", criterion_part))
        has_verify_cmd = bool(re.fullmatch(r"`[^`\n]*[^\s`][^`\n]*`", verify_part))

        has_target = bool(
            criterion_part
            and verify_part
            and not placeholder_re.search(target_val)
            and not vague_pred
            and (has_bound or has_pass_if)
            and has_verify_cmd
        )
        has_known_limits = bool(
            re.search(r"(?im)^(?:#{2,4}\s+(?:\d+[a-z]?\.\s+)?Known\s+limits\b|\*{0,2}Known\s+limits\*{0,2}:[ \t]*\S)", body)
        )
        if not has_target or not has_known_limits:
            missing_parts = []
            if not has_target:
                missing_parts.append(
                    "a §13 (`## 13.`) `Target: <numeric bound OR 'Pass if <concrete state transition>'> | "
                    "Verify: `<exact command, test class, or UAT script>`` (no `<...>` placeholders or generic 'works/looks better' prose)"
                )
            if not has_known_limits:
                missing_parts.append("a `## Known limits` (or `## 13b. Known limits`) section for adjudicated hypotheticals")
            problems.append(
                "Gate 2 stop criteria (`Status: APPROVED`) — an approved plan must declare when review stops: "
                + " and ".join(missing_parts)
                + "."
            )

    if not problems:
        return 0

    numbered = "\n\n".join(f"{n}. {text}" for n, text in enumerate(problems, 1))
    plural = "gate" if len(problems) == 1 else "gates"
    deny(
        f"BLOCKED: {len(problems)} plan {plural} refused this write. Every gate ran, so this is the "
        f"COMPLETE list. Fix all of it in one pass, then re-issue once.\n\n"
        f"{numbered}\n\n"
        f"{preserve(body, path, draft_scope(payload))}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
