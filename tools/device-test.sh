#!/bin/zsh
# On-device checks with the Android phone attached (adb). Only Tether's own test line and test numbers are used:
# no real call, no SMS, nothing written to the phone's call log, contacts or messages.
#   tools/device-test.sh                 call matrix on the Android phone (in-process test client): answer, decline,
#                                        remote hang-up, outgoing; a dry sync; the phone-tools state
#   tools/device-test.sh --iphone [s]    also one test call through the linked iPhone: the app is relaunched with
#                                        auto-answer and hangs up after s seconds (default 20). It RINGS the iPhone,
#                                        so run it only when that is fine. Needs the iPhone on the same Wi-Fi or USB.
#   tools/device-test.sh --ui            also the Android phone's own screens on the test line: answer from the
#                                        notification, the call screen's buttons, Mute, keypad tone, call waiting (Hold
#                                        and answer, Swap), both calls ended, the dial pad from the main screen. It TAPS
#                                        the screen: keep the phone unlocked, screen on, face up, not in a call (skipped,
#                                        never unlocked, when it is locked or dark). Labels are read in every app language.
# Install the build you want to test first (docs/BUILD.md, tools/reinstall-ios.sh). Exit status 1 when a check fails.
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
iphone=0; secs=20; ui=0
while (( $# )); do
  case $1 in
    --iphone) iphone=1; [[ ${2:-} == <-> ]] && { secs=$2; shift } ;;
    --ui) ui=1 ;;
    -h|--help) sed -n 2,14p "$0"; exit 0 ;;
    *) print -u2 "unknown option $1"; exit 2 ;;
  esac
  shift
done
[[ -z ${DEVELOPER_DIR:-} && -d /Applications/Xcode.app/Contents/Developer ]] &&
  export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
dbg() { tools/dbg.sh "$@"; }
failed=()
check() {   # check <name> <ok:0|1> <detail>
  if [[ $2 == 1 ]]; then print "• $1 … ok  $3"; else print "• $1 … FAILED  $3"; failed+=("$1"); fi
}

state=$(dbg state) || { print -u2 "The Android phone did not answer (adb, app installed?)."; exit 1; }
print -- "$state" | grep -q '"ble_running":true' || print "  note: Bluetooth service not running on the Android phone"

for mode in answer decline remote outgoing; do
  out=$(dbg loopback_call $mode)
  case $mode in
    decline) ok=$(print -- "$out" | grep -qE 'states=\[ringing, ended\]' && echo 1 || echo 0) ;;
    *) down=$(print -- "$out" | grep -oE 'downFrames=[0-9]+' | cut -d= -f2); up=$(print -- "$out" | grep -oE 'upFrames=[0-9]+' | cut -d= -f2)
       ok=$([[ -n $down && -n $up && $down -ge 240 && $up -ge 240 ]] && echo 1 || echo 0) ;;
  esac
  check "test-line call: $mode" $ok "$(print -- "$out" | grep -oE 'states=\[[^]]*\]|downFrames=[0-9]+ upFrames=[0-9]+|ring→iPhone=[0-9.]+ ms|end→ended=[0-9.]+ ms' | tr '\n' ' ')"
done

# Samsung's call-forwarding mode is never switched on for a test-line call; `callfwd` only reads.
apk=$(adb shell pm path app.tether.android 2>/dev/null | head -1 | cut -d: -f2 | tr -d '\r')
callfwd_state() { adb shell "CLASSPATH=$apk app_process / app.tether.helper.HelperMain callfwd" 2>/dev/null | tail -1 | tr -d '\r' }
dbg loopback_call answer >/dev/null & lc=$!
sleep 4; during=$(callfwd_state); wait $lc; after=$(callfwd_state)
check "test-line call never uses call forwarding" $([[ -n $during && $during$after != *'"on"'* ]] && echo 1 || echo 0) "during $during"

sync=$(dbg loopback)
check "dry sync (handshake, texts, calls, contacts)" $(print -- "$sync" | grep -q 'handshake ok' && print -- "$sync" | grep -q 'sms.batch' && echo 1 || echo 0) \
  "$(print -- "$sync" | grep -oE 'items=\{[^}]*\}')"
check "carrier-code check never sends" $(dbg ussd_test '*100#' | grep -q 'sent=false' && dbg ussd_test 'hello' | grep -q 'valid=false' && echo 1 || echo 0) ""
check "phone tools in status" $(dbg state | grep -q '"tools":{' && echo 1 || echo 0) ""

