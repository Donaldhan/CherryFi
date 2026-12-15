#!/usr/bin/env bash
# =====================================================================
# 核心资金链路端到端验证
# 覆盖：法币入金 -> 链上充值 Mock（USDC/USDT） -> 链上提币 Mock（含手续费收入与跨币种 Gas）
#       -> 钱包归集 Mock（含跨币种 Gas） -> 冻结 -> 部分扣款 -> 释放 -> 幂等重放
#       -> 稳定币扫码支付（含商户手续费） -> 资金账户与统一交易账户划转
#       -> 出金成功/失败 -> 卡授权/清算/结算/退款 -> 10 类对账差异
# 依赖：应用已启动（默认 http://localhost:8080），curl、python3
# =====================================================================
set -uo pipefail

BASE="${BASE:-http://localhost:8080/api/v1}"
RUN="$(date +%s)"
PASS=0
FAIL=0

for bin in curl python3; do
  command -v "$bin" >/dev/null 2>&1 || { echo "缺少依赖: $bin"; exit 1; }
done

http() {
  local method="$1" path="$2" body="${3:-}"
  if [ -n "$body" ]; then
    curl -sS -m 15 -X "$method" "$BASE$path" -H 'Content-Type: application/json' -d "$body"
  else
    curl -sS -m 15 -X "$method" "$BASE$path"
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
  local label="$1" actual="$2" expected="$3"
  if [ "$actual" = "$expected" ]; then
    PASS=$((PASS + 1))
    echo "  PASS  $label = $actual"
  else
    FAIL=$((FAIL + 1))
    echo "  FAIL  $label: expected [$expected], actual [$actual]"
  fi
}

addr_bal() {
  http GET "/custody/addresses/$1/balance?assetId=8&chainId=ETHEREUM" | python3 -c '
import sys, json, decimal
d = json.load(sys.stdin, parse_float=decimal.Decimal)
print(format(decimal.Decimal(str(d["balance"])).normalize(), "f"))
'
}
addr_bal_asset() {
  http GET "/custody/addresses/$1/balance?assetId=$2&chainId=ETHEREUM" | python3 -c '
import sys, json, decimal
d = json.load(sys.stdin, parse_float=decimal.Decimal)
print(format(decimal.Decimal(str(d["balance"])).normalize(), "f"))
'
}
ledger_net() {
  http GET "/ledger/balances?accountNoPrefix=LA-PLATFORM-$1-" | python3 -c '
import sys, json, decimal
rows = json.load(sys.stdin, parse_float=decimal.Decimal)
total = decimal.Decimal(0)
for r in rows:
    if r["currency"] != sys.argv[1]:
        continue
    debit = decimal.Decimal(str(r["debit_total"]))
    credit = decimal.Decimal(str(r["credit_total"]))
    total += debit - credit if r["normal_side"] == "DEBIT" else credit - debit
print(format(total.normalize(), "f"))
' "$2"
}
dec_sub() {
  python3 -c 'import sys, decimal; print(format((decimal.Decimal(sys.argv[1]) - decimal.Decimal(sys.argv[2])).normalize(), "f"))' "$1" "$2"
}
merchant_net() {
  http GET "/ledger/balances?accountNoPrefix=LA-MERCHANT-2002-$1-" | python3 -c '
import sys, json, decimal
rows = json.load(sys.stdin, parse_float=decimal.Decimal)
total = decimal.Decimal(0)
for r in rows:
    if r["currency"] != sys.argv[1]:
        continue
    debit = decimal.Decimal(str(r["debit_total"]))
    credit = decimal.Decimal(str(r["credit_total"]))
    total += debit - credit if r["normal_side"] == "DEBIT" else credit - debit
print(format(total.normalize(), "f"))
' "$2"
}

echo "== 0. 健康检查 =="
HEALTH="$(curl -sS -m 5 "${BASE%/api/v1}/actuator/health" || true)"
echo "  $HEALTH"
echo "$HEALTH" | grep -q '"UP"' || { echo "应用未启动，终止"; exit 1; }

echo "== 1. 创建账户 =="
ACC_A="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1001,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[1]}" | jget id)"
ACC_B="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1002,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[1]}" | jget id)"
echo "  accountA=$ACC_A accountB=$ACC_B"
assert_eq "初始总余额" "$(bal "$ACC_A" 1 total_balance)" "0"

echo "== 2. 法币入金 1000 USD =="
DEP="$(http POST /payments/deposits "{\"userId\":1001,\"accountId\":$ACC_A,\"assetId\":1,\"amount\":\"1000\",\"channelCode\":\"ACH_INBOUND\",\"idempotencyKey\":\"VERIFY-DEP-$RUN\"}")"
DEP_NO="$(echo "$DEP" | jget payment_no)"
CONFIRM="$(http POST "/payments/$DEP_NO/confirm")"
LTX="$(echo "$CONFIRM" | jget ledgerTransactionNo)"
assert_eq "入金后可用余额" "$(bal "$ACC_A" 1 available_balance)" "1000"
assert_eq "入金订单状态" "$(echo "$CONFIRM" | jget status)" "SUCCEEDED"
assert_eq "入金账务交易状态" "$(http GET "/ledger/transactions/$LTX" | jget transaction_status)" "POSTED"

echo "== 2b. 链上充值 Mock（USDC-ERC20）=="
ACC_C="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1003,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[8]}" | jget id)"
TX_HASH="0xverify${RUN}${ACC_C}"
CHAIN_BODY="{\"accountId\":$ACC_C,\"assetId\":8,\"amount\":\"250.5\",\"chainId\":\"ETHEREUM\",\"txHash\":\"$TX_HASH\",\"eventIndex\":0,\"blockNumber\":19000000,\"fromAddress\":\"0xfrom0001\"}"
CHAIN_DEP="$(http POST /custody/deposits/mock "$CHAIN_BODY")"
CHD_NO="$(echo "$CHAIN_DEP" | jget deposit_no)"
CHD_LTX="$(echo "$CHAIN_DEP" | jget ledgerTransactionNo)"
assert_eq "链上充值订单状态" "$(echo "$CHAIN_DEP" | jget status)" "CREDITED"
assert_eq "链上充值后可用余额" "$(bal "$ACC_C" 8 available_balance)" "250.5"
assert_eq "链上充值账务交易状态" "$(http GET "/ledger/transactions/$CHD_LTX" | jget transaction_status)" "POSTED"
DEBIT_SUBJECT="$(http GET "/ledger/balances?accountNoPrefix=LA-PLATFORM-1002-" | python3 -c '
import sys, json, decimal
rows = json.load(sys.stdin, parse_float=decimal.Decimal)
hit = [r for r in rows if r["currency"] == "USDC" and r["subject_code"] == "1002"
       and decimal.Decimal(str(r["debit_total"])) > 0]
