#!/usr/bin/env bash
# smoke-test.sh — post-deploy functional verification for ratel-platform.
#
# Usage:
#   ./scripts/smoke-test.sh [HOST] [ADMIN_KEY] [CHECK_KEY] [TENANT_ID]
#
# Defaults (local dev):
#   HOST=http://localhost:8081
#   ADMIN_KEY=dev-admin-key
#   CHECK_KEY=dev-check-key-1
#   TENANT_ID=tenant-acme
#
# For staging/production, pass explicit values:
#   ./scripts/smoke-test.sh https://ratel-staging.internal.example.com MY_ADMIN_KEY MY_CHECK_KEY tenant-a
#
# Exit code:
#   0 — all checks passed
#   1 — one or more checks failed
set -euo pipefail

HOST="${1:-http://localhost:8081}"
ADMIN_KEY="${2:-dev-admin-key}"
CHECK_KEY="${3:-dev-check-key-1}"
TENANT_ID="${4:-tenant-acme}"
RULE_ID="smoke-test-$(date +%s)"

PASS=0
FAIL=0
FAILURES=""

check() {
  local name="$1"
  local expected="$2"
  local actual="$3"
  if [ "$actual" = "$expected" ]; then
    echo "  PASS  $name"
    PASS=$((PASS + 1))
  else
    echo "  FAIL  $name (expected '$expected', got '$actual')"
    FAIL=$((FAIL + 1))
    FAILURES="${FAILURES}\n  - $name"
  fi
}

http_status() {
  curl -s -o /dev/null -w "%{http_code}" "$@"
}

json_field() {
  # Minimal jq-free JSON field extractor for portability.
  local field="$1"
  local json="$2"
  echo "$json" | grep -o "\"${field}\":[^,}]*" | head -1 | sed 's/.*: *"\{0,1\}\([^",}]*\).*/\1/'
}

echo "============================================"
echo " ratel-platform smoke test"
echo " Host:   $HOST"
echo " Tenant: $TENANT_ID"
echo "============================================"
echo ""

# ── 1. Health checks ─────────────────────────────────────────────────────────
echo "[1/6] Health checks"

STATUS=$(http_status "${HOST}/actuator/health")
check "GET /actuator/health → 200" "200" "$STATUS"

STATUS=$(http_status "${HOST}/actuator/health/liveness")
check "GET /actuator/health/liveness → 200" "200" "$STATUS"

STATUS=$(http_status "${HOST}/actuator/health/readiness")
check "GET /actuator/health/readiness → 200" "200" "$STATUS"

echo ""

# ── 2. Authentication enforcement ────────────────────────────────────────────
echo "[2/6] Auth enforcement"

STATUS=$(http_status -X POST "${HOST}/v1/check" \
  -H "Content-Type: application/json" \
  -d '{"tenantId":"test","key":"test","ruleId":"test"}')
check "No API key → 401" "401" "$STATUS"

STATUS=$(http_status -X GET "${HOST}/v1/admin/rules/${TENANT_ID}" \
  -H "X-Api-Key: ${CHECK_KEY}")
check "Check key on admin endpoint → 403" "403" "$STATUS"

echo ""

# ── 3. Admin rule management ──────────────────────────────────────────────────
echo "[3/6] Admin: create and retrieve rule"

BODY=$(curl -s -X POST "${HOST}/v1/admin/rules/${TENANT_ID}" \
  -H "X-Api-Key: ${ADMIN_KEY}" \
  -H "Content-Type: application/json" \
  -d "{\"ruleId\":\"${RULE_ID}\",\"algorithm\":\"TOKEN_BUCKET\",\"limitRequests\":5,\"windowSeconds\":60}")
RETURNED_RULE=$(json_field "ruleId" "$BODY")
check "POST admin rules → ruleId matches" "$RULE_ID" "$RETURNED_RULE"

STATUS=$(http_status "${HOST}/v1/admin/rules/${TENANT_ID}/${RULE_ID}" \
  -H "X-Api-Key: ${ADMIN_KEY}")
check "GET admin rule by id → 200" "200" "$STATUS"

