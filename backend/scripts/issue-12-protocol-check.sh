#!/usr/bin/env bash
# issue #12 协议级验收（D1–D4）：用 curl 直接打数据面，验证 slot 删除后「立即不可见 + 重建开新版本」。
#
# 用法（应用已启动、已有合法 bearer token）：
#   SLOTSYNC_TOKEN='...' SLOTSYNC_CID='c1' ./scripts/issue-12-protocol-check.sh
#
# 可选：SLOTSYNC_BASE_URL（默认 http://127.0.0.1:8080）、SLOTSYNC_SID（默认 issue12-probe）。
# token 需要 client:<cid>:read 与 client:<cid>:write 两个 scope。
set -euo pipefail

BASE="${SLOTSYNC_BASE_URL:-http://127.0.0.1:8080}"
CID="${SLOTSYNC_CID:?set SLOTSYNC_CID to an existing cid}"
SID="${SLOTSYNC_SID:-issue12-probe}"
: "${SLOTSYNC_TOKEN:?set SLOTSYNC_TOKEN to a bearer token with client:${CID}:read/write}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PASS=0
FAIL=0

pass() { PASS=$((PASS + 1)); printf '  ok   %s\n' "$*"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL %s\n' "$*" >&2; }

# request <method> <path> <body-out> [curl args...] -> 打印状态码
request() {
  local method="$1" path="$2" body="$3"
  shift 3
  curl -sS -o "$body" -w '%{http_code}' -X "$method" \
    -H "Authorization: Bearer ${SLOTSYNC_TOKEN}" \
    -H 'Content-Type: application/octet-stream' \
    "$@" "${BASE}${path}"
}

expect() {
  local actual="$1" expected="$2" what="$3"
  if [ "$actual" = "$expected" ]; then pass "$what ($actual)"; else fail "$what: expected $expected, got $actual"; fi
}

version_of() {
  sed -n 's/.*"version"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$1" | head -n1
}

incarnation_of() {
  sed -n 's/.*"incarnation"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$1" | head -n1
}

PATH_SLOT="/dp/v1/clients/${CID}/slots/${SID}"
PATH_LIST="/dp/v1/clients/${CID}/slots?start=0&end=100"

printf 'issue #12 protocol check: %s cid=%s sid=%s\n' "$BASE" "$CID" "$SID"

# D1：首次写 → 读回（ETag = "<incarnation>:<version>"）
status="$(request PUT "$PATH_SLOT" "$WORK/put1" --data-binary 'old-value')"
expect "$status" 200 "D1 PUT first write"
status="$(curl -sS -D "$WORK/get1.headers" -o "$WORK/get1.body" -w '%{http_code}' \
  -H "Authorization: Bearer ${SLOTSYNC_TOKEN}" "${BASE}${PATH_SLOT}")"
expect "$status" 200 "D1 GET current value"
if [ "$(cat "$WORK/get1.body")" = 'old-value' ]; then pass 'D1 body round-trips'; else fail 'D1 body mismatch'; fi
first_version="$(version_of "$WORK/put1")"
first_incarnation="$(incarnation_of "$WORK/put1")"
etag="$(sed -n 's/^[Ee][Tt][Aa][Gg]:[[:space:]]*//p' "$WORK/get1.headers" | tr -d '"\r' | head -n1)"
if [ -n "$first_version" ] && [ -n "$first_incarnation" ] && [ "$etag" = "${first_incarnation}:${first_version}" ]; then
  pass "D1 ETag equals incarnation:version ($etag)"
else
  fail "D1 ETag mismatch: version='$first_version' incarnation='$first_incarnation' etag='$etag'"
fi
status="$(curl -sS -o /dev/null -w '%{http_code}' \
  -H "Authorization: Bearer ${SLOTSYNC_TOKEN}" \
  -H "If-None-Match: ${etag}" "${BASE}${PATH_SLOT}")"
expect "$status" 304 "D1 conditional GET (If-None-Match)"

# D2：删除 → 立即 404 / 列表 0（retire 提交后读路径看不到）
status="$(request DELETE "$PATH_SLOT" "$WORK/delete")"
expect "$status" 204 "D2 DELETE slot"
status="$(request GET "$PATH_SLOT" "$WORK/get2")"
expect "$status" 404 "D2 GET after delete"
if grep -q 'slot_not_found' "$WORK/get2"; then pass 'D2 error code slot_not_found'; else fail 'D2 missing slot_not_found'; fi
status="$(request GET "$PATH_LIST" "$WORK/list2")"
expect "$status" 200 "D2 LIST after delete"
if grep -q "\"sid\":\"${SID}\"" "$WORK/list2"; then
  fail 'D2 deleted slot still appears in the list'
else
  pass 'D2 deleted slot is not listed'
fi

# D3：删除后重建 → 新 incarnation，版本号从 1 重新开始，旧值不可见
status="$(request PUT "$PATH_SLOT" "$WORK/put3" --data-binary 'new-value')"
expect "$status" 200 "D3 PUT after delete"
second_version="$(version_of "$WORK/put3")"
second_incarnation="$(incarnation_of "$WORK/put3")"
if [ "$second_version" = '1' ]; then
  pass 'D3 rebuilt version starts at 1'
else
  fail "D3 rebuilt version is not 1: '$second_version'"
fi
if [ -n "$first_incarnation" ] && [ -n "$second_incarnation" ] && [ "$second_incarnation" -gt "$first_incarnation" ]; then
  pass "D3 rebuilt incarnation is fresh ($first_incarnation -> $second_incarnation)"
else
  fail "D3 incarnation did not advance: '$first_incarnation' -> '$second_incarnation'"
fi
status="$(request GET "$PATH_SLOT" "$WORK/get3")"
expect "$status" 200 "D3 GET rebuilt value"
if [ "$(cat "$WORK/get3")" = 'new-value' ]; then pass 'D3 rebuilt body is new value'; else fail 'D3 rebuilt body mismatch'; fi
if [ -n "$etag" ] && [ "$etag" = "${second_incarnation}:${second_version}" ]; then
  fail 'D3 ETag reused the old version token'
else
  pass 'D3 ETag moved to the new incarnation'
fi

# D4：未知 slot 是 404 slot_not_found，DELETE 幂等 204；不存在的 cid 在授权层就是 403
# （token 的 scope 只覆盖自己的 cid），不会泄漏「这个 cid 是否存在」。
UNKNOWN_SID="${SID}-missing-$$"
status="$(request GET "/dp/v1/clients/${CID}/slots/${UNKNOWN_SID}" "$WORK/unknown-get")"
expect "$status" 404 "D4 GET unknown sid"
if grep -q 'slot_not_found' "$WORK/unknown-get"; then pass 'D4 error code slot_not_found'; else fail 'D4 missing slot_not_found'; fi
status="$(request DELETE "/dp/v1/clients/${CID}/slots/${UNKNOWN_SID}" "$WORK/unknown-delete")"
expect "$status" 204 "D4 DELETE unknown sid is idempotent"
status="$(request GET "$PATH_LIST" "$WORK/list4")"
if grep -q "\"sid\":\"${SID}\"" "$WORK/list4"; then
  pass 'D4 unknown delete did not touch live data'
else
  fail 'D4 live slot disappeared'
fi
GHOST="issue12-ghost-$$"
status="$(request GET "/dp/v1/clients/${GHOST}/slots/s1" "$WORK/ghost-get")"
expect "$status" 403 "D4 foreign cid is rejected by cid scope"

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
