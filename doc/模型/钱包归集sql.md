已按确认方案固定参数。下面是完整的六组 SQL，全部使用 MySQL 5.7.44 兼容语法，不再使用 `@chain_id`、`@account_id` 等变量，也不需要执行 `SET`。

固定查询条件：

| 参数      | 固定值          |
| ------- | ------------ |
| 链 ID    | `'ETHEREUM'` |
| 用户账户 ID | `10001`      |
| 交易 Hash | 不限制          |
| 资产 ID   | 不限制          |
| 法律实体    | 不限制          |

**两个执行前说明：**

1. `account_id = 10001` 是示例账户 ID。如果数据库不存在该账户，第三组的账户查询不会返回记录。
2. CherryFi 的 `sweep()` 会校验 `asset_master.network = chain_id`。因此，归集资产必须属于 `ETHEREUM` 网络。Gas 资产也必须属于同一网络。

另外，我重新核对了 CherryFi 的 DDL 和源码，下面 SQL 按实际字段修正，不再使用不存在的归集订单表，也不把归集本金虚构成独立的 Ledger 业务类型。

# **第 1 组：归集业务 → 钱包 → 地址 → 链上交易**

## **1.1 查询归集交易全景**

关联关系：

`blockchain_transaction → wallet_address → wallet → blockchain_event → asset_master`

```
/* ============================================================
   1.1 归集交易全景
   链：ETHEREUM

   说明：
   1. blockchain_transaction 是链上交易记录。
   2. wallet_address 通过 chain_id + address 关联地址。
   3. wallet_address.wallet_id 关联 wallet.id。
   4. blockchain_event 通过 chain_id + tx_hash + event_index 关联。
   5. Gas 信息来自 V8__chain_gas_fee.sql。
   ============================================================ */

SELECT
    bt.id AS blockchain_transaction_id,
    bt.chain_id,
    bt.tx_hash,
    bt.event_index,
    bt.block_number,
    bt.status AS transaction_status,
    bt.confirmation_count,

    bt.from_address,
    wf.id AS from_wallet_address_id,
    wf.address_type AS from_address_type,
    wf.status AS from_address_status,
    wf.wallet_id AS from_wallet_id,
    w_from.wallet_no AS from_wallet_no,
    w_from.wallet_type AS from_wallet_type,

    bt.to_address,
    wt.id AS to_wallet_address_id,
    wt.address_type AS to_address_type,
    wt.status AS to_address_status,
    wt.wallet_id AS to_wallet_id,
    w_to.wallet_no AS to_wallet_no,
    w_to.wallet_type AS to_wallet_type,

    bt.asset_id,
    am.asset_code AS principal_asset_code,
    am.asset_name AS principal_asset_name,
    am.network AS principal_network,
    bt.amount AS principal_amount,
    bt.fee_amount,

    bt.gas_asset_id,
    gas_asset.asset_code AS gas_asset_code,
    gas_asset.network AS gas_network,
    bt.gas_fee_amount,
    bt.gas_payer_address,

    be.event_type,
    be.confirmation_status,

    bt.created_at,
    bt.updated_at

FROM blockchain_transaction bt

LEFT JOIN wallet_address wf
    ON wf.chain_id = bt.chain_id
   AND wf.address = bt.from_address
   AND wf.memo_tag IS NULL

LEFT JOIN wallet w_from
    ON w_from.id = wf.wallet_id

LEFT JOIN wallet_address wt
    ON wt.chain_id = bt.chain_id
   AND wt.address = bt.to_address
   AND wt.memo_tag IS NULL

LEFT JOIN wallet w_to
    ON w_to.id = wt.wallet_id

LEFT JOIN asset_master am
    ON am.id = bt.asset_id

LEFT JOIN asset_master gas_asset
    ON gas_asset.id = bt.gas_asset_id

LEFT JOIN blockchain_event be
    ON be.chain_id = bt.chain_id
   AND be.tx_hash = bt.tx_hash
   AND be.event_index = bt.event_index

WHERE bt.chain_id = 'ETHEREUM'

ORDER BY bt.id DESC;
```

**重点观察：**

- 源地址、目标地址是否均登记在平台钱包中。
- `from_wallet_type` 和 `to_wallet_type` 是否符合归集用途。
- `principal_asset_code` 是否是预期的归集资产。
- Gas 资产是否与归集本金资产一致。
- 链上交易和标准化事件是否都有记录。

注意：`sweep()` 会将两端地址登记为 `SWEEP` 类型，但地址已经存在时不会覆盖原来的 `address_type`。因此，不能只依赖 `address_type = 'SWEEP'` 判断归集。

## **1.2 查询 ETHEREUM 链上的钱包及地址**

