#!/usr/bin/env python3
"""Tests for the silent take helper that need no phone.

    python3 scripts/uat/silent-audio/test_run.py

Class: Harness Contract. When one fails, a silent test take can record the room through a real microphone.

The route lines, ending lines and device lists come from takes on the S26 on 2026-12-22 (build 395), when a connected
Bluetooth headset made three silent takes record the room. They are shortened, share two timestamps, and the headset's
address is blanked; a line that was not recorded says so. The end-to-end rows run the
real `run.run()` against a fake `adb` that replays those lines, so they prove the checks are wired in and that the
cancel goes out before any speech, not only that the functions answer.
"""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run as helper  # noqa: E402

AT = '12-22 16:00:21.467 26047 26749 I AudioCapture: '
STARTED = AT + 'Recording started (PID: 26047, max: 600000ms, nativeFrames: 16000)'
SUBMIX = AT + 'route start=remote-submix kind=NONE reason=AUTO target=Phone'
PICKED_PHONE = AT + 'route start=Phone kind=PHONE reason=PICKED target=Phone'
HEADSET = AT + 'route start=Storm kind=BLUETOOTH reason=AUTO target=Storm'
# A cold headset link: Android opens the phone's microphone first and moves to the headset later.
COLD_HEADSET = AT + 'route start=Phone kind=PHONE reason=AUTO target=Storm'
SUBMIX_LIVE = AT + 'route live=remote-submix after 1 ms resets=0 state=READY'
MOVED = AT + 'route change=Phone, then Storm at 0 bytes'

SESSION = '12-22 16:00:23.457 23506 23506 I DictationSession: '
STARTS = ' start: settings=3 matcher=3 policy=3 admission=3 bind=13 live=783'
NO_SPEECH = SESSION + 'Take terminal: NO_SPEECH (no_speech)' + STARTS
CANCELLED = SESSION + 'Take terminal: CANCELLED_STARTING (cancelled)' + STARTS
COMPLETED = SESSION + 'Take terminal: COMPLETED (completed)' + STARTS
INSERTED = ('12-22 16:40:51.304 23506 23506 I PasteService: insertion api=37 route=COMMIT written=true returned=VOID '
            'evidence=SURROUNDING outcome=VERIFIED attempts=2 ms=28 overrun=false target=com.whatsapp')
# Not recorded: the words of `SessionFinalizer`'s line for a take that no accessibility service could insert.
KEPT = SESSION + 'Accessibility unavailable; transcript kept on clipboard (handoff=NO_PINNED_TARGET)'

BUILT_IN = '''  1. Port ID: 22; "Built-In Mic"; {AUDIO_DEVICE_IN_BUILTIN_MIC, @:bottom}
     Encapsulation modes: 0, metadata types: 0
     Port Hal ID: 35
   - Profiles (1):
      1. ""; AUDIO_FORMAT_PCM_16_BIT (0x1)
         sampling rates: 8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000
         channel masks: 0x000c, 0x0010, 0x0030
         AUDIO_ENCAPSULATION_TYPE_NONE
'''
BLUETOOTH = '''  2. Port ID: 6134; "BT SCO Headset Mic"; {AUDIO_DEVICE_IN_BLUETOOTH_SCO_HEADSET, @:00:00:00:00:00:00}
     Encapsulation modes: 0, metadata types: 0
     "Storm"
     Port Hal ID: 0
   - Profiles (1):
      1. ""; [dynamic format][dynamic channels][dynamic rates]; AUDIO_FORMAT_PCM_16_BIT (0x1)
         sampling rates: 8000, 16000
         channel masks: 0x0010
         AUDIO_ENCAPSULATION_TYPE_NONE
     Preferred Config: format=0x1, channelMask=0x10, sampleRate=16000
'''
SUBMIX_IN = '''  3. Port ID: 30; "Remote Submix In"; {AUDIO_DEVICE_IN_REMOTE_SUBMIX, @:0}
     Encapsulation modes: 0, metadata types: 0
     Port Hal ID: 5
'''
# The speaker side of the same headset, in the list above the inputs. Playback alone is not a microphone.
OUTPUTS = ''' Available output devices (1):
  1. Port ID: 6131; "BT A2DP Out"; {AUDIO_DEVICE_OUT_BLUETOOTH_A2DP, @:00:00:00:00:00:00}
     "Storm"

'''


def policy(*inputs, count=None):
    return (OUTPUTS + f' Available input devices ({len(inputs) if count is None else count}):\n' + ''.join(inputs)
            + '\n Hardware modules (4):\n  1. Handle: 10; "primary"\n')


NO_HEADSET = policy(BUILT_IN, SUBMIX_IN)
WITH_HEADSET = policy(BUILT_IN, BLUETOOTH, SUBMIX_IN)


