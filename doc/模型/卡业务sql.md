已按 CherryFi 当前 `main` 分支的迁移脚本和 Java 实现核对了卡结算相关结构。这里有一个重要更新：仓库已经新增了 `V12__card_settlement.sql`、`V13__card_clearing_fee.sql` 和 `V14__card_fx_spread_subject.sql`，因此本次 SQL 会以这些迁移执行后的最终结构为准，而不是只使用早期 V5 卡模块的表结构。

本次查询严格限定为**只读 SQL，兼容 MySQL 5.7.44**。不使用 CTE、窗口函数或用户变量；不假设实际卡号、授权号、结算批次号。未提供具体业务编号的地方，先提供可直接执行的全量查询，并在适合的位置标出可添加的过滤条件。

另外，卡结算的重点是区分三个状态：

- 清算入账：用户冻结资金已扣减，平台形成卡组织待结算应付。
- 结算指令：平台生成实际出款指令，但不代表银行已经完成付款。
- 结算完成：冲销卡组织应付、扣减银行存款，并更新 Treasury 余额及外部流水记录。

## **一、第一组：开卡业务 → 卡产品 → 卡账户 → 用户资金账户**

查询卡产品、卡片、卡账户、用户资金账户、法律实体和结算资产，确认一张卡最终绑定哪个资金账户。

```
SELECT
    c.id AS card_id,
    c.card_no,
    c.masked_pan,
    c.card_type,
    c.status AS card_status,
    c.created_at AS card_created_at,

    cp.id AS card_product_id,
    cp.product_code,
    cp.product_name,
    cp.network,
    cp.currency AS product_currency,
    cp.issuer_code,

    ca.id AS card_account_id,
    ca.card_account_no,
    ca.user_id,
    ca.account_id,
    ca.asset_id,
    ca.status AS card_account_status,

    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,
    a.status AS account_status,

    le.id AS legal_entity_id,
    le.entity_code,
    le.entity_name,

    am.asset_code,
    am.asset_name,
    am.asset_type,
    am.network AS asset_network

FROM card c
JOIN card_product cp
    ON cp.id = c.card_product_id
JOIN card_account ca
    ON ca.id = c.card_account_id
JOIN account a
    ON a.id = ca.account_id
JOIN legal_entity le
    ON le.id = ca.legal_entity_id
JOIN asset_master am
    ON am.id = ca.asset_id

ORDER BY c.id DESC;
```

**重点：**

- `card.card_account_id → card_account.id`。
- `card_account.account_id → account.id`。
- `card_account.asset_id → asset_master.id`。
- `card_account.legal_entity_id → legal_entity.id`。
- `card_product.currency` 是产品配置币种，`card_account.asset_id` 才是实际绑定资金资产，不能直接假设两者一定相同。

## **二、第二组：开卡业务 → 账户资产 → 账户余额**

验证卡账户绑定的资金账户是否有对应资产，以及开卡相关账户的余额状态。

```
SELECT
    ca.card_account_no,
    ca.user_id,
    ca.account_id,
    ca.asset_id,

    a.account_no,
    a.account_type,
    a.status AS account_status,

    aa.id AS account_asset_id,
    aa.status AS account_asset_status,

    am.asset_code,
    am.asset_name,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,
    ab.version AS balance_version,
    ab.updated_at AS balance_updated_at,

    CASE
        WHEN aa.id IS NULL THEN 'MISSING_ACCOUNT_ASSET'
        WHEN ab.id IS NULL THEN 'MISSING_ACCOUNT_BALANCE'
        WHEN ab.total_balance <> (
            ab.available_balance + ab.frozen_balance
        ) THEN 'BALANCE_INCONSISTENT'
        ELSE 'NORMAL'
    END AS check_result

FROM card_account ca
JOIN account a
    ON a.id = ca.account_id
JOIN asset_master am
    ON am.id = ca.asset_id
LEFT JOIN account_asset aa
    ON aa.account_id = ca.account_id
   AND aa.asset_id = ca.asset_id
LEFT JOIN account_balance ab
    ON ab.account_id = ca.account_id
   AND ab.asset_id = ca.asset_id

ORDER BY ca.id DESC;
```

**重点：** 这组 SQL 不是为了证明开卡产生了资金变更，而是验证卡账户绑定的资金账户及余额是否完整。CherryFi 当前 `createCardAccount()` 和 `createCard()` 不调用 FundsService，不产生冻结或扣款，也不产生 Ledger 分录。

## **三、第三组：卡授权 → Funds Operation → Account Hold**

这组是卡业务与资金模块的关键关联。

卡授权时，资金操作是 `HOLD`，不是最终扣款。

```
SELECT
    ca.authorization_no,
    ca.processor_code,
    ca.card_id,
    ca.card_account_id,
    ca.account_id,
    ca.billing_currency,
    ca.authorized_amount,
    ca.captured_amount,
    ca.reversed_amount,
    ca.remaining_hold_amount,
    ca.authorization_status,
    ca.hold_no,

    ah.id AS account_hold_id,
    ah.hold_no AS account_hold_no,
    ah.hold_amount,
    ah.consumed_amount,
    ah.released_amount,
    ah.status AS hold_status,

    fo.id AS funds_operation_id,
    fo.operation_no,
    fo.operation_type,
    fo.amount AS operation_amount,
    fo.status AS operation_status,
    fo.idempotency_key,
    fo.created_at AS operation_created_at

FROM card_authorization ca

LEFT JOIN account_hold ah
    ON ah.hold_no = ca.hold_no

LEFT JOIN funds_operation fo
    ON fo.business_type = 'CARD_AUTHORIZATION'
   AND fo.business_no = ca.authorization_no
   AND fo.account_id = ca.account_id

ORDER BY ca.id DESC;
```

