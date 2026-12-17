下面按已经确认的 CherryFi 实际表关系，整理 **五组只读 SQL**，目标版本为 **MySQL 5.7.44**。

本次遵循几个约束：

- 只使用 `SELECT`，不执行任何数据修改。
- 不使用 `WITH ... AS`、窗口函数、`JSON_TABLE` 等 MySQL 8.0 语法。
- 业务订单、Funds Operation、Ledger Transaction、Ledger Entry 分层关联；多条记录先聚合再关联，避免一对多 JOIN 导致金额重复。
- Ledger 余额按科目 `normal_side` 计算，不直接把 `debit_total` 或 `credit_total` 当成账户余额。
- 账户与 Ledger 账户按 `owner_type='USER'`、`owner_id=CAST(account.id AS CHAR)` 关联，并区分法律实体、币种和网络。

## **0. 统一业务订单口径**

四类核心订单按以下关系映射：

| 业务订单 | 业务单号                             | Funds / Ledger `business_type` | 账户字段                     |
| ---- | -------------------------------- | ------------------------------ | ------------------------ |
| 法币入金 | `payment_order.payment_no`       | `PAYMENT_DEPOSIT`              | `destination_account_id` |
| 法币出金 | `payment_order.payment_no`       | `PAYMENT_WITHDRAWAL`           | `source_account_id`      |
| 链上充值 | `deposit_order.deposit_no`       | `CHAIN_DEPOSIT`                | `account_id`             |
| 链上提币 | `withdrawal_order.withdrawal_no` | `CHAIN_WITHDRAWAL`             | `account_id`             |

这些业务类型已按 CherryFi 的 `BusinessType` 枚举核实。`funds_operation.operation_type` 使用 `HOLD / RELEASE / COMMIT / CREDIT / DEBIT` 等枚举值；Ledger 事件使用 `HOLD / RELEASE / COMMIT / POST / GAS_FEE`。

以下 SQL 中，`business_orders` 都使用 MySQL 5.7 支持的派生表写法，不依赖 CTE。

## **第一组：业务订单 → 账户、账户资产、账户余额**

**用途：** 从四类订单出发，检查订单关联的账户、资产是否存在，账户是否开通该资产，以及当前资金余额。

```
SELECT
    bo.business_type,
    bo.business_no,
    bo.order_status,
    bo.order_amount,
    bo.order_fee_amount,
    bo.account_id,

    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,
    a.status AS account_status,

    le.entity_code,
    le.entity_name,

    aa.id AS account_asset_id,
    aa.status AS account_asset_status,

    am.id AS asset_id,
    am.asset_code,
    am.asset_name,
    am.asset_type,
    am.network,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,
    ab.version AS balance_version,
    ab.updated_at AS balance_updated_at

FROM
(
    SELECT
        'PAYMENT_DEPOSIT' AS business_type,
        p.payment_no AS business_no,
        p.status AS order_status,
        p.net_amount AS order_amount,
        p.fee_amount AS order_fee_amount,
        p.destination_account_id AS account_id,
        p.asset_id,
        p.legal_entity AS legal_entity_code,
        p.created_at
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_DEPOSIT'

    UNION ALL

    SELECT
        'PAYMENT_WITHDRAWAL',
        p.payment_no,
        p.status,
        p.payment_amount,
        p.fee_amount,
        p.source_account_id,
        p.asset_id,
        p.legal_entity,
        p.created_at
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_WITHDRAWAL'

    UNION ALL

    SELECT
        'CHAIN_DEPOSIT',
        d.deposit_no,
        d.status,
        d.amount,
        0,
        d.account_id,
        d.asset_id,
        NULL,
        d.created_at
    FROM deposit_order d

    UNION ALL

    SELECT
        'CHAIN_WITHDRAWAL',
        w.withdrawal_no,
        w.status,
        w.amount,
        w.fee_amount,
        w.account_id,
        w.asset_id,
        NULL,
        w.created_at
    FROM withdrawal_order w
) bo

LEFT JOIN account a
    ON a.id = bo.account_id

LEFT JOIN legal_entity le
    ON le.id = a.legal_entity_id

LEFT JOIN account_asset aa
    ON aa.account_id = bo.account_id
   AND aa.asset_id = bo.asset_id

LEFT JOIN asset_master am
    ON am.id = bo.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = bo.account_id
   AND ab.asset_id = bo.asset_id

WHERE 1 = 1
-- 可选：指定业务单号
-- AND bo.business_no = '填写业务单号'

ORDER BY bo.created_at DESC, bo.business_no;
```

