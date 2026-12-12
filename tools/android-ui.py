#!/usr/bin/env python3
"""Reads what `tools/device-test.sh --ui` takes from the Android phone: `uiautomator dump` files and dumpsys output.

  tools/android-ui.py find <ui.xml> [--pkg P] SPEC...      centre "x y" of the first node matching a SPEC (exit 1: none)
  tools/android-ui.py missing <ui.xml> [--pkg P] NAME=SPEC[,SPEC]...   the NAMEs with no matching node (exit 1 if any)
  tools/android-ui.py count <ui.xml> [--pkg P] SPEC...     how many nodes match
  tools/android-ui.py rows <ui.xml>                        recent-call rows on the dial pad (clickable rows: a count only)
  tools/android-ui.py duration <ui.xml>                    seconds of the call screen's running duration (exit 1: none)
  tools/android-ui.py sig <ui.xml>                         short hash of the app's texts, durations left out
  tools/android-ui.py telecom <dumpsys-telecom.txt>        "calls=N test=M": Telecom's mCalls, and how many are the test line's
  tools/android-ui.py active <dumpsys-telecom.txt>         the ids of mCalls' ACTIVE calls (exit 1 when none)
  tools/android-ui.py mute <before.txt> <after.txt>        Telecom's microphone mute after a tap: "on|off|unknown <source>"
  tools/android-ui.py notif <dumpsys-notification.txt>     Tether's call notification (id 20): present | absent | unknown
  tools/android-ui.py screen <dumpsys-power.txt> <dumpsys-window.txt>   "awake|asleep|unknown locked|unlocked|unknown"
  tools/android-ui.py selftest                             the parsers against hand-written samples (tools/test-all.sh)

SPEC: str:<name> (any translation of the app string <name> in android/app/src/main/res/values*/strings.xml, whole text
or content description, case ignored), sub:<name> (contains one), fmt:<name> (a format string such as "Call · %1$s"),
text:<literal>, dur (a running call duration "· 0:05"). Labels are matched in every language the app has, so a Persian
or Turkish phone passes too. Nothing read from the screen is printed: only coordinates, names of checks and counts.
Standard library only.
"""
import hashlib, os, re, shutil, sys, tempfile
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "android", "app", "src", "main", "res")
APP = "app.tether.android"
CALL_NOTIFICATION_ID = "20"   # CallUi.NOTIF_CALL in android/app/.../telecom/Calls.kt
TEST_LINE = ("tether-test", "TestConnectionService")   # TestConnectionService.ID and its class

_strings = None


def strings(res=RES):
    """name -> every translation of it (values, values-fa, values-tr, ...)."""
    global _strings
    if _strings is not None and res == RES:
        return _strings
    out = {}
    for d in sorted(os.listdir(res)) if os.path.isdir(res) else []:
        f = os.path.join(res, d, "strings.xml")
        if not (d.startswith("values") and os.path.isfile(f)):
            continue
        for e in ET.parse(f).getroot().iter("string"):
            v = "".join(e.itertext()).strip()
            if len(v) >= 2 and v[0] == v[-1] == '"':
                v = v[1:-1]
            v = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m.group(1), 16)), v)
            v = v.replace("\\n", "\n").replace("\\'", "'").replace('\\"', '"').replace("\\@", "@").replace("\\?", "?")
            out.setdefault(e.get("name"), []).append(v)
    if res == RES:
        _strings = out
    return out


def fmt_regex(f):
    parts, pos = [], 0
    for m in re.finditer(r"%(\d+\$)?([sd])", f):
        parts.append(re.escape(f[pos:m.start()]))
        parts.append(r".+" if m.group(2) == "s" else r"\d+")
        pos = m.end()
    parts.append(re.escape(f[pos:]))
    return re.compile("".join(parts), re.S)


DURATION = re.compile(r"·\s*(\d{1,2}(?::\d{2}){1,2})")