再单独核查卡业务所有资金操作：

```
SELECT
    fo.id,
    fo.operation_no,
    fo.business_type,
    fo.business_no,
    fo.operation_type,
    fo.account_id,
    fo.asset_id,
    am.asset_code,
    fo.amount,
    fo.status,
    fo.idempotency_key,
    fo.created_at

FROM funds_operation fo
LEFT JOIN asset_master am
    ON am.id = fo.asset_id

WHERE fo.business_type IN (
    'CARD_AUTHORIZATION',
    'CARD_CLEARING',
    'CARD_REFUND',
    'CARD_DISPUTE'
)

ORDER BY fo.id DESC;
```

核查冻结资金的金额是否闭合：

```
SELECT
    ah.hold_no,
    ah.business_type,
    ah.business_no,
    ah.account_id,
    ah.asset_id,
    ah.hold_amount,
    ah.consumed_amount,
    ah.released_amount,

    ah.hold_amount
      - ah.consumed_amount
      - ah.released_amount AS calculated_remaining_amount,

    ca.remaining_hold_amount,

    CASE
        WHEN ah.hold_amount
             < ah.consumed_amount + ah.released_amount
            THEN 'HOLD_OVER_CONSUMED'
        WHEN ah.hold_amount
             - ah.consumed_amount
             - ah.released_amount
             <> ca.remaining_hold_amount
            THEN 'REMAINING_HOLD_MISMATCH'
        ELSE 'NORMAL'
    END AS check_result

FROM account_hold ah
JOIN card_authorization ca
    ON ca.hold_no = ah.hold_no

WHERE ah.business_type = 'CARD_AUTHORIZATION'

ORDER BY ah.id DESC;
```

**注意：** 最后一条核查以 `account_hold` 与授权表中的剩余冻结金额为比较对象。若账户冻结还包含其他业务，应结合 `account_balance.frozen_balance` 做账户维度的总量核对，不能直接拿某一笔授权的冻结金额与账户总冻结金额比较。

## **四、第四组：卡授权 → 授权事件 → 清算 → 退款**

### **4.1 授权与清算明细**

```
SELECT
    ca.authorization_no,
    ca.card_id,
    ca.card_account_id,
    ca.account_id,
    ca.processor_code,

    ca.transaction_currency,
    ca.transaction_amount,
    ca.billing_currency,
    ca.authorized_amount,
    ca.captured_amount,
    ca.reversed_amount,
    ca.refunded_amount,
    ca.remaining_hold_amount,
    ca.authorization_status,

    cc.id AS clearing_id,
    cc.clearing_no,
    cc.processor_clearing_id,
    cc.currency AS clearing_currency,
    cc.transaction_amount,
    cc.fx_rate,
    cc.amount AS clearing_amount,
    cc.cardholder_fee,
    cc.total_amount,
    cc.fee_amount AS platform_fee_amount,
    cc.settlement_batch_id,
    cc.status AS clearing_status,
    cc.clearing_time

FROM card_authorization ca
LEFT JOIN card_clearing cc
    ON cc.authorization_no = ca.authorization_no

ORDER BY ca.id DESC, cc.id;
```

### **4.2 授权生命周期事件**

```
SELECT
    e.id,
    e.authorization_id,
    e.authorization_no,
    e.event_type,
    e.processor_event_id,
    e.amount,
    e.currency,
    e.event_time,
    e.idempotency_key,
    e.created_at

FROM card_authorization_event e

ORDER BY e.authorization_id DESC, e.id;
```

### **4.3 清算费用明细**

```
SELECT
    cc.authorization_no,
    cc.clearing_no,
    cc.currency AS clearing_currency,

    f.fee_type,
    f.fee_payer,
    f.fee_bearer,
    f.subject_code,
    f.fee_direction,
    f.fee_amount,
    f.currency AS fee_currency,
    f.fee_status,

    CASE f.fee_type
        WHEN 'CARDHOLDER_FEE' THEN '持卡人承担的交易手续费'
        WHEN 'FX_SPREAD' THEN '卡交易汇率差价收入'
        WHEN 'PROCESSOR_FEE' THEN '平台承担的处理商费用'
        WHEN 'SCHEME_FEE' THEN '平台承担的卡组织费用'
        WHEN 'INTERCHANGE' THEN '卡组织交换费应收'
        ELSE '其他费用'
    END AS fee_description

FROM card_clearing cc
LEFT JOIN card_clearing_fee f
    ON f.clearing_no = cc.clearing_no

ORDER BY cc.id DESC, f.id;
```

### **4.4 卡退款**

```
SELECT
    cr.id,
    cr.refund_no,
    cr.authorization_no,
    cr.clearing_no,
    cr.card_id,
    cr.account_id,
    cr.currency,
    cr.amount,
    cr.reason,
    cr.status,
    cr.processor_refund_id,
    cr.idempotency_key,
    cr.created_at,
    cr.updated_at,

    ca.authorized_amount,
    ca.captured_amount,
    ca.refunded_amount,
    ca.authorization_status

FROM card_refund cr
LEFT JOIN card_authorization ca
    ON ca.authorization_no = cr.authorization_no

ORDER BY cr.id DESC;
```