```
/* ============================================================
   1.2 查询 ETHEREUM 链上的钱包和地址
   ============================================================ */

SELECT
    w.id AS wallet_id,
    w.wallet_no,
    w.wallet_type,
    w.chain_id,
    w.asset_id,
    am.asset_code,
    am.asset_name,
    w.status AS wallet_status,

    wa.id AS wallet_address_id,
    wa.address,
    wa.memo_tag,
    wa.address_type,
    wa.status AS address_status,

    w.created_at AS wallet_created_at,
    wa.created_at AS address_created_at

FROM wallet w

LEFT JOIN wallet_address wa
    ON wa.wallet_id = w.id

LEFT JOIN asset_master am
    ON am.id = w.asset_id

WHERE w.chain_id = 'ETHEREUM'

ORDER BY w.id, wa.id;
```

# **第 2 组：归集本金 → 链上地址余额 → Gas 变化**

## **2.1 查询归集交易本金及 Gas**

```
/* ============================================================
   2.1 查询 ETHEREUM 链上交易的本金和 Gas
   ============================================================ */

SELECT
    bt.id,
    bt.chain_id,
    bt.tx_hash,
    bt.event_index,
    bt.status,

    bt.from_address,
    bt.to_address,

    bt.asset_id,
    principal_asset.asset_code AS principal_asset,
    bt.amount AS principal_amount,

    bt.gas_asset_id,
    gas_asset.asset_code AS gas_asset,
    bt.gas_fee_amount,
    bt.gas_payer_address,

    CASE
        WHEN COALESCE(bt.gas_fee_amount, 0) = 0
            THEN 'NO_GAS'
        WHEN bt.gas_asset_id = bt.asset_id
            THEN 'SAME_ASSET_GAS'
        ELSE 'CROSS_ASSET_GAS'
    END AS gas_type,

    bt.created_at

FROM blockchain_transaction bt

LEFT JOIN asset_master principal_asset
    ON principal_asset.id = bt.asset_id

LEFT JOIN asset_master gas_asset
    ON gas_asset.id = bt.gas_asset_id

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'

ORDER BY bt.id DESC;
```

例如，归集 USDT、Gas 使用 ETH：

| 项目           | 变化         |
| ------------ | ---------- |
| 源地址 USDT     | -1000 USDT |
| 目标地址 USDT    | +1000 USDT |
| Gas 付款地址 ETH | -0.002 ETH |

这是两个独立资产维度，不能把 ETH Gas 当作 USDT 扣减。

## **2.2 计算链上地址的累计净余额**

这条 SQL 按照源码 `CustodyService.addressBalance()` 的逻辑计算：

\\[ 余额 = 流入 - 流出 - Gas流出 \\]

```
/* ============================================================
   2.2 计算 ETHEREUM 链上交易涉及地址的累计净余额

   计算逻辑：
   1. 同资产流入
   2. 同资产流出
   3. 该地址支付的对应资产 Gas

   注意：这是数据库历史交易计算结果，不是节点实时余额。
   ============================================================ */

SELECT
    a.chain_id,
    a.asset_id,
    am.asset_code,
    a.address,
    a.address_role,

    (
        SELECT COALESCE(SUM(t.amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.to_address = a.address
    ) AS inflow,

    (
        SELECT COALESCE(SUM(t.amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.from_address = a.address
    ) AS outflow,

    (
        SELECT COALESCE(SUM(t.gas_fee_amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.gas_asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.gas_payer_address = a.address
    ) AS gas_outflow,

    (
        SELECT COALESCE(SUM(t.amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.to_address = a.address
    )
    -
    (
        SELECT COALESCE(SUM(t.amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.from_address = a.address
    )
    -
    (
        SELECT COALESCE(SUM(t.gas_fee_amount), 0)
        FROM blockchain_transaction t
        WHERE t.chain_id = a.chain_id
          AND t.gas_asset_id = a.asset_id
          AND t.status = 'CONFIRMED'
          AND t.gas_payer_address = a.address
    ) AS net_balance

FROM
(
    SELECT
        bt.chain_id,
        bt.asset_id,
        bt.from_address AS address,
        'FROM' AS address_role
    FROM blockchain_transaction bt
    WHERE bt.chain_id = 'ETHEREUM'

    UNION

    SELECT
        bt.chain_id,
        bt.asset_id,
        bt.to_address AS address,
        'TO' AS address_role
    FROM blockchain_transaction bt
    WHERE bt.chain_id = 'ETHEREUM'

    UNION

    SELECT
        bt.chain_id,
        bt.gas_asset_id AS asset_id,
        bt.gas_payer_address AS address,
        'GAS_PAYER' AS address_role
    FROM blockchain_transaction bt
    WHERE bt.chain_id = 'ETHEREUM'
      AND bt.gas_asset_id IS NOT NULL
      AND bt.gas_payer_address IS NOT NULL

) a

LEFT JOIN asset_master am
    ON am.id = a.asset_id

ORDER BY a.address, a.asset_id, a.address_role;
```

