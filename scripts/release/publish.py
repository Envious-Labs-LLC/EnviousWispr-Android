"""Sign one verified GitHub build and publish only to this app's internal track."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import time
from urllib.parse import quote
import xml.etree.ElementTree as ET
import zipfile

import google.auth
from google.auth.transport.requests import AuthorizedSession

PACKAGE = 'com.envi.wispr'
TRACK = 'internal'
PROJECT = 'ageless-domain-493017-j8'
CERTIFICATE = 'effeb59b8fbd6a4295bb732a58d43918e12c843bf57fa72a5ae258fd56d01184'
ROOT = f'https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}/edits'
RELEASES = f'https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}/tracks/{{track}}/releases'
DIST = Path('dist')
MAX_RELEASE_NOTES_CHARS = 500
# The commit's default, CANCEL_IN_REVIEW_AND_SUBMIT, cancels a production review in progress and resubmits
# everything with this tester build (#447). Refuse instead; the review keeps its place in Google's queue.
# https://developers.google.com/android-publisher/api-ref/rest/v3/edits/commit
COMMIT_QUERY = 'changesInReviewBehavior=ERROR_IF_IN_REVIEW'


def api_error(result):
    """Google's own refusal, short: the HTTP code plus the error's status and message. Never the request."""
    try:
        error = result.json().get('error', {})
        reason = ' '.join(str(part) for part in (error.get('status'), error.get('message')) if part)[:300]
    except Exception:
        reason = ''
    return f'HTTP {result.status_code}' + (f' {reason}' if reason else '')


def other_track_drafts(tracks):
    """Tracks other than ours holding a draft release: a commit would send it for review with this build (#447)."""
    return sorted({
        track.get('track', '?') for track in tracks if track.get('track') != TRACK
        for release in track.get('releases', []) if release.get('status') == 'draft'
    })


def unsent_releases(summaries):
    """Release summaries saved in Console as ready but not yet sent for review: a commit would send them (#447).

    Edit status cannot show this; a ready production release reads 'completed' there.
    https://developers.google.com/android-publisher/api-ref/rest/v3/applications.tracks.releases
    """
    return sorted({
        summary.get('track', '?') for summary in summaries
        if summary.get('releaseLifecycleState') == 'RELEASE_LIFECYCLE_STATE_NOT_SENT_FOR_REVIEW'
    })


def compiled_release_notes(version_name, receipt, artifact_path=None):
    """Validate the compiled What's New JSON from :app:testReleaseUnitTest against the bundle versionName."""
    if not version_name or not str(version_name).strip():
        raise RuntimeError('Bundle versionName is missing')
    path = (DIST / 'release-notes.json') if artifact_path is None else Path(artifact_path)
    if not path.is_file():
        raise RuntimeError('Compiled release-notes.json artifact is missing')
    artifact = json.loads(path.read_text(encoding='utf-8'))
    if artifact.get('version_name') != version_name or receipt.get('version_name') != version_name:
        raise RuntimeError('Compiled release notes version_name does not match the bundle manifest')
    notes = artifact.get('release_notes')
    if not isinstance(notes, str) or not notes.strip() or receipt.get('release_notes') != notes:
        raise RuntimeError('Compiled release notes text is missing or disagrees with build.json')
    lines = notes.split('\n')
    if any(not line.startswith('• ') or not line[2:].strip() for line in lines):
        raise RuntimeError('Compiled release notes must be non-empty bulleted lines')
    if '—' in notes or '–' in notes:
        raise RuntimeError('Compiled release notes contain an em or en dash')
    if len(notes) > MAX_RELEASE_NOTES_CHARS:
        raise RuntimeError(f'Compiled release notes exceed {MAX_RELEASE_NOTES_CHARS} characters')
    return notes


def release_confirmed(state, version, notes):
    """True when the track readback shows the committed version completed with matching en-US What's New text."""
    target = notes.replace('\r\n', '\n')
    for item in state.get('releases', []):
        if str(version) in item.get('versionCodes', []) and item.get('status') == 'completed':
            return any(
                note.get('language') == 'en-US' and (note.get('text') or '').replace('\r\n', '\n') == target
                for note in item.get('releaseNotes', [])
            )
    return False


def command(args, **kwargs):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, **kwargs)
    if result.returncode:
        raise RuntimeError(f'{args[0]} failed; output withheld to protect signing material')
    return result.stdout


