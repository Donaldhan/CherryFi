已按 CherryFi 当前 GitHub `main` 分支整理。手册以实际 Java 服务方法为入口，重点标记了**真实 SQL 更新、Ledger 分录、幂等键和当前实现限制**。

源码对照版

V1.0

基于当前 main 分支

# CherryFi 全业务场景 Ledger 分录与数据库变更对照手册

**版本：V1.0**\
**分析基准：Donaldhan/CherryFi 当前 main 分支**\
**技术栈：Java 17 / Spring Boot 3.3 / Spring JDBC / MySQL 8.0**

---

# 1. 文档说明

## 1.1 文档目的

本文用于对照 CherryFi 源码，梳理所有涉及资金变化的业务流程，包括：

- 业务入口方法及调用链。
- 业务状态流转。
- 数据库表及 SQL 更新。
- Ledger 会计科目及借贷分录。
- 用户余额、平台账务余额和 Treasury 余额变化。
- 幂等键及重复请求处理。
- 当前 Mock 实现与生产系统的差异。

本文中的分录、状态及 SQL 行为以当前代码为准；生产化建议单独标记，不将设计建议描述为已有实现。

## 1.2 核心业务架构

CherryFi 是一个模块化单体，所有模块共用 MySQL 数据库。

```
Account
   |
   v
FundsService
   |
   +------> account_balance
   |
   +------> account_hold
   |
   v
LedgerService
   |
   +------> ledger_transaction
   |
   +------> ledger_entry
   |
   +------> ledger_account_balance
   |
   +------> ledger_outbox

Payment / Card / Custody / QR Payment
   |
   +------> 各自的业务单据
   |
   +------> FundsService
```

核心职责：

| 模块             | 职责           | 是否直接修改用户余额 |
| -------------- | ------------ | ---------- |
| Account        | 用户、账户、资产开通   | 否          |
| Funds          | 用户资金操作       | 是，唯一入口     |
| Ledger         | 复式记账         | 更新账务余额     |
| Payment        | 法币入金、出金、退款   | 否          |
| Card           | 卡授权、清算、退款、拒付 | 否          |
| QR Payment     | 稳定币扫码支付      | 否          |
| Custody        | 链上充提、归集      | 否          |
| Treasury       | 平台资金账户及内部调拨  | 维护平台资金视图   |
| Reconciliation | 多维对账及差异发现    | 否          |

**核心边界：**

1. 业务模块不允许绕过 Funds 直接修改用户余额。
2. Ledger 分录是会计事实，不能直接修改或删除。
3. Treasury 余额不等于 Ledger 科目余额。
4. 业务单据状态、资金状态、账务状态和外部执行状态相互独立。

---

# 2. 核心数据库表

## 2.1 用户资金表

| 表               | 作用        |
| --------------- | --------- |
| account         | 账户主体      |
| account_asset   | 账户开通的资产   |
| account_balance | 用户余额投影    |
| account_hold    | 用户冻结资金明细  |
| funds_operation | 资金操作审计及幂等 |

余额不变量：

```
total_balance = available_balance + frozen_balance
```

## 2.2 Ledger 表

| 表                      | 作用         |
| ---------------------- | ---------- |
| ledger_subject         | 会计科目定义     |
| ledger_account         | 会计明细账户     |
| ledger_transaction     | 一笔账务交易     |
| ledger_entry           | 不可变借贷分录    |
| ledger_account_balance | 明细账户借贷余额快照 |
| ledger_outbox          | 账务事件发布记录   |

核心关系：

```
ledger_subject
      |
      v
ledger_account
      |
      +------ ledger_entry
      |
      +------ ledger_account_balance

ledger_transaction
      |
      +------ ledger_entry
      |
      +------ ledger_outbox
```

注意：CherryFi 当前采用明细账模式，总账按科目汇总推导，不单独物化总账余额。

## 2.3 业务表

| 业务域             | 业务表                                                                                                  |
| --------------- | ---------------------------------------------------------------------------------------------------- |
| Payment         | payment_order、payment_attempt、payment_channel_event、refund_order                                     |
| Card            | card_authorization、card_authorization_event、card_clearing、card_clearing_fee、card_refund、card_dispute |
| Card Settlement | card_settlement_batch、card_settlement_item、card_settlement_instruction                               |
| QR Payment      | qr_payment_order                                                                                     |
| Custody         | deposit_order、withdrawal_order、blockchain_transaction、blockchain_event                               |
| Treasury        | treasury_account、treasury_account_balance、settlement_order、external_transaction                      |
| Reconciliation  | reconciliation_task、reconciliation_difference                                                        |

---

# 3. Ledger 会计科目

## 3.1 资产类

| 科目   | 名称                     | 正常方向 |
| ---- | ---------------------- | ---- |
| 1001 | BANK_DEPOSIT           | 借    |
| 1002 | CHAIN_WALLET_ASSET     | 借    |
| 1101 | PAYMENT_RECEIVABLE     | 借    |
| 1102 | CARD_SCHEME_RECEIVABLE | 借    |
| 1301 | EXCHANGE_INVENTORY     | 借    |

## 3.2 负债类

| 科目   | 名称                        | 正常方向 |
| ---- | ------------------------- | ---- |
| 2001 | USER_AVAILABLE_LIABILITY  | 贷    |
| 2002 | MERCHANT_PAYABLE          | 贷    |
| 2003 | USER_FROZEN_LIABILITY     | 贷    |
| 2004 | CARD_SCHEME_PAYABLE       | 贷    |
| 2101 | REFUND_PAYABLE            | 贷    |
| 2301 | EXCHANGE_CLEARING_PAYABLE | 贷    |

## 3.3 收入类

| 科目   | 名称                           | 正常方向 |
| ---- | ---------------------------- | ---- |
| 4001 | EXCHANGE_REVENUE             | 贷    |
| 4002 | WITHDRAWAL_FEE_REVENUE       | 贷    |
| 4003 | MERCHANT_FEE_REVENUE         | 贷    |
| 4004 | CARD_TRANSACTION_FEE_REVENUE | 贷    |
| 4005 | INTERCHANGE_REVENUE          | 贷    |
| 4006 | CARD_FX_SPREAD_REVENUE       | 贷    |

