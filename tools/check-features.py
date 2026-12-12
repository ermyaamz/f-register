#!/usr/bin/env python3
"""Checks that every protocol message, Android screen, and listed feature in protocol/features.json
is backed by real tests in the repository.

  python3 tools/check-features.py            verify protocol/features.json against the codebase
  python3 tools/check-features.py selftest   run self-tests in a temporary directory
"""
import json
import re
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def parse_kotlin_messages(path: Path) -> set[str]:
    text = path.read_text(encoding="utf-8")
    m = re.search(r"\bobject\s+T\s*\{(.*?)\n\}", text, re.S)
    if not m:
        raise ValueError(f"cannot find object T in {path}")
    return set(re.findall(r'const\s+val\s+[A-Z0-9_]+\s*=\s*"([^"]+)"', m.group(1)))


def parse_swift_messages(path: Path) -> set[str]:
    text = path.read_text(encoding="utf-8")
    m = re.search(r"\bpublic\s+enum\s+MsgType\s*\{(.*?)\n\}", text, re.S)
    if not m:
        raise ValueError(f"cannot find enum MsgType in {path}")
    return set(re.findall(r'"([^"]+)"', m.group(1)))


def parse_manifest_activities(path: Path, namespace: str) -> set[str]:
    root = ET.fromstring(path.read_text(encoding="utf-8"))
    app = root.find("application")
    if app is None:
        return set()
    out = set()
    for act in app.findall("activity"):
        name = act.get(f"{ANDROID_NS}name", "").strip()
        if not name:
            continue
        if name.startswith("."):
            name = namespace + name
        elif "." not in name:
            name = namespace + "." + name
        out.add(name)
    return out


def verify_refs(root: Path, label: str, refs: list, file_cache: dict[str, str], problems: list[str]) -> int:
    count = 0
    for ref in refs:
        rel = ref.get("file", "")
        tests = ref.get("tests", [])
        if not rel or not isinstance(tests, list) or not tests:
            problems.append(f"{label}: invalid or empty test reference {ref!r}")
            continue
        p = root / rel
        if not p.is_file():
            problems.append(f"{label}: missing test file {rel}")
            continue
        if rel not in file_cache:
            file_cache[rel] = p.read_text(encoding="utf-8", errors="replace")
        content = file_cache[rel]
        for sym in tests:
            if not re.search(rf"(?<![A-Za-z0-9_]){re.escape(sym)}(?![A-Za-z0-9_])", content):
                problems.append(f"{label}: test symbol '{sym}' not found in {rel}")
            else:
                count += 1
    return count


def check(root: Path) -> list[str]:
    problems: list[str] = []
    map_path = root / "protocol" / "features.json"
    if not map_path.is_file():
        return [f"missing {map_path.relative_to(root)}"]
    try:
        data = json.loads(map_path.read_text(encoding="utf-8"))
    except Exception as e:
        return [f"invalid JSON in protocol/features.json: {e}"]

    kt_msgs = parse_kotlin_messages(root / "android/core/src/main/java/app/tether/core/Messages.kt")
    sw_msgs = parse_swift_messages(root / "ios/TetherCore/Sources/TetherCore/Messages.swift")
    if kt_msgs != sw_msgs:
        only_kt = sorted(kt_msgs - sw_msgs)
        only_sw = sorted(sw_msgs - kt_msgs)
        problems.append(f"protocol message drift between Kotlin and Swift: kotlin-only={only_kt}, swift-only={only_sw}")

    all_msgs = kt_msgs | sw_msgs
    msg_map = data.get("messages", {})
    file_cache: dict[str, str] = {}

    for msg in sorted(all_msgs):
        if msg not in msg_map:
            problems.append(f"message '{msg}' is missing from protocol/features.json")
            continue
        entry = msg_map[msg]
        refs = []
        for side in ("android", "client", "core", "ios"):
            refs.extend(entry.get(side, []))
        if not refs:
            problems.append(f"message '{msg}' has no test references in protocol/features.json")
            continue
        verify_refs(root, f"message '{msg}'", refs, file_cache, problems)

    extra_msgs = sorted(set(msg_map.keys()) - all_msgs)
    if extra_msgs:
        problems.append(f"unknown message(s) in protocol/features.json: {extra_msgs}")

    expected_activities = (
        {f"app:{a}" for a in parse_manifest_activities(root / "android/app/src/main/AndroidManifest.xml", "app.tether")}
        | {f"client:{a}" for a in parse_manifest_activities(root / "android/client/src/main/AndroidManifest.xml", "app.tether.client")}
    )
    act_map = data.get("activities", {})
    for act in sorted(expected_activities):
        if act not in act_map or not act_map[act]:
            problems.append(f"activity '{act}' has no test references in protocol/features.json")
            continue
        verify_refs(root, f"activity '{act}'", act_map[act], file_cache, problems)

    extra_acts = sorted(set(act_map.keys()) - expected_activities)
    if extra_acts:
        problems.append(f"unknown activity(s) in protocol/features.json: {extra_acts}")

    features = data.get("features", [])
    if not features:
        problems.append("protocol/features.json 'features' list is empty")
    seen_ids = set()
    for feat in features:
        fid = feat.get("id", "<unnamed>")
        if fid in seen_ids:
            problems.append(f"duplicate feature id '{fid}'")
        seen_ids.add(fid)
        refs = feat.get("tests", [])
        if not refs:
            problems.append(f"feature '{fid}' has no tests")
            continue
        verify_refs(root, f"feature '{fid}'", refs, file_cache, problems)

    return problems


