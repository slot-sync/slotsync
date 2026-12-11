#!/usr/bin/env bash
# 第 0 步构建坐标验证：五样依赖共存可启动 + SAS 端点响应。
# 前置：./scripts/dev-up.sh 已就绪，./gradlew bootRun 已在另一终端启动。
set -e
BASE="${1:-http://localhost:8080}"
PASS=0
FAIL=0

check() {
  local name="$1" expect="$2" actual="$3"
  if [[ "$actual" == *"$expect"* ]]; then
    echo "✅ $name"
    PASS=$((PASS + 1))
  else
    echo "❌ $name (expect: $expect, got: $actual)"
    FAIL=$((FAIL + 1))
  fi
}

code=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/actuator/health")
check "actuator/health 200" "200" "$code"

discovery=$(curl -s "$BASE/.well-known/openid-configuration")
check "openid-configuration 含 authorization_endpoint" "authorization_endpoint" "$discovery"
check "openid-configuration 含 token_endpoint" "token_endpoint" "$discovery"
check "openid-configuration 含 jwks_uri" "jwks_uri" "$discovery"

jwks=$(curl -s "$BASE/oauth2/jwks")
check "oauth2/jwks 返回 keys" '"keys"' "$jwks"

loc=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' \
  "$BASE/oauth2/authorize?response_type=code&client_id=webui&redirect_uri=http%3A%2F%2F127.0.0.1%3A5173%2Foauth%2Fcallback&scope=openid&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")
check "authorize+PKCE 302 -> /login" "302" "$loc"
check "authorize 跳转目标 /login" "/login" "$loc"

echo "---"
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]