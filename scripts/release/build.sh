#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${PLAY_VERSION_CODE:?Release version code required}"
# Install the shared, pinned dependencies: the SDK toolchain
# (platform, build-tools, NDK, CMake) and local.properties. Shared with the PR
# check (pr-check.yml) via scripts/ci/setup-android-deps.sh so a PR builds against
# exactly the toolchain that ships.
# shellcheck source=../ci/setup-android-deps.sh
source "$(dirname "$0")/../ci/setup-android-deps.sh"
# Telemetry keys from the workflow's repository variables (#176). A production bundle with either one
# empty ships silent: refuse, so a missing variable is a red build and never a quiet blind fleet.
: "${TELEMETRY_POSTHOG_KEY:?TELEMETRY_POSTHOG_KEY repository variable required for a Play build}"
: "${TELEMETRY_SENTRY_DSN:?TELEMETRY_SENTRY_DSN repository variable required for a Play build}"
# #574 Play route D7: the workflow states self-learning on or off for every Play build; the receipt records it.
: "${DICTIONARY_LEARNING:?DICTIONARY_LEARNING (true or false) required for a Play build}"
SENTRY_PROGUARD_UUID="$(python3 -c 'import uuid; print(uuid.uuid4())')"
export SENTRY_PROGUARD_UUID
rm -rf app/build/test-results/testReleaseUnitTest
./gradlew :app:testReleaseUnitTest --rerun :app:lintVitalRelease --rerun :app:bundleRelease --rerun --console=plain --max-workers=3 \
  -PplayVersionCode="$PLAY_VERSION_CODE" \
  -PtelemetryPostHogKey="$TELEMETRY_POSTHOG_KEY" \
  -PtelemetrySentryDsn="$TELEMETRY_SENTRY_DSN" \
  -PdictionaryLearning="$DICTIONARY_LEARNING" \
  -PsentryProguardUuid="$SENTRY_PROGUARD_UUID"
python3 - <<'PY'
import glob, sys, xml.etree.ElementTree as ET
files = glob.glob('app/build/test-results/testReleaseUnitTest/**/*.xml', recursive=True)
if not files:
    print('RELEASE FAIL: no release unit-test result XML was produced; the tests did not run.', file=sys.stderr)
    sys.exit(1)
tests = failures = errors = skipped = 0
for f in files:
    root = ET.parse(f).getroot()
    tests += int(root.get('tests', '0'))
    failures += int(root.get('failures', '0'))
    errors += int(root.get('errors', '0'))
    skipped += int(root.get('skipped', '0'))
executed = tests - skipped
print(f'RELEASE: {tests} tests ({skipped} skipped, {executed} executed) across {len(files)} suite file(s), {failures} failures, {errors} errors.')
if executed <= 0 or failures or errors:
    sys.exit(1)
PY
python3 scripts/release/test_receipt.py
python3 -m unittest scripts/release/test_receipt.py
mkdir -p dist
cp app/build/outputs/bundle/release/app-release.aab dist/unsigned.aab
cp app/build/release-notes/release-notes.json dist/release-notes.json
test -f app/build/outputs/mapping/release/mapping.txt || { echo 'Missing R8 mapping.txt'; exit 1; }
cp app/build/outputs/mapping/release/mapping.txt dist/proguard-mapping.txt
python3 - <<'PY'
import hashlib, json, os, sys, types
from pathlib import Path
for name in ('google', 'google.auth', 'google.auth.transport', 'google.auth.transport.requests'):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules['google.auth.transport.requests'].AuthorizedSession = object
sys.path.insert(0, 'scripts/release')
import publish
import retry_sentry
p = Path('dist/unsigned.aab')
rendered_path = Path('dist/release-notes.json')
rendered = json.loads(rendered_path.read_text(encoding='utf-8'))
mapping_sha256 = hashlib.sha256(Path('dist/proguard-mapping.txt').read_bytes()).hexdigest()
sentry_uuid = os.environ['SENTRY_PROGUARD_UUID']
sentry_dsn_project_id = retry_sentry.parse_sentry_dsn_project_id(os.environ['TELEMETRY_SENTRY_DSN'])
publish.read_aab_sentry_metadata(p, sentry_uuid, mapping_sha256)
uncompressed_dex_bytes = publish.sum_aab_uncompressed_dex_bytes(p)
if uncompressed_dex_bytes <= 0 or uncompressed_dex_bytes >= publish.PLAY_UNCOMPRESSED_DEX_LIMIT_BYTES:
    raise SystemExit(f'AAB uncompressed DEX {uncompressed_dex_bytes} exceeds Play 10 MB limit')
receipt = {
    'commit': os.environ['GITHUB_SHA'],
    'version_code': int(os.environ['PLAY_VERSION_CODE']),
    'version_name': rendered['version_name'],
    'release_notes': rendered['release_notes'],
    'sha256': hashlib.sha256(p.read_bytes()).hexdigest(),
    'dictionary_learning': os.environ['DICTIONARY_LEARNING'] == 'true',
    'sentry_proguard_uuid': sentry_uuid,
    'sentry_dsn_project_id': sentry_dsn_project_id,
    'proguard_mapping_sha256': mapping_sha256,
    'uncompressed_dex_bytes': uncompressed_dex_bytes,
}
publish.require_dictionary_library(p)
# The same manifest and library checks the publishing job runs, before the artifact is uploaded (Play route E6).
import struct, xml.etree.ElementTree as ET
tool = os.path.join(os.environ['RUNNER_TEMP'], 'bundletool.jar')
root = ET.fromstring(publish.command(['java', '-jar', tool, 'dump', 'manifest', '--bundle=' + str(p), '--module=base']))
publish.require_dictionary_service(root, receipt['dictionary_learning'])
publish.compiled_release_notes(rendered['version_name'], receipt, rendered_path)
Path('dist/build.json').write_text(json.dumps(receipt, indent=2) + '\n', encoding='utf-8')
PY
# Download size per device configuration, for the job summary (Play route D6).
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  {
    echo '### Play bundle download size'
    echo
    echo "dictionaryLearning=$DICTIONARY_LEARNING"
    echo
    echo '```'
    java -jar "$RUNNER_TEMP/bundletool.jar" build-apks --bundle=dist/unsigned.aab --output="$RUNNER_TEMP/size.apks" --mode=default >/dev/null 2>&1 &&
      java -jar "$RUNNER_TEMP/bundletool.jar" get-size total --apks="$RUNNER_TEMP/size.apks" || echo 'size report unavailable'
    echo '```'
  } >> "$GITHUB_STEP_SUMMARY"
fi