**重点：**

- 授权通过 `FundsService.hold()` 冻结用户资金。
- 清算通过 `FundsService.commitWithFees()` 消耗冻结资金。
- 撤销通过 `FundsService.release()` 释放剩余冻结。
- 退款通过 `FundsService.credit()` 增加用户可用余额。
- 退款的借方科目会根据是否存在已结算清算批次而不同：已结算时使用银行存款科目 `1001`，未结算时使用卡组织应付科目 `2004`。

## **五、第五组：卡业务 → Ledger Transaction → Entry → Account → Subject**

这是核查卡业务复式记账是否正确的核心查询。

```
SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.legal_entity,
    lt.currency AS transaction_currency,
    lt.transaction_status,
    lt.reversal_of,
    lt.posted_at,

    le.id AS ledger_entry_id,
    le.line_no,
    le.entry_type,
    le.currency AS entry_currency,
    le.amount,
    le.description AS entry_description,

    la.id AS ledger_account_id,
    la.account_no AS ledger_account_no,
    la.owner_type,
    la.owner_id,
    la.account_type,
    la.legal_entity AS ledger_legal_entity,

    ls.id AS subject_id,
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    lab.debit_total,
    lab.credit_total,

    CASE
        WHEN ls.normal_side = 'DEBIT'
            THEN lab.debit_total - lab.credit_total
        WHEN ls.normal_side = 'CREDIT'
            THEN lab.credit_total - lab.debit_total
        ELSE NULL
    END AS normal_balance

FROM ledger_transaction lt
JOIN ledger_entry le
    ON le.transaction_id = lt.id
JOIN ledger_account la
    ON la.id = le.ledger_account_id
JOIN ledger_subject ls
    ON ls.id = le.subject_id
LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = le.ledger_account_id
   AND lab.currency = le.currency
   AND lab.network = le.network

WHERE lt.business_type IN (
    'CARD_AUTHORIZATION',
    'CARD_CLEARING',
    'CARD_REFUND',
    'CARD_SETTLEMENT',
    'CARD_DISPUTE'
)

ORDER BY lt.id DESC, le.line_no;
```

### **5.1 按业务类型汇总借贷发生额**

```
SELECT
    lt.business_type,
    lt.business_event_type,
    lt.business_no,
    lt.legal_entity,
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
             THEN le.amount ELSE -le.amount END
    ) AS debit_credit_difference,

    COUNT(*) AS entry_count

FROM ledger_transaction lt
JOIN ledger_entry le
    ON le.transaction_id = lt.id

WHERE lt.business_type IN (
    'CARD_AUTHORIZATION',
    'CARD_CLEARING',
    'CARD_REFUND',
    'CARD_SETTLEMENT',
    'CARD_DISPUTE'
)
AND lt.transaction_status = 'POSTED'

GROUP BY
    lt.business_type,
    lt.business_event_type,
    lt.business_no,
    lt.legal_entity,
    le.currency

HAVING debit_amount <> credit_amount

ORDER BY lt.business_type, lt.business_no;
```

这条 SQL 只返回借贷不平衡的交易；无返回记录意味着当前查询范围内没有发现按币种汇总的借贷差异。

### **5.2 卡业务重点科目发生额**

```
SELECT
    lt.business_type,
    le.business_no,
    le.currency,

    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    SUM(
        CASE WHEN le.entry_type = 'DEBIT'
             THEN le.amount ELSE 0 END
    ) AS debit_amount,

    SUM(
        CASE WHEN le.entry_type = 'CREDIT'
             THEN le.amount ELSE 0 END
    ) AS credit_amount

FROM ledger_transaction lt
JOIN ledger_entry le
    ON le.transaction_id = lt.id
JOIN ledger_subject ls
    ON ls.id = le.subject_id

WHERE lt.business_type IN (
    'CARD_AUTHORIZATION',
    'CARD_CLEARING',
    'CARD_REFUND',
    'CARD_SETTLEMENT',
    'CARD_DISPUTE'
)
AND ls.subject_code IN (
    '1001',
    '1102',
    '2001',
    '2003',
    '2004',
    '4004',
    '4005',
    '4006',
    '5003'
)

GROUP BY
    lt.business_type,
    le.business_no,
    le.currency,
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side

ORDER BY le.business_no, ls.subject_code;
```

重点科目：

| 科目   | 名称           | 主要作用           |
| ---- | ------------ | -------------- |
| 1001 | 银行存款         | 卡结算实际付款、退款资金来源 |
| 1102 | 卡组织应收款       | 交换费应收          |
| 2001 | 用户可用资金负债     | 用户资金           |
| 2003 | 用户冻结资金负债     | 授权冻结及清算扣款      |
| 2004 | 卡组织/处理商待结算负债 | 清算后待支付款项       |
| 4004 | 卡交易手续费收入     | 持卡人手续费         |
| 4005 | 交换费收入        | Interchange    |
| 4006 | 卡汇率差价收入      | FX Spread      |
| 5003 | 卡组织及处理商手续费支出 | 平台承担的费用        |