## 3.4 费用类

| 科目   | 名称                      | 正常方向 |
| ---- | ----------------------- | ---- |
| 5001 | PAYMENT_FEE_EXPENSE     | 借    |
| 5002 | CHAIN_NETWORK_FEE       | 借    |
| 5003 | CARD_SCHEME_FEE_EXPENSE | 借    |

说明：

- 1301、2101、2301 当前是预留科目，没有对应完整业务流程。
- 4006 用于区分卡汇率价差收入。
- 科目正常方向不代表反向冲正时也使用同一方向。

---

# 4. Ledger 核心记账机制

## 4.1 统一调用入口

核心方法：

```
LedgerService.post(PostCommand cmd)
```

调用流程：

```
post()
  |
  +-- 查询是否存在相同业务交易
  |
  +-- doPost()
       |
       +-- validateBalanced()
       |
       +-- resolveAccounts()
       |
       +-- INSERT ledger_transaction
       |
       +-- INSERT ledger_entry
       |
       +-- applyBalanceDelta()
       |
       +-- writeOutbox()
       |
       +-- COMMIT
```

## 4.2 Ledger 关键 SQL

新增账务交易：

```
INSERT INTO ledger_transaction (
    id,
    transaction_no,
    business_type,
    business_no,
    business_event_type,
    idempotency_key,
    transaction_type,
    legal_entity,
    currency,
    transaction_status,
    reversal_of,
    description,
    business_time,
    posted_at
)
VALUES (...);
```

新增分录：

```
INSERT INTO ledger_entry (
    id,
    transaction_id,
    transaction_no,
    line_no,
    ledger_account_id,
    subject_id,
    currency,
    network,
    entry_type,
    amount,
    business_type,
    business_no,
    legal_entity,
    description
)
VALUES (...);
```

更新账务余额：

```
INSERT INTO ledger_account_balance (
    ledger_account_id,
    currency,
    network,
    debit_total,
    credit_total,
    version,
    updated_at
)
VALUES (?, ?, ?, ?, ?, 0, NOW(3))
ON DUPLICATE KEY UPDATE
    debit_total = debit_total + VALUES(debit_total),
    credit_total = credit_total + VALUES(credit_total),
    version = version + 1,
    updated_at = NOW(3);
```

新增 Outbox：

```
INSERT INTO ledger_outbox (
    event_id,
    aggregate_type,
    aggregate_id,
    event_type,
    payload,
    publish_status,
    retry_count,
    created_at
)
VALUES (?, 'LEDGER', ?, 'LEDGER_POSTED', ?, 'NEW', 0, NOW(3));
```

## 4.3 关键一致性规则

1. 每笔账务交易至少两条分录。
2. 每个币种分别校验借贷平衡。
3. 分录金额必须大于零。
4. 账务账户的币种和网络必须与分录一致。
5. 分录不可 UPDATE / DELETE。
6. 账务余额快照可以由历史分录重建。
7. 账务交易和 Outbox 在同一事务提交。

业务唯一键：

```
(legal_entity,
 business_type,
 business_no,
 business_event_type)
```

账务幂等查询通过上述业务唯一维度完成。

---

# 5. 第一类：Funds 用户资金操作

所有用户资金操作最终都进入：

```
com.cherryfi.funds.FundsService
```

## 5.1 HOLD：冻结资金

入口：

```
FundsService.hold(
    accountId,
    assetId,
    businessType,
    businessNo,
    amount,
    idempotencyKey
)
```

状态：

```
无冻结记录
    |
    v
ACTIVE
```

示例：冻结 300 USD。

SQL：

```
UPDATE account_balance
SET available_balance = available_balance - 300,
    frozen_balance = frozen_balance + 300,
    version = version + 1
WHERE account_id = ?
  AND asset_id = ?
  AND available_balance >= 300;
```

新增 `account_hold`：

```
hold_amount      = 300
consumed_amount  = 0
released_amount  = 0
status           = ACTIVE
```

Ledger：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 2001 | 300 |
| 贷  | 2003 | 300 |

余额：

| 字段                | 变化   |
| ----------------- | ---- |
| total_balance     | 不变   |
| available_balance | -300 |
| frozen_balance    | +300 |

幂等：

```
funds_operation.idempotency_key
```

同时使用：

```
idempotencyKey + LEDGER_SUFFIX
```

作为 Ledger 调用幂等键。

## 5.2 RELEASE：释放冻结

入口：

```
FundsService.release(holdNo, amount, idempotencyKey)
```

状态：

```
ACTIVE
  |
  +--> PARTIALLY_RELEASED
  |
  +--> RELEASED
```

SQL：

```
UPDATE account_hold
SET released_amount = released_amount + ?,
    status = CASE
        WHEN hold_amount - consumed_amount
             - (released_amount + ?) = 0
        THEN 'RELEASED'
        ELSE 'PARTIALLY_RELEASED'
    END
WHERE hold_no = ?
  AND hold_amount - consumed_amount - released_amount >= ?;
```

```
UPDATE account_balance
SET available_balance = available_balance + ?,
    frozen_balance = frozen_balance - ?,
    version = version + 1
WHERE account_id = ?
  AND asset_id = ?
  AND frozen_balance >= ?;
```

Ledger：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 2003 | 300 |
| 贷  | 2001 | 300 |

余额：

```
available +300
frozen    -300
total     不变
```

幂等键：调用方传入的 `idempotencyKey`，唯一落在 `funds_operation`。

## 5.3 COMMIT：消耗冻结资金

入口：

```
FundsService.commit(
    holdNo,
    amount,
    idempotencyKey,
    creditSubjectCode
)
```

实际进入：

```
commitWithFee()
    -> commitCore()
```

状态：

```
ACTIVE
  |
  +--> PARTIALLY_CONSUMED
  |
  +--> CONSUMED
```

SQL：