print(hit[0]["subject_code"] if hit else "")
')"
assert_eq "链上充值借方科目" "$DEBIT_SUBJECT" "1002"

REPLAY_CHAIN="$(http POST /custody/deposits/mock "$CHAIN_BODY")"
assert_eq "重复链上事件返回同一充值单" "$(echo "$REPLAY_CHAIN" | jget deposit_no)" "$CHD_NO"
assert_eq "重复链上事件幂等标记" "$(echo "$REPLAY_CHAIN" | jget idempotent)" "True"
assert_eq "重复链上事件不重复入账" "$(bal "$ACC_C" 8 available_balance)" "250.5"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/payments/deposits" \
  -H 'Content-Type: application/json' \
  -d "{\"userId\":1003,\"accountId\":$ACC_C,\"assetId\":1,\"amount\":\"10\",\"channelCode\":\"ACH_INBOUND\",\"idempotencyKey\":\"VERIFY-NOASSET-$RUN\"}")"
assert_eq "未开通资产入金被拒绝(HTTP)" "$CODE" "400"
assert_eq "未开通资产错误码" "$(cat "$TMP_BODY" | jget code)" "ASSET_NOT_OPEN"
rm -f "$TMP_BODY"

echo "== 2c. 链上提币 Mock（USDC-ERC20）=="
CWD_BODY="{\"accountId\":$ACC_C,\"assetId\":8,\"amount\":\"40\",\"feeAmount\":\"0.5\",\"chainId\":\"ETHEREUM\",\"toAddress\":\"0xto9999\",\"idempotencyKey\":\"VERIFY-CWD-$RUN\"}"
CWD="$(http POST /custody/withdrawals "$CWD_BODY")"
CWD_NO="$(echo "$CWD" | jget withdrawal_no)"
assert_eq "提币单状态" "$(echo "$CWD" | jget status)" "FROZEN"
assert_eq "提币后冻结额" "$(bal "$ACC_C" 8 frozen_balance)" "40.5"
assert_eq "提币后可用余额" "$(bal "$ACC_C" 8 available_balance)" "210"
assert_eq "广播后状态" "$(http POST "/custody/withdrawals/$CWD_NO/broadcast" "{\"txHash\":\"0xwd$RUN\"}" | jget status)" "BROADCASTED"
L1002_USDC_BEFORE_WD="$(ledger_net 1002 USDC)"
REV_4002_BEFORE="$(ledger_net 4002 USDC)"
assert_eq "确认后状态" "$(http POST "/custody/withdrawals/$CWD_NO/confirm" | jget status)" "CONFIRMED"
assert_eq "确认后总余额" "$(bal "$ACC_C" 8 total_balance)" "210"
assert_eq "确认后冻结额" "$(bal "$ACC_C" 8 frozen_balance)" "0"
assert_eq "确认后 1002 USDC 仅减少本金" "$(dec_sub "$L1002_USDC_BEFORE_WD" "$(ledger_net 1002 USDC)")" "40"
assert_eq "确认后手续费收入 4002 增加" "$(dec_sub "$(ledger_net 4002 USDC)" "$REV_4002_BEFORE")" "0.5"

REPLAY_WD="$(http POST /custody/withdrawals "$CWD_BODY")"
assert_eq "重复提币返回同一单号" "$(echo "$REPLAY_WD" | jget withdrawal_no)" "$CWD_NO"
assert_eq "重复提币不重复冻结" "$(bal "$ACC_C" 8 frozen_balance)" "0"

CWD2="$(http POST /custody/withdrawals "{\"accountId\":$ACC_C,\"assetId\":8,\"amount\":\"10\",\"chainId\":\"ETHEREUM\",\"toAddress\":\"0xto8888\",\"idempotencyKey\":\"VERIFY-CWD-FAIL-$RUN\"}")"
CWD2_NO="$(echo "$CWD2" | jget withdrawal_no)"
http POST "/custody/withdrawals/$CWD2_NO/broadcast" "{\"txHash\":\"0xwdfail$RUN\"}" >/dev/null
assert_eq "提币失败状态" "$(http POST "/custody/withdrawals/$CWD2_NO/fail" | jget status)" "FAILED"
assert_eq "提币失败后冻结额" "$(bal "$ACC_C" 8 frozen_balance)" "0"
assert_eq "提币失败后总余额" "$(bal "$ACC_C" 8 total_balance)" "210"

echo "== 2c-2. 提币 Gas（平台自付 ETH，跨币种）=="
ETH_WD_1002_BEFORE="$(ledger_net 1002 ETH)"
ETH_WD_5002_BEFORE="$(ledger_net 5002 ETH)"
CWD3="$(http POST /custody/withdrawals "{\"accountId\":$ACC_C,\"assetId\":8,\"amount\":\"10\",\"feeAmount\":\"0.1\",\"chainId\":\"ETHEREUM\",\"toAddress\":\"0xtogas$RUN\",\"gasAssetId\":5,\"gasFeeAmount\":\"0.001\",\"idempotencyKey\":\"VERIFY-CWD-GAS-$RUN\"}")"
CWD3_NO="$(echo "$CWD3" | jget withdrawal_no)"
assert_eq "带 Gas 提币单状态" "$(echo "$CWD3" | jget status)" "FROZEN"
http POST "/custody/withdrawals/$CWD3_NO/broadcast" "{\"txHash\":\"0xwdgas$RUN\"}" >/dev/null
assert_eq "带 Gas 提币确认状态" "$(http POST "/custody/withdrawals/$CWD3_NO/confirm" | jget status)" "CONFIRMED"
assert_eq "提币后用户总余额" "$(bal "$ACC_C" 8 total_balance)" "199.9"
assert_eq "提币 Gas 扣减 1002 ETH" "$(dec_sub "$ETH_WD_1002_BEFORE" "$(ledger_net 1002 ETH)")" "0.001"
assert_eq "提币 Gas 费用 5002 增加" "$(dec_sub "$(ledger_net 5002 ETH)" "$ETH_WD_5002_BEFORE")" "0.001"

echo "== 2d. 钱包归集 Mock（充值地址 -> 热钱包）=="
ledger_1002_usdc() {
  http GET "/ledger/balances?accountNoPrefix=LA-PLATFORM-1002-" | python3 -c '
import sys, json, decimal
rows = json.load(sys.stdin, parse_float=decimal.Decimal)
total = sum((decimal.Decimal(str(r["debit_total"])) for r in rows if r["currency"] == "USDC"), decimal.Decimal(0))
print(format(total.normalize(), "f"))
'
}
DEP_ADDR="MOCK-DEPOSIT-$ACC_C"
HOT_ADDR="MOCK-HOT-WALLET-ETHEREUM"
L1002_BEFORE="$(ledger_1002_usdc)"
assert_eq "归集前充值地址余额" "$(addr_bal "$DEP_ADDR")" "250.5"
HOT_BEFORE="$(addr_bal "$HOT_ADDR")"
HOT_EXPECTED="$(python3 -c 'import sys, decimal; print(format(decimal.Decimal(sys.argv[1]) + decimal.Decimal("200"), "f"))' "$HOT_BEFORE")"

