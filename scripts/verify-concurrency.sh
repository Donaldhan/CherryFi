#!/usr/bin/env bash
# =====================================================================
# 并发扣款防超扣验证
# 账户余额 1000 USD，并发发起 120 笔 20 USD 扣款，理论最多成功 50 笔。
# 断言：成功笔数 = 50，最终余额 = 0，无负余额。
# =====================================================================
set -uo pipefail

BASE="${BASE:-http://localhost:8080/api/v1}"
RUN="$(date +%s)"
REQUESTS="${REQUESTS:-120}"
PARALLEL="${PARALLEL:-20}"
UNIT_AMOUNT="${UNIT_AMOUNT:-20}"
INITIAL="${INITIAL:-1000}"
PASS=0
FAIL=0

http() {
  local method="$1" path="$2" body="${3:-}"
  if [ -n "$body" ]; then
    curl -sS -m 20 -X "$method" "$BASE$path" -H 'Content-Type: application/json' -d "$body"
  else
    curl -sS -m 20 -X "$method" "$BASE$path"
  fi
}

jget() {
  python3 -c 'import sys,json; d=json.load(sys.stdin); print(d[sys.argv[1]])' "$1"
}

bal() {
  http GET "/accounts/$1/balances/$2" | python3 -c '
import sys, json, decimal
d = json.load(sys.stdin, parse_float=decimal.Decimal)
print(format(decimal.Decimal(str(d[sys.argv[1]])).normalize(), "f"))
' "$3"
}

assert_eq() {
  if [ "$2" = "$3" ]; then
    PASS=$((PASS + 1)); echo "  PASS  $1 = $2"
  else
    FAIL=$((FAIL + 1)); echo "  FAIL  $1: expected [$3], actual [$2]"
  fi
}

echo "== 准备并发验证账户 =="
ACC="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1003,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[1]}" | jget id)"
http POST /funds/credits "{\"accountId\":$ACC,\"assetId\":1,\"amount\":\"$INITIAL\",\"businessType\":\"VERIFY_CONC_DEPOSIT\",\"businessNo\":\"VCD-$RUN\",\"idempotencyKey\":\"VERIFY-CONC-CREDIT-$RUN\",\"debitSubjectCode\":\"1101\"}" >/dev/null
echo "  account=$ACC 初始余额=$(bal "$ACC" 1 total_balance)"
assert_eq "初始余额" "$(bal "$ACC" 1 total_balance)" "$INITIAL"

echo "== 并发发起 $REQUESTS 笔 $UNIT_AMOUNT 扣款（并发度 ${PARALLEL}）=="
CODES="$(mktemp)"
for i in $(seq 1 "$REQUESTS"); do
  curl -sS -m 20 -o /dev/null -w '%{http_code}\n' -X POST "$BASE/funds/debits" \
    -H 'Content-Type: application/json' \
    -d "{\"accountId\":$ACC,\"assetId\":1,\"amount\":\"$UNIT_AMOUNT\",\"businessType\":\"VERIFY_CONC_DEBIT\",\"businessNo\":\"VCDB-$RUN-$i\",\"idempotencyKey\":\"VERIFY-CONC-DEBIT-$RUN-$i\",\"creditSubjectCode\":\"2002\"}" \
    >> "$CODES" &
  if [ $((i % PARALLEL)) -eq 0 ]; then
    wait
  fi
done
wait

SUCCESS="$(grep -c '^200$' "$CODES" || true)"
REJECTED="$(grep -c '^400$' "$CODES" || true)"
TOTAL_LINES="$(wc -l < "$CODES" | tr -d ' ')"
EXPECTED_SUCCESS=$((INITIAL / UNIT_AMOUNT))
rm -f "$CODES"

echo "  请求数=$TOTAL_LINES 成功=$SUCCESS 拒绝=$REJECTED 理论最大成功=$EXPECTED_SUCCESS"
assert_eq "并发成功笔数" "$SUCCESS" "$EXPECTED_SUCCESS"
assert_eq "并发请求总数" "$TOTAL_LINES" "$REQUESTS"
assert_eq "最终总余额" "$(bal "$ACC" 1 total_balance)" "0"
assert_eq "最终可用余额" "$(bal "$ACC" 1 available_balance)" "0"

NEGATIVE="$(http GET "/accounts/$ACC/balances/1" | python3 -c '
import sys, json, decimal
d = json.load(sys.stdin, parse_float=decimal.Decimal)
bad = any(decimal.Decimal(str(d[k])) < 0 for k in ("total_balance", "available_balance", "frozen_balance"))
print("YES" if bad else "NO")
')"
assert_eq "是否存在负余额" "$NEGATIVE" "NO"

echo
echo "======================================"
echo " 并发防超扣验证: PASS=$PASS FAIL=$FAIL"
echo "======================================"
[ "$FAIL" -eq 0 ] || exit 1