```
UPDATE account_hold
SET consumed_amount = consumed_amount + ?,
    status = CASE
        WHEN hold_amount
             - (consumed_amount + ?)
             - released_amount = 0
        THEN 'CONSUMED'
        ELSE 'PARTIALLY_CONSUMED'
    END
WHERE hold_no = ?
  AND hold_amount - consumed_amount - released_amount >= ?;
```

```
UPDATE account_balance
SET total_balance = total_balance - ?,
    frozen_balance = frozen_balance - ?,
    version = version + 1
WHERE account_id = ?
  AND asset_id = ?
  AND frozen_balance >= ?
  AND total_balance >= ?;
```

法币出金：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 2003 | 300 |
| 贷  | 1001 | 300 |

卡清算：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 2003 | 100 |
| 贷  | 2004 | 100 |

余额：

```
total  -300
frozen -300
available 不变
```

幂等键：调用方传入的 `idempotencyKey`。

## 5.4 CREDIT：增加用户资金

入口：

```
FundsService.credit(
    accountId,
    assetId,
    amount,
    businessType,
    businessNo,
    idempotencyKey,
    debitSubjectCode
)
```

SQL：

```
UPDATE account_balance
SET total_balance = total_balance + ?,
    available_balance = available_balance + ?,
    version = version + 1
WHERE account_id = ?
  AND asset_id = ?;
```

Ledger：

```
借：调用方指定的资产/应收科目
贷：2001 USER_AVAILABLE_LIABILITY
```

例如法币入金：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 1101 | 500 |
| 贷  | 2001 | 500 |

余额：

```
total     +500
available +500
frozen    不变
```

## 5.5 DEBIT：扣减用户可用资金

入口：

```
FundsService.debit(
    accountId,
    assetId,
    amount,
    businessType,
    businessNo,
    idempotencyKey,
    creditSubjectCode
)
```

SQL：

```
UPDATE account_balance
SET total_balance = total_balance - ?,
    available_balance = available_balance - ?,
    version = version + 1
WHERE account_id = ?
  AND asset_id = ?
  AND available_balance >= ?;
```

Ledger：

```
借：2001 USER_AVAILABLE_LIABILITY
贷：调用方指定的资产/结算科目
```

例如退款：

| 借贷 | 科目   | 金额  |
| -- | ---- | --- |
| 借  | 2001 | 100 |
| 贷  | 1101 | 100 |

## 5.6 TRANSFER：用户账户内部转账

入口：

```
FundsService.transfer(
    fromAccountId,
    fromAssetId,
    toAccountId,
    toAssetId,
    amount,
    idempotencyKey
)
```

SQL：

```
UPDATE account_balance
SET total_balance = total_balance - ?,
    available_balance = available_balance - ?
WHERE account_id = ?
  AND asset_id = ?
  AND available_balance >= ?;
```

```
UPDATE account_balance
SET total_balance = total_balance + ?,
    available_balance = available_balance + ?
WHERE account_id = ?
  AND asset_id = ?;
```

Ledger：

| 借贷 | 科目           | 金额  |
| -- | ------------ | --- |
| 借  | 2001 转出方明细账户 | 100 |
| 贷  | 2001 转入方明细账户 | 100 |

余额：

```
A：total -100，available -100
B：total +100，available +100
```

校验：

- 同资产。
- 同法律实体。
- 两边账户均 ACTIVE。
- 转出账户可用余额足够。

## 5.7 Funding 与 Trading 账户互转

入口：

```
FundsService.fundingToTrading()
FundsService.tradingToFunding()
```

底层：

```
userAccountTransfer()
```

Ledger：

Funding → Trading：

```
借 2001 Funding
贷 2001 Trading
```

Trading → Funding：

```
借 2001 Trading
贷 2001 Funding
```

数据库：

- 两个账户的 `account_balance` 同事务更新。
- `funds_operation` 新增操作记录。
- `ledger_transaction` 新增账务交易。
- `ledger_entry` 新增两条分录。
- `ledger_account_balance` 更新两个明细账户。

幂等：`funds_operation.idempotency_key`。

校验：

- 同一持有人。
- 同一法律实体。
- 同一资产。
- 账户类型符合转入、转出方向。

---

# 6. 第二类：Payment 法币支付

入口：

```
com.cherryfi.payment.PaymentService
```

## 6.1 法币入金

入口：

```
createDeposit()
confirmDeposit()
callback()
```

状态：

```
READY
  |
  +--> PROCESSING
  |
  +--> RISK_PENDING
  |
  +--> SUCCEEDED
  |
  +--> FAILED
```

### 创建入金单

`createDeposit()`：

新增 `payment_order`：

```
direction       = INBOUND
payment_type    = FIAT_DEPOSIT
status          = READY
ledger_status   = NOT_POSTED
```

不改变余额，不产生 Ledger。

### 入金确认

`confirmDeposit()`：

调用：

```
fundsService.credit(
    accountId,
    assetId,
    amount,
    PAYMENT_DEPOSIT,
    paymentNo,
    "PAYMENT_DEPOSIT:" + paymentNo,
    1101
)
```

Ledger：

| 借贷 | 科目            | 金额    |
| -- | ------------- | ----- |
| 借  | 1101 支付渠道应收   | 1,000 |
| 贷  | 2001 用户可用资金负债 | 1,000 |

数据库：

| 表                      | 操作                     |
| ---------------------- | ---------------------- |
| payment_order          | READY → SUCCEEDED      |
| account_balance        | total、available +1,000 |
| funds_operation        | 新增 CREDIT              |
| ledger_transaction     | 新增 PAYMENT_DEPOSIT     |
| ledger_entry           | 新增两条分录                 |
| ledger_account_balance | 更新 1101、2001           |
| ledger_outbox          | 新增事件                   |

幂等：

```
payment_order:
(legal_entity, idempotency_key)

funds_operation:
PAYMENT_DEPOSIT + paymentNo

ledger_transaction:
(legal_entity, PAYMENT_DEPOSIT, paymentNo, POST)
```

注意：当前入金借记 1101，不代表 Treasury 银行余额已经增加。

## 6.2 法币出金