**重点检查：**

- `account_id` 是否能关联到 `account`。
- 账户是否开通对应资产，即 `account_asset` 是否存在。
- 是否存在 `account_balance`。
- `total_balance = available_balance + frozen_balance` 是否成立。
- 法币出金取付款账户，法币入金取收款账户，不能混用。

注意：法币订单的 `legal_entity` 直接来自订单；链上订单没有这个字段，所以法律实体通过 `account.legal_entity_id` 获取。

## **第二组：业务订单 → Funds Operation、Account Hold**

**用途：** 核查业务订单对应的资金操作流水，以及冻结、消耗、释放情况。

这里先对 `funds_operation` 聚合，再关联订单；避免一笔订单有多条资金操作时重复放大订单金额。

```
SELECT
    bo.business_type,
    bo.business_no,
    bo.order_status,
    bo.account_id,
    bo.asset_id,
    bo.order_amount,

    fo.operation_count,
    fo.hold_amount,
    fo.release_amount,
    fo.commit_amount,
    fo.credit_amount,
    fo.debit_amount,
    fo.success_operation_count,
    fo.failed_operation_count,

    h.hold_no,
    h.hold_amount AS original_hold_amount,
    h.consumed_amount,
    h.released_amount,
    h.hold_amount - h.consumed_amount - h.released_amount
        AS remaining_hold_amount,
    h.status AS hold_status

FROM
(
    SELECT
        'PAYMENT_DEPOSIT' AS business_type,
        p.payment_no AS business_no,
        p.status AS order_status,
        p.destination_account_id AS account_id,
        p.asset_id,
        p.net_amount AS order_amount,
        NULL AS hold_no
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_DEPOSIT'

    UNION ALL

    SELECT
        'PAYMENT_WITHDRAWAL',
        p.payment_no,
        p.status,
        p.source_account_id,
        p.asset_id,
        p.payment_amount,
        p.funds_hold_no
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_WITHDRAWAL'

    UNION ALL

    SELECT
        'CHAIN_DEPOSIT',
        d.deposit_no,
        d.status,
        d.account_id,
        d.asset_id,
        d.amount,
        NULL
    FROM deposit_order d

    UNION ALL

    SELECT
        'CHAIN_WITHDRAWAL',
        w.withdrawal_no,
        w.status,
        w.account_id,
        w.asset_id,
        w.amount,
        w.hold_no
    FROM withdrawal_order w
) bo

LEFT JOIN
(
    SELECT
        business_type,
        business_no,
        account_id,
        asset_id,
        COUNT(*) AS operation_count,

        SUM(CASE WHEN operation_type = 'HOLD'
                 THEN amount ELSE 0 END) AS hold_amount,

        SUM(CASE WHEN operation_type = 'RELEASE'
                 THEN amount ELSE 0 END) AS release_amount,

        SUM(CASE WHEN operation_type = 'COMMIT'
                 THEN amount ELSE 0 END) AS commit_amount,

        SUM(CASE WHEN operation_type = 'CREDIT'
                 THEN amount ELSE 0 END) AS credit_amount,

        SUM(CASE WHEN operation_type = 'DEBIT'
                 THEN amount ELSE 0 END) AS debit_amount,

        SUM(CASE WHEN status IN ('SUCCESS', 'COMPLETED')
                 THEN 1 ELSE 0 END) AS success_operation_count,

        SUM(CASE WHEN status = 'FAILED'
                 THEN 1 ELSE 0 END) AS failed_operation_count

    FROM funds_operation
    GROUP BY
        business_type,
        business_no,
        account_id,
        asset_id
) fo
    ON fo.business_type = bo.business_type
   AND fo.business_no = bo.business_no
   AND fo.account_id = bo.account_id
   AND fo.asset_id = bo.asset_id

LEFT JOIN account_hold h
    ON h.hold_no = bo.hold_no

WHERE 1 = 1
-- AND bo.business_no = '填写业务单号'

ORDER BY bo.business_no;
```

**重点理解：**