def api(session, method, url, **kwargs):
    result = session.request(method, url, timeout=240, **kwargs)
    if not result.ok:
        raise RuntimeError(f'Google API {method} failed with {api_error(result)}')
    return result.json() if result.content else {}


def read_api(session, method, url, attempts=3, **kwargs):
    """A READ-ONLY call after the commit, retried a bounded number of times on any failure.

    The commit is already done when these run, so a transient 5xx on the verification edit or the track
    read-back (run 137, #390) must not turn a committed release red. Still fail closed: when every attempt
    fails, the last error propagates and the run is red, because publication is then unconfirmed.
    """
    for attempt in range(attempts):
        try:
            return api(session, method, url, **kwargs)
        except RuntimeError:
            if attempt == attempts - 1:
                raise
            time.sleep(5 * (attempt + 1))


DICTIONARY_LIBRARY = 'base/lib/arm64-v8a/libwispr_dictionary_tokenizer.so'
DICTIONARY_EXPORTS = tuple(f'Java_com_envi_wispr_dictionary_DictionaryTokenizer_{name}Native' for name in ('open', 'encode', 'close'))
# The later-use checker (:dictionary) and the edit judge (:dictionaryEdit, #589).
DICTIONARY_SERVICES = ('com.envi.wispr.dictionary.DictionaryEngineService', 'com.envi.wispr.dictionary.DictionaryEditService')
RUST_NOTICES = 'base/assets/THIRD_PARTY_NOTICES_RUST.txt'
SENTRY_DEBUG_META = 'base/assets/sentry-debug-meta.properties'
AAB_PROGUARD_MAP = 'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map'
SENTRY_UUID_RE = re.compile(r'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}')
PLAY_UNCOMPRESSED_DEX_LIMIT_BYTES = 10_000_000


def sum_aab_uncompressed_dex_bytes(source):
    """Return total uncompressed byte size across all *.dex entries in an AAB."""
    with zipfile.ZipFile(source) as bundle:
        return sum(info.file_size for info in bundle.infolist() if info.filename.endswith('.dex'))


def read_aab_sentry_metadata(source, expected_uuid, expected_map_sha256):
    """Verify AAB carries exact one-line base/assets/sentry-debug-meta.properties UUID and proguard.map SHA-256."""
    if not SENTRY_UUID_RE.fullmatch(expected_uuid):
        raise RuntimeError(f'Invalid expected Sentry UUID: {expected_uuid!r}')
    expected_meta = f'io.sentry.ProguardUuids={expected_uuid}\n'
    with zipfile.ZipFile(source) as bundle:
        names = set(bundle.namelist())
        if SENTRY_DEBUG_META not in names:
            raise RuntimeError(f'Missing {SENTRY_DEBUG_META} in {source}')
        if AAB_PROGUARD_MAP not in names:
            raise RuntimeError(f'Missing {AAB_PROGUARD_MAP} in {source}')
        meta_text = bundle.read(SENTRY_DEBUG_META).decode('utf-8')
        if meta_text != expected_meta:
            raise RuntimeError(f'{SENTRY_DEBUG_META} mismatch: expected exact {expected_meta!r}, got {meta_text!r}')
        map_bytes = bundle.read(AAB_PROGUARD_MAP)
        map_sha256 = hashlib.sha256(map_bytes).hexdigest()
        if map_sha256 != expected_map_sha256:
            raise RuntimeError(f'{AAB_PROGUARD_MAP} SHA-256 mismatch: expected {expected_map_sha256}, got {map_sha256}')
        return expected_uuid, map_sha256, map_bytes