class Judgement(unittest.TestCase):
    def test_the_virtual_source_is_accepted(self):
        for line in (SUBMIX, SUBMIX_LIVE, STARTED): self.assertIsNone(helper.trouble(line), line)

    def test_every_real_microphone_is_refused_by_name(self):
        for line in (PICKED_PHONE, HEADSET, COLD_HEADSET, MOVED):
            said = helper.trouble(line)
            self.assertIsNotNone(said, line)
            self.assertIn('REAL MICROPHONE', said)
            self.assertIn(line.split('AudioCapture: ')[1], said)

    def test_a_route_that_only_begins_or_ends_as_the_virtual_source_is_refused(self):
        for label in ('', 'remote-submix, then Phone', 'Phone, then remote-submix'):
            self.assertIsNotNone(helper.trouble(AT + f'route change={label} at 4096 bytes'), label)
        self.assertIsNotNone(helper.trouble(AT + 'route start= kind=NONE reason=AUTO target=Phone'))

    def test_an_ending_without_words_is_an_ending_and_completed_is_not(self):
        for line in (NO_SPEECH, CANCELLED, KEPT): self.assertIn('without an insertion', helper.trouble(line) or '', line)
        for line in (COMPLETED, INSERTED): self.assertIsNone(helper.trouble(line), line)


class ConnectedMicrophones(unittest.TestCase):
    def test_a_headset_is_named_and_its_speaker_side_alone_is_not_a_microphone(self):
        self.assertEqual(helper.headset_microphones(WITH_HEADSET), ['Storm'])
        self.assertEqual(helper.headset_microphones(NO_HEADSET), [])

    def test_a_low_energy_headset_counts_and_a_wired_one_does_not(self):
        low_energy = BLUETOOTH.replace('AUDIO_DEVICE_IN_BLUETOOTH_SCO_HEADSET', 'AUDIO_DEVICE_IN_BLE_HEADSET')
        wired = BLUETOOTH.replace('AUDIO_DEVICE_IN_BLUETOOTH_SCO_HEADSET', 'AUDIO_DEVICE_IN_WIRED_HEADSET')
        self.assertEqual(helper.headset_microphones(policy(BUILT_IN, low_energy)), ['Storm'])
        self.assertEqual(helper.headset_microphones(policy(BUILT_IN, wired)), [])

    def test_a_list_that_cannot_be_read_whole_is_never_no_headset(self):
        for dump in ('', OUTPUTS, policy(BUILT_IN, count=2), NO_HEADSET + NO_HEADSET):
            with self.assertRaisesRegex(RuntimeError, 'Cannot read which microphones'): helper.headset_microphones(dump)


# One file, three programs: `adb` as run.py calls it, and the two compilers as no-ops.
FAKE_TOOL = '''#!{python} -I
import json, sys, time
from pathlib import Path
here = Path({here!r}); script = json.loads((here / 'script.json').read_text())
if Path(sys.argv[0]).name != 'adb' or sys.argv[3] == 'push': sys.exit(0)
def did(word):
    with open(here / 'did.txt', 'a') as log: log.write(word + '\\n')
def say(line): print(line, flush=True)
def until(*words):
    while not (seen := [w for w in words if w in (here / 'did.txt').read_text().split()]): time.sleep(0.01)
    return seen[0]
if sys.argv[3] == 'logcat':
    for line in script['before']: say(line)
    until('toggle')
    for line in script['start']: say(line)
    until('stop', 'cancel')
    for line in script['stop']: say(line)
    time.sleep(60)
command = sys.argv[4]
if 'app_process' in command:
    say('READY uid=10584 route=REMOTE_SUBMIX type=25 flags=2 render=false')
    for word, answer in (('ARM', 'ARMED'), ('GO', 'INJECTED'), ('CLOSE', 'CLEANED')):
        if sys.stdin.readline().strip() != word: sys.exit(1)
        did(word)
        if word == 'GO': time.sleep(script['speech_s'])
        say(answer)
    sys.exit(0)
if '-a android.intent.action.ASSIST' in command and 'com.envi.wispr/.ui.VoiceInputActivity' in command:
    did('toggle')
if 'content://com.envi.wispr.devlog' in command:
    if '--method status' in command:
        say(script['devlog_status'])
    elif '--method stopDictation' in command:
        did('stop')
        say(script['stop_response'])
    elif '--method cancelDictation' in command:
        did('cancel')
        say(script['cancel_response'])
if 'volume' in command: say('volume is 7 in range [0..15]')
if 'media.audio_policy' in command: say(script['policy'])
say('SILENT_RC=0')
'''