这里计算的是所有确认交易的累计结果。一个地址可能同时作为本金转出地址、转入地址和 Gas 付款地址，因此可能有多个资产维度的余额记录。

## **2.3 检查归集源地址的净余额**

```
/* ============================================================
   2.3 检查 ETHEREUM 归集源地址的累计净余额

   与 CustodyService.addressNet() 的计算口径一致。
   注意：包含当前归集交易在内的所有历史确认交易。
   ============================================================ */

SELECT
    bt.id,
    bt.chain_id,
    bt.tx_hash,
    bt.from_address,
    bt.asset_id,
    am.asset_code,

    bt.amount AS sweep_amount,

    COALESCE(inflow.total_inflow, 0) AS total_inflow,
    COALESCE(outflow.total_outflow, 0) AS total_outflow,
    COALESCE(gas.total_gas, 0) AS total_gas,

    COALESCE(inflow.total_inflow, 0)
      - COALESCE(outflow.total_outflow, 0)
      - COALESCE(gas.total_gas, 0) AS source_net_balance,

    CASE
        WHEN COALESCE(inflow.total_inflow, 0)
             - COALESCE(outflow.total_outflow, 0)
             - COALESCE(gas.total_gas, 0) >= bt.amount
        THEN 'BALANCE_SUFFICIENT'
        ELSE 'BALANCE_INSUFFICIENT'
    END AS balance_check

FROM blockchain_transaction bt

LEFT JOIN asset_master am
    ON am.id = bt.asset_id

LEFT JOIN
(
    SELECT
        chain_id,
        asset_id,
        to_address,
        SUM(amount) AS total_inflow
    FROM blockchain_transaction
    WHERE status = 'CONFIRMED'
    GROUP BY chain_id, asset_id, to_address
) inflow
    ON inflow.chain_id = bt.chain_id
   AND inflow.asset_id = bt.asset_id
   AND inflow.to_address = bt.from_address

LEFT JOIN
(
    SELECT
        chain_id,
        asset_id,
        from_address,
        SUM(amount) AS total_outflow
    FROM blockchain_transaction
    WHERE status = 'CONFIRMED'
    GROUP BY chain_id, asset_id, from_address
) outflow
    ON outflow.chain_id = bt.chain_id
   AND outflow.asset_id = bt.asset_id
   AND outflow.from_address = bt.from_address

LEFT JOIN
(
    SELECT
        chain_id,
        gas_asset_id,
        gas_payer_address,
        SUM(gas_fee_amount) AS total_gas
    FROM blockchain_transaction
    WHERE status = 'CONFIRMED'
    GROUP BY chain_id, gas_asset_id, gas_payer_address
) gas
    ON gas.chain_id = bt.chain_id
   AND gas.gas_asset_id = bt.asset_id
   AND gas.gas_payer_address = bt.from_address

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'

ORDER BY bt.id DESC;
```

注意：这条 SQL 是历史累计余额核算，不是归集执行前的余额快照。因为当前归集交易也已经计入流出。如果要重建执行前余额，必须按交易时间和交易顺序排除当前交易及其后续交易。

# **第 3 组：归集业务 → 用户账户 → 账户资产 → 账户余额**

本组固定查询账户 `10001`。

这里再次强调：`wallet_address` 没有直接关联 `account` 的外键。归集地址不能直接反查某个用户账户。

## **3.1 查询账户 10001 的资产余额**

```
/* ============================================================
   3.1 查询账户 10001 的账户资产与余额
   ============================================================ */

SELECT
    a.id AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,
    a.legal_entity_id,
    a.status AS account_status,

    aa.id AS account_asset_id,
    aa.asset_id,
    am.asset_code,
    am.asset_name,
    am.network,
    aa.status AS account_asset_status,

    ab.id AS balance_id,
    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,
    ab.version AS balance_version,
    ab.updated_at AS balance_updated_at,

    ab.total_balance
      - ab.available_balance
      - ab.frozen_balance AS total_balance_difference

FROM account a

JOIN account_asset aa
    ON aa.account_id = a.id

JOIN asset_master am
    ON am.id = aa.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = aa.account_id
   AND ab.asset_id = aa.asset_id

WHERE a.id = 10001

ORDER BY aa.asset_id;
```

## **3.2 检查账户 10001 的余额内部勾稽**