入口：

```
createWithdrawal()
settleWithdrawal()
```

状态：

```
READY
  |
  v
PROCESSING
  |
  +--> SUCCEEDED
  |
  +--> FAILED
```

渠道超时的生产语义应为 UNKNOWN，不能直接按 FAILED 释放冻结。

### 创建出金单

`createWithdrawal()`：

1. 创建 `payment_order`。
2. 调用 `FundsService.hold()`。
3. 创建 `payment_attempt`。

用户余额：

```
available - amount
frozen    + amount
total      不变
```

Ledger：

```
借 2001
贷 2003
```

### 出金成功

`settleWithdrawal(paymentNo, true)`：

调用：

```
fundsService.commit(
    holdNo,
    amount,
    "PAYMENT_WITHDRAWAL_COMMIT:" + paymentNo,
    1001
);
```

Ledger：

```
借 2003
贷 1001
```

数据库：

- account_balance：total、frozen 减少。
- account_hold：consumed_amount 增加。
- payment_order：SUCCEEDED / POSTED。
- payment_attempt：SUCCEEDED。
- funds_operation：新增 COMMIT。
- Ledger：新增出金分录。

### 出金失败

调用：

```
fundsService.release(
    holdNo,
    amount,
    "PAYMENT_WITHDRAWAL_RELEASE:" + paymentNo
);
```

Ledger：

```
借 2003
贷 2001
```

数据库：

- account_balance：available 增加、frozen 减少。
- account_hold：released_amount 增加。
- payment_order：FAILED / RELEASED。
- payment_attempt：FAILED。

幂等：订单创建使用请求 idempotencyKey；冻结、扣款、释放使用各自的业务前缀 + paymentNo。

## 6.3 入金退款

入口：

```
PaymentService.refund()
```

状态：

```
refund_order:
PROCESSING -> SUCCEEDED
```

创建 `refund_order`：

```
refund_type  = USER_REQUEST
status       = PROCESSING
ledger_status = NOT_POSTED
```

调用：

```
fundsService.debit(
    accountId,
    assetId,
    amount,
    PAYMENT_REFUND,
    refundNo,
    "PAYMENT_REFUND:" + refundNo,
    1101
);
```

Ledger：

```
借 2001
贷 1101
```

数据库：

- account_balance：total、available 减少。
- payment_order.refunded_amount 增加。
- refund_order：SUCCEEDED / POSTED。
- funds_operation 新增 DEBIT。
- Ledger 新增两条分录。

幂等：`refund_order.idempotency_key`。

限制：当前演示只支持 INBOUND 入金退款，不是完整银行退款执行流程。

## 6.4 渠道回调

入口：

```
PaymentService.callback(
    channelCode,
    eventId,
    paymentNo,
    eventStatus
)
```

幂等：

```
(channel_code, event_id)
```

数据库：

- 新增 `payment_channel_event`。
- 成功事件调用 `confirmDeposit()`。
- 失败/退回事件在订单尚未成功时更新订单状态。

注意：当前回调示例中 `signature_valid` 写入 1，属于 Mock 行为，不能视为已经完成真实渠道签名校验。

---

# 7. 第三类：Card 发卡业务

入口：

```
com.cherryfi.card.CardService
com.cherryfi.card.CardSettlementService
```

## 7.1 卡授权

入口：

```
CardService.authorize()
```

幂等：

```
(processor_code, processor_transaction_id)
```

状态：

```
AUTHORIZED
```

处理：

1. 查询卡和卡账户。
2. 生成 authorizationNo。
3. 调用 Funds.hold。
4. 插入 card_authorization。
5. 插入 card_authorization_event。

Ledger：

```
借 2001
贷 2003
```

数据库：

- account_balance：available 转 frozen。
- account_hold：新增冻结单。
- card_authorization：新增授权记录。
- card_authorization_event：新增授权事件。
- funds_operation：新增 HOLD。
- Ledger：新增两条分录。

## 7.2 卡清算

入口：

```
CardService.clearing()
```

幂等：

```
(processor_code, processor_clearing_id)
```

账务业务唯一键：

```
(legal_entity, CARD_CLEARING, clearingNo, COMMIT)
```

状态：

```
AUTHORIZED
   |
   v
PARTIALLY_CAPTURED
   |
   v
CLEARED
```

同一授权可以多次清算，每次清算都有独立 clearingNo。

### 费用类型

| 费用             | 承担方      | 会计处理            |
| -------------- | -------- | --------------- |
| CARDHOLDER_FEE | 用户       | 贷 4004          |
| FX_SPREAD      | 用户       | 贷 4006          |
| PROCESSOR_FEE  | 平台       | 借 5003 / 贷 2004 |
| SCHEME_FEE     | 平台       | 借 5003 / 贷 2004 |
| INTERCHANGE    | 卡组织支付给平台 | 借 1102 / 贷 4005 |

### 示例

清算本金 100，用户手续费 2，处理商费用 1，卡组织费用 0.5，交换费 0.8。

分录：

```
借 2003    102
贷 2004    100
贷 4004      2

借 5003      1.5
贷 2004      1.5

借 1102      0.8
贷 4005      0.8
```

借贷合计：

```
借方 = 104.3
贷方 = 104.3
```

### SQL / 数据库变化

调用：

```
fundsService.commitWithFees(...)
```

其内部：

- 更新 account_hold.consumed_amount。
- 更新 account_balance.total_balance。
- 更新 account_balance.frozen_balance。
- 新增 funds_operation。
- 新增 ledger_transaction。
- 新增 ledger_entry。
- 更新 ledger_account_balance。
- 新增 ledger_outbox。

然后 CardService：

- 插入 card_clearing。
- 插入 card_clearing_fee。
- 更新 card_authorization.captured_amount。
- 更新 card_authorization.remaining_hold_amount。
- 更新 authorization_status。

如果 `releaseRemaining = true` 且还有剩余冻结，额外调用 Funds.release()，产生：

```
借 2003
贷 2001
```

重要：卡手续费在清算阶段确认，不是在最终结算阶段确认。

