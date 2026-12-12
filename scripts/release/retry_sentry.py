"""Retry Sentry ProGuard mapping upload and release finalization for a Play internal build without touching Play."""
import argparse
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

DEFAULT_REPO = 'Envious-Labs-LLC/EnviousWispr-Android'
WORKFLOW_PATH = '.github/workflows/play-internal.yml'
PLAY_BRANCH = 'internal-testing'
SENTRY_CLI_VERSION = '3.5.1'
SENTRY_CLI_LINUX_URL = f'https://downloads.sentry-cdn.com/sentry-cli/{SENTRY_CLI_VERSION}/sentry-cli-Linux-x86_64'
SENTRY_CLI_LINUX_SHA256 = '50a1618336cdbb908e5559d6b941f3aa0ef5f341abeca08de40ed8c0070450b4'
UUID_RE = re.compile(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')


def load_publish_module():
    """Import scripts/release/publish.py cleanly (Play auth imports are inside main())."""
    release_dir = str(Path(__file__).resolve().parent)
    if release_dir not in sys.path:
        sys.path.insert(0, release_dir)
    import publish
    return publish


def github_get_json(url, token):
    """Fetch JSON from GitHub REST API with bounded timeout."""
    headers = {'Authorization': f'Bearer {token}', 'Accept': 'application/vnd.github+json'}
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode('utf-8'))


def select_recovery_plan(jobs, artifacts, prefer_unsigned_artifact_id=False):
    """Pick recovery mode: published_bundle > published_receipt > unsigned_with_confirmed_uuid."""
    if not any(j.get('name') == 'build' and j.get('conclusion') == 'success' for j in jobs):
        raise RuntimeError('Source run lacks a successful build job')
    live = {a.get('name') for a in artifacts if not a.get('expired')}
    if not prefer_unsigned_artifact_id and 'published-play-bundle' in live:
        return 'published_bundle'
    if 'published-play-receipt' in live and 'unsigned-play-bundle' in live:
        return 'published_receipt'
    if 'unsigned-play-bundle' in live:
        return 'unsigned_with_confirmed_uuid'
    raise RuntimeError('Source run has no usable non-expired play bundle or receipt artifacts')


def verify_source_run(repo, run_id, token, artifact_id=''):
    """Validate that run_id is a push run on internal-testing and compute expected provenance."""
    if not re.fullmatch(r'[0-9]+', str(run_id)):
        raise RuntimeError(f'source_run_id must be a numeric workflow run ID (got {run_id!r})')
    run = github_get_json(f'https://api.github.com/repos/{repo}/actions/runs/{run_id}', token)
    if run.get('path') != WORKFLOW_PATH or run.get('event') != 'push' or run.get('head_branch') != PLAY_BRANCH:
        raise RuntimeError(
            f"Invalid source run {run_id}: path={run.get('path')} event={run.get('event')} branch={run.get('head_branch')}"
        )
    jobs = github_get_json(f'https://api.github.com/repos/{repo}/actions/runs/{run_id}/jobs?filter=all&per_page=100', token).get('jobs', [])
    artifacts = github_get_json(f'https://api.github.com/repos/{repo}/actions/runs/{run_id}/artifacts?per_page=100', token).get('artifacts', [])
    if artifact_id:
        if not re.fullmatch(r'[0-9]+', str(artifact_id)):
            raise RuntimeError(f'artifact_id must be numeric (got {artifact_id!r})')
        if not any(
            str(a.get('id')) == str(artifact_id) and a.get('name') == 'unsigned-play-bundle' and not a.get('expired')
            for a in artifacts
        ):
            raise RuntimeError(
                f'Artifact {artifact_id} is not a non-expired unsigned-play-bundle belonging to source run {run_id}'
            )
    plan = select_recovery_plan(jobs, artifacts, prefer_unsigned_artifact_id=bool(artifact_id))
    publish_job = next((j for j in jobs if j.get('name') == 'publish'), {})
    fallback_released_at = publish_job.get('completed_at') or run.get('updated_at') or ''
    return plan, run['head_sha'], int(run['run_number']) + 100, fallback_released_at


