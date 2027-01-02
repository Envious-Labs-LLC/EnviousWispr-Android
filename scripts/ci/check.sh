#!/usr/bin/env bash
# The PR check's build: debug unit tests plus a debug assemble, then assert the
# tests actually RAN (fresh, nonzero result XML with no failures).
#
# NOT the whole-project `build`: that drags in benchmark and release tasks that
# are unrelated to a pull-request gate and only slow it down. The release path
# (bundleRelease + release unit tests) stays on the internal-testing pipeline.
#
# The nonzero-count assertion is the drift guard gradle does not give: a build
# whose test wiring silently ran ZERO tests exits 0, which would let a gutted
# test config pass the gate. Only a run with tests > 0 and no failures passes.
set -euo pipefail

: "${ANDROID_HOME:?Android SDK required}"

# Fresh results, so a cached green from a previous task run cannot pass a broken
# change; task-scoped --rerun forces :app:testDebugUnitTest to execute fresh
# without invalidating upstream CMake/KSP/Kotlin build outputs or running
# :app:buildDictionaryTokenizer twice across separate Gradle invocations.
rm -rf app/build/test-results/testDebugUnitTest
./gradlew :app:testDebugUnitTest --rerun :app:assembleDebug :app:lintDebug -PlintNewApiOnly=true --console=plain --max-workers=3
python3 scripts/uat/test_wispr_eyes.py
python3 scripts/uat/silent-audio/test_run.py
python3 -m unittest scripts/release/test_receipt.py
python3 scripts/release/test_publish_retry.py
python3 scripts/release/test_publish_review.py
python3 -I scripts/test_testlab_run.py

python3 - <<'PY'
import glob, sys, xml.etree.ElementTree as ET
files = glob.glob('app/build/test-results/testDebugUnitTest/**/*.xml', recursive=True)
if not files:
    print('CI FAIL: no unit-test result XML was produced; the tests did not run.')
    sys.exit(1)
tests = failures = errors = skipped = 0
for f in files:
    root = ET.parse(f).getroot()
    tests += int(root.get('tests', '0'))
    failures += int(root.get('failures', '0'))
    errors += int(root.get('errors', '0'))
    skipped += int(root.get('skipped', '0'))
executed = tests - skipped
print(f'CI: {tests} tests ({skipped} skipped, {executed} executed) across {len(files)} suite file(s), {failures} failures, {errors} errors.')
if executed <= 0:
    print('CI FAIL: zero tests actually executed (all skipped or none found); refusing to pass a gutted test configuration.')
    sys.exit(1)
if failures or errors:
    sys.exit(1)
PY