## 7.3 卡授权撤销

入口：

```
CardService.reverseAuthorization()
```

状态：

```
AUTHORIZED / PARTIALLY_CAPTURED
   |
   v
REVERSED
```

释放剩余冻结：

```
fundsService.release(
    holdNo,
    remaining,
    "CARD_REVERSAL:" + authorizationNo
);
```

Ledger：

```
借 2003
贷 2001
```

数据库：

- account_balance：frozen 减少、available 增加。
- account_hold：released_amount 增加。
- card_authorization：reversed_amount 增加。
- remaining_hold_amount 归零。
- authorization_status 更新。

## 7.4 卡退款

入口：

```
CardService.refund()
```

幂等：

```
card_refund.idempotency_key
```

退款限制：

```
refund_amount <= captured_amount - refunded_amount
```

首先插入 `card_refund`：

```
status = PROCESSING
```

判断原清算是否已结算：

```
hasSettledClearing(authorizationNo)
```

### 尚未结算

```
借 2004
贷 2001
```

### 已经结算

```
借 1001
贷 2001
```

数据库：

- account_balance：total、available 增加。
- card_refund：SUCCEEDED。
- card_authorization.refunded_amount 增加。
- funds_operation 新增 CREDIT。
- Ledger 新增退款分录。

注意：当前卡退款只退本金，不退持卡人手续费。

## 7.5 卡拒付

入口：

```
CardSettlementService.createDispute()
CardSettlementService.resolveDispute()
```

幂等：

```
card_dispute.idempotency_key
processor_dispute_id
```

### 创建争议

```
status = OPEN
```

数据库新增 `card_dispute`。

不产生 Ledger，不修改余额。

### WON

```
OPEN -> WON
```

只更新争议状态，不产生 Ledger。

### LOST

```
OPEN -> LOST
```

调用：

```
fundsService.debit(
    accountId,
    assetId,
    amount,
    CARD_DISPUTE,
    disputeNo,
    "CARD_DISPUTE:" + disputeNo,
    1001
);
```

Ledger：

```
借 2001
贷 1001
```

数据库：

- card_dispute.status 更新为 LOST。
- account_balance.total_balance 减少。
- account_balance.available_balance 减少。
- funds_operation 新增 DEBIT。
- Ledger 新增两条分录。

\*\*需要特别核对：\*\*源码注释描述为“补回银行存款”，但实际分录是贷记 1001，即减少银行存款。生产实现必须根据银行真实扣款方向确定分录。

---

# 8. 第四类：卡组织结算

入口：

```
com.cherryfi.card.CardSettlementService
```

## 8.1 创建结算批次

入口：

```
createBatch(
    processorCode,
    settlementDate,
    currency,
    legalEntityId,
    idempotencyKey
)
```

幂等：

```
card_settlement_batch.idempotency_key
```

查询未绑定批次的清算：

```
SELECT ...
FROM card_clearing cc
JOIN card_account ca ON ca.id = cc.card_account_id
WHERE cc.processor_code = ?
  AND cc.currency = ?
  AND ca.legal_entity_id = ?
  AND cc.settlement_batch_id IS NULL;
```

计算：

```
payable = gross + processorFee + schemeFee
net = payable - interchange
```

数据库：

- 插入 card_settlement_batch。
- 插入 card_settlement_item。
- 更新 card_clearing.settlement_batch_id。

不产生 Ledger，不改变 Treasury。

注意：当前查询没有将 settlementDate 用作清算日期筛选条件。

## 8.2 生成结算指令

入口：

```
CardSettlementService.instruct()
```

状态：

```
CREATED -> INSTRUCTED
```

SQL：

```
UPDATE card_settlement_batch
SET status = 'INSTRUCTED',
    version = version + 1
WHERE batch_no = ?
  AND status = 'CREATED';
```

新增 `card_settlement_instruction`：

```
status = CREATED
amount = batch.net_amount
treasury_account_id = 指定平台资金账户
```

当前没有真实银行转账调用，也不预扣 Treasury 余额。

## 8.3 结算完成

入口：

```
CardSettlementService.complete()
```

状态：

```
CREATED / INSTRUCTED -> SETTLED
```

计算：

```
payable = gross + processorFee + schemeFee
net = payable - interchange
```

Ledger：

```
借 2004 payable
贷 1102 interchange
贷 1001 net
```

例如：

```
gross         = 1000
processorFee  = 10
schemeFee     = 5
interchange   = 8
payable       = 1015
net           = 1007
```

分录：

```
借 2004  1015
贷 1102     8
贷 1001  1007
```

数据库：

- card_settlement_batch：SETTLED。
- card_settlement_instruction：CONFIRMED。
- ledger_transaction：新增 CARD_SETTLEMENT。
- ledger_entry：新增三条分录。
- ledger_account_balance：更新 2004、1102、1001。
- treasury_account_balance：指定 Treasury 账户时扣减 net。
- external_transaction：插入模拟流水。

当前实现是 Mock 完成流程，不是真实银行转账成功回调。

---

# 9. 第五类：稳定币扫码支付

入口：

```
com.cherryfi.payment.QrPaymentService.createOrder()
com.cherryfi.payment.QrPaymentService.pay()
```

只支持 USDT / USDC。

## 9.1 创建收款码

状态：

```
CREATED
```

幂等：

```
(legal_entity, idempotency_key)
```

插入：

```
qr_payment_order
```

计算：

```
fee = amount * feeRate
net = amount - fee
```

不产生 Ledger。

## 9.2 扫码支付

状态：

```
CREATED -> PAID
```

先条件更新：

```
UPDATE qr_payment_order
SET status = 'PAID',
    payer_account_id = ?,
    version = version + 1
WHERE qr_no = ?
  AND status = 'CREATED';
```

调用：

```
fundsService.merchantCollect(...)
```

Ledger：

```
借 2001 用户可用资金负债 amount
贷 2002 商户待结算负债 net
贷 4003 商户收款手续费收入 fee
```

例如：

```
amount = 100
fee    = 1
net    = 99
```

分录：

