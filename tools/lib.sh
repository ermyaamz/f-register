# Shared by the tools scripts (POSIX sh). Loads tools/local.env (git-ignored, see local.env.example) and picks the
# Android phone: ANDROID_SERIAL / TETHER_ANDROID_SERIAL if set, else the only device adb sees. A phone named by its USB
# serial but not on the cable is used over Wi-Fi when adb can reach it there (android_over_wifi).
TOOLS_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ -f "$TOOLS_DIR/local.env" ] && . "$TOOLS_DIR/local.env"

# Prints the ip:port of the phone with USB serial $1 when adb reaches it over Wi-Fi, else nothing: a network device
# adb already has, else one the phone announces on the network (mDNS) and adb can connect to. TCP debugging
# (`adb tcpip 5555`, the app's "TCP debugging") needs no new pairing; Wireless debugging needs this Mac paired once
# (`adb pair`, the code shown on the phone). The serial is checked, so another device on the network is never taken.
android_over_wifi() {
  # The address that worked last time first: phones do not always answer mDNS (seen on the A54, 2026-12-05).
  last="$TOOLS_DIR/out/android-wifi-$1"
  [ -s "$last" ] && adb connect "$(cat "$last")" >/dev/null 2>&1
  for addr in $(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device" && $1 ~ /:/ { print $1 }'); do
    [ "$(adb -s "$addr" shell getprop ro.serialno 2>/dev/null | tr -d '\r')" = "$1" ] && { echo "$addr"; return; }
  done
  for kind in _adb._tcp _adb-tls-connect._tcp; do
    addr=$(adb mdns services 2>/dev/null | awk -v s="adb-$1-" -v k="$kind" 'index($1, s) == 1 && $2 == k { print $3; exit }')
    [ -n "$addr" ] || continue
    adb connect "$addr" >/dev/null 2>&1
    # A fresh connection is "offline" for a moment before it answers.
    for _ in 1 2 3 4 5; do
      [ "$(adb -s "$addr" shell getprop ro.serialno 2>/dev/null | tr -d '\r')" = "$1" ] && { echo "$addr"; return; }
      sleep 1
    done
  done
}

pick_android() {
  [ -z "$ANDROID_SERIAL" ] && [ -n "$TETHER_ANDROID_SERIAL" ] && ANDROID_SERIAL=$TETHER_ANDROID_SERIAL
  # Named but not on the cable: the same phone over Wi-Fi, if adb reaches it there.
  if [ -n "$ANDROID_SERIAL" ] && [ "$(adb -s "$ANDROID_SERIAL" get-state 2>/dev/null)" != device ]; then
    wifi=$(android_over_wifi "$ANDROID_SERIAL")
    if [ -n "$wifi" ]; then
      echo "Android phone over Wi-Fi ($wifi)" >&2; ANDROID_SERIAL=$wifi
      mkdir -p "$TOOLS_DIR/out" && printf '%s\n' "$wifi" > "$TOOLS_DIR/out/android-wifi-$TETHER_ANDROID_SERIAL" 2>/dev/null
    fi
  fi
  if [ -z "$ANDROID_SERIAL" ]; then
    devs=$(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')
    n=$(printf '%s\n' "$devs" | grep -c .)
    if [ "$n" -eq 0 ]; then
      echo "No Android phone found by adb. Connect it with USB debugging on (docs/BUILD.md)." >&2; exit 1
    elif [ "$n" -gt 1 ]; then
      echo "Several Android devices are connected; choose one with ANDROID_SERIAL=<serial> or" >&2
      echo "TETHER_ANDROID_SERIAL in tools/local.env:" >&2
      printf '  %s\n' $devs >&2; exit 1
    fi
    ANDROID_SERIAL=$devs
  fi
  export ANDROID_SERIAL
}