def require_dictionary_library(source):
    """#574 Play route E6: the word reader is in the bundle with its three JNI entry points (runs without bundletool)."""
    with zipfile.ZipFile(source) as bundle:
        if DICTIONARY_LIBRARY not in bundle.namelist():
            raise RuntimeError('The dictionary word reader is missing from the bundle')
        if RUST_NOTICES not in bundle.namelist() or b'tokenizers ' not in bundle.read(RUST_NOTICES):
            raise RuntimeError('The word reader ships without its Rust crate notices')
        data = bundle.read(DICTIONARY_LIBRARY)
    missing = [name for name in DICTIONARY_EXPORTS if name.encode() + b'\0' not in data]
    if missing:
        raise RuntimeError('The dictionary word reader lacks ' + ', '.join(missing))


def require_dictionary_service(root, learning):
    """Each packaged dictionary service is enabled exactly when the build receipt says learning is on."""
    android = '{http://schemas.android.com/apk/res/android}'
    for name in DICTIONARY_SERVICES:
        services = [s for s in root.iter('service') if s.get(android + 'name') == name]
        if len(services) != 1:
            raise RuntimeError('The bundle must declare each dictionary service once')
        if services[0].get(android + 'enabled', 'true') != ('true' if learning else 'false'):
            raise RuntimeError('A dictionary service state does not match the build receipt')


def resolve_bundletool_jar():
    """Return local bundletool.jar path from BUNDLETOOL_JAR or CI RUNNER_TEMP."""
    explicit = os.environ.get('BUNDLETOOL_JAR')
    if explicit:
        return explicit
    runner_temp = os.environ.get('RUNNER_TEMP')
    if runner_temp:
        return str(Path(runner_temp) / 'bundletool.jar')
    raise RuntimeError('Set BUNDLETOOL_JAR or RUNNER_TEMP pointing to bundletool.jar')


def require_bundle(source, version, dictionary_learning):
    tool = resolve_bundletool_jar()
    command(['java', '-jar', tool, 'validate', '--bundle=' + str(source)])
    root = ET.fromstring(command(['java', '-jar', tool, 'dump', 'manifest', '--bundle=' + str(source), '--module=base']))
    android = '{http://schemas.android.com/apk/res/android}'
    app = root.find('application')
    version_name = (root.get(android + 'versionName') or '').strip()
    if root.get('package') != PACKAGE or root.get(android + 'versionCode') != str(version) or not version_name:
        raise RuntimeError('Bundle identity does not match the pushed build')
    if app is None or app.get(android + 'debuggable', 'false') != 'false':
        raise RuntimeError('A debug bundle cannot be published')
    require_dictionary_service(root, dictionary_learning)
    require_dictionary_library(source)
    hosts = 0
    with zipfile.ZipFile(source) as bundle:
        for name in bundle.namelist():
            if not name.endswith('.so'):
                continue
            data = bundle.read(name)
            if data[:4] != b'\x7fELF':
                continue
            machine = struct.unpack_from('<H', data, 18)[0]
            if data[4] == 1 and machine == 164:  # Hexagon DSP data, not an Android host library.
                continue
            if data[4] != 2 or machine != 183 or data[5] != 1:
                raise RuntimeError('Unexpected native library architecture')
            hosts += 1
            offset = struct.unpack_from('<Q', data, 32)[0]
            size, count = struct.unpack_from('<HH', data, 54)
            for index in range(count):
                position = offset + index * size
                if struct.unpack_from('<I', data, position)[0] == 1:
                    alignment = struct.unpack_from('<Q', data, position + 48)[0]
                    if alignment < 16384:
                        raise RuntimeError('Native library fails 16 KB alignment')
    if hosts == 0:
        raise RuntimeError('No Android native libraries found')
    return version_name