```
借 2001 100
贷 2002  99
贷 4003   1
```

数据库：

- account_balance：用户 total、available 减少 100。
- funds_operation：新增 DEBIT。
- ledger_transaction：新增 QR_PAYMENT。
- ledger_entry：新增三条分录。
- ledger_account_balance：更新用户 2001、商户 2002、平台 4003。
- qr_payment_order：PAID，回填 ledger_transaction_no、paid_at。

幂等：

```
qr_payment_order.idempotency_key
funds_operation.idempotency_key
ledger business key
```

重要：扫码支付只是平台内部负债转移，不产生链上交易，不改变 1002，也不产生 external_transaction。

---

# 10. 第六类：Custody 链上资金业务

入口：

```
com.cherryfi.custody.CustodyService
```

当前使用 Mock，不连接真实区块链节点。

## 10.1 链上充值

入口：

```
CustodyService.simulateDeposit()
```

幂等：

```
(chain_id, tx_hash, event_index)
```

状态：

```
DETECTED -> CONFIRMING -> CONFIRMED -> CREDITED
```

数据库：

1. blockchain_transaction。
2. blockchain_event。
3. deposit_order。
4. Funds.credit。
5. external_transaction。

Ledger：

```
借 1002 链上钱包资产
贷 2001 用户可用资金负债
```

余额：

```
account_balance.total + amount
account_balance.available + amount
```

同一 MySQL 事务内完成。

重复 txHash + eventIndex 返回原充值单。

## 10.2 链上提币

入口：

```
createWithdrawal()
broadcast()
confirmWithdrawal()
failWithdrawal()
```

幂等：

```
funds_operation.idempotency_key
```

### 创建提币单

状态：

```
FROZEN
```

冻结：

```
amount + fee_amount
```

Ledger：

```
借 2001
贷 2003
```

数据库：

- account_balance：available 转 frozen。
- account_hold：新增冻结单。
- withdrawal_order：新增 FROZEN 记录。

### 广播

```
FROZEN -> BROADCASTED
```

更新：

- withdrawal_order.tx_hash。
- withdrawal_order.signing_request_id。
- withdrawal_order.status。

不产生 Ledger。

### 确认成功

```
BROADCASTED -> CONFIRMED
```

本金和手续费：

```
借 2003 (amount + fee)
贷 1002 amount
贷 4002 fee
```

Gas：

```
借 5002 gas
贷 1002 gas
```

数据库：

- account_balance：total、frozen 减少。
- account_hold：consumed_amount 增加。
- blockchain_transaction：新增本金出账及 Gas 信息。
- external_transaction：新增 CHAIN_WITHDRAWAL。
- withdrawal_order：CONFIRMED。
- Ledger：新增提币及 Gas 账务交易。

幂等键：

```
CHAIN_WITHDRAWAL_COMMIT + withdrawalNo
CHAIN_WITHDRAWAL_GAS + withdrawalNo
```

### 提币失败

```
FROZEN / BROADCASTED -> FAILED
```

调用 Funds.release。

Ledger：

```
借 2003
贷 2001
```

数据库：

- account_balance：available 增加、frozen 减少。
- account_hold：released_amount 增加。
- withdrawal_order：FAILED。

## 10.3 钱包归集 Sweep

入口：

```
CustodyService.sweep()
```

幂等：

```
(chain_id, tx_hash, event_index = 0)
```

数据库：

- blockchain_transaction 新增。
- blockchain_event 新增。
- 平台 from/to 地址登记为 SWEEP。
- 地址余额通过流入减流出推导。

归集本金：

```
不产生 Ledger
不修改 account_balance
不修改 1002 总额
```

Gas：

```
借 5002
贷 1002
```

Gas 可能与归集资产不同币种，例如 USDC 归集消耗 ETH。

---

# 11. 第七类：Treasury 平台资金管理

入口：

```
com.cherryfi.treasury.TreasuryService
```

## 11.1 创建内部调拨单

入口：

```
createSettlement()
```

幂等：

```
settlement_order.idempotency_key
```

新增：

```
settlement_order.status = CREATED
```

不修改 Treasury 余额，不产生 Ledger。

## 11.2 完成内部调拨

入口：

```
completeSettlement()
```

状态：

```
CREATED -> SETTLED
```

来源账户：

```
UPDATE treasury_account_balance
SET book_balance = book_balance - ?,
    available_balance = available_balance - ?,
    version = version + 1
WHERE treasury_account_id = ?
  AND currency = ?
  AND available_balance >= ?;
```

目标账户：

```
UPDATE treasury_account_balance
SET book_balance = book_balance + ?,
    available_balance = available_balance + ?,
    version = version + 1
WHERE treasury_account_id = ?
  AND currency = ?;
```

数据库：

- 来源账户余额减少。
- 目标账户余额增加。
- settlement_order 更新 SETTLED。
- external_transaction 插入 INTERNAL_SETTLEMENT 模拟流水。

当前代码没有生成 Ledger 分录。

同一法律实体、同币种的账户间内部调拨，整体银行存款资产总额不变；跨法律实体调拨则需要关联方往来科目。

## 11.3 导入外部流水

入口：

```
TreasuryService.importExternalTransaction()
```

幂等：

```
(institution_code, external_transaction_id)
```

数据库：

- 新增 external_transaction。
- reconcile_status = PENDING。

不修改 Treasury 余额。\
不产生 Ledger。

## 11.4 Treasury 快照

入口：

```
TreasuryService.snapshotPositions()
```

数据库：

- 查询 treasury_account_balance。
- 新增 treasury_position_snapshot。

不修改余额，不产生 Ledger。

当前 external_balance 使用内部 book_balance，不能等同于银行实时余额。

---

# 12. 第八类：Ledger 冲正

入口：

```
LedgerService.reverse(transactionNo, reason)
```

限制：

```
原交易必须是 POSTED
```

冲正方式：

1. 查询原交易。
2. 查询原交易所有分录。
3. 每条分录反转借贷方向。
4. 创建新的冲正交易。
5. 写入反向 ledger_entry。
6. 更新账务余额。
7. 原交易状态改为 REVERSED。

