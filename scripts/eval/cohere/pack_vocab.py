#!/usr/bin/env python3
"""Writes the app's vocabulary file for Cohere Small (#644) from the model's tokenizer.json.

One piece per line, the line number being the token id; a special token is an empty line, so it writes nothing.
Usage: pack_vocab.py <tokenizer.json> <nano-vocab.txt>
"""
import json
import sys

data = json.load(open(sys.argv[1], encoding="utf-8"))
pieces = {i: piece for piece, i in data["model"]["vocab"].items()}
for token in data["added_tokens"]:
    pieces[token["id"]] = "" if token.get("special") else token["content"]
if sorted(pieces) != list(range(len(pieces))):
    sys.exit("token ids are not 0..n-1")
if any("\n" in piece or "\r" in piece for piece in pieces.values()):
    sys.exit("a piece holds a line break")
with open(sys.argv[2], "w", encoding="utf-8", newline="\n") as out:
    out.write("\n".join(pieces[i] for i in range(len(pieces))) + "\n")
print(len(pieces), "pieces")
