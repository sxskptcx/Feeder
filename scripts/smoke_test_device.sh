#!/usr/bin/env bash
# Feeder v0.1.0 non-destructive device smoke test.
# Read-only device/app inspection + adb logcat assertions.
# Never prints or dumps cookies, headers, session prefs or secrets.
set -u

PKG="com.example.feeder"
EXPECTED_VERSION="0.1.0"
EXPECTED_YTDLP="2026.12.12"
FAILS=0
PASSES=0

pass() { PASSES=$((PASSES + 1)); echo "PASS: $1"; }
fail() { FAILS=$((FAILS + 1)); echo "FAIL: $1"; }
info() { echo "INFO: $1"; }

if ! command -v adb >/dev/null 2>&1; then
  echo "FAIL: adb not found"
  exit 2
fi
STATE=$(adb get-state 2>/dev/null || true)
if [ "$STATE" = "device" ]; then
  SERIAL=$(adb get-serialno 2>/dev/null | tr -d '\r')
  pass "adb connected (serial=$SERIAL)"
else
  fail "adb device not connected/authorized (state=$STATE)"
  echo "SUMMARY: passes=$PASSES fails=$FAILS"
  exit 1
fi

# 1. Installed package version metadata
PKGDUMP=$(adb shell dumpsys package "$PKG" 2>/dev/null || true)
VNAME=$(printf '%s\n' "$PKGDUMP" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -1 | tr -d '\r')
VCODE=$(printf '%s\n' "$PKGDUMP" | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1 | tr -d '\r')
if [ "$VNAME" = "$EXPECTED_VERSION" ]; then
  pass "installed versionName=$VNAME"
else
  fail "installed versionName='$VNAME' expected=$EXPECTED_VERSION"
fi
if [ "$VCODE" = "3" ]; then
  pass "installed versionCode=$VCODE"
else
  fail "installed versionCode='$VCODE' expected=3"
fi

# 2. Bundled yt-dlp version (preferences metadata only)
YTDLP_XML=$(adb shell "run-as $PKG cat shared_prefs/youtubedl-android.xml" 2>/dev/null | tr -d '\r' || true)
if printf '%s' "$YTDLP_XML" | grep -q "dlpVersion\" value=\"$EXPECTED_YTDLP\"" ; then
  pass "youtubedl-android dlpVersion=$EXPECTED_YTDLP"
elif printf '%s' "$YTDLP_XML" | grep -q "$EXPECTED_YTDLP"; then
  pass "youtubedl-android records $EXPECTED_YTDLP"
else
  fail "youtubedl-android version $EXPECTED_YTDLP not found in prefs"
fi

# 3. Pool counts by source from feed_candidates.json (read-only; never logs tokens)
CAND_JSON=$(adb exec-out run-as "$PKG" cat files/feeder_storage/feed_candidates.json 2>/dev/null | tr -d '\r' || true)
POOL_REPORT=$(printf '%s' "$CAND_JSON" | python3 -c '
import json, sys, collections
raw = sys.stdin.read()
try:
    env = json.loads(raw)
    payload = json.loads(env.get("payload", "{}"))
    rows = payload if isinstance(payload, list) else payload.get("items", payload.get("candidates", []))
    if not isinstance(rows, list):
        rows = []
    total = len(rows)
    active = [r for r in rows if isinstance(r, dict) and not r.get("played") and not r.get("rejected")]
    counts = collections.Counter(str(r.get("source", "?")).upper() for r in active)
    rejected = sum(1 for r in rows if isinstance(r, dict) and r.get("rejected"))
    played = sum(1 for r in rows if isinstance(r, dict) and r.get("played"))
    parts = " ".join(f"{k}={counts.get(k,0)}" for k in ["REDDIT","YOUTUBE","TIKTOK","INSTAGRAM","X"])
    print(f"OK total={total} active={len(active)} played={played} rejected={rejected} {parts}")
except Exception as e:
    print("ERR " + type(e).__name__)
')
if printf '%s' "$POOL_REPORT" | grep -q "^OK "; then
  pass "pool counts $(printf '%s' "$POOL_REPORT" | cut -c4-)"
else
  fail "pool counts unreadable ($POOL_REPORT)"
fi

# 4. Logcat assertions (current buffer; app tags only for secret scan)
LOGCAT=$(adb logcat -d -v brief 2>/dev/null | tr -d '\r' || true)
for marker in "ENGINE_SCOPE" "ENGINE_FUNNEL" "open discovery pool" "Fill finished" "PLAYING pageUrl="; do
  if printf '%s\n' "$LOGCAT" | grep -qF "$marker"; then
    pass "logcat contains '$marker'"
  else
    fail "logcat missing '$marker'"
  fi
done

# Secret leakage guard across all app-related log lines (no real cookie values exist in logs).
LEAK_PATTERN='(sessionid=[A-Za-z0-9%_-]{6,}|ds_user_id=[0-9]{2,}|csrftoken=[A-Za-z0-9%_-]{6,}|X-IG-WWW-Claim:[[:space:]]*[A-Za-z0-9]|Cookie:[[:space:]]*[A-Za-z0-9_-]+=|Authorization:[[:space:]]*Bearer[[:space:]]+[A-Za-z0-9])'
LEAKS=$(printf '%s\n' "$LOGCAT" | grep -E "$LEAK_PATTERN" | grep -vE 'cookies=[a-z_,]+|redacted|REDACTED' | head -5 || true)
if [ -z "$LEAKS" ]; then
  pass "zero raw cookie/header leakage in logcat"
else
  fail "raw cookie/header-like pattern detected in logcat (values suppressed)"
fi

# 5. Crash / OOM checks for this app
FATALS=$(printf '%s\n' "$LOGCAT" | grep -c "FATAL EXCEPTION" || true)
if [ "$FATALS" -eq 0 ]; then
  pass "zero FATAL EXCEPTION in logcat"
else
  fail "FATAL EXCEPTION count=$FATALS"
fi
OOMS=$(printf '%s\n' "$LOGCAT" | grep -c "OutOfMemoryError" || true)
if [ "$OOMS" -eq 0 ]; then
  pass "zero OutOfMemoryError in logcat"
else
  fail "OutOfMemoryError count=$OOMS"
fi

echo "SUMMARY: passes=$PASSES fails=$FAILS"
[ "$FAILS" -eq 0 ]