## **六、第六组：卡结算 → 结算批次 → 结算明细 → 结算指令 → Treasury → 银行流水**

本次重点

这是卡业务从账务确认走向真实资金交割的完整追踪链路。

### **6.1 结算批次主表**

```
SELECT
    b.id AS batch_id,
    b.batch_no,
    b.processor_code,

    b.legal_entity_id,
    le.entity_code,
    le.entity_name,

    b.currency,
    b.settlement_date,

    b.gross_amount,
    b.fee_amount,
    b.scheme_fee_amount,
    b.interchange_amount,
    b.net_amount,

    b.item_count,
    b.status,
    b.idempotency_key,
    b.version,
    b.settled_at,
    b.created_at,
    b.updated_at,

    b.gross_amount
      + b.fee_amount
      + b.scheme_fee_amount
      - b.interchange_amount AS calculated_net_amount,

    CASE
        WHEN b.net_amount <>
             b.gross_amount
             + b.fee_amount
             + b.scheme_fee_amount
             - b.interchange_amount
            THEN 'BATCH_NET_AMOUNT_MISMATCH'
        ELSE 'NORMAL'
    END AS check_result

FROM card_settlement_batch b
JOIN legal_entity le
    ON le.id = b.legal_entity_id

ORDER BY b.id DESC;
```

批次净额按 V13 和 `CardSettlementService` 的实际实现计算：

\\[ \text{净结算金额} = \text{清算本金} + \text{处理商费用} + \text{卡组织费用} - \text{交换费应收} \\]

这里的 `fee_amount` 是处理商费用，`scheme_fee_amount` 是卡组织费用，`interchange_amount` 是交换费应收。

### **6.2 结算批次 → 结算明细 → 清算记录**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.currency AS batch_currency,
    b.status AS batch_status,

    si.id AS settlement_item_id,
    si.clearing_no,
    si.amount AS item_amount,
    si.fee_amount AS item_fee_amount,
    si.net_amount AS item_net_amount,

    cc.id AS clearing_id,
    cc.authorization_no,
    cc.account_id,
    cc.card_account_id,
    cc.amount AS clearing_amount,
    cc.cardholder_fee,
    cc.total_amount,
    cc.fee_amount AS clearing_platform_fee,
    cc.settlement_batch_id,
    cc.status AS clearing_status,
    cc.clearing_time,

    ca.processor_code AS authorization_processor_code,
    ca.billing_currency,
    ca.authorized_amount,
    ca.captured_amount

FROM card_settlement_batch b
JOIN card_settlement_item si
    ON si.batch_id = b.id
LEFT JOIN card_clearing cc
    ON cc.clearing_no = si.clearing_no
LEFT JOIN card_authorization ca
    ON ca.authorization_no = cc.authorization_no

ORDER BY b.id DESC, si.id;
```

这条 SQL 用于确认：

- 一个批次归集了哪些清算记录。
- 清算记录是否正确绑定 `settlement_batch_id`。
- 结算明细金额是否与清算金额一致。
- 清算记录是否关联到正确的授权记录。

### **6.3 批次汇总金额与明细汇总金额核对**

```
SELECT
    b.id AS batch_id,
    b.batch_no,
    b.currency,
    b.status,

    b.item_count AS batch_item_count,
    COUNT(si.id) AS actual_item_count,

    b.gross_amount,
    COALESCE(SUM(si.amount), 0) AS item_gross_amount,

    b.fee_amount + b.scheme_fee_amount AS batch_fee_amount,
    COALESCE(SUM(si.fee_amount), 0) AS item_fee_amount,

    b.net_amount,

    CASE
        WHEN b.item_count <> COUNT(si.id)
            THEN 'ITEM_COUNT_MISMATCH'
        WHEN b.gross_amount <> COALESCE(SUM(si.amount), 0)
            THEN 'GROSS_AMOUNT_MISMATCH'
        WHEN b.fee_amount + b.scheme_fee_amount
             <> COALESCE(SUM(si.fee_amount), 0)
            THEN 'FEE_AMOUNT_MISMATCH'
        ELSE 'NORMAL'
    END AS check_result

FROM card_settlement_batch b
LEFT JOIN card_settlement_item si
    ON si.batch_id = b.id

GROUP BY
    b.id,
    b.batch_no,
    b.currency,
    b.status,
    b.item_count,
    b.gross_amount,
    b.fee_amount,
    b.scheme_fee_amount,
    b.net_amount

ORDER BY b.id DESC;
```

注意：`card_settlement_item.net_amount` 在当前代码中是 `amount + item_fee`，而批次的 `net_amount` 还会扣减 Interchange。因此，**不能直接用明细&#x20;**`net_amount`**&#x20;求和与批次&#x20;**`net_amount`**&#x20;比较**。应分别核对本金、平台承担的费用和交换费。

### **6.4 卡结算指令 → Treasury 资金账户**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.legal_entity_id,
    b.currency AS batch_currency,
    b.net_amount AS batch_net_amount,
    b.status AS batch_status,

    i.id AS instruction_id,
    i.instruction_no,
    i.amount AS instruction_amount,
    i.currency AS instruction_currency,
    i.status AS instruction_status,
    i.external_ref,
    i.executed_at,

    ta.id AS treasury_account_id,
    ta.account_no AS treasury_account_no,
    ta.account_name AS treasury_account_name,
    ta.account_type,
    ta.institution_code,
    ta.external_account_ref,
    ta.status AS treasury_account_status,

    tab.book_balance,
    tab.available_balance,
    tab.restricted_balance,
    tab.pending_in_balance,
    tab.pending_out_balance,
    tab.version AS treasury_balance_version

FROM card_settlement_batch b
LEFT JOIN card_settlement_instruction i
    ON i.batch_id = b.id
LEFT JOIN treasury_account ta
    ON ta.id = i.treasury_account_id
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = i.currency

ORDER BY b.id DESC, i.id DESC;
```