```
/* ============================================================
   3.2 检查账户 10001 的余额是否满足：
       Total = Available + Frozen
   ============================================================ */

SELECT
    a.id AS account_id,
    a.account_no,

    aa.asset_id,
    am.asset_code,
    am.network,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,

    ab.total_balance
      - ab.available_balance
      - ab.frozen_balance AS balance_difference,

    CASE
        WHEN ab.id IS NULL
            THEN 'MISSING_BALANCE'
        WHEN ab.total_balance =
             ab.available_balance + ab.frozen_balance
            THEN 'BALANCED'
        ELSE 'BALANCE_MISMATCH'
    END AS check_result

FROM account a

JOIN account_asset aa
    ON aa.account_id = a.id

JOIN asset_master am
    ON am.id = aa.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = aa.account_id
   AND ab.asset_id = aa.asset_id

WHERE a.id = 10001

ORDER BY aa.asset_id;
```

## **3.3 查询账户 10001 在 ETHEREUM 网络上的余额**

```
/* ============================================================
   3.3 查询账户 10001 在 ETHEREUM 网络上的资产余额
   ============================================================ */

SELECT
    a.id AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,

    am.id AS asset_id,
    am.asset_code,
    am.asset_name,
    am.network,

    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,
    ab.version,
    ab.updated_at

FROM account a

JOIN account_asset aa
    ON aa.account_id = a.id

JOIN asset_master am
    ON am.id = aa.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = aa.account_id
   AND ab.asset_id = aa.asset_id

WHERE a.id = 10001
  AND am.network = 'ETHEREUM'

ORDER BY am.id;
```

这三条 SQL 用来检查账户余额本身，并不能仅凭当前余额证明历史归集操作没有修改账户余额。还需要结合第四组和第五组核查。

# **第 4 组：归集业务 → Funds Operation → Account Hold**

源码中的归集本金不调用 `FundsService` 的用户资金操作；Gas 费用通过 `chargeChainGas()` 直接记 Ledger。

因此，预期没有归集对应的 Funds Operation 和 Account Hold。

## **4.1 查询归集 Gas 对应的 Funds Operation**

```
/* ============================================================
   4.1 查询 CHAIN_SWEEP_GAS 对应的 Funds Operation

   预期：没有记录。
   原因：chargeChainGas() 不创建 funds_operation。
   ============================================================ */

SELECT
    fo.id,
    fo.operation_no,
    fo.idempotency_key,
    fo.business_type,
    fo.business_no,
    fo.operation_type,
    fo.account_id,
    fo.asset_id,
    am.asset_code,
    fo.amount,
    fo.status,
    fo.created_at,
    fo.updated_at

FROM funds_operation fo

LEFT JOIN asset_master am
    ON am.id = fo.asset_id

WHERE fo.business_type = 'CHAIN_SWEEP_GAS'
  AND fo.business_no LIKE 'ETHEREUM:%'

ORDER BY fo.id DESC;
```

## **4.2 查询归集对应的 Account Hold**

```
/* ============================================================
   4.2 查询 CHAIN_SWEEP_GAS 对应的 Account Hold

   预期：没有记录。
   原因：归集不走用户资金冻结流程。
   ============================================================ */

SELECT
    ah.id,
    ah.hold_no,
    ah.account_id,
    ah.asset_id,
    am.asset_code,

    ah.business_type,
    ah.business_no,

    ah.hold_amount,
    ah.consumed_amount,
    ah.released_amount,
    ah.status,

    ah.created_at,
    ah.updated_at

FROM account_hold ah

LEFT JOIN asset_master am
    ON am.id = ah.asset_id

WHERE ah.business_type = 'CHAIN_SWEEP_GAS'
  AND ah.business_no LIKE 'ETHEREUM:%'

ORDER BY ah.id DESC;
```

如果以上两条 SQL 没有结果，符合当前源码的归集资金处理逻辑。

# **第 5 组：归集业务 → Ledger Transaction → Entry → Account → Subject**

这是核查归集账务影响的核心部分。

## **5.1 检查归集本金是否产生 Ledger Transaction**

```
/* ============================================================
   5.1 查询 ETHEREUM 归集业务编号对应的 Ledger Transaction

   归集本金本身不产生 Ledger Transaction。
   这里查询所有相同业务编号的账务记录，避免假设不存在的业务类型。
   ============================================================ */

SELECT
    lt.id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.idempotency_key,
    lt.transaction_type,
    lt.legal_entity,
    lt.currency,
    lt.transaction_status,
    lt.reversal_of,
    lt.description,
    lt.business_time,
    lt.posted_at,
    lt.created_at

FROM ledger_transaction lt

WHERE lt.business_no LIKE 'ETHEREUM:%'

ORDER BY lt.id DESC;
```

当前源码的归集本金使用 `LedgerImpact.NONE`，不会产生本金分录。

这条 SQL 主要用于检查同一归集业务编号下是否存在账务记录，正常情况下只有 Gas 业务对应的账务交易。

## **5.2 查询归集 Gas 对应的 Ledger Transaction**

