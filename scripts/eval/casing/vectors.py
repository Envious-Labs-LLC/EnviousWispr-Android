#!/usr/bin/env python3
"""Write the numbers `CasingDataTest` holds the Kotlin context model to.

    python3 scripts/eval/casing/vectors.py            # rewrites app/src/test/resources/casing/vectors.tsv
    python3 scripts/eval/casing/vectors.py --check
"""

import sys
from pathlib import Path

from reference_model import ReferenceModel

REPO = Path(__file__).resolve().parents[3]
OUT = REPO / "app/src/test/resources/casing/vectors.tsv"

# Left sides and dictations written for this file: words of every length, names, capitals and marks on
# either side, one-letter words, and seams with nothing on one side.
TEXTS = {
    "en": (["and maybe ", "I spoke with Dr. ", "", "NASA, ", "It's fine - "],
           ["Call me later.", "Mark, Tom and I agreed.", "A", "Will Smith called", "Et. al - yes"]),
    "de": (["Ich möchte ", "Das ist, ", "Frau Dr. ", "ARD: "],
           ["Morgen früh anrufen.", "Haus am See.", "Essen", "O je, Peter!"]),
    "fr": (["Nous devons ", "Je crois que Marie ", "SNCF, "], ["Aller vite.", "L'homme est là.", "À Paris demain", "Et alors ?", "Vraiment\u00a0? Oui."]),
    "it": (["Dobbiamo ", "Ho visto Anna, ", "È "], ["Andare via.", "E poi Marco", "Perché no?", "Rosa"]),
    "es": (["Tenemos que ", "Creo que Ana ", "¿Y "], ["Ir hoy.", "Y también Juan", "Mañana, quizás", "Esperanza"]),
    "pt": (["Precisamos ", "Acho que João ", "Não, "], ["Fazer isso.", "É tarde", "Amanhã cedo", "O Pedro"]),
    "nl": (["Het ", "Ik denk dat Jan ", "Nee, "], ["IJs op het meer.", "Morgen bellen", "U bent laat", "Bloem"]),
    "da": (["Han bor ", "Jeg tror, ", "DR: "], ["I København.", "Måske i morgen", "Å nej", "Bjørn"]),
    "sv": (["Vi ska ", "Jag tror att Eva ", "SVT, "], ["Gå hem nu.", "Å andra sidan", "I morgon", "Björn"]),
    "fi": (["Haluan ", "Luulen, että Matti ", "Ei, "], ["Mennä kotiin.", "Huomenna aamulla", "Onni", "Ja sitten"]),
    "ru": (["Мне нужно ", "Я думаю, Анна ", "США, "], ["Сделать это.", "А потом", "Завтра утром!", "Вера"]),
    "tr": (["Odadaki ", "Bence Ayşe ", "TRT, "], ["Işık parlak.", "İnsan iyi.", "Yarın sabah", "O geldi"]),
}


def main() -> int:
    model = ReferenceModel(REPO / "app/src/main/assets/casing/context.weights")
    rows = "".join(
        f"{language}\t{left}\t{dictation}\t{model.keep_probability(language, left, dictation):.8f}\n"
        for language, (lefts, dictations) in TEXTS.items() for left in lefts for dictation in dictations
    )
    if "--check" in sys.argv:
        return int(OUT.read_text(encoding="utf-8") != rows)
    OUT.write_text(rows, encoding="utf-8")
    print(f"{rows.count(chr(10))} vectors")
    return 0


if __name__ == "__main__":
    sys.exit(main())
