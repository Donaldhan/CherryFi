# **CherryFi 二维码支付与退款：六组 MySQL 5.7.44 只读 SQL**

本次以 `qr_payment_order` 为二维码支付主表，围绕付款账户、资金操作、Ledger 分录和余额勾稽展开。

先明确一个边界：当前源码已实现二维码支付，支付成功通过 `FundsService.merchantCollect()` 直接扣减用户可用余额；**没有发现专门针对&#x20;**`qr_payment_order`**&#x20;的二维码退款实现**。因此，第六组会检查通用退款记录是否存在与二维码订单的关联，但不会把 `refund_order.payment_no` 擅自等同于 `qr_no`。

以下 SQL 均为只读查询，使用 MySQL 5.7 支持的派生表、JOIN 和聚合，不使用 CTE、窗口函数。

## **0. 查询参数约定**

下面每组 SQL 都可以独立执行。默认查询全部二维码订单；如果只查一笔订单，把对应 SQL 中的条件：

```
WHERE q.qr_no = 'QR20261217000001'
```

替换成实际二维码订单号即可。

金额统一使用 `DECIMAL(36,18)`，不使用浮点数。所有多对一、一对多关系都尽量先聚合，避免 JOIN 后重复累计金额。

## **第 1 组：二维码支付订单、付款账户、商户和资产全景**

**目的：** 以 `qr_payment_order` 为主表，查看二维码订单的完整业务信息。

```
SELECT
    q.id                         AS qr_order_id,
    q.qr_no,
    q.legal_entity,
    q.merchant_id,
    q.merchant_name,

    q.asset_id,
    q.currency,
    q.network,

    q.amount,
    q.fee_rate,
    q.fee_amount,
    q.net_amount,

    q.status                     AS qr_status,
    q.payer_account_id,
    q.ledger_transaction_no,
    q.paid_at,

    a.account_no                 AS payer_account_no,
    a.holder_type                AS payer_holder_type,
    a.holder_id                  AS payer_holder_id,
    a.account_type               AS payer_account_type,
    a.status                     AS payer_account_status,

    le.entity_code,
    le.entity_name,

    am.asset_code,
    am.asset_name,
    am.asset_type,
    am.network                   AS asset_network,
    am.decimals,

    q.created_at,
    q.updated_at

FROM qr_payment_order q

LEFT JOIN account a
    ON a.id = q.payer_account_id

LEFT JOIN legal_entity le
    ON le.entity_code = q.legal_entity

LEFT JOIN asset_master am
    ON am.id = q.asset_id

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC, q.id DESC;
```

**重点判读：**

| 字段                      | 含义             |
| ----------------------- | -------------- |
| `amount`                | 用户支付总金额        |
| `fee_amount`            | 平台向商户收取的手续费    |
| `net_amount`            | 商户待结算金额        |
| `payer_account_id`      | 实际付款账户         |
| `ledger_transaction_no` | 支付完成后回填的账务交易编号 |
| `status`                | 二维码支付状态        |

应满足：

\\[ amount = net\\\_amount + fee\\\_amount \\]

当前源码中的二维码订单状态主要是 `CREATED` 和 `PAID`。

## **第 2 组：二维码支付与账户资产、账户余额关联**

**目的：** 查明支付订单对应的用户账户、资产开通状态，以及支付前后账户余额当前值。

```
SELECT
    q.qr_no,
    q.status                     AS qr_status,

    q.payer_account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    a.legal_entity_id,
    a.status                     AS account_status,

    q.asset_id,
    am.asset_code,
    am.asset_name,
    am.network,

    aa.status                    AS account_asset_status,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,

    (ab.available_balance + ab.frozen_balance)
                                  AS calculated_total_balance,

    (ab.total_balance
        - ab.available_balance
        - ab.frozen_balance)     AS total_balance_diff,

    q.amount                     AS qr_payment_amount,
    q.fee_amount,
    q.net_amount,

    q.paid_at,
    ab.updated_at                AS balance_updated_at

FROM qr_payment_order q

LEFT JOIN account a
    ON a.id = q.payer_account_id

LEFT JOIN account_asset aa
    ON aa.account_id = q.payer_account_id
   AND aa.asset_id = q.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = q.payer_account_id
   AND ab.asset_id = q.asset_id

LEFT JOIN asset_master am
    ON am.id = q.asset_id

WHERE q.payer_account_id IS NOT NULL
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.paid_at DESC, q.id DESC;
```