这里需要特别注意：

- `card_settlement_instruction.treasury_account_id` 是可空字段。
- 只有指令关联了 Treasury 账户，当前 `complete()` 才会更新 `treasury_account_balance`。
- `card_settlement_instruction.amount` 应与批次 `net_amount` 对应。
- Treasury 余额是资金账户余额视图，不是银行外部流水的替代品。

### **6.5 Treasury 余额核对**

查询卡结算相关 Treasury 账户的当前余额：

```
SELECT
    ta.id AS treasury_account_id,
    ta.account_no,
    ta.account_name,
    ta.account_type,
    ta.legal_entity_id,
    le.entity_code,
    ta.institution_code,
    ta.currency,
    ta.status,

    tab.book_balance,
    tab.available_balance,
    tab.restricted_balance,
    tab.pending_in_balance,
    tab.pending_out_balance,
    tab.version,
    tab.updated_at

FROM treasury_account ta
JOIN legal_entity le
    ON le.id = ta.legal_entity_id
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency

WHERE ta.account_type = 'CARD_SETTLEMENT'

ORDER BY ta.id;
```

再核对已结算批次对应的 Treasury 出款总额：

```
SELECT
    ta.id AS treasury_account_id,
    ta.account_no,
    ta.currency,

    COUNT(DISTINCT b.id) AS settled_batch_count,

    SUM(i.amount) AS instruction_total_amount,

    SUM(
        CASE
            WHEN i.status = 'CONFIRMED'
                THEN i.amount
            ELSE 0
        END
    ) AS confirmed_instruction_amount,

    SUM(
        CASE
            WHEN b.status = 'SETTLED'
                THEN b.net_amount
            ELSE 0
        END
    ) AS settled_batch_net_amount

FROM card_settlement_instruction i
JOIN card_settlement_batch b
    ON b.id = i.batch_id
LEFT JOIN treasury_account ta
    ON ta.id = i.treasury_account_id

GROUP BY
    ta.id,
    ta.account_no,
    ta.currency

ORDER BY ta.id;
```

这组查询用于检查结算指令和批次金额的一致性。它是当前余额与累计业务记录的核对，不等于 Treasury 历史流水重建，因为 CherryFi 当前这套结构没有在此处提供专门的 Treasury 余额变动明细表。

### **6.6 卡结算 → Ledger 交易和分录**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.currency,
    b.gross_amount,
    b.fee_amount,
    b.scheme_fee_amount,
    b.interchange_amount,
    b.net_amount,
    b.status AS batch_status,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.transaction_status,
    lt.business_event_type,
    lt.idempotency_key,
    lt.posted_at,

    le.line_no,
    le.entry_type,
    le.amount,
    le.currency AS entry_currency,
    le.description,

    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    la.account_no AS ledger_account_no,
    la.owner_type,
    la.owner_id

FROM card_settlement_batch b

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CARD_SETTLEMENT'
   AND lt.business_no = b.batch_no

LEFT JOIN ledger_entry le
    ON le.transaction_id = lt.id

LEFT JOIN ledger_subject ls
    ON ls.id = le.subject_id

LEFT JOIN ledger_account la
    ON la.id = le.ledger_account_id

ORDER BY b.id DESC, le.line_no;
```

按当前 `CardSettlementService.complete()`，结算完成时的核心分录是：

| 借贷 | 科目            | 金额                   |
| -- | ------------- | -------------------- |
| 借  | 2004 卡组织待结算负债 | 清算本金 + 处理商费用 + 卡组织费用 |
| 贷  | 1102 卡组织应收款   | 交换费应收                |
| 贷  | 1001 银行存款     | 实际支付净额               |

也就是：

\\[ \text{借方金额} = \text{贷方金额} = \text{本金}+\text{处理商费用}+\text{卡组织费用} \\]

### **6.7 卡结算 → 外部银行流水**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.currency AS batch_currency,
    b.net_amount,
    b.status AS batch_status,

    i.instruction_no,
    i.external_ref,
    i.amount AS instruction_amount,
    i.status AS instruction_status,
    i.executed_at,

    et.id AS external_transaction_id,
    et.institution_code,
    et.external_transaction_id AS bank_transaction_no,
    et.transaction_type,
    et.direction,
    et.currency AS external_currency,
    et.amount AS external_amount,
    et.fee_amount AS external_fee_amount,
    et.payment_reference,
    et.transaction_time,
    et.reconcile_status,

    CASE
        WHEN et.id IS NULL THEN 'MISSING_EXTERNAL_TRANSACTION'
        WHEN et.currency <> b.currency THEN 'CURRENCY_MISMATCH'
        WHEN et.amount <> b.net_amount THEN 'AMOUNT_MISMATCH'
        WHEN et.direction <> 'DEBIT' THEN 'DIRECTION_MISMATCH'
        ELSE 'NORMAL'
    END AS check_result

FROM card_settlement_batch b
LEFT JOIN card_settlement_instruction i
    ON i.batch_id = b.id
LEFT JOIN external_transaction et
    ON et.payment_reference = b.batch_no
   AND et.external_transaction_id = i.external_ref
   AND et.transaction_type = 'CARD_SETTLEMENT'

ORDER BY b.id DESC;
```

