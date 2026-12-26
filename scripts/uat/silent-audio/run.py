#!/usr/bin/env python3
"""One real take into the already focused editor. PCM remains on the phone.
Requires existing authorized ADB, unlocked phone, and EnviousWispr auto-paste bound.
Requires NO Bluetooth headset with a microphone connected and the app's Input Device on Auto (README.md).
No APK installation, volume changes, root, permissions changes or microphone upload.
"""
import argparse
import os
from pathlib import Path
import queue
import re
import shlex
import subprocess
import sys
import tempfile
import threading
import time
import uuid

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import wispr_eyes as eyes

# The inputs the app names as its PREFERRED microphone on Auto (`InputDeviceResolver.BLUETOOTH`, applied by
# `TakeRoute.applyPreferred`). A preferred microphone beats the injection mix. Wired and USB inputs are not
# here because Auto never names them as preferred; if one is opened anyway, `trouble` ends the take.
HEADSET_INPUTS = ('AUDIO_DEVICE_IN_BLUETOOTH_SCO_HEADSET', 'AUDIO_DEVICE_IN_BLE_HEADSET')
TAKE_STARTED = 'Recording started (PID:'


def headset_microphones(dump):
    """Names of the connected Bluetooth microphones in a `dumpsys media.audio_policy` dump.

    Raises when the list cannot be read whole: Android prints its own count, and a partial read would look
    like "no headset".
    """
    lines = dump.splitlines()
    heads = [(at, int(match[1])) for at, line in enumerate(lines)
             if (match := re.match(r'\s*Available input devices \((\d+)\):', line))]
    if len(heads) != 1: raise RuntimeError('Cannot read which microphones are connected to the phone')
    start, count = heads[0]
    ports = []
    for line in lines[start + 1:]:
        if re.match(r' ?\S', line): break
        if port := re.match(r'  \d+\. Port ID: \d+; "[^"]*"; \{(\w+)', line): ports.append([port[1], ''])
        elif ports and not ports[-1][1] and (name := re.fullmatch(r'     "(.*)"', line)): ports[-1][1] = name[1]
    if len(ports) != count:
        raise RuntimeError(f'Cannot read which microphones are connected: Android lists {count}, {len(ports)} were read')
    return [name or 'no name' for kind, name in ports if kind in HEADSET_INPUTS]