**重点判读：**

二维码支付使用 `merchantCollect()` 直接扣减可用余额：

```
total_balance     -= amount
available_balance -= amount
frozen_balance     不变
```

因此：

- 不会产生二维码支付专用的 `account_hold`。
- 不会执行 `HOLD → COMMIT`。
- 用户余额减少的是支付总额 `amount`，不是商户净额 `net_amount`。
- 当前余额是查询时的余额，不是支付发生时的历史余额。

其中 `total_balance_diff` 正常应为 0。

## **第 3 组：二维码支付与 Funds Operation、Account Hold 关联**

**目的：** 查询二维码支付产生的资金操作记录，并检查是否存在不应该出现的冻结记录。

### **3.1 二维码支付对应的 Funds Operation**

```
SELECT
    q.qr_no,
    q.status                     AS qr_status,
    q.payer_account_id,
    q.asset_id,
    q.currency,
    q.amount                     AS qr_amount,

    fo.id                        AS funds_operation_id,
    fo.operation_no,
    fo.idempotency_key,
    fo.business_type,
    fo.business_no,
    fo.operation_type,
    fo.account_id,
    fo.asset_id                  AS operation_asset_id,
    fo.amount                    AS operation_amount,
    fo.status                    AS operation_status,
    fo.created_at                AS operation_created_at,

    CASE
        WHEN fo.id IS NULL THEN 'MISSING_FUNDS_OPERATION'
        WHEN fo.account_id <> q.payer_account_id THEN 'ACCOUNT_MISMATCH'
        WHEN fo.asset_id <> q.asset_id THEN 'ASSET_MISMATCH'
        WHEN fo.amount <> q.amount THEN 'AMOUNT_MISMATCH'
        WHEN fo.operation_type <> 'DEBIT' THEN 'OPERATION_TYPE_MISMATCH'
        WHEN fo.status NOT IN ('SUCCESS', 'COMPLETED') THEN 'OPERATION_NOT_SUCCESS'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN funds_operation fo
    ON fo.business_type = 'QR_PAYMENT'
   AND fo.business_no = q.qr_no

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC, fo.created_at ASC;
```

当前 `merchantCollect()` 的实现中：

```
business_type  = QR_PAYMENT
business_no    = qr_no
operation_type = DEBIT
account_id     = payer_account_id
asset_id       = qr_payment_order.asset_id
amount         = qr_payment_order.amount
```

注意：源码创建资金操作时，传入的操作类型是 `DEBIT`。成功完成后，操作状态由资金服务更新为完成状态。上面的检查同时兼容 `SUCCESS` 和 `COMPLETED`。

### **3.2 检查二维码支付是否产生冻结记录**

```
SELECT
    q.qr_no,
    q.status,
    q.payer_account_id,
    q.asset_id,
    q.amount,

    h.id                         AS hold_id,
    h.hold_no,
    h.business_type,
    h.business_no,
    h.account_id,
    h.asset_id                   AS hold_asset_id,
    h.hold_amount,
    h.consumed_amount,
    h.released_amount,
    h.status                     AS hold_status,

    CASE
        WHEN h.id IS NULL THEN 'NO_HOLD_EXPECTED'
        ELSE 'UNEXPECTED_HOLD_FOUND'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN account_hold h
    ON h.business_type = 'QR_PAYMENT'
   AND h.business_no = q.qr_no

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC;
```

正常情况下，二维码支付不经过冻结，因此这里应当没有对应的 `account_hold`。

## **第 4 组：二维码支付与 Ledger Transaction、Entry、Account、Subject 完整关联**

**目的：** 从二维码订单追踪到账务交易，再追踪到每条分录、账务账户和会计科目。