这里的关联路径是：

`card_settlement_batch.batch_no`

→ `card_settlement_instruction.batch_no`

→ `card_settlement_instruction.external_ref`

→ `external_transaction.external_transaction_id`

同时，外部流水通过 `payment_reference = batch_no` 关联批次。

### **6.8 批次、指令、Treasury、银行流水综合异常检查**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.currency,
    b.status AS batch_status,
    b.net_amount,

    i.instruction_no,
    i.amount AS instruction_amount,
    i.status AS instruction_status,
    i.external_ref,

    ta.account_no AS treasury_account_no,
    tab.available_balance AS treasury_available_balance,

    et.external_transaction_id,
    et.amount AS external_amount,
    et.direction AS external_direction,
    et.reconcile_status,

    CASE
        WHEN i.id IS NULL
            THEN 'MISSING_SETTLEMENT_INSTRUCTION'

        WHEN i.amount <> b.net_amount
            THEN 'INSTRUCTION_AMOUNT_MISMATCH'

        WHEN b.status = 'SETTLED'
             AND i.status <> 'CONFIRMED'
            THEN 'BATCH_SETTLED_BUT_INSTRUCTION_NOT_CONFIRMED'

        WHEN b.status = 'SETTLED'
             AND et.id IS NULL
            THEN 'BATCH_SETTLED_BUT_EXTERNAL_FLOW_MISSING'

        WHEN et.id IS NOT NULL
             AND et.amount <> b.net_amount
            THEN 'EXTERNAL_AMOUNT_MISMATCH'

        WHEN et.id IS NOT NULL
             AND et.direction <> 'DEBIT'
            THEN 'EXTERNAL_DIRECTION_MISMATCH'

        WHEN et.id IS NOT NULL
             AND et.currency <> b.currency
            THEN 'EXTERNAL_CURRENCY_MISMATCH'

        ELSE 'NORMAL'
    END AS check_result

FROM card_settlement_batch b

LEFT JOIN card_settlement_instruction i
    ON i.batch_id = b.id

LEFT JOIN treasury_account ta
    ON ta.id = i.treasury_account_id

LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = i.currency

LEFT JOIN external_transaction et
    ON et.payment_reference = b.batch_no
   AND et.external_transaction_id = i.external_ref
   AND et.transaction_type = 'CARD_SETTLEMENT'

ORDER BY b.id DESC;
```

### **6.9 未归集清算记录**

这条 SQL 可以发现已经清算、但还没有被任何结算批次归集的记录。

```
SELECT
    cc.id,
    cc.clearing_no,
    cc.authorization_no,
    cc.processor_code,
    cc.account_id,
    cc.card_account_id,
    cc.currency,
    cc.amount,
    cc.fee_amount,
    cc.status,
    cc.clearing_time,
    cc.settlement_batch_id

FROM card_clearing cc

WHERE cc.status = 'POSTED'
  AND cc.settlement_batch_id IS NULL

ORDER BY cc.id DESC;
```

**结算组的一个重要源码事实：** 当前 `CardSettlementService` 生成结算批次时，会归集指定处理商、币种和法律实体下所有 `settlement_batch_id IS NULL` 的清算记录；代码中没有额外按 `settlement_date` 或清算状态过滤。因此，分析生产数据时要特别关注批次维度是否符合预期。

另外，当前 `complete()` 是平台模拟确认结算完成的实现：它会记账、更新 Treasury 余额、更新指令并插入一条外部流水记录。这不等同于已经通过真实银行 API 完成付款，也不等同于已经从银行对账单独立核验付款。

## **七、第七组：卡拒付 / 争议 → 用户资金 → Ledger**

CherryFi 当前有两套不同的拒付相关表：

- `card_chargeback`：V5 早期卡拒付案件表。
- `card_dispute`：V12 新增的拒付 / 争议表，`CardSettlementService` 实际使用的是它。

两张表不能直接当成同一张表，也不能简单合并查询。

### **7.1 新版争议记录**

```
SELECT
    d.id,
    d.dispute_no,
    d.processor_dispute_id,
    d.authorization_no,
    d.clearing_no,
    d.account_id,
    d.type,
    d.amount,
    d.currency,
    d.reason,
    d.status,
    d.idempotency_key,
    d.resolved_at,
    d.created_at,

    ca.card_id,
    ca.card_account_id,
    ca.authorized_amount,
    ca.captured_amount,
    ca.refunded_amount,
    ca.authorization_status,

    cc.amount AS clearing_amount,
    cc.settlement_batch_id

FROM card_dispute d

LEFT JOIN card_authorization ca
    ON ca.authorization_no = d.authorization_no

LEFT JOIN card_clearing cc
    ON cc.clearing_no = d.clearing_no

