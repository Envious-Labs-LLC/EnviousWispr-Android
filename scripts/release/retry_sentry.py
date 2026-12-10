"""Retry Sentry ProGuard mapping upload and release finalization for a Play internal build without re-publishing."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import types
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_REPO = 'Envious-Labs-LLC/EnviousWispr-Android'
WORKFLOW_PATH = '.github/workflows/play-internal.yml'
PLAY_BRANCH = 'internal-testing'
SENTRY_CLI_VERSION = '3.5.1'
SENTRY_CLI_LINUX_URL = f'https://downloads.sentry-cdn.com/sentry-cli/{SENTRY_CLI_VERSION}/sentry-cli-Linux-x86_64'
SENTRY_CLI_LINUX_SHA256 = '50a1618336cdbb908e5559d6b941f3aa0ef5f341abeca08de40ed8c0070450b4'
BUNDLETOOL_VERSION = '1.18.3'
BUNDLETOOL_URL = f'https://github.com/google/bundletool/releases/download/{BUNDLETOOL_VERSION}/bundletool-all-{BUNDLETOOL_VERSION}.jar'
BUNDLETOOL_SHA256 = 'a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29'


def load_publish_module(require_google_auth=False):
    """Import scripts/release/publish.py, stubbing google.auth when only bundle/checksum checks run."""
    if not require_google_auth:
        try:
            import google.auth  # noqa: F401
        except ImportError:
            for name in ('google', 'google.auth', 'google.auth.transport', 'google.auth.transport.requests'):
                sys.modules.setdefault(name, types.ModuleType(name))
            sys.modules['google.auth.transport.requests'].AuthorizedSession = object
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


def select_recovery_plan(jobs, artifacts):
    """Pick the safest recovery source: published_bundle > published_receipt > unsigned_only."""
    if not any(j.get('name') == 'build' and j.get('conclusion') == 'success' for j in jobs):
        raise RuntimeError('Source run lacks a successful build job')
    live = {a.get('name') for a in artifacts if not a.get('expired')}
    publish_ok = any(j.get('name') == 'publish' and j.get('conclusion') == 'success' for j in jobs)
    if publish_ok and 'published-play-bundle' in live:
        return 'published_bundle'
    if 'published-play-receipt' in live and 'unsigned-play-bundle' in live:
        return 'published_receipt'
    if 'unsigned-play-bundle' in live:
        return 'unsigned_only'
    raise RuntimeError('Source run has no usable non-expired play bundle or receipt artifacts')


def verify_source_run(repo, run_id, token):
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
    plan = select_recovery_plan(jobs, artifacts)
    publish_job = next((j for j in jobs if j.get('name') == 'publish'), {})
    fallback_released_at = publish_job.get('completed_at') or run.get('updated_at') or ''
    return plan, run['head_sha'], int(run['run_number']) + 100, fallback_released_at


def validate_and_extract_mapping(dist_dir, plan, expected_commit, expected_version_code, fallback_released_at=''):
    """Validate receipt provenance and AAB mapping parity, then write dist/proguard-mapping.txt."""
    publish = load_publish_module(require_google_auth=False)
    dist = Path(dist_dir).resolve()
    if plan == 'published_bundle':
        receipt_path = dist / 'published.json'
        aab_path = dist / 'signed.aab'
    elif plan == 'published_receipt':
        receipt_path = dist / 'published.json'
        aab_path = dist / 'unsigned.aab'
    elif plan == 'unsigned_only':
        receipt_path = dist / 'verified-published.json'
        aab_path = dist / 'unsigned.aab'
    else:
        raise RuntimeError(f'Unknown recovery plan: {plan}')

    receipt = json.loads(receipt_path.read_text(encoding='utf-8'))
    if receipt.get('status') != 'completed':
        raise RuntimeError(f'{receipt_path.name} status is not completed')
    if receipt.get('commit') != expected_commit or int(receipt['version_code']) != int(expected_version_code):
        raise RuntimeError(f'{receipt_path.name} provenance does not match verified source run')
    if plan == 'published_receipt':
        unsigned_sha = hashlib.sha256(aab_path.read_bytes()).hexdigest()
        if unsigned_sha != receipt.get('sha256'):
            raise RuntimeError('unsigned.aab SHA-256 does not match published.json sha256')
    uuid_val = receipt['sentry_proguard_uuid']
    mapping_sha = receipt['proguard_mapping_sha256']
    _, _, map_bytes = publish.read_aab_sentry_metadata(aab_path, uuid_val, mapping_sha)
    (dist / 'proguard-mapping.txt').write_bytes(map_bytes)
    released_at = str(receipt.get('published_at') or fallback_released_at or '').strip()
    if released_at and not re.fullmatch(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z', released_at):
        raise RuntimeError(f'Malformed release timestamp: {released_at}')
    return {
        'sentry_proguard_uuid': uuid_val,
        'version_name': receipt['version_name'],
        'version_code': str(receipt['version_code']),
        'build_commit': receipt['commit'],
        'released_at': released_at,
    }


def is_sentry_release_finalized(sentry_url, org, token, release):
    """Query Sentry REST API to determine whether dateReleased is already recorded for release."""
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
            return bool(payload.get('dateReleased'))
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return False
        raise RuntimeError(f'Sentry release lookup failed with HTTP {exc.code}') from exc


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


def resolve_bundletool_jar(private_dir, explicit=None):
    """Locate local bundletool.jar or download the pinned jar into private_dir with SHA-256 check."""
    candidates = [explicit, os.environ.get('BUNDLETOOL_JAR')]
    if os.environ.get('RUNNER_TEMP'):
        candidates.append(str(Path(os.environ['RUNNER_TEMP']) / 'bundletool.jar'))
    for candidate in candidates:
        if candidate:
            path = Path(candidate).expanduser().resolve()
            if path.is_file():
                return str(path)
            raise RuntimeError(f'Specified bundletool.jar not found: {path}')
    dest = Path(private_dir) / 'bundletool.jar'
    return _download_verified(BUNDLETOOL_URL, dest, BUNDLETOOL_SHA256)


def check_unsigned_only_prerequisites(private_dir, explicit_bundletool=None):
    """Fail early with actionable errors before downloading artifacts when unsigned_only Play check runs."""
    try:
        import google.auth  # noqa: F401
        import google.auth.transport.requests  # noqa: F401
    except ImportError as exc:
        raise RuntimeError(
            'unsigned_only recovery requires google-auth and requests (pip install google-auth==2.40.3 requests==2.32.4)'
        ) from exc
    if not shutil.which('java'):
        raise RuntimeError('unsigned_only recovery requires Java on PATH to run bundletool.jar')
    return resolve_bundletool_jar(private_dir, explicit_bundletool)


def verify_unsigned_only_on_play(dist_dir, repo, expected_commit, expected_version_code, bundletool_jar):
    """Run edit-less Play track verification using an already-resolved absolute dist_dir."""
    resolved_dist = Path(dist_dir).resolve()
    os.environ['GITHUB_REPOSITORY'] = repo
    os.environ['GITHUB_REF'] = f'refs/heads/{PLAY_BRANCH}'
    os.environ['BUNDLETOOL_JAR'] = str(Path(bundletool_jar).resolve())
    publish = load_publish_module(require_google_auth=True)
    publish.DIST = resolved_dist
    publish.verify_published_only(expected_commit, expected_version_code)


def download_artifacts(repo, run_id, plan, dist_dir):
    """Download the artifacts required by plan using gh run download."""
    dist = Path(dist_dir).resolve()
    dist.mkdir(parents=True, exist_ok=True)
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


def main():
    parser = argparse.ArgumentParser(description='Retry Sentry symbol upload and release finalization without republishing to Play')
    parser.add_argument('--run-id', required=True, help='Source push workflow run ID on internal-testing')
    parser.add_argument('--repo', default=os.environ.get('GITHUB_REPOSITORY', DEFAULT_REPO), help='GitHub owner/repo')
    parser.add_argument('--dist-dir', default='', help='Directory to download/verify artifacts (defaults to temporary directory)')
    parser.add_argument('--sentry-cli', default='', help='Path to sentry-cli binary')
    parser.add_argument('--bundletool-jar', default='', help='Path to bundletool-all jar for unsigned_only Play verification')
    args = parser.parse_args()

    for var in ('SENTRY_AUTH_TOKEN', 'SENTRY_ORG', 'SENTRY_PROJECT'):
        if not os.environ.get(var):
            raise SystemExit(f'Missing required environment variable: {var}')

    token = resolve_gh_token()
    plan, expected_commit, expected_version_code, fallback_released_at = verify_source_run(args.repo, args.run_id, token)
    print(f'Verified source run {args.run_id} ({expected_commit[:7]}, versionCode={expected_version_code}, plan={plan})')

    with contextlib.ExitStack() as stack:
        private_dir = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='retry-sentry-bin-')))
        sentry_cli = resolve_sentry_cli(private_dir, args.sentry_cli)
        bundletool_jar = (
            check_unsigned_only_prerequisites(private_dir, args.bundletool_jar) if plan == 'unsigned_only' else None
        )
        dist_path = (
            Path(args.dist_dir).resolve()
            if args.dist_dir
            else Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='retry-sentry-dist-'))).resolve()
        )

        download_artifacts(args.repo, args.run_id, plan, dist_path)
        if plan == 'unsigned_only':
            verify_unsigned_only_on_play(dist_path, args.repo, expected_commit, expected_version_code, bundletool_jar)

        meta = validate_and_extract_mapping(dist_path, plan, expected_commit, expected_version_code, fallback_released_at)
        mapping_file = str(dist_path / 'proguard-mapping.txt')
        run_cli([sentry_cli, 'upload-proguard', '--uuid', meta['sentry_proguard_uuid'], mapping_file])

        release_name = f"com.envi.wispr@{meta['version_name']}+{meta['version_code']}"
        if is_sentry_release_finalized(os.environ.get('SENTRY_URL'), os.environ['SENTRY_ORG'], os.environ['SENTRY_AUTH_TOKEN'], release_name):
            print(f'Sentry release {release_name} already finalized; preserving existing release date')
            return

        run_cli([sentry_cli, 'releases', 'new', release_name])
        head_sha = subprocess.run(['git', 'rev-parse', 'HEAD'], capture_output=True, text=True).stdout.strip()
        if head_sha == meta['build_commit']:
            subprocess.run([sentry_cli, 'releases', 'set-commits', release_name, '--auto', '--ignore-missing'], check=False, timeout=60)
        else:
            print(f"Skipping set-commits --auto (HEAD {head_sha[:7]} != {meta['build_commit'][:7]})")
        finalize_cmd = [sentry_cli, 'releases', 'finalize', release_name]
        if meta['released_at']:
            finalize_cmd.extend(['--released', meta['released_at']])
        run_cli(finalize_cmd)
        print(f'Uploaded symbols and finalized Sentry release {release_name}')


if __name__ == '__main__':
    main()
