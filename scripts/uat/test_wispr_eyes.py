#!/usr/bin/env python3
"""Tests for Wispr Eyes that need no phone.

    python3 scripts/uat/test_wispr_eyes.py

The parts worth testing here are the SAFETY rules, not the adb plumbing. Each rule below exists because
something went wrong driving the founder's phone by hand on 2026-09-06, and a rule nobody tests is a
comment (`tools-and-apps.md` RULE: reproduce-the-regression-before-building-the-guard).

The screen is a fixture, so these run anywhere and are fast. What they cannot cover is whether `adb`
behaves, which is what the device commands are for.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import os  # noqa: E402
# NO PHONE-SIDE AGENT IN THE FIXTURE RUNS: every row drives a fake `_adb`, and an agent start would reach for
# a real device. The agent rows below install their own fakes.
os.environ["WISPR_AGENT"] = "off"
import wispr_eyes as eyes  # noqa: E402


# The shape a real dump has: two identically-labelled buttons, one of which deletes a 484 MB model.
TWO_REMOVES = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="S1-mini" bounds="[112,700][504,760]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="484.2 MB on this phone" bounds="[112,768][504,813]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="Remove" bounds="[180,880][335,937]" package="com.envi.wispr" clickable="true" enabled="true" />
  <node text="Development models folder" bounds="[112,1500][900,1560]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="12.3 MB on this phone" bounds="[112,1620][504,1682]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="Remove" bounds="[180,1749][335,1806]" package="com.envi.wispr" clickable="true" enabled="true" />
  <node text="" content-desc="Open settings menu" bounds="[12,183][156,327]" package="com.envi.wispr" clickable="true" enabled="true" />
</hierarchy>"""

# Two labels where one is a PREFIX of the other, so exact and substring matching disagree. Without a
# screen like this, a row claiming to test exact matching passes with exact matching deleted.
EXACT_VS_SUBSTRING = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="Remove" bounds="[180,880][335,937]" package="com.envi.wispr" clickable="true" enabled="true" />
  <node text="Remove all models" bounds="[180,1000][600,1057]" package="com.envi.wispr" clickable="true" enabled="true" />
</hierarchy>"""

ONE_BUTTON_TWO_NODES = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="Update" bounds="[700,820][868,884]" package="com.android.vending" clickable="true" enabled="true">
    <node text="Update" bounds="[700,820][868,884]" package="com.android.vending" clickable="false" enabled="true" />
  </node>
</hierarchy>"""

# #315, observed 2026-09-24 on the emulator: an AI Polish provider tile carries its name as its own
# description (same box as the tile) AND as a TextView child, at different centres. One press.
ONE_TILE_NAME_TWICE = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="" bounds="[477,940][867,1168]" package="com.envi.wispr" clickable="true" enabled="true">
    <node text="" content-desc="Gemini" bounds="[477,940][867,1168]" package="com.envi.wispr" clickable="false" enabled="true" />
    <node text="Gemini" bounds="[600,1076][744,1129]" package="com.envi.wispr" clickable="false" enabled="true" />
  </node>
</hierarchy>"""

# The case the #315 rule must still refuse: one clickable list holding two rows that each say "Gemini".
# They share the list as their nearest clickable ancestor, but they are two places, not one.
ONE_LIST_TWO_ROWS = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="" bounds="[0,800][1080,1400]" package="com.envi.wispr" clickable="true" enabled="true">
    <node text="Gemini" bounds="[100,900][400,960]" package="com.envi.wispr" clickable="false" enabled="true" />
    <node text="Gemini" bounds="[100,1200][400,1260]" package="com.envi.wispr" clickable="false" enabled="true" />
  </node>
</hierarchy>"""

# #315 review round 1: a control whose own box carries the name, with a SIBLING button drawn over its
# centre. Pressing the control's centre would press the sibling, so this must refuse.
ONE_TILE_SIBLING_OVER_CENTRE = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="" bounds="[0,0][1000,1000]" package="com.envi.wispr" clickable="false" enabled="true">
    <node text="" content-desc="Gemini" bounds="[0,0][1000,1000]" package="com.envi.wispr" clickable="true" enabled="true">
      <node text="Gemini" bounds="[100,700][200,750]" package="com.envi.wispr" clickable="false" enabled="true" />
    </node>
    <node text="Remove" bounds="[450,450][550,550]" package="com.envi.wispr" clickable="true" enabled="true" />
  </node>
</hierarchy>"""

# #315 review round 1: two SEPARATE clickable controls with one box, each holding a matching label.
TWO_CONTROLS_ONE_BOX = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="" bounds="[0,0][1000,1000]" package="com.envi.wispr" clickable="false" enabled="true">
    <node text="" content-desc="Gemini" bounds="[0,0][1000,1000]" package="com.envi.wispr" clickable="true" enabled="true" />
    <node text="" bounds="[0,0][1000,1000]" package="com.envi.wispr" clickable="true" enabled="true">
      <node text="Gemini" bounds="[100,700][200,750]" package="com.envi.wispr" clickable="false" enabled="true" />
    </node>
  </node>
</hierarchy>"""

NOTHING_OF_OURS = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="Gmail" bounds="[0,100][100,200]" package="com.google.android.apps.nexuslauncher" clickable="true" enabled="true" />
</hierarchy>"""

RECORDER = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="0:04" bounds="[150,150][300,240]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="LISTENING" bounds="[560,170][760,220]" package="com.envi.wispr" clickable="false" enabled="true" />
  <node text="" content-desc="Cancel" bounds="[770,140][900,260]" package="com.envi.wispr" clickable="true" enabled="true" />
  <node text="" content-desc="Stop" bounds="[910,140][1040,260]" package="com.envi.wispr" clickable="true" enabled="true" />
</hierarchy>"""