```
/* ============================================================
   5.2 查询归集 Gas Ledger Transaction

   business_type      = CHAIN_SWEEP_GAS
   business_event_type = GAS_FEE
   business_no        = chain_id:tx_hash
   ============================================================ */

SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_type,
    lt.legal_entity,
    lt.currency,
    lt.transaction_status,
    lt.description,
    lt.created_at,
    lt.posted_at

FROM ledger_transaction lt

WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
  AND lt.business_event_type = 'GAS_FEE'
  AND lt.business_no LIKE 'ETHEREUM:%'

ORDER BY lt.id DESC;
```

当 Gas 大于零时，预期产生一笔 Ledger Transaction。

## **5.3 查询 Gas Ledger Entry 完整分录**

```
/* ============================================================
   5.3 查询归集 Gas 的完整账务分录

   ledger_transaction
       -> ledger_entry
       -> ledger_account
       -> ledger_subject

   ledger_entry.subject_id 直接关联 ledger_subject.id。
   ============================================================ */

SELECT
    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_type,
    lt.business_no,
    lt.business_event_type,
    lt.transaction_status,

    le.id AS ledger_entry_id,
    le.line_no,
    le.entry_type,
    le.amount,
    le.currency,
    le.network,
    le.description AS entry_description,

    la.id AS ledger_account_id,
    la.account_no,
    la.owner_type,
    la.owner_id,
    la.account_type,
    la.legal_entity,
    la.currency AS ledger_account_currency,
    la.network AS ledger_account_network,

    ls.id AS subject_id,
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    le.created_at

FROM ledger_transaction lt

JOIN ledger_entry le
    ON le.transaction_id = lt.id

JOIN ledger_account la
    ON la.id = le.ledger_account_id

JOIN ledger_subject ls
    ON ls.id = le.subject_id

WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
  AND lt.business_event_type = 'GAS_FEE'
  AND lt.business_no LIKE 'ETHEREUM:%'

ORDER BY lt.id, le.line_no;
```

预期分录：

| 科目                      | 借贷方向   | 金额     |
| ----------------------- | ------ | ------ |
| 5002 CHAIN_NETWORK_FEE  | DEBIT  | Gas 金额 |
| 1002 CHAIN_WALLET_ASSET | CREDIT | Gas 金额 |

其中，Gas 资产是 ETH 时：

- 借记 5002 ETH 链上网络费用。
- 贷记 1002 ETH 链上钱包资产。

## **5.4 检查 Gas Ledger Transaction 借贷平衡**

```
/* ============================================================
   5.4 检查归集 Gas Ledger Transaction 借贷平衡
   必须按币种分别平衡。
   ============================================================ */

SELECT
    lt.transaction_no,
    lt.business_no,
    le.currency,
    le.network,

    SUM(
        CASE
            WHEN le.entry_type = 'DEBIT'
            THEN le.amount
            ELSE 0
        END
    ) AS debit_amount,

    SUM(
        CASE
            WHEN le.entry_type = 'CREDIT'
            THEN le.amount
            ELSE 0
        END
    ) AS credit_amount,

    SUM(
        CASE
            WHEN le.entry_type = 'DEBIT'
            THEN le.amount
            ELSE -le.amount
        END
    ) AS difference,

    CASE
        WHEN SUM(
            CASE
                WHEN le.entry_type = 'DEBIT'
                THEN le.amount
                ELSE 0
            END
        ) =
        SUM(
            CASE
                WHEN le.entry_type = 'CREDIT'
                THEN le.amount
                ELSE 0
            END
        )
        THEN 'BALANCED'
        ELSE 'UNBALANCED'
    END AS check_result

FROM ledger_transaction lt

JOIN ledger_entry le
    ON le.transaction_id = lt.id

WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
  AND lt.business_event_type = 'GAS_FEE'
  AND lt.business_no LIKE 'ETHEREUM:%'

GROUP BY
    lt.transaction_no,
    lt.business_no,
    le.currency,
    le.network

ORDER BY lt.transaction_no, le.currency;
```

## **5.5 查询 1002 和 5002 的 Ledger 余额**

```
/* ============================================================
   5.5 查询 1002 链上钱包资产和 5002 链上网络费用余额

   余额计算：
   借方正常科目 = debit_total - credit_total
   贷方正常科目 = credit_total - debit_total
   ============================================================ */

SELECT
    la.id AS ledger_account_id,
    la.account_no,
    la.owner_type,
    la.owner_id,
    la.legal_entity,

    la.currency,
    la.network,

    ls.subject_code,
    ls.subject_name,
    ls.normal_side,

    COALESCE(lab.debit_total, 0) AS debit_total,
    COALESCE(lab.credit_total, 0) AS credit_total,

    CASE
        WHEN ls.normal_side = 'DEBIT'
        THEN COALESCE(lab.debit_total, 0)
             - COALESCE(lab.credit_total, 0)
        ELSE COALESCE(lab.credit_total, 0)
             - COALESCE(lab.debit_total, 0)
    END AS normal_balance

FROM ledger_account la

JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

WHERE ls.subject_code IN ('1002', '5002')
  AND la.network = 'ETHEREUM'

ORDER BY
    ls.subject_code,
    la.legal_entity,
    la.currency,
    la.account_no;
```