```
SELECT
    q.qr_no,
    q.status                     AS qr_status,
    q.ledger_transaction_no     AS qr_ledger_transaction_no,

    lt.id                        AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.transaction_status,
    lt.legal_entity,
    lt.currency                  AS transaction_currency,
    lt.description               AS transaction_description,
    lt.posted_at,

    le.id                        AS ledger_entry_id,
    le.line_no,
    le.entry_type,
    le.amount                    AS entry_amount,
    le.currency                  AS entry_currency,
    le.network                   AS entry_network,
    le.description               AS entry_description,

    la.id                        AS ledger_account_id,
    la.account_no                AS ledger_account_no,
    la.owner_type,
    la.owner_id,
    la.account_type              AS ledger_account_type,
    la.legal_entity              AS ledger_legal_entity,
    la.currency                  AS ledger_account_currency,
    la.network                   AS ledger_account_network,

    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    CASE
        WHEN le.entry_type = 'DEBIT'
         AND ls.normal_side = 'DEBIT'
            THEN le.amount
        WHEN le.entry_type = 'CREDIT'
         AND ls.normal_side = 'CREDIT'
            THEN le.amount
        ELSE -le.amount
    END AS normal_balance_change

FROM qr_payment_order q

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'QR_PAYMENT'
   AND lt.business_no = q.qr_no

LEFT JOIN ledger_entry le
    ON le.transaction_id = lt.id

LEFT JOIN ledger_account la
    ON la.id = le.ledger_account_id

LEFT JOIN ledger_subject ls
    ON ls.id = le.subject_id

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC,
         lt.id,
         le.line_no;
```

**预期账务分录：**

假设用户支付 100 USDT，商户手续费 0.6 USDT：

| 科目             | 借贷方向   | 金额   | 说明        |
| -------------- | ------ | ---- | --------- |
| 2001 用户可用资金负债  | DEBIT  | 100  | 用户负债减少    |
| 2002 商户待结算负债   | CREDIT | 99.4 | 商户待结算负债增加 |
| 4003 商户收款手续费收入 | CREDIT | 0.6  | 平台手续费收入增加 |

借贷合计均为 100 USDT。

其中：

- 2001 的 `owner_type` 应为 `USER`，`owner_id` 对应付款账户 ID。
- 2002 的 `owner_type` 应为 `MERCHANT`，`owner_id` 对应商户 ID。
- 4003 为平台收入科目。

### **4.2 单独检查二维码订单和账务交易编号是否一致**

```
SELECT
    q.qr_no,
    q.status,
    q.ledger_transaction_no,

    lt.transaction_no,
    lt.business_no,
    lt.business_type,
    lt.business_event_type,
    lt.transaction_status,

    CASE
        WHEN lt.id IS NULL THEN 'LEDGER_TRANSACTION_MISSING'
        WHEN q.ledger_transaction_no IS NULL THEN 'QR_LEDGER_NO_MISSING'
        WHEN q.ledger_transaction_no <> lt.transaction_no THEN 'LEDGER_NO_MISMATCH'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'QR_PAYMENT'
   AND lt.business_no = q.qr_no
   AND lt.business_event_type = 'POST'

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC;
```

这里特意使用 `business_event_type = 'POST'`，因为 `merchantCollect()` 只产生一笔 POST 账务交易，而不是 HOLD/COMMIT 两笔交易。

## **第 5 组：用户余额、商户待结算、手续费收入与 Ledger Balance 勾稽**

这一组很重要：它不仅查看某笔支付的分录，还检查分录累计发生额与 Ledger 余额快照是否一致。

### **5.1 用户账户余额与 2001 用户负债科目核对**

