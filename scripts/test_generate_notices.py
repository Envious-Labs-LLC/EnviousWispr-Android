#!/usr/bin/env python3
"""Deterministic unit tests for scripts/generate-notices.py (W2-05 / P2-1)."""

from __future__ import annotations

import importlib.util
import io
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

SCRIPT_PATH = Path(__file__).resolve().parent / "generate-notices.py"
SPEC = importlib.util.spec_from_file_location("generate_notices", SCRIPT_PATH)
assert SPEC and SPEC.loader
generate_notices = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(generate_notices)


class FakeResponse:
    def __init__(self, payload: bytes) -> None:
        self._payload = payload

    def read(self) -> bytes:
        return self._payload

    def __enter__(self) -> "FakeResponse":
        return self

    def __exit__(self, *_args: object) -> None:
        return None


class GenerateNoticesTests(unittest.TestCase):
    def test_repositories_include_google_maven_central_mirror(self) -> None:
        self.assertIn(
            "https://maven-central.storage-download.googleapis.com/maven2",
            generate_notices.REPOSITORIES,
        )

    def test_pom_path_retries_transient_503_and_falls_back_to_mirror(self) -> None:
        pom_bytes = b"<project><licenses><license><name>MIT</name></license></licenses></project>"
        seen_urls: list[str] = []

        def fake_urlopen(url: str, timeout: int = 30) -> FakeResponse:
            seen_urls.append(url)
            if "dl.google.com" in url:
                raise urllib.error.HTTPError(url, 404, "Not Found", {}, io.BytesIO(b""))
            if "repo1.maven.org" in url:
                raise urllib.error.HTTPError(url, 503, "Busy", {}, io.BytesIO(b""))
            if "maven-central.storage-download.googleapis.com" in url:
                if seen_urls.count(url) == 1:
                    raise urllib.error.URLError("transient reset")
                return FakeResponse(pom_bytes)
            raise AssertionError(f"unexpected URL {url}")

        with tempfile.TemporaryDirectory() as tmp:
            temp_root = Path(tmp)
            fake_gradle = temp_root / "gradle-cache"
            fake_local = temp_root / "local-cache"
            temp_check = temp_root / "check-cache"
            with (
                mock.patch.object(generate_notices, "GRADLE_CACHE", fake_gradle),
                mock.patch.object(generate_notices, "CACHE_DIR", fake_local),
                mock.patch.object(generate_notices.urllib.request, "urlopen", side_effect=fake_urlopen),
                mock.patch.object(generate_notices.time, "sleep"),
            ):
                resolved = generate_notices.pom_path("com.example", "demo", "1.0.0", cache_dir=temp_check)

            self.assertIsNotNone(resolved)
            assert resolved is not None
            self.assertTrue(resolved.is_file())
            self.assertEqual(resolved.read_bytes(), pom_bytes)
            self.assertTrue(resolved.is_relative_to(temp_check))
            self.assertFalse(fake_local.exists(), "--check temp cache must never mutate CACHE_DIR")
            # 404 on dl.google.com did NOT retry 3x; 503 on repo1 retried FETCH_ATTEMPTS; mirror succeeded on retry 2.
            self.assertEqual(
                1 + generate_notices.FETCH_ATTEMPTS + 2,
                len(seen_urls),
            )

    def test_check_mode_fails_closed_when_deps_asset_is_out_of_date(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            temp_root = Path(tmp)
            deps_input = temp_root / "deps.txt"
            deps_input.write_text("NOTICES-DEP com.example:demo:1.0.0\nNOTICES-DEP-COMPLETE 1\n", encoding="utf-8")

            out_root = temp_root / "THIRD-PARTY-NOTICES.txt"
            out_rust = temp_root / "THIRD_PARTY_NOTICES_RUST.txt"
            out_deps = temp_root / "THIRD_PARTY_NOTICES_DEPS.txt"
            fake_cache = temp_root / "pom-cache"
            fake_pom_dir = fake_cache / "com.example" / "demo"
            fake_pom_dir.mkdir(parents=True)
            (fake_pom_dir / "demo-1.0.0.pom").write_text(
                "<project><licenses><license><name>Apache-2.0</name></license></licenses></project>",
                encoding="utf-8",
            )
            fake_crates = [
                {
                    "name": "tokenizers",
                    "version": "0.21.4",
                    "license": "Apache-2.0",
                    "source": "https://crates.io/crates/tokenizers",
                    "texts": [("LICENSE", "Apache License 2.0")],
                }
            ]

            with (
                mock.patch.object(generate_notices, "OUTPUT", out_root),
                mock.patch.object(generate_notices, "RUST_ASSET", out_rust),
                mock.patch.object(generate_notices, "DEPS_ASSET", out_deps),
                mock.patch.object(generate_notices, "CACHE_DIR", fake_cache),
                mock.patch.object(generate_notices, "rust_crates", return_value=fake_crates),
                mock.patch.object(generate_notices, "submodule_commit", return_value="a" * 40),
            ):
                generate_notices.generate(deps_input, check_only=False, cache_dir=fake_cache)
                self.assertTrue(out_deps.is_file())
                # Now verify check_only passes cleanly when files match.
                with tempfile.TemporaryDirectory() as check_tmp:
                    generate_notices.generate(deps_input, check_only=True, cache_dir=Path(check_tmp))

                # Corrupt DEPS_ASSET and verify check_only fails closed.
                out_deps.write_text("stale deps\n", encoding="utf-8")
                with tempfile.TemporaryDirectory() as check_tmp:
                    with self.assertRaises(SystemExit) as ctx:
                        generate_notices.generate(deps_input, check_only=True, cache_dir=Path(check_tmp))
                    self.assertEqual(ctx.exception.code, 1)


if __name__ == "__main__":
    unittest.main()
