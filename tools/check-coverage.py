#!/usr/bin/env python3
"""Checks test line-coverage against monotonic floors in tools/coverage-floors.json.

  python3 tools/check-coverage.py --android                  check JaCoCo XML reports for :core, :app, :helper, :client
  python3 tools/check-coverage.py --swift [codecov.json]     check Swift codecov JSON for TetherCore (excluding COpus)
  python3 tools/check-coverage.py --check-monotonic --base <ref>  fail if any floor decreased compared to <ref>
  python3 tools/check-coverage.py selftest                   run self-tests
"""
import json
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def parse_jacoco_line_pct(xml_path: Path) -> tuple[int, int, float]:
    root = ET.fromstring(xml_path.read_text(encoding="utf-8"))
    for child in root.findall("counter"):
        if child.get("type") == "LINE":
            missed = int(child.get("missed", "0"))
            covered = int(child.get("covered", "0"))
            total = missed + covered
            pct = (100.0 * covered / total) if total else 0.0
            return covered, total, pct
    raise ValueError(f"no top-level LINE counter in {xml_path}")


def parse_swift_line_pct(json_path: Path) -> tuple[int, int, float]:
    data = json.loads(json_path.read_text(encoding="utf-8"))
    files = data["data"][0]["files"]
    covered = 0
    total = 0
    for f in files:
        name = f.get("filename", "").replace("\\", "/")
        if "/Sources/TetherCore/" not in name or "/Sources/COpus/" in name:
            continue
        lines = f["summary"]["lines"]
        covered += int(lines["covered"])
        total += int(lines["count"])
    if total == 0:
        raise ValueError(f"no TetherCore source files found in {json_path}")
    return covered, total, 100.0 * covered / total


def load_floors(root: Path) -> dict:
    return json.loads((root / "tools" / "coverage-floors.json").read_text(encoding="utf-8"))


def check_android(root: Path, floors: dict) -> list[str]:
    problems: list[str] = []
    for mod, floor in floors.get("android", {}).items():
        xml_path = root / "android" / mod / "build/reports/jacoco/jacocoDebugReport.xml"
        if not xml_path.is_file():
            problems.append(f"android:{mod}: missing JaCoCo XML at {xml_path.relative_to(root)}")
            continue
        covered, total, pct = parse_jacoco_line_pct(xml_path)
        print(f"coverage android:{mod} = {pct:.2f}% ({covered}/{total}), floor = {floor:.2f}%")
        if pct + 1e-9 < floor:
            problems.append(f"android:{mod}: line coverage {pct:.2f}% is below floor {floor:.2f}%")
    return problems


def find_swift_codecov(root: Path, explicit: str | None) -> Path:
    if explicit:
        return Path(explicit)
    for candidate in (
        root / "ios/TetherCore/.build/debug/codecov/TetherCore.json",
        root / "ios/TetherCore/.build/out/Products/Debug/codecov/TetherCore.json",
        root / ".build/debug/codecov/TetherCore.json",
    ):
        if candidate.is_file():
            return candidate
    res = subprocess.run(
        ["swift", "test", "--enable-code-coverage", "--show-codecov-path"],
        cwd=root / "ios/TetherCore",
        check=True,
        capture_output=True,
        text=True,
    )
    return Path(res.stdout.strip())


def check_swift(root: Path, floors: dict, json_arg: str | None = None) -> list[str]:
    problems: list[str] = []
    floor = floors.get("swift", {}).get("TetherCore")
    if floor is None:
        return ["missing swift.TetherCore floor in tools/coverage-floors.json"]
    try:
        json_path = find_swift_codecov(root, json_arg)
    except Exception as e:
        return [f"swift:TetherCore: cannot locate codecov JSON: {e}"]
    if not json_path.is_file():
        return [f"swift:TetherCore: missing codecov JSON at {json_path}"]
    covered, total, pct = parse_swift_line_pct(json_path)
    print(f"coverage swift:TetherCore = {pct:.2f}% ({covered}/{total}), floor = {floor:.2f}%")
    if pct + 1e-9 < floor:
        problems.append(f"swift:TetherCore: line coverage {pct:.2f}% is below floor {floor:.2f}%")
    return problems