```
SELECT
    q.qr_no,
    q.payer_account_id,
    q.asset_id,
    q.currency,
    q.network,
    q.legal_entity,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,

    la.id                         AS ledger_account_id,
    la.account_no                 AS ledger_account_no,
    la.owner_type,
    la.owner_id,

    ls.subject_code,
    ls.subject_name,
    ls.normal_side,

    lab.debit_total,
    lab.credit_total,

    (lab.credit_total - lab.debit_total)
                                  AS ledger_available_balance,

    ab.available_balance
        - (lab.credit_total - lab.debit_total)
                                  AS available_balance_diff,

    CASE
        WHEN la.id IS NULL THEN 'LEDGER_ACCOUNT_MISSING'
        WHEN lab.ledger_account_id IS NULL THEN 'LEDGER_BALANCE_MISSING'
        WHEN ABS(ab.available_balance
            - (lab.credit_total - lab.debit_total)) > 0.000000000000000001
            THEN 'BALANCE_MISMATCH'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN account_balance ab
    ON ab.account_id = q.payer_account_id
   AND ab.asset_id = q.asset_id

LEFT JOIN ledger_account la
    ON la.owner_type = 'USER'
   AND la.owner_id = CAST(q.payer_account_id AS CHAR)
   AND la.subject_id = 2001
   AND la.legal_entity = q.legal_entity
   AND la.currency = q.currency
   AND la.network = q.network

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = q.currency
   AND lab.network = q.network

WHERE q.payer_account_id IS NOT NULL
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.paid_at DESC, q.id DESC;
```

**判读规则：**

2001 是贷方正常科目，因此：

\\[ 2001余额 = credit\\\_total - debit\\\_total \\]

它应当与 `account_balance.available_balance` 一致。

这里查询的是当前余额。如果用户在二维码支付之后又发生充值、提币、转账等操作，当前余额不等于支付完成瞬间的余额，这是正常的。

### **5.2 商户待结算负债 2002 核对**

```
SELECT
    q.qr_no,
    q.merchant_id,
    q.legal_entity,
    q.currency,
    q.network,

    q.amount,
    q.fee_amount,
    q.net_amount,

    la.id                         AS merchant_ledger_account_id,
    la.account_no                 AS merchant_ledger_account_no,
    la.owner_type,
    la.owner_id,

    ls.subject_code,
    ls.subject_name,
    ls.normal_side,

    lab.debit_total,
    lab.credit_total,

    (lab.credit_total - lab.debit_total)
                                  AS merchant_payable_balance,

    CASE
        WHEN la.id IS NULL THEN 'MERCHANT_LEDGER_ACCOUNT_MISSING'
        WHEN lab.ledger_account_id IS NULL THEN 'MERCHANT_LEDGER_BALANCE_MISSING'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN ledger_account la
    ON la.owner_type = 'MERCHANT'
   AND la.owner_id = CAST(q.merchant_id AS CHAR)
   AND la.subject_id = 2002
   AND la.legal_entity = q.legal_entity
   AND la.currency = q.currency
   AND la.network = q.network

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = q.currency
   AND lab.network = q.network

WHERE q.status = 'PAID'
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.paid_at DESC, q.id DESC;
```

注意：2002 是商户维度的明细账，一个商户可以有多笔二维码收款。这里的余额是商户当前累计待结算余额，不是单笔二维码订单的净额。

单笔订单的待结算增加额应当是：

```
qr_payment_order.net_amount
```

### **5.3 平台手续费收入 4003 核对**

```
SELECT
    q.qr_no,
    q.legal_entity,
    q.currency,
    q.network,

    q.fee_rate,
    q.amount,
    q.fee_amount,

    la.id                         AS revenue_ledger_account_id,
    la.account_no                 AS revenue_ledger_account_no,
    la.owner_type,
    la.owner_id,

    ls.subject_code,
    ls.subject_name,
    ls.normal_side,

    lab.debit_total,
    lab.credit_total,

    (lab.credit_total - lab.debit_total)
                                  AS revenue_balance,

    CASE
        WHEN q.fee_amount = 0 THEN 'NO_FEE'
        WHEN la.id IS NULL THEN 'REVENUE_LEDGER_ACCOUNT_MISSING'
        WHEN lab.ledger_account_id IS NULL THEN 'REVENUE_LEDGER_BALANCE_MISSING'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN ledger_account la
    ON la.subject_id = 4003
   AND la.owner_type = 'PLATFORM'
   AND la.legal_entity = q.legal_entity
   AND la.currency = q.currency
   AND la.network = q.network

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = q.currency
   AND lab.network = q.network

WHERE q.status = 'PAID'
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.paid_at DESC, q.id DESC;
```