## **5.6 检查 Ledger Balance 与 Entry 历史累计是否一致**

```
/* ============================================================
   5.6 检查账本余额快照与分录累计是否一致

   只检查：
   1002 CHAIN_WALLET_ASSET
   5002 CHAIN_NETWORK_FEE

   注意：
   冲正不会删除原分录，而是新增反向分录。
   因此重建余额需要同时统计原交易和冲正交易的分录。
   ============================================================ */

SELECT
    la.id AS ledger_account_id,
    la.account_no,
    la.legal_entity,
    la.currency,
    la.network,

    ls.subject_code,
    ls.normal_side,

    COALESCE(lab.debit_total, 0) AS snapshot_debit,
    COALESCE(lab.credit_total, 0) AS snapshot_credit,

    COALESCE(rebuild.debit_total, 0) AS rebuild_debit,
    COALESCE(rebuild.credit_total, 0) AS rebuild_credit,

    COALESCE(lab.debit_total, 0)
      - COALESCE(rebuild.debit_total, 0) AS debit_difference,

    COALESCE(lab.credit_total, 0)
      - COALESCE(rebuild.credit_total, 0) AS credit_difference,

    CASE
        WHEN COALESCE(lab.debit_total, 0)
             = COALESCE(rebuild.debit_total, 0)
         AND COALESCE(lab.credit_total, 0)
             = COALESCE(rebuild.credit_total, 0)
        THEN 'BALANCED'
        ELSE 'BALANCE_MISMATCH'
    END AS check_result

FROM ledger_account la

JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

LEFT JOIN
(
    SELECT
        le.ledger_account_id,
        le.currency,
        le.network,

        SUM(
            CASE
                WHEN le.entry_type = 'DEBIT'
                THEN le.amount
                ELSE 0
            END
        ) AS debit_total,

        SUM(
            CASE
                WHEN le.entry_type = 'CREDIT'
                THEN le.amount
                ELSE 0
            END
        ) AS credit_total

    FROM ledger_entry le

    GROUP BY
        le.ledger_account_id,
        le.currency,
        le.network

) rebuild
    ON rebuild.ledger_account_id = la.id
   AND rebuild.currency = la.currency
   AND rebuild.network = la.network

WHERE ls.subject_code IN ('1002', '5002')
  AND la.network = 'ETHEREUM'

ORDER BY ls.subject_code, la.account_no;
```

这条 SQL 检查的是全历史余额快照，不仅是归集业务的影响。

# **第 6 组：归集异常与账务一致性检查**

## **6.1 检查链上交易是否缺少标准化事件**

```
/* ============================================================
   6.1 检查 ETHEREUM 链上交易是否缺少 blockchain_event
   ============================================================ */

SELECT
    bt.id,
    bt.chain_id,
    bt.tx_hash,
    bt.event_index,
    bt.from_address,
    bt.to_address,
    bt.asset_id,
    bt.amount,
    bt.status,
    bt.created_at

FROM blockchain_transaction bt

LEFT JOIN blockchain_event be
    ON be.chain_id = bt.chain_id
   AND be.tx_hash = bt.tx_hash
   AND be.event_index = bt.event_index

WHERE bt.chain_id = 'ETHEREUM'
  AND be.id IS NULL

ORDER BY bt.id DESC;
```

预期没有结果。

这条检查针对 ETHEREUM 链上的全部交易，不仅限于归集交易。

## **6.2 检查 Gas 已发生但没有对应 Ledger Transaction**

```
/* ============================================================
   6.2 检查 Gas 已发生但没有对应账务记录

   条件：
   1. blockchain_transaction.status = CONFIRMED
   2. gas_fee_amount > 0
   3. 找不到 CHAIN_SWEEP_GAS / GAS_FEE
   ============================================================ */

SELECT
    bt.id,
    bt.chain_id,
    bt.tx_hash,

    bt.asset_id,
    principal_asset.asset_code AS principal_asset,

    bt.amount,

    bt.gas_asset_id,
    gas_asset.asset_code AS gas_asset,
    bt.gas_fee_amount,
    bt.gas_payer_address,

    bt.status,
    bt.created_at

FROM blockchain_transaction bt

LEFT JOIN asset_master principal_asset
    ON principal_asset.id = bt.asset_id

LEFT JOIN asset_master gas_asset
    ON gas_asset.id = bt.gas_asset_id

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CHAIN_SWEEP_GAS'
   AND lt.business_event_type = 'GAS_FEE'
   AND lt.business_no = CONCAT(bt.chain_id, ':', bt.tx_hash)

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'
  AND bt.gas_fee_amount > 0
  AND lt.id IS NULL

ORDER BY bt.id DESC;
```

