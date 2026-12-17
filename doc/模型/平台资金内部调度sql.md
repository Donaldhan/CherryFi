
已按八组方案执行。SQL 会严格区分 **CherryFi 当前真实支持的资金链路**和**生产环境建议的内部调拨模型**：尤其不会把 `settlement_order` 直接当作 Treasury 内部调拨单，也不会虚构 `treasury_transfer_order`、在途余额字段或不存在的 Ledger 科目。

本次脚本定位为只读排查与对账，兼容 MySQL 5.7.44；对源码尚未实现的环节，会明确标注“无法从现有表完整还原”，而不是用推测字段拼接出看似完整的 SQL。

## **先明确源码核实结果**

这次核对到几个会直接影响 SQL 关联方式的事实：

1. `treasury_account` 和 `treasury_account_balance` 保存平台资金账户及余额视图；余额字段确实包含账面、可用、受限、在途入金和在途出金。
2. `settlement_order.settlement_type` 的定义包含 `INTERNAL_TRANSFER`，并且有 `source_account_id`、`target_account_id`。因此，**项目的数据模型预留了内部调拨类型**，但仅凭 DDL 不能证明当前已经有完整的内部调拨服务流程。
3. `external_transaction` 没有 `treasury_account_id` 或 `settlement_order_id` 外键，实际只能通过机构、外部账户引用、平台支付参考号等字段匹配。
4. `ledger_account` 没有 `treasury_account_id` 外键。平台 Ledger 账户按法律实体、科目、币种、网络维度建立，不是逐个 Treasury 账户直接关联。
5. `BusinessType` 包含 `INTERNAL_TRANSFER`，但用户资金转账也使用这个业务类型。因此查询平台调拨时，必须进一步限定平台 Ledger 账户，不能只按业务类型筛选。

这意味着：SQL 可以查出 Treasury 账户、调拨类型结算单、平台 Ledger 分录和外部流水之间的候选关系；但不能凭现有字段保证每一笔资金都能建立唯一、无歧义的逐账户关联。

## **八组 MySQL 5.7.44 只读 SQL**

以下脚本按组执行即可。建议先执行第一、二组，确认当前数据中是否实际存在 `INTERNAL_TRANSFER` 结算单，再执行后续关联查询。

### **第一组：平台 Treasury 账户体系**

**目的：** 查询平台资金账户、法律实体、资产信息及当前余额。

```
/* ============================================================
   第一组：Treasury 账户体系
   ============================================================ */

/* 1.1 平台全部 Treasury 账户及当前余额 */
SELECT
    ta.id AS treasury_account_id,
    ta.account_no,
    ta.account_name,
    ta.account_type,
    ta.institution_code,
    ta.external_account_ref,
    ta.legal_entity_id,
    le.entity_code,
    le.entity_name,
    ta.currency,
    ta.network_id,
    ta.asset_id,
    am.asset_code,
    am.asset_name,
    am.asset_type,
    am.network AS asset_network,
    ta.custody_provider,
    ta.jurisdiction,
    ta.restricted_flag,
    ta.status AS account_status,

    COALESCE(tab.book_balance, 0) AS book_balance,
    COALESCE(tab.available_balance, 0) AS available_balance,
    COALESCE(tab.restricted_balance, 0) AS restricted_balance,
    COALESCE(tab.pending_in_balance, 0) AS pending_in_balance,
    COALESCE(tab.pending_out_balance, 0) AS pending_out_balance,
    COALESCE(tab.version, 0) AS balance_version,
    tab.updated_at AS balance_updated_at

FROM treasury_account ta
JOIN legal_entity le
    ON le.id = ta.legal_entity_id
LEFT JOIN asset_master am
    ON am.id = ta.asset_id
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency
ORDER BY
    le.entity_code,
    ta.currency,
    ta.account_type,
    ta.id;


/* 1.2 按法律实体、币种、账户类型汇总 Treasury 余额 */
SELECT
    le.entity_code,
    le.entity_name,
    ta.currency,
    ta.account_type,
    COUNT(*) AS account_count,

    SUM(COALESCE(tab.book_balance, 0)) AS total_book_balance,
    SUM(COALESCE(tab.available_balance, 0)) AS total_available_balance,
    SUM(COALESCE(tab.restricted_balance, 0)) AS total_restricted_balance,
    SUM(COALESCE(tab.pending_in_balance, 0)) AS total_pending_in_balance,
    SUM(COALESCE(tab.pending_out_balance, 0)) AS total_pending_out_balance

FROM treasury_account ta
JOIN legal_entity le
    ON le.id = ta.legal_entity_id
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency
GROUP BY
    le.entity_code,
    le.entity_name,
    ta.currency,
    ta.account_type
ORDER BY
    le.entity_code,
    ta.currency,
    ta.account_type;


/* 1.3 Treasury 账户缺失余额记录 */
SELECT
    ta.id AS treasury_account_id,
    ta.account_no,
    ta.account_name,
    ta.currency,
    ta.account_type
FROM treasury_account ta
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency
WHERE tab.id IS NULL
ORDER BY ta.id;
```

**解读：**

- `treasury_account` 是平台资金账户主数据。
- `treasury_account_balance` 是资金账户的余额视图，不是银行或链上权威余额。
- `pending_in_balance`、`pending_out_balance` 是余额字段，并不代表一定存在对应的调拨单或在途事件明细。
- `asset_id` 关联 `asset_master`，法币和数字资产需要区分币种及网络。

### **第二组：平台内部资金调度业务单据**

**目的：** 查明项目是否实际存在内部调拨单，并区分其他结算类型。