- 法币入金、链上充值：正常情况下主要是 `CREDIT`。
- 法币出金、链上提币：一般经历 `HOLD`，然后 `COMMIT` 或 `RELEASE`。
- `account_hold` 记录冻结生命周期，`funds_operation` 记录每次资金操作，两者不是一回事。
- `remaining_hold_amount = hold_amount - consumed_amount - released_amount`。

特别注意：`CHAIN_WITHDRAWAL` 的提币 Gas 可能由另一种业务类型 `CHAIN_WITHDRAWAL_GAS` 记账；平台支付 Gas 的 `chargeChainGas` 不写用户 `funds_operation`，所以本组不会把平台 Gas 操作误认为用户冻结或扣款。

## **第三组：业务订单 → Ledger Transaction、Entry、Account、Subject**

**用途：** 查看一笔业务产生了哪些账务交易、每笔交易有哪些借贷分录，以及分录最终落在哪个账务账户和会计科目。

这里必须按以下路径关联：

`业务订单 → ledger_transaction.business_type + business_no → ledger_entry.transaction_id → ledger_account → ledger_subject`

不能直接把订单同时 JOIN 到 `ledger_transaction` 和 `ledger_entry` 后再按业务号汇总，否则一笔业务产生多个事件时容易出现分录重复。

```
SELECT
    bo.business_type,
    bo.business_no,
    bo.order_status,
    bo.account_id,
    bo.asset_id,
    bo.order_amount,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.transaction_status,
    lt.legal_entity,
    lt.currency AS transaction_currency,
    lt.business_time,
    lt.posted_at,

    e.id AS ledger_entry_id,
    e.line_no,
    e.entry_type,
    e.amount AS entry_amount,
    e.currency AS entry_currency,
    e.network AS entry_network,
    e.description AS entry_description,

    la.id AS ledger_account_id,
    la.account_no AS ledger_account_no,
    la.owner_type,
    la.owner_id,
    la.account_type AS ledger_account_type,
    la.status AS ledger_account_status,

    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side

FROM
(
    SELECT
        'PAYMENT_DEPOSIT' AS business_type,
        p.payment_no AS business_no,
        p.status AS order_status,
        p.destination_account_id AS account_id,
        p.asset_id,
        p.net_amount AS order_amount
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_DEPOSIT'

    UNION ALL

    SELECT
        'PAYMENT_WITHDRAWAL',
        p.payment_no,
        p.status,
        p.source_account_id,
        p.asset_id,
        p.payment_amount
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_WITHDRAWAL'

    UNION ALL

    SELECT
        'CHAIN_DEPOSIT',
        d.deposit_no,
        d.status,
        d.account_id,
        d.asset_id,
        d.amount
    FROM deposit_order d

    UNION ALL

    SELECT
        'CHAIN_WITHDRAWAL',
        w.withdrawal_no,
        w.status,
        w.account_id,
        w.asset_id,
        w.amount
    FROM withdrawal_order w
) bo

LEFT JOIN ledger_transaction lt
    ON lt.business_type = bo.business_type
   AND lt.business_no = bo.business_no

LEFT JOIN ledger_entry e
    ON e.transaction_id = lt.id

LEFT JOIN ledger_account la
    ON la.id = e.ledger_account_id

LEFT JOIN ledger_subject ls
    ON ls.id = e.subject_id

WHERE 1 = 1
-- AND bo.business_no = '填写业务单号'

ORDER BY
    bo.business_no,
    lt.id,
    e.line_no;
```

**重点检查：**

- 一笔业务是否产生了预期的账务事件。
- 冻结、释放、扣款等不同事件是否各自形成独立的 `ledger_transaction`。
- 每笔 `ledger_transaction` 的分录借贷是否平衡。
- 用户负债分录是否落在用户自己的 `ledger_account` 上。
- `ledger_entry.subject_id` 与 `ledger_account.subject_id` 是否一致。

### **补充：查看链上提币 Gas 分录**

链上提币的本金和用户手续费使用 `CHAIN_WITHDRAWAL`，而平台支付 Gas 使用 `CHAIN_WITHDRAWAL_GAS`，两者是不同的业务类型。可以单独查询：