def validate_and_extract_mapping(
    dist_dir,
    plan,
    expected_commit,
    expected_version_code,
    fallback_released_at='',
    confirmed_proguard_uuid='',
    play_confirmed_at='',
):
    """Validate receipt/UUID parity and AAB mapping metadata, then write dist/proguard-mapping.txt."""
    publish = load_publish_module()
    dist = Path(dist_dir).resolve()
    confirmed = (confirmed_proguard_uuid or '').strip()
    if confirmed and not UUID_RE.fullmatch(confirmed):
        raise RuntimeError(f'confirmed_proguard_uuid must be a lowercase UUID (got {confirmed!r})')

    if plan == 'published_bundle':
        receipt_path = dist / 'published.json'
        aab_path = dist / 'signed.aab'
    elif plan == 'published_receipt':
        receipt_path = dist / 'published.json'
        aab_path = dist / 'unsigned.aab'
    elif plan == 'unsigned_with_confirmed_uuid':
        if not confirmed:
            raise RuntimeError(
                'No published-play-bundle or published-play-receipt exists for this run; supply '
                'confirmed_proguard_uuid from the publish job pre-commit identity summary/logs (never guess across reruns).'
            )
        receipt_path = dist / 'build.json'
        aab_path = dist / 'unsigned.aab'
    else:
        raise RuntimeError(f'Unknown recovery plan: {plan}')

    receipt = json.loads(receipt_path.read_text(encoding='utf-8'))
    if plan in ('published_bundle', 'published_receipt') and receipt.get('status') != 'completed':
        raise RuntimeError(f'{receipt_path.name} status is not completed')
    if receipt.get('commit') != expected_commit or int(receipt['version_code']) != int(expected_version_code):
        raise RuntimeError(f'{receipt_path.name} provenance does not match verified source run')
    if plan == 'published_bundle':
        signed_sha = hashlib.sha256(aab_path.read_bytes()).hexdigest()
        if not receipt.get('signed_sha256') or signed_sha != receipt['signed_sha256']:
            raise RuntimeError(f'signed.aab SHA-256 does not match {receipt_path.name} signed_sha256')
    elif plan in ('published_receipt', 'unsigned_with_confirmed_uuid'):
        unsigned_sha = hashlib.sha256(aab_path.read_bytes()).hexdigest()
        if not receipt.get('sha256') or unsigned_sha != receipt['sha256']:
            raise RuntimeError(f'unsigned.aab SHA-256 does not match {receipt_path.name} sha256')

    uuid_val = receipt['sentry_proguard_uuid']
    if confirmed and uuid_val != confirmed:
        raise RuntimeError(
            f'Confirmed Play UUID ({confirmed}) does not match artifact sentry_proguard_uuid ({uuid_val}); refusing wrong-build upload'
        )
    if plan == 'unsigned_with_confirmed_uuid':
        mapping_file = dist / 'proguard-mapping.txt'
        if not mapping_file.is_file():
            raise RuntimeError('dist/proguard-mapping.txt missing in unsigned-play-bundle')
        mapping_sha = hashlib.sha256(mapping_file.read_bytes()).hexdigest()
        if receipt.get('proguard_mapping_sha256') and receipt['proguard_mapping_sha256'] != mapping_sha:
            raise RuntimeError('build.json proguard_mapping_sha256 does not match dist/proguard-mapping.txt')
    else:
        mapping_sha = receipt['proguard_mapping_sha256']

    _, _, map_bytes = publish.read_aab_sentry_metadata(aab_path, uuid_val, mapping_sha)
    (dist / 'proguard-mapping.txt').write_bytes(map_bytes)

    released_at = ''
    can_finalize = False
    confirmed_play_time = (play_confirmed_at or '').strip()
    if plan in ('published_bundle', 'published_receipt'):
        can_finalize = True
        released_at = str(receipt.get('published_at') or fallback_released_at or '').strip()
    elif confirmed_play_time:
        can_finalize = True
        released_at = confirmed_play_time
    if released_at and not re.fullmatch(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z', released_at):
        raise RuntimeError(f'Malformed release timestamp: {released_at}')
    version_name = str(receipt.get('version_name') or '').strip()
    if not version_name and (dist / 'release-notes.json').is_file():
        version_name = str(json.loads((dist / 'release-notes.json').read_text(encoding='utf-8')).get('version_name') or '').strip()
    if not version_name:
        raise RuntimeError(f'{receipt_path.name} missing version_name')
    expected_project_id = str(receipt.get('sentry_dsn_project_id') or '').strip()
    if not expected_project_id and os.environ.get('TELEMETRY_SENTRY_DSN'):
        expected_project_id = parse_sentry_dsn_project_id(os.environ['TELEMETRY_SENTRY_DSN'])
    return {
        'sentry_proguard_uuid': uuid_val,
        'sentry_dsn_project_id': expected_project_id,
        'version_name': version_name,
        'version_code': str(receipt['version_code']),
        'build_commit': receipt['commit'],
        'released_at': released_at,
        'can_finalize': can_finalize,
    }


class SentryConfigError(RuntimeError):
    """Definitive Sentry configuration, authentication, permission, or project mismatch error."""


def _is_definitive_http_error(code):
    return 400 <= code < 500 and code not in (408, 429)


def parse_sentry_dsn_project_id(dsn):
    """Extract the trailing numeric Sentry project ID from TELEMETRY_SENTRY_DSN."""
    value = (dsn or '').strip()
    if not value:
        raise SentryConfigError('TELEMETRY_SENTRY_DSN is empty; cannot verify Sentry project ID')
    parsed = urllib.parse.urlparse(value)
    project_id = parsed.path.strip('/').rsplit('/', 1)[-1]
    if (
        parsed.scheme not in ('http', 'https')
        or not parsed.hostname
        or not (parsed.username or '').strip()
        or not re.fullmatch(r'[0-9]+', project_id)
    ):
        raise SentryConfigError('Malformed Sentry DSN (expected https://<key>@<host>/<numeric_project_id>)')
    return project_id


def _sentry_get_json(url, token, timeout=15):
    req = urllib.request.Request(
        url,
        headers={'Authorization': f'Bearer {token}', 'Accept': 'application/json'},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode('utf-8'))


def _find_proguard_mapping(sentry_url, org, project_id_or_slug, token, expected_uuid):
    base = (sentry_url or 'https://sentry.io').rstrip('/')
    quoted_org = urllib.parse.quote(org, safe='')
    quoted_proj = urllib.parse.quote(str(project_id_or_slug), safe='')
    quoted_uuid = urllib.parse.quote(expected_uuid, safe='')
    url = f'{base}/api/0/projects/{quoted_org}/{quoted_proj}/files/dsyms/?debug_id={quoted_uuid}&file_formats=proguard'
    payload = _sentry_get_json(url, token, timeout=15)
    target = expected_uuid.lower()
    return isinstance(payload, list) and any(
        isinstance(item, dict)
        and (item.get('debugId') or item.get('uuid') or '').lower() == target
        and item.get('symbolType') == 'proguard'
        and int(item.get('size', 1)) > 0
        for item in payload
    )


def verify_sentry_project_matches_dsn(
    sentry_url,
    org,
    project,
    token,
    expected_project_id,
    debug_id='',
):
    """Verify SENTRY_ORG/SENTRY_PROJECT matches expected_project_id before uploading or finalizing."""
    expected = str(expected_project_id or '').strip()
    if not re.fullmatch(r'[0-9]+', expected):
        raise SentryConfigError(f'Invalid expected Sentry project ID: {expected!r}')
    base = (sentry_url or 'https://sentry.io').rstrip('/')
    quoted_org = urllib.parse.quote(org, safe='')
    quoted_proj = urllib.parse.quote(project, safe='')
    try:
        payload = _sentry_get_json(f'{base}/api/0/projects/{quoted_org}/{quoted_proj}/', token, timeout=15)
    except urllib.error.HTTPError as exc:
        if exc.code != 403:
            err_cls = SentryConfigError if _is_definitive_http_error(exc.code) else RuntimeError
            raise err_cls(f'Sentry project lookup failed for {org}/{project} with HTTP {exc.code}') from exc
        # Standard CI tokens scoped to `org:ci` lack `project:read` on `/projects/{org}/{project}/`.
        # Fall back to `org:ci`-compatible `/projects/{org}/{id_or_slug}/releases/` and `/files/dsyms/`.
        quoted_expected = urllib.parse.quote(expected, safe='')
        try:
            expected_releases = _sentry_get_json(
                f'{base}/api/0/projects/{quoted_org}/{quoted_expected}/releases/?per_page=5',
                token,
                timeout=15,
            )
        except urllib.error.HTTPError as rel_exc:
            err_cls = SentryConfigError if _is_definitive_http_error(rel_exc.code) else RuntimeError
            raise err_cls(
                f'Sentry DSN project lookup failed for {org}/{expected} with HTTP {rel_exc.code}'
            ) from rel_exc
        if isinstance(expected_releases, list):
            for release in expected_releases:
                for item in (release.get('projects') or []) if isinstance(release, dict) else []:
                    if isinstance(item, dict) and str(item.get('id') or '').strip() == expected:
                        actual_slug = str(item.get('slug') or '').strip()
                        if project != expected and actual_slug and actual_slug != project:
                            raise SentryConfigError(
                                f'Sentry project mismatch: DSN project id {expected} has slug {actual_slug!r}, '
                                f'not SENTRY_PROJECT={project!r}'
                            )
                        return expected
            if project == expected:
                return expected

        try:
            proj_releases = _sentry_get_json(
                f'{base}/api/0/projects/{quoted_org}/{quoted_proj}/releases/?per_page=5',
                token,
                timeout=15,
            )
        except urllib.error.HTTPError as proj_rel_exc:
            err_cls = SentryConfigError if _is_definitive_http_error(proj_rel_exc.code) else RuntimeError
            raise err_cls(
                f'Sentry project releases lookup failed for {org}/{project} with HTTP {proj_rel_exc.code}'
            ) from proj_rel_exc
        if isinstance(proj_releases, list):
            for release in proj_releases:
                for item in (release.get('projects') or []) if isinstance(release, dict) else []:
                    if isinstance(item, dict) and (item.get('slug') == project or project == expected):
                        actual_id = str(item.get('id') or '').strip()
                        if actual_id and actual_id != expected:
                            raise SentryConfigError(
                                f'Sentry project mismatch: {org}/{project} has project id {actual_id}, '
                                f'but app TELEMETRY_SENTRY_DSN targets project id {expected}'
                            )
                        if actual_id == expected:
                            return expected
            if project == expected:
                return expected

        if debug_id:
            try:
                on_expected = _find_proguard_mapping(sentry_url, org, expected, token, debug_id)
                on_project = (
                    on_expected
                    if project == expected
                    else _find_proguard_mapping(sentry_url, org, project, token, debug_id)
                )
            except urllib.error.HTTPError as dsym_exc:
                err_cls = SentryConfigError if _is_definitive_http_error(dsym_exc.code) else RuntimeError
                raise err_cls(
                    f'Sentry debug-file check failed during project verification with HTTP {dsym_exc.code}'
                ) from dsym_exc
            if on_expected and on_project:
                return expected
            if on_project and not on_expected:
                raise SentryConfigError(
                    f'Sentry project mismatch: ProGuard mapping {debug_id} is on {org}/{project}, '
                    f'not DSN project id {expected}'
                )

        raise SentryConfigError(
            f'Cannot verify {org}/{project} matches DSN project id {expected} before continuing: '
            f'token returned HTTP 403 on project lookup and no prior release exists on {org}/{expected}. '
            f'Set SENTRY_PROJECT={expected} (the numeric project ID matching TELEMETRY_SENTRY_DSN) for an '
            f'org:ci token on a fresh Sentry project, grant project:read to SENTRY_AUTH_TOKEN, or create '
            f'an initial release on {org}/{expected}.'
        )
    actual = str(payload.get('id') or '').strip() if isinstance(payload, dict) else ''
    if actual != expected:
        raise SentryConfigError(
            f'Sentry project mismatch: {org}/{project} has project id {actual or "<missing>"}, '
            f'but app TELEMETRY_SENTRY_DSN targets project id {expected}'
        )
    return actual


def is_sentry_release_finalized(
    sentry_url,
    org,
    token,
    release,
    project=None,
    expected_project_id=None,
):
    """Query Sentry REST API to determine whether dateReleased is already recorded for release on the target project."""
    base = (sentry_url or 'https://sentry.io').rstrip('/')
    quoted_org = urllib.parse.quote(org, safe='')
    quoted_rel = urllib.parse.quote(release, safe='')
    req = urllib.request.Request(
        f'{base}/api/0/organizations/{quoted_org}/releases/{quoted_rel}/',
        headers={'Authorization': f'Bearer {token}', 'Accept': 'application/json'},
    )
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            payload = json.loads(resp.read().decode('utf-8'))
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return False
        raise RuntimeError(f'Sentry release lookup failed with HTTP {exc.code}') from exc
    if not isinstance(payload, dict) or not payload.get('dateReleased'):
        return False
    if project or expected_project_id:
        expected_id = str(expected_project_id or '').strip()
        projects = payload.get('projects')
        if not isinstance(projects, list):
            return False
        if not any(
            isinstance(item, dict)
            and (
                not project
                or (str(item.get('id') or '').strip() == str(project) if re.fullmatch(r'[0-9]+', str(project)) else item.get('slug') == project)
            )
            and (not expected_id or str(item.get('id') or '').strip() == expected_id)
            for item in projects
        ):
            return False
    return True


def verify_proguard_mapping_available(
    sentry_url,
    org,
    project,
    token,
    expected_uuid,
    timeout_seconds=45,
    poll_interval=3,
    expected_project_id='',
):
    """Poll Sentry's project debug files endpoint until expected_uuid is available as proguard on the target project."""
    target_project = str(expected_project_id or '').strip() or project
    deadline = time.monotonic() + max(0, timeout_seconds)
    last_error = ''
    while True:
        try:
            if _find_proguard_mapping(sentry_url, org, target_project, token, expected_uuid):
                return True
            last_error = 'mapping not yet indexed by Sentry'
        except urllib.error.HTTPError as exc:
            if _is_definitive_http_error(exc.code):
                raise SentryConfigError(f'Sentry debug-file verification failed with HTTP {exc.code}') from exc
            last_error = f'HTTP {exc.code}'
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
            last_error = str(exc)

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise RuntimeError(
                f'Sentry did not confirm ProGuard mapping UUID {expected_uuid} within {timeout_seconds}s ({last_error})'
            )
        time.sleep(min(poll_interval, remaining))


def resolve_gh_token():
    """Return GH_TOKEN/GITHUB_TOKEN from env or active gh CLI session."""
    token = os.environ.get('GH_TOKEN') or os.environ.get('GITHUB_TOKEN')
    if token:
        return token.strip()
    if shutil.which('gh'):
        out = subprocess.check_output(['gh', 'auth', 'token'], text=True).strip()
        if out:
            return out
    raise RuntimeError('Set GH_TOKEN/GITHUB_TOKEN or sign in with gh auth login')


def _download_verified(url, dest, expected_sha256):
    """Download url into private dest path and verify SHA-256 before returning."""
    req = urllib.request.Request(url, headers={'User-Agent': 'enviouswispr-retry-sentry'})
    with urllib.request.urlopen(req, timeout=60) as resp:
        payload = resp.read()
    actual = hashlib.sha256(payload).hexdigest()
    if actual != expected_sha256:
        raise RuntimeError(f'Downloaded {Path(url).name} SHA-256 mismatch: {actual}')
    dest.write_bytes(payload)
    return str(dest)


def resolve_sentry_cli(private_dir, explicit=None):
    """Locate local sentry-cli or download the pinned Linux x86_64 binary into private_dir."""
    candidate = explicit or os.environ.get('SENTRY_CLI_BIN') or shutil.which('sentry-cli')
    if candidate:
        return candidate
    if sys.platform.startswith('linux'):
        dest = Path(private_dir) / 'sentry-cli'
        _download_verified(SENTRY_CLI_LINUX_URL, dest, SENTRY_CLI_LINUX_SHA256)
        dest.chmod(0o755)
        return str(dest)
    raise RuntimeError('sentry-cli not found in PATH; install sentry-cli or pass --sentry-cli')


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Capture redirect Location without following so Bearer tokens are never forwarded off-origin."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def download_artifact_by_id(repo, artifact_id, token, dist_dir):
    """Download and safely extract a specific GitHub Actions artifact zip without leaking GH_TOKEN on redirect."""
    if not re.fullmatch(r'[0-9]+', str(artifact_id)):
        raise RuntimeError(f'artifact_id must be numeric (got {artifact_id!r})')
    dist = Path(dist_dir).resolve()
    dist.mkdir(parents=True, exist_ok=True)
    opener = urllib.request.build_opener(_NoRedirectHandler)
    req = urllib.request.Request(
        f'https://api.github.com/repos/{repo}/actions/artifacts/{artifact_id}/zip',
        headers={'Authorization': f'Bearer {token}', 'Accept': 'application/vnd.github+json'},
    )
    signed_url = ''
    try:
        with opener.open(req, timeout=30) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        if exc.code in (301, 302, 303, 307, 308):
            signed_url = exc.headers.get('Location', '')
        else:
            raise
    if signed_url:
        if not signed_url.startswith('https://'):
            raise RuntimeError('Artifact redirect URL must use https')
        with urllib.request.urlopen(urllib.request.Request(signed_url), timeout=120) as resp:
            raw = resp.read()
    with zipfile.ZipFile(io.BytesIO(raw)) as zf:
        for member in zf.infolist():
            if member.is_dir():
                continue
            target = (dist / member.filename).resolve()
            if not target.is_relative_to(dist):
                raise RuntimeError(f'Unsafe path in artifact archive: {member.filename}')
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(zf.read(member.filename))


def download_artifacts(repo, run_id, plan, dist_dir, token='', artifact_id=''):
    """Download the artifacts required by plan via exact artifact ID (preserving receipt if present) or gh run download."""
    dist = Path(dist_dir).resolve()
    dist.mkdir(parents=True, exist_ok=True)
    if artifact_id:
        if plan == 'published_receipt':
            subprocess.run(
                ['gh', 'run', 'download', str(run_id), '-R', repo, '-n', 'published-play-receipt', '-D', str(dist)],
                check=True,
            )
        download_artifact_by_id(repo, artifact_id, token, dist)
        return
    if plan == 'published_bundle':
        names = ['published-play-bundle']
    elif plan == 'published_receipt':
        names = ['published-play-receipt', 'unsigned-play-bundle']
    else:
        names = ['unsigned-play-bundle']
    for name in names:
        subprocess.run(['gh', 'run', 'download', str(run_id), '-R', repo, '-n', name, '-D', str(dist)], check=True)


def run_cli(command, env=None, timeout=120):
    """Execute sentry-cli command cleanly without printing credentials."""
    subprocess.run(command, env=env, timeout=timeout, check=True)


def run_set_commits_best_effort(sentry_cli, release_name, build_commit):
    """Associate commits when checked out at build_commit; never abort finalization on timeout."""
    head_sha = subprocess.run(['git', 'rev-parse', 'HEAD'], capture_output=True, text=True).stdout.strip()
    if head_sha != build_commit:
        print(f'Skipping set-commits --auto (HEAD {head_sha[:7]} != {build_commit[:7]})')
        return
    try:
        subprocess.run([sentry_cli, 'releases', 'set-commits', release_name, '--auto', '--ignore-missing'], check=False, timeout=60)
    except subprocess.TimeoutExpired:
        print(f'Warning: sentry-cli releases set-commits timed out for {release_name}; continuing to finalize')


def prepare_attempt_dir(base_dist_dir):
    """Create a fresh empty attempt subdirectory inside base_dist_dir so repeated retries never collide."""
    base = Path(base_dist_dir).resolve()
    base.mkdir(parents=True, exist_ok=True)
    return Path(tempfile.mkdtemp(prefix='attempt-', dir=base)).resolve()


def main():
    parser = argparse.ArgumentParser(description='Retry Sentry symbol upload and release finalization without touching Play')
    parser.add_argument('--run-id', required=True, help='Source push workflow run ID on internal-testing')
    parser.add_argument('--repo', default=os.environ.get('GITHUB_REPOSITORY', DEFAULT_REPO), help='GitHub owner/repo')
    parser.add_argument('--dist-dir', default='', help='Directory to download/verify artifacts (defaults to temporary directory)')
    parser.add_argument('--sentry-cli', default='', help='Path to sentry-cli binary')
    parser.add_argument(
        '--confirmed-proguard-uuid',
        default='',
        help='Sentry ProGuard UUID from publish job summary/logs (required if published-play-receipt is absent)',
    )
    parser.add_argument(
        '--play-confirmed-at',
        default='',
        help='UTC ISO-8601 timestamp when Play Console confirmed publication (required to finalize without published.json)',
    )
    parser.add_argument('--artifact-id', default='', help='Optional GitHub Actions unsigned-play-bundle artifact ID for multi-attempt runs')
    args = parser.parse_args()

    for var in ('SENTRY_AUTH_TOKEN', 'SENTRY_ORG', 'SENTRY_PROJECT'):
        if not os.environ.get(var):
            raise SystemExit(f'Missing required environment variable: {var}')

    token = resolve_gh_token()
    plan, expected_commit, expected_version_code, fallback_released_at = verify_source_run(
        args.repo, args.run_id, token, args.artifact_id
    )
    if plan == 'unsigned_with_confirmed_uuid' and not args.confirmed_proguard_uuid.strip():
        raise SystemExit(
            'Neither published-play-bundle nor published-play-receipt was found; pass --confirmed-proguard-uuid from '
            'the publish job pre-commit identity summary/logs before retrying Sentry symbols.'
        )
    print(f'Verified source run {args.run_id} ({expected_commit[:7]}, versionCode={expected_version_code}, plan={plan})')

    with contextlib.ExitStack() as stack:
        private_dir = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='retry-sentry-bin-')))
        sentry_cli = resolve_sentry_cli(private_dir, args.sentry_cli)
        dist_path = (
            prepare_attempt_dir(args.dist_dir)
            if args.dist_dir
            else Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='retry-sentry-dist-'))).resolve()
        )

        download_artifacts(args.repo, args.run_id, plan, dist_path, token=token, artifact_id=args.artifact_id)
        meta = validate_and_extract_mapping(
            dist_path,
            plan,
            expected_commit,
            expected_version_code,
            fallback_released_at,
            args.confirmed_proguard_uuid,
            args.play_confirmed_at,
        )
        expected_project_id = meta['sentry_dsn_project_id']
        if not expected_project_id:
            raise SystemExit(
                'Missing Sentry DSN project ID in artifact receipt and TELEMETRY_SENTRY_DSN env; '
                'refusing upload without verifying Sentry project matches app DSN.'
            )
        verify_sentry_project_matches_dsn(
            os.environ.get('SENTRY_URL'),
            os.environ['SENTRY_ORG'],
            os.environ['SENTRY_PROJECT'],
            os.environ['SENTRY_AUTH_TOKEN'],
            expected_project_id,
        )
        mapping_file = str(dist_path / 'proguard-mapping.txt')
        run_cli([sentry_cli, 'upload-proguard', '--uuid', meta['sentry_proguard_uuid'], mapping_file])
        verify_proguard_mapping_available(
            os.environ.get('SENTRY_URL'),
            os.environ['SENTRY_ORG'],
            os.environ['SENTRY_PROJECT'],
            os.environ['SENTRY_AUTH_TOKEN'],
            meta['sentry_proguard_uuid'],
            expected_project_id=expected_project_id,
        )

        release_name = f"com.envi.wispr@{meta['version_name']}+{meta['version_code']}"
        if not meta['can_finalize']:
            print(
                f'Uploaded ProGuard mapping for UUID {meta["sentry_proguard_uuid"]}; skipping Sentry release '
                'finalization because no completed Play publication receipt exists (pass --play-confirmed-at '
                '<UTC_TIMESTAMP> after verifying publication in Play Console).'
            )
            return
        if is_sentry_release_finalized(
            os.environ.get('SENTRY_URL'),
            os.environ['SENTRY_ORG'],
            os.environ['SENTRY_AUTH_TOKEN'],
            release_name,
            project=os.environ['SENTRY_PROJECT'],
            expected_project_id=expected_project_id,
        ):
            print(f'Sentry release {release_name} already finalized; preserving existing release date')
            return

        run_cli([sentry_cli, 'releases', 'new', release_name])
        run_set_commits_best_effort(sentry_cli, release_name, meta['build_commit'])
        finalize_cmd = [sentry_cli, 'releases', 'finalize', release_name]
        if meta['released_at']:
            finalize_cmd.extend(['--released', meta['released_at']])
        run_cli(finalize_cmd)
        print(f'Uploaded symbols and finalized Sentry release {release_name}')


if __name__ == '__main__':
    main()
