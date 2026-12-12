#!/bin/zsh
# Runs every automatic check of the repository: the ones CI runs, plus the privacy scan. No phone is needed.
#   tools/test-all.sh            everything (Android, Swift package, iOS app build and its unit tests)
#   tools/test-all.sh --quick    Android unit tests and the Swift package only (about a minute)
#   tools/test-all.sh --no-ios   skip the iOS app build and its tests (Linux, or no Xcode)
#   tools/test-all.sh --no-ui    everything except the iPhone UI tests (they drive the screens: a few minutes)
# On-device checks (the Android phone's test line, the iPhone) are separate: tools/device-test.sh.
# Needs: JDK 17 and the Android SDK; on a Mac also Xcode and XcodeGen. Set JAVA_HOME / DEVELOPER_DIR if they are not
# the defaults; the paths below are only used when they exist.
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
quick=0; ios=1; ui=1
for a in "$@"; do
  case $a in
    --quick) quick=1; ios=0 ;;
    --no-ios) ios=0 ;;
    --no-ui) ui=0 ;;
    -h|--help) sed -n 2,9p "$0"; exit 0 ;;
    *) print -u2 "unknown option $a"; exit 2 ;;
  esac
done
[[ -z ${JAVA_HOME:-} && -d /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ]] &&
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
[[ -z ${DEVELOPER_DIR:-} && -d /Applications/Xcode.app/Contents/Developer ]] &&
  export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer

failed=()
step() {   # step <name> <command...>: runs it, keeps going on failure, prints the tail of the output on failure
  local name=$1; shift
  print -n -- "• $name … "
  local log; log=$(mktemp)
  local t0=$SECONDS
  if "$@" >"$log" 2>&1; then print "ok ($((SECONDS - t0)) s)"
  else print "FAILED ($((SECONDS - t0)) s)"; tail -40 "$log" | sed 's/^/    /'; failed+=("$name"); fi
  rm -f "$log"
}

step "whitespace (git diff --check)" git diff --check HEAD
step "script syntax" sh -c 'sh -n tools/dbg.sh && sh -n tools/lib.sh && zsh -n tools/reinstall-ios.sh && zsh -n tools/device-test.sh && zsh -n tools/check-private.sh && zsh -n tools/release.sh'
step "privacy scan (tracked changes)" tools/check-private.sh
step "AltStore source (generate + validate)" python3 tools/altstore-source.py selftest
step "device-test --ui parsers (selftest)" python3 tools/android-ui.py selftest
step "feature map" python3 tools/check-features.py
step "feature map (selftest)" python3 tools/check-features.py selftest
step "coverage checker (selftest)" python3 tools/check-coverage.py selftest
step "docs links" python3 tools/check-docs-links.py
step "guardrails (theme, identity)" python3 tools/check-guardrails.py

if (( quick )); then
  gradle_tasks=(:core:testDebugUnitTest :app:testDebugUnitTest :helper:testDebugUnitTest :client:testDebugUnitTest)
else
  gradle_tasks=(:core:jacocoDebugReport :helper:jacocoDebugReport :app:jacocoDebugReport :client:jacocoDebugReport :app:lintRelease :client:lintRelease :app:assembleRelease :helper:assembleRelease :client:assembleRelease)
fi
step "Android (${#gradle_tasks} Gradle tasks)" sh -c "cd android && ./gradlew --console=plain ${gradle_tasks[*]}"
(( quick )) || step "Android coverage floors" python3 tools/check-coverage.py --android

if [[ $(uname) == Darwin ]] && command -v swift >/dev/null; then
  step "Swift package TetherCore" sh -c 'cd ios/TetherCore && swift test --enable-code-coverage'
  step "Swift coverage floor" sh -c 'cd ios/TetherCore && python3 ../../tools/check-coverage.py --swift "$(swift test --enable-code-coverage --show-codecov-path)"'
else
  print "• Swift package TetherCore … skipped (needs macOS with Swift)"
fi

if (( ios )) && [[ $(uname) == Darwin ]] && command -v xcodebuild >/dev/null; then
  if command -v xcodegen >/dev/null; then
    step "iOS project (xcodegen)" sh -c 'cd ios && xcodegen generate --quiet'
    # Release, as the published IPA is built (the unit tests build Debug): code behind #if DEBUG cannot hide a break.
    step "iOS app build (Release, device, unsigned)" sh -c "cd ios && xcodebuild -project Tether.xcodeproj -scheme Tether \
      -configuration Release -destination 'generic/platform=iOS' -derivedDataPath build-gen -skipMacroValidation CODE_SIGNING_ALLOWED=NO build -quiet"
    if grep -q 'TetherTests' ios/project.yml; then
      # A throw-away simulator, so the tests never touch a simulator you use.
      sim_type=$(xcrun simctl list devicetypes | grep -m1 -oE 'iPhone [0-9]+ \(' | sed 's/ ($//')
      udid=$(xcrun simctl create tether-test-all "${sim_type:-iPhone 17}" 2>/dev/null)
      if [[ -n $udid ]]; then
        step "iOS app unit tests (TetherTests)" sh -c "cd ios && xcodebuild test -project Tether.xcodeproj -scheme Tether \
          -destination 'id=$udid' -derivedDataPath build-test -skipMacroValidation -quiet"
        # The real screens, driven in the same simulator with the demo data (TetherUI scheme, docs/TESTING.md).
        if (( ui )) && grep -q 'TetherUITests' ios/project.yml; then
          step "iOS UI tests (TetherUITests)" sh -c "cd ios && xcodebuild test -project Tether.xcodeproj -scheme TetherUI \
            -destination 'id=$udid' -derivedDataPath build-test -skipMacroValidation -quiet"
        elif (( ! ui )); then
          print "• iOS UI tests … skipped (--no-ui)"
        fi
        xcrun simctl shutdown "$udid" >/dev/null 2>&1
        xcrun simctl delete "$udid" >/dev/null 2>&1
      else
        print "• iOS app unit tests … skipped (no simulator could be created)"; failed+=("iOS app unit tests")
        if ! xcrun simctl list runtimes 2>/dev/null | grep -q '^iOS'; then
          print "• iOS UI tests … skipped (no iOS Simulator runtime: install one in Xcode › Settings › Components)"
        fi
      fi
    fi
  else
    print "• iOS app … skipped (install XcodeGen: brew install xcodegen)"
  fi
fi

print
if (( ${#failed} )); then print "FAILED: ${(j:, :)failed}"; exit 1; fi
print "All checks passed."
