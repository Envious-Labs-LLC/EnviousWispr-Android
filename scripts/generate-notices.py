#!/usr/bin/env python3
"""Regenerate the repository-root THIRD-PARTY-NOTICES.txt.

Why this is a script and not a hand-written file: a notices file is a set of legal claims about
software we redistribute, and a hand-maintained one goes stale silently. Issue #15 was filed because
the shipped asset named an S1-mini revision the app had stopped using and called llama.cpp Apache-2.0
when llama.cpp's own LICENSE says MIT. Nothing linked either claim to the thing it described.

Every licence name this writes comes from the publisher's own declaration:

  * a Maven dependency's licence comes from its POM, which is the file the publisher uploaded beside
    the artifact. The Gradle cache is consulted first; a dependency Gradle fetched without its POM is
    downloaded from the same repository Gradle would have used, and cached under CACHE_DIR;
  * a component with no Maven coordinate (the onnx-asr audio front end, the llama.cpp submodule) is
    declared in BUNDLED below, naming the file or URL its licence was read from, with the version
    MEASURED from the artifact we actually ship.

It FAILS CLOSED. A dependency whose POM cannot be obtained, or whose POM declares no licence, aborts
the run and is named. A notices file that says "unknown" about something we ship is worse than none.

Usage, from the repository root:

    ./gradlew -I scripts/notices-deps.init.gradle :app:printNoticesDependencies \
        --console=plain > /tmp/deps.txt
    python3 scripts/generate-notices.py /tmp/deps.txt

Run it after any dependency change. `ThirdPartyNoticesTest` goes red when a dependency declared in
`app/build.gradle.kts` is missing from the generated file, which is the reminder to re-run it.

Pass `--check` to verify the COMMITTED file still matches today's dependency set and today's
submodule pin, without writing anything. That is the release check, and it is a different question
from repeatability: an out-of-date export regenerates identically to itself every time.
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GRADLE_CACHE = Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1"
CACHE_DIR = REPO / "scripts" / ".notices-pom-cache"
TEXTS = REPO / "scripts" / "license-texts"
OUTPUT = REPO / "THIRD-PARTY-NOTICES.txt"
DEPS_ASSET = REPO / "app" / "src" / "main" / "assets" / "THIRD_PARTY_NOTICES_DEPS.txt"
VARCON_LICENSE = REPO / "app" / "src" / "main" / "assets" / "cleanup" / "varcon-LICENSE.txt"
EG1_MODEL_LICENSE = REPO / "EG-1-MODEL-LICENSE.txt"
GPL_LICENSE = REPO / "LICENSE"
SUBMODULE = "third_party/llama.cpp"
SUBMODULE_MNN = "third_party/MNN"

# POMs come in two shapes: most declare the Maven namespace on <project>, and older hand-written ones
# (javax.inject:1 among our dependencies) declare none. A namespaced XPath silently returns nothing for
# the second shape, which reads exactly like "this publisher declared no licence". Matching on the LOCAL
# tag name reads both. Caught by this script's own fail-closed check on the first run.
def _local(element: ET.Element) -> str:
    return element.tag.rsplit("}", 1)[-1]


def _children(parent: ET.Element, name: str) -> list[ET.Element]:
    return [child for child in parent if _local(child) == name]


def _text(parent: ET.Element, name: str) -> str:
    for child in _children(parent, name):
        return (child.text or "").strip()
    return ""

# The repositories `settings.gradle.kts` declares, in the order Gradle consults them. A POM is only
# ever fetched from a repository this project already trusts for the artifact itself, including
# Google's Maven Central mirror (`CentralMirror`, #580) when Central throttles CI runners.
REPOSITORIES = [
    "https://dl.google.com/dl/android/maven2",
    "https://repo1.maven.org/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
]
FETCH_ATTEMPTS = 3
RETRYABLE_HTTP_CODES = {408, 429, 500, 502, 503, 504}

# One line of `scripts/notices-deps.init.gradle`'s output. Gradle resolves the classpath and prints
# each component; nothing here interprets Gradle's printed dependency TREE, which is a grammar we do
# not own. Reading that tree dropped 277 lines whose version came from a bill of materials and left
# two Compose libraries out of the licence file entirely.
COORD = re.compile(r"^NOTICES-DEP ([^\s:]+):([^\s:]+):(\S+)$")
COMPLETE = re.compile(r"^NOTICES-DEP-COMPLETE (\d+)$")

# Components that ship inside the APK with no Maven coordinate to read a licence from. Each names the
# evidence behind its claim, so a reader can re-check it without trusting this file.
BUNDLED = [
    {
        "name": "onnx-asr audio front end",
        "version": "0.12.0",
        "license": "MIT License",
        "source": "https://github.com/istupakov/onnx-asr",
        "note": (
            "The file app/src/main/assets/nemo128.onnx (NeMo 128-bin log-mel features), taken unmodified from "
            "the onnx-asr 0.12.0 package. Feeds the speech model."
        ),
        "evidence": (
            "Its SHA-256 (prefix 5b4a84c52eeaa615) matches "
            "onnx_asr/preprocessors/data/nemo128.onnx in the onnx-asr 0.12.0 wheel on PyPI. Licence read from "
            "that wheel's dist-info licenses/LICENSE."
        ),
    },
    {
        "name": "Capital context model",
        "version": "arm_b_v2",
        "license": "Envious Labs weights, trained on CC BY and CC BY-SA data",
        "source": "https://universaldependencies.org/",
        "note": "The file app/src/main/assets/casing/context.weights, unmodified from EnviousWispr for Windows.",
        "evidence": (
            "LICENSE.txt and README.md of each of the 14 treebanks at tag r2.15. Their list is in "
            "docs/distribution/artifact-license-inventory.md in the EnviousWispr for Windows repository at commit "
            "0b2021d."
        ),
    },
    {
        "name": "llama.cpp",
        "version": "(read from the submodule at generation time)",
        "license": "MIT License",
        "source": "https://github.com/ggml-org/llama.cpp",
        "note": "Built from source as the :llama-android module. Runs the local polish model.",
        "evidence": (
            "Commit read from this repository's index entry for the submodule, not from the "
            "working checkout, which can lag it. Licence read from "
            "third_party/llama.cpp/LICENSE in this checkout."
        ),
    },
    {
        "name": "MNN",
        "version": "(read from the submodule at generation time)",
        "license": "Apache License 2.0",
        "source": "https://github.com/alibaba/MNN",
        "note": (
            "Built from source as the :mnn-android module (#531). Runs EG-1 Micro. Modified at build time by "
            "mnn-android/patches/0001-close-prefix-cache-file-handles.patch (CPUKVCacheManager.cpp and "
            "KVCacheManager.cpp; Apache-2.0 section 4(b)). Also compiles vendored Apache-2.0 components "
            "(FlatBuffers, OpenCLHeaders, jinja.hpp) and MIT components listed separately below."
        ),
        "evidence": (
            "Commit read from this repository's index entry for the submodule, not from the "
            "working checkout. Licence read from third_party/MNN/LICENSE.txt in this checkout; "
            "the pinned tree has no NOTICE file."
        ),
    },
    {
        "name": "Silero VAD",
        "version": "v4 (k2-fsa / sherpa-onnx 16 kHz ONNX export)",
        "license": "MIT License",
        "source": "https://github.com/snakers4/silero-vad",
        "note": (
            "The file app/src/main/assets/silero_vad.onnx (SHA-256 prefix 9e2449e1087496d8). "
            "Detects end-of-speech locally on ONNX Runtime."
        ),
        "evidence": (
            "MIT notice in app/src/main/assets/THIRD_PARTY_NOTICES.txt and scripts/license-texts/MIT-silero-vad.txt; "
            "exported ONNX verified in SileroVadSessionTest."
        ),
    },
    {
        "name": "Plus Jakarta Sans",
        "version": "2.071 (latin weights 400, 500, 600, 700)",
        "license": "SIL Open Font License 1.1",
        "source": "https://github.com/tokotype/PlusJakartaSans",
        "note": (
            "The bundled font resources app/src/main/res/font/plus_jakarta_sans_{regular,medium,semibold,bold}.ttf "
            "(no italic font bundled)."
        ),
        "evidence": "Font name-table version 2.071 and full SIL OFL 1.1 text in app/src/main/assets/THIRD_PARTY_NOTICES.txt.",
    },
    {
        "name": "VarCon (Variant Conversion Info)",
        "version": "2020.12.07",
        "license": "Permissive / Ispell BSD (Kevin Atkinson, Benjamin Titze, Geoff Kuenning)",
        "source": "https://github.com/saurabhav88/EnviousWispr",
        "note": (
            "The file app/src/main/assets/cleanup/british-spelling.json (modified subset of VarCon 2020.12.07 "
            "varcon.txt generated by scripts/generate-british-spelling.py in saurabhav88/EnviousWispr). "
            "Full notice and modified-version statement are reproduced verbatim from "
            "app/src/main/assets/cleanup/varcon-LICENSE.txt."
        ),
        "evidence": "app/src/main/assets/cleanup/varcon-LICENSE.txt and reference.json.",
    },
    {
        "name": "Arm KleidiAI",
        "version": "v1.24.0",
        "license": "Apache-2.0 / BSD-3-Clause",
        "source": "https://github.com/ARM-software/kleidiai",
        "note": (
            "Downloaded at native build time by llama.cpp (GGML_CPU_KLEIDIAI=ON in llama-android/src/main/cpp/"
            "CMakeLists.txt) and statically linked into libggml-cpu-android_*.so."
        ),
        "evidence": (
            "third_party/llama.cpp/ggml/src/ggml-cpu/CMakeLists.txt (KLEIDIAI_COMMIT_TAG v1.24.0); "
            "LICENSES/Apache-2.0.txt and LICENSES/BSD-3-Clause.txt in scripts/license-texts/Apache-2.0-kleidiai.txt."
        ),
    },
    {
        "name": "nlohmann/json",
        "version": "3.12.0",
        "license": "MIT License",
        "source": "https://github.com/nlohmann/json",
        "note": (
            "Vendored in third_party/llama.cpp/vendor/nlohmann/ and compiled into libew-llama-common.so "
            "(LLAMA_BUILD_COMMON=ON)."
        ),
        "evidence": "SPDX headers in third_party/llama.cpp/vendor/nlohmann/json.hpp and scripts/license-texts/MIT-nlohmann-json.txt.",
    },
    {
        "name": "cpp-httplib",
        "version": "(vendored in third_party/llama.cpp)",
        "license": "MIT License",
        "source": "https://github.com/yhirose/cpp-httplib",
        "note": (
            "Vendored in third_party/llama.cpp/vendor/cpp-httplib/ and compiled into libew-llama-common.so "
            "(LLAMA_BUILD_COMMON=ON, LLAMA_CURL=OFF)."
        ),
        "evidence": "third_party/llama.cpp/vendor/cpp-httplib/LICENSE and scripts/license-texts/MIT-cpp-httplib.txt.",
    },
    {
        "name": "RapidJSON",
        "version": "(vendored headers in third_party/MNN)",
        "license": "MIT License",
        "source": "https://github.com/Tencent/rapidjson",
        "note": (
            "Headers-only subset (bin/jsonchecker/ is absent, avoiding the JSON license) vendored in "
            "third_party/MNN/3rd_party/rapidjson/ and compiled into :mnn-android."
        ),
        "evidence": "third_party/MNN/3rd_party/rapidjson/license.txt and scripts/license-texts/MIT-rapidjson.txt.",
    },
    {
        "name": "half",
        "version": "(vendored in third_party/MNN)",
        "license": "MIT License",
        "source": "https://half.sourceforge.net/",
        "note": "IEEE 754 half-precision library vendored in third_party/MNN/3rd_party/half/ and compiled via MNN_ARM82=ON.",
        "evidence": "third_party/MNN/3rd_party/half/LICENSE.txt and scripts/license-texts/MIT-half.txt.",
    },
    {
        "name": "LLVM OpenMP (libomp.so)",
        "version": "LLVM 21.0 (bundled in geniex-android:0.4.0)",
        "license": "Apache-2.0 WITH LLVM-exception",
        "source": "https://github.com/llvm/llvm-project",
        "note": "Bundled as jni/arm64-v8a/libomp.so inside com.qualcomm.qti:geniex-android:0.4.0.",
        "evidence": "libomp.so ELF strings and scripts/license-texts/Apache-2.0-llvm-openmp.txt.",
    },
    {
        "name": "mmBERT-small",
        "version": "(base model and unmodified tokenizer.json for dictionary-learning)",
        "license": "MIT License",
        "source": "https://huggingface.co/jhu-clsp/mmBERT-small",
        "note": (
            "Fine-tuned weights and unmodified tokenizer.json downloaded on demand when self-learning is enabled. "
            "Upstream commit SHA and model attribution are listed in PART 5 / THIRD_PARTY_NOTICES_DEPS.txt."
        ),
        "evidence": "Upstream model card (license: mit) and scripts/license-texts/MIT-mmbert-small.txt.",
    },
    {
        "name": "Word lists for 12 languages",
        "version": "11 dictionaries from wooorm/dictionaries, and hunspell-fi 0.2",
        "license": "One per dictionary, listed with its full text in app/src/main/assets/THIRD_PARTY_NOTICES.txt",
        "source": "https://github.com/Envious-Labs-LLC/enviouswispr-windows",
        "note": (
            "The files app/src/main/assets/casing/*.graph, built from open Hunspell dictionaries by "
            "scripts/build-casing-assets.py, which pins every input. They decide which mid-sentence capitals "
            "may be lowered."
        ),
        "evidence": "The licence file beside each dictionary in the source above, directory Resources/Casing/Licenses.",
    },
    {
        "name": "Google libphonenumber",
        "version": "v9.0.40",
        "license": "Apache License 2.0",
        "source": "https://github.com/google/libphonenumber",
        "note": (
            "The file app/src/main/assets/cleanup/phone-number-metadata.json (phone-number metadata derived "
            "from Google libphonenumber v9.0.40 through PhoneNumberKit 5.0.11, unchanged). Guides phone-number "
            "formatting in deterministic cleanup."
        ),
        "evidence": (
            "Licence read from app/src/main/assets/cleanup/libphonenumber-LICENSE.txt (SHA-256 prefix "
            "a4cf7d3f606f75a5); metadata SHA-256 prefix 76d69e03de3b98f8. The pinned libphonenumber "
            "distribution carries no NOTICE file."
        ),
    },
]

# One canonical Apache-2.0 copy discharges every Apache component, which is what that licence asks
# for: a copy of the licence, not a per-component copyright line.
SHARED_TEXT = (
    "Apache License 2.0",
    "Apache-2.0.txt",
    "Every component above marked Apache-2.0, including the AndroidX, Kotlin and Compose libraries.",
)

# MIT and BSD-3-Clause each carry the component's OWN copyright line, so one shared text cannot
# discharge them. Each such component maps to the file reproducing its notice, and Part 4 is built
# FROM this mapping, so a mapped file cannot end up unreproduced. The key is a Maven `group:artifact`
# or the `name` of a BUNDLED entry.
COMPONENT_TEXTS = {
    "llama.cpp": ("MIT License - llama.cpp", "MIT-llama.cpp.txt"),
    "com.microsoft.onnxruntime:onnxruntime-android": ("MIT License - ONNX Runtime", "MIT-onnxruntime.txt"),
    "onnx-asr audio front end": ("MIT License - onnx-asr", "MIT-onnx-asr.txt"),
    "Silero VAD": ("MIT License - Silero VAD", "MIT-silero-vad.txt"),
    "Arm KleidiAI": ("Apache License 2.0 / BSD-3-Clause - Arm KleidiAI", "Apache-2.0-kleidiai.txt"),
    "nlohmann/json": ("MIT License - nlohmann/json", "MIT-nlohmann-json.txt"),
    "cpp-httplib": ("MIT License - cpp-httplib", "MIT-cpp-httplib.txt"),
    "RapidJSON": ("MIT License - RapidJSON", "MIT-rapidjson.txt"),
    "half": ("MIT License - half", "MIT-half.txt"),
    "LLVM OpenMP (libomp.so)": ("Apache License 2.0 with LLVM Exception - LLVM OpenMP", "Apache-2.0-llvm-openmp.txt"),
    "mmBERT-small": ("MIT License - mmBERT-small", "MIT-mmbert-small.txt"),
    "com.qualcomm.qti:geniex-android": (
        "BSD 3-Clause License - Qualcomm GenieX",
        "BSD-3-Clause-geniex.txt",
    ),
    "androidx.datastore:datastore-preferences-external-protobuf": (
        "BSD 3-Clause License - Protocol Buffers",
        "BSD-3-Clause-protobuf.txt",
    ),
    # Telemetry (#176): both vendors' SDKs and their MIT transitive parts.
    "com.posthog:posthog": ("MIT License - PostHog", "MIT-posthog-android.txt"),
    "com.posthog:posthog-android": ("MIT License - PostHog", "MIT-posthog-android.txt"),
    "io.sentry:sentry": ("MIT License - Sentry", "MIT-sentry-java.txt"),
    "io.sentry:sentry-android": ("MIT License - Sentry", "MIT-sentry-java.txt"),
    "io.sentry:sentry-android-core": ("MIT License - Sentry", "MIT-sentry-java.txt"),
    "io.sentry:sentry-android-ndk": ("MIT License - Sentry", "MIT-sentry-java.txt"),
    "io.sentry:sentry-android-replay": ("MIT License - Sentry", "MIT-sentry-java.txt"),
    "io.sentry:sentry-native-ndk": ("MIT License - Sentry Native", "MIT-sentry-native.txt"),
    "com.abovevacant:epitaph": ("MIT License - Epitaph", "MIT-epitaph.txt"),
}
NEEDS_OWN_TEXT = {"MIT", "MIT License", "BSD-3-Clause"}
EXTRA_REQUIRED_TEXTS = (
    "MPL-2.0.txt",
    "NOTICE-okhttp-psl.txt",
    "NOTICE-sentry-embedded.md",
    "NOTICE-google-aars.txt",
)

# Publishers spell one licence several ways. Normalising keeps the listing readable and, more
# importantly, keeps an unrecognised spelling VISIBLE instead of collapsing it into a neighbour.
ALIASES = {
    "the apache software license, version 2.0": "Apache-2.0",
    "the apache license, version 2.0": "Apache-2.0",
    "apache license, version 2.0": "Apache-2.0",
    "apache license 2.0": "Apache-2.0",
    "apache 2.0": "Apache-2.0",
    "apache-2.0": "Apache-2.0",
    "mit license": "MIT",
    "the mit license": "MIT",
    "mit": "MIT",
    "bsd 3-clause license": "BSD-3-Clause",
    "the bsd 3-clause license": "BSD-3-Clause",
    "bsd-3-clause": "BSD-3-Clause",
}

# Licence names whose terms live on the publisher's own site and have no text we can reproduce. They
# are named and LINKED TO THE URL THE POM ITSELF DECLARES, never copied: a copy of terms that can
# change would become a second, drifting version of them, and a hand-written link is the same defect
# one level up. The hard-coded link for the Android SDK terms was already wrong by a `.html`.
URL_ONLY = {
    "Android Software Development Kit License",
    "ML Kit Terms of Service",
    "Play Core Software Development Kit Terms of Service",
    "Qualcomm Terms of Use",
}

RULE = "-" * 80


def _rel(path: Path) -> str:
    return str(path.relative_to(REPO)) if path.is_relative_to(REPO) else str(path)


def fail(message: str) -> None:
    print(f"generate-notices: {message}", file=sys.stderr)
    sys.exit(1)


def read_text_file(filename: str) -> str:
    """A licence text file's contents, or the empty string when it is missing or all whitespace.

    An empty file passes an `is_file()` check and reproduces nothing, which is the same outcome as
    having no text at all while looking like coverage.
    """
    path = TEXTS / filename
    if not path.is_file():
        return ""
    return path.read_text().rstrip()


def url_problem(url: str) -> str:
    """Why this URL cannot be published as where a licence's terms live, or the empty string.

    A URL-only licence is named and linked and nothing else, so the link IS the notice. An
    unexpanded POM property is the dangerous value here: it is non-empty, it looks like a field
    somebody filled in, and it resolves to nothing.
    """
    if not url:
        return "is missing"
    if "${" in url:
        return "is an unexpanded property"
    if url != url.strip() or any(character.isspace() for character in url):
        return "contains whitespace"
    # urlsplit rather than a hand-rolled scheme-and-slice. Splitting the text after the scheme on
    # "/" reads the query of `https://?terms` as the hostname, and a hand-written parser for
    # somebody else's grammar always has one more of those
    # (`code-design-rules.md` RULE: parse-structured-input-dont-regex-and-iterate).
    try:
        parsed = urllib.parse.urlsplit(url)
    except ValueError:
        return "is malformed"
    if parsed.scheme not in ("http", "https"):
        return "has no http or https scheme"
    if not parsed.hostname:
        return "has no host"
    return ""


def normalise(name: str) -> str:
    return ALIASES.get(name.strip().lower(), name.strip())


def resolved_coordinates(text: str) -> dict[tuple[str, str], str]:
    """Every component Gradle resolved onto the release runtime classpath.

    Gradle reports each component once, already resolved, so there is no conflict to adjudicate and
    no version to pick. A group:artifact reported twice would mean the file was built from two runs;
    that is refused rather than silently keeping the last one.
    """
    resolved: dict[tuple[str, str], str] = {}
    declared_total: int | None = None
    for raw in text.splitlines():
        line = raw.strip()
        completion = COMPLETE.match(line)
        if completion:
            declared_total = int(completion.group(1))
            continue
        if not line.startswith("NOTICES-DEP "):
            continue
        match = COORD.match(line)
        if not match:
            # A line the export claims is a dependency record but that does not parse. Skipping it
            # would drop a component from a legal document on the strength of a typo.
            fail(f"malformed dependency record in the Gradle export: {line}")
        group, artifact, version = match.groups()
        previous = resolved.get((group, artifact))
        if previous is not None and previous != version:
            fail(
                f"{group}:{artifact} appears at both {previous} and {version}; the input mixes "
                "two Gradle runs and no single version can be published"
            )
        resolved[(group, artifact)] = version

    # The export's last line carries what it MEANT to print. Without it, a run killed part way
    # through leaves a shorter list that reads exactly like a complete one.
    if declared_total is None:
        fail(
            "the Gradle export has no NOTICES-DEP-COMPLETE record, so it may be truncated; rerun "
            "the ./gradlew command in this script's docstring and check it succeeded"
        )
    if declared_total != len(resolved):
        fail(
            f"the Gradle export declares {declared_total} components but {len(resolved)} were read; "
            "the file is incomplete or was concatenated from two runs"
        )
    return resolved


def _fetch_bytes(url: str, timeout: int = 30, attempts: int = FETCH_ATTEMPTS) -> bytes | None:
    """Fetch URL bytes with bounded retries on transient errors; return None immediately on HTTP 404."""
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(url, timeout=timeout) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if error.code == 404 or error.code not in RETRYABLE_HTTP_CODES or attempt == attempts - 1:
                return None
        except (urllib.error.URLError, TimeoutError, OSError):
            if attempt == attempts - 1:
                return None
        time.sleep(min(2, attempt + 1))
    return None


def pom_path(group: str, artifact: str, version: str, cache_dir: Path = CACHE_DIR) -> Path | None:
    """The POM for a coordinate, from the Gradle cache, our own cache, or the publisher."""
    directory = GRADLE_CACHE / group / artifact / version
    if directory.is_dir():
        for candidate in directory.glob(f"*/{artifact}-{version}.pom"):
            return candidate

    # Gradle keeps only what it needed. A dependency resolved through Gradle Module Metadata often
    # has no POM on disk at all, so it is fetched from the same repository Gradle would have used.
    local = CACHE_DIR / group / artifact / f"{artifact}-{version}.pom"
    if local.is_file():
        return local

    target = cache_dir / group / artifact / f"{artifact}-{version}.pom"
    if target.is_file():
        return target

    relative = f"{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.pom"
    for repository in REPOSITORIES:
        body = _fetch_bytes(f"{repository}/{relative}")
        if body is None:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(body)
        return target
    return None


def licences_from_pom(pom: Path, depth: int = 0, cache_dir: Path = CACHE_DIR) -> list[tuple[str, str]]:
    """The licence names a POM declares, following at most one parent.

    Some publishers declare licences only on a parent POM. An unbounded walk would eventually
    attribute some ancestor's licence to an artifact that never claimed it, so the walk is bounded
    and a miss fails closed rather than guessing.
    """
    root = ET.parse(pom).getroot()
    blocks = _children(root, "licenses")

    # A <licenses> element is the publisher SPEAKING. Dropping a licence inside it because it has no
    # readable name would publish a subset of what the publisher declared, and falling through to a
    # parent would publish somebody else's terms entirely. Both are refusals, not filters.
    if blocks:
        names: list[tuple[str, str]] = []
        for block in blocks:
            entries = _children(block, "license")
            if not entries:
                fail(f"{pom} has an empty <licenses> element, so its declaration cannot be read")
            for licence in entries:
                name = _text(licence, "name")
                if not name or "${" in name:
                    fail(
                        f"{pom} declares a licence with no literal name, so what the publisher "
                        "granted cannot be stated here"
                    )
                names.append((name, _text(licence, "url")))
        return names

    if depth >= 1:
        return []
    parents = _children(root, "parent")
    if not parents:
        return []
    parent = parents[0]
    group = _text(parent, "groupId")
    artifact = _text(parent, "artifactId")
    version = _text(parent, "version")
    if not (group and artifact and version):
        return []
    parent_pom = pom_path(group, artifact, version, cache_dir=cache_dir)
    return licences_from_pom(parent_pom, depth + 1, cache_dir=cache_dir) if parent_pom else []


def git(*arguments: str) -> str:
    """Run a git command, refusing anything but a clean exit.

    A failed git command still prints to stdout on some paths, so branching on the text rather than
    the status is how a failure becomes a plausible answer.
    """
    finished = subprocess.run(
        ["git", *arguments], cwd=REPO, capture_output=True, text=True, check=False
    )
    if finished.returncode != 0:
        fail(f"`git {' '.join(arguments)}` failed: {finished.stderr.strip() or 'no message'}")
    return finished.stdout


def submodule_commit(path: str = SUBMODULE) -> str:
    """The commit this repository PINS for a submodule (llama.cpp by default), from the index, not from the working checkout.

    `git submodule status` answers a different question: it reports the CHECKED-OUT commit, prefixed
    with `+` when that differs from the pin. A regex for a hash reads the same either way, so a
    checkout left behind an updated pin published the old commit and every check agreed with it.
    The index entry is the pin itself, and it has no second reading.
    """
    staged = [line for line in git("ls-files", "--stage", "--", path).splitlines() if line.strip()]
    if len(staged) != 1:
        fail(f"expected exactly one index entry for {path}, found {len(staged)}")
    match = re.match(r"^160000 ([0-9a-f]{40}) ", staged[0])
    if not match:
        fail(f"{path} is not recorded as a submodule in the index: {staged[0]}")
    pinned = match.group(1)

    # The licence text is read from the working checkout, so a checkout that is not AT the pin would
    # have its licence attributed to a commit it does not belong to.
    head = git("-C", path, "rev-parse", "HEAD").strip()
    if head != pinned:
        fail(
            f"{path} is checked out at {head} but this repository pins {pinned}; run "
            "`git submodule update --init` before generating notices"
        )
    return pinned


def bundled_block(item: dict[str, str]) -> list[str]:
    return [
        RULE,
        item["name"],
        f"  Version: {item['version']}",
        f"  License: {item['license']}",
        f"  Source:  {item['source']}",
        f"  Note:    {item['note']}",
        f"  Read from: {item['evidence']}",
        RULE,
        "",
    ]


RUST_ASSET = REPO / "app" / "src" / "main" / "assets" / "THIRD_PARTY_NOTICES_RUST.txt"


def rust_crates() -> list[dict]:
    """#574: every crate linked into native/dictionary-tokenizer for the Android target (Cargo.lock, offline), with the
    licence files each crate ships, read from the local Cargo registry source of that exact version."""
    tokenizer = REPO / "native" / "dictionary-tokenizer"
    metadata = json.loads(subprocess.run(
        ["cargo", "metadata", "--format-version", "1", "--locked", "--offline", "--filter-platform", "aarch64-linux-android"],
        cwd=tokenizer, capture_output=True, text=True, check=True,
    ).stdout)
    resolve = metadata["resolve"]
    nodes = {node["id"]: node for node in resolve["nodes"]}
    seen, stack = set(), [resolve["root"]]
    while stack:
        current = stack.pop()
        if current in seen:
            continue
        seen.add(current)
        stack += [dep["pkg"] for dep in nodes[current]["deps"]
                  if any(kind["kind"] in (None, "normal", "build") for kind in dep["dep_kinds"])]
    packages = {package["id"]: package for package in metadata["packages"]}
    crates = []
    for package_id in sorted(seen - {resolve["root"]}, key=lambda i: (packages[i]["name"], packages[i]["version"])):
        package = packages[package_id]
        folder = Path(package["manifest_path"]).parent
        texts = sorted(f for f in folder.iterdir() if f.is_file() and f.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "UNLICENSE", "NOTICE")))
        if not package.get("license") and not texts:
            fail(f"Rust crate {package['name']} {package['version']} declares no licence and ships no licence file")
        crates.append({
            "name": package["name"], "version": package["version"], "license": package.get("license") or "(see file)",
            "source": package.get("repository") or "https://crates.io/crates/" + package["name"],
            "texts": [(t.name, t.read_text(encoding="utf-8", errors="replace").strip()) for t in texts],
        })
    return crates


def verify_cached_archive_notices(resolved: dict[tuple[str, str], str]) -> None:
    """When shipped archives are present in GRADLE_CACHE, verify committed embedded notices match."""
    okhttp_ver = resolved.get(("com.squareup.okhttp3", "okhttp"))
    if okhttp_ver:
        for jar in (GRADLE_CACHE / "com.squareup.okhttp3" / "okhttp" / okhttp_ver).glob(f"*/okhttp-{okhttp_ver}.jar"):
            with zipfile.ZipFile(jar) as archive:
                if "okhttp3/internal/publicsuffix/NOTICE" in archive.namelist():
                    actual = archive.read("okhttp3/internal/publicsuffix/NOTICE").decode("utf-8").replace("\r\n", "\n").rstrip()
                    if actual != read_text_file("NOTICE-okhttp-psl.txt"):
                        fail("scripts/license-texts/NOTICE-okhttp-psl.txt drifted from cached okhttp JAR; refresh it.")
            break
    sentry_ver = resolved.get(("io.sentry", "sentry"))
    if sentry_ver:
        for jar in (GRADLE_CACHE / "io.sentry" / "sentry" / sentry_ver).glob(f"*/sentry-{sentry_ver}.jar"):
            with zipfile.ZipFile(jar) as archive:
                if "META-INF/SENTRY_THIRD_PARTY_NOTICES.md" in archive.namelist():
                    actual = archive.read("META-INF/SENTRY_THIRD_PARTY_NOTICES.md").decode("utf-8").replace("\r\n", "\n").rstrip()
                    if actual != read_text_file("NOTICE-sentry-embedded.md"):
                        fail("scripts/license-texts/NOTICE-sentry-embedded.md drifted from cached sentry JAR; refresh it.")
            break


def part5_embedded_sections(varcon_text: str, eg1_text: str) -> list[str]:
    """Model attribution addenda, VarCon, OkHttp PSL MPL-2.0, Sentry, and Google AAR embedded notices."""
    return [
        "",
        "PART 5 - EMBEDDED ARCHIVE, ASSET, AND MODEL ATTRIBUTION NOTICES",
        "=" * 62,
        "",
        "=" * 80,
        "Model Attribution & Modification Addenda (Parakeet Ultra, Cohere Small, EG-1 Micro, mmBERT-small)",
        "=" * 80,
        "",
        "Parakeet Ultra (Model ID: parakeet-ultra) — CC BY 4.0 Attribution Addendum:",
        "  Copyright: NVIDIA Corporation (upstream base nvidia/parakeet-tdt-0.6b-v3)",
        "  Post-train: moondream/parakeet-ultra (commit 73175eb7aeb0d82f1e2a6b53b3aabc10a90bcd0b)",
        "  Base model: nvidia/parakeet-tdt-0.6b-v3 (commit 541d1f99c6b0c3cd0b11a95167540bb8edefd82b)",
        "  ONNX export: Olicorne/parakeet-tdt-0.6b-v3-ultra-onnx (commit 1024c48eabd5238be40858ec784ddd2c67ab0a5a)",
        "  Re-hosted by Envious Labs: https://models.enviouslabs.co/parakeet-ultra/3b80a92332b5d34c364a35a880ef049c7fede9f2/",
        "  License: Creative Commons Attribution 4.0 International (CC BY 4.0)",
        "  License URI: https://creativecommons.org/licenses/by/4.0/legalcode",
        "  Disclaimer of Warranties (CC BY 4.0 Section 3(a)(1)(A)(iv) & Section 5): Provided AS-IS without",
        "  representations or warranties of any kind, express, implied, statutory, or otherwise.",
        "",
        "Cohere Small (Model ID: cohere-small) — Apache-2.0 Attribution Addendum:",
        "  Copyright: Cohere Labs (CohereLabs/cohere-transcribe-2.0-nano, Apache License 2.0)",
        "  Upstream base commit: 1ea4724e9732ff393f54a14063c70fe1641fd6a6",
        "  Upstream ONNX conversion (whisperian/cohere-transcribe-2.0-nano-onnx): 0f160e8363f4febc59b4d8524a12239995f25b5f",
        "  Envious Labs manifest revision: 518f586046076b8a28a246325b7f27f8c1add377",
        "",
        "EG-1 Micro (Model ID: eg1-micro) & dictionary-check-micro — Qwen3.5 & EG-1 Community Model License:",
        "  Upstream base model: https://huggingface.co/Qwen/Qwen3.5-0.8B",
        "  Upstream base commit: 2fc06364715b967f1860aea9cf38778875588b17",
        "  Upstream base license: Apache License 2.0 (Copyright 2026 Alibaba Cloud)",
        "  Fine-tuned weights license: EG-1 Community Model License (reproduced in full below; EG-1-MODEL-LICENSE.txt).",
        "",
        "Learn from my edits (Model ID: dictionary-learning) — mmBERT-small MIT Addendum:",
        "  Upstream base model: https://huggingface.co/jhu-clsp/mmBERT-small",
        "  Upstream base commit: abc32620dd4f6ab06f5fbe905dc25f310618e09f",
        "  Tokenizer: tokenizer.json from jhu-clsp/mmBERT-small, redistributed unmodified under the MIT License",
        "  (full MIT notice reproduced in PART 4 under MIT License - mmBERT-small).",
        "",
        "MNN Build-Time Modification Notice (Apache License 2.0 Section 4(b)):",
        "  mnn-android/patches/0001-close-prefix-cache-file-handles.patch modifies",
        "  third_party/MNN/source/backend/cpu/CPUKVCacheManager.cpp and",
        "  third_party/MNN/source/core/KVCacheManager.cpp (Envious Labs LLC, 2026-11-15) to close prefix-cache",
        "  file descriptors cleanly on re-allocation.",
        "",
        "=" * 80,
        "VarCon (app/src/main/assets/cleanup/british-spelling.json)",
        "=" * 80,
        "",
        "Generator provenance: scripts/generate-british-spelling.py in https://github.com/saurabhav88/EnviousWispr",
        "at commit 214e550071e782f8407371599f4467f5f001e566.",
        "",
        varcon_text,
        "",
        "=" * 80,
        "OkHttp Public Suffix List NOTICE (com.squareup.okhttp3:okhttp) & Mozilla Public License 2.0",
        "=" * 80,
        "",
        read_text_file("NOTICE-okhttp-psl.txt"),
        "",
        read_text_file("MPL-2.0.txt"),
        "",
        "=" * 80,
        "ONNX Runtime Android (com.microsoft.onnxruntime:onnxruntime-android:1.30.0)",
        "=" * 80,
        "",
        "classes.jar carries META-INF/LICENSE-1DS (Apache License 2.0, reproduced in full in PART 4).",
        "Native libonnxruntime.so third-party attributions: https://github.com/microsoft/onnxruntime (ThirdPartyNotices.txt).",
        "",
        "=" * 80,
        "Sentry Java SDK Embedded Third-Party Notices (io.sentry:sentry:8.57.0 META-INF/SENTRY_THIRD_PARTY_NOTICES.md)",
        "=" * 80,
        "",
        read_text_file("NOTICE-sentry-embedded.md"),
        "",
        "=" * 80,
        "Google AAR Embedded Third-Party Notices (ML Kit, Play Core Review, Play Services, DataTransport)",
        "=" * 80,
        "",
        read_text_file("NOTICE-google-aars.txt"),
        "",
        "=" * 80,
        "EG-1 Community Model License (EG-1-MODEL-LICENSE.txt)",
        "=" * 80,
        "",
        eg1_text,
        "",
    ]


def build_deps_asset(
    part1_to_3: list[str],
    part4: list[str],
    part5: list[str],
    gpl_text: str,
) -> str:
    """In-APK asset packaging GPLv3 Appropriate Legal Notice, Maven/native/AAR notices, and verbatim GPLv3."""
    lines = [
        "ENVIOUSWISPR FOR ANDROID - LICENSE, DEPENDENCY, AND EMBEDDED NOTICES",
        "=" * 69,
        "",
        "EnviousWispr for Android",
        "Copyright (C) 2026 Envious Labs LLC",
        "",
        "This program is free software: you can redistribute it and/or modify it under the terms of",
        "the GNU General Public License as published by the Free Software Foundation, version 3.",
        "This program is distributed in the hope that it will be useful, WITHOUT ANY WARRANTY;",
        "without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.",
        "Licensees may convey this work under the GNU GPL version 3. The full verbatim GNU GPL",
        "version 3 text is reproduced in PART 6 below.",
        "Corresponding Source: https://github.com/Envious-Labs-LLC/EnviousWispr-Android",
        "EG-1 Micro weights (downloaded separately) are governed by the EG-1 Community Model License",
        "reproduced in PART 5 below.",
        "",
        "GENERATED by scripts/generate-notices.py. Do not edit by hand.",
        "",
        *part1_to_3,
        *part4,
        *part5,
        "",
        "PART 6 - GNU GENERAL PUBLIC LICENSE VERSION 3 (VERBATIM)",
        "=" * 55,
        "",
        gpl_text,
    ]
    return "\n".join(lines).rstrip() + "\n"


def generate(input_path: Path, check_only: bool, cache_dir: Path) -> None:
    if not read_text_file(SHARED_TEXT[1]):
        fail(f"scripts/license-texts/{SHARED_TEXT[1]} is missing or empty")
    for filename in EXTRA_REQUIRED_TEXTS:
        if not read_text_file(filename):
            fail(f"scripts/license-texts/{filename} is missing or empty")
    if not VARCON_LICENSE.is_file() or not VARCON_LICENSE.read_text(encoding="utf-8").strip():
        fail(f"{_rel(VARCON_LICENSE)} is missing or empty")
    if not EG1_MODEL_LICENSE.is_file() or not EG1_MODEL_LICENSE.read_text(encoding="utf-8").strip():
        fail(f"{_rel(EG1_MODEL_LICENSE)} is missing or empty")
    if not GPL_LICENSE.is_file() or not GPL_LICENSE.read_text(encoding="utf-8").strip():
        fail(f"{_rel(GPL_LICENSE)} is missing or empty")

    resolved = resolved_coordinates(input_path.read_text())
    if not resolved:
        fail(f"no NOTICES-DEP lines in {input_path}; the Gradle run probably failed")

    verify_cached_archive_notices(resolved)

    entries: list[tuple[str, str]] = []
    unobtainable: list[str] = []
    undeclared: list[str] = []
    unrecognised: dict[str, list[str]] = {}
    declared_urls: dict[str, set[str]] = {}

    for (group, artifact), version in sorted(resolved.items()):
        coordinate = f"{group}:{artifact}:{version}"
        pom = pom_path(group, artifact, version, cache_dir=cache_dir)
        if pom is None:
            unobtainable.append(coordinate)
            continue
        names = licences_from_pom(pom, cache_dir=cache_dir)
        if not names:
            undeclared.append(coordinate)
            continue
        normalised = [normalise(name) for name, _ in names]
        for (name, url), display in zip(names, normalised):
            if display in URL_ONLY:
                unrecognised.setdefault(display, []).append(coordinate)
                problem = url_problem(url)
                if problem:
                    fail(
                        f"{coordinate} declares '{name}', whose terms cannot be reproduced, with a "
                        f"URL that {problem}: '{url}'. A reader could not reach the terms this file "
                        "would name."
                    )
                declared_urls.setdefault(display, set()).add(url)
        entries.append((coordinate, " AND ".join(normalised)))

    if unobtainable:
        fail(
            "could not obtain a POM for these dependencies, so their licence cannot be stated:\n  "
            + "\n  ".join(unobtainable)
        )
    if undeclared:
        fail(
            "these POMs declare no licence, so nothing may be claimed for them here:\n  "
            + "\n  ".join(undeclared)
        )

    named = {normalise(name) for _, licence in entries for name in licence.split(" AND ")}
    unmapped = named - {"Apache-2.0", "MIT", "BSD-3-Clause"} - set(URL_ONLY)
    if unmapped:
        fail(
            "these licence names have neither a reproduced text nor a URL-only entry, so the file "
            "would name terms it does not discharge:\n  " + "\n  ".join(sorted(unmapped))
        )

    # Every component whose licence needs its own notice/copyright text, Maven and bundled alike.
    # Part 4 is generated from exactly this set, so a mapping cannot exist without being reproduced
    # and a reproduced text cannot be for something we do not ship.
    needs_text: list[tuple[str, str]] = []
    for coordinate, licence in entries:
        if NEEDS_OWN_TEXT.intersection(licence.split(" AND ")):
            needs_text.append((coordinate.rsplit(":", 1)[0], coordinate))
    for item in BUNDLED:
        if item["license"] in NEEDS_OWN_TEXT or item["name"] in COMPONENT_TEXTS:
            needs_text.append((item["name"], f"{item['name']} (bundled)"))

    uncovered = []
    for key, described in needs_text:
        mapping = COMPONENT_TEXTS.get(key)
        if mapping is None or not read_text_file(mapping[1]):
            uncovered.append(described)
    if uncovered:
        fail(
            "MIT and BSD-3-Clause require each component's own copyright line, and these have no "
            "non-empty text in scripts/license-texts. Add the file and map it in COMPONENT_TEXTS:"
            "\n  " + "\n  ".join(uncovered)
        )

    bundled = [dict(item) for item in BUNDLED]
    for item in bundled:
        if item["name"] == "llama.cpp":
            item["version"] = submodule_commit()
        if item["name"] == "MNN":
            item["version"] = submodule_commit(SUBMODULE_MNN)

    out: list[str] = [
        "THIRD-PARTY NOTICES - EnviousWispr Android",
        "=" * 42,
        "",
        "EnviousWispr Android is licensed under the GNU GPL version 3; see LICENSE.",
        "It redistributes the components below, each under its own terms.",
        "",
        "GENERATED FILE. Do not edit by hand. Regenerate with:",
        "",
        "    ./gradlew -I scripts/notices-deps.init.gradle :app:printNoticesDependencies \\",
        "        --console=plain > /tmp/deps.txt",
        "    python3 scripts/generate-notices.py /tmp/deps.txt",
        "",
        "Licence names for Maven dependencies are read from each publisher's own POM. Components",
        "with no Maven coordinate are listed first and name the file or URL their licence was read",
        "from. In-APK assets app/src/main/assets/THIRD_PARTY_NOTICES.txt, THIRD_PARTY_NOTICES_DEPS.txt,",
        "and THIRD_PARTY_NOTICES_RUST.txt package these notices inside the app.",
        "",
        "",
    ]
    part1_start = len(out)
    out.extend([
        "PART 1 - COMPONENTS BUNDLED WITHOUT A MAVEN COORDINATE",
        "=" * 54,
        "",
    ])
    for item in bundled:
        out.extend(bundled_block(item))

    out.extend(
        [
            "",
            "PART 2 - MAVEN DEPENDENCIES ON THE RELEASE RUNTIME CLASSPATH",
            "=" * 59,
            "",
            f"{len(entries)} components, each with the licence its own POM declares.",
            "",
        ]
    )
    width = max(len(coordinate) for coordinate, _ in entries)
    out.extend(f"  {coordinate.ljust(width)}  {licence}" for coordinate, licence in entries)
    out.append("")

    if unrecognised:
        out.extend(
            [
                "",
                "PART 3 - TERMS PUBLISHED ONLY AT A URL",
                "=" * 38,
                "",
                "These publishers ship under terms hosted on their own site. The terms are named,",
                "and linked to the address the publisher's own POM gives, rather than copied: a copy",
                "of terms that can change would become a second version of them.",
                "",
            ]
        )
        for name in sorted(unrecognised):
            out.append(f"  {name}")
            out.extend(f"      {url}" for url in sorted(declared_urls[name]))
            out.extend(f"      {coordinate}" for coordinate in unrecognised[name])
            out.append("")

    crates = rust_crates()
    rust_start = len(out)
    out.extend(["", "PART 3B - RUST CRATES IN THE DICTIONARY WORD READER (libwispr_dictionary_tokenizer.so)", "=" * 80, "",
                "Every crate Cargo.lock links for aarch64-linux-android, with the licence files that crate ships, copied",
                "verbatim from its published source.", ""])
    for crate in crates:
        out.extend([RULE, f"{crate['name']} {crate['version']}", f"  License: {crate['license']}", f"  Source:  {crate['source']}"])
        for name, text in crate["texts"]:
            out.extend(["", f"  --- {name} ---", text])
        out.extend([RULE, ""])

    # The app shows its own asset; the crates it links ship in every bundle, so their notices go there too (#574).
    rust_asset = "\n".join(["EnviousWispr Android: Rust crates in the dictionary word reader", "GENERATED by scripts/generate-notices.py. Do not edit."] + out[rust_start:]).rstrip() + "\n"

    part4_start = len(out)
    out.extend(["", "PART 4 - FULL LICENCE TEXTS", "=" * 27, ""])
    sections = [(SHARED_TEXT[0], SHARED_TEXT[1], SHARED_TEXT[2])]
    covered: dict[str, list[str]] = {}
    for key, described in needs_text:
        covered.setdefault(key, []).append(described)
    for key in sorted(covered):
        heading, filename = COMPONENT_TEXTS[key]
        sections.append((heading, filename, ", ".join(sorted(set(covered[key]))) + "."))
    for heading, filename, covers in sections:
        out.extend(["=" * 80, heading, f"Covers: {covers}", "=" * 80, ""])
        out.append(read_text_file(filename))
        out.extend(["", ""])

    part5_start = len(out)
    varcon_text = VARCON_LICENSE.read_text(encoding="utf-8").rstrip()
    eg1_text = EG1_MODEL_LICENSE.read_text(encoding="utf-8").rstrip()
    gpl_text = GPL_LICENSE.read_text(encoding="utf-8").rstrip()
    part5 = part5_embedded_sections(varcon_text, eg1_text)
    out.extend(part5)

    deps_asset = build_deps_asset(
        part1_to_3=out[part1_start:rust_start],
        part4=out[part4_start:part5_start],
        part5=part5,
        gpl_text=gpl_text,
    )

    rendered = "\n".join(out).rstrip() + "\n"

    # --check answers a question determinism cannot: is the COMMITTED file still what today's
    # dependency set and today's submodule pin produce? An old export regenerates identically to
    # itself, so byte-for-byte repeatability says nothing about freshness. This is the release check.
    if check_only:
        current = OUTPUT.read_text() if OUTPUT.is_file() else ""
        if (RUST_ASSET.read_text() if RUST_ASSET.is_file() else "") != rust_asset:
            fail(f"{_rel(RUST_ASSET)} is out of date; regenerate as this script's docstring says.")
        if (DEPS_ASSET.read_text() if DEPS_ASSET.is_file() else "") != deps_asset:
            fail(f"{_rel(DEPS_ASSET)} is out of date; regenerate as this script's docstring says.")
        if current != rendered:
            fail(
                f"{_rel(OUTPUT)} is out of date with the current dependency set. "
                "Regenerate it with the ./gradlew command in this script's docstring."
            )
        print(f"{_rel(OUTPUT)} is up to date: {len(entries)} Maven components")
        return

    OUTPUT.write_text(rendered)
    RUST_ASSET.write_text(rust_asset)
    DEPS_ASSET.write_text(deps_asset)
    print(f"wrote {_rel(OUTPUT)} and {_rel(DEPS_ASSET)}: {len(bundled)} bundled, {len(entries)} Maven components")
    if unrecognised:
        print("named but not reproduced: " + ", ".join(sorted(unrecognised)))


def main() -> None:
    arguments = sys.argv[1:]
    check_only = "--check" in arguments
    arguments = [argument for argument in arguments if argument != "--check"]
    if len(arguments) != 1:
        fail("usage: generate-notices.py [--check] <gradle-dependencies-output>")
    input_path = Path(arguments[0])
    if not input_path.is_file():
        fail(f"{input_path} does not exist; run the ./gradlew command in this script's docstring")

    if check_only:
        with tempfile.TemporaryDirectory(prefix="notices-pom-check-") as temp_dir:
            generate(input_path, check_only=True, cache_dir=Path(temp_dir))
    else:
        generate(input_path, check_only=False, cache_dir=CACHE_DIR)


if __name__ == "__main__":
    main()