这里的 4003 是平台手续费收入科目。查询的是平台该资产、法律实体维度的收入账户余额，不是单笔订单收入。单笔收入仍应以第 4 组中 `4003` 的贷方分录为准。

### **5.4 Ledger Balance 快照与 Ledger Entry 重建核对**

这条 SQL 可以检查 2001、2002、4003 相关明细账户的余额快照是否与不可变分录一致。

```
SELECT
    la.id                         AS ledger_account_id,
    la.account_no,
    la.owner_type,
    la.owner_id,
    la.legal_entity,
    ls.subject_code,
    ls.subject_name,
    ls.normal_side,
    la.currency,
    la.network,

    lab.debit_total               AS snapshot_debit_total,
    lab.credit_total              AS snapshot_credit_total,

    COALESCE(e.entry_debit_total, 0)
                                  AS entry_debit_total,
    COALESCE(e.entry_credit_total, 0)
                                  AS entry_credit_total,

    lab.debit_total
        - COALESCE(e.entry_debit_total, 0)
                                  AS debit_diff,

    lab.credit_total
        - COALESCE(e.entry_credit_total, 0)
                                  AS credit_diff,

    CASE
        WHEN lab.ledger_account_id IS NULL THEN 'SNAPSHOT_MISSING'
        WHEN ABS(lab.debit_total - COALESCE(e.entry_debit_total, 0))
             > 0.000000000000000001
          OR ABS(lab.credit_total - COALESCE(e.entry_credit_total, 0))
             > 0.000000000000000001
            THEN 'LEDGER_BALANCE_MISMATCH'
        ELSE 'OK'
    END AS check_result

FROM ledger_account la

INNER JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

LEFT JOIN (
    SELECT
        le.ledger_account_id,
        le.currency,
        le.network,
        SUM(
            CASE WHEN le.entry_type = 'DEBIT'
                 THEN le.amount ELSE 0 END
        ) AS entry_debit_total,
        SUM(
            CASE WHEN le.entry_type = 'CREDIT'
                 THEN le.amount ELSE 0 END
        ) AS entry_credit_total
    FROM ledger_entry le
    GROUP BY
        le.ledger_account_id,
        le.currency,
        le.network
) e
    ON e.ledger_account_id = la.id
   AND e.currency = la.currency
   AND e.network = la.network

WHERE ls.subject_code IN ('2001', '2002', '4003')
  AND EXISTS (
      SELECT 1
      FROM qr_payment_order q
      WHERE q.status = 'PAID'
        AND q.legal_entity = la.legal_entity
        AND q.currency = la.currency
        AND q.network = la.network
        AND (
            (
                la.subject_id = 2001
                AND la.owner_type = 'USER'
                AND la.owner_id = CAST(q.payer_account_id AS CHAR)
            )
            OR
            (
                la.subject_id = 2002
                AND la.owner_type = 'MERCHANT'
                AND la.owner_id = CAST(q.merchant_id AS CHAR)
            )
            OR
            la.subject_id = 4003
        )
  )

ORDER BY
    la.legal_entity,
    la.currency,
    la.network,
    ls.subject_code,
    la.owner_type,
    la.owner_id;
```

这条查询是**全量累计发生额核对**，不是只核对二维码支付产生的分录。因为 `ledger_account_balance` 是账户的累计快照，重建时必须纳入该账户全部历史分录。

## **第 6 组：二维码退款关联与异常检查**

这一组需要特别注意：当前 CherryFi 的 `refund_order` 是通用退款表，关联字段是 `payment_no`，而二维码订单使用 `qr_no`。

当前源码没有实现二维码退款专用的业务入口，因此以下 SQL 分成两部分：

- 检查现有退款表是否存在与二维码订单编号完全相同的记录。
- 检查二维码支付是否缺少资金操作、账务交易，或者存在金额、分录异常。

### **6.1 检查退款订单是否能直接关联二维码订单**

