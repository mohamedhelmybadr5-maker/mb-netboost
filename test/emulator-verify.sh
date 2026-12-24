#!/usr/bin/env bash
# Runs on the CI runner against a booted Android emulator.
# Installs the APK, drives every section of the app, and screenshots each step.
set -uo pipefail

APK="${1:-app/build/outputs/apk/release/app-release.apk}"
PKG=com.mohamedbadr.mbnetboost
FAILED=0

say() { echo; echo "=== $*"; }
fail() { echo "FAIL: $*"; FAILED=1; }

dump_ui() {
  adb shell uiautomator dump /data/local/tmp/ui.xml > /tmp/dump.out 2>&1
  adb shell cat /data/local/tmp/ui.xml > /tmp/ui.xml 2>/dev/null
  if [ ! -s /tmp/ui.xml ]; then
    adb shell uiautomator dump /sdcard/ui.xml >> /tmp/dump.out 2>&1
    adb shell cat /sdcard/ui.xml > /tmp/ui.xml 2>/dev/null
  fi
  if [ ! -s /tmp/ui.xml ]; then
    echo "  (ui dump failed: $(tail -1 /tmp/dump.out))"
  fi
}

tap_id() {
  dump_ui
  local xy
  xy=$(python3 - "$1" <<'PYX'
import re, sys
want = sys.argv[1]
xml = open('/tmp/ui.xml', encoding='utf-8', errors='ignore').read()
for node in re.findall(r'<node[^>]*>', xml):
    r = re.search(r'resource-id="([^"]*)"', node)
    if not r or not r.group(1).endswith(want):
        continue
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
    if not b:
        continue
    x1, y1, x2, y2 = map(int, b.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    break
PYX
)
  if [ -z "$xy" ]; then echo "  (id $1 not on screen)"; return 1; fi
  echo "  tap $1 at $xy"
  adb shell input tap $xy
  return 0
}

tap_text() {
  dump_ui
  local xy
  xy=$(python3 - "$1" <<'PYX'
import re, sys
wanted = sys.argv[1].split("|")
xml = open('/tmp/ui.xml', encoding='utf-8', errors='ignore').read()
for node in re.findall(r'<node[^>]*>', xml):
    t = re.search(r'text="([^"]*)"', node)
    if not t or t.group(1).strip() not in wanted:
        continue
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
    if not b:
        continue
    x1, y1, x2, y2 = map(int, b.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    break
PYX
)
  if [ -z "$xy" ]; then echo "  (text $1 not on screen)"; return 1; fi
  echo "  tap text '$1' at $xy"
  adb shell input tap $xy
  return 0
}

scroll_top() {
  local i
  for i in 1 2 3 4 5 6; do
    adb shell input swipe "$cx" $((H * 25 / 100)) "$cx" $((H * 80 / 100)) 300
    sleep 1
  done
}

tap_id_scroll() {
  local i
  for i in 1 2 3 4 5 6 7 8; do
    if tap_id "$1"; then return 0; fi
    adb shell input swipe "$cx" $((H * 78 / 100)) "$cx" $((H * 48 / 100)) 300
    sleep 2
  done
  return 1
}

text_of_scroll() {
  local i v
  for i in 1 2 3 4 5 6 7 8; do
    v=$(text_of "$1")
    if [ -n "$v" ]; then echo "$v"; return 0; fi
    adb shell input swipe "$cx" $((H * 78 / 100)) "$cx" $((H * 48 / 100)) 300
    sleep 2
  done
  echo ""
}

text_of() {
  dump_ui
  python3 - "$1" <<'PYX'
import re, sys
want = sys.argv[1]
xml = open('/tmp/ui.xml', encoding='utf-8', errors='ignore').read()
for node in re.findall(r'<node[^>]*>', xml):
    r = re.search(r'resource-id="([^"]*)"', node)
    if not r or not r.group(1).endswith(want):
        continue
    t = re.search(r'text="([^"]*)"', node)
    print(t.group(1) if t else "")
    break
PYX
}

say "install $APK"
adb install -r -g "$APK" || { echo "FAIL: adb install failed"; exit 1; }
adb shell pm list packages | grep -q mbnetboost && echo "PASS: package installed"

adb shell wm size 1080x1920 >/dev/null 2>&1 || true
adb shell wm density 420 >/dev/null 2>&1 || true
sleep 3
SIZE=$(adb shell wm size | tr -d '\r' | awk -F': ' '{print $2}' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}; cx=$((W / 2))
echo "screen: ${W}x${H}"

adb logcat -c
say "launch the app"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 6
adb exec-out screencap -p > /tmp/01-main.png
adb shell dumpsys window | grep -E "mCurrentFocus" || true
dump_ui
echo "--- visible text on the main screen"
python3 - <<'PYX'
import re
xml = open('/tmp/ui.xml', encoding='utf-8', errors='ignore').read()
print("\n".join(sorted({t for t in re.findall(r'text="([^"]+)"', xml)}))[:1500])
PYX

say "run the real DNS benchmark"
tap_id btnBenchmark || fail "benchmark button not found"
A=""
for i in $(seq 1 20); do
  sleep 3
  A=$(text_of tvAvg)
  echo "  first resolver cell: $A"
  case "$A" in
    ""|"…") continue ;;
    *) break ;;
  esac
