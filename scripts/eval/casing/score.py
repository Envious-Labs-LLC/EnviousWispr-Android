#!/usr/bin/env python3
"""Score mid-sentence capitals on public test sentences, language by language.

The decision under test is the app's own Kotlin, its own word lists and the phone's own language
detector: `ContinuationCasingScoreTest` (androidTest) reads the seams this script cuts and writes one
answer per seam.

    python3 scripts/eval/casing/score.py prepare <ud directory> <out directory> [--tuning]
    adb push <out>/seams.tsv /data/local/tmp/casing-seams.tsv
    adb shell run-as com.envi.wispr cp /data/local/tmp/casing-seams.tsv cache/
    adb shell am instrument -w -e class com.envi.wispr.casing.ContinuationCasingScoreTest \\
        com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner
    adb exec-out run-as com.envi.wispr cat cache/casing-answers.tsv > <out>/answers.tsv
    python3 scripts/eval/casing/score.py score <out directory>

<ud directory> holds the Universal Dependencies r2.15 test files (`*/<code>_*-ud-test.conllu`) from
https://github.com/UniversalDependencies. They are for scoring only: never commit or ship them.

Half of each file's sentences are for scoring. `--tuning` cuts the other half, the only one a threshold may
be chosen on (`ContinuationCasing.KEEP_FROM`).

A seam is a place inside a sentence where a user could have typed the left side and dictated the right.
The right side's first letter is made a capital, the way polish delivers it. The original letter is the
right answer.
"""

from __future__ import annotations

import collections
import hashlib
import random
import re
import sys
from pathlib import Path

LANGUAGES = {path.stem for path in (Path(__file__).parents[3] / "app/src/main/assets/casing").glob("*.graph")}
PER_LANGUAGE = 4000
MIN_FIXED, MAX_WRONG, MAX_NOUNS = 80.0, 1.5, 0.5
SEAM = re.compile(r"[\w,;:\-–—]")


def tokens(lines: list[str]):
    """The words as written, with the part of speech of the word they start with."""
    skip_to = 0
    rows = [line.split("\t") for line in lines]
    speech = {row[0]: row[3] for row in rows}
    for row in rows:
        if "-" in row[0]:
            first, last = row[0].split("-")
            skip_to = int(last)
            yield row[1], speech.get(first, "_")
        elif "." not in row[0] and int(row[0]) > skip_to:
            yield row[1], row[3]


def seams(path: Path, tuning: bool):
    for block in path.read_text(encoding="utf-8").split("\n\n")[int(tuning)::2]:
        text = next((line[9:] for line in block.splitlines() if line.startswith("# text = ")), None)
        if text is None or "\t" in text:
            continue
        at = 0
        for form, speech in tokens([line for line in block.splitlines() if line and line[0] != "#"]):
            start = text.find(form, at)
            if start < 0:
                break
            at = start + len(form)
            left = text[:start]
            if not left.endswith(" ") or not form[0].isalpha() or not SEAM.match(left.rstrip()[-1:] or "."):
                continue
            if form[0].islower() and any(c.isupper() for c in form):
                continue  # iPhone: no answer the app can give is the right one
            capital = "İ" if form[0] == "i" and path.name.startswith("tr") else form[0].upper()
            if len(capital) == 1:
                yield form[0].islower(), speech, left[-64:], capital + text[start + 1:]


def prepare(source: Path, out: Path, tuning: bool) -> None:
    out.mkdir(parents=True, exist_ok=True)
    with (out / "seams.tsv").open("w", encoding="utf-8") as sink:
        for path in sorted(source.glob("*/*-ud-test.conllu")):
            language = path.name[:2]
            found = list(seams(path, tuning))
            random.Random(1803).shuffle(found)
            for i, (lowercase, speech, left, right) in enumerate(found[:PER_LANGUAGE]):
                row = f"{int(lowercase)}\t{speech}\t{left}\t{right[:400]}"
                key = hashlib.sha256(f"{path.name}\t{i}\t{row}".encode()).hexdigest()[:16]
                sink.write(f"{language}\t{key}\t{row}\n")
            print(f"{language}: {min(len(found), PER_LANGUAGE)} of {len(found)} seams")


def read(path: Path) -> dict[tuple[str, str], list[str]]:
    """The rows by language and key; a key names one row of one cut, so answers from another cut never match."""
    rows = {}
    for line in path.read_text(encoding="utf-8").split("\n")[:-1]:
        language, key, *rest = line.split("\t")
        if (language, key) in rows:
            sys.exit(f"{path}: {language} {key} is there twice")
        rows[language, key] = rest
    return rows


def score(out: Path) -> int:
    asked, answers = read(out / "seams.tsv"), read(out / "answers.tsv")
    if missing := LANGUAGES ^ {language for language, _ in asked}:
        sys.exit(f"the seams and the app's languages differ: {sorted(missing)}")
    if asked.keys() != answers.keys():
        sys.exit(f"{len(asked.keys() - answers.keys())} seams have no answer, {len(answers.keys() - asked.keys())} answers have no seam")
    table = collections.defaultdict(collections.Counter)
    kept = collections.defaultdict(collections.Counter)
    for (language, key), (lowercase, speech, _, _) in asked.items():
        outcome = answers[language, key][0]
        lowered = outcome == "LOWERED"
        table[language][lowercase, lowered] += 1
        if speech == "NOUN" and lowercase == "0":
            table[language]["nouns", lowered] += 1
        if lowercase == "1" and not lowered:
            kept[language][outcome] += 1
    failed = 0
    for language, count in sorted(table.items()):
        stray, real = count["1", True] + count["1", False], count["0", True] + count["0", False]
        fixed = 100 * count["1", True] / stray
        wrong = 100 * count["0", True] / max(1, count["1", True] + count["0", True])
        nouns = 100 * count["nouns", True] / max(1, count["nouns", True] + count["nouns", False])
        ok = fixed >= MIN_FIXED and wrong <= MAX_WRONG and (language != "de" or nouns <= MAX_NOUNS)
        failed += not ok
        print(f"{language} {'PASS' if ok else 'FAIL'}: fixed {fixed:.1f}% of {stray}, wrong {wrong:.2f}% of its "
              f"changes ({count['0', True]} of {real} real capitals), capital nouns lowered {nouns:.2f}%; "
              f"left alone: {dict(kept[language].most_common(5))}")
    return 1 if failed else 0


if __name__ == "__main__":
    if sys.argv[1:2] == ["prepare"] and (len(sys.argv) == 4 or sys.argv[4:] == ["--tuning"]):
        prepare(Path(sys.argv[2]), Path(sys.argv[3]), len(sys.argv) == 5)
    elif len(sys.argv) == 3 and sys.argv[1] == "score":
        sys.exit(score(Path(sys.argv[2])))
    else:
        sys.exit(__doc__)