ORDER BY d.id DESC;
```

### **7.2 早期拒付表**

```
SELECT
    cb.id,
    cb.chargeback_no,
    cb.authorization_no,
    cb.card_id,
    cb.account_id,
    cb.currency,
    cb.amount,
    cb.reason_code,
    cb.status,
    cb.processor_case_id,
    cb.created_at,
    cb.updated_at,

    ca.captured_amount,
    ca.refunded_amount,
    ca.authorization_status

FROM card_chargeback cb

LEFT JOIN card_authorization ca
    ON ca.authorization_no = cb.authorization_no

ORDER BY cb.id DESC;
```

### **7.3 争议结案 → Funds Operation → Ledger**

```
SELECT
    d.dispute_no,
    d.authorization_no,
    d.account_id,
    d.amount AS dispute_amount,
    d.currency,
    d.status AS dispute_status,
    d.resolved_at,

    fo.operation_no,
    fo.operation_type,
    fo.amount AS funds_amount,
    fo.status AS funds_status,
    fo.idempotency_key,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_event_type,
    lt.transaction_status,

    le.line_no,
    le.entry_type,
    le.amount AS ledger_amount,

    ls.subject_code,
    ls.subject_name

FROM card_dispute d

LEFT JOIN funds_operation fo
    ON fo.business_type = 'CARD_DISPUTE'
   AND fo.business_no = d.dispute_no
   AND fo.account_id = d.account_id

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CARD_DISPUTE'
   AND lt.business_no = d.dispute_no

LEFT JOIN ledger_entry le
    ON le.transaction_id = lt.id

LEFT JOIN ledger_subject ls
    ON ls.id = le.subject_id

ORDER BY d.id DESC, le.line_no;
```

**源码行为需要特别注意：**

当前 `resolveDispute()`：

- `WON`：仅关闭争议，不产生资金操作。
- `LOST`：调用 `FundsService.debit()`，从用户可用余额扣款，Ledger 借记 `2001`，贷记 `1001`。

这意味着当前实现没有独立的拒付应收科目或拒付损失科目，也没有在创建争议时冻结追偿资金。

因此，不能把 `card_dispute` 的 `OPEN` 状态理解为已经发生资金扣款。

## **八、第八组：卡业务 → 卡结算 → 外部流水 → Reconciliation**

### **8.1 卡结算相关对账任务**

```
SELECT
    rt.id AS reconciliation_task_id,
    rt.task_no,
    rt.task_type,
    rt.legal_entity_id,
    le.entity_code,
    rt.currency,
    rt.business_date,
    rt.source_system,
    rt.target_system,
    rt.status,
    rt.total_count,
    rt.matched_count,
    rt.unmatched_count,
    rt.difference_count,
    rt.started_at,
    rt.finished_at,
    rt.created_at

FROM reconciliation_task rt

LEFT JOIN legal_entity le
    ON le.id = rt.legal_entity_id

WHERE rt.task_type IN (
    'BUSINESS_LEDGER',
    'TX_ENTRY',
    'BANK',
    'PROCESSOR',
    'ALL'
)

ORDER BY rt.id DESC;
```

### **8.2 对账任务 → 匹配记录**

```
SELECT
    rt.task_no,
    rt.task_type,
    rt.business_date,
    rt.status AS task_status,

    rm.id AS reconciliation_match_id,
    rm.source_record_id,
    rm.target_record_id,
    rm.match_rule,
    rm.match_score,
    rm.match_status,
    rm.matched_at

FROM reconciliation_task rt

JOIN reconciliation_match rm
    ON rm.task_id = rt.id

WHERE rt.task_type IN (
    'BANK',
    'PROCESSOR',
    'BUSINESS_LEDGER',
    'ALL'
)

ORDER BY rt.id DESC, rm.id DESC;
```

`source_record_id` 和 `target_record_id` 是字符串形式的通用记录 ID。这里不能假定它们一定存储批次号，也不能直接把它们当作数据库外键，需要结合具体 `match_rule` 解释。

### **8.3 卡结算相关差异记录**

```
SELECT
    rd.id,
    rd.difference_no,
    rd.task_id,
    rt.task_no,
    rt.task_type,

    rd.difference_type,
    rd.severity,
    rd.business_no,

    rd.ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.transaction_status,

    rd.external_transaction_id,
    et.external_transaction_id AS bank_transaction_no,
    et.institution_code,
    et.transaction_type,
    et.direction,

    rd.currency,
    rd.expected_amount,
    rd.actual_amount,
    rd.difference_amount,

    rd.status AS difference_status,
    rd.reason,
    rd.resolution_action,
    rd.created_at,
    rd.resolved_at

FROM reconciliation_difference rd

LEFT JOIN reconciliation_task rt
    ON rt.id = rd.task_id

LEFT JOIN ledger_transaction lt
    ON lt.id = rd.ledger_transaction_id

LEFT JOIN external_transaction et
    ON et.id = rd.external_transaction_id

WHERE
    rd.business_no IN (
        SELECT b.batch_no
        FROM card_settlement_batch b
    )
    OR lt.business_type IN (
        'CARD_SETTLEMENT',
        'CARD_CLEARING',
        'CARD_REFUND',
        'CARD_DISPUTE'
    )
    OR et.transaction_type = 'CARD_SETTLEMENT'

ORDER BY rd.id DESC;
```

### **8.4 卡结算外部流水未匹配检查**

```
SELECT
    et.id,
    et.institution_code,
    et.external_transaction_id,
    et.external_account_ref,
    et.transaction_type,
    et.direction,
    et.currency,
    et.amount,
    et.fee_amount,
    et.payment_reference,
    et.transaction_time,
    et.reconcile_status