def sign(source, output, material):
    with tempfile.TemporaryDirectory(prefix='play-signing-', dir=os.environ['RUNNER_TEMP']) as directory:
        key = Path(directory) / 'upload.p12'
        key.write_bytes(base64.b64decode(material['keystore_base64'], validate=True))
        key.chmod(0o600)
        env = dict(os.environ, EW_UPLOAD_PASSWORD=material['password'])
        alias = material['alias']
        cert = command(['keytool', '-exportcert', '-keystore', str(key), '-storepass:env', 'EW_UPLOAD_PASSWORD', '-alias', alias], env=env)
        if hashlib.sha256(cert).hexdigest() != CERTIFICATE:
            raise RuntimeError('Wrong upload key')
        if output.exists():
            raise RuntimeError('Signed output already exists')
        command(['jarsigner', '-keystore', str(key), '-storepass:env', 'EW_UPLOAD_PASSWORD', '-keypass:env', 'EW_UPLOAD_PASSWORD', '-sigalg', 'SHA256withRSA', '-digestalg', 'SHA-256', '-signedjar', str(output), str(source), alias], env=env)
        if b'jar verified.' not in command(['jarsigner', '-verify', str(output)]):
            raise RuntimeError('Signature verification failed')
        with zipfile.ZipFile(source) as before, zipfile.ZipFile(output) as after:
            if any(before.read(name) != after.read(name) for name in before.namelist()):
                raise RuntimeError('Signing changed the bundle payload')


def validate_unsigned_dist(expected_commit, expected_version_code):
    """Validate dist/build.json, unsigned.aab, proguard-mapping.txt, and release notes."""
    receipt = json.loads((DIST / 'build.json').read_text())
    source = DIST / 'unsigned.aab'
    version = int(receipt['version_code'])
    if receipt['commit'] != expected_commit or version != int(expected_version_code):
        raise RuntimeError('Artifact does not belong to this workflow run')
    if hashlib.sha256(source.read_bytes()).hexdigest() != receipt['sha256']:
        raise RuntimeError('Unsigned artifact changed')
    if not isinstance(receipt.get('dictionary_learning'), bool):
        raise RuntimeError('The build receipt must record dictionaryLearning')
    expected_uuid = receipt.get('sentry_proguard_uuid')
    mapping_path = DIST / 'proguard-mapping.txt'
    if not expected_uuid or not mapping_path.is_file():
        raise RuntimeError('Build receipt or dist/proguard-mapping.txt is missing Sentry ProGuard metadata')
    expected_map_sha256 = hashlib.sha256(mapping_path.read_bytes()).hexdigest()
    if receipt.get('proguard_mapping_sha256') and receipt['proguard_mapping_sha256'] != expected_map_sha256:
        raise RuntimeError('Build receipt proguard_mapping_sha256 does not match dist/proguard-mapping.txt')
    read_aab_sentry_metadata(source, expected_uuid, expected_map_sha256)
    uncompressed_dex_bytes = sum_aab_uncompressed_dex_bytes(source)
    if uncompressed_dex_bytes <= 0 or uncompressed_dex_bytes >= PLAY_UNCOMPRESSED_DEX_LIMIT_BYTES:
        raise RuntimeError(f'AAB uncompressed DEX {uncompressed_dex_bytes} violates >0 and <{PLAY_UNCOMPRESSED_DEX_LIMIT_BYTES} limit')
    version_name = require_bundle(source, version, receipt['dictionary_learning'])
    notes = compiled_release_notes(version_name, receipt)
    return receipt, source, version, version_name, notes, expected_uuid, expected_map_sha256