```
/* ============================================================
   第二组：Treasury 内部资金调度业务单据
   ============================================================ */

/* 2.1 按结算类型统计 */
SELECT
    settlement_type,
    status,
    COUNT(*) AS order_count,
    SUM(amount) AS total_amount,
    SUM(fee_amount) AS total_fee_amount,
    MIN(created_at) AS first_created_at,
    MAX(created_at) AS last_created_at
FROM settlement_order
GROUP BY
    settlement_type,
    status
ORDER BY
    settlement_type,
    status;


/* 2.2 查询所有 INTERNAL_TRANSFER 类型单据 */
SELECT
    so.id,
    so.settlement_no,
    so.settlement_type,
    so.legal_entity_id,
    le.entity_code,
    le.entity_name,

    so.source_account_id,
    src.account_no AS source_account_no,
    src.account_name AS source_account_name,
    src.account_type AS source_account_type,
    src.institution_code AS source_institution,
    src.external_account_ref AS source_external_account_ref,

    so.target_account_id,
    dst.account_no AS target_account_no,
    dst.account_name AS target_account_name,
    dst.account_type AS target_account_type,
    dst.institution_code AS target_institution,
    dst.external_account_ref AS target_external_account_ref,

    so.external_reference,
    so.currency,
    so.amount,
    so.fee_amount,
    so.status,
    so.idempotency_key,
    so.submitted_at,
    so.completed_at,
    so.created_at,
    so.updated_at

FROM settlement_order so
LEFT JOIN legal_entity le
    ON le.id = so.legal_entity_id
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY
    so.created_at DESC,
    so.id DESC;


/* 2.3 查询所有结算单，区分对外结算与内部调拨 */
SELECT
    so.settlement_no,
    so.settlement_type,
    so.status,
    le.entity_code,
    src.account_no AS source_account_no,
    dst.account_no AS target_account_no,
    so.currency,
    so.amount,
    so.fee_amount,
    so.external_reference,
    so.created_at,
    so.submitted_at,
    so.completed_at
FROM settlement_order so
LEFT JOIN legal_entity le
    ON le.id = so.legal_entity_id
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
ORDER BY
    so.created_at DESC,
    so.id DESC;
```

**解读：**

`settlement_order` 的类型定义中包含：

- `BANK_TRANSFER`
- `CARD_SETTLEMENT`
- `LP_SETTLEMENT`
- `INTERNAL_TRANSFER`

但不能将这些类型混为一谈。

特别是：

- `BANK_TRANSFER` 可能是对外银行资金交割。
- `CARD_SETTLEMENT` 是卡组织结算。
- `LP_SETTLEMENT` 是流动性提供商结算。
- `INTERNAL_TRANSFER` 才是本次关注的平台内部资金调拨类型。

第二条 SQL 如果没有结果，只能说明当前数据库没有该类型的单据，不能说明表结构不支持它。

### **第三组：资金调拨与 Treasury 余额变化**

**目的：** 查看调拨单对应的调出、调入账户及当前余额，识别账户余额不足、在途状态异常等问题。

```
/* ============================================================
   第三组：资金调拨与 Treasury 余额变化
   ============================================================ */

/* 3.1 内部调拨单与调出、调入账户当前余额 */
SELECT
    so.settlement_no,
    so.status AS settlement_status,
    so.currency,
    so.amount,
    so.fee_amount,

    src.id AS source_account_id,
    src.account_no AS source_account_no,
    src.account_type AS source_account_type,
    COALESCE(srcb.book_balance, 0) AS source_book_balance,
    COALESCE(srcb.available_balance, 0) AS source_available_balance,
    COALESCE(srcb.pending_out_balance, 0) AS source_pending_out_balance,

    dst.id AS target_account_id,
    dst.account_no AS target_account_no,
    dst.account_type AS target_account_type,
    COALESCE(dstb.book_balance, 0) AS target_book_balance,
    COALESCE(dstb.available_balance, 0) AS target_available_balance,
    COALESCE(dstb.pending_in_balance, 0) AS target_pending_in_balance,

    so.created_at,
    so.submitted_at,
    so.completed_at

FROM settlement_order so
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account_balance srcb
    ON srcb.treasury_account_id = src.id
   AND srcb.currency = so.currency
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
LEFT JOIN treasury_account_balance dstb
    ON dstb.treasury_account_id = dst.id
   AND dstb.currency = so.currency
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY so.created_at DESC;


/* 3.2 当前处于处理中的内部调拨单 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,
    so.fee_amount,
    src.account_no AS source_account_no,
    dst.account_no AS target_account_no,
    COALESCE(srcb.pending_out_balance, 0) AS source_pending_out,
    COALESCE(dstb.pending_in_balance, 0) AS target_pending_in,
    so.submitted_at,
    so.created_at
FROM settlement_order so
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account_balance srcb
    ON srcb.treasury_account_id = src.id
   AND srcb.currency = so.currency
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
LEFT JOIN treasury_account_balance dstb
    ON dstb.treasury_account_id = dst.id
   AND dstb.currency = so.currency
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status IN ('CREATED', 'SUBMITTED', 'PROCESSING')
ORDER BY so.created_at;


/* 3.3 已完成但调入账户没有相应余额记录 */
SELECT
    so.settlement_no,
    so.currency,
    so.amount,
    so.status,
    dst.account_no AS target_account_no,
    dstb.id AS target_balance_id
FROM settlement_order so
JOIN treasury_account dst
    ON dst.id = so.target_account_id
LEFT JOIN treasury_account_balance dstb
    ON dstb.treasury_account_id = dst.id
   AND dstb.currency = so.currency
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status = 'SETTLED'
  AND dstb.id IS NULL;


/* 3.4 Treasury 当前余额中的在途资金 */
SELECT
    ta.account_no,
    ta.account_name,
    ta.account_type,
    le.entity_code,
    ta.currency,
    tab.book_balance,
    tab.available_balance,
    tab.restricted_balance,
    tab.pending_in_balance,
    tab.pending_out_balance,
    tab.updated_at
FROM treasury_account ta
JOIN legal_entity le
    ON le.id = ta.legal_entity_id
JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency
WHERE tab.pending_in_balance <> 0
   OR tab.pending_out_balance <> 0
   OR tab.restricted_balance <> 0
ORDER BY
    le.entity_code,
    ta.currency,
    ta.account_no;
```

**重要限制：**

`treasury_account_balance` 只有当前余额，没有余额变动流水表。因此，不能通过它单独还原调拨前后的历史余额。

上述查询只能核对：

- 调拨单记录的金额。
- 当前调出账户余额。
- 当前调入账户余额。
- 当前在途余额。

若需要准确还原每一笔调拨前后的余额，需要生产环境增加 Treasury Balance Transaction / Movement 明细流水。

### **第四组：资金调度与 Ledger 账本分录**

**目的：** 根据 `settlement_no` 和 `INTERNAL_TRANSFER` 业务类型，查询候选 Ledger Transaction、Entry 和平台账户。