def selftest() -> int:
    def make_repo(tmp: Path) -> None:
        (tmp / "android/core/src/main/java/app/tether/core").mkdir(parents=True, exist_ok=True)
        (tmp / "ios/TetherCore/Sources/TetherCore").mkdir(parents=True, exist_ok=True)
        (tmp / "android/app/src/main").mkdir(parents=True, exist_ok=True)
        (tmp / "android/client/src/main").mkdir(parents=True, exist_ok=True)
        (tmp / "protocol").mkdir(parents=True, exist_ok=True)
        (tmp / "tests").mkdir(parents=True, exist_ok=True)
        (tmp / "android/core/src/main/java/app/tether/core/Messages.kt").write_text(
            'package x\nobject T {\n  const val PING = "ping"\n}\n', encoding="utf-8"
        )
        (tmp / "ios/TetherCore/Sources/TetherCore/Messages.swift").write_text(
            'public enum MsgType {\n  public static let ping = "ping"\n}\n', encoding="utf-8"
        )
        manifest = '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><activity android:name=".ui.MainActivity"/></application></manifest>'
        (tmp / "android/app/src/main/AndroidManifest.xml").write_text(manifest, encoding="utf-8")
        (tmp / "android/client/src/main/AndroidManifest.xml").write_text(manifest, encoding="utf-8")
        (tmp / "tests/SampleTest.kt").write_text("class SampleTest { fun pingWorks() {} fun mainOpens() {} }\n", encoding="utf-8")
        (tmp / "protocol/features.json").write_text(json.dumps({
            "messages": {"ping": {"android": [{"file": "tests/SampleTest.kt", "tests": ["pingWorks"]}]}},
            "activities": {
                "app:app.tether.ui.MainActivity": [{"file": "tests/SampleTest.kt", "tests": ["mainOpens"]}],
                "client:app.tether.client.ui.MainActivity": [{"file": "tests/SampleTest.kt", "tests": ["mainOpens"]}],
            },
            "features": [{"id": "core-ping", "tests": [{"file": "tests/SampleTest.kt", "tests": ["pingWorks"]}]}],
        }), encoding="utf-8")

    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)
        make_repo(tmp)
        assert check(tmp) == [], f"expected valid repo to pass, got {check(tmp)}"

        # Missing message
        data = json.loads((tmp / "protocol/features.json").read_text())
        del data["messages"]["ping"]
        (tmp / "protocol/features.json").write_text(json.dumps(data))
        assert any("ping" in p for p in check(tmp))

        # Missing activity
        make_repo(tmp)
        data = json.loads((tmp / "protocol/features.json").read_text())
        del data["activities"]["app:app.tether.ui.MainActivity"]
        (tmp / "protocol/features.json").write_text(json.dumps(data))
        assert any("MainActivity" in p for p in check(tmp))

        # Missing test symbol
        make_repo(tmp)
        data = json.loads((tmp / "protocol/features.json").read_text())
        data["features"][0]["tests"][0]["tests"] = ["doesNotExist"]
        (tmp / "protocol/features.json").write_text(json.dumps(data))
        assert any("doesNotExist" in p for p in check(tmp))

        # Missing file
        make_repo(tmp)
        data = json.loads((tmp / "protocol/features.json").read_text())
        data["features"][0]["tests"][0]["file"] = "tests/Missing.kt"
        (tmp / "protocol/features.json").write_text(json.dumps(data))
        assert any("Missing.kt" in p for p in check(tmp))

    print("check-features selftest ok")
    return 0


def main(argv: list[str]) -> int:
    if len(argv) > 1 and argv[1] == "selftest":
        return selftest()
    problems = check(ROOT)
    if problems:
        print("\n".join(problems))
        print(f"\n{len(problems)} feature-map finding(s).")
        return 1
    data = json.loads((ROOT / "protocol/features.json").read_text(encoding="utf-8"))
    print(
        f"Features ok ({len(data['messages'])} messages, "
        f"{len(data['activities'])} activities, {len(data['features'])} features)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