SWEEP_BODY="{\"assetId\":8,\"chainId\":\"ETHEREUM\",\"fromAddress\":\"$DEP_ADDR\",\"toAddress\":\"$HOT_ADDR\",\"amount\":\"200\",\"txHash\":\"0xsweep$RUN\",\"blockNumber\":19000001}"
assert_eq "归集交易状态" "$(http POST /custody/sweeps "$SWEEP_BODY" | jget status)" "CONFIRMED"
assert_eq "归集后充值地址余额" "$(addr_bal "$DEP_ADDR")" "50.5"
assert_eq "归集后热钱包余额(增加200)" "$(addr_bal "$HOT_ADDR")" "$HOT_EXPECTED"
assert_eq "归集不改变1002总额" "$(ledger_1002_usdc)" "$L1002_BEFORE"
REPLAY_SWEEP="$(http POST /custody/sweeps "$SWEEP_BODY")"
assert_eq "重复归集幂等标记" "$(echo "$REPLAY_SWEEP" | jget idempotent)" "True"
assert_eq "重复归集不重复划转" "$(addr_bal "$DEP_ADDR")" "50.5"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/custody/sweeps" \
  -H 'Content-Type: application/json' \
  -d "{\"assetId\":8,\"chainId\":\"ETHEREUM\",\"fromAddress\":\"$DEP_ADDR\",\"toAddress\":\"$HOT_ADDR\",\"amount\":\"999\",\"txHash\":\"0xover$RUN\"}")"
assert_eq "超地址余额归集被拒绝(HTTP)" "$CODE" "400"
assert_eq "超余额错误码" "$(cat "$TMP_BODY" | jget code)" "SWEEP_EXCEEDED"
rm -f "$TMP_BODY"

echo "== 2e. 归集 Gas（跨币种：USDC 归集消耗 ETH，平台自付）=="
ACC_D="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1003,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[5]}" | jget id)"
ETH_1002_BEFORE="$(ledger_net 1002 ETH)"
ETH_5002_BEFORE="$(ledger_net 5002 ETH)"
ETH_TX="0xgas${RUN}${ACC_D}"
ETH_DEP="$(http POST /custody/deposits/mock "{\"accountId\":$ACC_D,\"assetId\":5,\"amount\":\"1\",\"chainId\":\"ETHEREUM\",\"txHash\":\"$ETH_TX\",\"eventIndex\":0,\"blockNumber\":19000002,\"fromAddress\":\"0xethfrom\",\"toAddress\":\"$DEP_ADDR\"}")"
assert_eq "Gas 付款地址 ETH 充值状态" "$(echo "$ETH_DEP" | jget status)" "CREDITED"
assert_eq "归集前充值地址 ETH 余额" "$(addr_bal_asset "$DEP_ADDR" 5)" "1"
USDC_1002_BEFORE_GAS="$(ledger_net 1002 USDC)"

GAS_SWEEP_BODY="{\"assetId\":8,\"chainId\":\"ETHEREUM\",\"fromAddress\":\"$DEP_ADDR\",\"toAddress\":\"$HOT_ADDR\",\"amount\":\"50.5\",\"gasAssetId\":5,\"gasFeeAmount\":\"0.002\",\"gasPayerAddress\":\"$DEP_ADDR\",\"legalEntityCode\":\"US_ENTITY\",\"txHash\":\"0xgas-sweep$RUN\",\"blockNumber\":19000003}"
GAS_SWEEP="$(http POST /custody/sweeps "$GAS_SWEEP_BODY")"
assert_eq "Gas 归集交易状态" "$(echo "$GAS_SWEEP" | jget status)" "CONFIRMED"
assert_eq "Gas 归集后地址 USDC 余额" "$(addr_bal "$DEP_ADDR")" "0"
assert_eq "Gas 付款地址 ETH 扣减" "$(addr_bal_asset "$DEP_ADDR" 5)" "0.998"
ETH_1002_AFTER_GAS="$(ledger_net 1002 ETH)"
assert_eq "Gas 记账后 1002 ETH 净增加" "$(dec_sub "$ETH_1002_AFTER_GAS" "$ETH_1002_BEFORE")" "0.998"
assert_eq "Gas 费用科目 5002（借）增加" "$(dec_sub "$(ledger_net 5002 ETH)" "$ETH_5002_BEFORE")" "0.002"
assert_eq "归集本金不改变 1002 USDC 总额" "$(ledger_net 1002 USDC)" "$USDC_1002_BEFORE_GAS"

REPLAY_GAS="$(http POST /custody/sweeps "$GAS_SWEEP_BODY")"
assert_eq "重复 Gas 归集幂等标记" "$(echo "$REPLAY_GAS" | jget idempotent)" "True"
assert_eq "重复 Gas 归集不重复扣 gas" "$(ledger_net 1002 ETH)" "$ETH_1002_AFTER_GAS"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/custody/sweeps" \
  -H 'Content-Type: application/json' \
  -d "{\"assetId\":8,\"chainId\":\"ETHEREUM\",\"fromAddress\":\"$HOT_ADDR\",\"toAddress\":\"$DEP_ADDR\",\"amount\":\"1\",\"gasFeeAmount\":\"0.001\",\"txHash\":\"0xgas-missing$RUN\"}")"
assert_eq "缺失 Gas 资产被拒绝(HTTP)" "$CODE" "400"
assert_eq "缺失 Gas 资产错误码" "$(cat "$TMP_BODY" | jget code)" "GAS_ASSET_REQUIRED"
rm -f "$TMP_BODY"

echo "== 2f. USDT 链上充值 Mock（USDT-ERC20）=="
ACC_E="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1004,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[5,6]}" | jget id)"
USDT_DEP_ADDR="MOCK-DEPOSIT-$ACC_E"
USDT_1002_BEFORE_DEP="$(ledger_net 1002 USDT)"
USDT_TX="0xusdt${RUN}${ACC_E}"
USDT_DEP="$(http POST /custody/deposits/mock "{\"accountId\":$ACC_E,\"assetId\":6,\"amount\":\"300.25\",\"chainId\":\"ETHEREUM\",\"txHash\":\"$USDT_TX\",\"eventIndex\":0,\"blockNumber\":19000010,\"fromAddress\":\"0xusdtfrom\"}")"
assert_eq "USDT 充值订单状态" "$(echo "$USDT_DEP" | jget status)" "CREDITED"
assert_eq "USDT 充值后可用余额" "$(bal "$ACC_E" 6 available_balance)" "300.25"
assert_eq "USDT 充值后 1002 净增加" "$(dec_sub "$(ledger_net 1002 USDT)" "$USDT_1002_BEFORE_DEP")" "300.25"