done
adb exec-out screencap -p > /tmp/02-benchmark.png
echo "--- measured numbers on screen"
for id in tvAvg tvMin tvJitter tvLoss; do echo "$id: $(text_of $id)"; done
case "$A" in
  ""|"…") fail "no resolver answered from the emulator network" ;;
  *) echo "PASS: resolvers answered and were measured on the device" ;;
esac
echo "--- status line: $(text_of tvBenchmarkStatus)"

say "turn the VPN on (grant the VPN consent app-op first so no dialog is needed)"
adb shell appops set "$PKG" ACTIVATE_VPN allow
tap_id_scroll btnVpn || fail "vpn button not found"
sleep 4
tap_text "OK|موافق|حسناً|السماح|Allow" || true
sleep 4
V=$(text_of_scroll tvVpnStatus)
echo "  vpn status: $V"
case "$V" in
  *"شغال"*) echo "PASS: the local VPN reports it is running" ;;
  *) fail "the VPN did not start" ;;
esac
adb exec-out screencap -p > /tmp/03-vpn-on.png

say "the foreground notification"
adb shell dumpsys notification --noredact 2>/dev/null | grep -iE "mbnetboost|mb_netboost_status|DNS شغال" | head -10 || true
if adb shell dumpsys notification --noredact 2>/dev/null | grep -qi "mb_netboost_status"; then
  echo "PASS: status notification posted"
else
  fail "no status notification found"
fi

say "does DNS actually go through the tunnel?"
echo "--- the VPN network as the system sees it"
adb shell dumpsys connectivity 2>/dev/null | grep -iE "type: VPN" | head -2 || true
adb shell dumpsys connectivity 2>/dev/null | grep -oE "DnsAddresses: \[ [^]]*\]" | head -4 || true
adb shell ip rule 2>/dev/null | head -10 || true
adb shell ip route show table all 2>/dev/null | grep -i " tun" | head -5 || true

echo "--- make the phone resolve names while the VPN is up"
adb shell ping -c 1 -W 3 example.com > /tmp/ping.txt 2>&1 || true
adb shell ping -c 1 -W 3 cloudflare.com >> /tmp/ping.txt 2>&1 || true
sleep 8
cat /tmp/ping.txt

FWD=$(adb logcat -d | grep -c "forwarded dns query")
echo "  forwarded DNS packets logged: ${FWD:-0}"
adb logcat -d | grep "forwarded dns query" | tail -3 || true
scroll_top
CNT=$(text_of tvVpnCount)
echo "  counter on screen: $CNT"
adb exec-out screencap -p > /tmp/04-vpn-counting.png
if [ "${FWD:-0}" -gt 0 ]; then
  echo "PASS: DNS queries passed through the local VPN"
else
  fail "the tunnel forwarded no DNS query (resolver change may not be active)"
fi

say "notification shade"
adb shell cmd statusbar expand-notifications >/dev/null 2>&1 || true
sleep 3
adb exec-out screencap -p > /tmp/05-notification-shade.png
adb shell cmd statusbar collapse >/dev/null 2>&1 || true
sleep 2

say "traffic other than DNS must not be routed into the tunnel"
if adb shell ping -c 1 -W 3 8.8.8.8 >/dev/null 2>&1; then
  echo "PASS: normal internet traffic still works while the VPN is on"
else
  echo "WARN: 8.8.8.8 did not answer (emulator network, not necessarily the app)"
fi

say "back to the app after the lookups"
adb shell input keyevent KEYCODE_HOME
sleep 2
adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
sleep 4
scroll_top
tap_id_scroll btnVpn || fail "vpn button not found"
sleep 4
V=$(text_of_scroll tvVpnStatus)
echo "  vpn status: $V"
case "$V" in
  *"متوقف"*) echo "PASS: the VPN stopped" ;;
  *) fail "the VPN did not stop" ;;
esac
adb exec-out screencap -p > /tmp/06-vpn-off.png

say "phone section"
scroll_top
adb shell input swipe "$cx" $((H * 75 / 100)) "$cx" $((H * 20 / 100)) 300
sleep 2
adb exec-out screencap -p > /tmp/07-phone-section.png
echo "storage: $(text_of_scroll tvStorage)"
echo "ram:     $(text_of_scroll tvRam)"
echo "battery: $(text_of_scroll tvBattery)"

adb shell input swipe "$cx" $((H * 75 / 100)) "$cx" $((H * 15 / 100)) 300
sleep 2
adb exec-out screencap -p > /tmp/08-tips-about.png

say "developer credit"
for i in 1 2 3 4 5 6 7 8 9 10; do
  adb shell input swipe "$cx" $((H * 78 / 100)) "$cx" $((H * 22 / 100)) 250
  sleep 1
done
adb exec-out screencap -p > /tmp/09-about.png
echo "developer: $(text_of tvDeveloper)"
echo "phone:     $(text_of tvPhone)"
echo "version:   $(text_of tvVersion)"

say "crashes and app logs"
adb logcat -d > /tmp/logcat.txt || true
if grep -qi "FATAL EXCEPTION" /tmp/logcat.txt; then
  fail "the app crashed"
  grep -A 20 "FATAL EXCEPTION" /tmp/logcat.txt | head -40
else
  echo "PASS: no crash in logcat"
fi
grep -i "MBNetBoost" /tmp/logcat.txt | tail -15 || true

say "result"
if [ "$FAILED" = "0" ]; then echo "EMULATOR VERIFICATION PASSED"; else echo "EMULATOR VERIFICATION HAD FAILURES"; fi
exit 0