```
SELECT
    w.withdrawal_no,
    w.tx_hash,
    lt.transaction_no,
    lt.business_type,
    lt.business_event_type,
    lt.transaction_status,
    e.line_no,
    e.entry_type,
    e.amount,
    ls.subject_code,
    ls.subject_name,
    la.owner_type,
    la.owner_id
FROM withdrawal_order w
LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CHAIN_WITHDRAWAL_GAS'
   AND lt.business_no = w.withdrawal_no
LEFT JOIN ledger_entry e
    ON e.transaction_id = lt.id
LEFT JOIN ledger_account la
    ON la.id = e.ledger_account_id
LEFT JOIN ledger_subject ls
    ON ls.id = e.subject_id
WHERE 1 = 1
-- AND w.withdrawal_no = '填写提币单号'
ORDER BY w.withdrawal_no, lt.id, e.line_no;
```

预期 Gas 分录为：

- 借：`5002 CHAIN_NETWORK_FEE`
- 贷：`1002 CHAIN_WALLET_ASSET`

这里的 Gas 是平台承担的链上成本，不应当算作用户 `account_balance` 的扣减。

## **第四组：Account Balance 与 Ledger 用户负债勾稽**

**用途：** 检查用户资金余额投影和 Ledger 用户负债是否一致。

CherryFi 的用户资金余额与 Ledger 科目关系是：

| Account Balance     | Ledger 科目                       | 余额方向     |
| ------------------- | ------------------------------- | -------- |
| `available_balance` | 2001 `USER_AVAILABLE_LIABILITY` | 贷方正常     |
| `frozen_balance`    | 2003 `USER_FROZEN_LIABILITY`    | 贷方正常     |
| `total_balance`     | 2001 + 2003                     | 两者正常余额之和 |

因为 2001 和 2003 都是贷方正常科目，因此：

\\[ LedgerBalance = credit\\\_total - debit\\\_total \\]

SQL：

```
SELECT
    a.id AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,

    le.entity_code,

    am.id AS asset_id,
    am.asset_code,
    am.network,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,

    COALESCE(lb.available_ledger_balance, 0)
        AS available_ledger_balance,

    COALESCE(lb.frozen_ledger_balance, 0)
        AS frozen_ledger_balance,

    COALESCE(lb.available_ledger_balance, 0)
      + COALESCE(lb.frozen_ledger_balance, 0)
        AS total_ledger_liability,

    ab.available_balance
      - COALESCE(lb.available_ledger_balance, 0)
        AS available_difference,

    ab.frozen_balance
      - COALESCE(lb.frozen_ledger_balance, 0)
        AS frozen_difference,

    ab.total_balance
      - COALESCE(lb.available_ledger_balance, 0)
      - COALESCE(lb.frozen_ledger_balance, 0)
        AS total_difference,

    CASE
        WHEN ABS(
            ab.available_balance
            - COALESCE(lb.available_ledger_balance, 0)
        ) > 0.000000000000000001
        THEN 'AVAILABLE_MISMATCH'

        WHEN ABS(
            ab.frozen_balance
            - COALESCE(lb.frozen_ledger_balance, 0)
        ) > 0.000000000000000001
        THEN 'FROZEN_MISMATCH'

        WHEN ABS(
            ab.total_balance
            - COALESCE(lb.available_ledger_balance, 0)
            - COALESCE(lb.frozen_ledger_balance, 0)
        ) > 0.000000000000000001
        THEN 'TOTAL_MISMATCH'

        ELSE 'MATCHED'
    END AS reconcile_result

FROM account_balance ab

JOIN account a
    ON a.id = ab.account_id

JOIN legal_entity le
    ON le.id = a.legal_entity_id

JOIN asset_master am
    ON am.id = ab.asset_id

LEFT JOIN
(
    SELECT
        la.owner_id,
        la.legal_entity,
        la.currency,
        la.network,

        SUM(
            CASE
                WHEN ls.subject_code = '2001'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                        THEN lab.credit_total - lab.debit_total
                        ELSE lab.debit_total - lab.credit_total
                    END
                ELSE 0
            END
        ) AS available_ledger_balance,

        SUM(
            CASE
                WHEN ls.subject_code = '2003'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                        THEN lab.credit_total - lab.debit_total
                        ELSE lab.debit_total - lab.credit_total
                    END
                ELSE 0
            END
        ) AS frozen_ledger_balance

    FROM ledger_account la

    JOIN ledger_subject ls
        ON ls.id = la.subject_id

    LEFT JOIN ledger_account_balance lab
        ON lab.ledger_account_id = la.id
       AND lab.currency = la.currency
       AND lab.network = la.network

    WHERE la.owner_type = 'USER'
      AND ls.subject_code IN ('2001', '2003')

    GROUP BY
        la.owner_id,
        la.legal_entity,
        la.currency,
        la.network
) lb
    ON lb.owner_id = CAST(a.id AS CHAR)
   AND lb.legal_entity = le.entity_code
   AND lb.currency = am.asset_code
   AND lb.network = am.network

WHERE 1 = 1
-- 可选：只看差异
-- AND (
--     ABS(ab.available_balance - COALESCE(lb.available_ledger_balance, 0)) > 0.000000000000000001
--     OR ABS(ab.frozen_balance - COALESCE(lb.frozen_ledger_balance, 0)) > 0.000000000000000001
-- )

ORDER BY
    reconcile_result,
    a.id,
    am.asset_code,
    am.network;
```