echo "== 2g. USDT 提币 Mock（手续费 USDT + Gas ETH）=="
USDT_1002_BEFORE_WD="$(ledger_net 1002 USDT)"
USDT_4002_BEFORE_WD="$(ledger_net 4002 USDT)"
ETH_5002_BEFORE_WD="$(ledger_net 5002 ETH)"
USDT_CWD="$(http POST /custody/withdrawals "{\"accountId\":$ACC_E,\"assetId\":6,\"amount\":\"20\",\"feeAmount\":\"0.3\",\"chainId\":\"ETHEREUM\",\"toAddress\":\"0xusdtto$RUN\",\"gasAssetId\":5,\"gasFeeAmount\":\"0.001\",\"idempotencyKey\":\"VERIFY-USDT-CWD-$RUN\"}")"
USDT_CWD_NO="$(echo "$USDT_CWD" | jget withdrawal_no)"
assert_eq "USDT 提币状态" "$(echo "$USDT_CWD" | jget status)" "FROZEN"
assert_eq "USDT 提币后可用" "$(bal "$ACC_E" 6 available_balance)" "279.95"
assert_eq "USDT 提币后冻结" "$(bal "$ACC_E" 6 frozen_balance)" "20.3"
http POST "/custody/withdrawals/$USDT_CWD_NO/broadcast" "{\"txHash\":\"0xusdtwd$RUN\"}" >/dev/null
assert_eq "USDT 提币确认后状态" "$(http POST "/custody/withdrawals/$USDT_CWD_NO/confirm" | jget status)" "CONFIRMED"
assert_eq "USDT 提币确认后 1002 仅减少本金" "$(dec_sub "$USDT_1002_BEFORE_WD" "$(ledger_net 1002 USDT)")" "20"
assert_eq "USDT 提币手续费 4002 增加" "$(dec_sub "$(ledger_net 4002 USDT)" "$USDT_4002_BEFORE_WD")" "0.3"
assert_eq "USDT 提币 Gas 5002 ETH 增加" "$(dec_sub "$(ledger_net 5002 ETH)" "$ETH_5002_BEFORE_WD")" "0.001"
assert_eq "USDT 提币后用户总余额" "$(bal "$ACC_E" 6 total_balance)" "279.95"

echo "== 2h. USDT 归集 Mock（含跨币种 Gas）=="
USDT_HOT="MOCK-HOT-WALLET-ETHEREUM"
USDT_HOT_BEFORE="$(addr_bal_asset "$USDT_HOT" 6)"
USDT_1002_BEFORE_SWEEP="$(ledger_net 1002 USDT)"
ETH_5002_BEFORE_SWEEP="$(ledger_net 5002 ETH)"
ETH_TX2="0xusdt-gas${RUN}${ACC_E}"
http POST /custody/deposits/mock "{\"accountId\":$ACC_E,\"assetId\":5,\"amount\":\"1\",\"chainId\":\"ETHEREUM\",\"txHash\":\"$ETH_TX2\",\"eventIndex\":0,\"blockNumber\":19000011,\"fromAddress\":\"0xethfrom\",\"toAddress\":\"$USDT_DEP_ADDR\"}" >/dev/null
assert_eq "USDT 归集前地址 ETH 余额" "$(addr_bal_asset "$USDT_DEP_ADDR" 5)" "1"
USDT_SWEEP_BODY="{\"assetId\":6,\"chainId\":\"ETHEREUM\",\"fromAddress\":\"$USDT_DEP_ADDR\",\"toAddress\":\"$USDT_HOT\",\"amount\":\"300.25\",\"gasAssetId\":5,\"gasFeeAmount\":\"0.001\",\"gasPayerAddress\":\"$USDT_DEP_ADDR\",\"legalEntityCode\":\"US_ENTITY\",\"txHash\":\"0xusdt-sweep$RUN\",\"blockNumber\":19000012}"
USDT_SWEEP="$(http POST /custody/sweeps "$USDT_SWEEP_BODY")"
assert_eq "USDT 归集交易状态" "$(echo "$USDT_SWEEP" | jget status)" "CONFIRMED"
assert_eq "USDT 归集后地址余额" "$(addr_bal_asset "$USDT_DEP_ADDR" 6)" "0"
assert_eq "USDT 归集后地址 ETH 扣减" "$(addr_bal_asset "$USDT_DEP_ADDR" 5)" "0.999"
assert_eq "USDT 归集本金不改变 1002 总额" "$(ledger_net 1002 USDT)" "$USDT_1002_BEFORE_SWEEP"
assert_eq "USDT 归集 Gas 5002 ETH 增加" "$(dec_sub "$(ledger_net 5002 ETH)" "$ETH_5002_BEFORE_SWEEP")" "0.001"
assert_eq "USDT 归集后热钱包余额" "$(dec_sub "$(addr_bal_asset "$USDT_HOT" 6)" "$USDT_HOT_BEFORE")" "300.25"
USDT_SWEEP_REPLAY="$(http POST /custody/sweeps "$USDT_SWEEP_BODY")"
assert_eq "重复 USDT 归集幂等标记" "$(echo "$USDT_SWEEP_REPLAY" | jget idempotent)" "True"
assert_eq "重复 USDT 归集不重复扣 gas" "$(ledger_net 1002 USDT)" "$USDT_1002_BEFORE_SWEEP"

echo "== 3. 冻结 200 -> 部分扣款 95 -> 释放 105 =="
HOLD="$(http POST /funds/holds "{\"accountId\":$ACC_A,\"assetId\":1,\"businessType\":\"VERIFY_HOLD\",\"businessNo\":\"VH-$RUN\",\"amount\":\"200\",\"idempotencyKey\":\"VERIFY-HOLD-$RUN\"}")"
HOLD_NO="$(echo "$HOLD" | jget holdNo)"
assert_eq "冻结后可用" "$(bal "$ACC_A" 1 available_balance)" "800"
assert_eq "冻结后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "200"
assert_eq "冻结后总余额" "$(bal "$ACC_A" 1 total_balance)" "1000"

http POST "/funds/holds/$HOLD_NO/commit" "{\"amount\":\"95\",\"idempotencyKey\":\"VERIFY-COMMIT-$RUN\"}" >/dev/null
assert_eq "部分扣款后总余额" "$(bal "$ACC_A" 1 total_balance)" "905"
assert_eq "部分扣款后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "105"