# ---- --ui: the Android phone's own screens, on the test line ------------------------------------------------------
# Every tap that can end a call first checks that only this script's test calls exist. Nothing read from the screen is
# printed: the dial pad's recent calls are the owner's real calls, so only their rows are counted.
APP=app.tether.android
ui_dir=""; ui_made=0; ui_marker=0; ui_only=0; ui_done=0; ui_missing=""
aui() { python3 tools/android-ui.py "$@"; }
ash() { adb shell "$@" 2>/dev/null | tr -d '\r'; }
calls_now() { dbg state | grep -oE '"calls":[0-9]+' | cut -d: -f2; }
skip_ui() { print "• phone screens … skipped  $1"; }
snap() {   # the screen into $ui_dir/ui.xml; 1 when uiautomator gave no hierarchy three times
  local i
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb exec-out cat /sdcard/ui.xml >"$ui_dir/ui.xml" 2>/dev/null
    grep -q '<hierarchy' "$ui_dir/ui.xml" && return 0
    sleep 0.5
  done
  return 1
}
dark_note() {   # a hint for a failed step when the screen went dark meanwhile
  local w; w=$(ash dumpsys power | grep -m1 -oE 'mWakefulness=[A-Za-z]+')
  [[ -n $w && $w != *=Awake ]] && print -n "; the screen went dark: proximity sensor covered?"
  return 0
}
seen() {   # seen <seconds> NAME=SPEC[,SPEC]...: until every NAME is on Tether's screen; $ui_missing names the rest
  local deadline=$((SECONDS + $1)); shift
  while :; do
    ui_missing="no screen dump"
    snap && ui_missing=$(aui missing "$ui_dir/ui.xml" --pkg $APP "$@") && return 0
    (( SECONDS >= deadline )) && { ui_missing="${ui_missing:-?}$(dark_note)"; return 1; }
    sleep 0.5
  done
}
tap() {   # tap [--pkg P]... SPEC...: taps the first match in the last dump; 1 when there is none
  local xy x y
  xy=$(aui find "$ui_dir/ui.xml" "$@") || return 1
  x=${xy%% *}; y=${xy#* }   # no here-string: zsh writes it to a temp file, which fails on a full disk
  adb shell input tap "$x" "$y"
}
only_test_calls() {   # 0 when every call Telecom has is one of this script's test calls (only then may a tap end one)
  local t n m
  ash dumpsys telecom >"$ui_dir/telecom.txt"
  t=$(aui telecom "$ui_dir/telecom.txt"); n=${t#calls=}; n=${n%% *}; m=${t##*test=}
  [[ $n == '?' ]] && n=$(calls_now)
  (( m > 0 )) && ui_marker=1
  if (( ui_marker )); then [[ $m == "$n" ]]; else (( ${n:-99} <= ui_made )); fi
}
wait_calls() {   # wait_calls <n> <seconds>: until Tether counts n calls
  local deadline=$((SECONDS + $2))
  while [[ $(calls_now) != "$1" ]]; do (( SECONDS >= deadline )) && return 1; sleep 0.5; done
}
end_test_calls() {   # what a failed step left: the newest by the hook, the others with the screen's End
  local i=0
  (( ui_made )) || return 0
  while (( i++ < 4 )); do
    [[ $(calls_now) == 0 ]] && return 0
    only_test_calls || { print "  note: a call that is not one of this test's is up: left alone"; return 1; }
    dbg fake_end >/dev/null; sleep 1
    [[ $(calls_now) == 0 ]] && return 0
    only_test_calls && snap && tap --pkg $APP str:end_call str:decline; sleep 1.5
  done
  [[ $(calls_now) == 0 ]] || { print "  note: test calls are still up: end them on the phone"; return 1; }
}
ui_cleanup() {
  (( ui_done )) && return 0
  ui_done=1
  [[ -n $ui_dir ]] || return 0
  end_test_calls
  ash cmd statusbar collapse >/dev/null
  (( ui_only )) && dbg only off >/dev/null
  adb shell rm -f /sdcard/ui.xml >/dev/null 2>&1
  rm -rf "$ui_dir"
  return 0
}

ui_calls() {   # 1 when a step failed that the next ones need
  local out ok deadline d1 d2 on on_src st src t n s1 s2 nf name
  out=$(dbg fake_incoming +10000000001)
  [[ $out == ringing* ]] || { check "test call rings" 0 "(${out:-no answer from the app})"; return 1; }
  ui_made=1
  wait_calls 1 5 || { check "test call rings" 0 "(Tether counts no call)"; return 1; }

  # Answer from the notification shade (CallStyle's Answer, or the plain notification's), not from the call screen.
  ash cmd statusbar expand-notifications >/dev/null
  ok=0; deadline=$((SECONDS + 8))
  while (( SECONDS < deadline )); do
    snap && only_test_calls && tap --pkg com.android.systemui str:call_answer str:answer && { ok=1; break; }
    sleep 0.5
  done
  ash cmd statusbar collapse >/dev/null
  if (( ok )); then check "answer from the call notification" 1 ""
  else
    check "answer from the call notification" 0 "(no Answer in the notification shade$(dark_note))"
    sleep 1; snap && only_test_calls && tap --pkg $APP str:answer || return 1   # the call screen's, for the next steps
  fi

  name="call screen: Mute, Keypad, route, Hold, End, duration"
  if seen 6 Mute=str:call_mute Keypad=str:call_keypad route=str:speaker,str:call_route_phone,str:call_route_bluetooth,str:call_route_headset \
      Hold=str:call_hold,str:call_resume End=str:end_call duration=dur; then check "$name" 1 ""
  else
    check "$name" 0 "(missing: $ui_missing)"
    [[ $ui_missing == *Mute* || $ui_missing == *End* ]] && return 1
  fi
  d1=$(aui duration "$ui_dir/ui.xml"); sleep 2; snap; d2=$(aui duration "$ui_dir/ui.xml")
  check "call screen: duration runs" "$([[ -n $d1 && -n $d2 && $d2 -gt $d1 ]] && echo 1 || echo 0)" "(${d1:-?} s, then ${d2:-?} s)"

  # Mute on, then off again: what Telecom says (its call events or a state line; "unknown" when it says neither).
  ash dumpsys telecom >"$ui_dir/t0.txt"
  ok=0
  snap && tap --pkg $APP str:call_mute && ok=1; sleep 1
  ash dumpsys telecom >"$ui_dir/t1.txt"
  t=$(aui mute "$ui_dir/t0.txt" "$ui_dir/t1.txt"); on=${t%% *}; on_src=${t#* }
  snap && tap --pkg $APP str:call_mute || ok=0; sleep 1
  ash dumpsys telecom >"$ui_dir/t2.txt"
  t=$(aui mute "$ui_dir/t1.txt" "$ui_dir/t2.txt"); st=${t%% *}; src=${t#* }
  rm -f "$ui_dir"/t[012].txt
  if (( ! ok )); then check "call screen: Mute" 0 "(no Mute button to tap$(dark_note))"
  elif [[ $on == off || $st == on ]]; then check "call screen: Mute" 0 "(Telecom's mute after two taps: $on, then $st)"
  elif [[ $on == on && $st == off ]]; then check "call screen: Mute" 1 "(Telecom's mute on, then off: $on_src)"
  elif [[ $on == unknown && $st == unknown ]]; then check "call screen: Mute" 1 "(Telecom's mute unknown: $src)"
  else check "call screen: Mute" 1 "(Telecom's mute $on, then $st: $on_src, then $src)"
  fi

  # Keypad: "1" sends Telecom's playDtmfTone within 2 s; Hide brings the buttons back.
  name="call screen: keypad tone, Hide"
  snap && tap --pkg $APP str:call_keypad
  if seen 3 1=text:1 Hide=str:call_keypad_hide; then
    t=$(ash date +%s)
    tap --pkg $APP text:1
    deadline=$((SECONDS + 3))
    while :; do
      n=$(adb logcat -d -T "$t.000" 2>/dev/null | grep -ci playDtmfTone)
      (( n > 0 || SECONDS >= deadline )) && break
      sleep 0.3
    done
    snap && tap --pkg $APP str:call_keypad_hide
    if (( n == 0 )); then check "$name" 0 "(no playDtmfTone in logcat within 2 s)"
    elif seen 3 Mute=str:call_mute; then check "$name" 1 "(playDtmfTone logged)"
    else check "$name" 0 "(after Hide, missing: $ui_missing)"
    fi
  else
    check "$name" 0 "(keypad missing: $ui_missing)"
    tap --pkg $APP str:call_keypad_hide
  fi

  # Call waiting: a second test call while the first is active.
  only_test_calls || { check "call waiting" 0 "(a call that is not a test call is up)"; return 1; }
  out=$(dbg fake_incoming +10000000002)
  [[ $out == ringing* ]] || { check "call waiting: second test call rings" 0 "(${out:-no answer from the app})"; return 1; }
  ui_made=2
  name="call waiting: Decline, Hold and answer, End and answer"
  if seen 6 Decline=str:decline "Hold and answer=str:call_hold_answer" "End and answer=str:call_end_answer"; then check "$name" 1 ""
  else check "$name" 0 "(missing: $ui_missing)"; return 1
  fi
  name="call waiting: Hold and answer (On hold, Swap)"
  only_test_calls && tap --pkg $APP str:call_hold_answer
  if seen 6 "On hold=sub:call_holding" Swap=str:call_swap; then check "$name" 1 ""
  else check "$name" 0 "(missing: $ui_missing)"; return 1
  fi
  # Swap: Telecom's active call must change. Both test calls show the same name and the screen's texts only differ in
  # the running durations, so the screen alone cannot tell the two calls apart.
  ash dumpsys telecom >"$ui_dir/telecom.txt"; a1=$(aui active "$ui_dir/telecom.txt")
  only_test_calls && tap --pkg $APP str:call_swap
  ok=0; a2=""; deadline=$((SECONDS + 5))
  while (( SECONDS < deadline )); do
    sleep 0.5
    ash dumpsys telecom >"$ui_dir/telecom.txt"; a2=$(aui active "$ui_dir/telecom.txt")
    [[ -n $a1 && -n $a2 && $a2 != "$a1" ]] || continue
    snap && aui missing "$ui_dir/ui.xml" --pkg $APP "On hold=sub:call_holding" Swap=str:call_swap >/dev/null && { ok=1; break; }
  done
  rm -f "$ui_dir/telecom.txt"
  check "call waiting: Swap (the calls change places, one stays on hold)" $ok \
    "$( (( ok )) && echo "(Telecom's active call changed)" || echo "(Telecom's active call: ${a1:-none}, then ${a2:-none})")"

  # End both: the newest by the hook (it ends only that one), the other with the screen's End.
  dbg fake_end >/dev/null
  wait_calls 1 4
  for n in 1 2 3; do
    [[ $(calls_now) == 0 ]] && break
    only_test_calls || break
    snap && tap --pkg $APP str:end_call; sleep 1.5
  done
  ok=0; deadline=$((SECONDS + 8))
  while :; do
    ash dumpsys telecom >"$ui_dir/telecom.txt"; t=$(aui telecom "$ui_dir/telecom.txt"); n=$(calls_now)
    ash dumpsys notification >"$ui_dir/notif.txt"; nf=$(aui notif "$ui_dir/notif.txt")
    [[ $t == calls=[0?]\ * && $n == 0 && $nf != present ]] && { ok=1; break; }
    (( SECONDS >= deadline )) && break
    sleep 1
  done
  rm -f "$ui_dir/notif.txt"
  check "both calls ended (Telecom's mCalls empty, Tether 0 calls, no call notification)" $ok \
    "(Telecom ${t%% *}, Tether calls=${n:-?}, call notification $nf)"
  return 0
}

ui_dialer() {
  local i=0 ok=0 sz w h sims rows_n name="dial pad from the main screen"
  ash am start -n $APP/app.tether.ui.MainActivity >/dev/null
  sz=$(ash wm size | grep -oE '[0-9]+x[0-9]+' | tail -1); w=${sz%x*}; h=${sz#*x}
  while (( i++ < 4 )); do
    sleep 1
    snap && tap --pkg $APP str:main_phone && { ok=1; break; }
    # Not on screen: scroll back to the top (the button is the first one under the title).
    [[ -n $sz ]] && adb shell input swipe $((w / 2)) $((h * 3 / 10)) $((w / 2)) $((h * 8 / 10)) 300
  done
  if (( ! ok )); then check "$name" 0 "(no Keypad and recent calls button$(dark_note))"
  elif seen 5 0=text:0 1=text:1 2=text:2 3=text:3 4=text:4 5=text:5 6=text:6 7=text:7 8=text:8 9=text:9; then
    sims=$(aui count "$ui_dir/ui.xml" --pkg $APP fmt:dial_on_sim); rows_n=$(aui rows "$ui_dir/ui.xml")
    if (( sims > 0 )); then check "$name" 1 "(digits 0-9, $sims \"Call ·\" SIM buttons, $rows_n recent-call rows on screen)"
    elif (( $(aui count "$ui_dir/ui.xml" --pkg $APP str:dial) > 0 )); then
      check "$name" 1 "(digits 0-9, one plain Call button: a single SIM; $rows_n recent-call rows on screen)"
    else check "$name" 0 "(digits shown, but no Call button)"
    fi
  else check "$name" 0 "(missing digits: $ui_missing)"
  fi
  ash input keyevent KEYCODE_HOME >/dev/null
}

ui_run() {
  local awake locked t
  ui_dir=$(mktemp -d)
  ash dumpsys power >"$ui_dir/power.txt"; ash dumpsys window >"$ui_dir/window.txt"
  t=$(aui screen "$ui_dir/power.txt" "$ui_dir/window.txt"); awake=${t%% *}; locked=${t#* }
  [[ $t == *' '* ]] || { awake=unknown; locked=unknown; }
  rm -f "$ui_dir/power.txt" "$ui_dir/window.txt"
  [[ $awake == asleep ]] && { skip_ui "(the screen is off: turn it on, unlock the phone and run --ui again)"; return 0; }
  [[ $locked == locked ]] && { skip_ui "(the phone is locked: unlock it and run --ui again; this script never unlocks it)"; return 0; }
  [[ $awake == unknown || $locked == unknown ]] && print "  note: screen state not readable (screen $awake, $locked): going on"
  [[ $(calls_now) == 0 ]] || { skip_ui "(a call is in progress on the phone)"; return 0; }
  dbg only none >/dev/null; ui_only=1
  ui_calls
  end_test_calls
  ui_dialer
}

if (( ui )); then
  # adb here talks to the phone dbg.sh picks (tools/lib.sh: ANDROID_SERIAL, TETHER_ANDROID_SERIAL or the only one).
  ANDROID_SERIAL=$(sh -c '. ./tools/lib.sh && pick_android && printf %s "$ANDROID_SERIAL"' tools/device-test.sh) || exit 1
  export ANDROID_SERIAL
  # Always undone, however the script ends: dbg only off, leftover test calls, the shade, /sdcard/ui.xml.
  trap ui_cleanup EXIT
  trap 'ui_cleanup; exit 130' INT TERM
  ui_run
  ui_cleanup
fi

if (( iphone )); then
  dev=$(grep -E '^TETHER_IOS_DEVICE=' tools/local.env 2>/dev/null | cut -d= -f2- | tr -d '"')
  bid=$(grep -E '^TETHER_BUNDLE_ID' ios/Config/Local.xcconfig 2>/dev/null | sed 's/.*= *//;s/ //g')
  if [[ -z $dev || -z $bid ]]; then
    check "iPhone test call" 0 "(set TETHER_IOS_DEVICE in tools/local.env and TETHER_BUNDLE_ID in ios/Config/Local.xcconfig)"
  else
    log=$(mktemp)
    (timeout $((secs + 50)) xcrun devicectl device process launch --console --device "$dev" --terminate-existing "$bid" \
      -- -TetherAutoAnswer -TetherAutoHangup $secs >"$log" 2>&1 &)
    for i in {1..40}; do sleep 1; dbg state | grep -q '"link_up":true' && break; done
    sleep 3
    dbg fake_incoming ring-iphone +10000000001 >/dev/null
    sleep $((secs + 9))
    [[ $(dbg state | grep -oE '"calls":[0-9]+' | cut -d: -f2) != 0 ]] && dbg fake_end >/dev/null
    line=$(dbg linklog 8 | tr '|' '\n' | grep 'call audio: down [0-9]* frames' | tail -1)
    down=$(print -- "$line" | grep -oE 'down [0-9]+ frames' | grep -oE '[0-9]+'); up=$(print -- "$line" | grep -oE 'up [0-9]+ frames' | grep -oE '[0-9]+')
    dropped=$(print -- "$line" | grep -oE 'uplink dropped [0-9]+' | grep -oE '[0-9]+$')
    heard=$(grep -oE 'playout delay [0-9]+ ms[^,]*|concealed [0-9]+ ms' "$log" | head -2 | tr '\n' ' ')
    check "iPhone test call (audio both ways)" $([[ -n $down && -n $up && $up -ge $((secs * 40)) && ${dropped:-0} -le $((up / 50)) ]] && echo 1 || echo 0) \
      "down ${down:-?} up ${up:-?} uplink dropped ${dropped:-?}; iPhone: ${heard:-no console output}"
    rm -f "$log"
  fi
fi

dbg only off >/dev/null
print
if (( ${#failed} )); then print "FAILED: ${(j:, :)failed}"; exit 1; fi
print "All device checks passed."