```
/* ============================================================
   第四组：资金调度与 Ledger 账本
   ============================================================ */

/* 4.1 内部调拨单关联 Ledger Transaction */
SELECT
    so.settlement_no,
    so.status AS settlement_status,
    so.currency,
    so.amount,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.transaction_status,
    lt.legal_entity,
    lt.created_at AS ledger_created_at,
    lt.posted_at

FROM settlement_order so
LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'INTERNAL_TRANSFER'
   AND lt.business_no = so.settlement_no
   AND lt.legal_entity = (
       SELECT le.entity_code
       FROM legal_entity le
       WHERE le.id = so.legal_entity_id
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY so.created_at DESC;


/* 4.2 查询内部调拨对应的 Ledger 明细分录 */
SELECT
    so.settlement_no,
    so.status AS settlement_status,
    so.amount AS settlement_amount,

    lt.transaction_no,
    lt.transaction_status,
    lt.business_event_type,

    le.line_no,
    le.entry_type,
    le.amount AS entry_amount,
    le.currency,
    le.network,
    le.description,

    la.account_no AS ledger_account_no,
    la.owner_type,
    la.owner_id,
    la.account_type AS ledger_account_type,
    la.legal_entity,

    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side

FROM settlement_order so
JOIN ledger_transaction lt
    ON lt.business_type = 'INTERNAL_TRANSFER'
   AND lt.business_no = so.settlement_no
JOIN ledger_entry le
    ON le.transaction_id = lt.id
JOIN ledger_account la
    ON la.id = le.ledger_account_id
JOIN ledger_subject ls
    ON ls.id = le.subject_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND la.owner_type = 'PLATFORM'
ORDER BY
    so.settlement_no,
    lt.transaction_no,
    le.line_no;


/* 4.3 检查内部调拨 Ledger 每笔交易是否借贷平衡 */
SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_no,
    lt.business_event_type,
    le.currency,
    le.network,

    SUM(
        CASE
            WHEN le.entry_type = 'DEBIT' THEN le.amount
            ELSE 0
        END
    ) AS debit_amount,

    SUM(
        CASE
            WHEN le.entry_type = 'CREDIT' THEN le.amount
            ELSE 0
        END
    ) AS credit_amount,

    SUM(
        CASE
            WHEN le.entry_type = 'DEBIT' THEN le.amount
            ELSE -le.amount
        END
    ) AS balance_difference

FROM ledger_transaction lt
JOIN ledger_entry le
    ON le.transaction_id = lt.id
JOIN ledger_account la
    ON la.id = le.ledger_account_id
WHERE lt.business_type = 'INTERNAL_TRANSFER'
  AND la.owner_type = 'PLATFORM'
GROUP BY
    lt.id,
    lt.transaction_no,
    lt.business_no,
    lt.business_event_type,
    le.currency,
    le.network
HAVING debit_amount <> credit_amount;


/* 4.4 查询平台 Treasury 相关资产科目的 Ledger 余额 */
SELECT
    la.legal_entity,
    la.account_no,
    la.owner_type,
    la.owner_id,
    la.currency,
    la.network,

    ls.subject_code,
    ls.subject_name,
    ls.normal_side,

    COALESCE(lab.debit_total, 0) AS debit_total,
    COALESCE(lab.credit_total, 0) AS credit_total,

    CASE
        WHEN ls.normal_side = 'DEBIT'
            THEN COALESCE(lab.debit_total, 0) - COALESCE(lab.credit_total, 0)
        ELSE COALESCE(lab.credit_total, 0) - COALESCE(lab.debit_total, 0)
    END AS ledger_balance

FROM ledger_account la
JOIN ledger_subject ls
    ON ls.id = la.subject_id
LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network
WHERE la.owner_type = 'PLATFORM'
  AND ls.subject_code IN ('1001', '1002', '1301')
ORDER BY
    la.legal_entity,
    la.currency,
    la.network,
    ls.subject_code;
```

**这里有一个关键的架构边界：**

CherryFi 的平台 Ledger 账户编号规则是：

```
LA-PLATFORM-{科目编码}-{法律实体}-{币种}-{网络}
```

因此，Ledger 的 1001、1002、1301 是平台资产科目维度的账户，并没有直接绑定某个 `treasury_account.id`。

例如，同一个法律实体有三个 USD 银行账户，Ledger 可能只存在一个对应的 1001 平台明细账户。不能将这个 Ledger 余额直接与其中一个银行账户的 Treasury 余额进行一对一比较。

### **第五组：资金调度与外部银行、托管及交易所流水**

**目的：** 利用 `institution_code`、`external_account_ref`、`payment_reference` 和 `external_reference` 关联外部流水。

由于 `external_transaction` 没有直接关联 Treasury 账户的外键，以下采用外部账户引用和平台参考号进行匹配。