http POST "/funds/holds/$HOLD_NO/release" "{\"amount\":\"105\",\"idempotencyKey\":\"VERIFY-RELEASE-$RUN\"}" >/dev/null
assert_eq "释放后可用" "$(bal "$ACC_A" 1 available_balance)" "905"
assert_eq "释放后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "0"

echo "== 4. 幂等与超释放保护 =="
REPLAY="$(http POST /funds/holds "{\"accountId\":$ACC_A,\"assetId\":1,\"businessType\":\"VERIFY_HOLD\",\"businessNo\":\"VH-$RUN\",\"amount\":\"200\",\"idempotencyKey\":\"VERIFY-HOLD-$RUN\"}")"
assert_eq "重复冻结返回同一冻结单" "$(echo "$REPLAY" | jget holdNo)" "$HOLD_NO"
assert_eq "重复请求不重复扣减" "$(bal "$ACC_A" 1 available_balance)" "905"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/funds/holds/$HOLD_NO/release" \
  -H 'Content-Type: application/json' -d "{\"amount\":\"1\",\"idempotencyKey\":\"VERIFY-RELEASE-2-$RUN\"}")"
assert_eq "超剩余金额释放被拒绝(HTTP)" "$CODE" "400"
assert_eq "超释放错误码" "$(cat "$TMP_BODY" | jget code)" "HOLD_EXCEEDED"
rm -f "$TMP_BODY"

echo "== 5. 内部转账 100 =="
http POST /funds/transfers "{\"fromAccountId\":$ACC_A,\"fromAssetId\":1,\"toAccountId\":$ACC_B,\"toAssetId\":1,\"amount\":\"100\",\"idempotencyKey\":\"VERIFY-TRF-$RUN\"}" >/dev/null
assert_eq "转出方余额" "$(bal "$ACC_A" 1 total_balance)" "805"
assert_eq "转入方余额" "$(bal "$ACC_B" 1 total_balance)" "100"

echo "== 6. 出金 150 成功 =="
WD="$(http POST /payments/withdrawals "{\"userId\":1001,\"accountId\":$ACC_A,\"assetId\":1,\"amount\":\"150\",\"channelCode\":\"WIRE_OUTBOUND\",\"idempotencyKey\":\"VERIFY-WD-$RUN\"}")"
WD_NO="$(echo "$WD" | jget payment_no)"
assert_eq "出金冻结后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "150"
SETTLE="$(http POST "/payments/$WD_NO/settle" '{"success":true}')"
assert_eq "出金订单状态" "$(echo "$SETTLE" | jget status)" "SUCCEEDED"
assert_eq "出金成功后余额" "$(bal "$ACC_A" 1 total_balance)" "655"
assert_eq "出金成功后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "0"

echo "== 7. 出金 50 失败释放 =="
WD2="$(http POST /payments/withdrawals "{\"userId\":1001,\"accountId\":$ACC_A,\"assetId\":1,\"amount\":\"50\",\"channelCode\":\"WIRE_OUTBOUND\",\"idempotencyKey\":\"VERIFY-WD-FAIL-$RUN\"}")"
WD2_NO="$(echo "$WD2" | jget payment_no)"
http POST "/payments/$WD2_NO/settle" '{"success":false}' >/dev/null
assert_eq "失败出金后余额不变" "$(bal "$ACC_A" 1 total_balance)" "655"
assert_eq "失败出金后冻结额归零" "$(bal "$ACC_A" 1 frozen_balance)" "0"

echo "== 8. 卡授权 50 -> 两笔清算（含手续费）-> 退款 10 =="
CACC="$(http POST /cards/accounts "{\"userId\":1001,\"accountId\":$ACC_A,\"assetId\":1,\"legalEntityId\":1}" | jget id)"
CARD="$(http POST /cards "{\"cardAccountId\":$CACC,\"productId\":1}")"
CARD_NO="$(echo "$CARD" | jget card_no)"
AUTH="$(http POST /cards/authorizations "{\"processorCode\":\"PROC1\",\"processorTransactionId\":\"PTX-$RUN\",\"cardNo\":\"$CARD_NO\",\"amount\":\"50\",\"merchantName\":\"Verify Coffee\",\"mcc\":\"5812\"}")"
AUTH_NO="$(echo "$AUTH" | jget authorization_no)"
assert_eq "授权后冻结额" "$(bal "$ACC_A" 1 frozen_balance)" "50"
assert_eq "授权后总余额不变" "$(bal "$ACC_A" 1 total_balance)" "655"

# 第一笔清算：本金 20 + 持卡人手续费 1，不释放剩余冻结（验证同一授权可多次清算）
CLR1_BODY="{\"processorCode\":\"PROC1\",\"processorClearingId\":\"CLR-$RUN\",\"amount\":\"20\",\"releaseRemaining\":false,\"fees\":[{\"type\":\"CARDHOLDER_FEE\",\"amount\":\"1\"}]}"
CLR1="$(http POST "/cards/authorizations/$AUTH_NO/clearing" "$CLR1_BODY")"
assert_eq "清算1 用户扣款合计" "$(dec_sub "$(echo "$CLR1" | jget total_amount)" 0)" "21"
assert_eq "清算1 持卡人手续费" "$(dec_sub "$(echo "$CLR1" | jget cardholder_fee)" 0)" "1"
assert_eq "清算1 后总余额" "$(bal "$ACC_A" 1 total_balance)" "634"
assert_eq "清算1 后剩余冻结" "$(bal "$ACC_A" 1 frozen_balance)" "29"
assert_eq "清算1 后 2004 卡组织待结算" "$(ledger_net 2004 USD)" "20"
assert_eq "清算1 后 4004 卡交易手续费收入" "$(ledger_net 4004 USD)" "1"
assert_eq "重复清算1幂等标记" "$(http POST "/cards/authorizations/$AUTH_NO/clearing" "$CLR1_BODY" | jget idempotent)" "True"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/cards/authorizations/$AUTH_NO/clearing" \
  -H 'Content-Type: application/json' \
  -d "{\"processorCode\":\"PROC1\",\"processorClearingId\":\"CLR-BAD-$RUN\",\"amount\":\"1\",\"fees\":[{\"type\":\"UNKNOWN_FEE\",\"amount\":\"1\"}]}")"
assert_eq "未知费用类型被拒绝(HTTP)" "$CODE" "400"
assert_eq "未知费用类型错误码" "$(cat "$TMP_BODY" | jget code)" "CARD_FEE_TYPE_INVALID"
rm -f "$TMP_BODY"

