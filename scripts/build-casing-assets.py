#!/usr/bin/env python3
"""Build the word lists the app uses to decide whether a mid-sentence capital can be lowered.

In:  the 12 open Hunspell dictionaries and the context model that EnviousWispr for Windows ships, at
     commit 0b2021d of https://github.com/Envious-Labs-LLC/enviouswispr-windows, directory
     src/Production/EnviousWispr.PostProcessing/Resources/Casing. Each input is pinned below by the
     SHA-256 of its decompressed bytes, so a changed dictionary stops the build.
Out: app/src/main/assets/casing/<language>.graph, one exact word graph per language;
     app/src/main/assets/casing/context.weights, the model, byte for byte;
     app/src/test/resources/casing/words.tsv, sampled words for `WordGraphTest`, taken from the
     expanded list before the graph exists.

Usage, from the repository root (needs the `brotli` command; about a minute):

    python3 scripts/build-casing-assets.py <path to Resources/Casing>
    python3 scripts/build-casing-assets.py <path to Resources/Casing> --check

`--check` rebuilds into memory and compares with the committed files.

A graph is a minimal acyclic automaton (Daciuk et al. 2000), stored little-endian:

    "EWG1" | letters u32 | arcs u32 | root u32 | letters x u16 (padded to 4) | arcs x u32
    arc: bits 0-7 letter, 8-28 first arc of the next node (0: none), 29-30 what ends here, 31 last arc

What ends on an arc: 0 nothing, 1 an ordinary word, 2 an ordinary word the dictionary also lists with a
capital (mark/Mark), 3 only a piece of a word joined by a hyphen or an apostrophe (the "aren" of
"aren't").
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import random
import re
import struct
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ASSETS = REPO / "app/src/main/assets/casing"
FIXTURE = REPO / "app/src/test/resources/casing/words.tsv"
LANGUAGES = ["it", "pt", "fi", "ru", "tr", "da", "sv", "es", "fr", "nl", "de", "en"]  # slowest first
WORD, ALSO_A_NAME, PIECE = 1, 2, 3

SHA256 = {
    "da.aff": "cb5ef704de0ab8575c883c97981d5d242260c7ebe47b28c15c205443aca15976",
    "de.aff": "57fdd1b16aac2131003c91e0cf2a488becb970382a402a9ce089307301cb3ef0",
    "en.aff": "8ae1f19d4840d957728ad90555d5a8dff6cc5c046279c95ff0c00fc0a0136c7b",
    "es.aff": "892039d59db11d747061b81c3a92a52d48ba0e055b5835af1943cbd3c2fba85b",
    "fi.aff": "027d87effa5c4c629e912d22e052d68fba450bd2849401f5459a3da09b86723d",
    "fr.aff": "05a735d34c912e4e381ff08ee7c747923ccf5cf9dca81d8467982fa1ca51c2b7",
    "it.aff": "5770cd3e16d494c045b4a9a4a9fcd7962577e642d0384a7129c020a12cdd2c79",
    "nl.aff": "b430d9cf5f4170d9e5072397927e1402b34aa877d1f4c8fbc00dab6370d87312",
    "pt.aff": "a9f3621b94eb4d6838474bf9982027758e77dcb248815f49409b1a4a477dbd27",
    "ru.aff": "38ce7d4af78e211e9bafe4bf7e3d6a2c420591136cb738ec6648f8fdf6524cd7",
    "sv.aff": "ff8ddb979daa9f128e7489ece5edd666ada7af787933221543b7cecb2b3ed478",
    "tr.aff": "6a390c79b054ad427cf9a6bf6de43463953cc1918e7f727e9dd4ebd4f9702f42",
    "da.dic": "9a12345e1881c96f18cc460dbd062e47509571d5f2a2a9bf041da169856dc19e",
    "de.dic": "b5c781a0cf6f285fb6b9b8ab02fbea104b987104a1efdda8a835837e89e3ec77",
    "en.dic": "f0b1a234bd178bdd01875b2a392a9647f888b8fe879f79c52aae62c2759b3647",
    "es.dic": "907f786a8ceb3456722b20ad91dd4dbe99c5c16e45015ea63155e36f26b06d2c",
    "fi.dic": "7015bf1eba98f52f29428117687e08d657ffc189c13960734ff3083d572c98db",
    "fr.dic": "984e933237bc1224a48f42828233be9b03228260ef67aa8e2bdddcd03a26230d",
    "it.dic": "b1348fbdb6f441ea9dd7e33b2cfcb96ead39ccd5e48bf894972774cd5aa86abb",
    "nl.dic": "be192fdc36efd39dde0fb9a5a113143e0a906782e81ed68a74a710edced378d0",
    "pt.dic": "32e2edd83541d58613bcc83ef731a79aadf85ed57e977a16c6b5f711a7a36cee",
    "ru.dic": "f6047416a0204adbecf3a451b874ec8a97ee37e2cbc714466ef04d8dbcc0d6fc",
    "sv.dic": "540ff8d0d9b05aae66dd919625d3a0bd25026d1e157027e6602e5dd11a07b645",
    "tr.dic": "dc1d8f7724f4aefd117274678de431e4ea1765f2e02e6983b6ca48cbf5a7fc7c",
    "arm_b_v2.bin": "c6125e1f89851959cc283131255e43cc1daf80e715a288ec7aaedd29fc48de4c",
}


def read_input(source: Path, name: str) -> bytes:
    data = subprocess.run(
        ["brotli", "-dc", str(source / f"{name}.br")], check=True, capture_output=True
    ).stdout
    found = hashlib.sha256(data).hexdigest()
    if found != SHA256[name]:
        raise SystemExit(f"{name}: SHA-256 {found} is not the pinned {SHA256[name]}")
    return data


def lower(word: str, language: str) -> str:
    if language == "tr":
        word = word.replace("İ", "i").replace("I", "ı")
    return word.lower()


def typed(word: str) -> str:
    """The Dutch dictionary holds ij as one letter and converts what is looked up (its ICONV rule)."""
    return word.replace("\u0133", "ij")


class Affixes:
    """The parts of a Hunspell .aff file that decide which forms a dictionary accepts."""

    def __init__(self, text: str) -> None:
        self.mode = "short"
        self.special: dict[str, str] = {}
        self.aliases: list[str] = []
        self.suffixes: dict[str, list] = {}
        self.prefixes: dict[str, list] = {}
        self.cross: dict[tuple[str, str], bool] = {}
        self._conditions: dict[tuple[str, str], re.Pattern | None] = {}
        lines = [line.split() for line in text.lstrip("\ufeff").splitlines()]
        for part in lines:
            if len(part) < 2:
                continue
            if part[0] == "FLAG":
                self.mode = part[1].lower()
            elif part[0] in ("NEEDAFFIX", "FORBIDDENWORD", "ONLYINCOMPOUND", "CIRCUMFIX"):
                self.special[part[0]] = part[1]
            elif part[0] == "AF":
                self.aliases.append(part[1])
        self.aliases = self.aliases[1:]  # the first AF line is their count
        for part in lines:
            if len(part) < 4 or part[0] not in ("SFX", "PFX"):
                continue
            kind, flag = part[0], part[1]
            if len(part) == 4 and part[2] in "YN" and part[3].isdigit():
                self.cross[(kind, flag)] = part[2] == "Y"
                continue
            added, _, further = part[3].partition("/")
            condition = part[4] if len(part) > 4 and not part[4].startswith("#") else "."
            table = self.suffixes if kind == "SFX" else self.prefixes
            table.setdefault(flag, []).append((
                "" if part[2] == "0" else part[2],
                "" if added == "0" else added,
                self._condition(condition, kind),
                self.flags(further),
            ))
        self.refused = {self.special.get("FORBIDDENWORD"), self.special.get("ONLYINCOMPOUND")} - {None}
        self.incomplete = {self.special.get("NEEDAFFIX"), self.special.get("CIRCUMFIX")} - {None}

    def _condition(self, text: str, kind: str) -> re.Pattern | None:
        key = (text, kind)
        if key not in self._conditions:
            pattern = f"{text}$" if kind == "SFX" else f"^{text}"
            self._conditions[key] = None if text == "." else re.compile(pattern)
        return self._conditions[key]

    def flags(self, text: str) -> tuple[str, ...]:
        if self.aliases and text.isdigit():
            text = self.aliases[int(text) - 1]
        if not text:
            return ()
        if self.mode == "num":
            return tuple(flag for flag in text.split(",") if flag)
        if self.mode == "long":
            return tuple(text[i:i + 2] for i in range(0, len(text), 2))
        return tuple(text)

    def forms(self, stem: str, flags: tuple[str, ...]):
        """Every form of one entry: prefixes, suffixes, and one suffix on top of a suffix."""
        yield stem, flags
        yield from self._prefixed(stem, flags)
        crossing = [flag for flag in flags if self.cross.get(("PFX", flag), False)]
        for flag in flags:
            for form, further in self._suffixed(stem, flag):
                yield form, further
                if self.cross.get(("SFX", flag), True):
                    yield from self._prefixed(form, crossing)
                for second in further:
                    yield from self._suffixed(form, second)

    def _suffixed(self, word: str, flag: str):
        for strip, added, condition, further in self.suffixes.get(flag, ()):
            if word.endswith(strip) and (condition is None or condition.search(word)):
                yield word[:len(word) - len(strip)] + added, further

    def _prefixed(self, word: str, flags):
        for flag in flags:
            for strip, added, condition, further in self.prefixes.get(flag, ()):
                if word.startswith(strip) and (condition is None or condition.search(word)):
                    yield added + word[len(strip):], further


def expand(language: str, affix_text: str, dictionary_text: str) -> dict[str, int]:
    """Each lowercase word of the language, with what the graph must answer for it."""
    affixes = Affixes(affix_text)
    words: set[str] = set()
    pieces: set[str] = set()
    names: set[str] = set()
    joiner = re.compile("['’-]")
    for line in dictionary_text.splitlines()[1:]:
        entry = re.split(r"\s+(?=[a-z]{2}:)", line.split("\t")[0].strip())[0]
        if not entry or entry[0] == "#":
            continue
        slash = entry.rfind("/")
        stem, flags = entry, ()
        if slash > 0:
            tail = entry[slash + 1:].split()
            stem, flags = entry[:slash], affixes.flags(tail[0] if tail else "")
        if affixes.refused & set(flags):
            continue
        for form, own in affixes.forms(stem, flags):
            if (affixes.refused | affixes.incomplete) & set(own):
                continue
            if form[:1].isupper():
                if form[0] != "\u0132":  # Dutch lists its ij words in both cases, names or not
                    names.add(form)
            elif form.isalpha():
                words.add(form)
            elif form[:1].islower() and joiner.search(form):
                pieces.update(piece for piece in joiner.split(form) if len(piece) > 1)
    words = {typed(word) for word in words if word == lower(word, language)}
    pieces = {typed(piece) for piece in pieces if piece.isalpha() and piece == lower(piece, language)}
    also_names = {typed(lower(name, language)) for name in names if name[1:] == lower(name[1:], language)}
    answers = dict.fromkeys(pieces - words, PIECE)
    answers.update((word, ALSO_A_NAME if word in also_names else WORD) for word in words)
    return answers


def build_graph(answers: dict[str, int]) -> bytes:
    """Daciuk's incremental construction over the sorted words; what ends sits on the arc."""
    register: dict[tuple, int] = {}
    nodes: list[tuple] = []

    def freeze(arcs: list) -> int:
        key = tuple(arcs)
        if key not in register:
            register[key] = len(nodes)
            nodes.append(key)
        return register[key]

    # open_nodes[i] holds the finished arcs of the node after i letters of `previous`.
    open_nodes: list[list] = [[]]
    ends = [0]
    previous = ""

    def close(depth: int) -> None:
        while len(open_nodes) > depth + 1:
            child, end = open_nodes.pop(), ends.pop()
            open_nodes[-1].append((previous[len(open_nodes) - 1], freeze(child), end))

    for word in sorted(answers):
        shared = 0
        while shared < min(len(word), len(previous)) and word[shared] == previous[shared]:
            shared += 1
        close(shared)
        for _ in word[shared:]:
            open_nodes.append([])
            ends.append(0)
        ends[-1] = answers[word]
        previous = word
    close(0)
    root = freeze(open_nodes[0])

    letters = sorted({arc[0] for node in nodes for arc in node})
    if len(letters) > 256 or any(ord(letter) > 0xFFFF for letter in letters):
        raise SystemExit(f"the alphabet does not fit: {len(letters)} letters")
    index = {letter: i for i, letter in enumerate(letters)}
    position, starts = 1, []  # arc 0 is unused, so 0 can mean "nothing follows"
    for node in nodes:
        starts.append(position if node else 0)
        position += len(node)
    if position >= 1 << 21:
        raise SystemExit(f"{position} arcs do not fit in 21 bits")
    out = bytearray(b"EWG1" + struct.pack("<III", len(letters), position, starts[root]))
    out += "".join(letters).encode("utf-16-le")
    out += b"\0" * (-len(out) % 4)
    out += struct.pack("<I", 0)
    for node in nodes:
        for i, (letter, target, end) in enumerate(node):
            last = 1 if i == len(node) - 1 else 0
            out += struct.pack("<I", index[letter] | starts[target] << 8 | end << 29 | last << 31)

    # Exact: the graph accepts as many words as the list holds, and every one that is asked for.
    counts: list[int] = []
    for node in nodes:
        counts.append(sum(counts[target] + (end != 0) for _, target, end in node))
    if counts[root] != len(answers):
        raise SystemExit(f"the graph holds {counts[root]} words, the list {len(answers)}")
    for word in random.Random(1).sample(sorted(answers), min(20_000, len(answers))):
        node, end = nodes[root], 0
        for letter in word:
            _, target, end = next(arc for arc in node if arc[0] == letter)
            node = nodes[target]
        if end != answers[word]:
            raise SystemExit("the graph answers differently from the list")
    return bytes(out)