ANOTHER_APP = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="Remove" bounds="[10,10][90,90]" package="com.android.settings" clickable="true" enabled="true" />
</hierarchy>"""

# A real recorder window, trimmed from `dumpsys window windows` on the founder's phone, 2026-09-06.
PILL_SHOWING = """  Window #2 Window{28b96f u0 EnviousWispr recording controls}:
    mOwnerUid=10567 showForAllUsers=false package=com.envi.wispr appop=CREATE_ACCESSIBILITY_OVERLAY
    mAttrs={(0,138)(1013xwrap) gr=TOP CENTER ty=ACCESSIBILITY_OVERLAY fmt=TRANSLUCENT
    Requested w=1013 h=167 mLayoutSeq=2715
    mHasSurface=true isReadyForDisplay()=true
    Frames: parent=[0,0][1080,2340] frame=[33,138][1046,305] last=[33,138][1046,305]
    Surface: shown=true      mDrawState=HAS_DRAWN       mLastHidden=false
    isOnScreen=true
    isVisible=true
    WindowStateAnimator{839f4bd EnviousWispr recording controls}:
    mSurface=Surface(name=EnviousWispr recording controls$_29457#2486)"""

# The same window, created but never painted. It exists, and the user sees nothing.
PILL_NOT_DRAWN = """  Window #2 Window{28b96f u0 EnviousWispr recording controls}:
    Requested w=1013 h=167 mLayoutSeq=2715
    mHasSurface=false isReadyForDisplay()=false
    Frames: parent=[0,0][1080,2340] frame=[33,138][1046,305] last=[0,0][0,0]
    Surface: shown=false     mDrawState=NO_SURFACE      mLastHidden=true
    isOnScreen=false
    isVisible=false"""

# A real switch and a single-choice group, side by side, exactly as the phone reports them. The Clipboard
# switch is clickable while ON; the chosen member of the AI Polish group is not, and that is the ONLY
# thing telling them apart.
SWITCH_AND_CHOICE = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node bounds="[0,0][1080,2340]" package="com.envi.wispr" class="android.widget.FrameLayout" checkable="false" clickable="false" enabled="true" text="">
    <node bounds="[56,600][1024,760]" package="com.envi.wispr" class="android.view.View" checkable="true" checked="true" clickable="true" enabled="true" text="">
      <node bounds="[74,620][900,680]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Smart insertion" />
      <node bounds="[74,690][900,740]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Match spacing to the text around your cursor." />
    </node>
    <node bounds="[56,900][350,1060]" package="com.envi.wispr" class="android.view.View" checkable="true" checked="false" clickable="true" enabled="true" text="">
      <node bounds="[74,980][300,1040]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Off" />
    </node>
    <node bounds="[370,900][660,1060]" package="com.envi.wispr" class="android.view.View" checkable="true" checked="true" clickable="false" enabled="true" text="">
      <node bounds="[380,980][650,1040]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="This phone" />
    </node>
    <node bounds="[680,900][1024,1060]" package="com.envi.wispr" class="android.view.View" checkable="true" checked="false" clickable="true" enabled="true" text="">
      <node bounds="[700,980][1000,1040]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Cloud" />
    </node>
    <node bounds="[56,1200][1024,1300]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Cancel" />
  </node>
</hierarchy>"""

# The same window with EVERY signal healthy except one. Without a fixture like this, a row claiming to
# test the drawn state passes with the drawn check deleted, because some other false signal carries it.
PILL_SHOWN_BUT_NOT_DRAWN = PILL_SHOWING.replace("mDrawState=HAS_DRAWN", "mDrawState=NO_SURFACE")

PASSED, FAILED = [], []


def check(name, condition, detail=""):
    (PASSED if condition else FAILED).append(name)
    print(f"{'  ok  ' if condition else ' FAIL '} {name}{'' if condition else f'  <- {detail}'}")


def with_screen(xml):
    """Point the module at a fixture screen instead of a phone."""
    eyes._STATE["tree"] = None
    eyes._STATE["serial"] = "fixture"
    original = eyes._adb
    eyes._adb = lambda command, timeout=60, check=True: (
        (0, xml) if command.startswith("cat ") else (0, "")
    )
    return original


def with_window(dump):
    """Point the module at a fixture `dumpsys window windows`, and at an empty node tree.

    The empty tree is the POINT, not a shortcut: the recorder window is genuinely absent from the node
    tree on the real phone, so a fixture that supplied one would let a reader written against the wrong
    eye pass here and fail on hardware.
    """
    eyes._STATE["tree"] = None
    eyes._STATE["serial"] = "fixture"
    original = eyes._adb
    eyes._adb = lambda command, timeout=60, check=True: (
        (0, dump) if command.startswith("dumpsys window") else
        (0, "<?xml version='1.0'?><hierarchy rotation=\"0\"></hierarchy>") if command.startswith("cat ") else
        (0, "")
    )
    return original


def restore_adb(original):
    eyes._adb = original


# ---- pick-one chips, radio groups and real switches, as the #218 emulator read them -------------------
# Measured 2026-09-23 on emulator-5554, AI Polish tab: every Writing style chip is a checkable View holding
# a TextView and a CheckBox, and the CHOSEN chip stays clickable. The polish engine choice holds a
# RadioButton and its chosen member is not clickable. A real switch row holds neither mark. The Tone
# group wraps, so `Formal` sits on a second line below `Casual`.
CHIP_ROWS = {
    # label: (bounds, group, mark)
    "Casual": ((108, 1552, 342, 1696), "tone", "CheckBox"),
    "Semi-casual": ((366, 1552, 718, 1696), "tone", "CheckBox"),
    "Semi-formal": ((742, 1552, 1096, 1696), "tone", "CheckBox"),
    "Formal": ((108, 1696, 344, 1840), "tone", "CheckBox"),
    "Prose": ((108, 2056, 321, 2200), "structure", "CheckBox"),
    "Lists": ((345, 2056, 535, 2200), "structure", "CheckBox"),
    # Chips that LOOK pick-one (one chosen) but let several be on: the harness must find out by pressing.
    "Emoji": ((108, 2300, 321, 2380), "extras", "CheckBox"),
    "Hashtags": ((345, 2300, 535, 2380), "extras", "CheckBox"),
    "Off": ((60, 580, 450, 796), "engine", "RadioButton"),
    "This phone": ((477, 580, 867, 796), "engine", "RadioButton"),
    "Cloud": ((894, 580, 1284, 796), "engine", "RadioButton"),
    # Two real switches side by side in one column, so "adjacent checkables" alone is not a group.
    "Smart insertion": ((60, 900, 1284, 1100), None, None),
    "Restore clipboard": ((60, 1103, 1284, 1300), None, None),
}
CHIP_START = {"Casual": False, "Semi-casual": False, "Semi-formal": True, "Formal": False,
              "Prose": False, "Lists": True, "Emoji": True, "Hashtags": False,
              "Off": False, "This phone": True, "Cloud": False,
              "Smart insertion": True, "Restore clipboard": False}
PICK_ONE = {"tone", "structure", "engine"}


def chip_screen(state, hidden=()):
    """The AI Polish tab as XML, rendered from `state`, in the sibling order the emulator reported.

    `hidden` rows are scrolled out of view, so they are absent from the tree, as on the phone.
    """
    def row(label):
        if label in hidden:
            return ""
        (x0, y0, x1, y1), group, mark = CHIP_ROWS[label]
        on = "true" if state[label] else "false"
        # A radio group's chosen member is not clickable; a chip and a switch always are.
        click = "false" if (mark == "RadioButton" and state[label]) else "true"
        child = (f'<node bounds="[{x0 + 10},{y0 + 10}][{x1 - 10},{y1 - 10}]" package="com.envi.wispr" '
                 f'class="android.widget.{mark}" checkable="false" clickable="false" enabled="true" text="" />'
                 if mark else
                 f'<node bounds="[{x1 - 200},{y0 + 10}][{x1 - 10},{y1 - 10}]" package="com.envi.wispr" '
                 'class="android.view.View" checkable="false" clickable="false" enabled="true" text="" />')
        return (f'<node bounds="[{x0},{y0}][{x1},{y1}]" package="com.envi.wispr" class="android.view.View" '
                f'checkable="true" checked="{on}" clickable="{click}" enabled="true" text="">'
                f'<node bounds="[{x0 + 20},{y0 + 20}][{x0 + 100},{y0 + 60}]" package="com.envi.wispr" '
                f'class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="{label}" />'
                f'{child}</node>')

    def text(label, y):
        return (f'<node bounds="[108,{y}][400,{y + 60}]" package="com.envi.wispr" class="android.widget.TextView" '
                f'checkable="false" clickable="false" enabled="true" text="{label}" />')

    tabs = "".join(
        f'<node bounds="[{i * 336},2800][{i * 336 + 336},2990]" package="com.envi.wispr" class="android.view.View" '
        f'checkable="false" clickable="{"false" if name == "AI Polish" else "true"}" enabled="true" '
        f'selected="{"true" if name == "AI Polish" else "false"}" text="">'
        f'<node bounds="[{i * 336 + 40},2900][{i * 336 + 300},2960]" package="com.envi.wispr" '
        f'class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="{name}" /></node>'
        for i, name in enumerate(eyes.TABS))
    body = (text("Engine", 500) + "".join(row(l) for l in ("Off", "This phone", "Cloud"))
            + "".join(row(l) for l in ("Smart insertion", "Restore clipboard"))
            + text("Tone", 1480) + "".join(row(l) for l in ("Casual", "Semi-casual", "Semi-formal", "Formal"))
            + text("Structure", 1984) + "".join(row(l) for l in ("Prose", "Lists"))
            + text("Extras", 2240) + "".join(row(l) for l in ("Emoji", "Hashtags")))
    return ("<?xml version='1.0' encoding='UTF-8'?><hierarchy rotation=\"0\">"
            '<node bounds="[0,0][1344,2992]" package="com.envi.wispr" class="android.widget.FrameLayout" '
            'checkable="false" clickable="false" enabled="true" text="">'
            f'<node bounds="[0,0][1344,2790]" package="com.envi.wispr" class="android.view.View" '
            f'checkable="false" clickable="false" enabled="true" text="">{body}</node>{tabs}</node></hierarchy>')


def chip_phone(state, presses, hidden=(), ignore=None):
    """A phone that renders `state` and applies each press the way the app does.

    `ignore` is a list of labels whose NEXT press lands and does nothing, like a tap lost mid-animation.
    """
    def fake(command, timeout=60, check=True):
        if command.startswith("cat "):
            return 0, chip_screen(state, hidden)
        tapped = re.fullmatch(r"input tap (\d+) (\d+)", command)
        if tapped:
            x, y = int(tapped.group(1)), int(tapped.group(2))
            hit = [l for l, (b, _, _) in CHIP_ROWS.items() if b[0] <= x <= b[2] and b[1] <= y <= b[3]]
            assert len(hit) == 1, (x, y, hit)
            label = hit[0]
            presses.append(label)
            if ignore and label in ignore:
                ignore.remove(label)
                return 0, ""
            group = CHIP_ROWS[label][1]
            if group in PICK_ONE:
                for other, (_, g, _) in CHIP_ROWS.items():
                    if g == group:
                        state[other] = other == label
            else:
                state[label] = not state[label]
            return 0, ""
        return 0, ""
    return fake


# The Microphone page as the emulator showed it 2026-09-23: its title beside Back, and an "Access" row
# whose value is ALSO the word Microphone.
MICROPHONE_PAGE = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node bounds="[0,0][1344,2992]" package="com.envi.wispr" class="android.widget.FrameLayout" checkable="false" clickable="false" enabled="true" text="">
    <node bounds="[12,183][156,327]" package="com.envi.wispr" class="android.widget.Button" checkable="false" clickable="true" enabled="true" text="" content-desc="Back" />
    <node bounds="[168,214][536,295]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Microphone" />
    <node bounds="[108,560][400,610]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Access" />
    <node bounds="[186,623][465,684]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Microphone" />
  </node>
</hierarchy>"""

# A screen that shows the word Microphone as body text and a Back button, but whose TITLE is another page.
STORAGE_PAGE_SAYING_MICROPHONE = MICROPHONE_PAGE.replace(
    '[168,214][536,295]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Microphone"',
    '[168,214][536,295]" package="com.envi.wispr" class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Storage"')


def test_pick_one_groups():
    """Rows for the two #218 emulator-pass gaps: pick-one chips read as switches, and a doubled page name."""
    import tempfile
    import types
    originals = {name: getattr(eyes, name) for name in ("_adb", "_JOURNAL", "ready", "time", "reveal")}
    eyes._JOURNAL = Path(tempfile.mkdtemp()) / "restore.json"
    eyes._STATE["serial"] = "fixture"
    eyes._STATE["tree"] = None
    eyes.ready = lambda: True
    real_time = originals["time"]
    eyes.time = types.SimpleNamespace(sleep=lambda s: None, monotonic=real_time.monotonic, time=real_time.time)
    state, presses = dict(CHIP_START), []
    eyes._adb = chip_phone(state, presses)
    try:
        # ---- which controls are a pick-one choice ---------------------------------------------------
        def way(label):
            try:
                return eyes.one_way(label)
            except Exception as why:  # a refusal here is a wrong answer, not a crash of the suite
                return f"raised {why}"
        check("a chosen chip that stays clickable is a pick-one choice", way("Semi-formal") is True, way("Semi-formal"))
        check("an unchosen chip in that group is too", way("Casual") is True, way("Casual"))
        check("a chip wrapped onto the group's second line is too", way("Formal") is True, way("Formal"))
        check("the two-chip Structure group is pick-one", way("Prose") is True and way("Lists") is True,
              (way("Prose"), way("Lists")))
        check("a radio group is still pick-one", way("Off") is True and way("This phone") is True)
        check("a real switch beside another switch is still a switch",
              way("Smart insertion") is False and way("Restore clipboard") is False,
              (way("Smart insertion"), way("Restore clipboard")))

        # ---- a pick-one chip is never flipped as a switch, and never journaled as one ----------------
        try:
            eyes.set_switch("Prose", True, where="AI Polish")
            check("set_switch refuses a pick-one chip", False, "it pressed Prose as a switch")
        except eyes.Blocked as refusal:
            check("set_switch refuses a pick-one chip", "cannot be undone" in str(refusal), refusal)
        check("and writes no switch debt for it", not any(w == "switch" for w, _ in eyes._owed()), eyes._owed())
        check("and presses nothing", presses == [], presses)
        state.update(CHIP_START)
        with eyes._journal_locked():
            for entry in list(eyes._owed()):
                eyes._settled_locked(entry, eyes._STATE["serial"])

        # ---- choose() picks by name, journals the group, and puts it back by name ------------------
        def pay_book():
            """Run restore() over every debt in the book; the refusal, or None when all were paid."""
            try:
                with eyes._journal_locked():
                    for entry in list(eyes._owed()):
                        eyes._restore_one(entry)
                        eyes._settled_locked(entry, eyes._STATE["serial"])
            except eyes.Blocked as why:
                return why
            return None

        def clear_book():
            with eyes._journal_locked():
                for entry in list(eyes._owed()):
                    eyes._settled_locked(entry, eyes._STATE["serial"])

        # A view that SCROLLS: rows listed in `view` are out of sight until reveal() brings them in, as
        # on the phone. The fixture has no scrollable node, so reveal() is modelled rather than driven.
        view = []
        real_reveal = eyes.reveal

        def scrolling_reveal(label, *args, **kwargs):
            if label in view:
                view.remove(label)
            return real_reveal(label, *args, **kwargs)

        eyes.reveal = scrolling_reveal
        eyes._adb = chip_phone(state, presses, hidden=view)

        choose = getattr(eyes, "choose", None)
        check("there is a call that picks a group member by name", callable(choose))
        if callable(choose):
            before = choose("Casual", where="AI Polish")
            check("choose() answers the group as it was",
                  before == {"Casual": False, "Semi-casual": False, "Semi-formal": True, "Formal": False}, before)
            check("the pick moved to Casual", state["Casual"] and not state["Semi-formal"], state)
            owed = eyes._owed()
            check("the debt is a choice debt naming the group and the pressed chip, not a switch debt",
                  [w for w, _ in owed] == ["choice"]
                  and json.loads(owed[0][1]) == {"where": "AI Polish", "group": before, "pressed": "Casual"}, owed)
            choose("Semi-formal", where="AI Polish")
            check("choosing the original back by name restores it",
                  state["Semi-formal"] and not state["Casual"], state)
            check("and settles the debt", eyes._owed() == [], eyes._owed())

            # A debt left by an interrupted run is paid from the book alone, by name.
            choose("Prose", where="AI Polish")
            check("an interrupted pick is owed", [w for w, _ in eyes._owed()] == ["choice"], eyes._owed())
            check("restore puts Structure back on Lists by name",
                  pay_book() is None and state["Lists"] and not state["Prose"] and eyes._owed() == [],
                  (state, eyes._owed()))

            # Chips that let several be on: ONE press, then a refusal; restore() turns the pressed chip off.
            presses.clear()
            try:
                choose("Hashtags", where="AI Polish")
                check("a group that allows several on is refused as pick-one", False, "it accepted Hashtags")
            except eyes.Blocked as refusal:
                check("a group that allows several on is refused as pick-one", "several" in str(refusal), refusal)
            check("with one press and no second press to undo it, and the debt kept",
                  presses == ["Hashtags"] and state["Emoji"] and state["Hashtags"]
                  and [w for w, _ in eyes._owed()] == ["choice"], (presses, state, eyes._owed()))
            check("restore turns the pressed chip off, keeps the original, and pays the debt",
                  pay_book() is None and state["Emoji"] and not state["Hashtags"] and eyes._owed() == [],
                  (state, eyes._owed()))

            # Codex r6 P1: the same debt with the pressed chip scrolled out of view. restore() brings it
            # into view by name and turns it off; it never settles on the original alone.
            choose_refused = False
            try:
                choose("Hashtags", where="AI Polish")
            except eyes.Blocked:
                choose_refused = True
            view.append("Hashtags")
            reveals = []
            eyes.reveal = lambda label, *a, **k: (reveals.append(label), scrolling_reveal(label, *a, **k))[1]
            check("restore brings an off-screen pressed chip into view and turns it off",
                  choose_refused and pay_book() is None and "Hashtags" in reveals
                  and state["Emoji"] and not state["Hashtags"] and eyes._owed() == [], (state, eyes._owed(), reveals))
            eyes.reveal = scrolling_reveal
            # And when it cannot be brought into view at all, the debt is KEPT, never cleared.
            try:
                choose("Hashtags", where="AI Polish")
            except eyes.Blocked:
                pass
            eyes.reveal = lambda label, *a, **k: False if label == "Hashtags" else scrolling_reveal(label, *a, **k)
            refusal = pay_book()
            check("a pressed chip that cannot be read keeps its debt",
                  refusal is not None and [w for w, _ in eyes._owed()] == ["choice"] and state["Hashtags"],
                  (refusal, eyes._owed(), state))
            eyes.reveal = scrolling_reveal
            check("and a later restore pays it", pay_book() is None and not state["Hashtags"] and eyes._owed() == [],
                  (state, eyes._owed()))

            # Codex r1 P2: two already on, and one of them asked for. Pressing it would turn it OFF; the
            # call must refuse before pressing anything.
            state.update(CHIP_START, Hashtags=True)
            presses.clear()
            try:
                choose("Emoji", where="AI Polish")
                check("an already-chosen chip in a several-on group is refused", False, "it accepted Emoji")
            except eyes.Blocked as refusal:
                check("an already-chosen chip in a several-on group is refused", "several" in str(refusal), refusal)
            check("and nothing is pressed or owed, both stay on",
                  presses == [] and eyes._owed() == [] and state["Emoji"] and state["Hashtags"],
                  (presses, eyes._owed(), state))
            check("a chip is never a switch, even with two on", way("Emoji") is True, way("Emoji"))
            state.update(CHIP_START)

        # ---- a chip with part of its group out of view is still never a switch (Codex r1, r6) -------
        for hidden_now, label, wanted in ((["Semi-formal", "Formal"], "Casual", True),
                                          (["Semi-casual", "Semi-formal", "Formal"], "Casual", True),
                                          (["Casual", "Semi-casual", "Formal"], "Semi-formal", False)):
            view[:] = hidden_now
            presses.clear()
            check(f"{label} with {', '.join(hidden_now)} out of view is one-way", way(label) is True, way(label))
            try:
                eyes.set_switch(label, wanted, where="AI Polish")
                check(f"and set_switch refuses {label}", False, f"it pressed {label}")
            except eyes.Blocked as refusal:
                check(f"and set_switch refuses {label}", "cannot be undone" in str(refusal), refusal)
            check(f"pressing and owing nothing for {label}", presses == [] and eyes._owed() == [],
                  (presses, eyes._owed()))
        # Codex r2: the chosen chip off screen with two unchosen chips in view. A pick from here would
        # record no member to choose back.
        view[:] = ["Semi-formal", "Formal"]
        if callable(choose):
            eyes.reveal = real_reveal
            try:
                choose("Casual", where="AI Polish")
                check("choose() refuses a group whose chosen member is off screen", False, "it pressed Casual")
            except eyes.Blocked as refusal:
                check("choose() refuses a group whose chosen member is off screen", "whole group" in str(refusal), refusal)
            check("and presses and owes nothing", presses == [] and eyes._owed() == [], (presses, eyes._owed()))
            eyes.reveal = scrolling_reveal

            # A pick made with part of the group in view is put back from a view showing all of it,
            # and a second pick in the same group does not replace the first record.
            view[:] = ["Formal"]
            choose("Casual", where="AI Polish")
            view[:] = []
            choose("Formal", where="AI Polish")
            owed = eyes._owed()
            check("two picks in one group keep only the first record",
                  len(owed) == 1 and json.loads(owed[0][1])["group"].get("Semi-formal") is True, owed)
            check("restore chooses the recorded member back by name from a fuller view",
                  pay_book() is None and state["Semi-formal"] and not state["Casual"] and not state["Formal"], state)
            # And a choice back to the original from a narrower view settles a record made from a wider one.
            choose("Casual", where="AI Polish")
            view[:] = ["Formal", "Semi-casual"]
            choose("Semi-formal", where="AI Polish")
            check("choosing the original back settles the record whatever part is in view", eyes._owed() == [], eyes._owed())

            # Codex r5: the recorded original in view, the CURRENT pick scrolled off.
            view[:] = []
            choose("Prose", where="AI Polish")
            view[:] = ["Prose"]
            check("restore chooses the original back while the current pick is off screen",
                  pay_book() is None and state["Lists"] and not state["Prose"] and eyes._owed() == [],
                  (state, eyes._owed()))
            clear_book()
            state.update(CHIP_START)
        view[:] = []

        # ---- scan's walker never leaves a several-on group changed as a harmless NOTE (Codex r4) -----
        if callable(choose):
            report = eyes._exercise_group("AI Polish", {"Emoji": True, "Hashtags": False})
            check("a several-on group is an ISSUE in the scan, never a NOTE",
                  any(line.startswith("ISSUE") and "Hashtags" in line for line in report)
                  and not any(line.startswith("NOTE") for line in report), report)
            check("and its debt is left for restore(), which pays it",
                  pay_book() is None and state == CHIP_START and eyes._owed() == [], (state, eyes._owed()))

        # Codex r3 P2: a failed read right after a pick must not leave the pick changed.
        exercise_group = getattr(eyes, "_exercise_group", None)
        if callable(exercise_group) and callable(choose):
            state.update(CHIP_START)
            real_choose, real_state = eyes.choose, eyes._group_state
            armed = []

            def choose_then_arm(label, *args, **kwargs):
                # The LAST member walked (sorted), so no later pick in the walk repairs it by accident.
                result = real_choose(label, *args, **kwargs)
                if label == "Semi-casual" and not armed:
                    armed.append(True)
                return result

            def state_that_fails_once(*args, **kwargs):
                if armed == [True]:
                    armed.append("fired")
                    raise eyes.Blocked("the screen could not be read")
                return real_state(*args, **kwargs)

            eyes.choose, eyes._group_state = choose_then_arm, state_that_fails_once
            try:
                report = exercise_group("AI Polish", {"Casual": False, "Semi-casual": False,
                                                      "Semi-formal": True, "Formal": False})
            finally:
                eyes.choose, eyes._group_state = real_choose, real_state
            check("a failed read after a pick is reported", any(l.startswith("ISSUE") for l in report), report)
            check("and the original is chosen back at once, leaving nothing owed",
                  state["Semi-formal"] and not state["Casual"] and eyes._owed() == [], (state, eyes._owed()))

        # The same shape for a real switch: flipped, then the read fails.
        exercise = getattr(eyes, "_exercise_screen", None)
        if callable(exercise):
            state.update(CHIP_START)
            real_switch = eyes.switch
            calls = []

            def switch_that_fails_after_the_flip(label, *args, **kwargs):
                if label == "Restore clipboard" and state["Restore clipboard"] and not calls:
                    calls.append("failed")
                    raise eyes.Blocked("the screen could not be read")
                return real_switch(label, *args, **kwargs)

            eyes.switch = switch_that_fails_after_the_flip
            try:
                report = exercise("AI Polish", {"Restore clipboard": False})
            finally:
                eyes.switch = real_switch
            check("a failed read after a switch flip is reported", any(l.startswith("ISSUE") for l in report), report)
            check("and the switch is flipped back at once, leaving nothing owed",
                  not state["Restore clipboard"] and eyes._owed() == [], (state, eyes._owed()))

        # ---- scan's flip-and-put-back pass on this screen -------------------------------------------
        exercise = getattr(eyes, "_exercise_screen", None)
        check("scan's flip pass is a call of its own", callable(exercise))
        if callable(exercise):
            state.update(CHIP_START)
            report = exercise("AI Polish", eyes.switches())
            text = "\n".join(report)
            check("the only ISSUEs are the several-on group, never a pick-one chip",
                  all("Emoji" in line or "Hashtags" in line for line in report if line.startswith("ISSUE")), text)
            check("each other Tone chip is picked and Tone goes back to Semi-formal",
                  sum(line.startswith("VERIFIED: AI Polish / ") and "back to Semi-formal" in line
                      for line in report) == 3, text)
            check("and Structure is picked and goes back to Lists",
                  any(line.startswith("VERIFIED: AI Polish / ") and "Prose" in line and "back to Lists" in line
                      for line in report), text)
            check("the radio group is still skipped",
                  any(line.startswith("SKIPPED") and "Off" in line for line in report), text)
            check("the several-on chips are reported, not flipped as switches",
                  any("Hashtags" in line and "several" in line for line in report), text)
            check("the real switches still move and come back",
                  any(line.startswith("VERIFIED") and "Smart insertion" in line for line in report), text)
            refusal = pay_book()
            check("every control ends where it started once restore() has run", refusal is None and state == CHIP_START,
                  {k: v for k, v in state.items() if CHIP_START[k] != v})
            check("and the book is empty", eyes._owed() == [], eyes._owed())

        # ---- a page named twice on screen is identified by its title beside Back --------------------
        eyes._adb = lambda command, timeout=60, check=True: (
            (0, MICROPHONE_PAGE) if command.startswith("cat ") else (0, ""))
        try:
            check("the Microphone page is recognised although its name appears twice",
                  eyes.on_screen("Microphone") is True)
        except eyes.Blocked as why:
            check("the Microphone page is recognised although its name appears twice", False, why)
        eyes._adb = lambda command, timeout=60, check=True: (
            (0, STORAGE_PAGE_SAYING_MICROPHONE) if command.startswith("cat ") else (0, ""))
        try:
            check("a page that only mentions Microphone in its body is not the Microphone page",
                  eyes.on_screen("Microphone") is False)
        except eyes.Blocked as why:
            check("a page that only mentions Microphone in its body is not the Microphone page", False, why)
    finally:
        for name, value in originals.items():
            setattr(eyes, name, value)
        eyes._STATE["tree"] = None


def test_enable_auto_paste_cycles_only_ours():
    """#131: rebinding auto-paste must never switch off another accessibility service the founder runs."""
    import tempfile
    import types
    originals = {name: getattr(eyes, name) for name in ("_adb", "_JOURNAL", "bound", "time")}
    eyes._JOURNAL = Path(tempfile.mkdtemp()) / "restore.json"
    eyes._STATE["serial"] = "fixture"
    real_time = originals["time"]
    eyes.time = types.SimpleNamespace(sleep=lambda s: None, monotonic=real_time.monotonic, time=real_time.time)
    reader = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
    ours = eyes.ACCESSIBILITY_SERVICE
    settings = {"enabled_accessibility_services": f"{reader}:{ours}", "accessibility_enabled": "1"}
    seen = []  # every value the list held, in order: the property is about the WHOLE cycle

    def phone(command, timeout=60, check=True, serial=None):
        parts = command.split(" ", 4)
        if command.startswith("settings get secure "):
            return 0, settings.get(parts[3], "null") + "\n"
        if command.startswith("settings put secure "):
            settings[parts[3]] = parts[4].strip("'")
            seen.append(settings.get("enabled_accessibility_services", "null"))
            return 0, ""
        if command.startswith("settings delete secure "):
            settings.pop(parts[3], None)
            seen.append(settings.get("enabled_accessibility_services", "null"))
            return 0, ""
        raise AssertionError(f"unexpected adb: {command}")

    # Named but not bound (an install over the app), bound again once ours is put back after the cycle.
    eyes._adb = phone
    eyes.bound = lambda: len(seen) >= 2 and ours in settings.get("enabled_accessibility_services", "")
    try:
        changed = eyes.enable_auto_paste()
    finally:
        for name, value in originals.items():
            setattr(eyes, name, value)
    check("enable_auto_paste rebinds a named, unbound service", changed is True, (changed, seen))
    check("and the other service stays enabled through every step of the cycle",
          seen and all(reader in value for value in seen), seen)
    check("and ours was really taken out and put back", any(ours not in value for value in seen)
          and ours in settings["enabled_accessibility_services"], seen)
    eyes._STATE["serial"] = None


def test_agent():
    """The phone-side agent (scripts/uat/agent): its protocol, the eye it feeds, and the press path.

    When these fail: a read silently falls back to the slow eye while claiming the fast one, a press goes
    through `input tap` with the agent connected, or `reveal` on another app's page never sees the row.
    """
    import socket
    import threading
    # ---- the protocol: OK <bytes> then the bytes, ERR <message> -----------------------------------
    server = socket.socket(); server.bind(("127.0.0.1", 0)); server.listen(1)
    port = server.getsockname()[1]
    replies = [b"OK 4\npong", "OK 6\nhéllo".encode("utf-8"), b"ERR no such thing\n"]

    def serve():
        conn, _ = server.accept()
        f = conn.makefile("rb")
        for reply in replies:
            f.readline()
            conn.sendall(reply)
        conn.close()
    threading.Thread(target=serve, daemon=True).start()
    link = eyes._AgentLink(port)
    check("the agent link reads a sized reply", link.call("ping") == "pong")
    check("and counts the size in BYTES, so non-ASCII text is read whole", link.call("x") == "héllo")
    try:
        link.call("bogus")
        check("an ERR reply refuses", False, "it returned")
    except eyes.Blocked as refusal:
        check("an ERR reply refuses and names the command", "'bogus'" in str(refusal) and "no such thing" in str(refusal), refusal)
    link.close(); server.close()

    # ---- the eye: an agent dump is the tree, and the state says so ---------------------------------
    original_call, original_adb, original_agent = eyes._agent_call, eyes._adb, eyes._agent
    sent = []

    def fake_agent(line):
        sent.append(line)
        return TWO_REMOVES if line == "dump" else "changed"
    eyes._agent_call = fake_agent
    eyes._agent = lambda: object()
    eyes._adb = lambda command, timeout=60, check=True: (_ for _ in ()).throw(AssertionError(f"raw adb used: {command}"))
    eyes._STATE["tree"], eyes._STATE["eye"] = None, None
    nodes = eyes.tree(refresh=True)
    check("an agent dump is parsed as the screen", len(nodes) == 7 and eyes._STATE["eye"] == "agent", (len(nodes), eyes._STATE["eye"]))
    # ---- the press: through the agent's settle, never `input tap` -----------------------------------
    sent.clear()
    eyes._press_at(10, 20, "7")
    check("a press with the agent is ONE settle command naming the window it aims at",
          sent == ["settle 250 1500 5000 tap 10 20 7"], sent)
    # REVERT: let a press go without a window id, and a target the reading cannot place is pressed blind.
    sent.clear()
    try:
        eyes._press_at(10, 20, None)
        check("with the agent, a press with no window identity refuses", False, sent)
    except eyes.Blocked as refusal:
        check("with the agent, a press with no window identity refuses before sending", "window identity" in str(refusal) and not sent, refusal)
    sent.clear()
    eyes._key(4)
    check("a key with the agent goes through settle too", sent and sent[0].startswith("settle ") and sent[0].endswith(" key 4"), sent)
    # ---- without the agent the old path is used, loudly not silently --------------------------------
    raw = []
    eyes._agent_call = lambda line: None
    eyes._adb = lambda command, timeout=60, check=True: (raw.append(command), (0, ""))[1]
    real_sleep = eyes.time.sleep
    eyes.time.sleep = lambda s: None
    eyes._agent = lambda: None
    eyes._press_at(10, 20, None)
    eyes.time.sleep = real_sleep
    check("with no agent at all a press uses input tap", raw == ["input tap 10 20"], raw)
    eyes._agent_call, eyes._adb, eyes._agent = original_call, original_adb, original_agent
    eyes._STATE["tree"], eyes._STATE["eye"] = None, None

    # ---- an ACTION whose reply is lost is never resent and never handed to input tap (review round 1) --
    # REVERT: let `_agent_call` retry every command, and the tap is sent twice.
    class Dropping:
        def __init__(self):
            self.lines = []
        def call(self, line):
            self.lines.append(line)
            raise OSError("reply lost")
        def close(self):
            pass
    links = []

    def fresh_link():
        links.append(Dropping())
        return links[-1]
    eyes._agent = fresh_link
    eyes._adb = lambda command, timeout=60, check=True: (_ for _ in ()).throw(AssertionError(f"fallback used: {command}"))
    try:
        eyes._press_at(10, 20, "7")
        check("a tap whose reply is lost refuses", False, "it returned")
    except eyes.Blocked as refusal:
        sent_lines = [l for link in links for l in link.lines]
        check("a tap whose reply is lost refuses as unknown, sent ONCE, with no input-tap fallback",
              "unknown" in str(refusal) and sent_lines == ["settle 250 1500 5000 tap 10 20 7"], (str(refusal), sent_lines))
    links.clear()
    check("a READ whose reply is lost is retried once on a fresh link, then given up",
          eyes._agent_call("dump") is None and len(links) == 2, len(links))
    eyes._agent, eyes._adb = original_agent, original_adb
    eyes._STATE["agent"], eyes._STATE["agent_off"] = None, None

    # ---- a line break can never become a second command ----------------------------------------------
    try:
        eyes._AgentLink.call(type("L", (), {})(), "text hello\nkey 3")
        check("a command with a line break refuses", False, "it was sent")
    except eyes.Blocked as refusal:
        check("a command with a line break refuses before anything is sent", "line break" in str(refusal), refusal)

    # ---- `busy` is not arrival: it must earn a settled read, or refuse ------------------------------
    calls = []
    real_settled = eyes._settled_tree
    eyes._settled_tree = lambda *a, **k: calls.append("settled")
    eyes._after_settle("busy")
    check("a busy settle demands a settled read before the press counts", calls == ["settled"], calls)
    eyes._after_settle("same")
    check("a same settle is an answer (drawn, nothing moved), not a refusal", calls == ["settled"], calls)
    try:
        eyes._after_settle("garbage")
        check("an unknown settle answer refuses", False, "it returned")
    except eyes.Blocked:
        check("an unknown settle answer refuses", True)
    eyes._settled_tree = real_settled

    # ---- a label covered by a higher window is not pressed ----------------------------------------
    # REVERT: drop the `_covered` check in tap(), and the button under the dialog is "pressed".
    covered = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <window id="1" layer="1" type="1" bounds="[0,0][1000,2000]">
    <node text="Delete" bounds="[400,900][600,1000]" package="com.envi.wispr" clickable="true" enabled="true" />
  </window>
  <window id="2" layer="5" type="1" bounds="[100,600][900,1400]">
    <node text="Are you sure?" bounds="[150,650][850,750]" package="com.envi.wispr" clickable="false" enabled="true" />
  </window>
</hierarchy>"""
    saved = with_screen(covered)
    real_ready, real_press = eyes.ready, eyes._press_at
    pressed = []
    eyes.ready = lambda: True
    eyes._press_at = lambda x, y, window=None, settle_s=1.2: pressed.append((x, y))
    try:
        eyes.tap("Delete")
        check("a button under a dialog is not pressed", False, pressed)
    except eyes.Blocked as refusal:
        check("a button under a dialog is not pressed, and the refusal says what covers it",
              "covered" in str(refusal) and not pressed, (str(refusal), pressed))
    eyes.ready, eyes._press_at = real_ready, real_press
    restore_adb(saved)

    # ---- typing: exactly the text, into the same field, once ------------------------------------------
    field = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0"><window id="7" layer="1" type="1" bounds="[0,0][1000,2000]">
  <node text="{text}" resource-id="app:id/search" class="android.widget.EditText" package="com.android.settings"
        focused="true" showing-hint="{hint}" bounds="[0,100][1000,200]" clickable="true" enabled="true" />
</window></hierarchy>"""
    state = {"text": "Search settings", "hint": "true"}
    texts = []

    def typing_agent(partial):
        def call(line):
            if line == "dump":
                return field.format(**state)
            if line == "ime":
                return "shown"
            if line.startswith("text "):
                texts.append(line[5:])
                typed = line[5:]
                state["text"] = typed[:-1] if partial else typed
                state["hint"] = "false"
                return ""
            return "changed"
        return call
    eyes._agent = lambda: object()
    for line_break in ("a\nb", "a\rb"):
        try:
            eyes.type_text(line_break)
            check("type_text refuses a line break", False, "typed")
        except eyes.Blocked as refusal:
            check("type_text refuses a line break before sending anything", "line break" in str(refusal) and not texts, refusal)
    eyes._agent_call = typing_agent(partial=False)
    check("text typed into a field showing its hint lands whole", "reads 'bluetooth'" in eyes.type_text("bluetooth"))
    # REVERT: bring back the automatic retype, and a partial landing becomes 'blueto' + 'bluetooth'.
    state.update(text="Search settings", hint="true"); texts.clear()
    eyes._agent_call = typing_agent(partial=True)
    try:
        eyes.type_text("abc")
        check("a partial landing refuses", False, "it reported success")
    except eyes.Blocked as refusal:
        check("a partial landing refuses and is NOT retyped", "Not retyped" in str(refusal) and texts == ["abc"], (str(refusal), texts))
    # REVERT: bring back the length-and-substring success test, and `abcXYZ` passes for `old` + `abc`.
    state.update(text="old", hint="false"); texts.clear()

    def corrupting(line):
        if line.startswith("text "):
            texts.append(line[5:]); state["text"] = "abcXYZ"; return ""
        return typing_agent(False)(line)
    eyes._agent_call = corrupting
    try:
        eyes.type_text("abc")
        check("a read-back that is not old text plus typed text refuses", False, "it reported success")
    except eyes.Blocked:
        check("a read-back that is not old text plus typed text refuses", True)
    # REVERT: drop the bounds from the field identity, and focus moving to a twin field still types.
    twins = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0"><window id="7" layer="1" type="1" bounds="[0,0][1000,2000]">
  <node text="" class="android.widget.EditText" package="com.example" focused="{a}" bounds="[0,100][1000,200]" clickable="true" enabled="true" />
  <node text="" class="android.widget.EditText" package="com.example" focused="{b}" bounds="[0,300][1000,400]" clickable="true" enabled="true" />
</window></hierarchy>"""
    focus = {"a": "true", "b": "false"}; texts.clear()

    def moving(line):
        if line == "dump":
            return twins.format(**focus)
        if line == "ime":
            focus.update(a="false", b="true")  # focus jumps to the twin while waiting for the keyboard
            return "shown"
        if line.startswith("text "):
            texts.append(line[5:]); return ""
        return "changed"
    eyes._agent_call = moving
    try:
        eyes.type_text("x")
        check("focus moving to a twin field refuses", False, texts)
    except eyes.Blocked as refusal:
        check("focus moving to a twin field (same id, class, window) refuses before typing",
              "focus moved" in str(refusal) and not texts, (str(refusal), texts))
    eyes._agent_call, eyes._agent = original_call, original_agent
    eyes._STATE["tree"], eyes._STATE["eye"] = None, None

    # ---- a window with no readable content still covers what is under it -------------------------
    rootless = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <window id="1" layer="1" type="1" bounds="[0,0][1000,2000]">
    <node text="Delete" bounds="[400,900][600,1000]" package="com.envi.wispr" clickable="true" enabled="true" />
  </window>
  <window id="9" layer="8" type="3" bounds="[0,800][1000,1200]"></window>
</hierarchy>"""
    saved = with_screen(rootless)
    eyes.ready = lambda: True
    pressed.clear()
    eyes._press_at = lambda x, y, window=None, settle_s=1.2: pressed.append((x, y))
    try:
        eyes.tap("Delete")
        check("a rootless window over a button blocks the press", False, pressed)
    except eyes.Blocked as refusal:
        check("a rootless window over a button blocks the press", "covered" in str(refusal) and not pressed, refusal)
    eyes.ready, eyes._press_at = real_ready, real_press
    restore_adb(saved)

    # ---- dropping a link removes its forward ------------------------------------------------------
    removed = []
    real_run = eyes._run
    eyes._run = lambda args, timeout=60: (removed.append(args[-2:]), (0, "", ""))[1]
    eyes._STATE["agent_forward"] = ("serial-x", 41234)
    eyes._STATE["agent"] = type("Link", (), {"close": lambda self: None})()
    eyes._drop_agent_link()
    check("dropping a link removes its adb forward", removed == [["--remove", "tcp:41234"]] and eyes._STATE["agent_forward"] is None, removed)
    eyes._run = real_run

    # ---- reveal looks in the page's OWN package (2026-10-01, Samsung's Deep sleeping picker) ----------
    # REVERT: drop `package=package` from reveal's `present` calls, and a row plainly on another app's
    # screen reads as absent.
    other = """<?xml version='1.0' encoding='UTF-8'?>
<hierarchy rotation="0">
  <node text="EnviousWispr" bounds="[326,843][1001,909]" package="com.samsung.android.lool" clickable="false" enabled="true" />
</hierarchy>"""
    saved = with_screen(other)
    check("reveal finds a label on another app's page where it already is",
          eyes.reveal("EnviousWispr", package="com.samsung.android.lool") is True)
    restore_adb(saved)


class _FastTime:
    """Virtual monotonic clock for fixture tests so wispr_eyes retry/settle sleeps never burn wall time."""

    def __init__(self, base):
        self._base = base
        self._offset = 0.0

    def sleep(self, seconds):
        if seconds > 0:
            self._offset += float(seconds)

    def monotonic(self):
        return self._base.monotonic() + self._offset

    def __getattr__(self, name):
        return getattr(self._base, name)


def main():
    import tempfile as _main_tempfile
    _orig_journal, _orig_run, _orig_time = eyes._JOURNAL, eyes._run, eyes.time
    with _main_tempfile.TemporaryDirectory() as _main_tmp:
        eyes._JOURNAL = Path(_main_tmp) / "restore.json"
        eyes._run = lambda args, timeout=60: (
            (0, "List of devices attached\n", "") if args[1:3] == ["devices", "-l"] else (1, "", "mocked-no-adb")
        )
        eyes.time = _FastTime(_orig_time)
        try:
            return _run_all_tests()
        finally:
            eyes._JOURNAL, eyes._run, eyes.time = _orig_journal, _orig_run, _orig_time


def _run_all_tests():
    # THE FAKE TRANSPORTS' HARDWARE IDENTITIES (#161 H7), as `getprop ro.serialno` would answer them; the
    # book is keyed by these, and `_owed("emulator-5554")` reads the book under `EMU-5554`. A transport
    # that is not attached keeps its own name as its key (see `test_book_is_keyed_by_identity` below).
    eyes._STATE["identities"].update({"emulator-5554": "EMU-5554", "100.94.206.47:5555": "S26-HW"})
    # ---- the tree is parsed into something with a centre to press -------------------------------
    original = with_screen(TWO_REMOVES)
    nodes = eyes.tree()
    check("every node is parsed", len(nodes) == 7, f"got {len(nodes)}")
    menu = [n for n in nodes if n["desc"] == "Open settings menu"][0]
    check("a centre is computed from bounds", menu["centre"] == (84, 255), menu["centre"])
    check("a content description is read like text", eyes.present("Open settings menu"))

    # ---- THE RULE THAT MATTERS: ambiguity refuses, it does not pick ------------------------------
    # Two "Remove" buttons, and one of them deletes a model the founder would have to download again.
    try:
        eyes.find("Remove")
        check("an ambiguous query refuses", False, "it picked one instead of refusing")
    except eyes.Blocked as refusal:
        message = str(refusal)
        check("an ambiguous query refuses", True)
        # THE NAMES AND THE PLACES, not a count of brackets. Counting `(` passed on a message with the
        # right shape and the wrong contents, which is the whole thing this refusal exists to give:
        # somebody has to be able to tell the two Removes apart from what it says.
        check("and it names every candidate",
              "'Remove' at (257, 908)" in message and "'Remove' at (257, 1777)" in message, message)
        check("and it says how to narrow it", "longer phrase" in message, message)

    # An unambiguous query still works, so the guard is not simply always-on.
    found = eyes.find("Development models folder")
    check("an unambiguous query still resolves", found["centre"] == (506, 1530), found["centre"])

    # `exact` IS THE THING BEING TESTED, so the fixture has to be one where exact and substring give
    # DIFFERENT answers. Against a screen with a single candidate either way, turning exact matching
    # into substring matching changes nothing and the row stays green having asserted nothing.
    restore_adb(original)
    original = with_screen(EXACT_VS_SUBSTRING)
    found = eyes.find("Remove", exact=True)
    check("exact matching finds the one whose whole label matches",
          found["bounds"] == (180, 880, 335, 937), found["bounds"])
    try:
        eyes.find("Remove", exact=False)
        check("and substring matching would have been ambiguous", False, "it resolved to one")
    except eyes.Blocked as refusal:
        check("and substring matching would have been ambiguous", "2 nodes match" in str(refusal), refusal)
    restore_adb(original)

    # One control reported twice at the SAME point is one press, not a guess (the Play Store's Update
    # button, 2026-09-21): the clickable node wins. Two nodes at DIFFERENT points still refuse (above).
    original = with_screen(ONE_BUTTON_TWO_NODES)
    found = eyes.find("Update", exact=True, package="com.android.vending")
    check("two nodes at one point resolve to the clickable one", found["clickable"] and found["centre"] == (784, 852), found)
    restore_adb(original)
    # #315: a tile's name twice inside the one tile is one press, and the innermost label is kept.
    original = with_screen(ONE_TILE_NAME_TWICE)
    found = eyes.find("Gemini")
    check("one tile's name twice resolves to the tile itself, pressed at its centre",
          found["clickable"] and found["bounds"] == (477, 940, 867, 1168) and found["centre"] == (672, 1054), found)
    restore_adb(original)
    for fixture, name in ((ONE_TILE_SIBLING_OVER_CENTRE, "a sibling over the tile's centre"),
                          (TWO_CONTROLS_ONE_BOX, "two separate controls with one box")):
        original = with_screen(fixture)
        try:
            eyes.find("Gemini")
            check(f"{name} still refuses", False, "it resolved to one")
        except eyes.Blocked as refusal:
            check(f"{name} still refuses", "2 nodes match" in str(refusal), refusal)
        restore_adb(original)
    # Two rows of one clickable list still refuse: a shared ancestor is not one press.
    original = with_screen(ONE_LIST_TWO_ROWS)
    try:
        eyes.find("Gemini")
        check("two rows sharing one clickable list still refuse", False, "it resolved to one")
    except eyes.Blocked as refusal:
        check("two rows sharing one clickable list still refuse", "2 nodes match" in str(refusal), refusal)
    restore_adb(original)
    original = with_screen(TWO_REMOVES)

    # ---- absence says what IS there, so a wrong screen is diagnosed in one read -------------------
    try:
        eyes.find("Bluetooth pairing")
        check("an absent query refuses", False, "it found something")
    except eyes.Blocked as refusal:
        check("an absent query refuses", True)
        check("and it shows the screen it looked at", "Remove" in str(refusal), str(refusal))

    # ---- look NEVER returns an empty string ------------------------------------------------------
    restore_adb(original)
    original = with_screen(NOTHING_OF_OURS)
    text = eyes.look(only_ours=True)
    check("look never answers with silence", bool(text.strip()), repr(text))
    check("and it names what is showing instead", "nexuslauncher" in text, text)

    # ---- a switch you can turn back, and a choice you cannot un-make -------------------------------
    # Getting this wrong changes the founder's settings and cannot undo it: choosing "Off" on the polish
    # page turns polish off, and choosing it again does not turn it back on.
    restore_adb(original)
    original = with_screen(SWITCH_AND_CHOICE)
    check("a real switch is not one-way", eyes.one_way("Smart insertion") is False)
    check("the chosen member of a set IS one-way", eyes.one_way("This phone") is True)
    check("and so are its unchosen siblings", eyes.one_way("Off") is True)

    # The guard is what stops the flip, so drive the real function.
    try:
        eyes.set_switch("Off", True, where="AI Polish")
        check("flipping a one-way choice refuses", False, "it pressed it")
    except eyes.Blocked as refusal:
        check("flipping a one-way choice refuses", "cannot be undone" in str(refusal), refusal)

    # A switch change has to say WHERE it was made, or the debt cannot be settled from a fresh process
    # — and a fresh process is the only kind this tool has.
    try:
        eyes.set_switch("Smart insertion", False, where="somewhere")
        check("a switch change must name its screen", False, "it accepted a screen that does not exist")
    except eyes.Blocked as refusal:
        check("a switch change must name its screen", "not a screen this app has" in str(refusal), refusal)

    # A name that merely EXISTS is not a name that can restore anything. This screen is not Clipboard,
    # so a debt recorded against Clipboard would point somewhere the switch is not.
    try:
        eyes.set_switch("Smart insertion", False, where="Clipboard")
        check("and it must be the screen actually showing", False, "it accepted the wrong screen")
    except eyes.Blocked as refusal:
        check("and it must be the screen actually showing", "is not showing" in str(refusal), refusal)

    # And the guard is not simply always-on: a real switch still reads.
    check("a real switch still reads", eyes.switch("Smart insertion") is True)

    # `switches()` walks from the SWITCHES outward rather than from a list of names, so a switch added
    # to the app appears without anyone editing the harness. This row is what binds that: it asserts the
    # whole map, so a reader that found three of four would fail rather than look complete.
    found = eyes.switches()
    check("every switch on the screen is found, by its own words",
          found == {"Smart insertion": True, "Off": False, "This phone": True, "Cloud": False}, found)

    # A row with no switch in it is NOT a switch that is off. Collapsing those tells a reader a setting
    # is off when the truth is that nothing there is a setting.
    try:
        eyes.switch("Cancel")
        check("a row with no switch is not reported as off", False, "it answered False")
    except eyes.Blocked as refusal:
        check("a row with no switch is not reported as off",
              "nothing around it is a switch" in str(refusal), refusal)
    restore_adb(original)
    original = with_screen(TWO_REMOVES)

    # ---- reading the screen RETRIES, and the retry is exercised ----------------------------------
    # The retry existed as a loop and a sentence for a while and could never run, because the helper it
    # called raised on a failing status before the second attempt. These two rows are what bind it.
    restore_adb(original)
    eyes._STATE["tree"] = None
    attempts = []

    def flaky(command, timeout=60, check=True):
        """A phone whose screen read fails twice, behaving like the REAL helper.

        **Honouring `check` is what makes this row a control.** A stub that returns a status instead of
        raising passes whether or not production asks for `check=False`, so removing the very thing the
        retry depends on would have left this green. The real `_adb` raises when `check` is set, so
        this does too.
        """
        if command.startswith("uiautomator"):
            attempts.append(command)
            # 137 is the real signal seen on the phone: another reader killed this one.
            remote = 0 if len(attempts) >= 3 else 137
            if check and remote:
                raise eyes.Blocked(f"the phone refused it (status {remote})")
            return remote, ""
        if command.startswith("cat "):
            return 0, TWO_REMOVES
        return 0, ""

    eyes._adb = flaky
    # Caught rather than allowed to escape: a mutation that breaks the retry raises here, and a raise
    # that ends the whole suite hides every row after it.
    try:
        nodes = eyes.tree(refresh=True)
        check("a screen read that fails twice still succeeds", len(nodes) == 7, f"got {len(nodes)}")
    except eyes.Blocked as why:
        check("a screen read that fails twice still succeeds", False, f"it gave up: {why}")
    check("and it really did retry", len(attempts) == 3, attempts)

    eyes._STATE["tree"] = None
    def never_reads(command, timeout=60, check=True):
        remote = 137 if command.startswith("uiautomator") else 0
        if check and remote:
            raise eyes.Blocked(f"the phone refused it (status {remote})")
        return remote, ""

    eyes._adb = never_reads
    try:
        eyes.tree(refresh=True)
        check("a screen that never reads refuses", False, "it returned something")
    except eyes.Blocked as refusal:
        check("a screen that never reads refuses", "three times" in str(refusal), refusal)
        check("and it names the other reader", "same time" in str(refusal), refusal)
    restore_adb(original)
    original = with_screen(TWO_REMOVES)

    # ---- the recorder is read from the WINDOW MANAGER, the only eye that sees it ------------------
    # Trimmed from a real `dumpsys window windows` block captured on the founder's phone on
    # 2026-09-06 while a take was running.
    restore_adb(original)
    original = with_window(PILL_SHOWING)
    pill = eyes.overlay()
    check("the recorder is found", pill is not None)
    if pill:
        check("its position is read", pill["where"] == (33, 138, 1046, 305), pill["where"])
        check("its size is read", pill["size"] == (1013, 167), pill["size"])
        check("and it says the user can see it", pill["the_user_can_see_it"] is True, pill)
    # ONE window whose block names itself twice is still ONE window. The nested animator line is in
    # the fixture above precisely so a name-matching reader fails this row.
    check("a window named twice in its own block is not two windows", pill is not None)

    # A window that exists but was never drawn must NOT read as one the user can see. This is the
    # whole reason the four signals are kept apart instead of collapsed into one "is it up".
    restore_adb(original)
    original = with_window(PILL_NOT_DRAWN)
    pill = eyes.overlay()
    check("an undrawn recorder is not reported as visible",
          pill is not None and pill["the_user_can_see_it"] is False, pill)

    # AND WITH ONLY THE DRAWN STATE WRONG. The row above has every signal false, so deleting the drawn
    # check leaves it green on the strength of the others. This one is carried by nothing else.
    restore_adb(original)
    original = with_window(PILL_SHOWN_BUT_NOT_DRAWN)
    pill = eyes.overlay()
    check("a window that was never painted is not reported as visible",
          pill is not None and pill["drawn"] is False and pill["the_user_can_see_it"] is False, pill)

    # No such window means None, never half a pill.
    restore_adb(original)
    original = with_window("Window #2 Window{1 u0 com.sec.android.app.launcher}:\n  isVisible=true")
    check("no recorder means None, not a guess", eyes.overlay() is None, eyes.overlay())

    # Two recorder windows at once is a refusal, because a caller would otherwise be told a position
    # that belongs to whichever one the dump happened to print first.
    restore_adb(original)
    original = with_window(PILL_SHOWING + "\n" + PILL_SHOWING)
    try:
        eyes.overlay()
        check("a duplicated recorder window refuses", False, "it picked one")
    except eyes.Blocked as refusal:
        check("a duplicated recorder window refuses", "guess" in str(refusal), refusal)
    restore_adb(original)
    original = with_screen(TWO_REMOVES)

    # ---- the rules the review added, each with its own control -----------------------------------
    # ONE labelled node on screen, deliberately. Against a busy screen the empty query was refused for
    # AMBIGUITY, so deleting the empty-input guard left this row green. With a single node there is
    # nothing ambiguous, and only the guard can produce a refusal.
    original = with_screen(
        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
        "<node text=\"Remove\" bounds=\"[10,10][90,90]\" package=\"com.envi.wispr\" "
        "clickable=\"true\" enabled=\"true\" /></hierarchy>")
    try:
        eyes.find("")
        check("an empty query refuses", False, "it matched something")
    except eyes.Blocked as refusal:
        check("an empty query refuses", "non-empty" in str(refusal), refusal)
    restore_adb(original)
    original = with_screen(TWO_REMOVES)

    # Substring matching is opt-in now, so a partial word does not quietly widen the net.
    try:
        eyes.find("Remov")
        check("a partial word does not match by default", False, "it matched")
    except eyes.Blocked as refusal:
        check("a partial word does not match by default", "nothing on screen matches" in str(refusal))
    check("and substring is available on request",
          eyes.find("Development models", exact=False)["centre"] == (506, 1530))

    restore_adb(original)
    original = with_screen(ANOTHER_APP)
    try:
        eyes.find("Remove")
        check("another app's control is out of scope", False, "it matched a Settings button")
    except eyes.Blocked as refusal:
        check("another app's control is out of scope", "nothing on screen matches" in str(refusal))

    # `lines` reaches a shell command.
    restore_adb(original)
    original = with_screen(TWO_REMOVES)
    try:
        eyes.logs(lines="200; input tap 257 908")
        check("a non-numeric line count refuses", False, "it was accepted")
    except eyes.Blocked:
        check("a non-numeric line count refuses", True)
    restore_adb(original)

    # ---- the emulator is the ONLY device this file unlocks, feeds, or records on unasked --------------
    # #177: one front door. Every row here drives the real functions with adb and grpcurl faked, and
    # every row exists because the same call against the founder's phone would cost him something.
    import tempfile as _tempfile
    emu_book = Path(_tempfile.mkdtemp()) / "restore.json"
    original_run, original_grpc, original_journal = eyes._run, eyes._grpc, eyes._JOURNAL
    original_adb, original_devices, original_screen = eyes._adb, eyes.devices, eyes._screen_size
    original_recording, original_bound = eyes.recording, eyes.bound
    eyes._JOURNAL = emu_book
    emu = {"qemu": "1", "keyguard": "true", "mic": True, "pin_accepted": True, "attached": ["emulator-5554"]}
    sent = []
    grpc_calls = []

    def emu_run(args, timeout=60):
        if len(args) >= 5 and args[3] == "shell" and args[4] == "getprop ro.kernel.qemu":
            return (0, emu["qemu"] + "\n", "")
        return (1, "", "not faked: " + " ".join(args))

    def emu_grpc(method, payload=None, stdin_path=None, timeout=120):
        grpc_calls.append((method, payload, stdin_path))
        if method == "getMicrophoneState":
            return {"realAudioEnabled": True} if emu["mic"] else {}
        if method == "setMicrophoneState":
            emu["mic"] = bool(payload["realAudioEnabled"])
            return {}
        return {}

    BOUNCER = ('<?xml version="1.0"?><hierarchy rotation="0"><node text="Enter password" resource-id="bouncer_primary_message_area" '
               'bounds="[0,0][100,50]" package="com.android.systemui" class="android.widget.TextView" clickable="false" enabled="true" />'
               '<node text="" resource-id="passwordEntry" bounds="[0,60][100,120]" package="com.android.systemui" '
               'class="android.widget.EditText" clickable="true" enabled="true" focused="true" /></hierarchy>')
    LOCKSCREEN = ('<?xml version="1.0"?><hierarchy rotation="0"><node text="Sun, Sep 20" resource-id="" bounds="[0,0][100,50]" '
                  'package="com.android.systemui" class="android.widget.TextView" clickable="false" enabled="true" /></hierarchy>')
    # How the password field comes up: "dismiss" (the window manager raises it), "swipe" (only a swipe
    # does), or "never".
    emu["field"] = "dismiss"
    emu["field_up"] = False

    def emu_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("input"):
            sent.append(command)
            if command.startswith("input swipe") and emu["field"] == "swipe":
                emu["field_up"] = True
            if command.startswith("input keyevent KEYCODE_ENTER") and emu["pin_accepted"]:
                emu["keyguard"] = "false"
            return 0, ""
        if command.startswith("wm dismiss-keyguard"):
            sent.append(command)
            if emu["field"] == "dismiss":
                emu["field_up"] = True
            return 0, ""
        if command.startswith("uiautomator dump"):
            return 0, ""
        if command.startswith("cat "):
            return 0, (BOUNCER if emu["field_up"] else LOCKSCREEN)
        if command.startswith("wm size"):
            return 0, "Physical size: 1080x2400\n"
        if "isKeyguardShowing" in command:
            return 0, f"isKeyguardShowing={emu['keyguard']}\n"
        if command.startswith("dumpsys power"):
            return 0, "mWakefulness=Awake\n"
        return 0, ""

    eyes._run, eyes._grpc, eyes._adb = emu_run, emu_grpc, emu_adb
    eyes.devices = lambda: [(s, "sdk_gphone64_arm64") for s in emu["attached"]] + [("100.94.206.47:5555", "SM_S948U1")]
    eyes._screen_size = lambda: (1080, 2400)
    eyes._STATE["serial"] = "emulator-5554"

    check("an emulator serial that says ro.kernel.qemu=1 is an emulator", eyes.is_emulator("emulator-5554"))
    emu["qemu"] = "0"
    check("an emulator-looking serial whose kernel is not qemu is NOT an emulator",
          not eyes.is_emulator("emulator-5554"))
    check("and the recording lock stays closed for it", eyes._recording_is_off())
    emu["qemu"] = "1"
    check("a phone serial is never an emulator, without asking it", not eyes.is_emulator("100.94.206.47:5555"))
    check("and the recording lock opens only for the real emulator", not eyes._recording_is_off())

    # ready() opens the emulator itself, and the phone refusal is byte-for-byte what it was.
    sent.clear()
    check("ready() unlocks a locked emulator and passes", eyes.ready() is True and emu["keyguard"] == "false")
    check("the unlock sent wake, dismiss-keyguard, the PIN and enter, in that order, and no swipe",
          sent[0] == "input keyevent KEYCODE_WAKEUP" and sent[1] == "wm dismiss-keyguard"
          and sent[2] == f"input text {eyes.EMULATOR_PIN}" and sent[3] == "input keyevent KEYCODE_ENTER"
          and not any(c.startswith("input swipe") for c in sent), sent)
    check("an already-open emulator gets no input at all",
          eyes.unlock_emulator() == "already open" and len(sent) == 4)
    # When the window manager does not raise the field, ONE swipe is tried, and the PIN typed after it.
    emu["keyguard"], emu["field"], emu["field_up"] = "true", "swipe", False
    sent.clear()
    check("a field the window manager did not raise gets one swipe, and the PIN typed once after it",
          eyes.unlock_emulator() == "unlocked" and sum(c.startswith("input swipe") for c in sent) == 1
          and sent.index(f"input text {eyes.EMULATOR_PIN}") > sent.index(next(c for c in sent if c.startswith("input swipe"))), sent)
    emu["keyguard"], emu["field"], emu["field_up"] = "true", "never", False
    sent.clear()
    try:
        eyes.unlock_emulator()
        check("no password field at all means no PIN typed", False, "it returned")
    except eyes.Blocked as refusal:
        check("no password field at all means no PIN typed",
              "never came up" in str(refusal) and not any("input text" in c for c in sent)
              and sum(c.startswith("input swipe") for c in sent) == 1, sent)
    emu["keyguard"], emu["pin_accepted"], emu["field"], emu["field_up"] = "true", False, "dismiss", False
    sent.clear()
    try:
        eyes.unlock_emulator()
        check("a PIN that does not open it is reported after ONE attempt", False, "it returned")
    except eyes.Blocked as refusal:
        check("a PIN that does not open it is reported after ONE attempt",
              "stayed locked" in str(refusal) and sent.count(f"input text {eyes.EMULATOR_PIN}") == 1, sent)
    emu["pin_accepted"] = True
    # The identity is asked AGAIN right before the first keystroke, and a changed answer sends nothing.
    answers = iter(["1", "0", "0", "0"])
    eyes._run = lambda args, timeout=60: (0, next(answers) + "\n", "") if args[-1] == "getprop ro.kernel.qemu" else emu_run(args, timeout)
    sent.clear()
    try:
        eyes.unlock_emulator()
        check("a device that stops answering as an emulator between the two probes gets no key", False, "it returned")
    except eyes.Blocked as refusal:
        check("a device that stops answering as an emulator between the two probes gets no key",
              "no key was sent" in str(refusal) and sent == [], (refusal, sent))
    eyes._run = emu_run
    emu["keyguard"] = "true"
    eyes._STATE["serial"] = "100.94.206.47:5555"
    sent.clear()
    try:
        eyes.ready()
        check("a locked PHONE is still refused", False, "it passed")
    except eyes.Blocked as refusal:
        check("a locked PHONE is still refused, with the owner message",
              "only its owner can open it" in str(refusal))
        check("and not one input command was sent at it", sent == [], sent)
    emu["keyguard"] = "false"
    eyes._STATE["serial"] = "emulator-5554"

    # The host microphone: journaled BEFORE the change, read back after, restorable from any process.
    emu["mic"] = True
    grpc_calls.clear()
    check("set_host_mic(False) turns it off over gRPC", eyes.set_host_mic(False) == "host microphone off" and emu["mic"] is False)
    check("and the previous state is in the book", eyes._owed("emulator-5554") == [("host-mic", "on")])
    order = [m for m, _, _ in grpc_calls]
    check("the set is preceded by a read and followed by a read-back",
          order == ["getMicrophoneState", "setMicrophoneState", "getMicrophoneState"], order)
    check("setting it to what it already is changes nothing and owes nothing",
          eyes.set_host_mic(False) == "host microphone already off" and len(eyes._owed("emulator-5554")) == 1)
    # A journal write that fails means NO set call: the change is refused before it is made.
    real_owe_locked = eyes._owe_locked
    eyes._owe_locked = lambda entry, serial: None
    grpc_calls.clear()
    try:
        eyes.set_host_mic(True)
        check("a change whose debt cannot be written is not made", False, "it returned")
    except eyes.Blocked:
        check("a change whose debt cannot be written is not made",
              "setMicrophoneState" not in [m for m, _, _ in grpc_calls], grpc_calls)
    eyes._owe_locked = real_owe_locked
    # A read-back that disagrees keeps the debt.
    stubborn = dict(emu)

    def stubborn_grpc(method, payload=None, stdin_path=None, timeout=120):
        grpc_calls.append((method, payload, stdin_path))
        return {"realAudioEnabled": True} if method == "getMicrophoneState" and stubborn["mic"] else {}

    eyes._grpc = stubborn_grpc
    stubborn["mic"] = False
    eyes._settled(("host-mic", "on"), "emulator-5554")
    try:
        eyes.set_host_mic(True)
        check("a read-back that disagrees is a refusal that keeps the debt", False, "it returned")
    except eyes.Blocked as refusal:
        check("a read-back that disagrees is a refusal that keeps the debt",
              "did not switch on" in str(refusal) and eyes._owed("emulator-5554") == [("host-mic", "off")], refusal)
    eyes._grpc = emu_grpc
    # The book now owes "off" from the refused change above; replace it with a real "on" debt and an
    # emulator whose mic is off, so a restore has something to put back.
    eyes._settled(("host-mic", "off"), "emulator-5554")
    eyes._owe(("host-mic", "on"), "emulator-5554")
    emu["mic"] = False
    # restore() from a process pointed at the PHONE leaves the emulator alone (#686); asked for every
    # device, it puts the attached emulator's mic back and leaves the selection on the phone.
    eyes._STATE["serial"] = "100.94.206.47:5555"
    lines = eyes.restore()
    check("a phone-selected restore keeps an attached emulator's debt",
          emu["mic"] is False and eyes._owed("emulator-5554") == [("host-mic", "on")], lines)
    lines = eyes.restore(every_device=True)
    check("a phone-selected restore of every device puts an attached emulator's mic back",
          emu["mic"] is True and eyes._owed("emulator-5554") == [] and any("on emulator-5554" in l for l in lines), lines)
    check("and the selection stays on the phone afterwards",
          eyes._STATE["serial"] == "100.94.206.47:5555" and eyes._STATE["restored_for"] == "100.94.206.47:5555")
    # A debt owed to a device that is NOT attached is reported and kept, never settled blind.
    eyes._owe(("host-mic", "on"), "emulator-5556")
    lines = eyes.restore()
    check("a debt to a device that is not attached is kept and named",
          any("emulator-5556: not attached, debt kept" in l for l in lines) and eyes._owed("emulator-5556") == [("host-mic", "on")], lines)
    eyes._settled(("host-mic", "on"), "emulator-5556")
    eyes._STATE["serial"] = "emulator-5554"

    # The take's verdict (#161): the app's own outcome line, field by field, and the editor's WHOLE text
    # against the caller's literal. "Changed" is not "correct"; "contains" is not "equals".
    live = ("09-22 03:21:54.255 I PasteService: vice: insertion api=36 route=COMMIT written=true returned=VOID "
            "evidence=SURROUNDING outcome=VERIFIED attempts=1 ms=54 overrun=false target=com.google.android.gm")
    parsed = eyes._insertion_line(live)
    check("the live outcome line parses field by field",
          parsed == {"api": "36", "route": "COMMIT", "written": "true", "returned": "VOID", "evidence": "SURROUNDING",
                     "outcome": "VERIFIED", "attempts": "1", "ms": "54", "overrun": "false",
                     "target": "com.google.android.gm"}, parsed)
    check("a line no producer writes parses to nothing", eyes._insertion_line("Insertion completed via COMMIT") is None)
    good = {"insertion": parsed, "insertions": 1}
    check("a verified, written, right-target line is VERIFIED and names the route",
          any(l.startswith("VERIFIED: route=COMMIT") for l in eyes._judge_insertion(good, "com.google.android.gm")))
    check("a wanted route that differs is an ISSUE",
          any("route=COMMIT (wanted PASTE)" in l for l in eyes._judge_insertion(good, "com.google.android.gm", "PASTE")))
    for field, value in (("outcome", "UNVERIFIED"), ("written", "false"), ("target", "com.other.app")):
        bad = {"insertion": dict(parsed, **{field: value}), "insertions": 1}
        check(f"{field}={value} is an ISSUE, never VERIFIED",
              any(l.startswith("ISSUE:") and f"{field}=" in l for l in eyes._judge_insertion(bad, "com.google.android.gm"))
              and not any(l.startswith("VERIFIED") for l in eyes._judge_insertion(bad, "com.google.android.gm")))
    two = {"insertion": parsed, "insertions": 2}
    check("two outcome lines in the window is an ISSUE, not a pick",
          any("2 insertion outcome lines" in l for l in eyes._judge_insertion(two, "com.google.android.gm")))
    check("no outcome line is an ISSUE",
          any(l.startswith("ISSUE:") for l in eyes._judge_insertion({"insertion": None, "insertions": 0}, None)))

    # The editor's whole text against the literal, read back by IDENTITY, focus a note only.
    before = ("com.google.android.gm", "editor", "Hi. ")
    original_by_identity, original_focused = eyes._field_by_identity, eyes._focused_field
    eyes._focused_field = lambda package: None
    for text, verdict in (("Hi. And I will send the deck tomorrow. ", "VERIFIED"),
                          ("Hi. And I will send the deck tomorrow. And I will send the deck tomorrow. ", "ISSUE"),
                          ("Hi. And I will send the deck tomorr", "ISSUE"),
                          ("Hi. and I will send the deck tomorrow. ", "ISSUE"),
                          ("Hi. ", "ISSUE")):
        eyes._field_by_identity = lambda package, identity, _text=text: (package, identity, _text)
        lines = eyes._judge_editor(before, "com.google.android.gm", "Hi. And I will send the deck tomorrow. ")
        check(f"whole text {text!r} is {verdict}", lines and lines[0].startswith(verdict), lines)
    check("focus elsewhere after the take is a note, not the verdict",
          "not part of the verdict" in eyes._judge_editor(before, "com.google.android.gm", "Hi. And I will send the deck tomorrow. ")[0])
    eyes._field_by_identity = lambda package, identity: None
    check("an editor that vanished is an ISSUE naming it",
          "no longer on screen" in eyes._judge_editor(before, "com.google.android.gm", "x")[0])
    eyes._field_by_identity, eyes._focused_field = original_by_identity, original_focused
    check("dictate_emulator without the literal is BLOCKED before acting",
          eyes.dictate_emulator("hello", expected_final=None)[0].startswith("BLOCKED: expected_final is required")
          if eyes.is_emulator("emulator-5554") else True)

    # The instrumentation stream is read GROUP by group; READY is control, everything else a result (#161 T2).
    stream = [
        "INSTRUMENTATION_STATUS: class=com.envi.wispr.VoicePipelineDeviceTest\n",
        "INSTRUMENTATION_STATUS: current=1\n", "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner\n",
        "INSTRUMENTATION_STATUS: numtests=1\n", "INSTRUMENTATION_STATUS: test=aSideButtonTakeLandsInTheFocusedEditorExactlyOnce\n",
        "INSTRUMENTATION_STATUS_CODE: 1\n",
        "INSTRUMENTATION_STATUS: driver_phase=READY\n", "INSTRUMENTATION_STATUS: driver_token=abc123\n",
        "INSTRUMENTATION_STATUS_CODE: 161\n",
        "INSTRUMENTATION_STATUS: class=com.envi.wispr.VoicePipelineDeviceTest\n",
        "INSTRUMENTATION_STATUS: test=aSideButtonTakeLandsInTheFocusedEditorExactlyOnce\n",
        "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: the editor's whole text\n",
        "\tat org.junit.Assert.fail(Assert.java:89)\n",
        "INSTRUMENTATION_STATUS_CODE: -2\n",
        "INSTRUMENTATION_RESULT: stream=\n", "Time: 12.3\n", "INSTRUMENTATION_CODE: -1\n",
    ]
    groups = list(eyes._instrumentation_groups(iter(stream)))
    check("the stream yields one group per status code plus the final result", len(groups) == 4, [g.get("code") for g in groups])
    check("the READY group is recognised by code and key",
          groups[1]["code"] == eyes.DRIVER_READY_STATUS and groups[1]["driver_phase"] == "READY" and groups[1]["driver_token"] == "abc123")
    check("a multi-line stack stays in its group",
          groups[2]["code"] == -2 and "at org.junit.Assert.fail" in groups[2]["stack"] and groups[2]["test"].startswith("aSideButton"))
    check("the final result carries the instrumentation code", groups[3].get("INSTRUMENTATION_CODE") == "-1")

    # bound(): the whole block and the exact component (#161 finding 10).
    dump_ours_second = ("     Bound services:{Service[label=TalkBack, feedbackType[FEEDBACK_SPOKEN]], "
                        "Service[label=EnviousWispr, feedbackType[FEEDBACK_GENERIC], capabilities=1]}\n"
                        "     Enabled services:{{com.google.talkback/.TalkBackService}, "
                        "{com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService}}\n"
                        "     Binding services:{}\n")
    dump_label_only = ("     Bound services:{Service[label=EnviousWispr, feedbackType[FEEDBACK_GENERIC]]}\n"
                       "     Enabled services:{{com.other/.Service}}\n")
    dump_absent = "     Bound services:{}\n     Enabled services:{}\n"
    original_bound_adb = eyes._adb
    for dump, expected, name in ((dump_ours_second, True, "ours listed second is bound"),
                                 (dump_label_only, False, "the label without our component is not bound"),
                                 (dump_absent, False, "an empty block is not bound")):
        eyes._adb = lambda command, timeout=60, check=True, serial=None, _d=dump: (0, _d)
        check(name, eyes.bound() is expected)
    eyes._adb = lambda command, timeout=60, check=True, serial=None: (0, "no such line\n")
    try:
        eyes.bound()
        check("a dump with no bound-services line is a refusal", False)
    except eyes.Blocked:
        check("a dump with no bound-services line is a refusal", True)
    eyes._adb = original_bound_adb

    # The book is keyed by hardware identity, and a cable-keyed debt migrates (#161 finding 11).
    migrate_book = Path(".test-migrate-journal.json")
    if migrate_book.exists():
        migrate_book.unlink()
    original_journal_m, original_devices_m, original_run_m = eyes._JOURNAL, eyes.devices, eyes._run
    eyes._JOURNAL = migrate_book
    eyes.devices = lambda: [("usb-ABC", "SM_S948U1"), ("10.0.0.9:5555", "SM_S948U1")]
    eyes._run = lambda args, timeout=60: (0, "HW-PHONE\n", "") if args[-1] == "getprop ro.serialno" else (1, "", "")
    eyes._STATE["identities"].pop("usb-ABC", None)
    eyes._STATE["identities"].pop("10.0.0.9:5555", None)
    # Two cables, two DIFFERENT previous values for one setting: refused, nothing moved (review round 1).
    migrate_book.write_text(json.dumps({"usb-ABC": [["screen-timeout", "600000"]],
                                        "10.0.0.9:5555": [["media-volume", "8"], ["screen-timeout", "1800000"]]}))
    eyes._STATE["serial"] = "10.0.0.9:5555"
    try:
        eyes._owed("10.0.0.9:5555")
        check("conflicting previous values across cables are refused", False, "it migrated")
    except eyes.Blocked as refusal:
        check("conflicting previous values across cables are refused",
              "two different previous values" in str(refusal) and "screen-timeout" in str(refusal), refusal)
    book_now = json.loads(migrate_book.read_text())
    check("and every original key is left untouched for a person to adjudicate",
          set(book_now) == {"usb-ABC", "10.0.0.9:5555"}, book_now)
    # The same setting with the SAME value on both cables, plus one only on one: moved, duplicates collapsed.
    migrate_book.write_text(json.dumps({"usb-ABC": [["screen-timeout", "600000"]],
                                        "10.0.0.9:5555": [["media-volume", "8"], ["screen-timeout", "600000"]]}))
    owed = eyes._owed("10.0.0.9:5555")
    book_now = json.loads(migrate_book.read_text())
    check("both cable-keyed books moved under the hardware identity, identical duplicates collapsed",
          sorted(owed) == [("media-volume", "8"), ("screen-timeout", "600000")], owed)
    check("and the cable keys are gone from the book, nothing dropped",
          set(book_now) == {"HW-PHONE"} and len(book_now["HW-PHONE"]) == 2, book_now)
    check("a debt owed through the other cable reads the same book", eyes._owed("usb-ABC") == owed)
    check("a transport that is not attached keeps its own key", eyes._scope_key("emulator-5556") == "emulator-5556")
    eyes._JOURNAL, eyes.devices, eyes._run = original_journal_m, original_devices_m, original_run_m
    eyes._STATE["serial"] = "emulator-5554"
    migrate_book.unlink()
    lock = Path(str(migrate_book).replace(".json", ".lock"))
    if lock.exists():
        lock.unlink()

    # Audio goes in only while a take is listening, as timestamped packets from the ONE builder.
    pcm = Path(_tempfile.mkdtemp()) / "utt.pcm"
    pcm.write_bytes(bytes(9600 * 2 + 100))
    count, seconds = eyes._audio_packets(str(pcm), str(pcm) + ".packets.jsonl")
    packets = [json.loads(l) for l in open(str(pcm) + ".packets.jsonl")]
    check("the packet builder chunks 100 ms at a time and keeps the tail", count == 3 and len(packets) == 3)
    stamps = [pk["timestamp"] for pk in packets]
    check("every packet carries its format and an epoch timestamp 100 ms after the last",
          all("format" in pk for pk in packets) and stamps[0] > 1_600_000_000_000_000
          and [b - a for a, b in zip(stamps, stamps[1:])] == [100000, 100000], stamps)
    check("the audio length is computed from the bytes", abs(seconds - (9600 * 2 + 100) / 96000) < 1e-9)
    eyes.recording = lambda: False
    try:
        eyes.inject_audio(str(pcm))
        check("injection refuses while no take is listening", False, "it returned")
    except eyes.Blocked as refusal:
        check("injection refuses while no take is listening", "no take is listening" in str(refusal))
    eyes.recording = lambda: True
    grpc_calls.clear()
    check("injection streams the packets file into injectAudio",
          "injected 3 packets" in eyes.inject_audio(str(pcm))
          and any(m == "injectAudio" and stdin for m, _, stdin in grpc_calls))
    eyes.recording = original_recording
    # The gRPC endpoint being down is a refusal that names the launch call.
    def down_grpc(method, payload=None, stdin_path=None, timeout=120):
        raise eyes.Blocked(f"the emulator refused {method} over gRPC at localhost:8554: connection refused. "
                           "Was it launched with -grpc 8554? launch_emulator() does that.")
    eyes._grpc = down_grpc
    try:
        eyes.inject_audio(str(pcm))
        check("a closed gRPC port names launch_emulator()", False, "it returned")
    except eyes.Blocked as refusal:
        check("a closed gRPC port names launch_emulator()", "launch_emulator()" in str(refusal))
    eyes._grpc = emu_grpc

    # The recording lock: the phone is refused exactly as before; the emulator reaches the start intent.
    starts = []

    def take_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("am start -a android.intent.action.ASSIST -n") and "VoiceInputActivity" in command and "--ez" not in command:
            starts.append(command)
            return 0, "Starting: Intent\n"
        if "isKeyguardShowing" in command:
            return 0, "isKeyguardShowing=false\n"
        if command.startswith("dumpsys power"):
            return 0, "mWakefulness=Awake\n"
        if command.startswith("settings get secure"):
            return 0, "com.envi.wispr/.paste.AutoPasteService\n" if "enabled_accessibility_services" in command else "1\n"
        if command.startswith("dumpsys accessibility"):
            return 0, "com.envi.wispr/.paste.AutoPasteService bound\n"
        if command.startswith("logcat -d"):
            return 0, "I/AudioCapture(1): recording_start [+0ms]\nI/AudioCapture(1): recording_stop [+5ms]\n"
        return emu_adb(command, timeout, check, serial)

    eyes._adb = take_adb
    eyes.bound = lambda: True
    eyes._STATE["serial"] = "100.94.206.47:5555"
    eyes._STATE["restored_for"] = "100.94.206.47:5555"
    try:
        with eyes.open_recorder(verify=False):
            pass
        check("a take on the PHONE is still refused by the recording lock", False, "it started")
    except eyes.Blocked as refusal:
        check("a take on the PHONE is still refused by the recording lock",
              "recording from this harness is off" in str(refusal) and starts == [], (refusal, starts))
    eyes._STATE["serial"] = "emulator-5554"
    eyes._STATE["restored_for"] = "emulator-5554"
    try:
        with eyes.open_recorder(verify=False):
            pass
    except eyes.Blocked as refusal:
        check("a take on the EMULATOR reaches the start intent", False, refusal)
    else:
        check("a take on the EMULATOR reaches the start intent", len(starts) == 1, starts)
    check("and the take debt is settled once the block ends", eyes._owed("emulator-5554") == [])
    original_tap, taps = eyes.tap, []
    try:
        eyes.tap = lambda label: taps.append((label, bool(eyes._owed())))
        eyes._STATE["restored_for"] = "emulator-5554"
        with eyes.open_recorder(verify=False, bubble=True):
            pass
        check("the emulator taps the bubble under take ownership without Assist",
              taps == [("EnviousWispr dictation", True)] and len(starts) == 1 and not eyes._owed(), taps)
    finally:
        eyes.tap = original_tap
    eyes.bound = original_bound
    eyes._run, eyes._grpc, eyes._adb, eyes._JOURNAL = original_run, original_grpc, original_adb, original_journal
    eyes.devices, eyes._screen_size = original_devices, original_screen
    eyes._STATE["serial"] = None
    eyes._STATE["restored_for"] = None

    # ---- the emulator is spoken to through the cable, never the speakers ---------------------------
    # Founder 2026-09-13: the speaker-to-microphone path was the flaky half of every emulator take.
    # These rows pin the shape of a cable take: input switched to the cable BEFORE the voice, the
    # voice played INTO the cable, the input put back and read back AFTER, no speaker volume touched.
    import tempfile as _tempfile
    cable_book = Path(_tempfile.mkdtemp()) / "restore.json"
    original_journal, original_has_tool = eyes._JOURNAL, eyes._has_tool
    eyes._JOURNAL = cable_book
    eyes._STATE["serial"] = "emulator-5554"
    calls = []
    mac_input = ["MacBook Pro Microphone"]

    def cable_run(args, timeout=60):
        calls.append(args)
        if args[0] == eyes.SWITCH_AUDIO:
            if args[1:] == ["-a", "-t", "input"]:
                return (0, "BlackHole 2ch\nMacBook Pro Microphone\n", "")
            if args[1:3] == ["-c", "-t"]:
                return (0, mac_input[0] + "\n", "")
            if args[1:4] == ["-t", "input", "-s"]:
                mac_input[0] = args[4]
                return (0, "", "")
        if args[0] == "say":
            return (0, "", "")
        if args[0] == "osascript":
            return (0, "35\n", "")
        if args[-1] == "getprop ro.kernel.qemu":
            return (0, "1\n", "")
        if args[1:3] == ["devices", "-l"]:
            return (0, "List of devices attached\nemulator-5554 device product:sdk_gphone64_arm64 model:sdk_gphone64_arm64\n", "")
        if args[-1] == "getprop ro.serialno":
            return (0, "EMULATOR5554\n", "")
        return (0, "", "")

    mic_calls = []
    cable_mic = {"on": False}

    def cable_grpc(method, payload=None, stdin_path=None, timeout=120):
        mic_calls.append((method, payload))
        if method == "setMicrophoneState":
            cable_mic["on"] = bool(payload["realAudioEnabled"])
        return {"realAudioEnabled": True} if (method == "getMicrophoneState" and cable_mic["on"]) else {}

    eyes._grpc = cable_grpc
    eyes._run = cable_run
    eyes._has_tool = lambda name: True
    eyes.say("hello there")
    said = [c for c in calls if c[0] == "say"]
    switches = [c[4] for c in calls if c[0] == eyes.SWITCH_AUDIO and c[1:4] == ["-t", "input", "-s"]]
    check("on an emulator the voice is played into the cable, not the speakers",
          len(said) == 1 and said[0][said[0].index("-a") + 1] == eyes.CABLE and "hello there" in said[0])
    check("the Mac's input is switched to the cable before the voice and put back after",
          switches == [eyes.CABLE, "MacBook Pro Microphone"] and mac_input[0] == "MacBook Pro Microphone")
    check("the input switch is settled in the book once it is back",
          eyes._owed("host") == [])
    check("no speaker volume is touched on a cable take",
          not any(c[0] == "osascript" and "set volume" in " ".join(c) for c in calls))
    check("the emulator's host microphone is switched on first, over gRPC",
          ("setMicrophoneState", {"realAudioEnabled": True}) in mic_calls, mic_calls)
    check("and rests OFF again once the cable take is over, with nothing owed",
          cable_mic["on"] is False and eyes._owed("emulator-5554") == [], (cable_mic, eyes._owed("emulator-5554")))
    eyes._has_tool = lambda name: False
    try:
        eyes.say("hello there")
        check("a Mac without the audio switcher is refused with the install line", False, "it returned")
    except eyes.Blocked as refusal:
        check("a Mac without the audio switcher is refused with the install line", "switchaudio-osx" in str(refusal))
    eyes._has_tool = lambda name: True
    eyes._STATE["serial"] = "100.94.206.47:5555"
    try:
        eyes.say_into_emulator("hello there")
        check("a phone is refused by say_into_emulator", False, "it returned")
    except eyes.Blocked:
        check("a phone is refused by say_into_emulator", True)
    eyes._run = original_run
    eyes._grpc = original_grpc
    eyes._has_tool = original_has_tool
    eyes._JOURNAL = original_journal
    eyes._STATE["serial"] = None

    # ---- the fast eye (#181): the app's own dump receiver first, uiautomator as the fallback -----------
    # Every row drives the real `tree()` with adb faked: the broadcast's result code is the contract.
    import base64 as _b64
    eye_book = Path(_tempfile.mkdtemp()) / "restore.json"
    original_journal_eye, original_adb_eye = eyes._JOURNAL, eyes._adb
    eyes._JOURNAL = eye_book
    eye_calls = []
    eye = {"result": 1, "data": _b64.b64encode(TWO_REMOVES.encode()).decode(), "raise": False}

    def eye_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("am broadcast"):
            eye_calls.append("broadcast")
            if eye["raise"]:
                raise eyes.Blocked("adb could not reach the device")
            data = f', data="{eye["data"]}"' if eye["data"] is not None else ""
            return 0, f"Broadcasting: Intent\nBroadcast completed: result={eye['result']}{data}\n"
        if command.startswith("uiautomator dump"):
            eye_calls.append("uiautomator")
            return 0, ""
        if command.startswith("cat "):
            return 0, TWO_REMOVES
        return 0, ""

    eyes._adb = eye_adb
    eyes._STATE.update({"serial": "emulator-5554", "eye": None, "eye_retry_after": 0, "tree": None})
    nodes = eyes.tree()
    check("a receiver answering 1 + data is the fast eye, and uiautomator is not run",
          len(nodes) == 7 and eye_calls == ["broadcast"] and eyes._STATE["eye"] == "fast", eye_calls)
    eye_calls.clear()
    eye["result"], eye["data"] = 0, None
    eyes._STATE["eye"] = None
    eyes.tree()
    check("nobody answering (a release build) is slow for the rest of the process",
          eye_calls == ["broadcast", "uiautomator"] and eyes._STATE["eye"] == "slow", eye_calls)
    eye_calls.clear()
    eyes.tree()
    check("and the broadcast is not sent again in that process", eye_calls == ["uiautomator"], eye_calls)
    # A transient refusal (unbound) is slow for this read and retried after the cooldown.
    eye_calls.clear()
    eye["result"], eye["data"] = 3, None
    eyes._STATE.update({"eye": None, "eye_retry_after": 0})
    eyes.tree()
    check("an unbound service is slow for this read", eye_calls == ["broadcast", "uiautomator"], eye_calls)
    eye["result"], eye["data"] = 1, _b64.b64encode(TWO_REMOVES.encode()).decode()
    eye_calls.clear()
    for _ in range(eyes.EYE_COOLDOWN_READS):
        eyes.tree()
    check("the next three reads stay slow without asking", eye_calls == ["uiautomator"] * 3, eye_calls)
    eye_calls.clear()
    eyes.tree()
    check("and the fourth asks again and is fast", eye_calls == ["broadcast"] and eyes._STATE["eye"] == "fast", eye_calls)
    # Too big and a broken transport behave the same way.
    for code, label in ((2, "a tree over the cap"),):
        eye["result"], eye["data"] = code, None
        eyes._STATE["eye_retry_after"] = 0
        eye_calls.clear()
        eyes.tree()
        check(f"{label} is slow for this read with a cooldown",
              eye_calls == ["broadcast", "uiautomator"] and eyes._STATE["eye_retry_after"] == eyes.EYE_COOLDOWN_READS, eye_calls)
    eye["raise"] = True
    eyes._STATE["eye_retry_after"] = 0
    eye_calls.clear()
    eyes.tree()
    check("an adb failure on the broadcast is slow for this read with a cooldown",
          eye_calls == ["broadcast", "uiautomator"] and eyes._STATE["eye_retry_after"] == eyes.EYE_COOLDOWN_READS, eye_calls)
    eye["raise"] = False
    # Undecodable data is a refusal ONCE, naming the eye, then slow.
    eye["result"], eye["data"] = 1, "not base64 at all !!!"
    eyes._STATE["eye_retry_after"] = 0
    eye_calls.clear()
    try:
        eyes.tree()
        check("undecodable data is a refusal that names the eye", False, "it returned")
    except eyes.Blocked as refusal:
        check("undecodable data is a refusal that names the eye", "dump receiver" in str(refusal), refusal)
    eye_calls.clear()
    eyes.tree()
    check("and the read after it is slow, without raising", eye_calls == ["uiautomator"], eye_calls)
    eyes._adb = original_adb_eye
    eyes._STATE.update({"serial": None, "eye": None, "eye_retry_after": 0, "tree": None})

    # The eye belongs to the device: selecting another device forgets the answer.
    _orig_devices_eye = eyes.devices
    eyes.devices = lambda: []
    try:
        eyes._STATE.update({"serial": "100.94.206.47:5555", "eye": "slow", "eye_retry_after": 2})
        eyes._switch_to("emulator-5554")
        check("switching device resets the eye so the new device is probed",
              eyes._STATE["eye"] is None and eyes._STATE["eye_retry_after"] == 0)
        eyes._STATE["eye"] = "fast"
        with eyes._as_serial("emulator-5556"):
            check("a restore on another device starts with its own unprobed eye", eyes._STATE["eye"] is None)
            eyes._STATE["eye"] = "slow"
        check("and the selected device's eye comes back afterwards", eyes._STATE["eye"] == "fast")
        eyes._STATE.update({"serial": None, "eye": None, "eye_retry_after": 0})
    finally:
        eyes.devices = _orig_devices_eye

    # ---- a refusal describes the screen that FAILED, not the one a second read finds ------------------
    reads = []
    screens = iter([EXACT_VS_SUBSTRING, NOTHING_OF_OURS, NOTHING_OF_OURS])

    def changing_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("uiautomator dump"):
            reads.append(1)
            return 0, ""
        if command.startswith("cat "):
            return 0, next(screens)
        if command.startswith("am broadcast"):
            return 0, "Broadcast completed: result=0\n"
        return 0, ""

    eyes._adb = changing_adb
    eyes._STATE.update({"serial": "fixture", "eye": "slow", "tree": None})
    try:
        eyes.find("Bluetooth pairing")
        check("an absent query on a changing screen still refuses", False, "it found something")
    except eyes.Blocked as refusal:
        check("the refusal lists the screen of the read that failed, from one read",
              "Remove all models" in str(refusal) and "nexuslauncher" not in str(refusal) and len(reads) == 1,
              (str(refusal)[:120], len(reads)))
    eyes._adb = original_adb_eye
    eyes._STATE.update({"serial": None, "eye": None, "tree": None})

    # ---- a switch is put back IN PLACE when its screen is already up, and by navigating when not -----
    # Navigation helpers are SPIED: the row is red if any of them is invoked on the in-place path.
    spied = {name: 0 for name in ("open_tab", "open_settings", "nav")}
    originals = {name: getattr(eyes, name) for name in spied}
    for name in spied:
        setattr(eyes, name, (lambda n: (lambda *a, **k: spied.__setitem__(n, spied[n] + 1)))(name))
    original_on_screen, original_reveal, original_switch, original_tap = eyes.on_screen, eyes.reveal, eyes.switch, eyes.tap
    original_present = eyes.present
    place = {"on_screen": True, "present": True, "state": [False, True, True]}
    eyes.on_screen = lambda where: place["on_screen"]
    eyes.present = lambda text, exact=False: place["present"]
    eyes.reveal = lambda label, package=eyes.PACKAGE: True
    eyes.switch = lambda label, package=eyes.PACKAGE: place["state"].pop(0) if len(place["state"]) > 1 else place["state"][0]
    taps = []
    eyes.tap = lambda text, **k: taps.append(text) or "pressed"
    eyes._STATE["serial"] = "fixture"
    debt = ("switch", json.dumps({"where": "Transcription", "label": "Spoken emoji", "was": True}, sort_keys=True))
    eyes._owe(debt)
    eyes._restore_one(debt)
    check("a switch whose screen is up is put back without navigating",
          sum(spied.values()) == 0 and taps == ["Spoken emoji"], (spied, taps))
    eyes._settled(debt)
    place.update({"on_screen": False, "present": True, "state": [False, True, True]})
    taps.clear()
    eyes._owe(debt)
    eyes._restore_one(debt)
    check("the label alone, on another screen, is not enough: the tab is opened",
          spied["open_tab"] == 1 and taps == ["Spoken emoji"], (spied, taps))
    eyes._settled(debt)
    for name, fn in originals.items():
        setattr(eyes, name, fn)
    eyes.on_screen, eyes.reveal, eyes.switch, eyes.tap, eyes.present = original_on_screen, original_reveal, original_switch, original_tap, original_present
    eyes._STATE["serial"] = None

    # A slow read is its own settle: one dump, not two.
    reads = []
    eyes._adb = lambda command, timeout=60, check=True, serial=None: (reads.append(command[:12]), (0, TWO_REMOVES if command.startswith("cat ") else ""))[1]
    eyes._STATE.update({"serial": "fixture", "eye": "slow", "tree": None})
    eyes._stable_tree()
    check("a stable read through uiautomator is ONE dump", reads.count("uiautomator ") == 1, reads)
    eyes._adb = original_adb_eye
    eyes._STATE.update({"serial": None, "eye": None, "tree": None})

    # The resting-state helper settles only a debt whose destination is off.
    mic = {"on": True}
    original_mic_state, original_grpc2 = eyes._mic_state, eyes._grpc
    eyes._mic_state = lambda: mic["on"]
    eyes._grpc = lambda method, payload=None, stdin_path=None, timeout=120: mic.__setitem__("on", payload["realAudioEnabled"]) if method == "setMicrophoneState" else {}
    eyes._STATE["serial"] = "emulator-5554"
    eyes._owe(("host-mic", "on"))
    check("resting the mic off keeps a debt that owes ON",
          "off" in eyes._rest_host_mic_off() and eyes._owed("emulator-5554") == [("host-mic", "on")] and mic["on"] is False,
          eyes._owed("emulator-5554"))
    eyes._settled(("host-mic", "on"))
    mic["on"] = True
    eyes._owe(("host-mic", "off"))
    check("and settles a debt whose destination is OFF, now moot",
          "off" in eyes._rest_host_mic_off() and eyes._owed("emulator-5554") == [] and mic["on"] is False,
          eyes._owed("emulator-5554"))
    eyes._mic_state, eyes._grpc = original_mic_state, original_grpc2
    eyes._STATE["serial"] = None

    # ---- the switch settle waits for the WANTED state twice, and gives up on time -------------------
    readings = iter([False, True, True])
    eyes.switch = lambda label, package=eyes.PACKAGE: next(readings)
    clock = {"t": 0.0}
    real_monotonic, real_sleep2 = eyes.time.monotonic, eyes.time.sleep
    eyes.time.monotonic = lambda: clock["t"]
    eyes.time.sleep = lambda s: clock.__setitem__("t", clock["t"] + s)
    check("the settle returns once the wanted state is read twice in a row",
          eyes._switch_settled("x", True) is True and clock["t"] < 0.6, clock["t"])
    readings = iter([False] * 50)
    clock["t"] = 0.0
    check("and gives up after the bound when it never arrives",
          eyes._switch_settled("x", True) is False and 0.6 <= clock["t"] <= 0.8, clock["t"])
    eyes.time.monotonic, eyes.time.sleep = real_monotonic, real_sleep2
    eyes.switch = original_switch
    eyes._JOURNAL = original_journal_eye

    # ---- the "put it back" book -------------------------------------------------------------------
    # Every row here drives the REAL journal, pointed at a throwaway file. The rows exist because the
    # book used to live in memory, and this tool runs one process per errand.
    import tempfile
    book = Path(tempfile.mkdtemp()) / "restore.json"
    eyes._JOURNAL = book
    eyes._STATE["serial"] = "fixture"

    # A phone that really stores what it is told, so the read-back in `_restore_one` has something to
    # read. A stub that answers "" makes every restore refuse, which would pass the refusal rows for
    # the wrong reason and hide whether a restore can ever SUCCEED.
    store = {"screen_off_timeout": "1800000"}

    def fake_phone(command, timeout=60, check=True):
        put = re.match(r"settings put system (\w+) (\S+)", command)
        if put:
            store[put.group(1)] = put.group(2)
            return 0, ""
        got = re.match(r"settings get system (\w+)", command)
        if got:
            return 0, store.get(got.group(1), "null") + "\n"
        if "content call" in command and "devlog" in command and "cancelDictation" in command:
            store["take"] = "stopped"
            return 0, "Result: Bundle[{dispatched=true}]\n"
        if command.startswith("am force-stop"):
            store["take"] = "stopped"
            return 0, ""
        if command.startswith("logcat -d"):
            # A TAKE THAT IS STILL RUNNING UNTIL SOMETHING ENDS IT. A fixture that always reports a
            # stopped take lets a restore which cancels NOTHING report success, so the row asserting
            # that a later session ends a leftover recording was green with the cancel deleted.
            started = "09-06 10:00:00.000 I/AudioCapture(1): recording_start [+0ms]\n"
            if store.get("take") == "running":
                return 0, started
            return 0, started + "09-06 10:00:05.000 I/AudioCapture(1): recording_stop [+5000ms]\n"
        return 0, ""

    eyes._adb = fake_phone

    check("with nothing changed it says so", eyes.restore() == ["nothing was changed"])

    # THE DEFECT THAT MADE THIS FILE-BACKED: a change written by one process must be visible to the
    # next. **AND THIS ROW HAS TO ACTUALLY CROSS A PROCESS BOUNDARY.** It used to import a second copy
    # of the module inside THIS process and read it back — which passes whether the book is a file or a
    # module-level list, so it never tested the thing its name promised. It runs a real interpreter now.
    eyes._owe(("screen-timeout", "600000"))
    import subprocess as _sp
    elsewhere = _sp.run(
        [sys.executable, "-c",
         "import sys, pathlib;"
         f"sys.path.insert(0, {str(Path(__file__).parent)!r});"
         "import wispr_eyes as w;"
         f"w._JOURNAL = pathlib.Path({str(book)!r});"
         "w._run = lambda a, timeout=60: "
         "((0, 'List of devices attached' + chr(10), '') if a[1:3] == ['devices', '-l'] "
         "else (1, '', 'mocked-no-adb'));"
         "print(w._owed('fixture'))"],
        capture_output=True, text=True, timeout=60)
    check("a change survives into a REAL next process",
          "screen-timeout" in elsewhere.stdout and "600000" in elsewhere.stdout,
          elsewhere.stdout.strip() or elsewhere.stderr.strip()[:200])

    # And it is put back FOR REAL, once, and then gone.
    said = eyes.restore()
    check("restoring it says what it did", said == ["screen-timeout back to 600000"], said)
    check("and the phone actually holds the old value",
          store["screen_off_timeout"] == "600000", store)
    check("and the book is then empty", eyes._owed("fixture") == [], eyes._owed("fixture"))

    # TWO SWITCHES ARE TWO DEBTS. Keying them on the word "switch" let one flipped switch hide the
    # next, so a run that flipped four and crashed would have recorded one.
    import json as _json
    first = ("switch", _json.dumps({"where": "Clipboard", "label": "Smart insertion", "was": True},
                                   sort_keys=True))
    second = ("switch", _json.dumps({"where": "Clipboard", "label": "Auto-copy to clipboard", "was": True},
                                    sort_keys=True))
    eyes._owe(first)
    eyes._owe(second)
    check("two switches on one screen are two debts", len(eyes._owed("fixture")) == 2, eyes._owed("fixture"))
    # And the same switch recorded twice stays ONE debt, holding the value it started at.
    eyes._owe(("switch", _json.dumps({"where": "Clipboard", "label": "Smart insertion", "was": False},
                                     sort_keys=True)))
    check("the same switch twice is still one debt", len(eyes._owed("fixture")) == 2, eyes._owed("fixture"))
    # THE SPECIFIC ENTRY, not "one of them". `dict(...)["switch"]` collapses both switch debts to
    # whichever came last, so changing Smart insertion's saved value left this green on the strength of
    # the OTHER switch's untouched one.
    smart = [_json.loads(e[1]) for e in eyes._owed("fixture")
             if e[0] == "switch" and _json.loads(e[1])["label"] == "Smart insertion"]
    check("and it keeps the value it started at",
          len(smart) == 1 and smart[0]["was"] is True, smart)
    eyes._settled(first)
    eyes._settled(second)
    check("settling them empties the book", eyes._owed("fixture") == [], eyes._owed("fixture"))

    # THE RECORDING HALF IS OFF, and this row is what says so rather than a comment claiming it. Six
    # review rounds each found a different sequence that could leave a recording running with nothing
    # recording it, and the consequence declared before round six's verdict was that the four calls which
    # START one refuse until a round says the class is closed.
    try:
        with eyes.open_recorder():
            check("starting a recording is refused", False, "it started one")
    except eyes.Blocked as refusal:
        check("starting a recording is refused", "recording from this harness is off" in str(refusal),
              refusal)
    # `dictate_emulator` carries the same NOT RUN branch, but it cannot be reached here: `_require_emulator`
    # refuses a phone first, and on an emulator the gate is open, so the row covers the two suites a
    # phone can reach.
    for name, call in (("check_recorder", eyes.check_recorder),
                       ("room_is_quiet", eyes.room_is_quiet)):
        answer = call()
        check(f"{name} reports it as NOT RUN rather than raising (#161 finding 12)",
              isinstance(answer, list) and answer and answer[0].startswith("NOT RUN:"), answer)

    # AND THE GUARD UNDERNEATH IS STILL THERE, so turning recording back on does not also turn off the
    # rule that a take may not begin on a phone whose state is unknown. Read directly, because the
    # refusal above now happens first.
    real_off = eyes.RECORDING_IS_OFF
    eyes.RECORDING_IS_OFF = ""
    eyes._STATE["restored_for"] = None
    try:
        with eyes.open_recorder():
            check("a take refuses on an unrestored phone", False, "it started one")
    except eyes.Blocked as refusal:
        check("a take refuses on an unrestored phone", "restore() has not been run" in str(refusal), refusal)
    finally:
        eyes.RECORDING_IS_OFF = real_off

    # A RECORDING THAT OUTLIVED THE PROCESS THAT STARTED IT. Only a debt on disk can carry this across
    # a killed run, and only a later session can act on it, so this row is the whole reason the take is
    # journaled rather than merely wrapped in a `finally`.
    # THE LOCK MUST NOT BLOCK ON ITSELF. `flock` is per open file description, so a second `open` plus
    # `LOCK_EX` from the same process waits for ever — and `open_recorder` holds this lock across the
    # start, so a deadlock there means a take running on the phone with the harness frozen.
    with eyes._journal_locked():
        with eyes._journal_locked():
            eyes._owe(("screen-timeout", "1"))
    check("taking the book's lock twice in one process does not hang",
          ("screen-timeout", "1") in eyes._owed("fixture"), eyes._owed("fixture"))
    eyes._settled(("screen-timeout", "1"))

    store["take"] = "running"
    eyes._owe(("take", "fixture"))
    # NAMED FOR WHAT IT DOES. This inserts a debt by hand; it does not kill a process, so it is evidence
    # that the book carries a take, not that one survived a crash.
    check("a take debt is readable from the book",
          ("take", "fixture") in eyes._owed("fixture"), eyes._owed("fixture"))
    said = eyes.restore()
    # NAMED FOR WHAT IT CHECKS. This runs in the same process, so it is not evidence that a LATER
    # session ends anything; it says the restore reported handling the debt. The row below is the one
    # that says the microphone closed, and that is the property.
    check("restore says it handled the take debt", any("take" in line for line in said), said)
    # THE PHONE, not the report. The row above says what the harness CLAIMED; this one says the
    # microphone actually closed, and it is the one that fails when the cancel is deleted.
    check("and the microphone is actually closed", store.get("take") == "stopped", store.get("take"))
    check("and the book is clear afterwards", eyes._owed("fixture") == [], eyes._owed("fixture"))

    # A change owed to ANOTHER phone is never restored onto this one. Since #177 the debt is NAMED as
    # kept rather than passed over in silence, and it stays in the book.
    eyes._owe(("screen-timeout", "15000"), serial="some-other-phone")
    said = eyes.restore()
    check("another phone's change is left alone, and said so",
          said == ["some-other-phone: not attached, debt kept"]
          and eyes._owed("some-other-phone") == [("screen-timeout", "15000")], said)
    check("and it is still owed to that phone",
          eyes._owed("some-other-phone") == [("screen-timeout", "15000")])

    # A restore with no verified way to put something back must RAISE, not claim success.
    eyes._owe(("something-nobody-wrote-a-handler-for", "x"))
    try:
        eyes.restore()
        check("an unrestorable change refuses", False, "it reported success")
    except eyes.Blocked as refusal:
        check("an unrestorable change refuses", "no verified way" in str(refusal), refusal)
    check("and it stays in the book for the next try", len(eyes._owed("fixture")) == 1)

    # ---- the two changes that record NOTHING, and are stopped rather than journaled ---------------
    # Enumerating every function that changes something (not only the ones already journaled) turned up
    # two that could alter something of the founder's with no record: a screenshot over a file he named,
    # and an accessibility write from a caller that had not taken the book.
    import tempfile as _tf
    existing = Path(_tf.mkdtemp()) / "his-file.png"
    existing.write_text("something of his")
    try:
        eyes.shot(str(existing))
        check("a screenshot refuses to write over a file", False, "it overwrote it")
    except eyes.Blocked as refusal:
        check("a screenshot refuses to write over a file", "already exists" in str(refusal), refusal)
    check("and the file is untouched", existing.read_text() == "something of his")

    eyes._STATE["holding_journal"] = False
    try:
        eyes._put_a11y({"enabled_accessibility_services": "x", "accessibility_enabled": "1"})
        check("accessibility cannot be changed without the book", False, "it wrote them")
    except eyes.Blocked as refusal:
        check("accessibility cannot be changed without the book",
              "holding the restore book" in str(refusal), refusal)

    # ---- THE SWEEP, ENUMERATED FROM THE CODE ITSELF ----------------------------------------------
    # Six review rounds each found ONE function that wrote a debt and then made its change outside the
    # book's lock, so another session could settle the debt in between and leave the founder's phone
    # changed with nothing recording it. Six rounds, six functions, because each round was handed an
    # instance instead of the set.
    #
    # **THE FIRST VERSION OF THIS ROW WAS WEAKER THAN ITS OWN NAME.** It looked only at top-level
    # functions, matched the word `_journal_locked()` anywhere in the source INCLUDING COMMENTS, and
    # ignored `_owe_locked` and `_settled_locked` callers entirely — so it passed while claiming to make
    # the class impossible to reopen. A test that claims a mechanism and does not have it is worse than
    # no test, because it stops the next person looking.
    #
    # This version walks EVERY function at any nesting depth, including methods, decides "is it inside
    # the lock" from the syntax tree rather than from text, and covers the locked helpers too.
    import ast
    source = (Path(__file__).parent / "wispr_eyes.py").read_text()
    module = ast.parse(source)
    TOUCHES = {"_owe", "_settled", "_owe_locked", "_settled_locked"}

    def unguarded_calls(function):
        """Every debt call in this function that is NOT inside a `with _journal_locked()`.

        **IT WALKS, RATHER THAN COLLECTING NAMES.** The first version gathered the names called inside
        any lock and the names called anywhere, and compared the two sets — so one `_owe` inside a lock
        made every other `_owe` in the function count as protected. An unlocked call could hide behind a
        locked one, which is precisely the defect this row exists to find.

        **A LAMBDA OR A GENERATOR EXPRESSION RUNS LATER**, possibly after the lock is gone, so anything
        inside one starts again as unheld however deep in a `with` it was written.
        """
        bad = []

        def visit(node, held):
            # A nested definition is its own function and is judged on its own.
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                return
            if isinstance(node, (ast.Lambda, ast.GeneratorExp)):
                # Deferred: whatever is inside runs when it is CONSUMED, which may be outside the lock.
                for child in ast.iter_child_nodes(node):
                    visit(child, False)
                return
            if isinstance(node, ast.With):
                active = held
                for item in node.items:
                    visit(item.context_expr, active)
                    expr = item.context_expr
                    if (isinstance(expr, ast.Call) and isinstance(expr.func, ast.Name)
                            and expr.func.id == "_journal_locked"):
                        active = True
                for statement in node.body:
                    visit(statement, active)
                return
            if isinstance(node, ast.Call):
                target = node.func
                name = (target.id if isinstance(target, ast.Name)
                        else target.attr if isinstance(target, ast.Attribute) else None)
                # `getattr(module, "_owe")(...)` is the same call wearing a disguise.
                if (isinstance(target, ast.Call) and isinstance(target.func, ast.Name)
                        and target.func.id == "getattr" and len(target.args) >= 2
                        and isinstance(target.args[1], ast.Constant)):
                    name = target.args[1].value
                if name in TOUCHES and not held:
                    bad.append(node.lineno)
            for child in ast.iter_child_nodes(node):
                visit(child, held)

        for statement in function.body:
            visit(statement, False)
        return bad

    def needs_lock_review(node):
        """THE ONE DECISION, used by the sweep AND by every control beside it.

        The controls used to recompute this themselves, so changing the real rule left them green while
        the sweep started accepting the very thing they were named for. A control that does not share
        the decision it guards is not a control.
        """
        if node.name.endswith("_locked") or node.name in ("_owe", "_settled", "_atomic_change", "wrapped"):
            return False
        decorators = [getattr(d, "id", "") for d in node.decorator_list]
        # A DECORATOR CANNOT HOLD A LOCK ACROSS A `yield`, a lambda or a generator: it wraps the call
        # that BUILDS them, so the lock is gone before the body runs. Only an exact, known decorator
        # stack is credited; anything else might defer too.
        deferred = isinstance(node, ast.AsyncFunctionDef) or any(
            isinstance(n, (ast.Yield, ast.YieldFrom, ast.GeneratorExp, ast.Lambda))
            for n in ast.walk(node))
        if decorators == ["_atomic_change"] and not deferred:
            return False
        return bool(unguarded_calls(node))

    unlocked = [node.name for node in ast.walk(module)
                if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))
                and needs_lock_review(node)]
    check("recognised debt calls in non-exempt functions sit inside the book's lock", not unlocked, unlocked)

    # THE CONTROLS, all through the SAME decision, so changing the rule moves them together.
    def one(text):
        return ast.parse(text).body[0]

    for name, snippet, should_flag in (
        ("an unlocked call cannot hide behind a locked one",
         "def mixed():\n    with _journal_locked():\n        _owe(('a','b'))\n    _owe(('c','d'))\n", True),
        ("a comment mentioning the lock does not count",
         "def sneaky():\n    # with _journal_locked()\n    _owe(('x','y'))\n", True),
        # ONE decorator, deliberately. With `@contextmanager` under it as well, the stack alone is
        # unrecognised and the row passed without the rule ever having to notice a generator — so
        # deleting the deferred-work check left it green.
        ("a decorator on a generator does not count as holding the lock",
         "@_atomic_change\ndef a_take():\n    _owe(('t','x'))\n    yield\n", True),
        ("a debt reached through getattr is still seen",
         "def sly():\n    getattr(eyes, '_owe')(('a','b'))\n", True),
        ("a debt inside a generator expression is not covered by the lock around it",
         "def later():\n    with _journal_locked():\n        return (_owe(('a','b')) for _ in [1])\n", True),
        ("and an ordinary locked function is accepted",
         "def fine():\n    with _journal_locked():\n        _owe(('a','b'))\n", False),
        ("and a plain decorated function is accepted",
         "@_atomic_change\ndef also_fine():\n    _owe(('a','b'))\n", False),
    ):
        check(name, needs_lock_review(one(snippet)) is should_flag)

    # ---- the launcher presses during a live take (#192) prove they began no take ----------------------
    # `_press_launcher` is stubbed at its four seams: recording(), logs() (the newest recording_start line),
    # _adb (the press) and _dictation (the cancel). The proof is the identity of the newest start line.
    originals = {name: getattr(eyes, name) for name in ("recording", "logs", "_adb", "_dictation")}
    world = {"recording": True, "tail": ["09-21 11:45:53.000 I AudioCapture: recording_start [+0ms]"], "presses": [], "cancels": []}
    eyes.recording = lambda: world["recording"]
    eyes.logs = lambda pattern=None, lines=200: "\n".join(world["tail"][-lines:])
    eyes._adb = lambda command, timeout=60, check=True, serial=None: (world["presses"].append(command), (0, ""))[1]
    eyes._dictation = lambda what: world["cancels"].append(what)
    eyes._STATE["serial"] = "fixture"
    # 1. no new start: the newest line is unchanged through the deadline (and toggle_dictation sends ACTION_ASSIST)
    eyes.toggle_dictation()
    check("a press that began no take returns quietly, sends ACTION_ASSIST, and cancels nothing",
          len(world["presses"]) == 1 and "-a android.intent.action.ASSIST" in world["presses"][0] and world["cancels"] == [],
          (world["presses"], world["cancels"]))
    # 2. a new start after the press: a different newest line, cancelled and refused
    world["presses"].clear()
    def press_and_start(command, timeout=60, check=True, serial=None):
        world["presses"].append(command)
        # The tail ROLLS: the old start line is gone and the new one takes its place, so the count stays at
        # one and only the identity changes. A count-based proof would read "no new take" here.
        world["tail"] = ["09-21 11:46:06.000 I AudioCapture: recording_start [+0ms]"]
        return (0, "")
    eyes._adb = press_and_start
    try:
        eyes._press_launcher("toggle", "", deadline_s=1.0)
        check("a press that began a take is refused", False, "no refusal")
    except eyes.Blocked as refusal:
        check("a press that began a take is refused after cancelling it",
              world["cancels"] == ["cancel"] and "began a new take" in str(refusal), (world["cancels"], str(refusal)[:80]))
    # 3. a rolling tail that lost every start line after the press: cannot tell, refused, nothing cancelled
    world.update({"tail": ["09-21 11:45:53.000 I AudioCapture: recording_start [+0ms]"], "presses": [], "cancels": []})
    def press_and_roll(command, timeout=60, check=True, serial=None):
        world["presses"].append(command)
        world["tail"] = ["09-21 11:46:07.000 I AudioCapture: something else"]
        return (0, "")
    eyes._adb = press_and_roll
    try:
        eyes._press_launcher("toggle", "", deadline_s=1.0)
        check("a tail with no start line after the press is refused", False, "no refusal")
    except eyes.Blocked as refusal:
        check("a tail with no start line after the press is 'cannot tell', refused without a cancel",
              world["cancels"] == [] and "cannot be told" in str(refusal), (world["cancels"], str(refusal)[:80]))
    # 4. nothing recording: no press is sent at all
    world.update({"recording": False, "presses": []})
    try:
        eyes._press_launcher("toggle", "", deadline_s=1.0)
        check("with nothing recording the press is refused", False, "no refusal")
    except eyes.Blocked:
        check("with nothing recording no intent is sent", world["presses"] == [], world["presses"])
    for name, fn in originals.items():
        setattr(eyes, name, fn)
    # 5. _dictation raises Blocked when live dispatch reports dispatched=false (not alreadyIdle=true)
    orig_adb = eyes._adb
    eyes._adb = lambda command, timeout=60, check=True, serial=None: (0, "Result: Bundle[{dispatched=false, alreadyIdle=false}]\n")
    try:
        eyes._dictation("stop")
        check("_dictation refuses live dispatched=false", False, "no refusal")
    except eyes.Blocked as refusal:
        check("_dictation refuses live dispatched=false", "dispatched=false" in str(refusal), refusal)
    eyes._adb = lambda command, timeout=60, check=True, serial=None: (0, "Result: Bundle[{dispatched=false, alreadyIdle=true}]\n")
    eyes._dictation("cancel")
    check("_dictation accepts alreadyIdle=true on post-take cancel", True)
    eyes._adb = orig_adb
    eyes._STATE["serial"] = None

    # ---- freeze / thaw / kill act on ONE verified pid or refuse (#115) ----
    originals = {name: getattr(eyes, name) for name in ("_adb", "_JOURNAL", "devices", "is_emulator", "_spawn_debugger", "_kill_debugger", "_process_answers", "_adb_host", "_replace_owed_locked", "_settled_locked")}
    proc_book = Path(__file__).parent / ".test-proc-journal.json"
    if proc_book.exists():
        proc_book.unlink()
    eyes._JOURNAL = proc_book
    table = {"rows": [(100, "S", "com.envi.wispr"), (101, "S", "com.envi.wispr:audio")], "signals": [], "debuggers": [], "frozen": set(), "forwards": []}

    def proc_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("ps -A"):
            return 0, "  PID S NAME\n" + "".join(f"{pid} {state} {name}\n" for pid, state, name in table["rows"])
        if command.startswith("run-as com.envi.wispr kill -9 "):
            table["signals"].append(command)
            pid = int(command.split()[-1])
            table["rows"] = [row for row in table["rows"] if row[0] != pid]
            return 0, ""
        return 0, ""

    def fake_spawn(port, log_path):
        table["debuggers"].append(port)
        table["frozen"].add(port)
        with open(log_path, "w") as f:
            f.write(eyes.JDB_SUSPENDED + "\n")
        return 4242

    def fake_kill(host_pid, port):
        table["frozen"].discard(port)
        return f"debugger pid {host_pid} ended"

    writes = {"replaced": 0, "settled_by_freeze": 0, "freezing": False}
    real_replace, real_settle = eyes._replace_owed_locked, eyes._settled_locked

    def counting_replace(old, new, serial):
        writes["replaced"] += 1
        return real_replace(old, new, serial)

    def counting_settle(entry, serial):
        if writes["freezing"]:
            writes["settled_by_freeze"] += 1
        return real_settle(entry, serial)

    eyes._replace_owed_locked = counting_replace
    eyes._settled_locked = counting_settle
    eyes._adb = proc_adb
    eyes._adb_host = lambda args: table["forwards"].append(tuple(args)) or ""
    eyes._spawn_debugger = fake_spawn
    eyes._kill_debugger = fake_kill
    eyes._process_answers = lambda pid, within_s=3.0: not table["frozen"]
    eyes.devices = lambda: [("emulator-5554", "sdk_gphone64_arm64")]
    eyes.is_emulator = lambda serial=None: True
    eyes._STATE["serial"] = "emulator-5554"
    try:
        eyes.freeze_process("com.envi.wispr:asr")
        check("freezing a name with NO process is refused", False, "it froze")
    except eyes.Blocked as refusal:
        check("freezing a name with NO process is refused", "0 processes" in str(refusal) and table["debuggers"] == [], str(refusal)[:80])
    table["rows"].append((102, "S", "com.envi.wispr:audio"))
    try:
        eyes.freeze_process("com.envi.wispr:audio")
        check("freezing a name with TWO processes is refused", False, "it froze")
    except eyes.Blocked as refusal:
        check("freezing a name with TWO processes is refused", "2 processes" in str(refusal) and table["debuggers"] == [], str(refusal)[:80])
    del table["rows"][-1]
    writes["freezing"] = True
    line = eyes.freeze_process("com.envi.wispr:audio")
    writes["freezing"] = False
    check("the completed debt replaces the first in ONE write, never settle-then-owe",
          writes["replaced"] == 1 and writes["settled_by_freeze"] == 0, writes)
    check("one match is frozen through a debugger on its own forwarded port", table["debuggers"] == [18700 + 101] and "pid 101" in line, (table["debuggers"], line))
    owed = eyes._owed("emulator-5554")
    check("and the thaw is owed in the book with the debugger's pid", len(owed) == 1 and owed[0][0] == "frozen-process" and json.loads(owed[0][1])["host_pid"] == 4242, owed)
    restored = eyes.restore()
    check("restore() ends the debugger and settles the debt", not table["frozen"] and eyes._owed("emulator-5554") == [], (table["frozen"], restored))
    eyes.freeze_process("com.envi.wispr:audio")
    line = eyes.kill_process("com.envi.wispr:audio")
    check("a kill goes to the one pid from the app's own uid", table["signals"] == ["run-as com.envi.wispr kill -9 101"] and len(table["rows"]) == 1, (table["signals"], line))
    restored = eyes.restore()
    check("and restore() finds the frozen pid gone and settles it", eyes._owed("emulator-5554") == [], restored)
    for name, fn in originals.items():
        setattr(eyes, name, fn)
    eyes._STATE["serial"] = None
    eyes._STATE["restored_for"] = None
    for leftover in (proc_book, Path(str(proc_book) + ".lock"), Path(proc_book).parent / ".test-proc-journal.lock", Path(proc_book).parent / "jdb-101.log"):
        if leftover.exists():
            leftover.unlink()

    # ---- #213: freeze_thread picks exactly one thread by its whole name -------------------------------
    # The shape the Play AVD's jdb printed on 2026-09-22 (#213): decimal ids, varied classes, padded names.
    listing = """Group system:
  (java.lang.Thread)21318                                        Signal Catcher                     cond. waiting
Group main:
  (java.lang.Thread)21317                                        main                               running
  (kotlinx.coroutines.scheduling.CoroutineScheduler$Worker)21328 DefaultDispatcher-worker-1         cond. waiting
  (android.os.HandlerThread)21338                                AudioRouteThread                   running
  (java.lang.Thread)21342                                        AudioCaptureThread                 running
  (java.lang.Thread)21343                                        AudioCaptureThreadX                running
"""
    check("one thread matches by its whole name, never a prefix", eyes._thread_ids(listing, "AudioCaptureThread") == ["21342"],
          eyes._thread_ids(listing, "AudioCaptureThread"))
    check("a name with a single space is read whole", eyes._thread_ids(listing, "Signal Catcher") == ["21318"])
    check("zero matches is an empty list, which freeze_thread refuses", eyes._thread_ids(listing, "NoSuchThread") == [])
    doubled = listing + "  (java.lang.Thread)21399                                        AudioCaptureThread                 running\n"
    check("a duplicate name returns both, which freeze_thread refuses", len(eyes._thread_ids(doubled, "AudioCaptureThread")) == 2)
    thread_debt = ("frozen-process", json.dumps({"pid": 1, "name": "x", "port": 2, "host_pid": 3, "thread": "AudioCaptureThread"}))
    process_debt = ("frozen-process", json.dumps({"pid": 1, "name": "x", "port": 2, "host_pid": 3}))
    check("a thread freeze is recognised as one", eyes._frozen_thread_debt(thread_debt))
    check("a whole-process freeze is never kept by keep_frozen_threads", not eyes._frozen_thread_debt(process_debt))
    check("an unrelated debt is never kept", not eyes._frozen_thread_debt(("host-mic", "on")))

    # ---- #213: freeze_thread DRIVEN through fakes: the commands it sends, the book before the suspend,
    # the refusals, and both restore modes. The debugger's log is written by the fake as jdb would answer.
    names = ("_adb", "_JOURNAL", "devices", "is_emulator", "_spawn_commandable_debugger", "_kill_debugger",
             "_process_answers", "_adb_host", "_replace_owed_locked", "_debugger_on_port")
    originals = {name: getattr(eyes, name) for name in names}
    book_path = Path(__file__).parent / ".test-thread-journal.json"
    if book_path.exists():
        book_path.unlink()
    eyes._JOURNAL = book_path
    world = {"rows": [(100, "S", "com.envi.wispr"), (101, "S", "com.envi.wispr:audio")], "spawned": [],
             "killed": [], "listing": listing, "commands_at_replace": []}

    def thread_adb(command, timeout=60, check=True, serial=None):
        if command.startswith("ps -A"):
            return 0, "  PID S NAME\n" + "".join(f"{pid} {state} {name}\n" for pid, state, name in world["rows"])
        return 0, ""

    def fake_spawn_commandable(port, log_path, commands_path):
        world["spawned"].append(port)
        world["commands_path"] = commands_path
        open(commands_path, "w").close()
        with open(log_path, "w") as f:
            f.write("Initializing jdb ...\n> " + world["listing"] + "> [1] com.envi.wispr.audio.AudioCaptureService.captureLoop\n")
        return 5151

    real_replace = originals["_replace_owed_locked"]

    def recording_replace(old, new, serial):
        path = world.get("commands_path")
        world["commands_at_replace"].append(open(path).read() if path and Path(path).exists() else "")
        return real_replace(old, new, serial)

    eyes._adb = thread_adb
    eyes._adb_host = lambda args: ""
    eyes._spawn_commandable_debugger = fake_spawn_commandable
    eyes._kill_debugger = lambda host_pid, port: world["killed"].append((host_pid, port)) or f"debugger {host_pid} ended"
    eyes._process_answers = lambda pid, within_s=3.0: True
    eyes._replace_owed_locked = recording_replace
    eyes.devices = lambda: [("emulator-5554", "sdk_gphone64_arm64")]
    eyes.is_emulator = lambda serial=None: True
    eyes._STATE["serial"] = "emulator-5554"

    line = eyes.freeze_thread("com.envi.wispr:audio", "AudioCaptureThread")
    sent = open(world["commands_path"]).read()
    check("freeze_thread lists threads, suspends the one id, then reads its stack",
          sent == "threads\nsuspend 21342\nwhere 21342\n", repr(sent))
    check("the book names the thread id BEFORE the suspend is sent",
          len(world["commands_at_replace"]) == 2 and "suspend" not in world["commands_at_replace"][1], world["commands_at_replace"])
    owed = eyes._owed("emulator-5554")
    recorded = json.loads(owed[0][1]) if owed else {}
    check("and the debt carries the debugger pid and the thread id", len(owed) == 1 and recorded.get("host_pid") == 5151 and recorded.get("thread_id") == "21342", owed)
    check("it reports the frozen thread", "21342" in line and "captureLoop" in line, line)

    kept = eyes.restore(keep_frozen_threads=True)
    check("restore(keep_frozen_threads=True) keeps the thread freeze owed and ends no debugger",
          len(eyes._owed("emulator-5554")) == 1 and world["killed"] == [], (kept, world["killed"]))
    thawed = eyes.restore()
    check("a plain restore() ends that debugger and clears the debt",
          world["killed"] == [(5151, 18700 + 101)] and eyes._owed("emulator-5554") == [], (thawed, world["killed"]))

    for label, text in (("zero", listing.replace("AudioCaptureThread ", "SomeOtherThread    ")),
                        ("two", listing + "  (java.lang.Thread)21399                                        AudioCaptureThread                 running\n")):
        world["listing"] = text
        world["killed"] = []
        try:
            eyes.freeze_thread("com.envi.wispr:audio", "AudioCaptureThread")
            check(f"{label} matching threads is refused", False, "it froze")
        except eyes.Blocked as refusal:
            check(f"{label} matching threads is refused, thawed, and leaves no debt",
                  "exactly one is required" in str(refusal) and world["killed"] and eyes._owed("emulator-5554") == [],
                  (str(refusal)[:80], world["killed"]))

    # A debt written before its debugger's pid was (a crash mid-freeze): the one debugger GROUP on that port.
    ps_one = (" 6262  6262 /bin/sh -c tail -f /x | /opt/jdb -attach localhost:18999 > /y 2>&1\n"
              " 6263  6262 tail -f /x\n"
              " 6264  6262 /opt/jdb -attach localhost:18999\n"
              " 7000  7000 /opt/jdb -attach localhost:18000\n")
    check("a shell leader and its jdb child are ONE debugger, resolved to the leader", eyes._debugger_group(ps_one, 18999) == 6262,
          eyes._debugger_group(ps_one, 18999))
    ps_two = ps_one + " 8000  8000 /opt/jdb -attach localhost:18999\n"
    try:
        eyes._debugger_group(ps_two, 18999)
        check("two debugger groups on one port refuse", False, "it picked one")
    except eyes.Blocked as refusal:
        check("two debugger groups on one port refuse", "2 debugger process groups" in str(refusal), str(refusal))
    try:
        eyes._debugger_group(" 6264  6262 /opt/jdb -attach localhost:18999\n", 18999)
        check("a group whose leader is gone refuses", False, "it returned a pid")
    except eyes.Blocked:
        check("a group whose leader is gone refuses", True)
    check("no debugger on the port is None", eyes._debugger_group(ps_one, 18111) is None)
    real_run = eyes.subprocess.run

    class FailedPs:
        returncode = 1
        stdout = ""
        stderr = "ps: failed"

    eyes.subprocess.run = lambda *args, **kwargs: FailedPs()
    try:
        eyes._debugger_on_port(18999)
        check("a failed ps refuses rather than reading as no debugger", False, "it returned")
    except eyes.Blocked as refusal:
        check("a failed ps refuses rather than reading as no debugger", "ps failed" in str(refusal), str(refusal))
    finally:
        eyes.subprocess.run = real_run
    world["killed"] = []
    eyes._debugger_on_port = lambda port: 6262
    lines = eyes._thaw({"pid": 999, "name": "com.envi.wispr:gone", "port": 18999, "host_pid": None, "thread": "T"})
    check("a debt with no debugger pid is thawed through the group leader on its port", world["killed"] == [(6262, 18999)], (lines, world["killed"]))

    for name, fn in originals.items():
        setattr(eyes, name, fn)
    eyes._STATE["serial"] = None
    eyes._STATE["restored_for"] = None
    for leftover in (book_path, Path(str(book_path) + ".lock"), book_path.parent / ".test-thread-journal.lock",
                     book_path.parent / "jdb-101-thread.log", book_path.parent / "jdb-101-commands.txt"):
        if leftover.exists():
            leftover.unlink()

    # ---- #215 / #225: the real-boundary door, its preflight, its result policy, and fixture staging ----
    import hashlib as _hashlib225
    _, _, parakeet_rev, parakeet_files = eyes.REAL_BOUNDARY_MODELS["parakeet"]
    _, _, s1_rev, s1_files = eyes.REAL_BOUNDARY_MODELS["s1"]
    parakeet_sha = eyes._expected_receipt_sha256(parakeet_rev, parakeet_files)
    s1_sha = eyes._expected_receipt_sha256(s1_rev, s1_files)
    parakeet_receipt = f"{parakeet_sha}  no_backup/models/parakeet-ultra/.verified-receipt\n"
    parakeet_sizes = ".verified-receipt\t200\n" + "\n".join(f"{n}\t{sz}" for n, (sz, _) in parakeet_files.items()) + "\n"
    s1_receipt = f"{s1_sha}  no_backup/models/s1-mini/.verified-receipt\n"
    s1_sizes = ".verified-receipt\t100\n" + "\n".join(f"{n}\t{sz}" for n, (sz, _) in s1_files.items()) + "\n"
    s1_crlf_sha = _hashlib225.sha256(
        (s1_rev + "\r\n" + "\r\n".join(f"{n}={sz}:{sha}" for n, (sz, sha) in s1_files.items())).encode("utf-8")
    ).hexdigest()
    ready_probes = {
        "target": (0, "package:/data/app/base.apk\n"),
        "test": (0, "package:/data/app/test.apk\n"),
        "runner": (0, f"instrumentation:{eyes.TEST_RUNNER} (target={eyes.PACKAGE})\n"),
        "runas": (0, ""),
        "fixture": (0, "32000\n"),
        "parakeet_receipt": (0, parakeet_receipt),
        "parakeet_sizes": (0, parakeet_sizes),
        "s1_receipt": (0, s1_receipt),
        "s1_sizes": (0, s1_sizes),
    }
    check("every prerequisite present answers ready", eyes._real_boundary_preflight(dict(ready_probes)) == [],
          eyes._real_boundary_preflight(dict(ready_probes)))
    for label, key, value, needle in (
        ("no target APK", "target", (1, ""), f"{eyes.PACKAGE} is not installed"),
        ("no test APK", "test", (0, ""), "test APK"),
        ("no runner registration", "runner", (0, "instrumentation:other/Runner (target=other)\n"), "not registered"),
        ("no fixture", "fixture", (1, ""), "no usable fixture"),
        ("an empty fixture", "fixture", (0, "0\n"), "no usable fixture"),
        ("an odd-length fixture", "fixture", (0, "32001\n"), "no usable fixture"),
        ("a non-regular path at the fixture name", "fixture", (1, ""), "no usable fixture"),
        ("missing Parakeet receipt (#225)", "parakeet_receipt", (1, ""), "Parakeet Ultra"),
        ("wrong Parakeet receipt digest (#225)", "parakeet_receipt", (0, "0000  x\n"), "does not match pinned manifest"),
        ("CRLF receipt digest rejected (#225)", "s1_receipt", (0, f"{s1_crlf_sha}  x\n"), "does not match pinned manifest"),
        ("truncated Parakeet file (#225)", "parakeet_sizes", (0, ".verified-receipt\t200\nencoder-model.int8.onnx\t123\ndecoder_joint-model.int8.onnx\t18203490\nvocab.txt\t93939\n"), "wrong size"),
        ("extra unexpected file in model dir (#225)", "s1_sizes", (0, s1_sizes + "stray.tmp\t12\n"), "do not match expected"),
        ("blank line from newline-in-filename rejected (#225)", "s1_sizes", (0, "\n" + s1_sizes), "unexpected directory entry"),
        ("missing S1-mini receipt (#225)", "s1_receipt", (1, ""), "S1-mini"),
        ("missing S1-mini file (#225)", "s1_sizes", (1, ""), "could not be read"),
    ):
        probes = dict(ready_probes)
        probes[key] = value
        answer = eyes._real_boundary_preflight(probes)
        check(f"preflight: {label} answers its own NOT RUN", any(line.startswith("NOT RUN:") and needle in line for line in answer), answer)
    probes = dict(ready_probes)
    del probes["s1_receipt"]
    answer = eyes._real_boundary_preflight(probes)
    check("preflight (#225): omitted model probe key still answers NOT RUN",
          any(line.startswith("NOT RUN:") and "S1-mini" in line for line in answer), answer)
    probes = dict(ready_probes)
    probes["runas"] = (1, "run-as: package not debuggable")
    answer = eyes._real_boundary_preflight(probes)
    check("a failed run-as answers not-debuggable, never missing fixture",
          any("not debuggable" in line for line in answer) and not any("fixture" in line for line in answer), answer)

    def group(code, stack=""):
        return {"class": "com.envi.wispr.VoicePipelineDeviceTest", "test": "transcribesThenPolishesWithSavedCustomWords",
                "code": code, "stack": stack}

    prereq = "java.lang.AssertionError: Prerequisite: the saved custom name 'Saurabh' is not in this device's dictionary\n\tat x"
    cases = [
        ("0 is VERIFIED", [group(0)], "regression", "VERIFIED:"),
        ("a Prerequisite first line is NOT RUN", [group(-2, prereq)], "regression", "NOT RUN:"),
        ("another -2 is ISSUE", [group(-2, "java.lang.AssertionError: S1-mini did not become ready\n\tat x")], "regression", "ISSUE:"),
        ("Prerequisite in a later frame is ISSUE", [group(-2, "java.lang.AssertionError: boom\n\tat Prerequisite: x")], "regression", "ISSUE:"),
        ("a bare Prerequisite first line is ISSUE", [group(-2, "Prerequisite: something")], "regression", "ISSUE:"),
        ("-4 is ISSUE for the real-boundary door", [group(-4, "org.junit.AssumptionViolatedException: x")], "regression", "ISSUE:"),
        ("-4 is NOT RUN for an ordinary row", [group(-4, "org.junit.AssumptionViolatedException: x")], "not_run", "NOT RUN:"),
        ("-3 is ISSUE for the real-boundary door", [group(-3)], "regression", "ISSUE:"),
        ("-3 is NOT RUN for an ordinary row", [group(-3)], "not_run", "NOT RUN:"),
        ("-1 is ISSUE for the real-boundary door", [group(-1, "java.lang.RuntimeException: crash")], "regression", "ISSUE:"),
        ("-1 is ISSUE for an ordinary row", [group(-1, "java.lang.RuntimeException: crash")], "not_run", "ISSUE:"),
    ]
    for label, results, policy, expected in cases:
        lines = eyes._report_runner_results(results, policy)
        check(f"result policy: {label}", len(lines) == 1 and lines[0].startswith(expected), lines)
    lines = eyes._report_runner_results([group(0), {"INSTRUMENTATION_CODE": "0", "shortMsg": "Process crashed."}], "regression")
    check("an abnormal final instrumentation code is ISSUE", any(l.startswith("ISSUE: the instrumentation ended with code 0") for l in lines), lines)
    lines = eyes._report_runner_results([{"INSTRUMENTATION_CODE": "-1"}], "regression")
    check("a runner that reported no test is ISSUE", lines == ["ISSUE: the runner reported no test at all; UNKNOWN"], lines)
    collected, saw_final = eyes._collect_runner_groups(iter([group(1), group(0)]))
    verdict = eyes._real_boundary_report(collected, saw_final, False, 240)
    check("a passing group followed by EOF without a final code is ISSUE, never VERIFIED",
          not saw_final and verdict[0].startswith("ISSUE: the instrumentation ended without a final") and not any(l.startswith("VERIFIED") for l in verdict),
          verdict)
    collected, saw_final = eyes._collect_runner_groups(iter([group(0), {"INSTRUMENTATION_CODE": "-1"}]))
    verdict = eyes._real_boundary_report(collected, saw_final, False, 240)
    check("a passing group with its final code is VERIFIED", saw_final and verdict == ["VERIFIED: VoicePipelineDeviceTest.transcribesThenPolishesWithSavedCustomWords passed on the device"], verdict)
    verdict = eyes._real_boundary_report([group(0)], True, True, 240)
    check("a timed-out run is never VERIFIED", verdict[0].startswith("ISSUE: the instrumentation ran past") and not any(l.startswith("VERIFIED") for l in verdict), verdict)

    # The probes themselves: a DIRECTORY at the fixture name exists and stats, but `test -f` fails it.
    probe_calls = []
    real_adb = eyes._adb

    def directory_adb(command, timeout=60, check=True, serial=None):
        probe_calls.append((command, check))
        if command.startswith("pm path "):
            return 0, "package:/data/app/x.apk\n"
        if command == "pm list instrumentation":
            return 0, f"instrumentation:{eyes.TEST_RUNNER} (target={eyes.PACKAGE})\n"
        if "test -f cache/enviouswispr-uat.pcm" in command:
            return 1, ""
        if "stat -c %s cache/enviouswispr-uat.pcm" in command:
            return 0, "4096\n"
        return 0, ""

    eyes._adb = directory_adb
    try:
        probes = eyes._real_boundary_probes()
    finally:
        eyes._adb = real_adb
    answer = eyes._real_boundary_preflight(probes)
    check("a directory at the fixture name fails test -f and answers NOT RUN", any("no usable fixture" in line for line in answer), (answer, probes["fixture"]))
    check("every probe is read-only and keeps its status (check=False)", probe_calls and all(not chk for _, chk in probe_calls), probe_calls)

    # Staging, through a fake device filesystem.
    stage_names = ("_adb", "_exec_in", "_pcm16_from_sentence", "device")
    stage_originals = {name: getattr(eyes, name) for name in stage_names}
    rendered = {}

    def fake_render(sentence, path):
        data = bytes(range(256)) * 125
        with open(path, "wb") as f:
            f.write(data)
        rendered["bytes"] = data
        return path

    def make_fs(final=None, arrive_short=False, race=False, copy_fails=False, copy_short=False,
                create_denied=False, rm_fails=(), presence_unknown=False, interrupt=False,
                presence_raises=False, rm_raises=False, publish_raises=False, final_readback_raises=False):
        fs = {"files": {} if final is None else {"cache/enviouswispr-uat.pcm": final}, "ops": []}

        def fake_adb(command, timeout=60, check=True, serial=None):
            import shlex as _shlex
            if "test -f " in command:
                path = command.split("test -f ", 1)[1].split(" ")[0]
                if final_readback_raises and path == "cache/enviouswispr-uat.pcm" and any(op[0] == "publish" for op in fs["ops"]):
                    raise eyes.Blocked("the phone returned no status")
                fs["ops"].append(("readback", path))
                data = fs["files"].get(path)
                return (0, f"{len(data)}\n") if isinstance(data, bytes) else (1, "")
            if "set -C" in command:
                script = _shlex.split(command.split(" sh -c ", 1)[1])[0]
                dst = script.split("true > ", 1)[1].split(" ")[0]
                src = script.split("cat ", 1)[1].split(" ")[0]
                fs["ops"].append(("publish", src, dst))
                if publish_raises:
                    fs["files"][dst] = fs["files"][src][:10]
                    raise eyes.Blocked("adb could not reach emulator-5554: connection reset")
                if race:
                    fs["files"][dst] = b"theirs"
                if dst in fs["files"]:
                    return 3, "sh: can't create: File exists"
                if create_denied:
                    return 3, "sh: can't create: Permission denied"
                fs["files"][dst] = b""
                if copy_fails:
                    return 4, "cat: write error"
                fs["files"][dst] = fs["files"][src][:-2] if copy_short else fs["files"][src]
                return 0, ""
            if " rm -f " in command:
                path = command.split(" rm -f ", 1)[1].strip()
                fs["ops"].append(("rm", path))
                if rm_raises:
                    raise eyes.Blocked("adb could not reach emulator-5554: offline")
                if any(path.startswith(stuck) for stuck in rm_fails):
                    return 1, "rm: Permission denied"
                fs["files"].pop(path, None)
                return 0, ""
            if "then echo present" in command:
                if presence_unknown:
                    return 1, ""
                if presence_raises:
                    raise eyes.Blocked("the phone returned no status")
                path = command.split("[ -e ", 1)[1].split(" ]", 1)[0]
                return 0, "present\n" if path in fs["files"] else "absent\n"
            return 0, ""

        def fake_exec_in(remote, local_path):
            target = remote[-1].split("> ", 1)[1]
            data = open(local_path, "rb").read()
            fs["ops"].append(("exec-in", target))
            fs["sent"] = data
            fs["files"][target] = data[: len(data) // 2] if arrive_short else data
            if interrupt:
                raise Interrupted()
            return 0

        return fs, fake_adb, fake_exec_in

    eyes._pcm16_from_sentence = fake_render
    eyes.device = lambda: "emulator-5554"
    fs, eyes._adb, eyes._exec_in = make_fs()
    try:
        line = eyes.stage_uat_fixture("EnviousWispr is ready for Saurabh")
    except eyes.Blocked as refusal:
        line = f"refused: {refusal}"
    kinds = [op[0] for op in fs["ops"]]
    temp = next(op[1] for op in fs["ops"] if op[0] == "exec-in")
    check("staging streams the exact rendered bytes", fs.get("sent") == rendered["bytes"])
    check("a successful stage: temp write, temp read-back, no-overwrite publish, final read-back, temp removal, in order",
          kinds == ["readback", "exec-in", "readback", "publish", "readback", "rm"] and fs["ops"][3] == ("publish", temp, "cache/enviouswispr-uat.pcm")
          and fs["ops"][4] == ("readback", "cache/enviouswispr-uat.pcm") and fs["ops"][5] == ("rm", temp)
          and fs["files"].get("cache/enviouswispr-uat.pcm") == rendered["bytes"] and temp not in fs["files"] and line.startswith("staged"),
          (fs["ops"], line))
    theirs = b"founder"
    fs, eyes._adb, eyes._exec_in = make_fs(final=theirs)
    line = eyes.stage_uat_fixture("x")
    check("an existing fixture is never touched and nothing is sent", fs["files"]["cache/enviouswispr-uat.pcm"] == theirs
          and not any(op[0] in ("exec-in", "publish") for op in fs["ops"]) and "left untouched" in line, (fs["ops"], line))
    fs, eyes._adb, eyes._exec_in = make_fs(race=True)
    line = eyes.stage_uat_fixture("x")
    check("a fixture that appears mid-stage is left untouched and the temporary name is removed",
          fs["files"]["cache/enviouswispr-uat.pcm"] == b"theirs" and not any(k.startswith("cache/.") for k in fs["files"])
          and "left untouched" in line, (fs["ops"], line))
    fs, eyes._adb, eyes._exec_in = make_fs(arrive_short=True)
    try:
        eyes.stage_uat_fixture("x")
        check("a short transfer refuses", False, "it staged")
    except eyes.Blocked:
        check("a short transfer refuses, publishes nothing and removes the temporary name",
              "cache/enviouswispr-uat.pcm" not in fs["files"] and not any(k.startswith("cache/.") for k in fs["files"])
              and not any(op[0] == "publish" for op in fs["ops"]), fs["ops"])
    class Interrupted(BaseException):
        pass

    fs, eyes._adb, eyes._exec_in = make_fs(interrupt=True)
    try:
        eyes.stage_uat_fixture("x")
        check("an interrupt after the temporary write propagates", False, "it returned")
    except Interrupted:
        check("an interrupt after the temporary write removes the temporary before propagating",
              not fs["files"] and fs["ops"][-1][0] == "rm", fs["ops"])
    fs, eyes._adb, eyes._exec_in = make_fs(create_denied=True, presence_raises=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a presence probe that raises is BLOCKED", False, line)
    except eyes.Blocked as refusal:
        check("a presence probe that raises reads as could-not-tell, never as absent",
              "could not tell" in str(refusal) and "no fixture is there" not in str(refusal), str(refusal))
    fs, eyes._adb, eyes._exec_in = make_fs(copy_fails=True, rm_raises=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a removal that raises is BLOCKED", False, line)
    except eyes.Blocked as refusal:
        check("a removal that raises names the final name and the temporary as possibly remaining",
              "cache/enviouswispr-uat.pcm may remain (rm raised" in str(refusal) and "temporary" in str(refusal), str(refusal))
    fs, eyes._adb, eyes._exec_in = make_fs(publish_raises=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a publish that loses its answer is BLOCKED", False, line)
    except eyes.Blocked as refusal:
        check("a publish that loses its answer names the final name, leaves it, and removes the temporary",
              "indeterminate publish (presence: present)" in str(refusal)
              and list(fs["files"]) == ["cache/enviouswispr-uat.pcm"], (str(refusal), fs["ops"]))
    fs, eyes._adb, eyes._exec_in = make_fs(final_readback_raises=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a final read-back that raises is BLOCKED", False, line)
    except eyes.Blocked as refusal:
        check("a final read-back that raises removes the final name this call created and the temporary",
              "could not be read back" in str(refusal) and not fs["files"], (str(refusal), fs["ops"]))
    fs, eyes._adb, eyes._exec_in = make_fs(create_denied=True, presence_unknown=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a refused creation the device cannot see behind is BLOCKED", False, line)
    except eyes.Blocked as refusal:
        check("a refused creation the device cannot see behind is BLOCKED as unknown, never as absent",
              "could not tell" in str(refusal) and "no fixture is there" not in str(refusal), str(refusal))
    fs, eyes._adb, eyes._exec_in = make_fs(create_denied=True)
    try:
        line = eyes.stage_uat_fixture("x")
        check("a creation refused with nothing there is BLOCKED, never a race", False, line)
    except eyes.Blocked as refusal:
        check("a creation refused with nothing there is BLOCKED, never a race, and leaves no temporary",
              "appeared" not in str(refusal) and "Permission denied" in str(refusal) and not fs["files"], (str(refusal), fs["ops"]))
    for label, kwargs, stuck in (
        ("a temporary that cannot be removed after a successful stage", {"rm_fails": ("cache/.",)}, "temporary"),
        ("a final name that cannot be removed after a failed copy", {"copy_fails": True, "rm_fails": ("cache/enviouswispr",)}, "cache/enviouswispr-uat.pcm may remain"),
    ):
        fs, eyes._adb, eyes._exec_in = make_fs(**kwargs)
        try:
            line = eyes.stage_uat_fixture("x")
            check(f"{label} is BLOCKED", False, line)
        except eyes.Blocked as refusal:
            check(f"{label} is BLOCKED and says what may remain", "may remain" in str(refusal) and stuck in str(refusal), str(refusal))
    for label, kwargs in (("a failed copy", {"copy_fails": True}), ("a short copy", {"copy_short": True})):
        fs, eyes._adb, eyes._exec_in = make_fs(**kwargs)
        try:
            eyes.stage_uat_fixture("x")
            check(f"{label} refuses", False, "it staged")
        except eyes.Blocked:
            check(f"{label} refuses and removes both the final name it created and the temporary name",
                  not fs["files"], fs["ops"])
    for name, fn in stage_originals.items():
        setattr(eyes, name, fn)

    captured = []
    render_originals = {name: getattr(eyes, name) for name in ("_has_tool", "_checked")}
    eyes._has_tool = lambda name: True

    def fake_checked(args, timeout=60):
        captured.append(args)
        if args[0] == "ffmpeg":
            open(args[-1], "wb").close()

    eyes._checked = fake_checked
    import tempfile
    out = eyes._pcm16_from_sentence("x", tempfile.mktemp(suffix=".pcm"))
    ffmpeg = next(a for a in captured if a[0] == "ffmpeg")
    check("the fixture renders s16le, 16 kHz, mono", ffmpeg[ffmpeg.index("-f") + 1] == "s16le" and ffmpeg[ffmpeg.index("-ar") + 1] == "16000"
          and ffmpeg[ffmpeg.index("-ac") + 1] == "1", ffmpeg)
    check("with a half-second 16 kHz tail", Path(out).stat().st_size == 16000, Path(out).stat().st_size)
    Path(out).unlink()
    for name, fn in render_originals.items():
        setattr(eyes, name, fn)

    test_pick_one_groups()
    test_enable_auto_paste_cycles_only_ours()
    test_agent()
    test_issue_525_emulator_gaps()
    test_issue_440_uat_reliability()
    test_issue_607_restore_since_keeps_caller_debts()
    test_issue_686_restore_leaves_other_devices_alone()
    test_issue_589_recording_asks_the_audio_server_when_the_log_is_silent()

    # ---- #384: a duplicate wireless connection has a space inside its serial --------------------------
    devices_original_run = eyes._run
    listing = (
        "List of devices attached\n"
        "adb-R5GL11DR0EZ-mWi7wF (2)._adb-tls-connect._tcp device product:m3quew model:SM_S948U1 device:m3q transport_id:10\n"
        "adb-R5GL11DR0EZ-mWi7wF._adb-tls-connect._tcp device product:m3quew model:SM_S948U1 device:m3q transport_id:1\n"
        "emulator-5554          device product:sdk_gphone64_arm64 model:sdk_gphone64_arm64 device:emu64a transport_id:9\n"
        "R5GL11DR0EZ            offline transport_id:4\n"
    )
    eyes._run = lambda args, **kw: (0, listing, "")
    try:
        attached = eyes.devices()
    finally:
        eyes._run = devices_original_run
    check("devices() keeps the whole serial of a duplicate wireless connection (#384)",
          attached == [("adb-R5GL11DR0EZ-mWi7wF (2)._adb-tls-connect._tcp", "SM_S948U1"),
                       ("adb-R5GL11DR0EZ-mWi7wF._adb-tls-connect._tcp", "SM_S948U1"),
                       ("emulator-5554", "sdk_gphone64_arm64")], attached)

    print()
    print(f"{len(PASSED)} passed, {len(FAILED)} failed")
    if FAILED:
        print("failed: " + ", ".join(FAILED))
    return 1 if FAILED else 0


def test_issue_607_restore_since_keeps_caller_debts():
    """#607: a helper's cleanup pays only the debts its own run made; a switch the caller set before stays."""
    import tempfile
    names = ("_JOURNAL", "device", "devices", "_restore_one")
    originals = {name: getattr(eyes, name) for name in names}
    saved_serial, saved_ids = eyes._STATE["serial"], dict(eyes._STATE["identities"])
    paid = []
    try:
        eyes._JOURNAL = Path(tempfile.mkdtemp()) / "restore.json"
        eyes._STATE["serial"] = "fixture"
        eyes._STATE["identities"]["fixture"] = "fixture"
        eyes.device = lambda: "fixture"
        eyes.devices = lambda: [("fixture", "M")]
        eyes._restore_one = lambda entry, serial=None: paid.append(tuple(entry))
        eyes._owe(("switch", "Sounds|Vibrate|on"))
        mark = eyes.journal_mark()
        eyes._owe(("agent", "started"))
        done = eyes.restore(since=mark)
        check("restore(since=) pays the run's own debt (#607)", paid == [("agent", "started")], paid)
        check("and keeps the caller's earlier debt owed (#607)", eyes._owed() == [("switch", "Sounds|Vibrate|on")], eyes._owed())
        check("and says it kept it (#607)", any("owed before this run" in line for line in done), done)
        paid.clear()
        eyes.restore()
        check("a plain restore() still pays everything (#607)", paid == [("switch", "Sounds|Vibrate|on")] and eyes._owed() == [], (paid, eyes._owed()))
    finally:
        for name, fn in originals.items():
            setattr(eyes, name, fn)
        eyes._STATE["serial"] = saved_serial
        eyes._STATE["identities"] = saved_ids


def test_issue_686_restore_leaves_other_devices_alone():
    """#686: restore() pays the host's and the selected device's debts; another device's are another session's."""
    import contextlib
    import io
    import tempfile
    names = ("_JOURNAL", "device", "devices", "_restore_one")
    originals = {name: getattr(eyes, name) for name in names}
    saved_serial, saved_ids = eyes._STATE["serial"], dict(eyes._STATE["identities"])
    paid = []
    try:
        eyes._JOURNAL = Path(tempfile.mkdtemp()) / "restore.json"
        eyes._STATE["serial"] = "emu-cable"
        # One emulator this session selected, one phone another session holds.
        eyes._STATE["identities"].update({"emu-cable": "EMU", "phone-cable": "PHONE"})
        eyes.device = lambda: "emu-cable"
        attached = [("emu-cable", "M"), ("phone-cable", "M")]
        eyes.devices = lambda: attached
        eyes._restore_one = lambda entry, serial=None: paid.append((tuple(entry), serial))
        mine, theirs, mac = ("screen-timeout", "60000"), ("switch", "Sounds|Vibrate|on"), ("mac-input", "Mic")

        def book(contents):
            paid.clear()
            eyes._JOURNAL.write_text(json.dumps(contents))

        def owed():
            return {key: [tuple(e) for e in entries] for key, entries in eyes._journal_read().items() if entries}

        book({"EMU": [mine], "PHONE": [theirs], "host": [mac]})
        said = eyes.restore()
        check("restore() pays the host's and the selected device's debts (#686)",
              paid == [(mac, None), (mine, None)], paid)
        check("and keeps another attached device's debt (#686)", owed() == {"PHONE": [theirs]}, owed())
        check("and says which device it kept it for (#686)",
              any("kept" in line and "PHONE" in line and theirs[1] in line for line in said), said)

        book({"EMU": [mine], "PHONE": [theirs]})
        said = eyes.restore(every_device=True)
        check("restore(every_device=True) pays both (#686)",
              paid == [(mine, None), (theirs, "phone-cable")] and owed() == {}, (paid, owed()))

        book({"emu-cable": [mine], "phone-cable": [theirs]})
        eyes.restore()
        check("a debt filed under a cable name still reaches its own hardware (#686)",
              paid == [(mine, None)] and owed() == {"PHONE": [theirs]}, (paid, owed()))

        attached = [("emu-cable", "M")]
        for every in (False, True):
            book({"PHONE": [theirs]})
            said = eyes.restore(every_device=every)
            check(f"an unattached device's debt is kept, every_device={every} (#686)",
                  paid == [] and owed() == {"PHONE": [theirs]}
                  and any("PHONE: not attached, debt kept" in line for line in said), (paid, said))

        attached = [("emu-cable", "M"), ("phone-cable", "M")]
        for argv, expected in ((["restore"], {"PHONE": [theirs]}), (["restore", "--all-devices"], {})):
            book({"PHONE": [theirs]})
            with contextlib.redirect_stdout(io.StringIO()):
                code = eyes._main(argv)
            check(f"the command line {argv} leaves {len(expected)} device(s) owed (#686)",
                  code == 0 and owed() == expected, (code, owed()))
        book({"PHONE": [theirs]})
        with contextlib.redirect_stderr(io.StringIO()):
            code = eyes._main(["restore", "--all"])
        check("a mistyped restore option changes nothing (#686)",
              code == 2 and owed() == {"PHONE": [theirs]}, (code, owed()))
    finally:
        for name, fn in originals.items():
            setattr(eyes, name, fn)
        eyes._STATE["serial"] = saved_serial
        eyes._STATE["identities"].clear()
        eyes._STATE["identities"].update(saved_ids)


def test_issue_589_recording_asks_the_audio_server_when_the_log_is_silent():
    """#589: with no take line in the log, the audio policy's input list answers True, False or Blocked."""
    def client(uid, state="Active", n=1):
        return f"      {n}. Port ID: {15 + n}; Session ID: 73; uid {uid}; State: {state}"

    def port(*clients, count=None, n=1):
        return [f"  {n}. Port ID: {n + 14}; 0x0000 (AUDIO_INPUT_FLAG_NONE); I/O handle: {45 + n}",
                "     AUDIO_FORMAT_PCM_16_BIT; 16000; Channel mask: 0x10",
                "     Devices: AUDIO_DEVICE_IN_BUILTIN_MIC, @:bottom",
                f"     AudioRecord Clients ({len(clients) if count is None else count}):", *clients]

    def dump(*ports, inputs=None, end=" Total Effects CPU: 0.000000 MIPS"):
        total = sum(1 for p in ports if "I/O handle" in p) if inputs is None else inputs
        return "\n".join([" Outputs (1):", client(10214), f" Inputs ({total}):", *ports, "", end,
                          " Audio Patches (3):"])

    saved = eyes._adb, eyes.logs
    audio, package = [""], ["package:com.envi.wispr.test uid:10217\npackage:com.envi.wispr uid:10214\n"]
    try:
        eyes._adb = lambda command, timeout=60, check=True, serial=None: (
            0, package[0] if command.startswith("cmd package list") else audio[0])
        eyes.logs = lambda pattern=None, lines=200: ""

        def answer(text):
            audio[0] = text
            try:
                return eyes.recording()
            except eyes.Blocked:
                return "blocked"

        for name, text, expected in (
            ("our app active", dump(*port(client(10214))), True),
            ("our app active on a second input", dump(*port(client(10421)), *port(client(10214), n=2)), True),
            ("our app under a second Android user", dump(*port(client(1010214))), True),
            ("nothing recording", dump(), False),
            ("only another app", dump(*port(client(10421))), False),
            ("only our test package", dump(*port(client(10217))), False),
            ("our app listed but inactive", dump(*port(client(10214, "Inactive"))), False),
            ("no input list", " Outputs (0):\n Total Effects CPU: 0.000000 MIPS", "blocked"),
            ("empty answer", "", "blocked"),
            ("cut off before the end mark", dump(*port(client(10214)), end=""), "blocked"),
            ("an input missing from the list", dump(inputs=1), "blocked"),
            ("a client missing from its input", dump(*port(count=1)), "blocked"),
            ("a state of another kind", dump(*port(client(10214, "Starting"))), "blocked"),
        ):
            got = answer(text)
            check(f"recording() with a silent log, {name} (#589)", got == expected, got)

        package[0] = ""
        check("recording() is blocked when the app's uid cannot be read (#589)",
              answer(dump(*port(client(10214)))) == "blocked")
        eyes.logs = lambda pattern=None, lines=200: "I/AudioCapture: recording_stop [+2ms]"
        check("a log that saw the take stays the first witness (#589)",
              answer(dump(*port(client(10214)))) is False)
    finally:
        eyes._adb, eyes.logs = saved


def test_issue_525_emulator_gaps():
    """#525: open_app via resolve-activity + am start, journaled lock_emulator + wake_and_raise_bouncer, PIN & no-cred unlock."""
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        saved = {
            "serial": eyes._STATE.get("serial"),
            "tree": eyes._STATE.get("tree"),
            "journal": eyes._JOURNAL,
            "_run": eyes._run,
            "_adb": eyes._adb,
            "devices": eyes.devices,
            "_screen_size": eyes._screen_size,
            "sleep": eyes.time.sleep,
        }
        try:
            eyes._JOURNAL = Path(tmp) / "restore.json"
            eyes._STATE["serial"] = "emulator-5554"
            eyes._STATE["tree"] = None
            eyes.time.sleep = lambda _s: None
            state = {
                "qemu": "1",
                "disabled": "true",
                "pin": None,
                "keyguard": "false",
                "awake": True,
                "field": "none",
                "foreground": "com.android.launcher",
                "resolved": {
                    "com.google.android.apps.messaging": "priority=0 preferredOrder=0 match=0x108000 isDefault=true\ncom.google.android.apps.messaging/.ui.ConversationListActivity\n",
                },
            }
            sent = []
            lock_baseline_lock_checks = []
            PIN_XML = (
                '<?xml version="1.0"?><hierarchy rotation="0">'
                '<node text="" resource-id="com.android.systemui:id/pinEntry" bounds="[0,0][100,50]" package="com.android.systemui" clickable="false" enabled="true" />'
                '</hierarchy>'
            )
            KEYPAD_ONLY_XML = (
                '<?xml version="1.0"?><hierarchy rotation="0">'
                + "".join(
                    f'<node text="{d}" resource-id="com.android.systemui:id/key{d}" bounds="[0,0][10,10]" package="com.android.systemui" clickable="true" enabled="true" />'
                    for d in range(10)
                )
                + "</hierarchy>"
            )
            LOCK_XML = (
                '<?xml version="1.0"?><hierarchy rotation="0">'
                '<node text="Sun" resource-id="" bounds="[0,0][100,50]" package="com.android.systemui" clickable="false" enabled="true" />'
                '</hierarchy>'
            )
            FG_XML = lambda pkg: (
                f'<?xml version="1.0"?><hierarchy rotation="0">'
                f'<node text="App" resource-id="" bounds="[0,0][100,100]" package="{pkg}" clickable="true" enabled="true" />'
                f'</hierarchy>'
            )

            def fake_run(args, timeout=60):
                if args[-1] == "getprop ro.kernel.qemu":
                    return 0, state["qemu"] + "\n", ""
                return 0, "", ""

            def fake_adb(command, timeout=60, check=True, serial=None):
                sent.append(command)
                if command.startswith("dumpsys power"):
                    return 0, f"mWakefulness={'Awake' if state['awake'] else 'Asleep'}\n"
                if "isKeyguardShowing" in command:
                    return 0, f"isKeyguardShowing={state['keyguard']}\n"
                if command == "locksettings get-disabled":
                    if lock_baseline_lock_checks is not None:
                        lock_baseline_lock_checks.append(eyes._STATE.get("holding_journal"))
                    return 0, f"{state['disabled']}\n"
                if command == "locksettings verify":
                    if lock_baseline_lock_checks is not None:
                        lock_baseline_lock_checks.append(eyes._STATE.get("holding_journal"))
                    if state["pin"] is None:
                        return 0, "Lock credential verified successfully\n"
                    return 255, "User has a lock credential, but old credential was not provided\n"
                if command.startswith("locksettings verify --old "):
                    candidate = command.split("--old ", 1)[1].strip("'\"")
                    if state["pin"] == candidate:
                        return 0, "Lock credential verified successfully\n"
                    return 1, "Lock credential didn't match\n"
                if command.startswith("locksettings set-disabled "):
                    state["disabled"] = command.split()[-1]
                    return 0, f"Lock screen disabled set to {state['disabled']}\n"
                if command.startswith("locksettings set-pin "):
                    if state["pin"] is not None:
                        return 1, "Credential already set\n"
                    state["pin"] = command.split()[-1].strip("'\"")
                    return 0, f"Pin set to '{state['pin']}'\n"
                if command.startswith("locksettings clear --old "):
                    candidate = command.split("--old ", 1)[1].strip("'\"")
                    if state["pin"] == candidate:
                        state["pin"] = None
                        return 0, "Lock credential cleared\n"
                    return 1, "Lock credential didn't match\n"
                if command == "input keyevent KEYCODE_POWER":
                    state["awake"] = not state["awake"]
                    if not state["awake"]:
                        state["keyguard"] = "true"
                    return 0, ""
                if command == "input keyevent KEYCODE_WAKEUP":
                    state["awake"] = True
                    return 0, ""
                if command == "wm dismiss-keyguard":
                    if state["pin"] is None:
                        state["keyguard"] = "false"
                    else:
                        state["field"] = "pin"
                    return 0, ""
                if command.startswith("input text ") and command == f"input text {state['pin']}":
                    state["entered_pin"] = True
                    return 0, ""
                if command == "input keyevent KEYCODE_ENTER":
                    if state.pop("entered_pin", False):
                        state["keyguard"] = "false"
                    return 0, ""
                if command.startswith("cmd package resolve-activity "):
                    pkg = command.split()[-1].strip("'\"")
                    return 0, state["resolved"].get(pkg, "No activity found\n")
                if command.startswith("am start -n "):
                    comp = command.split("-n ", 1)[1].strip("'\"")
                    state["foreground"] = comp.split("/", 1)[0]
                    return 0, f"Starting: Intent {{ cmp={comp} }}\n"
                if command.startswith("uiautomator dump"):
                    return 0, ""
                if command.startswith("cat "):
                    if state["keyguard"] == "true":
                        if state["field"] == "pin":
                            return 0, PIN_XML
                        if state["field"] == "keypad":
                            return 0, KEYPAD_ONLY_XML
                        return 0, LOCK_XML
                    return 0, FG_XML(state["foreground"])
                if command == "adb devices -l":
                    return 0, ""
                return 0, ""

            eyes._run = fake_run
            eyes._adb = fake_adb
            eyes.devices = lambda: [("emulator-5554", "sdk_gphone64_arm64"), ("100.94.206.47:5555", "SM_S948U1")]
            eyes._screen_size = lambda: (1080, 2400)

            # 1. open_app uses resolve-activity + am start (never monkey).
            sent.clear()
            out = eyes.open_app("com.google.android.apps.messaging")
            check("open_app uses cmd package resolve-activity + am start without monkey (#525)",
                  out == "com.google.android.apps.messaging is on screen"
                  and any(c.startswith("cmd package resolve-activity") for c in sent)
                  and any(c.startswith("am start -n com.google.android.apps.messaging/.ui.ConversationListActivity") for c in sent)
                  and not any("monkey" in c for c in sent), (out, sent))
            try:
                eyes.open_app("com.missing.app")
                check("open_app refuses package with no LAUNCHER activity", False, "returned")
            except eyes.Blocked as refusal:
                check("open_app refuses package with no LAUNCHER activity", "no LAUNCHER activity" in str(refusal), str(refusal))

            # 2. NO CREDENTIAL reported when unlocked or swipe lock without PIN.
            no_cred = eyes.unlock_emulator()
            check("unlock_emulator reports NO CREDENTIAL on unlocked AVD without password (#525)",
                  no_cred.startswith("NO CREDENTIAL"), no_cred)
            state["disabled"], state["keyguard"], state["pin"] = "false", "true", None
            sent.clear()
            swipe_open = eyes.unlock_emulator()
            check("unlock_emulator reports NO CREDENTIAL and sends zero PIN text on insecure swipe lock (#525)",
                  swipe_open.startswith("NO CREDENTIAL") and not any("input text" in c for c in sent)
                  and state["keyguard"] == "false", (swipe_open, sent, state))
            state["disabled"] = "true"

            # 3. lock_emulator journals before locking (reading baseline inside the lock), wake_and_raise_bouncer opens bouncer cleanly, PIN & keypad-only unlock work.
            sent.clear()
            lock_baseline_lock_checks.clear()
            lock_msg = eyes.lock_emulator("1234")
            check("lock_emulator reads lock baseline and credential inside _journal_locked() (#525)",
                  len(lock_baseline_lock_checks) >= 2 and all(lock_baseline_lock_checks),
                  lock_baseline_lock_checks)
            check("lock_emulator sets disabled=false, sets PIN, sends power key, journals prior state (#525)",
                  "locked with PIN" in lock_msg and state["keyguard"] == "true" and state["pin"] == "1234"
                  and any(w == "emulator-lock" for w, _ in eyes._owed("emulator-5554")), (lock_msg, state, eyes._owed("emulator-5554")))
            bouncer_msg = eyes.wake_and_raise_bouncer()
            check("wake_and_raise_bouncer wakes and raises PIN field without entering PIN (#525)",
                  bouncer_msg == "bouncer up" and not any("input text" in c for c in sent), (bouncer_msg, sent))
            unlocked = eyes.unlock_emulator()
            check("unlock_emulator accepts pinEntry layout and unlocks (#525)",
                  unlocked == "unlocked" and state["keyguard"] == "false", (unlocked, state))

            # Custom PIN ('5678'): unlock_emulator and ready()/open_app() use the journaled PIN rather than EMULATOR_PIN.
            eyes.restore()
            state["awake"] = True
            eyes.lock_emulator("5678")
            check("open_app() unlocks a custom-PIN locked emulator through ready() (#525)",
                  eyes.open_app("com.google.android.apps.messaging") == "com.google.android.apps.messaging is on screen"
                  and state["keyguard"] == "false" and "input text 5678" in sent, (sent, state))
            custom_restore = eyes.restore()
            check("restore() clears custom PIN 5678 and restores disabled=true (#525)",
                  state["pin"] is None and state["disabled"] == "true" and not eyes._owed("emulator-5554"),
                  (custom_restore, state))
            state["awake"] = True
            eyes.lock_emulator("1234")

            # Keypad-only layout (key0..key9 without pinEntry) also recognized.
            state["keyguard"], state["field"], state["awake"] = "true", "keypad", False
            eyes._adb = lambda cmd, **kw: fake_adb(cmd, **kw)
            # Reset field handling inside wm dismiss-keyguard temporarily for keypad-only check
            orig_fake_adb = fake_adb
            def keypad_adb(command, timeout=60, check=True, serial=None):
                res = orig_fake_adb(command, timeout=timeout, check=check, serial=serial)
                if command == "wm dismiss-keyguard":
                    state["field"] = "keypad"
                return res
            eyes._adb = keypad_adb
            check("unlock_emulator accepts key0..key9 PIN pad without pinEntry (#525)",
                  eyes.unlock_emulator() == "unlocked" and state["keyguard"] == "false", state)
            eyes._adb = fake_adb

            # 4. restore() clears PIN, restores get-disabled=true, wakes/dismisses keyguard, and settles debt.
            state["keyguard"], state["awake"] = "true", False
            restored = eyes.restore()
            check("restore() clears PIN, restores disabled=true, clears keyguard, and settles debt (#525)",
                  state["pin"] is None and state["disabled"] == "true" and state["keyguard"] == "false"
                  and not eyes._owed("emulator-5554") and any("emulator-lock" in r for r in restored), (restored, state))

            # 5. Physical phone refuses lock_emulator and wake_and_raise_bouncer before touching adb.
            eyes._STATE["serial"] = "100.94.206.47:5555"
            sent.clear()
            for fn in (eyes.lock_emulator, eyes.wake_and_raise_bouncer):
                try:
                    fn()
                    check(f"{fn.__name__} refuses physical phone", False, "passed")
                except eyes.Blocked as refusal:
                    check(f"{fn.__name__} refuses physical phone with zero adb commands",
                          "not an emulator" in str(refusal) and sent == [], (refusal, sent))
        finally:
            eyes._STATE["serial"] = saved["serial"]
            eyes._STATE["tree"] = saved["tree"]
            eyes._JOURNAL = saved["journal"]
            eyes._run = saved["_run"]
            eyes._adb = saved["_adb"]
            eyes.devices = saved["devices"]
            eyes._screen_size = saved["_screen_size"]
            eyes.time.sleep = saved["sleep"]


def test_issue_440_uat_reliability():
    """#440: expired reader reconnect, cross-app restore & judge order, tool/cleanup separation, and reusable flows."""
    import io
    import json
    import subprocess
    import tempfile
    import types

    with tempfile.TemporaryDirectory() as tmp:
        saved_state = {
            "serial": eyes._STATE.get("serial"),
            "tree": eyes._STATE.get("tree"),
            "eye": eyes._STATE.get("eye"),
            "agent": eyes._STATE.get("agent"),
            "agent_off": eyes._STATE.get("agent_off"),
            "restored_for": eyes._STATE.get("restored_for"),
            "screen_size": eyes._STATE.get("screen_size"),
        }
        attr_names = (
            "_adb", "_run", "_JOURNAL", "_agent", "_agent_call", "_drop_agent_link",
            "_remove_agent_forward", "bound", "devices", "ready", "rebind_auto_paste_if_unbound",
            "clear_log", "logs", "stop_dictation", "inject_audio", "last_take",
            "open_recorder", "_rest_host_mic_off", "_wait_for_owner_listening",
            "_wait_for_the_take_to_finish", "_pcm_from_sentence", "_screen_size",
            "dictate_emulator", "debug_insert", "restore", "time", "subprocess",
        )
        saved_attrs = {name: getattr(eyes, name) for name in attr_names}
        saved_agent_env = os.environ.get("WISPR_AGENT")
        real_time = saved_attrs["time"]

        try:
            os.environ.pop("WISPR_AGENT", None)
            eyes.time = types.SimpleNamespace(
                sleep=lambda _: None,
                monotonic=real_time.monotonic,
                time=real_time.time,
            )

            # ---- 1. Expired agent reader EOF raises OSError/ConnectionResetError, allowing read retry & reconnect ----
            class _MockSocket:
                def __init__(self, raw_reply):
                    self.file = io.BytesIO(raw_reply)
                    self.sock = types.SimpleNamespace(sendall=lambda _data: None, close=lambda: None)
                    self.closed = False

                def call(self, line):
                    return eyes._AgentLink.call(self, line)

                def close(self):
                    self.closed = True

            eof_caught = False
            try:
                _MockSocket(b"").call("dump")
            except ConnectionResetError as err:
                eof_caught = "closed its connection" in str(err)
            except eyes.Blocked:
                eof_caught = False
            check("_AgentLink.call raises ConnectionResetError on EOF instead of Blocked", eof_caught)

            short_caught = False
            try:
                _MockSocket(b"OK 10\nabc").call("dump")
            except ConnectionResetError:
                short_caught = True
            except eyes.Blocked:
                short_caught = False
            check("_AgentLink.call raises ConnectionResetError on short body instead of Blocked", short_caught)

            links = [_MockSocket(b""), _MockSocket(b"OK 12\n<hierarchy/>")]
            eyes._STATE["agent"] = None
            eyes._STATE["agent_off"] = None
            eyes._agent = lambda: links.pop(0)
            eyes._drop_agent_link = lambda: eyes._STATE.update({"agent": None})
            xml = eyes._agent_call("dump")
            check("_agent_call retries READ after expired reader EOF and succeeds on fresh link",
                  xml == "<hierarchy/>" and len(links) == 0, (xml, len(links)))

            action_links = [_MockSocket(b"")]
            eyes._agent = lambda: action_links.pop(0)
            action_refused = False
            try:
                eyes._agent_call("tap 10 20")
            except eyes.Blocked as err:
                action_refused = "while 'tap' was in flight" in str(err) and len(action_links) == 0
            check("_agent_call STILL refuses to retry ACTION on EOF without resending", action_refused)

            ping_links = [_MockSocket(b"OK 4\npong")]
            eyes._STATE["agent"] = None
            eyes._STATE["agent_off"] = "the agent's link dropped twice"
            eyes._agent = lambda: ping_links.pop(0)
            rec = eyes.reconnect_reader()
            check("reconnect_reader clears stale transient agent_off and pings fresh agent",
                  rec == "reader reconnected" and eyes._STATE["agent_off"] is None,
                  (rec, eyes._STATE["agent_off"]))

            os.environ["WISPR_AGENT"] = "off"
            eyes._STATE["agent_off"] = "WISPR_AGENT=off"
            eyes._agent = lambda: None
            rec_off = eyes.reconnect_reader()
            check("reconnect_reader preserves explicit WISPR_AGENT=off",
                  "WISPR_AGENT=off" in rec_off and eyes._STATE["agent_off"] == "WISPR_AGENT=off",
                  rec_off)
            os.environ.pop("WISPR_AGENT", None)

            # ---- 2. Cross-app on_screen() & restore(), drawer reveal(), and judge-before-restore order ----
            eyes._JOURNAL = Path(tmp) / "restore.json"
            eyes._STATE["serial"] = "emulator-5554"
            eyes._STATE["agent_off"] = "WISPR_AGENT=off"
            eyes._agent = lambda: None
            eyes._agent_call = lambda _line: None
            eyes._screen_size = lambda: (1080, 2400)
            eyes.devices = lambda: [("emulator-5554", "sdk_gphone64_arm64")]
            eyes.ready = lambda: "ready"
            eyes.bound = lambda: True
            eyes.rebind_auto_paste_if_unbound = lambda: "already bound"

            ui = {
                "screen": "other",
                "tabs": "History",
                "tab_selected": "Transcription",
                "bubble_on": True,
                "drawer_open": False,
                "drawer_scrolled": False,
                "events": [],
                "editor_text": "hello",
            }

            def render_tree():
                if ui["screen"] == "other":
                    return (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[0,200][1080,500]" package="com.google.android.apps.messaging" '
                        f'class="android.widget.EditText" checkable="false" clickable="true" '
                        f'enabled="true" focused="true" text="{ui["editor_text"]}" />'
                        "</hierarchy>"
                    )
                if ui["drawer_open"]:
                    item = "Open Source Licenses" if ui["drawer_scrolled"] else "What's New"
                    return (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[0,300][700,1900]" package="{eyes.PACKAGE}" '
                        'class="androidx.recyclerview.widget.RecyclerView" scrollable="true" clickable="false" enabled="true" text="">'
                        f'<node bounds="[40,420][660,520]" package="{eyes.PACKAGE}" '
                        f'class="android.widget.TextView" checkable="false" clickable="true" enabled="true" text="{item}" />'
                        "</node></hierarchy>"
                    )
                tab_bar = "".join(
                    f'<node bounds="[{i*250},2100][{i*250+220},2250]" package="{eyes.PACKAGE}" '
                    f'class="android.view.View" checkable="false" '
                    f'clickable="{"false" if tab == ui["tab_selected"] else "true"}" '
                    f'selected="{"true" if tab == ui["tab_selected"] else "false"}" '
                    f'enabled="true" text="{tab}" />'
                    for i, tab in enumerate(eyes.TABS)
                )
                controls = ""
                if ui["tab_selected"] == "Transcription":
                    controls = (
                        f'<node bounds="[40,600][1040,760]" package="{eyes.PACKAGE}" '
                        f'class="android.view.View" checkable="true" '
                        f'checked="{"true" if ui["bubble_on"] else "false"}" clickable="true" enabled="true" text="">'
                        f'<node bounds="[80,640][500,710]" package="{eyes.PACKAGE}" '
                        f'class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="Show bubble" />'
                        "</node>"
                    )
                return (
                    "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                    f'<node bounds="[40,120][140,220]" package="{eyes.PACKAGE}" '
                    'class="android.widget.ImageButton" clickable="true" enabled="true" content-desc="Open settings menu" text="" />'
                    f"{controls}{tab_bar}</hierarchy>"
                )

            def fake_adb_nav(command, timeout=60, check=True):
                if command.startswith("am start -n "):
                    comp = command.split("-n ", 1)[1].split(" ", 1)[0]
                    if eyes.PACKAGE in comp:
                        ui["screen"] = "ours"
                        ui["events"].append("open_settings")
                    return 0, f"Starting: Intent {{ cmp={comp} }}\n"
                if command.startswith("cat "):
                    return 0, render_tree()
                if command.startswith("input tap "):
                    parts = command.split()
                    tx, ty = int(parts[2]), int(parts[3])
                    if ui["screen"] == "ours" and not ui["drawer_open"] and ty >= 2100:
                        for i, tab in enumerate(eyes.TABS):
                            if i * 250 <= tx <= i * 250 + 220:
                                ui["tab_selected"] = tab
                                ui["events"].append(f"tab:{tab}")
                                break
                    elif ui["screen"] == "ours" and not ui["drawer_open"] and ty <= 240:
                        ui["drawer_open"] = True
                        ui["events"].append("drawer_open")
                    elif ui["screen"] == "ours" and not ui["drawer_open"] and 600 <= ty <= 760 and ui["tab_selected"] == "Transcription":
                        ui["bubble_on"] = not ui["bubble_on"]
                        ui["events"].append(f"bubble:{ui['bubble_on']}")
                    elif ui["drawer_open"]:
                        ui["events"].append("drawer_tap")
                    return 0, ""
                if command.startswith("input swipe "):
                    parts = command.split()
                    y1, y2 = int(parts[3]), int(parts[5])
                    if ui["drawer_open"] and y1 > y2:
                        ui["drawer_scrolled"] = True
                    return 0, ""
                if command == "settings get secure enabled_accessibility_services":
                    return 0, eyes.ACCESSIBILITY_SERVICE
                if command == "settings get secure accessibility_enabled":
                    return 0, "1"
                return 0, ""

            eyes._adb = fake_adb_nav
            eyes._run = lambda args, timeout=60: (0, "1\n", "") if args[-1] == "getprop ro.kernel.qemu" else (0, "", "")
            check("on_screen(tab) returns False without Blocked when another app holds foreground",
                  eyes.on_screen("Transcription") is False)
            eyes._owe(("switch", json.dumps({"where": "Transcription", "label": "Show bubble", "was": False}, sort_keys=True)))
            done_restore = eyes.restore()
            check("cross-app restore() navigates back from third-party app and restores switch debt",
                  ui["screen"] == "ours" and ui["tab_selected"] == "Transcription"
                  and ui["bubble_on"] is False and eyes._owed() == [],
                  (done_restore, ui, eyes._owed()))

            ui["drawer_open"] = False
            ui["drawer_scrolled"] = False
            ui["events"].clear()
            eyes._reach("Open Source Licenses")
            check("_reach scrolls drawer via reveal() when drawer item starts below the fold",
                  ui["drawer_scrolled"] and "drawer_tap" in ui["events"], ui)

            # Verify dictate_emulator judges target editor BEFORE cross-app restore switches back into Settings.
            ui["screen"] = "other"
            ui["drawer_open"] = False
            ui["tab_selected"] = "History"
            ui["bubble_on"] = True
            ui["editor_text"] = ""
            ui["events"].clear()
            eyes._owe(("switch", json.dumps({"where": "Transcription", "label": "Show bubble", "was": False}, sort_keys=True)))
            eyes._STATE["agent_off"] = "WISPR_AGENT=off"
            eyes.clear_log = lambda: None
            eyes._rest_host_mic_off = lambda: "mic off"
            eyes._wait_for_owner_listening = lambda: "live"
            eyes._pcm_from_sentence = lambda _s, p: p
            eyes.inject_audio = lambda _p: (ui.update({"editor_text": "hello world"}), "injected")[1]
            eyes.stop_dictation = lambda: None
            eyes._wait_for_the_take_to_finish = lambda seconds=40: "Auto-insert"
            eyes.last_take = lambda: {
                "unknown": None,
                "ended_by": "STOP",
                "transcribed_chars": 11,
                "insertions": 1,
                "insertion": {
                    "api": "COMMIT",
                    "route": "COMMIT",
                    "written": "true",
                    "evidence": "TEXT_CHANGED",
                    "outcome": "VERIFIED",
                    "attempts": "1",
                    "target": "com.google.android.apps.messaging",
                },
            }
            from contextlib import contextmanager
            @contextmanager
            def _fake_recorder(verify=False):
                yield {"where": (0, 0), "size": (10, 10)}
            eyes.open_recorder = _fake_recorder
            real_cat_wrap = eyes._adb
            def _adb_recording_read_order(command, timeout=60, check=True):
                if command.startswith("cat ") and ui["screen"] == "other":
                    ui["events"].append("read_target_editor")
                return real_cat_wrap(command, timeout=timeout, check=check)
            eyes._adb = _adb_recording_read_order
            os.environ["WISPR_AGENT"] = "off"
            dict_report = eyes.dictate_emulator(
                "hello world",
                target_package="com.google.android.apps.messaging",
                expected_final="hello world",
                restore_before=False,
            )
            os.environ.pop("WISPR_AGENT", None)
            read_idx = ui["events"].index("read_target_editor") if "read_target_editor" in ui["events"] else -1
            nav_idx = ui["events"].index("open_settings") if "open_settings" in ui["events"] else -1
            check("dictate_emulator judges target editor BEFORE cross-app restore navigates back to EnviousWispr",
                  any(l.startswith("VERIFIED: the editor's whole text now equals") for l in dict_report)
                  and 0 <= read_idx < nav_idx and eyes._owed() == [],
                  (dict_report, ui["events"], eyes._owed()))

            # ---- 3. Separate TOOL_ERROR / CLEANUP_ERROR and prevent false-pass exit 0 ----
            ui["screen"] = "other"
            eyes._owe(("switch", json.dumps({"where": "Transcription", "label": "Show bubble", "was": False}, sort_keys=True)))
            eyes.restore = lambda keep_frozen_threads=False: (_ for _ in ()).throw(eyes.Blocked("stuck switch"))
            cleanup_err_report = eyes.dictate_emulator(
                "hello world",
                target_package="com.google.android.apps.messaging",
                expected_final="hello world",
                restore_before=False,
            )
            check("CLEANUP_ERROR preserves app VERIFIED verdict and causes red exit status 1",
                  any(l.startswith("VERIFIED: the editor's whole text now equals") for l in cleanup_err_report)
                  and any(l.startswith("CLEANUP_ERROR:") for l in cleanup_err_report)
                  and eyes._print_report("dictate-emu", cleanup_err_report, verbose=False) == 1,
                  cleanup_err_report)

            eyes.restore = lambda keep_frozen_threads=False: ["mic back"]
            eyes.inject_audio = lambda _p: (_ for _ in ()).throw(eyes.Blocked("grpc down"))
            tool_err_report = eyes.dictate_emulator(
                "hello world",
                target_package="com.google.android.apps.messaging",
                expected_final="hello world",
                restore_before=False,
            )
            check("TOOL_ERROR marks partial run red and still runs cleanup in finally",
                  any(l.startswith("TOOL_ERROR: grpc down") for l in tool_err_report)
                  and any(l == "NOTE: restored mic back" for l in tool_err_report)
                  and eyes._print_report("dictate-emu", tool_err_report, verbose=False) == 1,
                  tool_err_report)

            # run_device_test missing INSTRUMENTATION_CODE or non-zero exit downgrades partial VERIFIED
            class _FakeProc:
                def __init__(self, stdout_lines, returncode=0):
                    self.stdout = io.StringIO("\n".join(stdout_lines) + "\n")
                    self.returncode = returncode
                def wait(self, timeout=30):
                    return self.returncode
                def kill(self):
                    pass

            eyes.device = lambda: "emulator-5554"
            eyes._adb = lambda command, timeout=60, check=True: (
                (0, "package:/data/app/com.envi.wispr.test.apk") if command.startswith("pm path ") else (0, "")
            )
            eyes._run = lambda args, timeout=60: (0, "1", "")
            eyes.subprocess = types.SimpleNamespace(
                Popen=lambda *a, **kw: _FakeProc([
                    "INSTRUMENTATION_STATUS: class=com.envi.wispr.FakeTest",
                    "INSTRUMENTATION_STATUS: test=passesBeforeCrash",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                ], returncode=139),
                PIPE=subprocess.PIPE,
                STDOUT=subprocess.STDOUT,
                TimeoutExpired=subprocess.TimeoutExpired,
            )
            dev_report = eyes.run_device_test("com.envi.wispr.FakeTest#passesBeforeCrash", "hello")
            check("run_device_test downgrades prior VERIFIED when instrumentation crashes without final code",
                  not any(l.startswith("VERIFIED:") for l in dev_report)
                  and any(l.startswith("UNKNOWN (not a pass):") for l in dev_report)
                  and any("without a final INSTRUMENTATION_CODE" in l for l in dev_report)
                  and eyes._print_report("devtest", dev_report, verbose=False) == 1,
                  dev_report)

            # Final INSTRUMENTATION_CODE != -1 (e.g., 0) also downgrades prior VERIFIED lines (Codex r1 finding 1)
            eyes.subprocess = types.SimpleNamespace(
                Popen=lambda *a, **kw: _FakeProc([
                    "INSTRUMENTATION_STATUS: class=com.envi.wispr.FakeTest",
                    "INSTRUMENTATION_STATUS: test=passesBeforeAbnormalEnd",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_RESULT: shortMsg=Process crashed.",
                    "INSTRUMENTATION_CODE: 0",
                ], returncode=0),
                PIPE=subprocess.PIPE,
                STDOUT=subprocess.STDOUT,
                TimeoutExpired=subprocess.TimeoutExpired,
            )
            dev_abnormal = eyes.run_device_test("com.envi.wispr.FakeTest#passesBeforeAbnormalEnd", "hello")
            check("run_device_test downgrades prior VERIFIED when final INSTRUMENTATION_CODE is not -1",
                  not any(l.startswith("VERIFIED:") for l in dev_abnormal)
                  and any(l.startswith("UNKNOWN (not a pass):") for l in dev_abnormal)
                  and any("ended with code 0" in l for l in dev_abnormal)
                  and eyes._print_report("devtest", dev_abnormal, verbose=False) == 1,
                  dev_abnormal)

            # Restore helpers for reusable workflow checks
            eyes.restore = lambda keep_frozen_threads=False: []
            eyes.dictate_emulator = saved_attrs["dictate_emulator"]
            eyes.debug_insert = saved_attrs["debug_insert"]
            eyes.subprocess = saved_attrs["subprocess"]

            # ---- 4a. check_downloads non-destructive state transitions ----
            dl = {"btn": "Pause", "tapped": []}

            def render_dl():
                extra = f'<node bounds="[700,800][980,900]" package="{eyes.PACKAGE}" class="android.widget.Button" clickable="true" enabled="true" text="Remove" />'
                btn = (
                    f'<node bounds="[100,800][400,900]" package="{eyes.PACKAGE}" class="android.widget.Button" '
                    f'clickable="true" enabled="true" text="{dl["btn"]}" />'
                    if dl["btn"] else ""
                )
                tab_bar = "".join(
                    f'<node bounds="[{i*250},2100][{i*250+220},2250]" package="{eyes.PACKAGE}" '
                    f'class="android.view.View" checkable="false" clickable="{"false" if tab == "Transcription" else "true"}" '
                    f'selected="{"true" if tab == "Transcription" else "false"}" enabled="true" text="{tab}" />'
                    for i, tab in enumerate(eyes.TABS)
                )
                return (
                    f"<?xml version='1.0'?><hierarchy rotation=\"0\">"
                    f'<node bounds="[40,120][140,220]" package="{eyes.PACKAGE}" '
                    'class="android.widget.ImageButton" clickable="true" enabled="true" content-desc="Open settings menu" text="" />'
                    f"{btn}{extra}{tab_bar}</hierarchy>"
                )

            def fake_adb_dl(command, timeout=60, check=True):
                if command.startswith("cat "):
                    return 0, render_dl()
                if command.startswith("am start "):
                    return 0, "Starting: Intent {}"
                if command.startswith("input tap "):
                    tx, ty = int(command.split()[2]), int(command.split()[3])
                    dl["tapped"].append((tx, ty))
                    if 100 <= tx <= 400 and 800 <= ty <= 900:
                        dl["btn"] = {"Pause": "Resume", "Resume": "Pause", "Retry": "Pause"}.get(dl["btn"], dl["btn"])
                    return 0, ""
                return 0, ""

            eyes._adb = fake_adb_dl
            dl_pause = eyes.check_downloads(screen="Transcription", wait_s=1.0)
            check("check_downloads exercises Pause -> Resume -> Pause without touching Remove",
                  any("Pause transitioned active download to Resume" in l for l in dl_pause)
                  and any("Resume transitioned paused download to Pause" in l for l in dl_pause)
                  and not any(x >= 700 for x, _ in dl["tapped"]),
                  (dl_pause, dl["tapped"]))

            dl["btn"], dl["tapped"] = "Retry", []
            dl_retry = eyes.check_downloads(screen="Transcription", wait_s=1.0)
            check("check_downloads exercises Retry -> Pause transition cleanly",
                  any("Retry transitioned failed download to Pause" in l for l in dl_retry),
                  dl_retry)

            dl["btn"], dl["tapped"] = None, []
            dl_ready = eyes.check_downloads(screen="Transcription", wait_s=1.0)
            check("check_downloads refuses Remove/Uninstall when model already downloaded",
                  dl_ready[-1].startswith("NOT RUN:") and dl["tapped"] == [],
                  (dl_ready, dl["tapped"]))

            # Onboarding downloads labels ("Pause download" / "Resume download") work when screen=None
            onb_dl = {"btn": "Pause download"}
            def fake_adb_onb_dl(command, timeout=60, check=True):
                if command.startswith("cat "):
                    return 0, (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[100,800][600,920]" package="{eyes.PACKAGE}" '
                        f'class="android.widget.Button" clickable="true" enabled="true" text="{onb_dl["btn"]}" />'
                        "</hierarchy>"
                    )
                if command.startswith("input tap "):
                    onb_dl["btn"] = "Resume download" if onb_dl["btn"] == "Pause download" else "Pause download"
                return 0, ""
            eyes._adb = fake_adb_onb_dl
            onb_rep = eyes.check_downloads(wait_s=1.0)
            check("check_downloads handles onboarding Pause download -> Resume download when on downloads step",
                  any("Pause download transitioned active download to Resume download" in l for l in onb_rep)
                  and any("Resume download transitioned paused download to Pause download" in l for l in onb_rep),
                  onb_rep)

            # Codex r1 finding 3: stage-2 onboarding prompt ("Speech recognition is ready. Finishing AI polish.") + Retry download
            onb2 = {"btn": "Retry download"}
            def fake_adb_onb2(command, timeout=60, check=True):
                if command.startswith("cat "):
                    return 0, (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[80,300][980,400]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="Speech recognition is ready. Finishing AI polish." />'
                        f'<node bounds="[100,800][600,920]" package="{eyes.PACKAGE}" class="android.widget.Button" clickable="true" enabled="true" text="{onb2["btn"]}" />'
                        "</hierarchy>"
                    )
                if command.startswith("input tap "):
                    onb2["btn"] = "Pause download"
                return 0, ""
            eyes._adb = fake_adb_onb2
            onb2_rep = eyes.check_downloads(wait_s=1.0)
            check("check_downloads recognizes onboarding stage-2 message with Retry download",
                  any("inspecting downloads on Onboarding downloads" in l for l in onb2_rep)
                  and any("Retry download transitioned failed download to Pause download" in l for l in onb2_rep),
                  onb2_rep)

            # Codex r1 finding 2: Card 2 already "Downloaded" / "Remove" must NOT let stuck Card 1 ("Pause") pass!
            def fake_adb_two_cards(command, timeout=60, check=True):
                if command.startswith("cat "):
                    return 0, (
                        f"<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[40,120][140,220]" package="{eyes.PACKAGE}" class="android.widget.ImageButton" clickable="true" enabled="true" content-desc="Open settings menu" text="" />'
                        f'<node bounds="[40,400][1040,760]" package="{eyes.PACKAGE}" class="android.view.View" clickable="false" enabled="true" text="">'
                        f'<node bounds="[100,600][400,700]" package="{eyes.PACKAGE}" class="android.widget.Button" clickable="true" enabled="true" text="Pause" />'
                        f"</node>"
                        f'<node bounds="[40,820][1040,1180]" package="{eyes.PACKAGE}" class="android.view.View" clickable="false" enabled="true" text="">'
                        f'<node bounds="[100,900][400,960]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="Downloaded" />'
                        f'<node bounds="[100,1000][400,1100]" package="{eyes.PACKAGE}" class="android.widget.Button" clickable="true" enabled="true" text="Remove" />'
                        f"</node>"
                        + "".join(
                            f'<node bounds="[{i*250},2100][{i*250+220},2250]" package="{eyes.PACKAGE}" '
                            f'class="android.view.View" checkable="false" clickable="{"false" if tab == "Transcription" else "true"}" '
                            f'selected="{"true" if tab == "Transcription" else "false"}" enabled="true" text="{tab}" />'
                            for i, tab in enumerate(eyes.TABS)
                        )
                        + "</hierarchy>"
                    )
                if command.startswith("am start "):
                    return 0, "Starting: Intent {}"
                return 0, ""
            eyes._adb = fake_adb_two_cards
            mono_clock = {"t": 0.0}
            def _advancing_monotonic():
                mono_clock["t"] += 0.3
                return mono_clock["t"]
            eyes.time.monotonic = _advancing_monotonic
            stuck_two_cards = eyes.check_downloads(screen="Transcription", wait_s=0.5)
            eyes.time.monotonic = real_time.monotonic
            check("check_downloads binds reads to clicked model card so second card's Downloaded/Remove never masks stuck Pause",
                  any(l.startswith("ISSUE:") and "Pause did not transition" in l for l in stuck_two_cards)
                  and not any("NOTE: download reached" in l for l in stuck_two_cards),
                  stuck_two_cards)

            # ---- 4b. check_practice verifies Nice, that worked! and respects finish=False vs finish=True ----
            practice = {"landed": False, "finish_enabled": False, "completed": False, "taps": []}

            def render_practice():
                if practice["completed"]:
                    return f"<?xml version='1.0'?><hierarchy rotation=\"0\"><node bounds=\"[0,200][800,300]\" package=\"{eyes.PACKAGE}\" class=\"android.widget.TextView\" clickable=\"false\" enabled=\"true\" text=\"History\" /></hierarchy>"
                banner = "Nice, that worked!" if practice["landed"] else "Your words will appear here."
                en = "true" if practice["finish_enabled"] else "false"
                return (
                    "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                    f'<node bounds="[80,400][900,500]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="{banner}" />'
                    f'<node bounds="[70,890][910,1050]" package="{eyes.PACKAGE}" class="android.view.View" clickable="true" enabled="{en}" text="">'
                    f'<node bounds="[80,900][900,1040]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="Finish setup" /></node>'
                    "</hierarchy>"
                )

            def fake_adb_practice(command, timeout=60, check=True):
                if command.startswith("cat "):
                    return 0, render_practice()
                if command.startswith("input tap "):
                    tx, ty = int(command.split()[2]), int(command.split()[3])
                    practice["taps"].append((tx, ty))
                    if 80 <= tx <= 900 and 900 <= ty <= 1040 and practice["finish_enabled"]:
                        practice["completed"] = True
                    return 0, ""
                return 0, ""

            def fake_debug_insert(sentence, target_package=None, expected_final=None):
                practice["landed"] = True
                practice["finish_enabled"] = True
                return ["VERIFIED: inserted into practice box"]

            eyes._adb = fake_adb_practice
            eyes.debug_insert = fake_debug_insert
            prac_keep = eyes.check_practice("hello world", expected_final="hello world", finish=False, use_debug_insert=True, wait_s=0.5)
            check("check_practice verifies 'Nice, that worked!' and enabled 'Finish setup' while respecting finish=False",
                  any("displayed 'Nice, that worked!'" in l for l in prac_keep)
                  and any("'Finish setup' became enabled" in l for l in prac_keep)
                  and practice["completed"] is False and practice["taps"] == [],
                  (prac_keep, practice))

            practice["landed"], practice["finish_enabled"] = False, False
            prac_done = eyes.check_practice("hello world", expected_final="hello world", finish=True, use_debug_insert=True, wait_s=0.5)
            check("check_practice taps 'Finish setup' when finish=True and confirms completion",
                  any("'Finish setup' completed onboarding" in l for l in prac_done) and practice["completed"] is True,
                  (prac_done, practice))

            # ---- 4c. check_clipboard configures Clipboard switches, keeps target open until read, then restores ----
            clip_state = {
                "fg": "ours",
                "page": "History",
                "drawer": False,
                "auto_copy": False,
                "restore_clip": True,
                "probe": f"Clipboard: {eyes.CLIPBOARD_SENTINEL_TEXT}",
                "field": "",
                "observed_at_insert": None,
                "debt": [],
            }

            def render_clip():
                if clip_state["fg"] == "target":
                    return (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[40,120][1040,900]" package="{eyes.TEST_PACKAGE}" '
                        f'class="android.widget.EditText" checkable="false" clickable="true" enabled="true" focused="true" text="{clip_state["field"]}" />'
                        f'<node bounds="[40,940][1040,1040]" package="{eyes.TEST_PACKAGE}" '
                        f'class="android.widget.TextView" checkable="false" clickable="false" enabled="true" text="{clip_state["probe"]}" />'
                        "</hierarchy>"
                    )
                if clip_state["drawer"]:
                    return (
                        "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                        f'<node bounds="[40,500][600,600]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="true" enabled="true" text="Clipboard" />'
                        "</hierarchy>"
                    )
                return (
                    "<?xml version='1.0'?><hierarchy rotation=\"0\">"
                    f'<node bounds="[40,120][140,220]" package="{eyes.PACKAGE}" class="android.widget.ImageButton" clickable="true" enabled="true" content-desc="Open settings menu" text="" />'
                    f'<node bounds="[160,120][260,220]" package="{eyes.PACKAGE}" class="android.widget.ImageButton" clickable="true" enabled="true" content-desc="Back" text="" />'
                    f'<node bounds="[300,140][600,200]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="{clip_state["page"]}" />'
                    f'<node bounds="[40,500][1040,650]" package="{eyes.PACKAGE}" class="android.view.View" checkable="true" checked="{"true" if clip_state["auto_copy"] else "false"}" clickable="true" enabled="true" text="">'
                    f'<node bounds="[80,540][600,610]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="Auto-copy to clipboard" /></node>'
                    f'<node bounds="[40,700][1040,850]" package="{eyes.PACKAGE}" class="android.view.View" checkable="true" checked="{"true" if clip_state["restore_clip"] else "false"}" clickable="true" enabled="true" text="">'
                    f'<node bounds="[80,740][650,810]" package="{eyes.PACKAGE}" class="android.widget.TextView" clickable="false" enabled="true" text="Restore clipboard after paste" /></node>'
                    "</hierarchy>"
                )

            def fake_adb_clip(command, timeout=60, check=True):
                if command.startswith("pm path "):
                    return 0, "package:/data/app/com.envi.wispr.test.apk"
                if command.startswith("am start "):
                    if eyes.CLIPBOARD_TARGET_ACTIVITY in command:
                        clip_state["fg"] = "target"
                    elif eyes.SETTINGS_ACTIVITY in command:
                        clip_state["fg"] = "ours"
                    return 0, "Starting: Intent {}"
                if command.startswith("cat "):
                    return 0, render_clip()
                if command.startswith("input tap "):
                    tx, ty = int(command.split()[2]), int(command.split()[3])
                    if clip_state["fg"] == "ours":
                        if ty <= 240 and tx <= 150:
                            clip_state["drawer"] = True
                        elif clip_state["drawer"] and 500 <= ty <= 600:
                            clip_state["drawer"] = False
                            clip_state["page"] = "Clipboard"
                        elif 500 <= ty <= 650:
                            clip_state["auto_copy"] = not clip_state["auto_copy"]
                        elif 700 <= ty <= 850:
                            clip_state["restore_clip"] = not clip_state["restore_clip"]
                    return 0, ""
                if command == "input keyevent 4" and clip_state["fg"] == "target":
                    clip_state["fg"] = "ours"
                    return 0, ""
                return 0, ""

            def fake_clip_debug_insert(sentence, target_package=None, expected_final=None):
                clip_state["observed_at_insert"] = clip_state["fg"]
                clip_state["field"] = expected_final
                if clip_state["auto_copy"]:
                    clip_state["probe"] = f"Clipboard: {expected_final}"
                elif clip_state["restore_clip"]:
                    clip_state["probe"] = f"Clipboard: {eyes.CLIPBOARD_SENTINEL_TEXT}"
                return ["VERIFIED: inserted into clipboard target"]

            def fake_clip_restore(keep_frozen_threads=False):
                # When Auto-copy was toggled on Clipboard, cross-app restore runs back after target check.
                restored = []
                if clip_state["auto_copy"]:
                    assert clip_state["page"] == "Clipboard"
                    clip_state["fg"] = "ours"
                    clip_state["auto_copy"] = False
                    restored.append("Auto-copy back to false")
                return restored or ["nothing was changed"]

            eyes._adb = fake_adb_clip
            eyes.debug_insert = fake_clip_debug_insert
            eyes.restore = fake_clip_restore

            clip_sent = eyes.check_clipboard(
                "hello world",
                expected_final="hello world",
                auto_copy=False,
                restore_clipboard=True,
                use_debug_insert=True,
                wait_s=0.5,
            )
            check("check_clipboard verifies sentinel preserved and stays green",
                  any("clipboard sentinel restored" in l for l in clip_sent)
                  and clip_state["observed_at_insert"] == "target"
                  and eyes._print_report("clipboard", clip_sent, verbose=False) == 0,
                  clip_sent)

            clip_refused = eyes.check_clipboard(
                "hello world",
                expected_final="hello world",
                auto_copy=True,
                restore_clipboard=False,
                use_debug_insert=True,
            )
            check("check_clipboard refuses auto_copy=True with use_debug_insert=True",
                  clip_refused[0].startswith("BLOCKED:") and "Auto-copy" in clip_refused[0],
                  clip_refused)

            def fake_clip_dictate(sentence, target_package=None, expected_final=None,
                                  restore_before=True, restore_after=True):
                clip_state["observed_at_insert"] = clip_state["fg"]
                clip_state["field"] = expected_final
                clip_state["probe"] = f"Clipboard: {expected_final}"
                return ["VERIFIED: dictated into clipboard target"]

            eyes.dictate_emulator = fake_clip_dictate
            clip_state["probe"] = f"Clipboard: {eyes.CLIPBOARD_SENTINEL_TEXT}"
            clip_auto = eyes.check_clipboard(
                "hello world",
                expected_final="hello world",
                auto_copy=True,
                restore_clipboard=False,
                use_debug_insert=False,
                wait_s=0.5,
            )
            check("check_clipboard verifies auto-copy updates probe via voice take and restores Auto-copy switch",
                  any("clipboard holds auto-copied text 'hello world'" in l for l in clip_auto)
                  and clip_state["auto_copy"] is False,
                  (clip_auto, clip_state))

            # Codex r1 finding 4: CLI argument validation rejects unknown flags and extra args
            check("CLI practice rejects typo flag --finsh instead of treating it as positional expected_final",
                  eyes._main(["practice", "hello", "--finsh", "hello"]) == 2)
            check("CLI practice rejects extra positional argument",
                  eyes._main(["practice", "hello", "world", "extra"]) == 2)
            check("CLI clipboard rejects unknown flag",
                  eyes._main(["clipboard", "hello", "world", "--bad-flag"]) == 2)
            check("CLI downloads rejects unknown flag",
                  eyes._main(["downloads", "--bad-flag"]) == 2)

            # launch_emulator defaults & GPU flag handling
            check("DEFAULT_AVD and PLAY_AVD point to EnviousWispr_Android_17",
                  eyes.DEFAULT_AVD == "EnviousWispr_Android_17" and eyes.PLAY_AVD == "EnviousWispr_Android_17")
            check("EMULATOR_GPU defaults to host", eyes.EMULATOR_GPU == "host")

            launched_cmds = []
            saved_launch_attrs = {
                "devices": eyes.devices,
                "_run": eyes._run,
                "_grpc": eyes._grpc,
                "device": eyes.device,
                "_rest_host_mic_off": eyes._rest_host_mic_off,
                "Popen": eyes.subprocess.Popen,
                "access": eyes.os.access,
                "sleep": eyes.time.sleep,
            }
            saved_gpu_env = os.environ.get("EW_EMULATOR_GPU")
            try:
                boot_polls = {"n": 0}
                def fake_launch_devices():
                    return [] if boot_polls["n"] == 0 else [(eyes.EMULATOR_SERIAL, "device")]
                def fake_launch_run(cmd, timeout=60):
                    if cmd[:4] == [eyes.ADB, "-s", eyes.EMULATOR_SERIAL, "shell"] and "sys.boot_completed" in cmd[4]:
                        boot_polls["n"] += 1
                        return 0, "1\n", ""
                    return 0, "", ""
                class DummyProc:
                    pid = 99999
                def fake_popen(cmd, **kwargs):
                    launched_cmds.append(cmd)
                    return DummyProc()

                eyes.devices = fake_launch_devices
                eyes._run = fake_launch_run
                eyes._grpc = lambda method, payload=None, stdin_path=None, timeout=120: {"version": "37.3.10.0"}
                eyes.device = lambda s=None: eyes.EMULATOR_SERIAL
                eyes._rest_host_mic_off = lambda: "host microphone already off"
                eyes.subprocess.Popen = fake_popen
                eyes.os.access = lambda p, m: True
                eyes.time.sleep = lambda s: None

                os.environ.pop("EW_EMULATOR_GPU", None)
                boot_polls["n"] = 0
                out_default = eyes.launch_emulator()
                check("launch_emulator uses -gpu host, -no-boot-anim, -allow-host-audio, -grpc 8554 by default",
                      len(launched_cmds) == 1 and launched_cmds[-1] == [
                          eyes.EMULATOR_BIN, "-avd", "EnviousWispr_Android_17",
                          "-gpu", "host", "-no-boot-anim", "-allow-host-audio", "-grpc", "8554",
                      ] and "(host)" in out_default,
                      (launched_cmds, out_default))

                os.environ["EW_EMULATOR_GPU"] = "swiftshader_indirect"
                boot_polls["n"] = 0
                eyes.launch_emulator(avd="EnviousWispr_Android_16")
                check("launch_emulator honors EW_EMULATOR_GPU env override",
                      len(launched_cmds) == 2 and launched_cmds[-1] == [
                          eyes.EMULATOR_BIN, "-avd", "EnviousWispr_Android_16",
                          "-gpu", "swiftshader_indirect", "-no-boot-anim", "-allow-host-audio", "-grpc", "8554",
                      ],
                      launched_cmds)

                boot_polls["n"] = 0
                eyes.launch_emulator(avd="EnviousWispr_Android_33", gpu="auto")
                check("launch_emulator explicit gpu= parameter overrides EW_EMULATOR_GPU",
                      len(launched_cmds) == 3 and launched_cmds[-1] == [
                          eyes.EMULATOR_BIN, "-avd", "EnviousWispr_Android_33",
                          "-gpu", "auto", "-no-boot-anim", "-allow-host-audio", "-grpc", "8554",
                      ],
                      launched_cmds)

                os.environ["EW_EMULATOR_GPU"] = "   "
                try:
                    boot_polls["n"] = 0
                    eyes.launch_emulator(avd="EnviousWispr_Android_17")
                    check("launch_emulator rejects blank EW_EMULATOR_GPU", False, "it returned")
                except eyes.Blocked as refusal:
                    check("launch_emulator rejects blank EW_EMULATOR_GPU", "gpu mode" in str(refusal))

                # R3 finding: blank GPU on restart=True must refuse BEFORE killing the running emulator
                kill_calls = []
                saved_owed = eyes._owed
                try:
                    eyes.devices = lambda: [(eyes.EMULATOR_SERIAL, "device")]
                    eyes._owed = lambda s: []
                    def track_kill_run(cmd, timeout=60):
                        kill_calls.append(cmd)
                        return 0, "", ""
                    eyes._run = track_kill_run
                    eyes.launch_emulator(avd="EnviousWispr_Android_17", restart=True)
                    check("launch_emulator restart=True with blank GPU refuses before emu kill", False, "it returned")
                except eyes.Blocked as refusal:
                    check("launch_emulator restart=True with blank GPU refuses before emu kill",
                          "gpu mode" in str(refusal) and not kill_calls, (refusal, kill_calls))
                finally:
                    eyes._owed = saved_owed
            finally:
                if saved_gpu_env is None:
                    os.environ.pop("EW_EMULATOR_GPU", None)
                else:
                    os.environ["EW_EMULATOR_GPU"] = saved_gpu_env
                eyes.devices = saved_launch_attrs["devices"]
                eyes._run = saved_launch_attrs["_run"]
                eyes._grpc = saved_launch_attrs["_grpc"]
                eyes.device = saved_launch_attrs["device"]
                eyes._rest_host_mic_off = saved_launch_attrs["_rest_host_mic_off"]
                eyes.subprocess.Popen = saved_launch_attrs["Popen"]
                eyes.os.access = saved_launch_attrs["access"]
                eyes.time.sleep = saved_launch_attrs["sleep"]
        finally:
            if saved_agent_env is None:
                os.environ.pop("WISPR_AGENT", None)
            else:
                os.environ["WISPR_AGENT"] = saved_agent_env
            for name, val in saved_attrs.items():
                setattr(eyes, name, val)
            eyes._STATE.update(saved_state)


if __name__ == "__main__":
    sys.exit(main())