```
/* ============================================================
   第五组：Treasury 调拨与外部流水
   ============================================================ */

/* 5.1 查询调拨单对应的调出账户外部 DEBIT 流水 */
SELECT
    so.settlement_no,
    so.external_reference,
    so.currency,
    so.amount AS order_amount,

    src.account_no AS source_account_no,
    src.institution_code,
    src.external_account_ref,

    et.id AS external_record_id,
    et.external_transaction_id,
    et.direction,
    et.currency AS external_currency,
    et.amount AS external_amount,
    et.fee_amount AS external_fee,
    et.payment_reference,
    et.counterparty_reference,
    et.transaction_time,
    et.reconcile_status

FROM settlement_order so
JOIN treasury_account src
    ON src.id = so.source_account_id
JOIN external_transaction et
    ON et.institution_code = src.institution_code
   AND et.external_account_ref = src.external_account_ref
   AND et.direction = 'DEBIT'
   AND et.currency = so.currency
   AND (
        et.payment_reference = so.settlement_no
        OR (
            so.external_reference IS NOT NULL
            AND et.payment_reference = so.external_reference
        )
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY
    so.settlement_no,
    et.transaction_time;


/* 5.2 查询调拨单对应的调入账户外部 CREDIT 流水 */
SELECT
    so.settlement_no,
    so.external_reference,
    so.currency,
    so.amount AS order_amount,

    dst.account_no AS target_account_no,
    dst.institution_code,
    dst.external_account_ref,

    et.id AS external_record_id,
    et.external_transaction_id,
    et.direction,
    et.currency AS external_currency,
    et.amount AS external_amount,
    et.fee_amount AS external_fee,
    et.payment_reference,
    et.counterparty_reference,
    et.transaction_time,
    et.reconcile_status

FROM settlement_order so
JOIN treasury_account dst
    ON dst.id = so.target_account_id
JOIN external_transaction et
    ON et.institution_code = dst.institution_code
   AND et.external_account_ref = dst.external_account_ref
   AND et.direction = 'CREDIT'
   AND et.currency = so.currency
   AND (
        et.payment_reference = so.settlement_no
        OR (
            so.external_reference IS NOT NULL
            AND et.payment_reference = so.external_reference
        )
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY
    so.settlement_no,
    et.transaction_time;


/* 5.3 已完成的调拨单缺少外部调出流水 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,
    src.account_no AS source_account_no,
    src.institution_code,
    src.external_account_ref
FROM settlement_order so
JOIN treasury_account src
    ON src.id = so.source_account_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status = 'SETTLED'
  AND NOT EXISTS (
      SELECT 1
      FROM external_transaction et
      WHERE et.institution_code = src.institution_code
        AND et.external_account_ref = src.external_account_ref
        AND et.direction = 'DEBIT'
        AND et.currency = so.currency
        AND (
            et.payment_reference = so.settlement_no
            OR (
                so.external_reference IS NOT NULL
                AND et.payment_reference = so.external_reference
            )
        )
  );


/* 5.4 已完成的调拨单缺少外部调入流水 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,
    dst.account_no AS target_account_no,
    dst.institution_code,
    dst.external_account_ref
FROM settlement_order so
JOIN treasury_account dst
    ON dst.id = so.target_account_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status = 'SETTLED'
  AND NOT EXISTS (
      SELECT 1
      FROM external_transaction et
      WHERE et.institution_code = dst.institution_code
        AND et.external_account_ref = dst.external_account_ref
        AND et.direction = 'CREDIT'
        AND et.currency = so.currency
        AND (
            et.payment_reference = so.settlement_no
            OR (
                so.external_reference IS NOT NULL
                AND et.payment_reference = so.external_reference
            )
        )
  );


/* 5.5 外部流水与调拨单金额不一致 */
SELECT
    so.settlement_no,
    so.currency,
    so.amount AS expected_amount,

    et.external_transaction_id,
    et.direction,
    et.amount AS actual_amount,
    et.fee_amount,

    et.amount - so.amount AS amount_difference,

    CASE
        WHEN et.direction = 'DEBIT' THEN 'SOURCE_DEBIT'
        WHEN et.direction = 'CREDIT' THEN 'TARGET_CREDIT'
    END AS flow_role

FROM settlement_order so
JOIN treasury_account ta
    ON ta.id = so.source_account_id
    OR ta.id = so.target_account_id
JOIN external_transaction et
    ON et.institution_code = ta.institution_code
   AND et.external_account_ref = ta.external_account_ref
   AND et.currency = so.currency
   AND (
        et.payment_reference = so.settlement_no
        OR (
            so.external_reference IS NOT NULL
            AND et.payment_reference = so.external_reference
        )
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND et.amount <> so.amount
ORDER BY so.settlement_no;
```

注意：第五组的金额核查是基础金额比较。实际生产场景中，如果外部流水把手续费单独列示，或者调出和调入金额不同，应结合 `fee_amount`、汇率和实际到账金额计算，不能简单要求所有流水都等于调拨单金额。

### **第六组：资金调度与 Treasury 结算指令**

**目的：** 查看结算指令生命周期，识别内部调拨和其他结算类型的边界。

```
/* ============================================================
   第六组：Treasury 结算指令
   ============================================================ */

/* 6.1 结算指令生命周期 */
SELECT
    so.id,
    so.settlement_no,
    so.settlement_type,
    so.status,

    le.entity_code,

    src.account_no AS source_account_no,
    src.account_type AS source_account_type,
    src.institution_code AS source_institution,

    dst.account_no AS target_account_no,
    dst.account_type AS target_account_type,
    dst.institution_code AS target_institution,

    so.external_reference,
    so.currency,
    so.amount,
    so.fee_amount,
    so.idempotency_key,

    so.created_at,
    so.submitted_at,
    so.completed_at,
    so.updated_at

FROM settlement_order so
LEFT JOIN legal_entity le
    ON le.id = so.legal_entity_id
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
ORDER BY
    so.created_at DESC;


/* 6.2 内部调拨与非内部结算类型对比 */
SELECT
    so.settlement_type,
    so.status,
    COUNT(*) AS order_count,
    SUM(so.amount) AS total_amount,
    SUM(so.fee_amount) AS total_fee
FROM settlement_order so
GROUP BY
    so.settlement_type,
    so.status
ORDER BY
    so.settlement_type,
    so.status;


/* 6.3 结算指令与外部流水关联 */
SELECT
    so.settlement_no,
    so.settlement_type,
    so.status AS settlement_status,
    so.currency,
    so.amount AS settlement_amount,
    so.external_reference,

    et.external_transaction_id,
    et.direction,
    et.amount AS external_amount,
    et.fee_amount AS external_fee,
    et.reconcile_status,
    et.transaction_time

FROM settlement_order so
LEFT JOIN external_transaction et
    ON et.payment_reference = so.settlement_no
    OR (
        so.external_reference IS NOT NULL
        AND et.payment_reference = so.external_reference
    )
ORDER BY
    so.settlement_no,
    et.transaction_time;


/* 6.4 内部调拨单的 Treasury 当前余额状态 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,

    src.account_no AS source_account_no,
    srcb.book_balance AS source_book_balance,
    srcb.available_balance AS source_available_balance,
    srcb.pending_out_balance AS source_pending_out_balance,

    dst.account_no AS target_account_no,
    dstb.book_balance AS target_book_balance,
    dstb.available_balance AS target_available_balance,
    dstb.pending_in_balance AS target_pending_in_balance

FROM settlement_order so
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account_balance srcb
    ON srcb.treasury_account_id = src.id
   AND srcb.currency = so.currency
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
LEFT JOIN treasury_account_balance dstb
    ON dstb.treasury_account_id = dst.id
   AND dstb.currency = so.currency
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
ORDER BY so.created_at DESC;
```

