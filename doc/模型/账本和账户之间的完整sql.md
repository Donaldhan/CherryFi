已确认。下面按照这四组 SQL 方案展开，并以 CherryFi 当前 `main` 分支的 Flyway DDL 为准。

先明确一个重要的实现细节：**CherryFi 的&#x20;**`ledger_account`**&#x20;并没有直接存储&#x20;**`account_id`**&#x20;或&#x20;**`asset_id`**，因此用户资金账户与账本账户之间不是通过外键关联，而是通过账务账户的归属信息、科目、法律实体、币种和网络进行逻辑关联。**

实际表结构中：

- `account_asset` 使用 `account_id + asset_id` 标识账户持有的资产。
- `account_balance` 使用 `account_id + asset_id` 标识余额。
- `ledger_account` 使用 `owner_type + owner_id + subject_id + legal_entity + currency + network` 唯一定位账务账户。
- `ledger_account_balance` 使用 `ledger_account_id + currency + network` 定位账务余额。
- `ledger_subject` 通过 `subject_id` 关联账务账户。

这些字段及唯一索引可以在项目的 V1、V2 迁移脚本中核实。

[image](https://www.google.com/s2/favicons?domain=https://raw.githubusercontent.com\&sz=32)

GitHub+1



**特别说明：** 以下 SQL 按 CherryFi 当前的账户开户约定，将 `ledger_account.owner_id` 对应到 `account.id`，而不是 `account.holder_id`。这是因为项目的账务账户编号约定为 `LA-USER-<accountId>-<assetId>-<科目>`。因此不能把用户主体 ID 直接当成资金账户 ID。

## **一、SQL 1：完整关联查询**

核心查询

目标：从资金账户出发，完整查看账户、账户资产、资产余额、账务账户、会计科目及账务余额。

```
SELECT
    -- 账户主体
    a.id                    AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    a.account_type,
    a.legal_entity_id,
    le.entity_code,

    -- 账户资产
    aa.id                   AS account_asset_id,
    aa.asset_id,
    am.asset_code,
    am.asset_name,
    am.asset_type,
    am.network,

    -- 资金余额
    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance,
    ab.pending_in_balance,
    ab.pending_out_balance,

    -- 账务账户
    la.id                   AS ledger_account_id,
    la.account_no           AS ledger_account_no,
    la.owner_type,
    la.owner_id,
    la.account_type         AS ledger_account_type,
    la.subject_id,

    -- 会计科目
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    -- 账务余额
    lab.debit_total,
    lab.credit_total,

    -- 按科目正常余额方向计算账务余额
    CASE
        WHEN ls.normal_side = 'CREDIT'
            THEN COALESCE(lab.credit_total, 0)
                 - COALESCE(lab.debit_total, 0)
        WHEN ls.normal_side = 'DEBIT'
            THEN COALESCE(lab.debit_total, 0)
                 - COALESCE(lab.credit_total, 0)
        ELSE NULL
    END AS ledger_balance,

    -- 账务余额记录是否存在
    CASE
        WHEN la.id IS NULL THEN 'LEDGER_ACCOUNT_MISSING'
        WHEN lab.ledger_account_id IS NULL THEN 'LEDGER_BALANCE_MISSING'
        ELSE 'EXISTS'
    END AS ledger_status

FROM account a

LEFT JOIN legal_entity le
    ON le.id = a.legal_entity_id

LEFT JOIN account_asset aa
    ON aa.account_id = a.id

LEFT JOIN asset_master am
    ON am.id = aa.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = aa.account_id
   AND ab.asset_id = aa.asset_id

LEFT JOIN ledger_account la
    ON la.owner_type = a.holder_type
   AND la.owner_id = CAST(a.id AS CHAR)
   AND la.legal_entity = le.entity_code
   AND la.currency = am.asset_code
   AND la.network = am.network
   AND la.subject_id IN (2001, 2003)

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

ORDER BY
    a.id,
    am.asset_code,
    am.network,
    ls.subject_code;
```

### **查询结果应该如何理解？**

假设用户账户持有 100 USDT，其中 80 USDT 可用、20 USDT 冻结。

预期结果：

| account_id | asset_code | 科目   | 资金余额         | Ledger 余额 |
| ---------- | ---------- | ---- | ------------ | --------- |
| 10001      | USDT       | 2001 | Available 80 | 80        |
| 10001      | USDT       | 2003 | Frozen 20    | 20        |

注意：这里的 `资金余额` 是同一条 `account_balance` 记录中的不同字段，不是两个独立的资金余额记录。

## **二、SQL 2：用户资金余额与账本余额对账**

核心对账 SQL

目标：以 `account_balance` 为资金侧基准，比较：

- `available_balance` 与 2001 科目余额。
- `frozen_balance` 与 2003 科目余额。
- `total_balance` 与 2001 + 2003 科目余额。

```
SELECT
    a.id AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    le.entity_code,

    aa.asset_id,
    am.asset_code,
    am.network,

    -- 资金账户余额
    COALESCE(ab.total_balance, 0) AS account_total_balance,
    COALESCE(ab.available_balance, 0) AS account_available_balance,
    COALESCE(ab.frozen_balance, 0) AS account_frozen_balance,

    -- Ledger 2001：用户可用资金负债
    COALESCE(
        SUM(
            CASE
                WHEN ls.subject_code = '2001'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                            THEN COALESCE(lab.credit_total, 0)
                                 - COALESCE(lab.debit_total, 0)
                        ELSE COALESCE(lab.debit_total, 0)
                             - COALESCE(lab.credit_total, 0)
                    END
                ELSE 0
            END
        ), 0
    ) AS ledger_available_balance,

    -- Ledger 2003：用户冻结资金负债
    COALESCE(
        SUM(
            CASE
                WHEN ls.subject_code = '2003'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                            THEN COALESCE(lab.credit_total, 0)
                                 - COALESCE(lab.debit_total, 0)
                        ELSE COALESCE(lab.debit_total, 0)
                             - COALESCE(lab.credit_total, 0)
                    END
                ELSE 0
            END
        ), 0
    ) AS ledger_frozen_balance,

    -- 资金总余额与账本总负债
    COALESCE(ab.total_balance, 0)
    -
    COALESCE(
        SUM(
            CASE
                WHEN ls.subject_code IN ('2001', '2003')
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                            THEN COALESCE(lab.credit_total, 0)
                                 - COALESCE(lab.debit_total, 0)
                        ELSE COALESCE(lab.debit_total, 0)
                             - COALESCE(lab.credit_total, 0)
                    END
                ELSE 0
            END
        ), 0
    ) AS total_difference,

    -- 可用余额差异
    COALESCE(ab.available_balance, 0)
    -
    COALESCE(
        SUM(
            CASE
                WHEN ls.subject_code = '2001'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                            THEN COALESCE(lab.credit_total, 0)
                                 - COALESCE(lab.debit_total, 0)
                        ELSE COALESCE(lab.debit_total, 0)
                             - COALESCE(lab.credit_total, 0)
                    END
                ELSE 0
            END
        ), 0
    ) AS available_difference,

    -- 冻结余额差异
    COALESCE(ab.frozen_balance, 0)
    -
    COALESCE(
        SUM(
            CASE
                WHEN ls.subject_code = '2003'
                THEN
                    CASE
                        WHEN ls.normal_side = 'CREDIT'
                            THEN COALESCE(lab.credit_total, 0)
                                 - COALESCE(lab.debit_total, 0)
                        ELSE COALESCE(lab.debit_total, 0)
                             - COALESCE(lab.credit_total, 0)
                    END
                ELSE 0
            END
        ), 0
    ) AS frozen_difference,

    -- 最终对账状态
    CASE
        WHEN ab.account_id IS NULL
            THEN 'ACCOUNT_BALANCE_MISSING'

        WHEN ABS(
            COALESCE(ab.total_balance, 0)
            -
            COALESCE(
                SUM(
                    CASE
                        WHEN ls.subject_code IN ('2001', '2003')
                        THEN
                            CASE
                                WHEN ls.normal_side = 'CREDIT'
                                    THEN COALESCE(lab.credit_total, 0)
                                         - COALESCE(lab.debit_total, 0)
                                ELSE COALESCE(lab.debit_total, 0)
                                     - COALESCE(lab.credit_total, 0)
                            END
                        ELSE 0
                    END
                ), 0
            )
        ) > 0.000000000001
            THEN 'MISMATCH'

        ELSE 'MATCH'
    END AS reconcile_status

FROM account a

JOIN legal_entity le
    ON le.id = a.legal_entity_id

JOIN account_asset aa
    ON aa.account_id = a.id

JOIN asset_master am
    ON am.id = aa.asset_id

LEFT JOIN account_balance ab
    ON ab.account_id = aa.account_id
   AND ab.asset_id = aa.asset_id

LEFT JOIN ledger_account la
    ON la.owner_type = a.holder_type
   AND la.owner_id = CAST(a.id AS CHAR)
   AND la.legal_entity = le.entity_code
   AND la.currency = am.asset_code
   AND la.network = am.network
   AND la.subject_id IN (2001, 2003)

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

GROUP BY
    a.id,
    a.account_no,
    a.holder_type,
    a.holder_id,
    le.entity_code,
    aa.asset_id,
    am.asset_code,
    am.network,
    ab.account_id,
    ab.total_balance,
    ab.available_balance,
    ab.frozen_balance

ORDER BY
    a.id,
    am.asset_code,
    am.network;
```

### **对账口径**

这里的核心公式：

\\[ Available\_{Account}=Balance\_{2001} \\]

\\[ Frozen\_{Account}=Balance\_{2003} \\]

\\[ Total\_{Account}=Balance\_{2001}+Balance\_{2003} \\]

注意两个细节：

1. 这里比较的是账务科目正常余额，而不是简单比较借贷发生额。
2. `pending_in_balance` 和 `pending_out_balance` 不纳入上述用户总余额等式，因为 CherryFi 的 `total_balance` 定义是 `available + frozen`。

另外，这条 SQL 的 `MISMATCH` 判断主要检查总余额差异。实际生产对账建议同时把 `available_difference` 和 `frozen_difference` 纳入状态判断。因为可用与冻结之间可能发生错配，但两者相加后仍然相等。

## **三、SQL 3：账本账户反向检查**

发现孤立数据

前两条 SQL 都从 `account` 出发，即使账本中存在多余数据，也可能查不到。

因此需要反过来，从 `ledger_account` 出发。

目标：

- 查找没有对应资金账户的用户账务账户。
- 查找没有对应账户资产的账务账户。
- 查找法律实体不一致的账务账户。
- 查找 2001、2003 科目下的孤立账户。

```
SELECT
    la.id AS ledger_account_id,
    la.account_no AS ledger_account_no,

    la.owner_type,
    la.owner_id,

    la.subject_id,
    ls.subject_code,
    ls.subject_name,

    la.legal_entity,
    la.currency,
    la.network,

    a.id AS account_id,
    a.account_no,
    a.holder_type,
    a.holder_id,

    aa.id AS account_asset_id,
    am.id AS asset_id,
    am.asset_code,
    am.network AS asset_network,

    lab.debit_total,
    lab.credit_total,

    CASE
        WHEN a.id IS NULL
            THEN 'ACCOUNT_MISSING'

        WHEN le.id IS NULL
            THEN 'LEGAL_ENTITY_MISSING'

        WHEN aa.id IS NULL
            THEN 'ACCOUNT_ASSET_MISSING'

        WHEN am.id IS NULL
            THEN 'ASSET_MASTER_MISSING'

        WHEN la.legal_entity <> le.entity_code
            THEN 'LEGAL_ENTITY_MISMATCH'

        WHEN la.currency <> am.asset_code
          OR la.network <> am.network
            THEN 'ASSET_MISMATCH'

        ELSE 'MATCH'
    END AS check_status

FROM ledger_account la

LEFT JOIN ledger_subject ls
    ON ls.id = la.subject_id

LEFT JOIN account a
    ON a.id = CAST(la.owner_id AS UNSIGNED)
   AND a.holder_type = la.owner_type

LEFT JOIN legal_entity le
    ON le.id = a.legal_entity_id

LEFT JOIN account_asset aa
    ON aa.account_id = a.id

LEFT JOIN asset_master am
    ON am.id = aa.asset_id
   AND am.asset_code = la.currency
   AND am.network = la.network

LEFT JOIN ledger_account_balance lab
    ON lab.ledger_account_id = la.id
   AND lab.currency = la.currency
   AND lab.network = la.network

WHERE la.owner_type IN ('USER', 'ORGANIZATION')
  AND ls.subject_code IN ('2001', '2003')

ORDER BY
    la.owner_type,
    la.owner_id,
    la.subject_id,
    la.currency,
    la.network;
```

**注意：** 这条 SQL 假定 `owner_id` 保存的是数字型 `account.id` 的字符串形式。如果实际数据中存在非数字值，MySQL 的 `CAST(... AS UNSIGNED)` 会有转换风险。对于当前约定的数据可以使用；生产环境最好统一为可安全关联的账户 ID 格式。

如果你想只看异常记录，可以在外层增加：

```
WHERE check_status <> 'MATCH'
```

这里不能直接在当前 SQL 的同一层使用 `check_status` 别名，需要再套一层子查询。

## **四、SQL 4：科目维度汇总**

账本科目汇总

目标：从 Ledger 角度，按法律实体、会计科目、币种、网络汇总账务余额。

它主要用于：

- 查看每个科目的借贷累计发生额。
- 计算每个科目的正常余额。
- 汇总用户可用负债和冻结负债。
- 检查不同科目之间的余额分布。
- 为后续总账、试算平衡提供基础数据。

```
SELECT
    la.legal_entity,

    ls.id AS subject_id,
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,

    lab.currency,
    lab.network,

    COUNT(DISTINCT la.id) AS ledger_account_count,

    SUM(lab.debit_total) AS debit_total,
    SUM(lab.credit_total) AS credit_total,

    CASE
        WHEN ls.normal_side = 'DEBIT'
            THEN SUM(lab.debit_total) - SUM(lab.credit_total)

        WHEN ls.normal_side = 'CREDIT'
            THEN SUM(lab.credit_total) - SUM(lab.debit_total)

        ELSE NULL
    END AS subject_balance

FROM ledger_account_balance lab

JOIN ledger_account la
    ON la.id = lab.ledger_account_id

JOIN ledger_subject ls
    ON ls.id = la.subject_id

GROUP BY
    la.legal_entity,
    ls.id,
    ls.subject_code,
    ls.subject_name,
    ls.subject_type,
    ls.normal_side,
    lab.currency,
    lab.network

ORDER BY
    la.legal_entity,
    ls.subject_code,
    lab.currency,
    lab.network;
```

例如，用户负债科目可能得到：

| 科目   | 币种   | 借方累计 | 贷方累计 | 正常余额 |
| ---- | ---- | ---- | ---- | ---- |
| 2001 | USDT | 100  | 1000 | 900  |
| 2003 | USDT | 200  | 500  | 300  |
| 2001 | USD  | 50   | 800  | 750  |
| 2003 | USD  | 100  | 200  | 100  |

这里的 USDT 用户总负债就是：

\\[ 900+300=1200\ USDT \\]

注意，不能把 USDT 和 USD 的余额直接相加。

## **五、四组 SQL 的职责和使用关系**

**SQL 1：完整关联查询**

账户关系

从资金账户出发，展示账户、资产、余额、账务账户、科目和账务余额。

**SQL 2：用户资金对账**

金额一致性

验证账户的可用、冻结、总余额是否与 2001、2003 两个负债科目一致。

**SQL 3：账本账户反向检查**

孤立数据

从账本反向检查资金账户和资产是否存在，防止只查资金侧遗漏异常。

**SQL 4：科目维度汇总**

总账视角

从科目维度查看各币种、网络和法律实体的账务累计及正常余额。

## **六、需要特别注意的三个设计问题**

### **1.&#x20;**`ledger_account`**&#x20;不能简单地等同于&#x20;**`account`

从 CherryFi 的设计来看：

```
account
  一个资金账户
      |
      +---- account_asset (USDT)
      |         |
      |         +---- account_balance
      |
      +---- ledger_account (2001)
      |
      +---- ledger_account (2003)
```

同一个资金账户、同一种资产，至少需要对应两个用户负债账务账户。

### **2. 2001、2003 是用户负债明细，不是用户资产**

这两个科目都是贷方正常余额。

- 2001：平台欠用户的可用资金。
- 2003：平台欠用户的冻结资金。

冻结操作是：

```
借：2001 用户可用资金负债
贷：2003 用户冻结资金负债
```

所以冻结不会改变用户总负债，只会改变可用和冻结的分布。

### **3. 当前 SQL 比较的是实时余额，不是历史时点余额**

上述四条 SQL 直接读取当前的 `account_balance` 和 `ledger_account_balance`。

如果线上持续发生账务变化，那么两张表必须在同一一致性读取视图下进行比较，或者使用之前讨论的同水位快照。否则可能产生短暂的假差异。

此外，SQL 2 中的 `ABS` 容差仅用于示例，实际容差应根据资产最小精度 `asset_master.decimals` 确定。

**我的建议：** 先执行 SQL 1，检查实际数据中 `owner_type`、`owner_id`、`currency`、`network` 与账户资产的对应关系是否符合约定。确认关联关系正确后，再执行 SQL 2 和 SQL 3。SQL 4 则用于科目层面的总体核查。

这四条 SQL 都是只读查询，不会修改资金余额、账务分录或账务快照。