FROM external_transaction et

WHERE et.transaction_type = 'CARD_SETTLEMENT'
  AND et.reconcile_status IN (
      'PENDING',
      'UNMATCHED',
      'DIFFERENCE'
  )

ORDER BY et.id DESC;
```

### **8.5 卡结算 Ledger 已入账，但没有结算批次**

```
SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_no AS batch_no,
    lt.legal_entity,
    lt.currency,
    lt.transaction_status,
    lt.posted_at

FROM ledger_transaction lt

LEFT JOIN card_settlement_batch b
    ON b.batch_no = lt.business_no

WHERE lt.business_type = 'CARD_SETTLEMENT'
  AND b.id IS NULL

ORDER BY lt.id DESC;
```

### **8.6 卡结算批次已经完成，但缺少 Ledger 交易**

```
SELECT
    b.id,
    b.batch_no,
    b.processor_code,
    b.currency,
    b.net_amount,
    b.status,
    b.settled_at,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.transaction_status

FROM card_settlement_batch b

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CARD_SETTLEMENT'
   AND lt.business_no = b.batch_no

WHERE b.status = 'SETTLED'
  AND lt.id IS NULL

ORDER BY b.id DESC;
```

### **8.7 卡结算批次已经完成，但没有对应外部流水**

```
SELECT
    b.batch_no,
    b.processor_code,
    b.currency,
    b.net_amount,
    b.status,
    b.settled_at,

    i.instruction_no,
    i.external_ref,
    i.status AS instruction_status,

    et.id AS external_transaction_id,
    et.amount AS external_amount,
    et.reconcile_status

FROM card_settlement_batch b

LEFT JOIN card_settlement_instruction i
    ON i.batch_id = b.id

LEFT JOIN external_transaction et
    ON et.payment_reference = b.batch_no
   AND et.external_transaction_id = i.external_ref
   AND et.transaction_type = 'CARD_SETTLEMENT'

WHERE b.status = 'SETTLED'
  AND et.id IS NULL

ORDER BY b.id DESC;
```

## **九、八组 SQL 对应的业务链路总结**

## **Card Issuing 全生命周期**

**1. 开卡**

`card_product → card_account → card`

只建立卡与资金账户关系，不发生资金记账

**2. 授权**

`card_authorization → funds_operation → account_hold`

借 2001 / 贷 2003，冻结用户资金

**3. 清算**

`card_clearing → card_clearing_fee → ledger_entry`

消耗冻结资金，形成卡组织待结算应付及相关费用

**4. 卡结算**

`card_settlement_batch → card_settlement_item → card_settlement_instruction`

汇总清算、计算净额、生成出款指令

**5. 实际资金交割**

`Treasury → Ledger → external_transaction`

借 2004，贷 1102、贷 1001；更新 Treasury 余额

**6. 退款 / 拒付 / 对账**

`card_refund / card_dispute → Funds / Ledger → Reconciliation`

资金返还、拒付追偿、账务及外部流水核对

## **十、源码核对后发现的几个值得重点关注的问题**

以下是当前实现的行为及其生产风险，不是 SQL 本身的问题。

| 关注点      | 当前 CherryFi 实现                                   | 需要关注的风险                        |
| -------- | ------------------------------------------------ | ------------------------------ |
| 开卡       | 不产生资金操作和 Ledger 分录                               | 如果真实发卡商收取开卡费，需要另建收费流程          |
| 清算归集     | 选择所有未归集清算                                        | 需要确认清算状态和结算日期过滤条件              |
| 结算批次     | 按处理商、法律实体、币种归集                                   | `settlement_date` 没有参与当前清算记录筛选 |
| 结算明细     | `net_amount = amount + item_fee`                 | 不包含 Interchange，不能直接代表最终批次净额   |
| Treasury | 仅当指令绑定 Treasury 账户时才更新余额                         | 为空时仍可完成当前模拟结算，可能造成账务与资金账户脱节    |
| 银行流水     | `complete()` 中直接插入外部流水                           | 不能把模拟生成的流水当成独立银行对账证据           |
| 结算状态     | `complete()` 允许从 CREATED 或 INSTRUCTED 进入 SETTLED | 状态推进没有真实银行回执校验                 |
| 拒付       | LOST 时直接扣用户余额                                    | 没有单独处理争议期间冻结、追偿失败和拒付损失         |

**尤其需要留意两个问题：**

1\. 当前 `complete()` 的顺序是先将批次更新为 `SETTLED`，然后再做 Ledger、Treasury 和指令处理。虽然在同一事务正常回滚时可以保持数据库一致性，但如果将来引入异步银行出款，不能仅凭批次状态推进来认定外部付款成功。

2\. `external_transaction.reconcile_status` 在模拟结算时直接被设置为 `MATCHED`。真实生产环境应当由银行对账单导入和独立匹配流程更新，不能在生成出款指令时就预先标记为已匹配。

**最终建议：** 研究卡结算时，优先用第六组的 6.1～6.9，把批次金额、明细归集、结算指令、Treasury 余额、Ledger 分录和银行流水逐层核对；再用第八组检查异常。这样能区分“业务清算完成”“账务结算完成”和“银行资金实际到账 / 出账已核实”这三个不同层次。