**关键点：**

`settlement_order` 是结算交割业务单据，不是 Ledger Transaction，也不是 Treasury 余额变更流水。

正常的生产级链路应当是：

```
Treasury Transfer Order
        |
        v
Settlement Instruction
        |
        v
External Bank / Custody / Exchange
        |
        v
External Transaction
        |
        v
Treasury Balance Movement
        |
        v
Ledger Transaction / Entry
        |
        v
Reconciliation
```

CherryFi 当前 DDL 具有结算单、外部流水和 Treasury 余额等基础表，但不应据此认定已经实现了这条链路的全部步骤。

### **第七组：平台资金调度异常检查**

**目的：** 排查调拨单、Ledger、外部流水及幂等关系中的异常。

```
/* ============================================================
   第七组：平台资金调度异常检查
   ============================================================ */

/* 7.1 调拨单已经 SETTLED，但缺少平台 Ledger 交易 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,
    le.entity_code,
    so.completed_at
FROM settlement_order so
JOIN legal_entity le
    ON le.id = so.legal_entity_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status = 'SETTLED'
  AND NOT EXISTS (
      SELECT 1
      FROM ledger_transaction lt
      JOIN ledger_entry e
          ON e.transaction_id = lt.id
      JOIN ledger_account la
          ON la.id = e.ledger_account_id
      WHERE lt.business_type = 'INTERNAL_TRANSFER'
        AND lt.business_no = so.settlement_no
        AND lt.legal_entity = le.entity_code
        AND la.owner_type = 'PLATFORM'
  );


/* 7.2 存在平台 Ledger 内部转账，但找不到对应内部调拨单 */
SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.legal_entity,
    lt.currency,
    lt.transaction_status,
    lt.created_at
FROM ledger_transaction lt
WHERE lt.business_type = 'INTERNAL_TRANSFER'
  AND EXISTS (
      SELECT 1
      FROM ledger_entry e
      JOIN ledger_account la
          ON la.id = e.ledger_account_id
      WHERE e.transaction_id = lt.id
        AND la.owner_type = 'PLATFORM'
  )
  AND NOT EXISTS (
      SELECT 1
      FROM settlement_order so
      JOIN legal_entity le
          ON le.id = so.legal_entity_id
      WHERE so.settlement_type = 'INTERNAL_TRANSFER'
        AND so.settlement_no = lt.business_no
        AND le.entity_code = lt.legal_entity
  )
ORDER BY lt.created_at DESC;


/* 7.3 内部调拨长期处于处理中
   这里以提交后超过 24 小时作为排查阈值 */
SELECT
    so.settlement_no,
    so.status,
    so.currency,
    so.amount,
    so.submitted_at,
    so.created_at,
    TIMESTAMPDIFF(
        HOUR,
        COALESCE(so.submitted_at, so.created_at),
        NOW()
    ) AS elapsed_hours,

    src.account_no AS source_account_no,
    dst.account_no AS target_account_no

FROM settlement_order so
LEFT JOIN treasury_account src
    ON src.id = so.source_account_id
LEFT JOIN treasury_account dst
    ON dst.id = so.target_account_id
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND so.status IN ('CREATED', 'SUBMITTED', 'PROCESSING')
  AND COALESCE(so.submitted_at, so.created_at)
      < DATE_SUB(NOW(), INTERVAL 24 HOUR)
ORDER BY so.created_at;


/* 7.4 外部流水尚未完成对账 */
SELECT
    et.id,
    et.institution_code,
    et.external_transaction_id,
    et.external_account_ref,
    et.direction,
    et.currency,
    et.amount,
    et.payment_reference,
    et.counterparty_reference,
    et.reconcile_status,
    et.transaction_time
FROM external_transaction et
WHERE et.reconcile_status IN ('PENDING', 'UNMATCHED', 'DIFFERENCE')
ORDER BY et.transaction_time;


/* 7.5 检查是否存在重复的内部调拨单幂等键
   DDL 对 idempotency_key 有唯一约束，正常情况下应无结果 */
SELECT
    idempotency_key,
    COUNT(*) AS duplicate_count,
    GROUP_CONCAT(settlement_no ORDER BY id) AS settlement_numbers
FROM settlement_order
WHERE settlement_type = 'INTERNAL_TRANSFER'
GROUP BY idempotency_key
HAVING COUNT(*) > 1;


/* 7.6 检查是否存在同一业务单号的多笔平台 Ledger 交易
   Ledger 的业务唯一约束通常会阻止同实体、同类型、同业务单号、
   同事件类型的重复交易；不同事件类型仍可能有多笔 */
SELECT
    lt.legal_entity,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    COUNT(*) AS transaction_count,
    GROUP_CONCAT(lt.transaction_no ORDER BY lt.created_at) AS transaction_numbers
FROM ledger_transaction lt
WHERE lt.business_type = 'INTERNAL_TRANSFER'
  AND EXISTS (
      SELECT 1
      FROM ledger_entry e
      JOIN ledger_account la
          ON la.id = e.ledger_account_id
      WHERE e.transaction_id = lt.id
        AND la.owner_type = 'PLATFORM'
  )
GROUP BY
    lt.legal_entity,
    lt.business_type,
    lt.business_no,
    lt.business_event_type
HAVING COUNT(*) > 1;


/* 7.7 检查内部调拨 Ledger 借贷不平
   按交易、币种、网络检查 */
SELECT
    lt.transaction_no,
    lt.business_no,
    lt.business_event_type,
    lt.legal_entity,
    e.currency,
    e.network,

    SUM(
        CASE WHEN e.entry_type = 'DEBIT'
             THEN e.amount ELSE 0 END
    ) AS debit_amount,

    SUM(
        CASE WHEN e.entry_type = 'CREDIT'
             THEN e.amount ELSE 0 END
    ) AS credit_amount

FROM ledger_transaction lt
JOIN ledger_entry e
    ON e.transaction_id = lt.id
JOIN ledger_account la
    ON la.id = e.ledger_account_id
WHERE lt.business_type = 'INTERNAL_TRANSFER'
  AND la.owner_type = 'PLATFORM'
GROUP BY
    lt.transaction_no,
    lt.business_no,
    lt.business_event_type,
    lt.legal_entity,
    e.currency,
    e.network
HAVING debit_amount <> credit_amount;


/* 7.8 内部调拨单金额与匹配到的外部流水金额不一致
   分别检查调出 DEBIT 与调入 CREDIT */
SELECT
    so.settlement_no,
    so.currency,
    so.amount AS settlement_amount,
    'SOURCE_DEBIT' AS flow_role,
    et.external_transaction_id,
    et.amount AS external_amount,
    et.amount - so.amount AS difference_amount
FROM settlement_order so
JOIN treasury_account ta
    ON ta.id = so.source_account_id
JOIN external_transaction et
    ON et.institution_code = ta.institution_code
   AND et.external_account_ref = ta.external_account_ref
   AND et.direction = 'DEBIT'
   AND et.currency = so.currency
   AND (
       et.payment_reference = so.settlement_no
       OR (
           so.external_reference IS NOT NULL
           AND et.payment_reference = so.external_reference
       )
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND et.amount <> so.amount

UNION ALL

SELECT
    so.settlement_no,
    so.currency,
    so.amount AS settlement_amount,
    'TARGET_CREDIT' AS flow_role,
    et.external_transaction_id,
    et.amount AS external_amount,
    et.amount - so.amount AS difference_amount
FROM settlement_order so
JOIN treasury_account ta
    ON ta.id = so.target_account_id
JOIN external_transaction et
    ON et.institution_code = ta.institution_code
   AND et.external_account_ref = ta.external_account_ref
   AND et.direction = 'CREDIT'
   AND et.currency = so.currency
   AND (
       et.payment_reference = so.settlement_no
       OR (
           so.external_reference IS NOT NULL
           AND et.payment_reference = so.external_reference
       )
   )
WHERE so.settlement_type = 'INTERNAL_TRANSFER'
  AND et.amount <> so.amount;
```