def nodes(path):
    """Every node of a uiautomator dump: dicts with text, desc, pkg, cls, clickable, centre."""
    try:
        root = ET.parse(path).getroot()
    except (ET.ParseError, OSError):
        return []
    out = []
    for n in root.iter("node"):
        m = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        out.append({"text": n.get("text", ""), "desc": n.get("content-desc", ""), "pkg": n.get("package", ""),
                    "cls": n.get("class", ""), "clickable": n.get("clickable") == "true",
                    "enabled": n.get("enabled", "true") == "true", "centre": ((x1 + x2) // 2, (y1 + y2) // 2),
                    "area": max(0, x2 - x1) * max(0, y2 - y1)})
    return out


def matcher(spec):
    kind, _, arg = spec.partition(":")
    norm = lambda s: s.strip().casefold()
    if kind == "str":
        labels = {norm(v) for v in strings().get(arg, [])}
        if not labels:
            raise SystemExit(f"android-ui: no string named {arg}")
        return lambda n: norm(n["text"]) in labels or norm(n["desc"]) in labels
    if kind == "sub":
        labels = [norm(v) for v in strings().get(arg, [])]
        if not labels:
            raise SystemExit(f"android-ui: no string named {arg}")
        return lambda n: any(l in norm(n["text"]) or l in norm(n["desc"]) for l in labels)
    if kind == "fmt":
        rx = [fmt_regex(v.strip()) for v in strings().get(arg, [])]
        if not rx:
            raise SystemExit(f"android-ui: no string named {arg}")
        return lambda n: any(r.fullmatch(n["text"].strip()) or r.fullmatch(n["desc"].strip()) for r in rx)
    if kind == "text":
        return lambda n: norm(n["text"]) == norm(arg) or norm(n["desc"]) == norm(arg)
    if kind == "dur":
        return lambda n: n["pkg"] == APP and DURATION.search(n["text"]) is not None
    raise SystemExit(f"android-ui: unknown SPEC {spec}")


def matching(path, specs, pkgs):
    ms = [matcher(s) for s in specs]
    return [n for n in nodes(path) if (not pkgs or n["pkg"] in pkgs) and any(m(n) for m in ms)]


def find(path, specs, pkgs):
    found = matching(path, specs, pkgs)
    # A button over a label inside it: the clickable one, else the smallest (the label itself).
    found.sort(key=lambda n: (not n["clickable"], n["area"]))
    return found[0]["centre"] if found else None


def missing(path, wanted, pkgs):
    return [name for name, specs in wanted if not matching(path, specs, pkgs)]


def rows(path):
    return sum(1 for n in nodes(path) if n["pkg"] == APP and n["clickable"] and n["cls"] == "android.widget.LinearLayout")


def duration(path):
    for n in nodes(path):
        m = n["pkg"] == APP and DURATION.search(n["text"])
        if m:
            secs = 0
            for p in m.group(1).split(":"):
                secs = secs * 60 + int(p)   # int() reads Persian and Arabic digits too
            return secs
    return None


def sig(path):
    texts = sorted(DURATION.sub("·", n["text"]) for n in nodes(path) if n["pkg"] == APP and n["text"])
    return hashlib.sha1("\n".join(texts).encode()).hexdigest()[:12]


def block_after(lines, header):
    """Lines indented below the first line that starts with `header` (stripped), up to the next one at its level."""
    for i, l in enumerate(lines):
        if l.strip().startswith(header):
            ind = len(l) - len(l.lstrip())
            out = []
            for m in lines[i + 1:]:
                if m.strip() and len(m) - len(m.lstrip()) <= ind:
                    break
                if m.strip():
                    out.append(m)
            return out
    return None


def telecom(text):
    """(calls, test-line calls) in CallsManager's mCalls; calls None when the dump has no mCalls."""
    block = block_after(text.splitlines(), "mCalls:")
    if block is None:
        return None, 0
    calls = [l for l in block if re.search(r"\bTC@\d+|\[Call\b", l)]
    return len(calls), sum(1 for l in calls if any(t in l for t in TEST_LINE))


CALL_STATE = re.compile(r"\[(?:Call id=)?(TC@\d+), (?:state=)?([A-Z_]+)")


def active(text):
    """The ids (TC@n) of the calls in CallsManager's mCalls that are ACTIVE: after Swap, a different one."""
    block = block_after(text.splitlines(), "mCalls:") or []
    return [m.group(1) for m in map(CALL_STATE.search, block) if m and m.group(2) == "ACTIVE"]


MUTE_STATE = re.compile(r"\b(?:m?is)?mute[d]?\s*[:=]\s*(true|false)\b", re.I)
MUTE_EVENT = re.compile(r"(?<![A-Z_])(UN)?MUTE(?![A-Z_])")


def mute(before, after):
    """Telecom's mute after a tap: the MUTE / UNMUTE call events it added, else its state line."""
    def events(t):
        on = off = 0
        for m in MUTE_EVENT.finditer(t):
            if m.group(1):
                off += 1
            else:
                on += 1
        return on, off
    b, a = events(before), events(after)
    if a[0] > b[0] and a[1] <= b[1]:
        return "on", "event log"
    if a[1] > b[1] and a[0] <= b[0]:
        return "off", "event log"
    states = MUTE_STATE.findall(after)
    if states:
        return ("on" if states[-1].lower() == "true" else "off"), "state line"
    return "unknown", "no mute line in dumpsys telecom"


def notif(text):
    lines = text.splitlines()
    block = block_after(lines, "Notification List:")
    if block is None:
        block = [l for l in lines if "NotificationRecord(" in l]
        if not block:
            return "unknown"
    key = re.compile(r"\|" + re.escape(APP) + r"\|" + CALL_NOTIFICATION_ID + r"\|")
    pkg_id = re.compile(r"pkg=" + re.escape(APP) + r"\b.*\bid=" + CALL_NOTIFICATION_ID + r"\b")
    return "present" if any(key.search(l) or pkg_id.search(l) for l in block) else "absent"


def screen(power, window):
    w = re.search(r"mWakefulness=(\w+)", power)
    awake = "unknown" if not w else ("awake" if w.group(1) == "Awake" else "asleep")
    if awake == "unknown":
        d = re.search(r"Display Power: state=(\w+)", power)
        if d:
            awake = "awake" if d.group(1) == "ON" else "asleep"
    flags = re.findall(r"\b(?:is|m)(?:KeyguardShowing|ShowingLockscreen|DreamingLockscreen)=(true|false)", window)
    locked = "unknown" if not flags else ("locked" if "true" in flags else "unlocked")
    return awake, locked


def read(p):
    with open(p, encoding="utf-8", errors="replace") as f:
        return f.read()


def split_pkgs(args):
    pkgs, rest, it = [], [], iter(args)
    for a in it:
        if a == "--pkg":
            pkgs.append(next(it, ""))
        else:
            rest.append(a)
    return pkgs, rest


# ---- self-test -----------------------------------------------------------------------------------------------------

def node(text="", cls="android.widget.Button", pkg=APP, bounds="[0,0][100,100]", clickable=True, desc=""):
    t = text.replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;")
    return (f'<node index="0" text="{t}" resource-id="" class="{cls}" package="{pkg}" content-desc="{desc}" '
            f'checkable="false" checked="false" clickable="{str(clickable).lower()}" enabled="true" focusable="true" '
            f'focused="false" scrollable="false" long-clickable="false" password="false" selected="false" '
            f'bounds="{bounds}" />')


def dump(*ns):
    # As uiautomator writes it: one line, nodes nested in a frame.
    return ("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">"
            + node("", "android.widget.FrameLayout", bounds="[0,0][1080,2340]", clickable=False)[:-3] + ">"
            + "".join(ns) + "</node></hierarchy>")


def selftest():
    S = strings()
    for name in ("answer", "call_mute", "call_keypad", "call_keypad_hide", "call_hold", "call_resume", "call_swap", "end_call",
                 "decline", "call_hold_answer", "call_end_answer", "call_holding", "main_phone", "dial_on_sim", "dial",
                 "speaker", "call_route_phone", "call_route_bluetooth", "call_route_headset", "call_answer"):
        assert S.get(name), f"string {name} missing"
    assert "پاسخ" in S["answer"] and "Answer" in S["answer"], S["answer"]
    fa = lambda name: [v for v in S[name] if re.search("[؀-ۿ]", v)][0]
    tmp = tempfile.mkdtemp()

    def write(name, body):
        p = os.path.join(tmp, name)
        with open(p, "w", encoding="utf-8") as f:
            f.write(body)
        return p

    # Notification shade: CallStyle's Answer (system UI) over a label; a clock that looks like a duration.
    shade = write("shade.xml", dump(
        node("12:41", "android.widget.TextView", "com.android.systemui", "[40,10][200,60]", False),
        node("+10000000001", "android.widget.TextView", "com.android.systemui", "[40,300][600,360]", False),
        node("Decline", pkg="com.android.systemui", bounds="[40,400][500,500]"),
        node("ANSWER", pkg="com.android.systemui", bounds="[580,400][1040,500]")))
    assert find(shade, ["str:call_answer", "str:answer"], []) == (810, 450)
    assert find(shade, ["str:call_answer"], [APP]) is None
    assert duration(shade) is None, "the status bar clock is not a call duration"

    # The call screen, English, an active call (CallActivity.build "else" branch).
    call = write("call.xml", dump(
        node("+1 000-000-0001", "android.widget.TextView", bounds="[0,300][1080,400]", clickable=False),
        node("On call · 00:07", "android.widget.TextView", bounds="[0,420][1080,480]", clickable=False),
        node("Mute", bounds="[100,900][300,1100]"), node("Keypad", bounds="[440,900][640,1100]"),
        node("Phone", bounds="[780,900][980,1100]"), node("Hold", bounds="[440,1150][640,1350]"),
        node("End", bounds="[400,1450][680,1730]")))
    controls = [("Mute", ["str:call_mute"]), ("Keypad", ["str:call_keypad"]),
                ("route", ["str:speaker", "str:call_route_phone", "str:call_route_bluetooth", "str:call_route_headset"]),
                ("Hold", ["str:call_hold", "str:call_resume"]), ("End", ["str:end_call"]), ("duration", ["dur"])]
    assert missing(call, controls, [APP]) == [], missing(call, controls, [APP])
    assert duration(call) == 7
    assert find(call, ["str:call_mute"], [APP]) == (200, 1000)
    assert find(call, ["str:end_call"], [APP]) == (540, 1590), "End, not End and answer"

    # The same screen in Persian with Persian digits, Speaker as the route.
    call_fa = write("call_fa.xml", dump(
        node(fa("call_active") + " · ۰۱:۰۵", "android.widget.TextView", clickable=False),
        node(fa("call_mute")), node(fa("call_keypad")), node(fa("speaker")), node(fa("call_hold")), node(fa("end_call"))))
    assert missing(call_fa, controls, [APP]) == []
    assert duration(call_fa) == 65

    # Ringing with no Hold yet: what is missing is named.
    ring = write("ring.xml", dump(node("Incoming call", "android.widget.TextView", clickable=False), node("Decline"), node("Answer")))
    assert missing(ring, controls, [APP]) == ["Mute", "Keypad", "route", "Hold", "End", "duration"]

    # Call waiting: Decline, Hold and answer, End and answer; "End" alone must not match "End and answer".
    wait = write("wait.xml", dump(node("Decline"), node("Hold and answer"), node("End and answer")))
    assert missing(wait, [("Decline", ["str:decline"]), ("Hold and answer", ["str:call_hold_answer"]),
                          ("End and answer", ["str:call_end_answer"])], [APP]) == []
    assert find(wait, ["str:end_call"], [APP]) is None
    assert find(wait, ["str:answer"], [APP]) is None, "Answer alone must not match Hold and answer"

    # Two calls: the held one in the second line ("<name> · On hold"), Swap; the swap changes the signature.
    held = write("held.xml", dump(node("+10000000002", "android.widget.TextView", clickable=False),
                                  node("On call · 00:03", "android.widget.TextView", clickable=False),
                                  node("+10000000001 · On hold", "android.widget.TextView", clickable=False),
                                  node("Mute"), node("Hold"), node("Swap"), node("End")))
    swapped = write("swapped.xml", dump(node("+10000000001", "android.widget.TextView", clickable=False),
                                        node("On call · 00:41", "android.widget.TextView", clickable=False),
                                        node("+10000000002 · On hold", "android.widget.TextView", clickable=False),
                                        node("Mute"), node("Hold"), node("Swap"), node("End")))
    held_later = write("held_later.xml", dump(node("+10000000002", "android.widget.TextView", clickable=False),
                                              node("On call · 00:09", "android.widget.TextView", clickable=False),
                                              node("+10000000001 · On hold", "android.widget.TextView", clickable=False),
                                              node("Mute"), node("Hold"), node("Swap"), node("End")))
    assert count(held, ["sub:call_holding"], [APP]) == 1
    assert find(held, ["str:call_swap"], [APP]) is not None
    assert sig(held) != sig(swapped), "a swap changes the texts"
    assert sig(held) == sig(held_later), "a running duration alone does not"

    # Keypad open: the digit 1 and Hide.
    pad = write("pad.xml", dump(*[node(d) for d in "123456789*0#"], node(fa("call_keypad_hide")), node("End")))
    assert find(pad, ["text:1"], [APP]) is not None and find(pad, ["str:call_keypad_hide"], [APP]) is not None

    # Main screen and dial pad (two SIMs, three recent calls, one Call button per SIM).
    mainp = write("main.xml", dump(node("Tether", "android.widget.TextView", clickable=False), node("Keypad and recent calls")))
    assert find(mainp, ["str:main_phone"], [APP]) is not None
    assert find(mainp, ["str:call_keypad"], [APP]) is None
    recent = lambda i: (node("", "android.widget.LinearLayout", bounds=f"[0,{1600 + i * 100}][1080,{1700 + i * 100}]")[:-3] + ">"
                        + node(f"Someone {i}", "android.widget.TextView", clickable=False)
                        + node("Incoming · SIM · 2 hours ago", "android.widget.TextView", clickable=False) + "</node>")
    dialer = write("dialer.xml", dump(node("", "android.widget.EditText", clickable=True), node("⌫", desc="Delete"),
                                      *[node(d) for d in "123456789*0#"], node("Call · SIM A"), node(fa("dial_on_sim").replace("%1$s", "SIM B")),
                                      node("RECENT CALLS", "android.widget.TextView", clickable=False), recent(0), recent(1), recent(2)))
    assert missing(dialer, [(d, [f"text:{d}"]) for d in "0123456789"], [APP]) == []
    assert count(dialer, ["fmt:dial_on_sim"], [APP]) == 2
    assert rows(dialer) == 3
    empty = write("empty.xml", dump(node("No calls yet", "android.widget.TextView", clickable=False), node("Call")))
    assert rows(empty) == 0 and count(empty, ["fmt:dial_on_sim"], [APP]) == 0 and count(empty, ["str:dial"], [APP]) == 1
    assert nodes(write("bad.xml", "ERROR: could not get idle state.")) == []

    # dumpsys telecom: CallsManager's mCalls with two test calls, then none.
    tc = """CallsManager:
  mCallAudioManager:
    All calls:
      TC@12
  mCalls:
    [Call id=TC@12, state=ACTIVE, tpac=ComponentInfo{app.tether.android/app.tether.telecom.TestConnectionService}, tether-test, UserHandle{0}, cmgr=..., hdl=tel:1********01]
    [Call id=TC@13, state=ON_HOLD, tpac=ComponentInfo{app.tether.android/app.tether.telecom.TestConnectionService}, tether-test, UserHandle{0}]
  mPendingCallsToDisconnect:
  mToneGenerator: null
"""
    assert telecom(tc) == (2, 2), telecom(tc)
    assert telecom("CallsManager:\n  mCalls: \n  mPendingCallsToDisconnect:\n") == (0, 0)
    assert telecom("CallsManager:\n  mCalls: \n    [TC@1, ACTIVE, ComponentInfo{com.android.phone/...}, 1, UserHandle{0}]\n") == (1, 0)
    assert telecom("no such section") == (None, 0)
    assert active(tc) == ["TC@12"], active(tc)
    assert active(tc.replace("TC@12, state=ACTIVE", "TC@12, state=ON_HOLD").replace("TC@13, state=ON_HOLD", "TC@13, state=ACTIVE")) == ["TC@13"]
    assert active("CallsManager:\n  mCalls: \n    [TC@1, ACTIVE, ComponentInfo{com.android.phone/...}]\n") == ["TC@1"]
    assert active("CallsManager:\n  mCalls: \n  mPendingCallsToDisconnect:\n") == []

    # Mute: from the call's events, else a state line, else unknown.
    ev = "  Call TC@12 [..]\n    12:00:00.001 - SET_ACTIVE\n"
    assert mute(ev, ev + "    12:00:01.002 - MUTE\n") == ("on", "event log")
    assert mute(ev + "    - MUTE\n", ev + "    - MUTE\n    - UNMUTE\n") == ("off", "event log")
    assert mute("x", "  CallAudioRouteStateMachine:\n    mIsMuted: true\n") == ("on", "state line")
    assert mute("x", "[AudioState isMuted: false, route: EARPIECE]") == ("off", "state line")
    assert mute("mIsRingerMuted=false", "mIsRingerMuted=false") == ("unknown", "no mute line in dumpsys telecom")
    assert mute("AUDIO_ROUTE", "AUDIO_ROUTE MUTE_ON_HOLD") == ("unknown", "no mute line in dumpsys telecom")

    # dumpsys notification: Tether's call notification in the list, or only another one of Tether's.
    nl = """Current Notification Manager state:
  Notification List:
    NotificationRecord(0x0a1b2c3d: pkg=app.tether.android user=UserHandle{0} id=20 tag=null importance=4 key=0|app.tether.android|20|null|10291: Notification(channel=calls))
      uid=10291 userId=0
    NotificationRecord(0x0a1b2c3e: pkg=app.tether.android user=UserHandle{0} id=1 tag=null importance=2 key=0|app.tether.android|1|null|10291: Notification(channel=link))
  Snoozed notifications:
    NotificationRecord(0x0a1b2c3f: pkg=app.tether.android user=UserHandle{0} id=20 tag=null key=0|app.tether.android|20|null|10291)
"""
    assert notif(nl) == "present"
    assert notif(nl.replace("id=20 tag=null importance=4 key=0|app.tether.android|20|", "id=21 tag=null importance=4 key=0|app.tether.android|21|", 1)) == "absent"
    assert notif("nothing") == "unknown"

    # Screen: awake and unlocked; locked; asleep.
    assert screen("  mWakefulness=Awake\n", "    mKeyguardShowing=false\n  isKeyguardShowing=false") == ("awake", "unlocked")
    assert screen("  mWakefulness=Awake\n", "  isKeyguardShowing=true\n") == ("awake", "locked")
    assert screen("  mWakefulness=Asleep\n", "") == ("asleep", "unknown")
    assert screen("Display Power: state=ON\n", "mShowingLockscreen=false mDreamingLockscreen=false") == ("awake", "unlocked")
    shutil.rmtree(tmp, ignore_errors=True)
    print("android-ui selftest: ok")


def count(path, specs, pkgs):
    return len(matching(path, specs, pkgs))


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__.strip())
        return 0
    cmd, args = argv[0], argv[1:]
    if cmd == "selftest":
        selftest()
        return 0
    if cmd in ("find", "missing", "count"):
        pkgs, rest = split_pkgs(args)
        path, specs = rest[0], rest[1:]
        if cmd == "find":
            c = find(path, specs, pkgs)
            if c is None:
                return 1
            print(c[0], c[1])
            return 0
        if cmd == "count":
            print(count(path, specs, pkgs))
            return 0
        wanted = [(w.split("=", 1)[0], w.split("=", 1)[1].split(",")) for w in specs]
        gone = missing(path, wanted, pkgs)
        print(", ".join(gone))
        return 1 if gone else 0
    if cmd == "rows":
        print(rows(args[0]))
        return 0
    if cmd == "duration":
        d = duration(args[0])
        if d is None:
            return 1
        print(d)
        return 0
    if cmd == "sig":
        print(sig(args[0]))
        return 0
    if cmd == "telecom":
        n, t = telecom(read(args[0]))
        print(f"calls={'?' if n is None else n} test={t}")
        return 0
    if cmd == "active":
        ids = active(read(args[0]))
        print(" ".join(ids))
        return 0 if ids else 1
    if cmd == "mute":
        print(*mute(read(args[0]), read(args[1])))
        return 0
    if cmd == "notif":
        print(notif(read(args[0])))
        return 0
    if cmd == "screen":
        print(*screen(read(args[0]), read(args[1])))
        return 0
    print(f"android-ui: unknown command {cmd}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