**这组 SQL 是五组里面最重要的一组。**

它不是简单检查订单是否记账，而是检查两个不同模型的余额是否一致：

- `account_balance`：业务资金余额投影。
- `ledger_account_balance`：账务分录累计发生额形成的余额快照。

需要特别注意：Ledger 的余额快照不是直接存一个余额字段，而是分别累计借方和贷方发生额。不能直接使用 `credit_total` 代替负债余额。

## **第五组：资金与账务异常检查**

这组 SQL 用于排查常见异常，包括：

1. 已完成业务订单没有对应 Funds Operation。
2. 已完成业务订单没有对应 Ledger Transaction。
3. Ledger 存在无法关联到四类核心业务订单的交易。
4. Account Balance 的总余额与可用、冻结余额不一致。
5. Account Hold 的剩余冻结金额与 Account Balance 冻结余额不一致。

### **5.1 已完成业务订单缺少 Funds Operation**

```
SELECT
    bo.business_type,
    bo.business_no,
    bo.order_status,
    bo.account_id,
    bo.asset_id,
    bo.expected_operation,
    bo.order_amount
FROM
(
    SELECT
        'PAYMENT_DEPOSIT' AS business_type,
        p.payment_no AS business_no,
        p.status AS order_status,
        p.destination_account_id AS account_id,
        p.asset_id,
        'CREDIT' AS expected_operation,
        p.net_amount AS order_amount
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_DEPOSIT'
      AND p.status = 'SUCCEEDED'

    UNION ALL

    SELECT
        'PAYMENT_WITHDRAWAL',
        p.payment_no,
        p.status,
        p.source_account_id,
        p.asset_id,
        'HOLD',
        p.payment_amount
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_WITHDRAWAL'
      AND p.ledger_status IN ('POSTED', 'RELEASED')

    UNION ALL

    SELECT
        'CHAIN_DEPOSIT',
        d.deposit_no,
        d.status,
        d.account_id,
        d.asset_id,
        'CREDIT',
        d.amount
    FROM deposit_order d
    WHERE d.status = 'CREDITED'

    UNION ALL

    SELECT
        'CHAIN_WITHDRAWAL',
        w.withdrawal_no,
        w.status,
        w.account_id,
        w.asset_id,
        'HOLD',
        w.amount
    FROM withdrawal_order w
    WHERE w.status IN ('CONFIRMED', 'FAILED')
) bo

WHERE NOT EXISTS
(
    SELECT 1
    FROM funds_operation fo
    WHERE fo.business_type = bo.business_type
      AND fo.business_no = bo.business_no
      AND fo.account_id = bo.account_id
      AND fo.asset_id = bo.asset_id
      AND fo.operation_type = bo.expected_operation
      AND fo.status IN ('SUCCESS', 'COMPLETED')
)

ORDER BY bo.business_no;
```

注意：这里检查的是业务是否存在预期的关键操作，不代表所有业务只应有一条 Funds Operation。比如出金通常还会有 `COMMIT` 或 `RELEASE`。

### **5.2 已完成业务订单缺少 Ledger Transaction**