预期没有结果。

## **6.3 检查没有 Gas 费用却出现 Gas Ledger Transaction**

```
/* ============================================================
   6.3 检查 Gas 为 0，却存在 Gas Ledger Transaction 的情况
   ============================================================ */

SELECT
    bt.chain_id,
    bt.tx_hash,
    bt.gas_fee_amount,

    lt.id AS ledger_transaction_id,
    lt.transaction_no,
    lt.business_no,
    lt.transaction_status

FROM blockchain_transaction bt

JOIN ledger_transaction lt
    ON lt.business_type = 'CHAIN_SWEEP_GAS'
   AND lt.business_event_type = 'GAS_FEE'
   AND lt.business_no = CONCAT(bt.chain_id, ':', bt.tx_hash)

WHERE bt.chain_id = 'ETHEREUM'
  AND COALESCE(bt.gas_fee_amount, 0) = 0

ORDER BY bt.id DESC;
```

预期没有结果。

## **6.4 检查链上 Gas 金额与 Ledger 分录金额是否一致**

```
/* ============================================================
   6.4 检查链上 Gas 金额与 Ledger 分录金额

   5002 借方 = gas_fee_amount
   1002 贷方 = gas_fee_amount
   ============================================================ */

SELECT
    bt.chain_id,
    bt.tx_hash,

    bt.gas_asset_id,
    gas_asset.asset_code AS gas_asset_code,
    bt.gas_fee_amount,

    lt.transaction_no,
    lt.transaction_status,

    COALESCE(entry_check.expense_debit, 0) AS expense_debit,
    COALESCE(entry_check.asset_credit, 0) AS asset_credit,

    COALESCE(entry_check.expense_debit, 0)
      - bt.gas_fee_amount AS expense_difference,

    COALESCE(entry_check.asset_credit, 0)
      - bt.gas_fee_amount AS asset_difference,

    CASE
        WHEN lt.id IS NULL
            THEN 'LEDGER_MISSING'

        WHEN lt.transaction_status = 'REVERSED'
            THEN 'LEDGER_REVERSED'

        WHEN COALESCE(entry_check.expense_debit, 0)
             <> bt.gas_fee_amount
          OR COALESCE(entry_check.asset_credit, 0)
             <> bt.gas_fee_amount
            THEN 'AMOUNT_MISMATCH'

        WHEN lt.transaction_status <> 'POSTED'
            THEN 'TRANSACTION_NOT_POSTED'

        ELSE 'MATCHED'
    END AS check_result

FROM blockchain_transaction bt

LEFT JOIN asset_master gas_asset
    ON gas_asset.id = bt.gas_asset_id

LEFT JOIN ledger_transaction lt
    ON lt.business_type = 'CHAIN_SWEEP_GAS'
   AND lt.business_event_type = 'GAS_FEE'
   AND lt.business_no = CONCAT(bt.chain_id, ':', bt.tx_hash)

LEFT JOIN
(
    SELECT
        le.transaction_id,

        SUM(
            CASE
                WHEN ls.subject_code = '5002'
                 AND le.entry_type = 'DEBIT'
                THEN le.amount
                ELSE 0
            END
        ) AS expense_debit,

        SUM(
            CASE
                WHEN ls.subject_code = '1002'
                 AND le.entry_type = 'CREDIT'
                THEN le.amount
                ELSE 0
            END
        ) AS asset_credit

    FROM ledger_entry le

    JOIN ledger_subject ls
        ON ls.id = le.subject_id

    GROUP BY le.transaction_id

) entry_check
    ON entry_check.transaction_id = lt.id

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'
  AND bt.gas_fee_amount > 0

ORDER BY bt.id DESC;
```

如果状态是 `LEDGER_REVERSED`，需要继续查询冲正交易，不能简单地把原交易判定为未记账。

## **6.5 检查归集交易两端地址是否登记在平台钱包**

```
/* ============================================================
   6.5 查询 ETHEREUM 交易两端地址的登记情况

   归集方法会确保源地址和目标地址登记为平台地址。
   但不能仅凭地址登记推断交易一定是归集。
   ============================================================ */

SELECT
    bt.id,
    bt.chain_id,
    bt.tx_hash,

    bt.from_address,
    wf.id AS from_wallet_address_id,
    wf.address_type AS from_address_type,
    wf.wallet_id AS from_wallet_id,

    bt.to_address,
    wt.id AS to_wallet_address_id,
    wt.address_type AS to_address_type,
    wt.wallet_id AS to_wallet_id,

    CASE
        WHEN wf.id IS NOT NULL
         AND wt.id IS NOT NULL
        THEN 'BOTH_REGISTERED'

        WHEN wf.id IS NULL
         AND wt.id IS NULL
        THEN 'BOTH_NOT_REGISTERED'

        WHEN wf.id IS NULL
        THEN 'FROM_NOT_REGISTERED'

        ELSE 'TO_NOT_REGISTERED'
    END AS check_result

FROM blockchain_transaction bt

LEFT JOIN wallet_address wf
    ON wf.chain_id = bt.chain_id
   AND wf.address = bt.from_address
   AND wf.memo_tag IS NULL

LEFT JOIN wallet_address wt
    ON wt.chain_id = bt.chain_id
   AND wt.address = bt.to_address
   AND wt.memo_tag IS NULL

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'

ORDER BY bt.id DESC;
```