def sample(language: str, answers: dict[str, int]) -> list[str]:
    """Words the graph must answer, and near misses it must not know."""
    pick = random.Random(language)
    rows = []
    for answer, count in ((WORD, 40), (ALSO_A_NAME, 15), (PIECE, 10)):
        known = sorted(word for word, found in answers.items() if found == answer)
        rows += [f"{language}\t{word}\t{answer}" for word in pick.sample(known, min(count, len(known)))]
    known = sorted(answers)
    missing: set[str] = set()
    while len(missing) < 25:
        word = pick.choice(known)
        i = pick.randrange(len(word))
        near = pick.choice([word[:i] + word[i + 1:], word + word[-1], word[:i] + word[i] + word[i:]])
        if near and near not in answers:
            missing.add(near)
    return rows + [f"{language}\t{word}\t0" for word in sorted(missing)]


def build_language(source: str, language: str) -> tuple[str, bytes, list[str], int]:
    affix_text, dictionary_text = (
        read_input(Path(source), f"{language}.{kind}").decode("utf-8", errors="replace")
        for kind in ("aff", "dic")
    )
    answers = expand(language, affix_text, dictionary_text)
    return language, build_graph(answers), sample(language, answers), len(answers)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("source", type=Path)
    parser.add_argument("--check", action="store_true")
    options = parser.parse_args()
    outputs = {ASSETS / "context.weights": read_input(options.source, "arm_b_v2.bin")}
    rows: dict[str, list[str]] = {}
    with concurrent.futures.ProcessPoolExecutor(max_workers=8) as pool:
        jobs = [pool.submit(build_language, str(options.source), language) for language in LANGUAGES]
        for job in concurrent.futures.as_completed(jobs):
            language, graph, sampled, count = job.result()
            outputs[ASSETS / f"{language}.graph"] = graph
            rows[language] = sampled
            print(f"{language}: {count} words, {len(graph) / 1e6:.2f} MB", flush=True)
    outputs[FIXTURE] = ("\n".join(row for language in LANGUAGES for row in rows[language]) + "\n").encode()
    stale = []
    for path, data in outputs.items():
        if options.check:
            if not path.is_file() or path.read_bytes() != data:
                stale.append(str(path.relative_to(REPO)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    if stale:
        print("out of date: " + ", ".join(sorted(stale)))
        return 1
    print(f"total {sum(map(len, outputs.values())) / 1e6:.1f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