```
SELECT
    bo.business_type,
    bo.business_no,
    bo.order_status,
    bo.account_id,
    bo.asset_id
FROM
(
    SELECT
        'PAYMENT_DEPOSIT' AS business_type,
        p.payment_no AS business_no,
        p.status AS order_status,
        p.destination_account_id AS account_id,
        p.asset_id
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_DEPOSIT'
      AND p.status = 'SUCCEEDED'

    UNION ALL

    SELECT
        'PAYMENT_WITHDRAWAL',
        p.payment_no,
        p.status,
        p.source_account_id,
        p.asset_id
    FROM payment_order p
    WHERE p.payment_type = 'FIAT_WITHDRAWAL'
      AND p.ledger_status IN ('POSTED', 'RELEASED')

    UNION ALL

    SELECT
        'CHAIN_DEPOSIT',
        d.deposit_no,
        d.status,
        d.account_id,
        d.asset_id
    FROM deposit_order d
    WHERE d.status = 'CREDITED'

    UNION ALL

    SELECT
        'CHAIN_WITHDRAWAL',
        w.withdrawal_no,
        w.status,
        w.account_id,
        w.asset_id
    FROM withdrawal_order w
    WHERE w.status IN ('CONFIRMED', 'FAILED')
) bo

WHERE NOT EXISTS
(
    SELECT 1
    FROM ledger_transaction lt
    WHERE lt.business_type = bo.business_type
      AND lt.business_no = bo.business_no
)

ORDER BY bo.business_no;
```

这条查询检查的是是否存在任何关联账务交易。若要进一步确认交易是否真的有分录，还需要检查 `ledger_entry`。

### **5.3 孤立 Ledger Transaction**

检查四类业务订单之外的 Ledger 交易，便于识别无法通过这些订单找到来源的账务交易。

```
SELECT
    lt.id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.transaction_status,
    lt.legal_entity,
    lt.currency,
    lt.created_at
FROM ledger_transaction lt

WHERE lt.business_type IN (
    'PAYMENT_DEPOSIT',
    'PAYMENT_WITHDRAWAL',
    'CHAIN_DEPOSIT',
    'CHAIN_WITHDRAWAL'
)

AND NOT EXISTS
(
    SELECT 1
    FROM payment_order p
    WHERE p.payment_no = lt.business_no
      AND (
            (p.payment_type = 'FIAT_DEPOSIT'
             AND lt.business_type = 'PAYMENT_DEPOSIT')
         OR (p.payment_type = 'FIAT_WITHDRAWAL'
             AND lt.business_type = 'PAYMENT_WITHDRAWAL')
      )
)

AND NOT EXISTS
(
    SELECT 1
    FROM deposit_order d
    WHERE d.deposit_no = lt.business_no
      AND lt.business_type = 'CHAIN_DEPOSIT'
)

AND NOT EXISTS
(
    SELECT 1
    FROM withdrawal_order w
    WHERE w.withdrawal_no = lt.business_no
      AND lt.business_type = 'CHAIN_WITHDRAWAL'
)

ORDER BY lt.created_at DESC;
```

这里的“孤立”仅表示无法匹配本组覆盖的四类业务订单，不代表这笔 Ledger 交易一定错误。其他业务类型，例如卡授权、卡清算、内部转账、兑换等，本来就不在这四类订单范围内。

### **5.4 Account Balance 内部余额不平**

```
SELECT
    a.id AS account_id,
    a.account_no,
    am.asset_code,
    am.network,
    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.total_balance
      - ab.available_balance
      - ab.frozen_balance AS difference
FROM account_balance ab
JOIN account a
    ON a.id = ab.account_id
JOIN asset_master am
    ON am.id = ab.asset_id
WHERE ABS(
    ab.total_balance
    - ab.available_balance
    - ab.frozen_balance
) > 0.000000000000000001
ORDER BY a.id, am.asset_code, am.network;
```

按照 CherryFi 的设计，`pending_in_balance` 和 `pending_out_balance` 不属于 `total_balance` 的组成部分，不能把它们加到上述等式中。

### **5.5 Account Hold 与账户冻结余额核对**

`account_balance.frozen_balance` 是账户维度的冻结余额，而 `account_hold` 是冻结业务明细。因此需要先汇总所有未消耗、未释放的冻结金额，再与账户余额比较。