这条查询用于识别两端都登记为平台地址的交易候选记录。不能把所有 `BOTH_NOT_REGISTERED` 记录都判定为归集失败，因为普通提现交易的目标地址可能本来就不是平台地址。

## **6.6 检查 Gas 付款地址是否登记**

```
/* ============================================================
   6.6 检查 Gas 付款地址是否登记为平台地址
   ============================================================ */

SELECT
    bt.chain_id,
    bt.tx_hash,

    bt.gas_asset_id,
    gas_asset.asset_code AS gas_asset_code,

    bt.gas_fee_amount,
    bt.gas_payer_address,

    wa.id AS wallet_address_id,
    wa.wallet_id,
    wa.address_type,

    w.wallet_no,
    w.wallet_type,

    CASE
        WHEN wa.id IS NULL
            THEN 'GAS_ADDRESS_NOT_REGISTERED'
        ELSE 'REGISTERED'
    END AS check_result

FROM blockchain_transaction bt

LEFT JOIN asset_master gas_asset
    ON gas_asset.id = bt.gas_asset_id

LEFT JOIN wallet_address wa
    ON wa.chain_id = bt.chain_id
   AND wa.address = bt.gas_payer_address
   AND wa.memo_tag IS NULL

LEFT JOIN wallet w
    ON w.id = wa.wallet_id

WHERE bt.chain_id = 'ETHEREUM'
  AND bt.status = 'CONFIRMED'
  AND bt.gas_fee_amount > 0

ORDER BY bt.id DESC;
```

## **6.7 检查重复链上交易**

```
/* ============================================================
   6.7 检查 ETHEREUM 链上交易是否存在重复记录

   唯一键：
   (chain_id, tx_hash, event_index)
   ============================================================ */

SELECT
    chain_id,
    tx_hash,
    event_index,
    COUNT(*) AS duplicate_count

FROM blockchain_transaction

WHERE chain_id = 'ETHEREUM'

GROUP BY
    chain_id,
    tx_hash,
    event_index

HAVING COUNT(*) > 1;
```

预期没有结果。数据库已经通过唯一索引限制相同链、相同 Hash、相同事件序号重复写入。

# **九、六组 SQL 的预期结果汇总**

| 查询组                | 正常预期             | 主要异常              |
| ------------------ | ---------------- | ----------------- |
| 1. 归集业务            | 链上交易、事件、地址记录可关联  | 交易或事件缺失           |
| 2. 链上地址余额          | 源地址减少、目标地址增加     | 链上地址余额核算不一致       |
| 3. 用户账户余额          | 归集本金不改变用户余额      | 用户余额意外变化          |
| 4. Funds Operation | 不产生归集用户资金操作和冻结记录 | 出现不符合设计的资金操作      |
| 5. Ledger          | 本金不记账，Gas 产生两条分录 | Gas 漏记、金额不一致、借贷不平 |
| 6. 异常核查            | 无异常记录            | 事件缺失、Gas 漏记、地址未登记 |

## **十、最终资金关系总结**

**归集本金：平台钱包之间的内部划转**

| 用户账户 `account_balance` | 不变 |
| ---------------------- | -- |
| 用户负债 2001 / 2003       | 不变 |
| 平台 1002 资产总额           | 不变 |
| 源地址链上余额                | 减少 |
| 目标地址链上余额               | 增加 |

**Gas 费用：平台承担的网络成本**

| 用户账户余额             | 不变   |
| ------------------ | ---- |
| 用户负债 2001 / 2003   | 不变   |
| 平台 1002 资产科目       | 减少   |
| 平台 5002 费用科目       | 增加   |
| Funds Operation    | 不产生  |
| Ledger Transaction | 产生一笔 |

**最终结论：**

CherryFi 的钱包归集是一种平台自有链上资产的内部位置迁移。归集本金不涉及用户账户余额和用户负债的变化；只有平台支付 Gas 时，才通过 `CHAIN_SWEEP_GAS` 产生 Ledger 交易，借记 5002、贷记 1002。

生产系统还需要特别补充归集批次、归集任务、地址归属和真实链上确认记录，才能形成完整的归集运营与对账闭环。