```
SELECT
    q.qr_no,
    q.status                     AS qr_status,
    q.payer_account_id,
    q.merchant_id,
    q.amount                     AS qr_amount,
    q.fee_amount,
    q.net_amount,
    q.currency,
    q.asset_id,

    ro.id                        AS refund_id,
    ro.refund_no,
    ro.payment_no,
    ro.refund_type,
    ro.status                    AS refund_status,
    ro.refund_amount,
    ro.refund_fee,
    ro.currency                  AS refund_currency,
    ro.asset_id                  AS refund_asset_id,
    ro.account_id                AS refund_account_id,
    ro.ledger_status,
    ro.created_at                AS refund_created_at,

    CASE
        WHEN ro.id IS NULL THEN 'NO_DIRECT_QR_REFUND_LINK'
        ELSE 'EXACT_NUMBER_MATCH_ONLY'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN refund_order ro
    ON ro.payment_no = q.qr_no

WHERE 1 = 1
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.created_at DESC, ro.created_at DESC;
```

`EXACT_NUMBER_MATCH_ONLY` 只表示两个编号恰好相同，**不代表当前系统已经支持二维码退款**。

如果查询没有记录，说明现有 `refund_order` 没有通过 `payment_no` 直接关联到该二维码订单。

### **6.2 查看现有通用退款业务及其资金、账务记录**

这条 SQL 用于理解现有 `refund_order` 的实际实现情况，不能将结果直接认定为二维码退款。

```
SELECT
    ro.refund_no,
    ro.payment_no,
    ro.refund_type,
    ro.status                     AS refund_status,
    ro.refund_amount,
    ro.refund_fee,
    ro.currency,
    ro.asset_id,
    ro.account_id,
    ro.ledger_status,

    po.payment_type,
    po.direction,
    po.status                     AS original_payment_status,
    po.source_account_id,
    po.destination_account_id,
    po.payment_amount,
    po.refunded_amount,

    fo.operation_no,
    fo.operation_type,
    fo.amount                     AS funds_amount,
    fo.status                     AS funds_status,

    lt.transaction_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.transaction_status,

    CASE
        WHEN po.id IS NULL THEN 'ORIGINAL_PAYMENT_NOT_FOUND'
        WHEN fo.id IS NULL THEN 'FUNDS_OPERATION_MISSING'
        WHEN lt.id IS NULL THEN 'LEDGER_TRANSACTION_MISSING'
        ELSE 'CHECK_DETAILS'
    END AS check_result

FROM refund_order ro

LEFT JOIN payment_order po
    ON po.payment_no = ro.payment_no

LEFT JOIN funds_operation fo
    ON fo.business_type = 'PAYMENT_REFUND'
   AND fo.business_no = ro.refund_no

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'PAYMENT_REFUND'
   AND lt.business_no = ro.refund_no

WHERE 1 = 1
-- AND ro.refund_no = '替换为退款单号'
-- AND ro.payment_no = '替换为原支付单号'

ORDER BY ro.created_at DESC;
```

这里按 `refund_no` 关联资金操作和账务交易，是基于通用退款业务的退款单号作为业务单号的查询口径。若实际数据为空，应进一步核对 `PaymentService.refund()` 的业务单号传递值，不要直接修改关联条件来制造匹配。

### **6.3 检查已支付二维码订单是否缺少 Funds Operation 或 Ledger Transaction**

