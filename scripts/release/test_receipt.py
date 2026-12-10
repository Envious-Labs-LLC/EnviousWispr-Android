"""Fail closed on missing or failed test results; report actual executed counts and verify AAB metadata parity."""
import hashlib
from pathlib import Path
import sys
import tempfile
import types
import unittest
import xml.etree.ElementTree as ET
import zipfile


def verify_release_test_results():
    """Verify release unit-test XML outputs exist and have zero failures, errors, or skips."""
    files = sorted(Path('app/build/test-results/testReleaseUnitTest').glob('TEST-*.xml'))
    if not files:
        raise SystemExit('Missing release test reports')
    rows = [ET.parse(path).getroot() for path in files]
    counts = {key: sum(int(row.get(key, '0')) for row in rows) for key in ('tests', 'failures', 'errors', 'skipped')}
    print(f'suites={len(rows)} ' + ' '.join(f'{key}={value}' for key, value in counts.items()))
    if counts['tests'] == 0 or any(counts[key] for key in ('failures', 'errors', 'skipped')):
        raise SystemExit('Release test gate failed')


def _load_publish_module():
    for name in ('google', 'google.auth', 'google.auth.transport', 'google.auth.transport.requests'):
        sys.modules.setdefault(name, types.ModuleType(name))
    sys.modules['google.auth.transport.requests'].AuthorizedSession = object
    release_dir = str(Path(__file__).resolve().parent)
    if release_dir not in sys.path:
        sys.path.insert(0, release_dir)
    import publish
    return publish