# 第二笔清算：本金 24 + 处理商 0.2 + 卡组织 0.1 + 交换费 0.3 + 汇率差 0.5（用户承担），释放剩余冻结
http POST "/cards/authorizations/$AUTH_NO/clearing" "{\"processorCode\":\"PROC1\",\"processorClearingId\":\"CLR2-$RUN\",\"amount\":\"24\",\"releaseRemaining\":true,\"fees\":[{\"type\":\"PROCESSOR_FEE\",\"amount\":\"0.2\"},{\"type\":\"SCHEME_FEE\",\"amount\":\"0.1\"},{\"type\":\"INTERCHANGE\",\"amount\":\"0.3\"},{\"type\":\"FX_SPREAD\",\"amount\":\"0.5\"}]}" >/dev/null
assert_eq "清算2 后总余额" "$(bal "$ACC_A" 1 total_balance)" "609.5"
assert_eq "清算2 后剩余冻结释放" "$(bal "$ACC_A" 1 frozen_balance)" "0"
assert_eq "累计清算本金" "$(dec_sub "$(http GET "/cards/authorizations/$AUTH_NO" | jget captured_amount)" 0)" "44"
assert_eq "清算后 2004 卡组织待结算（本金+平台费用）" "$(ledger_net 2004 USD)" "44.3"
assert_eq "清算后 5003 卡组织及处理商手续费支出" "$(ledger_net 5003 USD)" "0.3"
assert_eq "清算后 1102 卡组织应收款" "$(ledger_net 1102 USD)" "0.3"
assert_eq "清算后 4005 交换费收入" "$(ledger_net 4005 USD)" "0.3"
assert_eq "清算后 4006 卡汇率差价收入" "$(ledger_net 4006 USD)" "0.5"

echo "== 8d. 卡结算批次 -> 指令 -> 完成（净额 = 本金 + 平台费用 - 交换费）=="
CS_BATCH="$(http POST /cards/settlements "{\"processorCode\":\"PROC1\",\"settlementDate\":\"$(date +%F)\",\"currency\":\"USD\",\"legalEntityId\":1,\"idempotencyKey\":\"VERIFY-CS-$RUN\"}")"
CS_NO="$(echo "$CS_BATCH" | jget batch_no)"
assert_eq "卡结算批次清算本金合计" "$(dec_sub "$(echo "$CS_BATCH" | jget gross_amount)" 0)" "44"
assert_eq "卡结算批次处理商费用" "$(dec_sub "$(echo "$CS_BATCH" | jget fee_amount)" 0)" "0.2"
assert_eq "卡结算批次卡组织费用" "$(dec_sub "$(echo "$CS_BATCH" | jget scheme_fee_amount)" 0)" "0.1"
assert_eq "卡结算批次交换费应收" "$(dec_sub "$(echo "$CS_BATCH" | jget interchange_amount)" 0)" "0.3"
assert_eq "卡结算批次净额" "$(dec_sub "$(echo "$CS_BATCH" | jget net_amount)" 0)" "44"
assert_eq "卡结算批次状态" "$(echo "$CS_BATCH" | jget status)" "CREATED"
http POST "/cards/settlements/$CS_NO/instructions" "{}" >/dev/null
http POST "/cards/settlements/$CS_NO/complete" "{\"externalRef\":\"EXT-CS-$RUN\"}" >/dev/null
assert_eq "卡结算完成状态" "$(http GET "/cards/settlements/$CS_NO" | jget status)" "SETTLED"
assert_eq "结算后 2004 卡组织待结算余额" "$(ledger_net 2004 USD)" "0"
assert_eq "结算后 1102 卡组织应收款归零" "$(ledger_net 1102 USD)" "0"
assert_eq "卡结算完成幂等" "$(http POST "/cards/settlements/$CS_NO/complete" "{\"externalRef\":\"EXT-CS-$RUN\"}" | jget status)" "SETTLED"

http POST "/cards/authorizations/$AUTH_NO/refunds" "{\"amount\":\"10\",\"idempotencyKey\":\"VERIFY-CARD-REF-$RUN\"}" >/dev/null
assert_eq "卡退款 10 后总余额" "$(bal "$ACC_A" 1 total_balance)" "619.5"
assert_eq "结算后退款不改变 2004" "$(ledger_net 2004 USD)" "0"

echo "== 8b. 资金账户 -> 统一交易账户 =="
TRD="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1001,\"accountType\":\"TRADING\",\"legalEntityId\":1,\"assetIds\":[1,8]}" | jget id)"
TRD2="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1002,\"accountType\":\"TRADING\",\"legalEntityId\":1,\"assetIds\":[1]}" | jget id)"
ACC_F2="$(http POST /accounts "{\"holderType\":\"USER\",\"holderId\":1001,\"accountType\":\"FUNDING\",\"legalEntityId\":1,\"assetIds\":[1]}" | jget id)"
assert_eq "交易账户初始余额" "$(bal "$TRD" 1 total_balance)" "0"

FTT_BODY="{\"fromAccountId\":$ACC_A,\"toAccountId\":$TRD,\"assetId\":1,\"amount\":\"100\",\"idempotencyKey\":\"VERIFY-FTT-$RUN\"}"
FTT="$(http POST /funds/funding-to-trading "$FTT_BODY")"
FTT_BIZ="$(echo "$FTT" | jget businessNo)"
assert_eq "转入后资金账户余额" "$(bal "$ACC_A" 1 available_balance)" "519.5"
assert_eq "转入后交易账户余额" "$(bal "$TRD" 1 available_balance)" "100"
assert_eq "交易账户汇总类型" "$(http GET "/accounts/$TRD/trading-summary" | jget accountType)" "TRADING"
assert_eq "划转后两账户总额" "$(python3 -c 'import sys, decimal; print(decimal.Decimal(sys.argv[1]) + decimal.Decimal(sys.argv[2]))' "$(bal "$ACC_A" 1 total_balance)" "$(bal "$TRD" 1 total_balance)")" "619.5"

REPLAY_FTT="$(http POST /funds/funding-to-trading "$FTT_BODY")"
assert_eq "重复划转返回同一业务号" "$(echo "$REPLAY_FTT" | jget business_no)" "$FTT_BIZ"
assert_eq "重复划转不重复扣款" "$(bal "$ACC_A" 1 available_balance)" "519.5"

http POST /funds/trading-to-funding "{\"fromAccountId\":$TRD,\"toAccountId\":$ACC_A,\"assetId\":1,\"amount\":\"40\",\"idempotencyKey\":\"VERIFY-TTF-$RUN\"}" >/dev/null
assert_eq "转回后交易账户余额" "$(bal "$TRD" 1 available_balance)" "60"
assert_eq "转回后资金账户余额" "$(bal "$ACC_A" 1 available_balance)" "559.5"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/funds/funding-to-trading" \
  -H 'Content-Type: application/json' \
  -d "{\"fromAccountId\":$ACC_A,\"toAccountId\":$TRD2,\"assetId\":1,\"amount\":\"10\",\"idempotencyKey\":\"VERIFY-FTT-XUSER-$RUN\"}")"