def release_summary_confirmed(summaries, version, expected_commit):
    """True when edit-less track release summaries confirm this commit's version is published."""
    expected_name = f'Internal build {version} ({expected_commit[:7]})'
    for summary in summaries:
        if summary.get('releaseLifecycleState') != 'RELEASE_LIFECYCLE_STATE_PUBLISHED':
            continue
        name = summary.get('releaseName')
        if name and name != expected_name:
            continue
        artifacts = summary.get('activeArtifacts', [])
        if any(int(a['versionCode']) == int(version) for a in artifacts if a.get('versionCode') is not None):
            return True
    return False


def verify_track_release_published_editless(session, version, expected_commit):
    """Verify track publication via edit-less GET tracks/{track}/releases (never invalidates active edits)."""
    summaries = read_api(session, 'GET', RELEASES.format(track=quote(TRACK, safe=''))).get('releases', [])
    return release_summary_confirmed(summaries, version, expected_commit)


def verify_track_release_confirmed(session, version, notes):
    """Read-only verification edit against Google Play internal track without mutating releases."""
    verification = read_api(session, 'POST', ROOT, json={})['id']
    try:
        state = read_api(session, 'GET', f'{ROOT}/{verification}/tracks/{TRACK}')
        return release_confirmed(state, version, notes)
    finally:
        # Best effort, like the main edit's cleanup below: the verification edit is read-only, and a 5xx on
        # its delete (run 137, 2026-09-30: HTTP 503) must not turn a confirmed publication into a failure (#390).
        try:
            api(session, 'DELETE', f'{ROOT}/{verification}')
        except Exception:
            pass


def verify_published_only(expected_commit, expected_version_code):
    """Verify an already-published version exists on Google Play without opening edits or republishing."""
    if os.environ.get('GITHUB_REPOSITORY') != 'Envious-Labs-LLC/EnviousWispr-Android' or os.environ.get('GITHUB_REF') != 'refs/heads/internal-testing':
        raise RuntimeError('Play verification is restricted to the internal-testing branch')
    receipt, _, version, version_name, notes, expected_uuid, expected_map_sha256 = validate_unsigned_dist(
        expected_commit, expected_version_code
    )
    credentials, _ = google.auth.default(scopes=['https://www.googleapis.com/auth/androidpublisher'])
    session = AuthorizedSession(credentials)
    if not verify_track_release_published_editless(session, version, expected_commit):
        raise RuntimeError(f'Version {version} is not confirmed as published on Google Play internal track; refusing Sentry recovery')
    verified = dict(
        receipt,
        package=PACKAGE,
        track=TRACK,
        version_name=version_name,
        release_notes=notes,
        sentry_proguard_uuid=expected_uuid,
        proguard_mapping_sha256=expected_map_sha256,
        status='completed',
    )
    (DIST / 'verified-published.json').write_text(json.dumps(verified, indent=2) + '\n')
    print(f'Verified existing {PACKAGE} version {version} ({version_name}) on Google Play internal testing')