**第七组的异常解释：**

| 检查项 | 说明                        |
| --- | ------------------------- |
| 7.1 | 业务单完成，但没有找到平台 Ledger 交易   |
| 7.2 | 存在平台 Ledger 转账，但没有对应内部调拨单 |
| 7.3 | 调拨单长期未完成，可能存在在途资金滞留       |
| 7.4 | 外部流水未匹配或存在金额差异            |
| 7.5 | 检查重复幂等键                   |
| 7.6 | 检查同业务事件重复记账               |
| 7.7 | 检查复式记账是否平衡                |
| 7.8 | 检查调出、调入金额与外部流水是否一致        |

需要特别注意：CherryFi 的 `settlement_order.idempotency_key`、`ledger_transaction` 业务唯一键和 Ledger 幂等键都有数据库唯一约束。7.5、7.6 更多是完整性巡检，而不是说系统正常情况下可以出现重复记录。

另外，**调出成功但调入失败**不能只依赖订单状态判断。还需要有调出、调入两个独立的外部执行结果或资金移动事件。目前外部流水没有明确的调拨腿（Transfer Leg）关联字段，所以无法完全还原这个状态转换。

### **第八组：平台资金总账与 Treasury 账户综合对账**

**目的：** 从法律实体、币种、网络维度核对 Treasury 余额和 Ledger 资产余额，并检查外部头寸快照。