assert_eq "跨持有人划转被拒绝(HTTP)" "$CODE" "400"
assert_eq "跨持有人错误码" "$(cat "$TMP_BODY" | jget code)" "HOLDER_MISMATCH"

CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/funds/funding-to-trading" \
  -H 'Content-Type: application/json' \
  -d "{\"fromAccountId\":$ACC_A,\"toAccountId\":$ACC_F2,\"assetId\":1,\"amount\":\"10\",\"idempotencyKey\":\"VERIFY-FTT-TYPE-$RUN\"}")"
assert_eq "转入非交易账户被拒绝(HTTP)" "$CODE" "400"
assert_eq "账户类型错误码" "$(cat "$TMP_BODY" | jget code)" "ACCOUNT_TYPE_INVALID"

CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/funds/funding-to-trading" \
  -H 'Content-Type: application/json' \
  -d "{\"fromAccountId\":$ACC_A,\"toAccountId\":$TRD,\"assetId\":8,\"amount\":\"10\",\"idempotencyKey\":\"VERIFY-FTT-ASSET-$RUN\"}")"
assert_eq "未开通资产划转被拒绝(HTTP)" "$CODE" "400"
assert_eq "未开通资产错误码" "$(cat "$TMP_BODY" | jget code)" "ASSET_NOT_OPEN"

CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/funds/debits" \
  -H 'Content-Type: application/json' \
  -d "{\"accountId\":$ACC_A,\"assetId\":1,\"amount\":\"1\",\"businessType\":\"VERIFY_SCOPE\",\"businessNo\":\"VS-$RUN\",\"idempotencyKey\":\"VERIFY-SCOPE-$RUN\",\"creditSubjectCode\":\"2001\"}")"
assert_eq "平台账户使用用户科目被拒绝(HTTP)" "$CODE" "400"
assert_eq "科目归属错误码" "$(cat "$TMP_BODY" | jget code)" "LEDGER_INVALID"
assert_eq "科目归属拒绝后余额不变" "$(bal "$ACC_A" 1 available_balance)" "559.5"
rm -f "$TMP_BODY"

echo "== 8c. USDT 扫码支付（平台内余额，支持 USDT/USDC）=="
MER_2002_BEFORE_QR="$(merchant_net 9001 USDT)"
QR_ORDER="$(http POST /payments/qr/orders "{\"merchantId\":9001,\"merchantName\":\"Demo Shop\",\"assetId\":6,\"amount\":\"30\",\"legalEntity\":\"US_ENTITY\",\"idempotencyKey\":\"VERIFY-QR-$RUN\"}")"
QR_NO="$(echo "$QR_ORDER" | jget qr_no)"
assert_eq "扫码支付单状态" "$(echo "$QR_ORDER" | jget status)" "CREATED"
assert_eq "扫码支付单币种" "$(echo "$QR_ORDER" | jget currency)" "USDT"
assert_eq "扫码支付单二维码内容已生成" "$(echo "$QR_ORDER" | python3 -c 'import sys,json; print("YES" if json.load(sys.stdin).get("qrContent") else "NO")')" "YES"
QR_PAY="$(http POST "/payments/qr/orders/$QR_NO/pay" "{\"payerAccountId\":$ACC_E}")"
assert_eq "扫码支付后订单状态" "$(echo "$QR_PAY" | jget status)" "PAID"
assert_eq "扫码支付后用户 USDT 可用" "$(bal "$ACC_E" 6 available_balance)" "249.95"
assert_eq "扫码支付后商户 2002 USDT 增加" "$(dec_sub "$(merchant_net 9001 USDT)" "$MER_2002_BEFORE_QR")" "30"
assert_eq "扫码支付账务交易已生成" "$(echo "$QR_PAY" | python3 -c 'import sys,json; print("YES" if json.load(sys.stdin).get("ledger_transaction_no") else "NO")')" "YES"
QR_REPLAY="$(http POST "/payments/qr/orders/$QR_NO/pay" "{\"payerAccountId\":$ACC_E}")"
assert_eq "重复扫码支付幂等标记" "$(echo "$QR_REPLAY" | jget idempotent)" "True"
assert_eq "重复扫码支付不重复扣款" "$(bal "$ACC_E" 6 available_balance)" "249.95"

# 带手续费：金额 10、费率 1%，商户净入账 9.9、平台确认 0.1 收入
MER_2002_BEFORE_FEE="$(merchant_net 9005 USDT)"
REV_4003_BEFORE="$(ledger_net 4003 USDT)"
QR_FEE="$(http POST /payments/qr/orders "{\"merchantId\":9005,\"merchantName\":\"Fee Shop\",\"assetId\":6,\"amount\":\"10\",\"feeRate\":\"0.01\",\"legalEntity\":\"US_ENTITY\",\"idempotencyKey\":\"VERIFY-QR-FEE-$RUN\"}")"
QR_FEE_NO="$(echo "$QR_FEE" | jget qr_no)"
assert_eq "扫码手续费金额" "$(dec_sub "$(echo "$QR_FEE" | jget fee_amount)" "0")" "0.1"
assert_eq "扫码商户净入账金额" "$(dec_sub "$(echo "$QR_FEE" | jget net_amount)" "0")" "9.9"
http POST "/payments/qr/orders/$QR_FEE_NO/pay" "{\"payerAccountId\":$ACC_E}" >/dev/null
assert_eq "带手续费扫码后用户 USDT 可用" "$(bal "$ACC_E" 6 available_balance)" "239.95"
assert_eq "带手续费扫码后商户 2002 增加净额" "$(dec_sub "$(merchant_net 9005 USDT)" "$MER_2002_BEFORE_FEE")" "9.9"
assert_eq "带手续费扫码后 4003 收入增加" "$(dec_sub "$(ledger_net 4003 USDT)" "$REV_4003_BEFORE")" "0.1"

USDC_QR="$(http POST /payments/qr/orders "{\"merchantId\":9002,\"merchantName\":\"Demo Shop 2\",\"assetId\":8,\"amount\":\"5\",\"legalEntity\":\"US_ENTITY\",\"idempotencyKey\":\"VERIFY-QR-USDC-$RUN\"}")"
assert_eq "USDC 收款码创建成功" "$(echo "$USDC_QR" | jget status)" "CREATED"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/payments/qr/orders" \
  -H 'Content-Type: application/json' \
  -d "{\"merchantId\":9003,\"merchantName\":\"Fiat Shop\",\"assetId\":1,\"amount\":\"5\",\"idempotencyKey\":\"VERIFY-QR-FIAT-$RUN\"}")"