```
SELECT
    q.qr_no,
    q.status,
    q.payer_account_id,
    q.asset_id,
    q.amount,
    q.fee_amount,
    q.net_amount,
    q.ledger_transaction_no,

    COALESCE(fo.operation_count, 0)
                                  AS funds_operation_count,
    COALESCE(fo.operation_amount, 0)
                                  AS funds_operation_amount,
    fo.operation_status,

    COALESCE(lt.transaction_count, 0)
                                  AS ledger_transaction_count,
    lt.transaction_no,
    lt.transaction_status,

    CASE
        WHEN q.status <> 'PAID' THEN 'NOT_PAID'
        WHEN COALESCE(fo.operation_count, 0) = 0
            THEN 'FUNDS_OPERATION_MISSING'
        WHEN COALESCE(fo.operation_amount, 0) <> q.amount
            THEN 'FUNDS_AMOUNT_MISMATCH'
        WHEN COALESCE(lt.transaction_count, 0) = 0
            THEN 'LEDGER_TRANSACTION_MISSING'
        WHEN lt.transaction_status <> 'POSTED'
            THEN 'LEDGER_NOT_POSTED'
        WHEN q.ledger_transaction_no IS NULL
            THEN 'QR_LEDGER_NO_MISSING'
        WHEN q.ledger_transaction_no <> lt.transaction_no
            THEN 'QR_LEDGER_NO_MISMATCH'
        ELSE 'OK'
    END AS check_result

FROM qr_payment_order q

LEFT JOIN (
    SELECT
        business_no,
        COUNT(*) AS operation_count,
        SUM(amount) AS operation_amount,
        MAX(status) AS operation_status
    FROM funds_operation
    WHERE business_type = 'QR_PAYMENT'
    GROUP BY business_no
) fo
    ON fo.business_no = q.qr_no

LEFT JOIN (
    SELECT
        business_no,
        COUNT(*) AS transaction_count,
        MAX(transaction_no) AS transaction_no,
        MAX(transaction_status) AS transaction_status
    FROM ledger_transaction
    WHERE business_type = 'QR_PAYMENT'
      AND business_event_type = 'POST'
    GROUP BY business_no
) lt
    ON lt.business_no = q.qr_no

WHERE q.status = 'PAID'
-- AND q.qr_no = '替换为二维码支付单号'

ORDER BY q.paid_at DESC, q.id DESC;
```

这条 SQL 主要检查：

- PAID 订单是否有资金操作。
- 资金操作金额是否等于二维码支付金额。
- 是否有 POST 类型 Ledger Transaction。
- 账务交易状态是否为 POSTED。
- 订单回填的账务交易编号是否一致。

### **6.4 检查二维码支付 Ledger 借贷平衡**

```
SELECT
    lt.transaction_no,
    lt.business_no                  AS qr_no,
    lt.business_event_type,
    lt.transaction_status,
    le.currency,

    SUM(
        CASE WHEN le.entry_type = 'DEBIT'
             THEN le.amount ELSE 0 END
    ) AS debit_amount,

    SUM(
        CASE WHEN le.entry_type = 'CREDIT'
             THEN le.amount ELSE 0 END
    ) AS credit_amount,

    SUM(
        CASE WHEN le.entry_type = 'DEBIT'
             THEN le.amount ELSE 0 END
    )
    -
    SUM(
        CASE WHEN le.entry_type = 'CREDIT'
             THEN le.amount ELSE 0 END
    ) AS balance_diff,

    CASE
        WHEN SUM(
            CASE WHEN le.entry_type = 'DEBIT'
                 THEN le.amount ELSE 0 END
        )
        =
        SUM(
            CASE WHEN le.entry_type = 'CREDIT'
                 THEN le.amount ELSE 0 END
        )
        THEN 'BALANCED'
        ELSE 'UNBALANCED'
    END AS check_result

FROM ledger_transaction lt

INNER JOIN ledger_entry le
    ON le.transaction_id = lt.id

WHERE lt.business_type = 'QR_PAYMENT'
  AND lt.business_event_type = 'POST'
-- AND lt.business_no = '替换为二维码支付单号'

GROUP BY
    lt.id,
    lt.transaction_no,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_status,
    le.currency

ORDER BY lt.created_at DESC;
```

这里按币种分组，避免不同币种的分录金额被错误地相互抵消。

### **6.5 检查是否存在找不到二维码订单的 QR_PAYMENT 资金操作或账务交易**