def main():
    parser = argparse.ArgumentParser(description='Publish or verify internal testing bundle')
    parser.add_argument('--verify-only', action='store_true', help='Read-only Play verification for Sentry recovery')
    args = parser.parse_args()
    os.umask(0o077)
    if args.verify_only:
        verify_published_only(os.environ['EXPECTED_COMMIT'], int(os.environ['EXPECTED_VERSION_CODE']))
        return
    if os.environ.get('GITHUB_REPOSITORY') != 'Envious-Labs-LLC/EnviousWispr-Android' or os.environ.get('GITHUB_REF') != 'refs/heads/internal-testing':
        raise RuntimeError('Publishing is restricted to the internal-testing branch')
    receipt, source, version, version_name, notes, expected_uuid, expected_map_sha256 = validate_unsigned_dist(
        os.environ['GITHUB_SHA'], int(os.environ['GITHUB_RUN_NUMBER']) + 100
    )
    signed = DIST / 'signed.aab'
    credentials, _ = google.auth.default(scopes=['https://www.googleapis.com/auth/cloud-platform', 'https://www.googleapis.com/auth/androidpublisher'])
    session = AuthorizedSession(credentials)
    edit = api(session, 'POST', ROOT, json={})['id']
    committed = False
    try:
        tracks = api(session, 'GET', f'{ROOT}/{edit}/tracks').get('tracks', [])
        codes = [int(code) for track in tracks for release in track.get('releases', []) for code in release.get('versionCodes', [])]
        if codes and version <= max(codes):
            raise RuntimeError('Stale version code; push a new run, do not rerun an old publication')
        drafts = other_track_drafts(tracks)
        if drafts:
            raise RuntimeError(f'Draft release on {", ".join(drafts)}; publishing would send it for review. Resolve it in Play Console first')
        others = sorted({track['track'] for track in tracks if track.get('track') and track['track'] != TRACK})
        summaries = [summary for name in others for summary in api(session, 'GET', RELEASES.format(track=quote(name, safe=''))).get('releases', [])]
        unsent = unsent_releases(summaries)
        if unsent:
            raise RuntimeError(f'Release on {", ".join(unsent)} is ready but not sent for review; publishing would send it. Resolve it in Play Console first')
        secret = api(session, 'GET', f'https://secretmanager.googleapis.com/v1/projects/{PROJECT}/secrets/enviouswispr-android-upload-signing/versions/latest:access')
        material = json.loads(base64.b64decode(secret['payload']['data'], validate=True))
        sign(source, signed, material)
        del material, secret
        read_aab_sentry_metadata(signed, expected_uuid, expected_map_sha256)
        signed_hash = hashlib.sha256(signed.read_bytes()).hexdigest()
        upload = f'https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/{PACKAGE}/edits/{edit}/bundles?uploadType=media'
        with signed.open('rb') as stream:
            result = api(session, 'POST', upload, data=stream, headers={'Content-Type': 'application/octet-stream'})
        if int(result['versionCode']) != version or result['sha256'].lower() != signed_hash:
            raise RuntimeError('Uploaded bundle differs from the signed artifact')
        release = {
            'name': f'Internal build {version} ({receipt["commit"][:7]})',
            'versionCodes': [str(version)],
            'status': 'completed',
            'releaseNotes': [{'language': 'en-US', 'text': notes}],
        }
        api(session, 'PUT', f'{ROOT}/{edit}/tracks/{TRACK}', json={'track': TRACK, 'releases': [release]})
        api(session, 'POST', f'{ROOT}/{edit}:validate')
        # A lost response may still have committed. Reconcile through a new edit, never retry blindly; keep the
        # refusal so an unconfirmed publication says why (a review in progress reads as Google's own reason).
        commit_error = ''
        try:
            api(session, 'POST', f'{ROOT}/{edit}:commit?{COMMIT_QUERY}')
        except Exception as error:
            commit_error = str(error)
        committed = verify_track_release_confirmed(session, version, notes)
        if not committed:
            reason = f' (commit: {commit_error})' if commit_error else ''
            raise RuntimeError(f'Publication not confirmed{reason}; inspect Play before retrying')
        published = dict(
            receipt,
            package=PACKAGE,
            track=TRACK,
            version_name=version_name,
            release_notes=notes,
            signed_sha256=signed_hash,
            published_at=time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
            status='completed',
        )
        (DIST / 'published.json').write_text(json.dumps(published, indent=2) + '\n')
        print(f'Confirmed {PACKAGE} version {version} ({version_name}) on Google Play internal testing')
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as summary:
            summary.write(
                f'Published internal test build **{version}** ({version_name}) from {receipt["commit"]}.\n\n'
                f'Signed SHA256: {signed_hash}\n\n'
                f"What's New (en-US, copy and verify on Console production promotion):\n{notes}\n"
            )
    finally:
        if not committed:
            # Deleting an uncommitted edit is cleanup. A committed edit no longer exists.
            try:
                api(session, 'DELETE', f'{ROOT}/{edit}')
            except Exception:
                pass


if __name__ == '__main__':
    main()