```
/* ============================================================
   第八组：Treasury 与 Ledger 综合对账
   ============================================================ */

/* 8.1 Treasury 账户余额按法律实体、币种、网络及资产科目汇总
   银行类账户映射 1001
   链上托管账户映射 1002 */
SELECT
    le.entity_code,
    ta.currency,
    COALESCE(am.network, '') AS network,

    CASE
        WHEN ta.account_type IN (
            'BANK_CUSTOMER_FUNDS',
            'BANK_OPERATING',
            'CARD_SETTLEMENT'
        ) THEN '1001'
        WHEN ta.account_type = 'CRYPTO_CUSTODY' THEN '1002'
        ELSE 'UNMAPPED'
    END AS subject_code,

    COUNT(*) AS treasury_account_count,

    SUM(COALESCE(tab.book_balance, 0)) AS treasury_book_balance,
    SUM(COALESCE(tab.available_balance, 0)) AS treasury_available_balance,
    SUM(COALESCE(tab.restricted_balance, 0)) AS treasury_restricted_balance,
    SUM(COALESCE(tab.pending_in_balance, 0)) AS treasury_pending_in_balance,
    SUM(COALESCE(tab.pending_out_balance, 0)) AS treasury_pending_out_balance

FROM treasury_account ta
JOIN legal_entity le
    ON le.id = ta.legal_entity_id
LEFT JOIN asset_master am
    ON am.id = ta.asset_id
LEFT JOIN treasury_account_balance tab
    ON tab.treasury_account_id = ta.id
   AND tab.currency = ta.currency
GROUP BY
    le.entity_code,
    ta.currency,
    COALESCE(am.network, ''),
    CASE
        WHEN ta.account_type IN (
            'BANK_CUSTOMER_FUNDS',
            'BANK_OPERATING',
            'CARD_SETTLEMENT'
        ) THEN '1001'
        WHEN ta.account_type = 'CRYPTO_CUSTODY' THEN '1002'
        ELSE 'UNMAPPED'
    END
ORDER BY
    le.entity_code,
    ta.currency,
    network,
    subject_code;


/* 8.2 Treasury 汇总余额与 Ledger 平台资产科目余额对比
   注意：这里按实体 + 币种 + 网络 + 科目核对，
   不是逐个 Treasury 账户与 Ledger 账户一对一核对。 */
SELECT
    t.entity_code,
    t.currency,
    t.network,
    t.subject_code,

    t.treasury_book_balance,
    l.ledger_balance,

    t.treasury_book_balance - COALESCE(l.ledger_balance, 0)
        AS treasury_ledger_difference,

    t.treasury_account_count

FROM (
    SELECT
        le.entity_code,
        ta.currency,
        COALESCE(am.network, '') AS network,

        CASE
            WHEN ta.account_type IN (
                'BANK_CUSTOMER_FUNDS',
                'BANK_OPERATING',
                'CARD_SETTLEMENT'
            ) THEN '1001'
            WHEN ta.account_type = 'CRYPTO_CUSTODY' THEN '1002'
        END AS subject_code,

        COUNT(*) AS treasury_account_count,
        SUM(COALESCE(tab.book_balance, 0)) AS treasury_book_balance

    FROM treasury_account ta
    JOIN legal_entity le
        ON le.id = ta.legal_entity_id
    LEFT JOIN asset_master am
        ON am.id = ta.asset_id
    LEFT JOIN treasury_account_balance tab
        ON tab.treasury_account_id = ta.id
       AND tab.currency = ta.currency
    WHERE ta.account_type IN (
        'BANK_CUSTOMER_FUNDS',
        'BANK_OPERATING',
        'CARD_SETTLEMENT',
        'CRYPTO_CUSTODY'
    )
    GROUP BY
        le.entity_code,
        ta.currency,
        COALESCE(am.network, ''),
        CASE
            WHEN ta.account_type IN (
                'BANK_CUSTOMER_FUNDS',
                'BANK_OPERATING',
                'CARD_SETTLEMENT'
            ) THEN '1001'
            WHEN ta.account_type = 'CRYPTO_CUSTODY' THEN '1002'
        END
) t
LEFT JOIN (
    SELECT
        la.legal_entity,
        la.currency,
        la.network,
        ls.subject_code,

        SUM(
            CASE
                WHEN ls.normal_side = 'DEBIT'
                    THEN COALESCE(lab.debit_total, 0)
                       - COALESCE(lab.credit_total, 0)
                ELSE COALESCE(lab.credit_total, 0)
                   - COALESCE(lab.debit_total, 0)
            END
        ) AS ledger_balance

    FROM ledger_account la
    JOIN ledger_subject ls
        ON ls.id = la.subject_id
    LEFT JOIN ledger_account_balance lab
        ON lab.ledger_account_id = la.id
       AND lab.currency = la.currency
       AND lab.network = la.network
    WHERE la.owner_type = 'PLATFORM'
      AND ls.subject_code IN ('1001', '1002')
    GROUP BY
        la.legal_entity,
        la.currency,
        la.network,
        ls.subject_code
) l
    ON l.legal_entity = t.entity_code
   AND l.currency = t.currency
   AND l.network = t.network
   AND l.subject_code = t.subject_code
WHERE t.treasury_book_balance <> COALESCE(l.ledger_balance, 0)
ORDER BY
    t.entity_code,
    t.currency,
    t.network,
    t.subject_code;


/* 8.3 Treasury Position Snapshot：外部余额、账务余额和在途余额 */
SELECT
    ps.snapshot_no,
    ps.legal_entity_id,
    le.entity_code,
    ta.account_no,
    ta.account_name,
    ta.account_type,
    ps.currency,

    ps.external_balance,
    ps.ledger_balance,
    ps.available_balance,
    ps.restricted_balance,
    ps.pending_balance,

    ps.external_balance - ps.ledger_balance
        AS external_ledger_difference,

    ps.snapshot_time,
    ps.source_time

FROM treasury_position_snapshot ps
JOIN treasury_account ta
    ON ta.id = ps.treasury_account_id
JOIN legal_entity le
    ON le.id = ps.legal_entity_id
ORDER BY
    ps.snapshot_time DESC,
    ps.id DESC;


/* 8.4 查询每个 Treasury 账户最近一次头寸快照 */
SELECT
    ps.id,
    ps.snapshot_no,
    le.entity_code,
    ta.account_no,
    ta.account_type,
    ps.currency,
    ps.external_balance,
    ps.ledger_balance,
    ps.available_balance,
    ps.restricted_balance,
    ps.pending_balance,
    ps.external_balance - ps.ledger_balance
        AS external_ledger_difference,
    ps.source_time,
    ps.snapshot_time

FROM treasury_position_snapshot ps
JOIN treasury_account ta
    ON ta.id = ps.treasury_account_id
JOIN legal_entity le
    ON le.id = ps.legal_entity_id
WHERE NOT EXISTS (
    SELECT 1
    FROM treasury_position_snapshot newer
    WHERE newer.treasury_account_id = ps.treasury_account_id
      AND newer.currency = ps.currency
      AND (
          newer.snapshot_time > ps.snapshot_time
          OR (
              newer.snapshot_time = ps.snapshot_time
              AND newer.id > ps.id
          )
      )
)
ORDER BY
    le.entity_code,
    ta.account_no,
    ps.currency;


/* 8.5 Ledger Entry 与 Ledger Account Balance 快照核对
   以分录事实重新计算借贷累计，与余额快照对比 */
SELECT
    la.legal_entity,
    la.account_no,
    la.currency,
    la.network,
    ls.subject_code,

    COALESCE(e.debit_total, 0) AS entry_debit_total,
    COALESCE(b.debit_total, 0) AS balance_debit_total,

    COALESCE(e.credit_total, 0) AS entry_credit_total,
    COALESCE(b.credit_total, 0) AS balance_credit_total,

    COALESCE(e.debit_total, 0) - COALESCE(b.debit_total, 0)
        AS debit_difference,

    COALESCE(e.credit_total, 0) - COALESCE(b.credit_total, 0)
        AS credit_difference

FROM ledger_account la
JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN (
    SELECT
        ledger_account_id,
        currency,
        network,
        SUM(
            CASE WHEN entry_type = 'DEBIT'
                 THEN amount ELSE 0 END
        ) AS debit_total,
        SUM(
            CASE WHEN entry_type = 'CREDIT'
                 THEN amount ELSE 0 END
        ) AS credit_total
    FROM ledger_entry
    GROUP BY
        ledger_account_id,
        currency,
        network
) e
    ON e.ledger_account_id = la.id
   AND e.currency = la.currency
   AND e.network = la.network

LEFT JOIN ledger_account_balance b
    ON b.ledger_account_id = la.id
   AND b.currency = la.currency
   AND b.network = la.network

WHERE
    COALESCE(e.debit_total, 0) <> COALESCE(b.debit_total, 0)
    OR COALESCE(e.credit_total, 0) <> COALESCE(b.credit_total, 0)

ORDER BY
    la.legal_entity,
    la.currency,
    la.network,
    ls.subject_code,
    la.account_no;


/* 8.6 按法律实体、币种、网络检查 Ledger 试算平衡 */
SELECT
    la.legal_entity,
    e.currency,
    e.network,

    SUM(
        CASE WHEN e.entry_type = 'DEBIT'
             THEN e.amount ELSE 0 END
    ) AS debit_total,

    SUM(
        CASE WHEN e.entry_type = 'CREDIT'
             THEN e.amount ELSE 0 END
    ) AS credit_total,

    SUM(
        CASE WHEN e.entry_type = 'DEBIT'
             THEN e.amount ELSE -e.amount END
    ) AS difference_amount

FROM ledger_entry e
JOIN ledger_account la
    ON la.id = e.ledger_account_id
GROUP BY
    la.legal_entity,
    e.currency,
    e.network
HAVING debit_total <> credit_total
ORDER BY
    la.legal_entity,
    e.currency,
    e.network;
```