```
SELECT
    'FUNDS_OPERATION' AS record_type,
    fo.operation_no AS record_no,
    fo.business_type,
    fo.business_no,
    fo.operation_type AS event_type,
    fo.amount,
    fo.status,
    fo.created_at

FROM funds_operation fo

LEFT JOIN qr_payment_order q
    ON q.qr_no = fo.business_no

WHERE fo.business_type = 'QR_PAYMENT'
  AND q.id IS NULL

UNION ALL

SELECT
    'LEDGER_TRANSACTION' AS record_type,
    lt.transaction_no AS record_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type AS event_type,
    NULL AS amount,
    lt.transaction_status AS status,
    lt.created_at

FROM ledger_transaction lt

LEFT JOIN qr_payment_order q
    ON q.qr_no = lt.business_no

WHERE lt.business_type = 'QR_PAYMENT'
  AND q.id IS NULL

ORDER BY created_at DESC;
```

这条 SQL 用于发现：

- 存在资金操作但二维码订单不存在。
- 存在账务交易但二维码订单不存在。

可能原因包括历史订单清理、业务数据异常、错误的业务单号或测试数据。不能仅凭查询结果就认定账务错误。

## **六组 SQL 的执行顺序和结果判断**

| 组别 | 主要检查内容                 | 正常情况下的结果                      |
| -- | ---------------------- | ----------------------------- |
| 1  | 二维码订单及付款账户             | PAID 订单有付款账户和账务交易编号           |
| 2  | 账户资产和余额                | 资产已开通，余额结构正确                  |
| 3  | Funds Operation 和 Hold | 一笔成功支付对应 DEBIT 操作，不需要 Hold    |
| 4  | Ledger 完整分录            | 借 2001，贷 2002 和 4003          |
| 5  | 余额与 Ledger 快照          | 2001、2002、4003 余额方向正确，快照与分录一致 |
| 6  | 退款及异常                  | 当前没有二维码专用退款实现；支付资金和账务关联完整     |

## **关键账务模型总结**

以用户支付 100 USDT、商户手续费 0.6 USDT 为例：

**支付前**

用户可用资金负债（2001）

**100 USDT**

**支付成功后的账务变化**

借记 2001：用户负债减少

**100 USDT**

贷记 2002：商户待结算增加

**99.4 USDT**

贷记 4003：平台手续费收入

**0.6 USDT**

**支付后的资金关系**

用户余额减少

**100 USDT**

商户待结算权益增加

**99.4 USDT**

平台手续费收入增加

**0.6 USDT**

借贷平衡：100 = 99.4 + 0.6

### **关于二维码退款的生产设计提醒**

当前代码不能直接通过 `refund_order` 完成二维码退款。若后续增加该能力，我建议新增独立的二维码退款业务单据，例如 `qr_refund_order`，关联 `qr_no`、`refund_no`、原付款账户、商户、退款金额和状态。

如果退款由商户待结算资金承担，典型分录可以是：

```
借：2002 商户待结算负债
贷：2001 用户可用资金负债
```

但如果商户已经完成结算，2002 余额可能不足，就需要设计商户退款应收、保证金或其他资金来源，不能直接假设商户待结算账户始终有足够余额。手续费是否退还也必须单独确定。

**源码参考：**

- [V10 二维码支付表结构](https://github.com/Donaldhan/CherryFi/blob/main/src/main/resources/db/migration/V10__qr_payment.sql?utm_source=chatgpt.com)
- [V11 二维码支付手续费](https://github.com/Donaldhan/CherryFi/blob/main/src/main/resources/db/migration/V11__qr_payment_fee.sql?utm_source=chatgpt.com)
- [QrPaymentService](https://github.com/Donaldhan/CherryFi/blob/main/src/main/java/com/cherryfi/payment/QrPaymentService.java?utm_source=chatgpt.com)
- [FundsService](https://github.com/Donaldhan/CherryFi/blob/main/src/main/java/com/cherryfi/funds/FundsService.java?utm_source=chatgpt.com)
- [V3 通用支付及退款表结构](https://github.com/Donaldhan/CherryFi/blob/main/src/main/resources/db/migration/V3__payment.sql?utm_source=chatgpt.com)

建议你先执行第 1、3、4 组，选取一笔已经 PAID 的二维码订单，把实际查询结果贴出来；我可以继续逐条核对这笔支付的 Funds Operation、2001/2002/4003 分录，以及是否存在账务异常。