class WholeTake(unittest.TestCase):
    """`run.run()` itself, with a fake phone. `did` is what reached it, in order."""

    def take(self, start, stop=(), dump=NO_HEADSET, before=(), speech_s=0.0,
             devlog_status='Result: Bundle[{detailedLog=false, keepRecordings=false, dictationControl=stop,cancel}]',
             stop_response='Result: Bundle[{dispatched=true, alreadyIdle=false}]',
             cancel_response='Result: Bundle[{dispatched=true, alreadyIdle=false}]'):
        with tempfile.TemporaryDirectory(prefix='silent-test-') as temp:
            temp = Path(temp)
            (temp / 'did.txt').touch()
            (temp / 'script.json').write_text(json.dumps(
                {'before': before, 'start': start, 'stop': stop, 'policy': dump, 'speech_s': speech_s,
                 'devlog_status': devlog_status, 'stop_response': stop_response, 'cancel_response': cancel_response}))
            for tool in ('adb', 'jdk/bin/javac', 'sdk/build-tools/34.0.0/d8'):
                path = temp / tool
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(FAKE_TOOL.format(python=sys.executable, here=str(temp)))
                path.chmod(0o755)
            phone = dict(ADB=str(temp / 'adb'), device=lambda serial: serial, ready=lambda: True, bound=lambda: True,
                         recording=lambda: False, journal_mark=lambda: 0, restore=lambda since: 'nothing owed',
                         tree=lambda: [{'kind': 'EditText', 'text': 'Call me at noon.'}])
            argv = ['run.py', '--serial', 'fake', '--pcm', '/data/local/tmp/x.pcm', '--expect', 'Call me at noon.',
                    '--receipt', str(temp / 'receipt')]
            error, began = None, time.monotonic()
            with mock.patch.multiple(helper.eyes, **phone), mock.patch.object(sys, 'argv', argv), \
                    mock.patch.dict(os.environ, ANDROID_HOME=str(temp / 'sdk'), JAVA_HOME=str(temp / 'jdk')), \
                    contextlib.redirect_stdout(io.StringIO()) as out:
                try: helper.run()
                except RuntimeError as refusal: error = str(refusal)
            return error, (temp / 'did.txt').read_text().split(), out.getvalue(), time.monotonic() - began

    def test_a_take_on_the_virtual_source_passes(self):
        error, did, out, _ = self.take([STARTED, SUBMIX, SUBMIX_LIVE], [COMPLETED, INSERTED])
        self.assertIsNone(error)
        self.assertIn('PASS media_volume_before=7 after=7', out)
        self.assertEqual(did, ['ARM', 'toggle', 'GO', 'stop', 'CLOSE'])

    def test_a_real_microphone_is_cancelled_before_any_speech(self):
        for line in (PICKED_PHONE, HEADSET, COLD_HEADSET):
            error, did, _, _ = self.take([STARTED, line], [CANCELLED])
            self.assertIn('REAL MICROPHONE', error or '', line)
            self.assertEqual(did, ['ARM', 'toggle', 'cancel'], line)

    def test_a_take_that_never_names_its_source_is_cancelled(self):
        with mock.patch.object(helper.time, 'monotonic', side_effect=fast_clock(20)):
            error, did, _, _ = self.take([STARTED])
        self.assertIn('Deadline waiting for route start=', error or '')
        self.assertEqual(did, ['ARM', 'toggle', 'cancel'])

    def test_a_connected_headset_stops_the_run_before_a_take_exists(self):
        error, did, _, _ = self.take([STARTED, HEADSET], dump=WITH_HEADSET)
        self.assertIn('Bluetooth headset with a microphone is connected (Storm)', error or '')
        self.assertEqual(did, [])

    def test_a_take_that_ends_without_words_fails_at_once(self):
        for ending in (NO_SPEECH, CANCELLED):
            error, _, _, took = self.take([STARTED, SUBMIX], [ending])
            self.assertIn('without an insertion', error or '', ending)
            self.assertLess(took, 10, ending)  # the old wait was 40 s

    def test_a_take_that_ends_or_moves_during_the_speech_fails_before_the_speech_is_over(self):
        for line in (NO_SPEECH, MOVED):
            error, did, _, _ = self.take([STARTED, SUBMIX, line], speech_s=6)
            self.assertIsNotNone(error, line)
            self.assertIn('cancel', did, line)
            self.assertNotIn('stop', did, line)

    def test_the_take_before_this_one_is_not_judged(self):
        error, _, _, _ = self.take([STARTED, SUBMIX], [COMPLETED, INSERTED], before=[NO_SPEECH])
        self.assertIsNone(error)

    def test_a_build_without_devlog_dictation_control_is_refused_before_opening_the_mic(self):
        error, did, _, _ = self.take(
            [STARTED, SUBMIX],
            [COMPLETED, INSERTED],
            devlog_status='Result: Bundle[{detailedLog=false, keepRecordings=false}]',
        )
        self.assertIn('dictationControl=stop,cancel', error or '')
        self.assertEqual(did, [])

    def test_a_live_stop_dispatch_failure_is_not_ignored(self):
        error, did, _, _ = self.take(
            [STARTED, SUBMIX, SUBMIX_LIVE],
            [COMPLETED, INSERTED],
            stop_response='Result: Bundle[{dispatched=false, alreadyIdle=false}]',
        )
        self.assertIn('stopDictation failed', error or '')
        self.assertIn('cancel', did)


def fast_clock(times):
    """The real clock run `times` as fast, so a bounded wait is reached without waiting for it."""
    real, zero = time.monotonic, time.monotonic()
    return lambda: zero + (real() - zero) * times


if __name__ == '__main__':
    # `run.py` leaves its pipes to its own exit; here that would print a warning per take.
    unittest.main(warnings='ignore')
