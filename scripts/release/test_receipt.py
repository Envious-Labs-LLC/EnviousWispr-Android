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
                calls.append((method, url, timeout))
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
        events = []
        self.assertTrue(
            publish.verify_track_release_confirmed(
                FakeSession(confirmed_state), 999, notes, on_confirmed=lambda: events.append(('confirmed', len(calls)))
            )
        )
        self.assertEqual(events, [('confirmed', 2)])
        self.assertEqual(calls, [
            ('POST', publish.ROOT, 60),
            ('GET', f'{publish.ROOT}/edit-123/tracks/{publish.TRACK}', 60),
            ('DELETE', f'{publish.ROOT}/edit-123', 15),
        ])
        calls.clear()
        self.assertFalse(publish.verify_track_release_confirmed(FakeSession({'releases': []}), 999, notes))
        self.assertEqual(len(calls), 3)

    def test_read_api_retries_transport_timeout_and_fails_closed(self):
        from unittest import mock
        publish = _load_publish_module()
        attempts = []

        class TimeoutSession:
            def __init__(self, outcomes):
                self._outcomes = list(outcomes)

            def request(self, method, url, timeout=None, **kwargs):
                attempts.append((method, timeout))
                item = self._outcomes.pop(0)
                if isinstance(item, BaseException):
                    raise item
                return item

        class OkResp:
            ok = True
            status_code = 200
            content = b'{"id": "edit-9"}'

            def json(self):
                return {'id': 'edit-9'}

        with mock.patch.object(publish.time, 'sleep'):
            res = publish.read_api(TimeoutSession([TimeoutError('read timed out'), OkResp()]), 'GET', 'u', timeout=60)
            self.assertEqual(res, {'id': 'edit-9'})
            self.assertEqual(attempts, [('GET', 60), ('GET', 60)])

            attempts.clear()
            with self.assertRaises(TimeoutError):
                publish.read_api(TimeoutSession([TimeoutError('1'), TimeoutError('2'), TimeoutError('3')]), 'GET', 'u', timeout=60)
            self.assertEqual(len(attempts), 3)

    def test_recovery_plan_selection_prefers_receipt_over_confirmed_uuid(self):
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
            'unsigned_with_confirmed_uuid',
        )
        with self.assertRaises(RuntimeError):
            retry_sentry.select_recovery_plan([{'name': 'build', 'conclusion': 'failure'}], [{'name': 'unsigned-play-bundle', 'expired': False}])

    def test_validate_and_extract_mapping_via_published_receipt_and_confirmed_uuid(self):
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
            self.assertTrue(meta['can_finalize'])
            self.assertEqual((dist / 'proguard-mapping.txt').read_bytes(), self.MAP_BYTES)

            # unsigned_with_confirmed_uuid allows mapping upload ONLY unless play_confirmed_at is supplied
            (dist / 'build.json').write_text(json.dumps({
                'commit': commit,
                'version_code': 1099,
                'version_name': '0.4.0',
                'sha256': unsigned_sha,
                'sentry_proguard_uuid': self.UUID,
                'proguard_mapping_sha256': map_sha,
            }), encoding='utf-8')
            (dist / 'proguard-mapping.txt').write_bytes(self.MAP_BYTES)
            meta_no_finalize = retry_sentry.validate_and_extract_mapping(
                dist, 'unsigned_with_confirmed_uuid', commit, 1099, '2026-12-10T01:02:03Z', self.UUID
            )
            self.assertEqual(meta_no_finalize['sentry_proguard_uuid'], self.UUID)
            self.assertFalse(meta_no_finalize['can_finalize'])
            self.assertEqual(meta_no_finalize['released_at'], '')

            meta_blank_timestamp = retry_sentry.validate_and_extract_mapping(
                dist, 'unsigned_with_confirmed_uuid', commit, 1099, '2026-12-10T01:02:03Z', self.UUID, '   \t\n  '
            )
            self.assertFalse(meta_blank_timestamp['can_finalize'])
            self.assertEqual(meta_blank_timestamp['released_at'], '')

            meta_confirmed = retry_sentry.validate_and_extract_mapping(
                dist,
                'unsigned_with_confirmed_uuid',
                commit,
                1099,
                '2026-12-10T01:02:03Z',
                self.UUID,
                '2026-12-10T01:05:00Z',
            )
            self.assertTrue(meta_confirmed['can_finalize'])
            self.assertEqual(meta_confirmed['released_at'], '2026-12-10T01:05:00Z')

            # Missing confirmed UUID or mismatched rerun UUID must be rejected
            with self.assertRaises(RuntimeError):
                retry_sentry.validate_and_extract_mapping(dist, 'unsigned_with_confirmed_uuid', commit, 1099, '', '')
            with self.assertRaises(RuntimeError):
                retry_sentry.validate_and_extract_mapping(
                    dist, 'unsigned_with_confirmed_uuid', commit, 1099, '', 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
                )

            # Tampered unsigned.aab must be rejected against published.json sha256
            unsigned.write_bytes(b'corrupted')
            with self.assertRaises(RuntimeError):
                retry_sentry.validate_and_extract_mapping(dist, 'published_receipt', commit, 1099)

            # published_bundle must check signed_sha256 even if mapping & UUID entries match
            signed = dist / 'signed.aab'
            self._write_aab(signed, {
                'base/assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
                'META-INF/CERT.SF': b'sig-v1',
            })
            signed_sha = hashlib.sha256(signed.read_bytes()).hexdigest()
            (dist / 'published.json').write_text(json.dumps({
                'status': 'completed',
                'commit': commit,
                'version_code': 1099,
                'version_name': '0.4.0',
                'sha256': unsigned_sha,
                'signed_sha256': signed_sha,
                'sentry_proguard_uuid': self.UUID,
                'proguard_mapping_sha256': map_sha,
                'published_at': '2026-12-10T01:02:03Z',
            }), encoding='utf-8')
            meta_signed = retry_sentry.validate_and_extract_mapping(dist, 'published_bundle', commit, 1099)
            self.assertEqual(meta_signed['sentry_proguard_uuid'], self.UUID)

            self._write_aab(signed, {
                'base/assets/sentry-debug-meta.properties': f'io.sentry.ProguardUuids={self.UUID}\n'.encode('utf-8'),
                'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map': self.MAP_BYTES,
                'META-INF/CERT.SF': b'tampered-sig',
            })
            with self.assertRaises(RuntimeError):
                retry_sentry.validate_and_extract_mapping(dist, 'published_bundle', commit, 1099)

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

    def test_set_commits_timeout_continues_and_pre_commit_summary_recorded(self):
        import io
        import json
        import os
        import subprocess
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry
        publish = _load_publish_module()

        # TimeoutExpired in set-commits must not raise
        head = 'd' * 40
        with mock.patch.object(retry_sentry.subprocess, 'run', side_effect=[
            subprocess.CompletedProcess(['git'], 0, stdout=head + '\n'),
            subprocess.TimeoutExpired(['sentry-cli'], 60),
        ]):
            retry_sentry.run_set_commits_best_effort('sentry-cli', 'com.envi.wispr@0.4.0+1099', head)

        # is_sentry_release_finalized preserves dateReleased when present and handles 404
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen') as m_open:
            m_open.return_value.__enter__.return_value.read.return_value = json.dumps({
                'dateReleased': '2026-12-10T01:02:03Z'
            }).encode('utf-8')
            self.assertTrue(retry_sentry.is_sentry_release_finalized(None, 'org', 'tok', 'rel'))
        err_404 = retry_sentry.urllib.error.HTTPError('u', 404, 'Not Found', {}, io.BytesIO(b''))
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_404):
            self.assertFalse(retry_sentry.is_sentry_release_finalized(None, 'org', 'tok', 'rel'))

        # record_pre_commit_identity writes immutable UUID/hashes to GITHUB_STEP_SUMMARY
        with tempfile.TemporaryDirectory() as tmp:
            summary_file = Path(tmp) / 'summary.md'
            with mock.patch.dict(os.environ, {'GITHUB_STEP_SUMMARY': str(summary_file)}):
                publish.record_pre_commit_identity(1099, '0.4.0', head, self.UUID, 'm' * 64, 'u' * 64, 's' * 64)
            text = summary_file.read_text(encoding='utf-8')
            self.assertIn(self.UUID, text)
            self.assertIn('u' * 64, text)
            self.assertIn('m' * 64, text)
            self.assertIn('1099', text)

    def test_download_artifact_by_id_strips_auth_on_redirect(self):
        import io
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            zip_path = tmp_path / 'sample.zip'
            self._write_aab(zip_path, {'build.json': b'{}'})
            zip_bytes = zip_path.read_bytes()
            out_dir = tmp_path / 'out'
            seen_requests = []

            class FakeOpener:
                def open(self, req, timeout=None):
                    seen_requests.append((req.full_url, dict(req.header_items())))
                    raise retry_sentry.urllib.error.HTTPError(
                        req.full_url,
                        302,
                        'Found',
                        {'Location': 'https://storage.example/signed-zip?sig=1'},
                        io.BytesIO(b''),
                    )

            def fake_urlopen(req, timeout=None):
                seen_requests.append((req.full_url, dict(req.header_items())))
                resp = mock.MagicMock()
                resp.__enter__.return_value.read.return_value = zip_bytes
                return resp

            with mock.patch.object(retry_sentry.urllib.request, 'build_opener', return_value=FakeOpener()), \
                 mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=fake_urlopen):
                retry_sentry.download_artifact_by_id('owner/repo', '42', 'secret-token', out_dir)

            self.assertEqual(len(seen_requests), 2)
            self.assertIn('Authorization', seen_requests[0][1])
            self.assertNotIn('Authorization', seen_requests[1][1])
            self.assertTrue((out_dir / 'build.json').is_file())

    def test_publish_import_and_retry_sentry_work_without_google_auth_or_requests(self):
        import subprocess
        release_dir = str(Path(__file__).resolve().parent)
        probe = (
            'import sys, types; '
            'sys.modules["google"] = types.ModuleType("google"); '
            'sys.modules["google.auth"] = types.ModuleType("google.auth"); '
            'sys.modules["requests"] = None; '
            'sys.modules["google.auth.transport"] = None; '
            f'sys.path.insert(0, {release_dir!r}); '
            'import retry_sentry; '
            'p = retry_sentry.load_publish_module(); '
            'assert hasattr(p, "read_aab_sentry_metadata")'
        )
        res = subprocess.run([sys.executable, '-c', probe], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, msg=res.stderr)

    def test_verify_source_run_enforces_artifact_id_ownership_and_type(self):
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        run_payload = {
            'path': retry_sentry.WORKFLOW_PATH,
            'event': 'push',
            'head_branch': retry_sentry.PLAY_BRANCH,
            'head_sha': 'e' * 40,
            'run_number': 50,
            'updated_at': '2026-12-10T01:02:03Z',
        }
        jobs_payload = {'jobs': [{'name': 'build', 'conclusion': 'success'}]}
        artifacts_payload = {
            'artifacts': [
                {'id': 701, 'name': 'unsigned-play-bundle', 'expired': False},
                {'id': 702, 'name': 'published-play-bundle', 'expired': False},
                {'id': 703, 'name': 'unsigned-play-bundle', 'expired': True},
            ]
        }

        def fake_get(url, token):
            if url.endswith('/runs/10'):
                return run_payload
            if '/jobs' in url:
                return jobs_payload
            if '/artifacts' in url:
                return artifacts_payload
            raise AssertionError(url)

        with mock.patch.object(retry_sentry, 'github_get_json', side_effect=fake_get):
            plan, commit, code, _ = retry_sentry.verify_source_run('owner/repo', '10', 'tok', '701')
            self.assertEqual(commit, 'e' * 40)
            self.assertEqual(code, 150)
            self.assertEqual(plan, 'unsigned_with_confirmed_uuid')
            for bad_id in ('999', '702', '703'):
                with self.assertRaises(RuntimeError):
                    retry_sentry.verify_source_run('owner/repo', '10', 'tok', bad_id)

        # When published-play-receipt is retained alongside --artifact-id, preserve published_receipt plan
        artifacts_with_receipt = {
            'artifacts': artifacts_payload['artifacts'] + [{'id': 704, 'name': 'published-play-receipt', 'expired': False}]
        }

        def fake_get_with_receipt(url, token):
            return artifacts_with_receipt if '/artifacts' in url else fake_get(url, token)

        with mock.patch.object(retry_sentry, 'github_get_json', side_effect=fake_get_with_receipt):
            plan, _, _, _ = retry_sentry.verify_source_run('owner/repo', '10', 'tok', '701')
            self.assertEqual(plan, 'published_receipt')

        with tempfile.TemporaryDirectory() as tmp:
            dl_calls = []
            with mock.patch.object(retry_sentry.subprocess, 'run', side_effect=lambda cmd, **kw: dl_calls.append(cmd)), \
                 mock.patch.object(retry_sentry, 'download_artifact_by_id', side_effect=lambda r, aid, t, d: dl_calls.append(('id', aid))):
                retry_sentry.download_artifacts('owner/repo', '10', 'published_receipt', tmp, token='tok', artifact_id='701')
            self.assertEqual(dl_calls[0][0:6], ['gh', 'run', 'download', '10', '-R', 'owner/repo'])
            self.assertIn('published-play-receipt', dl_calls[0])
            self.assertEqual(dl_calls[1], ('id', '701'))

    def test_prepare_attempt_dir_creates_isolated_subdirs_for_repeated_retries(self):
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        with tempfile.TemporaryDirectory() as base:
            first = retry_sentry.prepare_attempt_dir(base)
            (first / 'published.json').write_text('{"status":"old"}', encoding='utf-8')
            second = retry_sentry.prepare_attempt_dir(base)
            self.assertNotEqual(first, second)
            self.assertEqual(first.parent, Path(base).resolve())
            self.assertEqual(second.parent, Path(base).resolve())
            self.assertEqual(list(second.iterdir()), [])
            self.assertTrue((first / 'published.json').is_file())

    def test_verify_proguard_mapping_available_polls_and_fails_closed(self):
        import io
        import json
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        def make_resp(payload):
            resp = mock.MagicMock()
            resp.__enter__.return_value.read.return_value = json.dumps(payload).encode('utf-8')
            return resp

        responses = [
            make_resp([]),
            make_resp([{'debugId': self.UUID, 'symbolType': 'dsym', 'size': 100}]),
            make_resp([{'debugId': self.UUID, 'symbolType': 'proguard', 'size': 2048}]),
        ]
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=responses), \
             mock.patch.object(retry_sentry.time, 'sleep'):
            self.assertTrue(
                retry_sentry.verify_proguard_mapping_available(
                    None, 'org', 'proj', 'tok', self.UUID, timeout_seconds=10, poll_interval=1
                )
            )

        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp([])), \
             mock.patch.object(retry_sentry.time, 'monotonic', side_effect=[0.0, 0.5, 1.5]), \
             mock.patch.object(retry_sentry.time, 'sleep'):
            with self.assertRaises(RuntimeError):
                retry_sentry.verify_proguard_mapping_available(
                    None, 'org', 'proj', 'tok', self.UUID, timeout_seconds=1, poll_interval=1
                )

        err_403 = retry_sentry.urllib.error.HTTPError('u', 403, 'Forbidden', {}, io.BytesIO(b''))
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_403):
            with self.assertRaises(RuntimeError):
                retry_sentry.verify_proguard_mapping_available(None, 'org', 'proj', 'tok', self.UUID)

    def test_build_script_always_mints_fresh_sentry_uuid(self):
        build_sh = (Path(__file__).resolve().parent / 'build.sh').read_text(encoding='utf-8')
        self.assertIn('SENTRY_PROGUARD_UUID="$(python3 -c \'import uuid; print(uuid.uuid4())\')"', build_sh)
        self.assertNotIn('${SENTRY_PROGUARD_UUID:-', build_sh)
        self.assertIn('sentry_dsn_project_id', build_sh)

    def test_parse_sentry_dsn_project_id_and_verify_project_match(self):
        import io
        import json
        import os
        from unittest import mock
        release_dir = str(Path(__file__).resolve().parent)
        if release_dir not in sys.path:
            sys.path.insert(0, release_dir)
        import retry_sentry

        self.assertEqual(
            retry_sentry.parse_sentry_dsn_project_id('https://pub123@o123.ingest.us.sentry.io/4512117176795136'),
            '4512117176795136',
        )
        for bad_dsn in (
            '',
            'https://o123.ingest.sentry.io/',
            'https://o123.ingest.sentry.io/4512117176795136',
            'ftp://pub123@o123.ingest.sentry.io/4512117176795136',
            'https://pub123@/4512117176795136',
            'not-a-url',
            'https://key@sentry.io/non-numeric',
        ):
            with self.assertRaises(retry_sentry.SentryConfigError):
                retry_sentry.parse_sentry_dsn_project_id(bad_dsn)

        def make_resp(payload):
            resp = mock.MagicMock()
            resp.__enter__.return_value.read.return_value = json.dumps(payload).encode('utf-8')
            return resp

        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp({'id': '4512117176795136'})):
            self.assertEqual(
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136'
                ),
                '4512117176795136',
            )

        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp({'id': '9999999'})):
            with self.assertRaises(RuntimeError):
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'wrong-project', 'tok', '4512117176795136'
                )

        err_404 = retry_sentry.urllib.error.HTTPError('u', 404, 'Not Found', {}, io.BytesIO(b''))
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_404):
            with self.assertRaises(RuntimeError):
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'missing-proj', 'tok', '4512117176795136'
                )

        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            aab = dist / 'unsigned.aab'
            map_bytes = b'com.envi.wispr.A -> a:\n'
            map_sha = hashlib.sha256(map_bytes).hexdigest()
            (dist / 'proguard-mapping.txt').write_bytes(map_bytes)
            with zipfile.ZipFile(aab, 'w') as zf:
                zf.writestr('base/assets/sentry-debug-meta.properties', f'io.sentry.ProguardUuids={self.UUID}\n')
                zf.writestr('BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map', map_bytes)
            receipt = {
                'commit': 'deadbeef',
                'version_code': 42,
                'version_name': '1.0.42',
                'sha256': hashlib.sha256(aab.read_bytes()).hexdigest(),
                'sentry_proguard_uuid': self.UUID,
                'sentry_dsn_project_id': '4512117176795136',
                'proguard_mapping_sha256': map_sha,
            }
            (dist / 'build.json').write_text(json.dumps(receipt))
            meta = retry_sentry.validate_and_extract_mapping(
                dist, 'unsigned_with_confirmed_uuid', 'deadbeef', 42, confirmed_proguard_uuid=self.UUID
            )
            self.assertEqual(meta['sentry_dsn_project_id'], '4512117176795136')

            del receipt['sentry_dsn_project_id']
            (dist / 'build.json').write_text(json.dumps(receipt))
            with mock.patch.dict(os.environ, {'TELEMETRY_SENTRY_DSN': 'https://abc@o0.ingest.sentry.io/4512117176795136'}):
                meta_env = retry_sentry.validate_and_extract_mapping(
                    dist, 'unsigned_with_confirmed_uuid', 'deadbeef', 42, confirmed_proguard_uuid=self.UUID
                )
            self.assertEqual(meta_env['sentry_dsn_project_id'], '4512117176795136')

        wrong_project_release = {
            'version': 'com.envi.wispr@0.4.0+42',
            'dateReleased': '2026-12-10T01:00:00Z',
            'projects': [{'id': 9999999, 'slug': 'other-project'}],
        }
        right_project_release = {
            'version': 'com.envi.wispr@0.4.0+42',
            'dateReleased': '2026-12-10T01:00:00Z',
            'projects': [{'id': 4512117176795136, 'slug': 'enviouswispr-android'}],
        }
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp(wrong_project_release)):
            self.assertFalse(
                retry_sentry.is_sentry_release_finalized(
                    None,
                    'envious-labs-llc',
                    'tok',
                    'com.envi.wispr@0.4.0+42',
                    project='enviouswispr-android',
                    expected_project_id='4512117176795136',
                )
            )
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp(right_project_release)):
            self.assertTrue(
                retry_sentry.is_sentry_release_finalized(
                    None,
                    'envious-labs-llc',
                    'tok',
                    'com.envi.wispr@0.4.0+42',
                    project='enviouswispr-android',
                    expected_project_id='4512117176795136',
                )
            )
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', return_value=make_resp(right_project_release)):
            self.assertTrue(
                retry_sentry.is_sentry_release_finalized(
                    None,
                    'envious-labs-llc',
                    'tok',
                    'com.envi.wispr@0.4.0+42',
                    project='4512117176795136',
                    expected_project_id='4512117176795136',
                )
            )

        err_403 = retry_sentry.urllib.error.HTTPError('u', 403, 'Forbidden', {}, io.BytesIO(b''))
        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=[err_403, make_resp([right_project_release])],
        ):
            self.assertEqual(
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136',
                ),
                '4512117176795136',
            )

        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=[err_403, make_resp([right_project_release])],
        ):
            with self.assertRaises(RuntimeError):
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'wrong-slug', 'tok', '4512117176795136',
                )

        # org:ci token with 0 releases refuses a slug without pre-upload proof, but accepts matching numeric DSN ID
        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=[err_403, make_resp([])],
        ):
            self.assertEqual(
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', '4512117176795136', 'tok', '4512117176795136',
                ),
                '4512117176795136',
            )

        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=[err_403, make_resp([]), make_resp([])],
        ):
            with self.assertRaises(retry_sentry.SentryConfigError) as fresh_ctx:
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136',
                )
            self.assertIn('Set SENTRY_PROJECT=4512117176795136', str(fresh_ctx.exception))

        dsym_hit = make_resp([{'debugId': self.UUID, 'symbolType': 'proguard', 'size': 2048}])
        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=[err_403, make_resp([]), make_resp([]), dsym_hit, dsym_hit],
        ):
            self.assertEqual(
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136',
                    debug_id=self.UUID,
                ),
                '4512117176795136',
            )

        seen_urls = []

        def record_and_return(side_effects):
            it = iter(side_effects)

            def _open(req, timeout=15):
                seen_urls.append(req.full_url)
                val = next(it)
                if isinstance(val, Exception):
                    raise val
                return val

            return _open

        with mock.patch.object(
            retry_sentry.urllib.request,
            'urlopen',
            side_effect=record_and_return([make_resp([]), dsym_hit]),
        ), mock.patch.object(retry_sentry.time, 'sleep'):
            self.assertTrue(
                retry_sentry.verify_proguard_mapping_available(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', self.UUID,
                    timeout_seconds=10, poll_interval=1, expected_project_id='4512117176795136',
                )
            )
        self.assertEqual(len(seen_urls), 2)
        self.assertTrue(all('/projects/envious-labs-llc/4512117176795136/files/dsyms/' in u for u in seen_urls))

        err_503 = retry_sentry.urllib.error.HTTPError('u', 503, 'Unavailable', {}, io.BytesIO(b''))
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_503):
            with self.assertRaises(RuntimeError) as ctx:
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136',
                )
            self.assertNotIsInstance(ctx.exception, retry_sentry.SentryConfigError)

        err_408 = retry_sentry.urllib.error.HTTPError('u', 408, 'Request Timeout', {}, io.BytesIO(b''))
        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_408):
            with self.assertRaises(RuntimeError) as ctx_408:
                retry_sentry.verify_sentry_project_matches_dsn(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', '4512117176795136',
                )
            self.assertNotIsInstance(ctx_408.exception, retry_sentry.SentryConfigError)

        with mock.patch.object(
            retry_sentry.urllib.request, 'urlopen', side_effect=[err_408, dsym_hit]
        ), mock.patch.object(retry_sentry.time, 'sleep'):
            self.assertTrue(
                retry_sentry.verify_proguard_mapping_available(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', self.UUID,
                    timeout_seconds=10, poll_interval=1, expected_project_id='4512117176795136',
                )
            )

        with mock.patch.object(retry_sentry.urllib.request, 'urlopen', side_effect=err_403):
            with self.assertRaises(retry_sentry.SentryConfigError):
                retry_sentry.verify_proguard_mapping_available(
                    None, 'envious-labs-llc', 'enviouswispr-android', 'tok', self.UUID,
                    expected_project_id='4512117176795136',
                )


if __name__ == '__main__':
    if '--unit-test' in sys.argv:
        sys.argv.remove('--unit-test')
        unittest.main()
    else:
        verify_release_test_results()
