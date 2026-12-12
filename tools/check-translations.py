#!/usr/bin/env python3
"""
Checks the best-effort translations (Turkish, #39) of all three apps: a missing string is fine (it shows in English),
but a translated one must have the same placeholders as English, there must be no key English does not have, and
app names stay untranslated. The Android side also runs as a unit test in each app (TranslationsTest); this script
adds the iPhone app.

  python3 tools/check-translations.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LANGS = ["tr"]
ANDROID_PH = re.compile(r"%%|%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[sdfxc]")
IOS_PH = re.compile(r"%(?:\d+\$)?(?:@|lld|ld|d|%)")
NAMES = {"app_name", "dialer_label"}   # Android; on the iPhone no CFBundle… key at all


def android(app, lang):
    def read(d):
        f = ROOT / f"android/{app}/src/main/res/{d}/strings.xml"
        return dict(re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', f.read_text(encoding="utf-8"), re.S))
    en, tr = read("values"), read(f"values-{lang}")
    out = [f"android/{app} {lang}: {k} is not in English" for k in tr.keys() - en.keys()]
    out += [f"android/{app} {lang}: {k} must not be translated" for k in tr.keys() & NAMES]
    for k in tr.keys() & en.keys():
        if sorted(ANDROID_PH.findall(en[k])) != sorted(ANDROID_PH.findall(tr[k])):
            out.append(f"android/{app} {lang}: placeholders of {k} differ from English")
    return out


def ios(lang):
    res = ROOT / "ios/Tether/Resources"
    pat = re.compile(r'^"((?:[^"\\]|\\.)*)"\s*=\s*"((?:[^"\\]|\\.)*)";', re.M)
    keys = {m.group(1) for m in pat.finditer((res / "fa.lproj/Localizable.strings").read_text(encoding="utf-8"))}
    tr = {m.group(1): m.group(2) for m in pat.finditer((res / f"{lang}.lproj/Localizable.strings").read_text(encoding="utf-8"))}
    info = {m.group(1) for m in pat.finditer((res / f"{lang}.lproj/InfoPlist.strings").read_text(encoding="utf-8"))}
    out = [f"ios {lang}: {k[:60]!r} is not a key of the app" for k in tr.keys() - keys]
    out += [f"ios {lang}: InfoPlist must not set {k} (names stay untranslated)" for k in info if k.startswith("CFBundle")]
    for k, v in tr.items():
        if sorted(IOS_PH.findall(k)) != sorted(IOS_PH.findall(v)):
            out.append(f"ios {lang}: placeholders of {k[:60]!r} differ from English")
    if f"<string>{lang}</string>" not in (res / "Info.plist").read_text(encoding="utf-8"):
        out.append(f"ios {lang}: missing from CFBundleLocalizations in Info.plist")
    return out


problems = [p for lang in LANGS for p in android("app", lang) + android("client", lang) + ios(lang)]
for p in problems:
    print(p)
print(f"Translations {'ok' if not problems else 'have ' + str(len(problems)) + ' problem(s)'} ({', '.join(LANGS)})")
sys.exit(1 if problems else 0)