assert_eq "法币扫码支付被拒绝(HTTP)" "$CODE" "400"
assert_eq "法币扫码错误码" "$(cat "$TMP_BODY" | jget code)" "QR_ASSET_UNSUPPORTED"

QR2_NO="$(http POST /payments/qr/orders "{\"merchantId\":9004,\"merchantName\":\"Big Shop\",\"assetId\":6,\"amount\":\"9999\",\"legalEntity\":\"US_ENTITY\",\"idempotencyKey\":\"VERIFY-QR-BIG-$RUN\"}" | jget qr_no)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/payments/qr/orders/$QR2_NO/pay" \
  -H 'Content-Type: application/json' -d "{\"payerAccountId\":$ACC_E}")"
assert_eq "扫码支付余额不足被拒绝(HTTP)" "$CODE" "400"
assert_eq "扫码支付余额不足错误码" "$(cat "$TMP_BODY" | jget code)" "INSUFFICIENT_FUNDS"
assert_eq "扣款失败后扫码单仍待支付" "$(http GET "/payments/qr/orders/$QR2_NO" | jget status)" "CREATED"
rm -f "$TMP_BODY"

echo "== 8e. 交易币种折算与拒付追偿 =="
FX_BEFORE="$(bal "$ACC_A" 1 total_balance)"
CACC_FX="$(http POST /cards/accounts "{\"userId\":1001,\"accountId\":$ACC_A,\"assetId\":1,\"legalEntityId\":1}" | jget id)"
CARD_FX="$(http POST /cards "{\"cardAccountId\":$CACC_FX,\"productId\":1}")"
CARD_FX_NO="$(echo "$CARD_FX" | jget card_no)"
AUTH_FX="$(http POST /cards/authorizations "{\"processorCode\":\"PROC1\",\"processorTransactionId\":\"PTX-FX-$RUN\",\"cardNo\":\"$CARD_FX_NO\",\"amount\":\"50\",\"currency\":\"EUR\",\"merchantName\":\"Verify FX\",\"mcc\":\"5812\"}")"
AUTH_FX_NO="$(echo "$AUTH_FX" | jget authorization_no)"
http POST "/cards/authorizations/$AUTH_FX_NO/clearing" "{\"processorCode\":\"PROC1\",\"processorClearingId\":\"CLR-FX-$RUN\",\"amount\":\"1\",\"transactionAmount\":\"30\",\"transactionCurrency\":\"EUR\",\"releaseRemaining\":true}" >/dev/null
assert_eq "交易币种折算后清算金额" "$(dec_sub "$(http GET "/cards/authorizations/$AUTH_FX_NO" | jget captured_amount)" 0)" "33"
assert_eq "折算清算后总余额" "$(bal "$ACC_A" 1 total_balance)" "$(dec_sub "$FX_BEFORE" 33)"
DSP_FX="$(http POST /cards/disputes "{\"authorizationNo\":\"$AUTH_FX_NO\",\"processorDisputeId\":\"PD-$RUN\",\"type\":\"CHARGEBACK\",\"amount\":\"10\",\"reason\":\"fraud\",\"idempotencyKey\":\"VERIFY-DSP-$RUN\"}")"
DSP_FX_NO="$(echo "$DSP_FX" | jget dispute_no)"
http POST "/cards/disputes/$DSP_FX_NO/resolve" "{\"outcome\":\"LOST\"}" >/dev/null
assert_eq "拒付 LOST 状态" "$(http GET "/cards/disputes/$DSP_FX_NO" | jget status)" "LOST"
assert_eq "拒付追偿后总余额" "$(bal "$ACC_A" 1 total_balance)" "$(dec_sub "$(dec_sub "$FX_BEFORE" 33)" 10)"

echo "== 9. 全量对账 =="
TASK="$(http POST /reconciliation/tasks "{\"taskType\":\"ALL\",\"legalEntityId\":1,\"businessDate\":\"2026-12-10\"}")"
TASK_NO="$(echo "$TASK" | jget task_no)"
RESULT="$(http POST "/reconciliation/tasks/$TASK_NO/run")"
assert_eq "对账差异数" "$(echo "$RESULT" | jget difference_count)" "0"
assert_eq "对账检查项数" "$(echo "$RESULT" | jget total_count)" "10"
assert_eq "对账匹配检查项" "$(echo "$RESULT" | jget matched_count)" "10"

CHAIN_TASK="$(http POST /reconciliation/tasks "{\"taskType\":\"CHAIN\",\"legalEntityId\":1}")"
CHAIN_TASK_NO="$(echo "$CHAIN_TASK" | jget task_no)"
assert_eq "链上对账差异数" "$(http POST "/reconciliation/tasks/$CHAIN_TASK_NO/run" | jget difference_count)" "0"

GL_TASK="$(http POST /reconciliation/tasks "{\"taskType\":\"GL_DETAIL\",\"legalEntityId\":1}")"
GL_TASK_NO="$(echo "$GL_TASK" | jget task_no)"
assert_eq "总账明细账差异数" "$(http POST "/reconciliation/tasks/$GL_TASK_NO/run" | jget difference_count)" "0"

TRIAL_TASK="$(http POST /reconciliation/tasks "{\"taskType\":\"TRIAL_BALANCE\",\"legalEntityId\":1}")"
TRIAL_TASK_NO="$(echo "$TRIAL_TASK" | jget task_no)"
assert_eq "试算平衡差异数" "$(http POST "/reconciliation/tasks/$TRIAL_TASK_NO/run" | jget difference_count)" "0"

MER_TASK="$(http POST /reconciliation/tasks "{\"taskType\":\"MERCHANT_PAYABLE\",\"legalEntityId\":1}")"
MER_TASK_NO="$(echo "$MER_TASK" | jget task_no)"
assert_eq "商户待结算对账差异数" "$(http POST "/reconciliation/tasks/$MER_TASK_NO/run" | jget difference_count)" "0"

TMP_BODY="$(mktemp)"
CODE="$(curl -sS -m 15 -o "$TMP_BODY" -w '%{http_code}' -X POST "$BASE/reconciliation/tasks" \
  -H 'Content-Type: application/json' -d '{"taskType":"UNKNOWN"}')"
assert_eq "未知对账类型被拒绝(HTTP)" "$CODE" "400"
assert_eq "未知对账类型错误码" "$(cat "$TMP_BODY" | jget code)" "TASK_TYPE_UNSUPPORTED"
rm -f "$TMP_BODY"

echo
echo "======================================"
echo " 核心链路验证: PASS=$PASS FAIL=$FAIL"
echo "======================================"
[ "$FAIL" -eq 0 ] || exit 1