class ReleaseBundleParityTests(unittest.TestCase):
    """Unit tests for fail-closed AAB Sentry UUID, mapping SHA-256, and DEX size helpers."""

    UUID = '11111111-2222-4333-8444-555555555555'
    MAP_BYTES = b'com.example.App -> a:\n    void onCreate() -> a\n'

    def _write_aab(self, path, entries):
        with zipfile.ZipFile(path, 'w') as zf:
            for name, payload in entries.items():
                zf.writestr(name, payload)

    def test_valid_aab_metadata_and_dex_sum(self):
        publish = _load_publish_module()
        expected_sha = hashlib.sha256(self.MAP_BYTES).hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / 'sample.aab'
            self._write_aab(aab, {
                'base/assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
                'base/dex/classes.dex': b'dex\n039\x00' + b'x' * 100,
                'base/dex/classes2.dex': b'dex\n039\x00' + b'y' * 50,
            })
            uuid_val, map_sha, map_bytes = publish.read_aab_sentry_metadata(aab, self.UUID, expected_sha)
            self.assertEqual(uuid_val, self.UUID)
            self.assertEqual(map_sha, expected_sha)
            self.assertEqual(map_bytes, self.MAP_BYTES)
            self.assertEqual(publish.sum_aab_uncompressed_dex_bytes(aab), 166)

    def test_rejects_wrong_assets_path_outside_base(self):
        publish = _load_publish_module()
        expected_sha = hashlib.sha256(self.MAP_BYTES).hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / 'wrong-path.aab'
            self._write_aab(aab, {
                'assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
            })
            with self.assertRaises(RuntimeError):
                publish.read_aab_sentry_metadata(aab, self.UUID, expected_sha)

    def test_rejects_uuid_mismatch(self):
        publish = _load_publish_module()
        expected_sha = hashlib.sha256(self.MAP_BYTES).hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / 'bad-uuid.aab'
            self._write_aab(aab, {
                'base/assets/sentry-debug-meta.properties': b'io.sentry.ProguardUuids=aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\n',
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
            })
            with self.assertRaises(RuntimeError):
                publish.read_aab_sentry_metadata(aab, self.UUID, expected_sha)

    def test_rejects_mapping_sha_mismatch(self):
        publish = _load_publish_module()
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / 'bad-map.aab'
            self._write_aab(aab, {
                'base/assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
            })
            with self.assertRaises(RuntimeError):
                publish.read_aab_sentry_metadata(aab, self.UUID, '0' * 64)

    def test_rejects_duplicate_key_or_trailing_colon_line(self):
        publish = _load_publish_module()
        expected_sha = hashlib.sha256(self.MAP_BYTES).hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / 'duplicate-uuid.aab'
            self._write_aab(aab, {
                'base/assets/sentry-debug-meta.properties': (
                    f'io.sentry.ProguardUuids={self.UUID}\n'
                    'io.sentry.ProguardUuids:aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\n'
                ).encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
            })
            with self.assertRaises(RuntimeError):
                publish.read_aab_sentry_metadata(aab, self.UUID, expected_sha)

    def test_verify_track_release_confirmed_is_read_only(self):
        publish = _load_publish_module()
        calls = []

        class FakeResponse:
            def __init__(self, status_code, payload):
                self.status_code = status_code
                self.ok = 200 <= status_code < 300
                self._payload = payload
                self.content = b'{}' if payload is not None else b''

            def json(self):
                return self._payload

        class FakeSession:
            def __init__(self, state_payload):
                self._state_payload = state_payload

            def request(self, method, url, timeout=None, **kwargs):
                calls.append((method, url))
                if method == 'POST' and url == publish.ROOT:
                    return FakeResponse(200, {'id': 'edit-123'})
                if method == 'GET' and url == f'{publish.ROOT}/edit-123/tracks/{publish.TRACK}':
                    return FakeResponse(200, self._state_payload)
                if method == 'DELETE' and url == f'{publish.ROOT}/edit-123':
                    return FakeResponse(204, None)
                raise AssertionError(f'Unexpected API call: {method} {url}')

        notes = 'Bug fixes and performance improvements.'
        confirmed_state = {
            'releases': [{
                'versionCodes': ['999'],
                'status': 'completed',
                'releaseNotes': [{'language': 'en-US', 'text': notes}],
            }]
        }
        self.assertTrue(publish.verify_track_release_confirmed(FakeSession(confirmed_state), 999, notes))
        self.assertEqual(calls, [
            ('POST', publish.ROOT),
            ('GET', f'{publish.ROOT}/edit-123/tracks/{publish.TRACK}'),
            ('DELETE', f'{publish.ROOT}/edit-123'),
        ])
        calls.clear()
        self.assertFalse(publish.verify_track_release_confirmed(FakeSession({'releases': []}), 999, notes))
        self.assertEqual(len(calls), 3)

    def test_verify_track_release_published_editless_never_opens_edit(self):
        publish = _load_publish_module()
        calls = []

        class FakeResponse:
            def __init__(self, payload):
                self.status_code = 200
                self.ok = True
                self._payload = payload
                self.content = b'{}'

            def json(self):
                return self._payload

        class FakeSession:
            def __init__(self, payload):
                self._payload = payload

            def request(self, method, url, timeout=None, **kwargs):
                calls.append((method, url))
                if method == 'GET' and url == publish.RELEASES.format(track=publish.TRACK):
                    return FakeResponse(self._payload)
                raise AssertionError(f'Unexpected API call (must not open edits): {method} {url}')

        commit = 'a' * 40
        matching = {
            'releases': [{
                'releaseName': f'Internal build 999 ({commit[:7]})',
                'releaseLifecycleState': 'RELEASE_LIFECYCLE_STATE_PUBLISHED',
                'activeArtifacts': [{'versionCode': '999'}],
            }]
        }
        self.assertTrue(publish.verify_track_release_published_editless(FakeSession(matching), 999, commit))
        self.assertEqual(calls, [('GET', publish.RELEASES.format(track=publish.TRACK))])

        calls.clear()
        wrong_commit = {
            'releases': [{
                'releaseName': 'Internal build 999 (bbbbbbb)',
                'releaseLifecycleState': 'RELEASE_LIFECYCLE_STATE_PUBLISHED',
                'activeArtifacts': [{'versionCode': '999'}],
            }]
        }
        self.assertFalse(publish.verify_track_release_published_editless(FakeSession(wrong_commit), 999, commit))
        draft_only = {
            'releases': [{
                'releaseName': f'Internal build 999 ({commit[:7]})',
                'releaseLifecycleState': 'RELEASE_LIFECYCLE_STATE_DRAFT',
                'activeArtifacts': [{'versionCode': '999'}],
            }]
        }
        self.assertFalse(publish.verify_track_release_published_editless(FakeSession(draft_only), 999, commit))

    def test_recovery_plan_selection_prefers_receipt_over_unsigned_only(self):
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        jobs_ok = [{'name': 'build', 'conclusion': 'success'}, {'name': 'publish', 'conclusion': 'success'}]
        jobs_pub_failed = [{'name': 'build', 'conclusion': 'success'}, {'name': 'publish', 'conclusion': 'failure'}]
        self.assertEqual(
            retry_sentry.select_recovery_plan(jobs_ok, [{'name': 'published-play-bundle', 'expired': False}]),
            'published_bundle',
        )
        # Even if publish failed uploading signed.aab (or newer builds superseded the track), published-play-receipt recovers via unsigned.aab
        self.assertEqual(
            retry_sentry.select_recovery_plan(
                jobs_pub_failed,
                [{'name': 'published-play-receipt', 'expired': False}, {'name': 'unsigned-play-bundle', 'expired': False}],
            ),
            'published_receipt',
        )
        self.assertEqual(
            retry_sentry.select_recovery_plan(jobs_pub_failed, [{'name': 'unsigned-play-bundle', 'expired': False}]),
            'unsigned_only',
        )
        with self.assertRaises(RuntimeError):
            retry_sentry.select_recovery_plan([{'name': 'build', 'conclusion': 'failure'}], [{'name': 'unsigned-play-bundle', 'expired': False}])

    def test_validate_and_extract_mapping_via_published_receipt_and_unsigned_aab(self):
        import json
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        map_sha = hashlib.sha256(self.MAP_BYTES).hexdigest()
        commit = 'b' * 40
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            unsigned = dist / 'unsigned.aab'
            self._write_aab(unsigned, {
                'base/assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
            })
            unsigned_sha = hashlib.sha256(unsigned.read_bytes()).hexdigest()
            (dist / 'published.json').write_text(json.dumps({
                'status': 'completed',
                'commit': commit,
                'version_code': 1099,
                'version_name': '0.4.0',
                'sha256': unsigned_sha,
                'sentry_proguard_uuid': self.UUID,
                'proguard_mapping_sha256': map_sha,
                'published_at': '2026-12-10T01:02:03Z',
            }), encoding='utf-8')
            meta = retry_sentry.validate_and_extract_mapping(dist, 'published_receipt', commit, 1099)
            self.assertEqual(meta['sentry_proguard_uuid'], self.UUID)
            self.assertEqual(meta['released_at'], '2026-12-10T01:02:03Z')
            self.assertEqual((dist / 'proguard-mapping.txt').read_bytes(), self.MAP_BYTES)

            # Tampered unsigned.aab must be rejected against published.json sha256
            unsigned.write_bytes(b'corrupted')
            with self.assertRaises(RuntimeError):
                retry_sentry.validate_and_extract_mapping(dist, 'published_receipt', commit, 1099)

    def test_resolve_sentry_cli_downloads_into_private_dir_and_verifies_sha256(self):
        import os
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        fake_bin = b'#!/bin/sh\necho ok\n'
        fake_sha = hashlib.sha256(fake_bin).hexdigest()
        with tempfile.TemporaryDirectory() as priv, mock.patch.dict(os.environ, {}, clear=True):
            with mock.patch.object(sys, 'platform', 'linux'), \
                 mock.patch.object(retry_sentry.shutil, 'which', return_value=None), \
                 mock.patch.object(retry_sentry, 'SENTRY_CLI_LINUX_SHA256', fake_sha), \
                 mock.patch.object(retry_sentry.urllib.request, 'urlopen') as m_open:
                m_open.return_value.__enter__.return_value.read.return_value = fake_bin
                path = retry_sentry.resolve_sentry_cli(priv)
                self.assertEqual(Path(path).parent.resolve(), Path(priv).resolve())
                self.assertEqual(Path(path).read_bytes(), fake_bin)
                self.assertTrue(os.access(path, os.X_OK))

            with mock.patch.object(sys, 'platform', 'linux'), \
                 mock.patch.object(retry_sentry.shutil, 'which', return_value=None), \
                 mock.patch.object(retry_sentry.urllib.request, 'urlopen') as m_open:
                m_open.return_value.__enter__.return_value.read.return_value = b'tampered'
                with self.assertRaises(RuntimeError):
                    retry_sentry.resolve_sentry_cli(priv)

    def test_local_bundletool_and_relative_dist_dir_work_without_runner_temp(self):
        import os
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry
        publish = _load_publish_module()

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            fake_jar = tmp_path / 'local-bundletool.jar'
            fake_jar.write_bytes(b'jar-bytes')
            rel_dist_parent = tmp_path / 'work'
            rel_dist_parent.mkdir()
            (rel_dist_parent / 'artifacts').mkdir()

            with mock.patch.dict(os.environ, {}, clear=True):
                resolved = retry_sentry.resolve_bundletool_jar(tmp_path, str(fake_jar))
                self.assertEqual(resolved, str(fake_jar.resolve()))
                with mock.patch.dict(os.environ, {'BUNDLETOOL_JAR': resolved}):
                    self.assertEqual(publish.resolve_bundletool_jar(), resolved)

                real_import = __import__

                def block_google_auth(name, *args, **kwargs):
                    if name == 'google.auth' or name.startswith('google.auth.'):
                        raise ImportError('no google-auth')
                    return real_import(name, *args, **kwargs)

                with mock.patch('builtins.__import__', side_effect=block_google_auth):
                    with self.assertRaises(RuntimeError) as ctx:
                        retry_sentry.check_unsigned_only_prerequisites(tmp_path, str(fake_jar))
                    self.assertIn('google-auth', str(ctx.exception))

            observed = {}

            def fake_verify(commit, code):
                observed['cwd'] = os.getcwd()
                observed['dist'] = publish.DIST
                observed['jar'] = os.environ.get('BUNDLETOOL_JAR')

            orig_cwd = os.getcwd()
            os.chdir(rel_dist_parent)
            try:
                with mock.patch.object(retry_sentry, 'load_publish_module', return_value=publish), \
                     mock.patch.object(publish, 'verify_published_only', side_effect=fake_verify):
                    retry_sentry.verify_unsigned_only_on_play('artifacts', 'owner/repo', 'c' * 40, 123, str(fake_jar))
                self.assertEqual(os.getcwd(), str(rel_dist_parent.resolve()))
                self.assertEqual(observed['cwd'], str(rel_dist_parent.resolve()))
                self.assertTrue(observed['dist'].is_absolute())
                self.assertEqual(observed['dist'], (rel_dist_parent / 'artifacts').resolve())
                self.assertEqual(observed['jar'], str(fake_jar.resolve()))
            finally:
                os.chdir(orig_cwd)


if __name__ == '__main__':
    if '--unit-test' in sys.argv:
        sys.argv.remove('--unit-test')
        unittest.main()
    else:
        verify_release_test_results()