例如原分录：

```
借 2001 100
贷 1001 100
```

冲正：

```
借 1001 100
贷 2001 100
```

数据库：

- 原 ledger_entry 不修改。
- 新增一条 ledger_transaction。
- 新增反向 ledger_entry。
- 更新 ledger_account_balance。
- 原 ledger_transaction.status = REVERSED。

冲正幂等键：

```
REV:{transactionNo}
```

冲正业务事件类型：

```
REVERSAL
```

注意：Ledger 冲正只负责账务层，不自动执行银行退款、用户资金退款或业务订单状态补偿。业务补偿必须由对应业务流程单独完成。

---

# 13. 第九类：不产生 Ledger 的操作

| 操作                | 数据变化                                  | 不记账原因        |
| ----------------- | ------------------------------------- | ------------ |
| 创建用户账户            | account、account_asset、account_balance | 初始化余额        |
| 开立 Ledger 明细账户    | ledger_account                        | 账户定义，不代表资金发生 |
| 创建法币入金单           | payment_order                         | 尚未确认到账       |
| 创建出金单之前的业务校验      | 无                                     | 尚未执行资金动作     |
| 创建卡授权事件           | card_authorization_event              | 授权冻结另行记账     |
| 卡结算批次归集           | card_settlement_batch、item            | 只聚合已清算数据     |
| 生成卡结算指令           | card_settlement_instruction           | 尚未完成资金交割     |
| 创建拒付单             | card_dispute                          | 争议尚未结案       |
| 拒付 WON            | card_dispute                          | 没有资金追偿       |
| 提币广播              | withdrawal_order                      | 只记录外部执行进度    |
| 钱包归集本金            | blockchain_transaction、event          | 平台自有地址间资产转移  |
| Treasury 快照       | treasury_position_snapshot            | 只读余额         |
| 导入银行流水            | external_transaction                  | 只记录外部事实      |
| 创建内部 Treasury 调拨单 | settlement_order                      | 尚未完成调拨       |

---

# 14. 幂等键总表

| 业务             | 幂等键                                                 | 落库位置                   |
| -------------- | --------------------------------------------------- | ---------------------- |
| Funds HOLD     | 调用方传入 idempotencyKey                                | funds_operation        |
| Funds RELEASE  | 调用方传入 idempotencyKey                                | funds_operation        |
| Funds COMMIT   | 调用方传入 idempotencyKey                                | funds_operation        |
| Funds CREDIT   | 调用方传入 idempotencyKey                                | funds_operation        |
| Funds DEBIT    | 调用方传入 idempotencyKey                                | funds_operation        |
| Funds TRANSFER | 调用方传入 idempotencyKey                                | funds_operation        |
| Ledger POST    | legalEntity + businessType + businessNo + eventType | ledger_transaction     |
| Ledger 冲正      | REV:transactionNo                                   | ledger_transaction     |
| Payment 创建     | legalEntity + idempotencyKey                        | payment_order          |
| Payment 回调     | channelCode + eventId                               | payment_channel_event  |
| Payment 退款     | idempotencyKey                                      | refund_order           |
| Card 授权        | processorCode + processorTransactionId              | card_authorization     |
| Card 清算        | processorCode + processorClearingId                 | card_clearing          |
| Card 清算费用      | clearingNo + feeType                                | card_clearing_fee      |
| Card 结算批次      | idempotencyKey                                      | card_settlement_batch  |
| Card 退款        | idempotencyKey                                      | card_refund            |
| Card 拒付        | idempotencyKey 或 processorDisputeId                 | card_dispute           |
| QR 创建          | legalEntity + idempotencyKey                        | qr_payment_order       |
| QR 支付          | qrNo 的 CREATED → PAID 条件更新                          | qr_payment_order       |
| 链上充值           | chainId + txHash + eventIndex                       | deposit_order 等        |
| 链上提币           | Funds HOLD 前缀 + 请求幂等键                               | funds_operation        |
| 链上归集           | chainId + txHash + eventIndex=0                     | blockchain_transaction |
| Treasury 调拨    | idempotencyKey                                      | settlement_order       |
| 银行外部流水         | institutionCode + externalTransactionId             | external_transaction   |

特别注意：

- `funds_operation` 的幂等键和 `ledger_transaction` 的业务唯一键不是同一层概念。
- 业务单据的幂等不能替代 Ledger 的幂等。
- 外部银行流水唯一键不能替代银行转账指令幂等键。
- 重复请求必须返回原结果，不能重复修改余额或生成第二笔资金交易。

---

# 15. 数据一致性检查

CherryFi 的 Reconciliation 支持以下检查类型：

| 检查类型             | 检查内容                   |
| ---------------- | ---------------------- |
| LEDGER_BALANCE   | 账务余额快照与分录汇总            |
| TX_ENTRY         | POSTED 交易是否缺分录         |
| ACCOUNT_LEDGER   | 用户余额与 2001 + 2003 是否一致 |
| BUSINESS_LEDGER  | 业务单据是否缺少账务             |
| BANK             | 外部银行流水是否匹配             |
| CHAIN            | 平台链上地址余额与 1002 是否一致    |
| GL_DETAIL        | 总账科目与明细账汇总             |
| TRIAL_BALANCE    | 借贷发生额是否平衡              |
| MERCHANT_PAYABLE | 商户应付与扫码支付净额            |
| CARD_SETTLEMENT  | 清算费用、批次净额与结算分录         |

表中「检查内容」与 `ReconciliationTaskType.description()` 逐项一致；下文出现的科目中文名与 `SubjectCode.description()`、`ledger_subject.subject_name` 同源，三者由 SQL 不变量 `subject_name` 校验保持逐字一致。

核心 SQL 校验思路：

### 用户余额与 Ledger 用户负债

```
account_balance.total_balance
=
ledger balance(2001) + ledger balance(2003)
```

### 账务余额快照

```
ledger_account_balance.debit_total
=
SUM(ledger_entry.DEBIT)

ledger_account_balance.credit_total
=
SUM(ledger_entry.CREDIT)
```