**第八组需要注意三个口径：**

1. Treasury 余额与 Ledger 余额只能在同一法律实体、同一币种、同一网络、同一资产科目口径下比较。
2. `treasury_position_snapshot.external_balance` 才是项目中用于记录外部银行或链上余额的快照字段；`treasury_account_balance.book_balance` 是内部维护的余额视图，两者不能混为一谈。
3. `1301` 平台兑换库存目前没有明确的 Treasury 账户类型与它一一对应，因此不能把它直接纳入 1001/1002 的余额比较。

## **最后总结：CherryFi 当前能力与生产环境差距**

结合 V2 Ledger、V6 Treasury/Reconciliation 及当前代码中的 `BusinessType`、`SubjectCode`，可以将当前实现边界归纳如下。

| 能力                        | CherryFi 当前数据模型                           | 是否能完整追溯            |
| ------------------------- | ----------------------------------------- | ------------------ |
| Treasury 账户管理             | `treasury_account`                        | 可以                 |
| Treasury 当前余额             | `treasury_account_balance`                | 可以                 |
| Treasury 历史余额变动           | 没有独立 Movement 表                           | 不可以                |
| 内部调拨单                     | `settlement_order` 支持 `INTERNAL_TRANSFER` | 可查询单据，执行链路需进一步核实   |
| 调出、调入账户                   | `source_account_id`、`target_account_id`   | 可以                 |
| 调拨状态                      | `settlement_order.status`                 | 可以                 |
| 外部银行流水                    | `external_transaction`                    | 可以                 |
| 外部流水与 Treasury 账户关联       | 通过机构和账户引用间接匹配                             | 不保证唯一              |
| 调拨与 Ledger 关联             | 业务类型和业务单号候选关联                             | 取决于实际记账代码是否使用同一业务号 |
| Ledger 分录                 | `ledger_transaction`、`ledger_entry`       | 可以                 |
| Treasury 与 Ledger 一对一账户映射 | 没有 `treasury_account_id` 外键               | 不可以                |
| 外部资金与账面资金对账               | `treasury_position_snapshot`              | 可以查看快照             |
| 调拨完整生命周期对账                | 缺少独立调拨腿、事件和余额变动明细                         | 不完整                |

### **生产环境建议补充的模型**

如果后续要把 Treasury Internal Fund Transfer 做成真正可用于银行、托管钱包、交易所账户之间的生产级资金调度，我建议至少补充以下数据模型：

**1. Treasury Transfer Order**

调拨主单：调出账户、调入账户、金额、币种、法律实体、幂等键、状态、业务原因。

**2. Treasury Transfer Leg**

调拨腿：SOURCE、IN_TRANSIT、TARGET，分别记录实际执行金额、手续费、机构和外部交易号。

**3. Treasury Balance Movement**

余额变动流水：每一次调出、冻结、在途、到账、释放和冲正都保留不可变记录。

**4. Treasury Transfer Event**

事件历史：CREATED、APPROVED、SUBMITTED、SOURCE_DEBITED、IN_TRANSIT、TARGET_CREDITED、SETTLED、FAILED、REVERSED。

**5. Treasury 与 Ledger 关联**

通过 transfer_no、leg_no、business_event_type 关联 Ledger Transaction，支持一笔调拨多阶段、多笔分录。

### **生产级内部调拨的账务示例**

假设同一法律实体的银行账户 A 向银行账户 B 调拨 100,000 USD，手续费 10 USD。

| 阶段    | 借方      | 贷方     | 金额      |
| ----- | ------- | ------ | ------- |
| 发起调拨  | 银行在途资金  | 银行存款 A | 100,000 |
| 确认到账  | 银行存款 B  | 银行在途资金 | 100,000 |
| 支付手续费 | 银行手续费支出 | 银行存款 A | 10      |

在途阶段，平台资金总资产不变，只是从银行存款转移到了在途资产。最终到账后，在途资产清零，银行 B 增加。手续费则单独减少平台净资产。

如果涉及不同法律实体，则不能简单地在一个法律实体的 Ledger 中借记 B、贷记 A。必须分别在两个法律实体的账本中记录，并考虑关联方往来及跨实体资金划拨关系。

**最重要的结论：** CherryFi 已经具备 Treasury 账户、余额、结算单、外部流水、Ledger 和头寸快照等基础组件，但现有表结构还不足以完整还原生产级内部调拨的每一个资金状态变化。尤其缺少 Treasury 余额变动明细，以及 Treasury 账户到 Ledger 资产账户的明确关联。不能仅凭 `settlement_order.status = 'SETTLED'` 就认定银行资金已经到账且账务已经完整闭环。

参考源码：[V6 Treasury / Reconciliation DDL](https://github.com/Donaldhan/CherryFi/blob/main/src/main/resources/db/migration/V6__treasury_and_reconciliation.sql?utm_source=chatgpt.com)、[V2 Ledger DDL](https://github.com/Donaldhan/CherryFi/blob/main/src/main/resources/db/migration/V2__ledger.sql?utm_source=chatgpt.com)、[FundsService](https://github.com/Donaldhan/CherryFi/blob/main/src/main/java/com/cherryfi/funds/FundsService.java?utm_source=chatgpt.com)。

下一步最有价值的是继续核对 `settlement_order` 的实际创建、提交、完成代码，确认 `INTERNAL_TRANSFER` 是否已经有真实业务入口，以及完成时是否真的更新 Treasury 余额和写入 Ledger。