def trouble(line):
    """Why this line of the take's own log means the take must stop now, or None.

    `TerminalReason.COMPLETED` is written before the insertion answers, so it alone is not an ending here.
    """
    route = re.search(r'AudioCapture: route (?:start|change|live)=.*', line)
    if route and not re.search(r'=remote-submix (?:kind=NONE|at|after) ', route[0]):
        return ('A REAL MICROPHONE was opened, so the take is being cancelled. Disconnect any Bluetooth headset and set '
                "the app's Input Device to Auto. The app said: " + route[0])
    ending = re.search(r'Take terminal: (\w+)', line)
    if ending and ending[1] != 'COMPLETED': return 'The take ended without an insertion: ' + ending[1]
    if 'Accessibility unavailable; transcript' in line: return 'The take ended without an insertion: ' + line.strip()
    return None


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--pcm', required=True, help='existing PHONE path, 16 kHz mono signed little-endian PCM')
    parser.add_argument('--expect', required=True, help='expected final editor text, including any pre-existing text')
    parser.add_argument('--tail-blocks', type=int, default=16, help='1024-byte blocks of digital silence queued after the speech before stop (0 = stop right at the last sample)')
    parser.add_argument('--receipt', type=Path, required=True)
    parser.add_argument('--focus-between', help='after the audio is in and before stop, press this editor (its text or hint) so a SIBLING field holds '
                        'input focus at stop time (#201); needs --focus-package')
    parser.add_argument('--focus-package', help='package of the app that owns the --focus-between editor')
    parser.add_argument('--focus-between-at', help='X,Y centre of the sibling editor, for one with no text or hint (a web form input); '
                        'read it from the tree BEFORE the take; replaces --focus-between')
    args = parser.parse_args()
    if bool(args.focus_between) != bool(args.focus_package) and not args.focus_between_at:
        parser.error('--focus-between and --focus-package go together')
    if args.focus_between and args.focus_between_at:
        parser.error('--focus-between and --focus-between-at are alternatives')
    args.receipt.mkdir(parents=True, exist_ok=True)
    adb = [eyes.ADB, '-s', args.serial]
    def shell(command):
        value = subprocess.check_output(adb + ['shell', command + '; echo SILENT_RC=$?'], text=True, timeout=15)
        if not value.rstrip().endswith('SILENT_RC=0'):
            raise RuntimeError(value)
        return value.rsplit('SILENT_RC=', 1)[0].strip()
    def volume():
        value = shell('cmd media_session volume --stream 3 --get')
        match = re.search(r'volume is (\d+)', value)
        if not match: raise RuntimeError('Cannot read media volume')
        return int(match[1])
    eyes.device(args.serial)
    if not eyes.ready() or not eyes.bound(): raise RuntimeError('Phone or auto-paste not ready')
    if eyes.recording(): raise RuntimeError('Another take is active')
    if headsets := headset_microphones(shell('dumpsys media.audio_policy')):
        raise RuntimeError('A Bluetooth headset with a microphone is connected (' + ', '.join(headsets) + '). The app would '
                           'record the room through it instead of the test speech. Disconnect it, then run again. '
                           'No take was started.')
    focus_point = None
    if args.focus_between_at:
        focus_point = tuple(int(part) for part in args.focus_between_at.split(','))
        print(f'FOCUS_TARGET at {focus_point}', flush=True)
    elif args.focus_between:
        # READ BEFORE THE TAKE. On a release build the tree comes from `uiautomator dump`, which takes the
        # UiAutomation connection and UNBINDS our accessibility service for a moment; a read while the take is
        # open made the service reconnect and lose its pin (2026-09-30: "No editor was pinned", clipboard only).
        # So the sibling editor's centre is found now, on the screen this take will still be looking at, and
        # pressed by that centre once the audio is in (#201).
        node = eyes.find(args.focus_between, exact=True, clickable=None, package=args.focus_package)
        focus_point = node['centre']
        print(f'FOCUS_TARGET {args.focus_between!r} at {focus_point}', flush=True)
    # Verify the installed build supports authenticated shell stop/cancel before opening the microphone.
    devlog_status = shell('content call --uri content://com.envi.wispr.devlog --method status')
    if 'dictationControl=stop,cancel' not in devlog_status:
        raise RuntimeError(
            'Installed EnviousWispr build does not advertise devlog dictationControl=stop,cancel '
            '(required for release-safe stop and device-side emergency cancel). No take was started: '
            + devlog_status.strip()
        )
    # Caller owns the editor. Do not launch an activity that steals its pinned focus.
    before_volume = volume()
    remote = '/data/local/tmp/wispr-silent-' + uuid.uuid4().hex + '.jar'
    rows = []
    processes = []
    faults = []
    take_started = False
    def monitor(process, take_log=False):
        q = queue.Queue()
        def pump():
            # Judged only from this take's own start: `logcat -T 1` can open with a line of the take before.
            judged = False
            for line in process.stdout:
                rows.append(line)
                judged = judged or (take_log and TAKE_STARTED in line)
                if judged and (fault := trouble(line)): faults.append(fault)
                q.put(line)
            q.put(None)
        threading.Thread(target=pump, daemon=True).start()
        return q
    def wait(q, text, seconds=35):
        end = time.monotonic() + seconds
        while True:
            # Short reads, so a fault in the take's log ends a wait on the injector too.
            try: line = q.get(timeout=max(0, min(0.2, end-time.monotonic())))
            except queue.Empty:
                if not faults and time.monotonic() >= end: raise RuntimeError('Deadline waiting for ' + text)
                line = ''
            if faults: raise RuntimeError(faults[0])
            if line is None: raise RuntimeError('Process ended waiting for ' + text)
            if text in line:
                print(line.strip(), flush=True)
                return line.strip()
    owed_before = eyes.journal_mark()
    helper = None
    try:
        sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home()/'Android/sdk')))
        java = Path(os.environ.get('JAVA_HOME', '/opt/homebrew/opt/openjdk@21'))
        with tempfile.TemporaryDirectory(prefix='wispr-silent-') as temp:
            temp = Path(temp)
            android = sdk/'platforms/android-36/android.jar'
            subprocess.run([str(java/'bin/javac'), '--release', '8', '-cp', str(android), '-d', str(temp), str(HERE/'SilentAudio.java')], check=True)
            env = dict(os.environ, JAVA_HOME=str(java))
            subprocess.run([str(sdk/'build-tools/34.0.0/d8'), '--lib', str(android), '--output', str(temp/'helper.jar'), str(temp/'SilentAudio.class')], env=env, check=True)
            subprocess.run(adb + ['push', str(temp/'helper.jar'), remote], check=True)
        logs = subprocess.Popen(adb + ['logcat', '-T', '1', '-v', 'threadtime', 'AudioCapture:I', 'DictationSession:I', 'AsrService:I', 'PasteService:I', '*:S'], stdout=subprocess.PIPE, text=True)
        processes.append(logs)
        logq = monitor(logs, take_log=True)
        helper = subprocess.Popen(adb + ['shell', 'CLASSPATH=' + shlex.quote(remote) + ' app_process /system/bin SilentAudio ' + shlex.quote(args.pcm) + ' ' + str(args.tail_blocks)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        processes.append(helper)
        hq = monitor(helper)
        wait(hq, 'READY')
        helper.stdin.write('ARM\n'); helper.stdin.flush()
        wait(hq, 'ARMED')
        take_started = True
        shell('am start -a android.intent.action.ASSIST -n com.envi.wispr/.ui.VoiceInputActivity')
        wait(logq, TAKE_STARTED)
        # The injector checks only its own track. This is the source the APP opened; no speech is sent before it.
        wait(logq, 'route start=', 5)
        routing = shell('dumpsys media.audio_policy')
        (args.receipt/'routing.txt').write_text(routing)
        helper.stdin.write('GO\n'); helper.stdin.flush()
        wait(hq, 'INJECTED')
        if focus_point is not None:
            # #201: a sibling editor takes input focus while the take is still open, then stop is pressed. No
            # tree read here (see above); the press lands on the centre found before the take.
            time.sleep(1.0)
            eyes._adb(f'input tap {int(focus_point[0])} {int(focus_point[1])}')
            print('SIBLING_PRESSED', flush=True)
            time.sleep(1.0)
        stop_out = shell('content call --uri content://com.envi.wispr.devlog --method stopDictation')
        if 'dispatched=false' in stop_out and 'alreadyIdle=true' not in stop_out:
            raise RuntimeError('stopDictation failed during active take: ' + stop_out.strip())
        outcome = wait(logq, 'insertion api=', 40)
        view = eyes.tree()
        (args.receipt/'editor.json').write_text(__import__('json').dumps(view, indent=2))
        # Assert the actual editable node, not a suggestion or clipboard projection.
        fields = [n for n in view if n.get('kind') == 'EditText']
        expected = [n for n in fields if n.get('text', '').strip() == args.expect.strip()]
        if len(expected) != 1: raise RuntimeError('Expected text did not match exactly one editor: ' + repr(fields))
        print('EDITOR_MATCH ' + args.expect, flush=True)
        helper.stdin.write('CLOSE\n'); helper.stdin.flush()
        wait(hq, 'CLEANED')
        if helper.wait(timeout=10) != 0: raise RuntimeError('Helper failed')
        take_started = False
        after_volume = volume()
        if after_volume != before_volume: raise RuntimeError('Media volume changed externally')
        print(f'PASS media_volume_before={before_volume} after={after_volume}; {outcome}', flush=True)
    finally:
        if take_started:
            cancel_out = shell('content call --uri content://com.envi.wispr.devlog --method cancelDictation')
            if 'dispatched=false' in cancel_out and 'alreadyIdle=true' not in cancel_out:
                print('CANCEL_DISPATCH_FAILED ' + cancel_out.strip(), flush=True)
        if helper is not None and helper.poll() is None:
            try: helper.stdin.close(); helper.wait(timeout=8)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                # Its on-phone deadline cancels the take and binder death removes the policy.
                helper.wait(timeout=65)
        for process in processes:
            if process.poll() is None: process.terminate(); process.wait(timeout=5)
        shell('rm -f ' + shlex.quote(remote))
        (args.receipt/'take.log').write_text(''.join(rows))
        (args.receipt/'routing-after.txt').write_text(shell('dumpsys media.audio_policy'))
        # Only this run's own debts (#607): a switch the caller set before a batch stays as the caller left it.
        print('CLEANUP helper removed; ' + str(eyes.restore(since=owed_before)), flush=True)

if __name__ == '__main__':
    run()