### 试算平衡

按法律实体、币种、网络分别计算：

```
SUM(DEBIT) = SUM(CREDIT)
```

### 商户待结算

```
SUM(qr_payment_order.net_amount WHERE PAID)
=
商户 2002 明细账户贷方净额
```

### 卡结算

```
batch.net_amount
=
gross_amount
+ processor_fee
+ scheme_fee
- interchange
```

差异处理原则：

**对账只发现差异，不直接修改历史分录。金额调整必须通过新的账务交易完成。**

---

# 16. 当前实现与生产化差异

| 场景          | 当前 CherryFi                | 生产系统需要补齐                 |
| ----------- | -------------------------- | ------------------------ |
| 法币入金        | Mock 确认后借 1101             | 银行实际到账确认及 Treasury 入账    |
| 法币出金        | Mock 结果驱动 COMMIT / RELEASE | 银行指令、执行查询、回调、流水核对        |
| 卡结算         | 本地 complete 模拟成功           | 银行/Processor 真实执行确认      |
| Treasury 调拨 | 本地修改两账户余额                  | 外部执行状态、资金预留、银行流水         |
| 拒付          | LOST 直接扣用户余额               | 区分银行扣款、用户追偿、平台损失         |
| 商户结算        | 扫码支付产生 2002 应付             | 商户结算指令和真实出款              |
| 链上充值        | Mock 事件确认                  | 节点监听、确认数、重组处理            |
| 链上提币        | Mock 广播与确认                 | 签名服务、节点广播、链上最终性          |
| 链上 Gas      | 直接写 5002 / 1002            | 核验钱包实际 Gas 资产变化          |
| 对账          | 数据库内多维检查                   | 银行账单、链上节点、Processor 文件接入 |

特别注意：

1. `treasury_account_balance` 当前不是所有法币入金、出金和商户结算的自动更新入口。
2. `1001 BANK_DEPOSIT` 和 Treasury 余额是不同层次的数据。
3. 业务订单成功不必然意味着银行外部资金已经到账。
4. `external_transaction.reconcile_status = MATCHED` 不能一概理解为已经完成真实银行对账。
5. `2101 REFUND_PAYABLE` 当前没有完整退款待付流程。
6. 兑换业务科目 1301、2301、4001 当前主要是预留设计。

---

# 17. 源码对照索引

| 模块       | Java 源码                                                                              |
| -------- | ------------------------------------------------------------------------------------ |
| 用户资金     | `src/main/java/com/cherryfi/funds/FundsService.java`                                 |
| Ledger   | `src/main/java/com/cherryfi/ledger/LedgerService.java`                               |
| 法币支付     | `src/main/java/com/cherryfi/payment/PaymentService.java`                             |
| 稳定币扫码    | `src/main/java/com/cherryfi/payment/QrPaymentService.java`                           |
| 卡授权与清算   | `src/main/java/com/cherryfi/card/CardService.java`                                   |
| 卡结算与拒付   | `src/main/java/com/cherryfi/card/CardSettlementService.java`                         |
| 链上资金     | `src/main/java/com/cherryfi/custody/CustodyService.java`                             |
| Treasury | `src/main/java/com/cherryfi/treasury/TreasuryService.java`                           |
| 数据库结构    | `src/main/resources/db/migration/V1__identity_and_account.sql` 至 `V7__seed_data.sql` |

项目源码：

[https://github.com/Donaldhan/CherryFi](https://github.com/Donaldhan/CherryFi)

---

# 18. 最终总结

CherryFi 的账务设计可以归纳为五条核心原则：

1. **Funds 是用户余额变化的唯一入口。** 所有冻结、释放、扣款、入账和转账统一经过 FundsService。
2. **Ledger 是不可变账务事实。** 每次资金操作产生复式分录，账务余额快照与分录在同一事务中更新。
3. **业务订单不等于资金交割。** Payment、Card、Custody 等业务订单负责业务生命周期，Ledger 负责资金核算。
4. **Treasury 是平台资金账户视图。** 它与银行真实流水、Ledger 总账必须通过对账建立关联。
5. **错误通过冲正和补偿解决。** 不允许直接修改历史 Ledger 分录来修复资金问题。

最重要的数据关系：

```
业务单据
   |
   v
Funds Operation
   |
   +------ account_balance
   |
   +------ account_hold
   |
   v
Ledger Transaction
   |
   +------ Ledger Entry
   |
   +------ Ledger Account Balance
   |
   +------ Ledger Outbox

外部银行/链上执行
   |
   v
External Transaction
   |
   v
Reconciliation
```

这套关系是理解 CherryFi 资金系统、分析资金一致性问题，以及后续设计国际支付平台的核心基础。

## **使用建议**

这份文档可以作为源码阅读的索引。建议实际核对时优先从 `FundsService` 和 `LedgerService` 开始，再沿着 Payment、Card、Custody 的业务入口追踪。

**有两个特别值得继续深挖的地方：**

- Treasury 内部调拨与 Ledger 账户级辅助核算如何统一。
- 法币入金、出金、商户结算如何从当前 Mock 改造成真实银行执行与三方对账。

这两部分是从 CherryFi 演示实现走向生产级国际支付系统时，最重要的资金一致性问题。

源码依据：[CherryFi 仓库](https://github.com/Donaldhan/CherryFi?utm_source=chatgpt.com)、[FundsService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/funds/FundsService.java?utm_source=chatgpt.com)、[LedgerService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/ledger/LedgerService.java?utm_source=chatgpt.com)、[PaymentService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/payment/PaymentService.java?utm_source=chatgpt.com)、[CardService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/card/CardService.java?utm_source=chatgpt.com)、[CardSettlementService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/card/CardSettlementService.java?utm_source=chatgpt.com)、[CustodyService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/custody/CustodyService.java?utm_source=chatgpt.com)、[TreasuryService.java](https://raw.githubusercontent.com/Donaldhan/CherryFi/main/src/main/java/com/cherryfi/treasury/TreasuryService.java?utm_source=chatgpt.com)。