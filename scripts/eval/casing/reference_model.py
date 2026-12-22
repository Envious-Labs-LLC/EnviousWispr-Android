"""The context model's arithmetic, written a second time from the Windows reference.

`ContextModelTest` compares the Kotlin copy with the numbers this one gives (`vectors.py`). Reference:
`ArmBContextVeto.cs` in https://github.com/Envious-Labs-LLC/enviouswispr-windows at 0b2021d.
"""

from __future__ import annotations

import math
import struct
from pathlib import Path

EDGES = ".!?,;:"


def lower(word: str, language: str) -> str:
    if language == "tr":
        word = word.replace("İ", "i").replace("I", "ı")
    return word.lower()


def fnv1a(text: str) -> int:
    value = 0x811C9DC5
    for byte in text.encode():
        value = ((value ^ byte) * 0x01000193) & 0xFFFFFFFF
    return value


class ReferenceModel:
    def __init__(self, path: Path) -> None:
        data = path.read_bytes()
        assert data[:4] == b"EWB1"
        count, at = struct.unpack_from("<i", data, 4)[0], 8
        self.languages: dict[str, tuple[float, float, float, memoryview]] = {}
        for _ in range(count):
            size = data[at]
            name = data[at + 1:at + 1 + size].decode("ascii")
            at += 1 + size
            buckets, bias, scale, threshold = struct.unpack_from("<ifff", data, at)
            at += 16
            self.languages[name] = (bias, scale, threshold, memoryview(data)[at:at + buckets].cast("b"))
            at += buckets
        assert at == len(data)

    def threshold(self, language: str) -> float:
        return self.languages[language][2]

    def keep_probability(self, language: str, left: str, payload: str) -> float:
        bias, scale, _, weights = self.languages[language]
        before, after = left.split(), payload.split()
        raw = after[0] if after else ""
        bare = raw.strip(EDGES)
        word = lower(bare, language)

        def neighbour(words: list[str], at: int, missing: str) -> tuple[str, str, str]:
            if not -len(words) <= at < len(words):
                return missing, missing, missing
            clean = words[at].strip(EDGES)
            return words[at], clean, lower(clean, language)

        p1_raw, p1_clean, p1 = neighbour(before, -1, "<BOS>")
        _, _, p2 = neighbour(before, -2, "<BOS>")
        n1_raw, n1_clean, n1 = neighbour(after, 1, "<EOS>")
        _, _, n2 = neighbour(after, 2, "<EOS>")
        has_p1, has_n1 = p1_raw != "<BOS>", n1_raw != "<EOS>"
        letters = [c for c in p1_clean if c.isalpha()]
        p1_cap = int(has_p1 and p1_clean[:1].isupper())
        p1_all = int(has_p1 and len(p1_clean) > 1 and bool(letters) and all(c.isupper() for c in letters))
        p1_end = p1_raw[-1] if has_p1 and not p1_raw[-1].isalnum() else ""
        n1_cap = int(has_n1 and n1_clean[:1].isupper())
        n1_punct = int(has_n1 and not any(c.isalnum() for c in n1_raw))
        features = [
            "b", f"w={word}", f"len={min(len(word), 12)}", f"dot={int(raw.endswith('.') and len(bare) <= 2)}",
            f"p1={p1}", f"p2={p2}", f"p12={p2}|{p1}", f"p1c={p1_cap}", f"p1ac={p1_all}", f"p1p={p1_end}",
            f"n1={n1}", f"n2={n2}", f"n12={n1}|{n2}", f"n1c={n1_cap}", f"n1p={n1_punct}",
            f"pc_nc={p1_cap}|{n1_cap}", f"p1_w={p1}|{word}", f"w_n1={word}|{n1}", f"p1_n1={p1}|{n1}",
            f"p1c_w={p1_cap}|{word}", f"w_n1c={word}|{n1_cap}", f"p2_p1c={p2}|{p1_cap}",
        ]
        for size in range(2, 6):
            if len(word) >= size:
                features += [f"s{size}={word[-size:]}", f"p1_s{size}={p1}|{word[-size:]}"]
                if size <= 4:
                    features.append(f"pre{size}={word[:size]}")
        if len(word) == 1:
            features += ["is1=1", f"is1_p1={p1}", f"is1_n1={n1}"]
        total = 0
        for feature in features:
            hashed = fnv1a(feature)
            total += (-1 if hashed >> 31 else 1) * weights[hashed % len(weights)]
        logit = bias + total * scale
        return 1.0 if logit > 30 else 0.0 if logit < -30 else 1 / (1 + math.exp(-logit))