```
SELECT
    a.id AS account_id,
    a.account_no,
    am.asset_code,
    am.network,

    ab.frozen_balance,

    COALESCE(h.hold_remaining, 0) AS hold_remaining,

    ab.frozen_balance
      - COALESCE(h.hold_remaining, 0) AS difference

FROM account_balance ab

JOIN account a
    ON a.id = ab.account_id

JOIN asset_master am
    ON am.id = ab.asset_id

LEFT JOIN
(
    SELECT
        account_id,
        asset_id,
        SUM(
            hold_amount
            - consumed_amount
            - released_amount
        ) AS hold_remaining
    FROM account_hold
    WHERE status IN (
        'ACTIVE',
        'PARTIALLY_CONSUMED',
        'PARTIALLY_RELEASED'
    )
    GROUP BY account_id, asset_id
) h
    ON h.account_id = ab.account_id
   AND h.asset_id = ab.asset_id

WHERE ABS(
    ab.frozen_balance
    - COALESCE(h.hold_remaining, 0)
) > 0.000000000000000001

ORDER BY a.id, am.asset_code, am.network;
```

这条查询可以发现：

- 账户冻结余额大于所有冻结单剩余金额：可能存在没有对应冻结单的冻结资金。
- 账户冻结余额小于所有冻结单剩余金额：可能存在冻结余额少记、冻结单状态或金额异常。
- 冻结单已消耗或释放，但账户冻结余额没有同步变化。

### **5.6 Ledger Transaction 存在，但没有 Ledger Entry**

```
SELECT
    lt.id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_status,
    lt.legal_entity,
    lt.currency,
    lt.created_at
FROM ledger_transaction lt
WHERE NOT EXISTS
(
    SELECT 1
    FROM ledger_entry e
    WHERE e.transaction_id = lt.id
)
ORDER BY lt.created_at DESC;
```

正常的 `POSTED` 交易至少应有两条分录。这里查出无分录的交易后，应结合交易状态进一步判断；如果是已过账交易，则属于需要优先排查的异常。

## **五组 SQL 的使用顺序**

建议按以下顺序执行：

| 顺序 | SQL                 | 主要回答的问题             |
| -- | ------------------- | ------------------- |
| 1  | 订单与账户资产关联           | 业务订单对应哪个账户、哪种资产？    |
| 2  | 订单与 Funds、Hold 关联   | 用户资金发生过哪些操作？        |
| 3  | 订单与 Ledger 关联       | 每次资金操作对应哪些账务分录？     |
| 4  | Account 与 Ledger 勾稽 | 业务余额与账务余额是否一致？      |
| 5  | 异常检查                | 是否存在漏记账、孤立账务、冻结不一致？ |

## **需要特别注意的几个边界**

1. **订单状态不能完全代替资金状态。** 例如出金订单失败，可能已经冻结后又释放；不能只根据订单状态判断有没有发生过账务变化。
2. **一笔业务可能有多笔 Ledger Transaction。** 例如出金可能产生 HOLD、COMMIT 或 RELEASE 事件。分析时要保留 `business_event_type`，不要只按业务号合并交易。
3. **Ledger Entry 才是账务事实。** `ledger_account_balance` 是分录累计形成的余额快照。若怀疑快照异常，还需要用 `ledger_entry` 重新汇总并与快照比较。
4. **平台资金与用户负债是不同口径。** 第四组只检查用户 2001、2003 两个负债科目与用户余额的勾稽，不代表银行存款、链上钱包资产、渠道应收也已经完成核对。
5. **第五组的异常结果需要结合业务阶段判断。** 例如订单尚未完成、仍在处理中时，没有最终记账可能是正常状态，不应直接认定为资金事故。

## **执行性能建议**

这些 SQL 都是只读查询，但在数据量较大时建议先按业务单号验证，再扩大范围。核心关联字段已经有对应索引，例如：

- `funds_operation(business_type, business_no)`
- `ledger_transaction` 的业务唯一键
- `ledger_entry(transaction_id)`
- `account_hold(hold_no)`、`account_hold(account_id, asset_id)`
- `account_balance(account_id, asset_id)`
- `ledger_account(owner_type, owner_id)`

如果要按时间范围排查，建议在四类订单的各自子查询中增加时间过滤条件，而不是只在最外层过滤，这样更容易减少扫描量。

**最终建议：** 先执行第四组，确认账户余额和 Ledger 负债是否整体一致；再用第一至第三组定位具体业务链路；最后执行第五组寻找异常。这样可以从余额差异反向追踪到具体订单、资金操作和账务分录。

以上 SQL 均为 `SELECT`，兼容 MySQL 5.7.44，不包含 CTE、窗口函数或写操作。