LIST_BODY=$(curl -s "${HOST}/v1/admin/rules/${TENANT_ID}" \
  -H "X-Api-Key: ${ADMIN_KEY}")
LIST_HAS_RULE=$(echo "$LIST_BODY" | grep -c "\"${RULE_ID}\"" || true)
check "GET admin rules list → contains new rule" "1" "$([ "$LIST_HAS_RULE" -ge 1 ] && echo 1 || echo 0)"

echo ""

# ── 4. Rate limit check — allowed ────────────────────────────────────────────
echo "[4/6] Rate limit: allow and exhaust"

RESP=$(curl -s -X POST "${HOST}/v1/check" \
  -H "X-Api-Key: ${CHECK_KEY}" \
  -H "Content-Type: application/json" \
  -d "{\"tenantId\":\"${TENANT_ID}\",\"key\":\"smoke-user\",\"ruleId\":\"${RULE_ID}\"}")
ALLOWED=$(json_field "allowed" "$RESP")
BACKEND=$(json_field "backend" "$RESP")
check "Check → allowed=true on first call" "true" "$ALLOWED"
check "Check → backend=redis (not fail-open)" "redis" "$BACKEND"

# Exhaust the remaining 4 tokens.
for i in 2 3 4 5; do
  curl -s -X POST "${HOST}/v1/check" \
    -H "X-Api-Key: ${CHECK_KEY}" \
    -H "Content-Type: application/json" \
    -d "{\"tenantId\":\"${TENANT_ID}\",\"key\":\"smoke-user\",\"ruleId\":\"${RULE_ID}\"}" > /dev/null
done

# 6th call should be denied (429).
HTTP=$(http_status -X POST "${HOST}/v1/check" \
  -H "X-Api-Key: ${CHECK_KEY}" \
  -H "Content-Type: application/json" \
  -d "{\"tenantId\":\"${TENANT_ID}\",\"key\":\"smoke-user\",\"ruleId\":\"${RULE_ID}\"}")
check "Check → 429 after quota exhausted" "429" "$HTTP"

echo ""

# ── 5. Metrics endpoint ───────────────────────────────────────────────────────
echo "[5/6] Metrics"

# Prometheus endpoint is INTERNAL_ONLY — accessible directly from the pod/cluster,
# not through the public ingress. Test it locally or via kubectl port-forward.
# When running against localhost:8081 (dev), the admin key grants access.
METRICS_STATUS=$(http_status "${HOST}/actuator/prometheus" \
  -H "X-Api-Key: ${ADMIN_KEY}")
METRICS_OK=$([ "$METRICS_STATUS" = "200" ] || [ "$METRICS_STATUS" = "403" ] && echo "reachable" || echo "unreachable")
check "GET /actuator/prometheus → reachable (200 or 403, not 000)" "reachable" "$METRICS_OK"

if [ "$METRICS_STATUS" = "200" ]; then
  METRICS_BODY=$(curl -s "${HOST}/actuator/prometheus" -H "X-Api-Key: ${ADMIN_KEY}")
  HAS_RATEL=$(echo "$METRICS_BODY" | grep -c "^ratel_" || true)
  check "Prometheus → ratel_* metrics present" "1" "$([ "$HAS_RATEL" -ge 1 ] && echo 1 || echo 0)"
fi

echo ""

# ── 6. Admin: delete the smoke test rule ─────────────────────────────────────
echo "[6/6] Cleanup"

STATUS=$(http_status -X DELETE "${HOST}/v1/admin/rules/${TENANT_ID}/${RULE_ID}" \
  -H "X-Api-Key: ${ADMIN_KEY}")
check "DELETE smoke rule → 204" "204" "$STATUS"

STATUS=$(http_status "${HOST}/v1/admin/rules/${TENANT_ID}/${RULE_ID}" \
  -H "X-Api-Key: ${ADMIN_KEY}")
check "GET deleted rule → 404" "404" "$STATUS"

echo ""

# ── Summary ───────────────────────────────────────────────────────────────────
echo "============================================"
echo " Results: ${PASS} passed, ${FAIL} failed"
echo "============================================"
if [ "$FAIL" -gt 0 ]; then
  echo -e "Failed checks:${FAILURES}"
  exit 1
fi
exit 0