def check_monotonic(old_floors: dict, new_floors: dict) -> list[str]:
    problems: list[str] = []
    for group in ("android", "swift"):
        old_g = old_floors.get(group, {})
        new_g = new_floors.get(group, {})
        for name, old_v in old_g.items():
            if name not in new_g:
                problems.append(f"{group}.{name}: floor removed (was {old_v})")
            elif float(new_g[name]) < float(old_v):
                problems.append(f"{group}.{name}: floor lowered from {old_v} to {new_g[name]}")
    return problems


def selftest() -> int:
    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)
        (tmp / "tools").mkdir(parents=True)
        (tmp / "tools/coverage-floors.json").write_text(json.dumps({
            "android": {"core": 60.0},
            "swift": {"TetherCore": 70.0},
        }), encoding="utf-8")
        xml_dir = tmp / "android/core/build/reports/jacoco"
        xml_dir.mkdir(parents=True)
        (xml_dir / "jacocoDebugReport.xml").write_text(
            '<report name="core"><counter type="LINE" missed="30" covered="70"/></report>',
            encoding="utf-8",
        )
        floors = load_floors(tmp)
        assert check_android(tmp, floors) == []
        floors_high = {"android": {"core": 80.0}, "swift": {"TetherCore": 70.0}}
        assert len(check_android(tmp, floors_high)) == 1

        codecov = tmp / "TetherCore.json"
        codecov.write_text(json.dumps({
            "data": [{
                "files": [
                    {"filename": "/repo/ios/TetherCore/Sources/TetherCore/Foo.swift", "summary": {"lines": {"covered": 75, "count": 100}}},
                    {"filename": "/repo/ios/TetherCore/Sources/COpus/celt.c", "summary": {"lines": {"covered": 0, "count": 1000}}},
                ]
            }]
        }), encoding="utf-8")
        assert check_swift(tmp, floors, str(codecov)) == []
        assert len(check_swift(tmp, {"swift": {"TetherCore": 80.0}}, str(codecov))) == 1

        assert check_monotonic({"android": {"core": 60.0}}, {"android": {"core": 62.0}}) == []
        assert len(check_monotonic({"android": {"core": 60.0}}, {"android": {"core": 59.0}})) == 1

    print("check-coverage selftest ok")
    return 0


def main(argv: list[str]) -> int:
    if len(argv) > 1 and argv[1] == "selftest":
        return selftest()
    floors = load_floors(ROOT)
    problems: list[str] = []
    i = 1
    ran = False
    while i < len(argv):
        arg = argv[i]
        if arg == "--android":
            ran = True
            problems.extend(check_android(ROOT, floors))
            i += 1
        elif arg == "--swift":
            ran = True
            nxt = argv[i + 1] if i + 1 < len(argv) and not argv[i + 1].startswith("-") else None
            problems.extend(check_swift(ROOT, floors, nxt))
            i += 2 if nxt else 1
        elif arg == "--check-monotonic":
            ran = True
            if i + 2 >= len(argv) or argv[i + 1] != "--base":
                print("usage: --check-monotonic --base <ref>", file=sys.stderr)
                return 2
            base = argv[i + 2]
            raw = subprocess.run(
                ["git", "show", f"{base}:tools/coverage-floors.json"],
                cwd=ROOT,
                capture_output=True,
                text=True,
            )
            if raw.returncode == 0:
                problems.extend(check_monotonic(json.loads(raw.stdout), floors))
            i += 3
        else:
            print(f"unknown argument: {arg}", file=sys.stderr)
            return 2
    if not ran:
        print(__doc__.strip())
        return 2
    if problems:
        print("\n".join(problems))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
