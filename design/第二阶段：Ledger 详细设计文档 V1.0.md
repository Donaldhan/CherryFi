# **Ledger 详细设计文档 V1.0**

第二份独立详细设计文档｜核心账务、复式记账、MySQL 持久化、故障恢复与多维对账

## **1. 设计目标与核心原则**

Ledger 是支付平台的**权威账务系统**，负责记录每一笔资金的来源、去向、归属和变化。它不仅要回答“用户现在有多少钱”，还必须能够回答：

- 这笔钱从哪里来，转移到了哪里？
- 某个用户的余额为什么发生变化？
- 一笔支付、退款、兑换或银行卡消费，是否完整记账？
- 账务记录是否存在重复、遗漏、借贷不平或余额不一致？
- MySQL 主库故障、服务宕机、Kafka 重复投递后，如何恢复到正确状态？

本设计重点解决四件事：

1. **数据模型**：建立不可随意修改的复式账簿，以及可重建的余额投影。
2. **记账事务**：保证同一笔业务只记一次、每笔分录借贷平衡、账务与余额原子更新。
3. **故障恢复**：解决数据库提交、主从复制、服务崩溃、消息重复、故障切换等问题。
4. **自动对账**：从业务订单、Ledger、Account、银行、支付渠道和链上数据多个维度发现差错。

### **1.1 Ledger 与 Account、Funds 的边界**

| 模块             | 核心职责                | 数据定位      |
| -------------- | ------------------- | --------- |
| Account        | 用户、商户、平台账户及资产账户管理   | 账户主数据     |
| Funds          | 冻结、解冻、扣款、转账、可用余额控制  | 资金操作与余额控制 |
| Ledger         | 复式记账、科目、借贷分录、账务余额   | 权威账务记录    |
| Payment        | 入金、出金、退款、支付状态机      | 业务订单      |
| Treasury       | 银行账户、链上钱包、平台资金头寸    | 外部资产与资金头寸 |
| Reconciliation | 业务、账务、账户、银行、链上及渠道核对 | 差异发现与处理   |

需要特别明确：

- Ledger 的 `ledger_entry` 是不可变的账务事实。
- `ledger_account_balance` 是 Ledger 根据已过账分录维护的余额快照，可以通过分录重建。
- Account 的用户余额是面向业务查询和资金控制的余额视图。
- Redis 只能用于缓存或非权威查询，不能成为账务余额的唯一依据。
- 任何资金操作都不能只更新 Account 或只更新 Ledger 后就宣告成功。

**核心原则：先保证账务事实完整、唯一、平衡，再维护余额视图。**

### **1.2 本设计的事务边界**

推荐第一阶段将 Ledger、Account Balance、Funds 操作记录放在同一个 MySQL 事务边界内，至少保证一次资金操作的核心数据能够原子提交。

如果未来 Ledger、Account、Funds 拆分到不同数据库，则不能再依赖一个本地事务完成全部操作，必须采用明确的跨服务状态机、Outbox、幂等消费和补偿恢复机制。

本文先按**同库事务方案**设计，以便把资金正确性做实。

## **2. 账务模型：复式记账**

### **2.1 为什么必须使用复式记账**

以用户通过银行转入 1,000 USD 为例：

平台收到银行资金，同时产生对用户的资金负债。

| 科目     | 借方        | 贷方        |
| ------ | --------- | --------- |
| 平台银行存款 | 1,000 USD | 0         |
| 用户资金负债 | 0         | 1,000 USD |
| 合计     | 1,000 USD | 1,000 USD |

用户使用 100 USD 消费：

| 科目     | 借方      | 贷方      |
| ------ | ------- | ------- |
| 用户资金负债 | 100 USD | 0       |
| 商户应付款  | 0       | 100 USD |
| 合计     | 100 USD | 100 USD |

每一笔交易必须满足：

\\[ \sum Debit(currency)=\sum Credit(currency) \\]

注意：必须**按币种分别平衡**。不能把 100 USD 借方和 100 USDT 贷方视为平衡。

### **2.2 科目体系设计**

建议采用四级科目体系：

- 一级：资产、负债、权益、收入、费用。
- 二级：银行存款、客户资金负债、渠道应收、手续费收入等。
- 三级：按法律实体、渠道、业务线或资金用途拆分。
- 明细账户：用户、商户、平台或外部机构对应的具体账务账户。

常见科目示例：

| 科目编码 | 科目名称     | 类型        | 正常余额方向 |
| ---- | -------- | --------- | ------ |
| 1001 | 银行存款     | ASSET     | DEBIT  |
| 1002 | 链上钱包资产   | ASSET     | DEBIT  |
| 1101 | 支付渠道应收   | ASSET     | DEBIT  |
| 2001 | 用户资金负债   | LIABILITY | CREDIT |
| 2002 | 商户待结算负债  | LIABILITY | CREDIT |
| 2003 | 用户冻结资金负债 | LIABILITY | CREDIT |
| 2101 | 退款待支付负债  | LIABILITY | CREDIT |
| 4001 | 兑换收入     | REVENUE   | CREDIT |
| 5001 | 支付手续费支出  | EXPENSE   | DEBIT  |
| 5002 | 链上网络手续费  | EXPENSE   | DEBIT  |

科目体系需要区分：

- **会计科目**：描述资产、负债、收入、费用。
- **账务账户**：具体到某个用户、商户、银行账户或平台账户。
- **业务账户**：Account 模块中的用户资金账户、卡账户等。

例如，用户的 USD Funding Account 可以映射到 Ledger 的“用户资金负债”科目下一个具体的明细账务账户。

冻结资金不一定意味着会计上产生新的负债。它通常是用户负债的可用性分类。可以采用同一负债科目下的余额状态维度，或者采用独立的冻结负债明细科目，但必须避免把冻结与可用重复计算。

## **3. MySQL 核心表结构**

### **3.1 数据模型关系**

Ledger 核心由五类数据组成：

**ledger_transaction**

一次完整的业务记账事件：充值、提现、消费、退款、兑换等

**ledger_entry**

复式分录：每笔交易至少两条分录，按币种借贷平衡

**ledger_account_balance**

科目余额快照：根据已过账分录原子更新，可重建

**ledger_account**

账务账户与科目映射

**ledger_outbox**

账务提交后的可靠事件发布

### **3.2 设计约定**

以下 SQL 采用 MySQL 5.7/8.0 均可使用的基础语法，避免依赖 MySQL 8 才支持的特性。

- 金额使用 `DECIMAL(36,18)`，不使用 `FLOAT`、`DOUBLE`。
- 所有金额字段均存正数，借贷方向由 `entry_type` 区分。
- 币种、网络和法律实体是账务维度，不能随意省略。
- 时间统一使用 UTC。
- 核心表使用 InnoDB。
- `id` 使用应用侧生成的全局唯一 ID（如 Snowflake），避免依赖自增 ID 作为业务幂等键。
- 所有业务唯一键必须有数据库唯一约束，不能只依赖 Java 层判断。

### **3.3 科目表：ledger_subject**

```
CREATE TABLE ledger_subject (
    id                  BIGINT NOT NULL,
    subject_code        VARCHAR(64) NOT NULL,
    subject_name        VARCHAR(128) NOT NULL,

    parent_id           BIGINT DEFAULT NULL,
    subject_level       TINYINT NOT NULL,

    subject_type        VARCHAR(16) NOT NULL,
    normal_side         VARCHAR(8) NOT NULL,

    currency_mode       VARCHAR(16) NOT NULL DEFAULT 'MULTI',

    status              VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',

    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_subject_code (subject_code),
    KEY idx_parent_id (parent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

字段说明：

| 字段              | 含义                                             |
| --------------- | ---------------------------------------------- |
| `subject_type`  | ASSET / LIABILITY / EQUITY / REVENUE / EXPENSE |
| `normal_side`   | DEBIT / CREDIT                                 |
| `currency_mode` | MULTI / SINGLE                                 |
| `parent_id`     | 上级科目                                           |

科目一旦被正式使用，不建议直接修改其类型或正常余额方向。需要调整时，采用新科目、科目映射和调整分录。

### **3.4 账务账户表：ledger_account**

一个科目可以对应多个明细账务账户。例如“用户资金负债”科目下，可以有用户 A、用户 B 各自的明细账务账户。

```
CREATE TABLE ledger_account (
    id                  BIGINT NOT NULL,

    account_no          VARCHAR(64) NOT NULL,
    subject_id          BIGINT NOT NULL,

    owner_type          VARCHAR(32) NOT NULL,
    owner_id            VARCHAR(64) NOT NULL,

    account_type        VARCHAR(32) NOT NULL,

    legal_entity        VARCHAR(64) NOT NULL,

    currency            VARCHAR(16) NOT NULL,
    network             VARCHAR(32) NOT NULL DEFAULT '',

    status              VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',

    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_account_no (account_no),

    UNIQUE KEY uk_owner_subject_asset (
        owner_type,
        owner_id,
        subject_id,
        legal_entity,
        currency,
        network
    ),

    KEY idx_subject_id (subject_id),
    KEY idx_owner (owner_type, owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

示例：

| account_no         | owner_type | owner_id | 科目     | 币种  |
| ------------------ | ---------- | -------- | ------ | --- |
| LA-USER-1001-USD   | USER       | 1001     | 用户资金负债 | USD |
| LA-USER-1002-USD   | USER       | 1002     | 用户资金负债 | USD |
| LA-BANK-001-USD    | PLATFORM   | BANK001  | 银行存款   | USD |
| LA-CHANNEL-001-USD | CHANNEL    | PSP001   | 支付渠道应收 | USD |

`network` 用于区分不同链上的同名资产，例如 USDT-ERC20 与 USDT-TRC20。更完整的资产标识可以使用 `asset_id` 外键关联 Account/Asset 模块的统一资产主数据；上面的 `currency + network` 是便于阅读的简化实现。

### **3.5 账务交易主表：ledger_transaction**

这是每次记账的主记录。

```
CREATE TABLE ledger_transaction (
    id                  BIGINT NOT NULL,

    transaction_no      VARCHAR(64) NOT NULL,

    business_type       VARCHAR(32) NOT NULL,
    business_no         VARCHAR(64) NOT NULL,

    idempotency_key     VARCHAR(128) NOT NULL,

    transaction_type    VARCHAR(32) NOT NULL,

    legal_entity        VARCHAR(64) NOT NULL,

    currency            VARCHAR(16) DEFAULT NULL,

    transaction_status  VARCHAR(16) NOT NULL,

    reversal_of         BIGINT DEFAULT NULL,

    description         VARCHAR(512) DEFAULT NULL,

    business_time       DATETIME(3) DEFAULT NULL,
    posted_at           DATETIME(3) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_transaction_no (transaction_no),

    UNIQUE KEY uk_business (
        legal_entity,
        business_type,
        business_no
    ),

    UNIQUE KEY uk_idempotency (
        legal_entity,
        idempotency_key
    ),

    KEY idx_status_created (transaction_status, created_at),
    KEY idx_reversal_of (reversal_of)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

关键字段：

- `business_type + business_no`：保证一笔业务只能成功生成一笔对应账务交易。
- `idempotency_key`：防止上游重复请求导致重复记账。
- `reversal_of`：标记被冲正的原始账务交易。
- `transaction_status`：建议使用 `POSTED`、`REVERSED` 等状态。不要将一个已经提交但尚未完成的“半成品交易”暴露为正式账务。

注意：一笔业务可能合法地产生多笔账务事件，例如一笔提现先记冻结、后记实际扣款、再记手续费。因此业务唯一键应区分业务事件粒度，必要时增加 `business_event_type`，而不是简单地把整个 Payment Order 限定为只能有一笔 Ledger Transaction。

### **3.6 账务分录表：ledger_entry**

这是最重要的明细表，记录每一笔借贷变化。

```
CREATE TABLE ledger_entry (
    id                  BIGINT NOT NULL,

    transaction_id      BIGINT NOT NULL,
    transaction_no      VARCHAR(64) NOT NULL,

    line_no             INT NOT NULL,

    ledger_account_id   BIGINT NOT NULL,
    subject_id          BIGINT NOT NULL,

    currency            VARCHAR(16) NOT NULL,
    network             VARCHAR(32) NOT NULL DEFAULT '',

    entry_type          VARCHAR(8) NOT NULL,

    amount              DECIMAL(36,18) NOT NULL,

    business_type       VARCHAR(32) NOT NULL,
    business_no         VARCHAR(64) NOT NULL,

    legal_entity        VARCHAR(64) NOT NULL,

    description         VARCHAR(512) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_transaction_line (
        transaction_id,
        line_no
    ),

    KEY idx_account_time (
        ledger_account_id,
        created_at,
        id
    ),

    KEY idx_business (
        business_type,
        business_no
    ),

    KEY idx_transaction (transaction_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

`entry_type` 只能是 `DEBIT` 或 `CREDIT`，`amount` 必须大于零。MySQL 5.7 对 `CHECK` 约束不能作为可靠的业务校验手段，因此必须在应用层校验，并通过数据库权限和数据审计保护核心数据。

**重要：账务分录不能 UPDATE 或 DELETE。** 发生错误时，新增一笔冲正交易，再生成正确的交易。

### **3.7 账务余额表：ledger_account_balance**

余额表是分录的汇总快照，不是不可恢复的唯一事实来源。

建议同时存借方累计额和贷方累计额，避免将不同正常余额方向的科目混在一起处理。

```
CREATE TABLE ledger_account_balance (
    ledger_account_id   BIGINT NOT NULL,

    currency            VARCHAR(16) NOT NULL,
    network             VARCHAR(32) NOT NULL DEFAULT '',

    debit_total         DECIMAL(36,18) NOT NULL DEFAULT 0,
    credit_total        DECIMAL(36,18) NOT NULL DEFAULT 0,

    version             BIGINT NOT NULL DEFAULT 0,

    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (
        ledger_account_id,
        currency,
        network
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

余额计算：

- 资产、费用类科目：`debit_total - credit_total`
- 负债、权益、收入类科目：`credit_total - debit_total`

例如，用户资金负债科目属于负债类：

| 项目     | 金额    |
| ------ | ----- |
| 借方累计   | 200   |
| 贷方累计   | 1,000 |
| 账面负债余额 | 800   |

这里的 800 USD 表示平台对该用户的账面负债，而不是平台银行账户中实际持有的 800 USD。

### **3.8 Outbox 表：ledger_outbox**

账务成功提交后，通常还需要通知 Account、Payment、Funds、Reconciliation 等模块。不能在数据库事务提交后简单地调用 Kafka 发送消息，否则服务可能在提交后、发消息前宕机。

```
CREATE TABLE ledger_outbox (
    id                  BIGINT NOT NULL,

    event_id            VARCHAR(64) NOT NULL,
    aggregate_type      VARCHAR(32) NOT NULL,
    aggregate_id        VARCHAR(64) NOT NULL,

    event_type          VARCHAR(64) NOT NULL,
    payload             JSON NOT NULL,

    publish_status      VARCHAR(16) NOT NULL DEFAULT 'NEW',

    retry_count         INT NOT NULL DEFAULT 0,
    next_retry_at       DATETIME(3) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,
    published_at        DATETIME(3) DEFAULT NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_event_id (event_id),

    KEY idx_publish_status (
        publish_status,
        next_retry_at,
        id
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

Outbox 事件发布成功不等于下游业务处理成功。下游必须保存消费幂等记录，并支持重试和状态恢复。

### **3.9 表结构还需要补充的生产能力**

上面是核心最小模型。真正上线前，还需要增加：

- `ledger_period`：账期、关账状态和禁止回写的会计期间。
- `ledger_posting_batch`：批量过账、批次追踪和批次平衡。
- `ledger_reversal_relation`：原交易、冲正交易及冲正原因。
- `ledger_idempotency_record`：保存幂等请求指纹和处理结果，避免同一幂等键被不同金额的请求复用。
- `ledger_reconciliation_task`、`ledger_reconciliation_difference`：对账任务和差异明细。
- 归档、分区和审计机制：针对大规模分录表，按账期或时间分区需要结合 MySQL 外键、唯一键和查询模式评估。

## **4. 记账事务设计**

### **4.1 一笔账务交易的完整执行流程**

1. **接收记账请求**

   校验业务编号、幂等键、币种、金额、法律实体和分录内容。
2. **开启 MySQL 事务**

   查询幂等记录，检查业务唯一键，锁定涉及的余额行。
3. **生成分录并校验**

   每种币种分别校验借贷合计相等，所有金额必须大于零。
4. **写入账务主表和分录**

   插入 `ledger_transaction` 和 `ledger_entry`。
5. **更新余额快照**

   原子更新 `ledger_account_balance`，同步更新同库的 Account/Funds 相关状态（若该业务事务需要）。
6. **写入 Outbox**

   记录账务已过账事件。
7. **提交事务**

   只有数据库事务成功提交，才能向调用方返回账务成功。

### **4.2 记账请求示例**

用户通过银行成功入金 1,000 USD。

```
{
  "businessType": "DEPOSIT",
  "businessNo": "DEP202612090001",
  "idempotencyKey": "DEPOSIT:DEP202612090001:POST",
  "transactionType": "DEPOSIT",
  "legalEntity": "US_ENTITY",
  "entries": [
    {
      "accountNo": "LA-CHANNEL-001-USD",
      "currency": "USD",
      "entryType": "DEBIT",
      "amount": "1000.00"
    },
    {
      "accountNo": "LA-USER-1001-USD",
      "currency": "USD",
      "entryType": "CREDIT",
      "amount": "1000.00"
    }
  ]
}
```

这表示平台确认收到 1,000 USD 的渠道资金应收，并确认对用户承担 1,000 USD 的资金负债。

但要注意：如果银行通知只代表付款已发起，尚未达到可入账条件，则应先记录在途或待确认状态，不应该直接将用户资金记入可用余额。

### **4.3 借贷平衡校验**

在 Java 服务中，记账请求进入数据库事务之前，必须完成分币种平衡检查。

```
Map<String, BigDecimal> debitMap = new HashMap<>();
Map<String, BigDecimal> creditMap = new HashMap<>();

for (LedgerEntryRequest entry : entries) {
    if (entry.getAmount() == null
            || entry.getAmount().signum() <= 0) {
        throw new IllegalArgumentException("invalid amount");
    }

    String currency = entry.getCurrency();

    if ("DEBIT".equals(entry.getEntryType())) {
        debitMap.merge(
            currency,
            entry.getAmount(),
            BigDecimal::add
        );
    } else if ("CREDIT".equals(entry.getEntryType())) {
        creditMap.merge(
            currency,
            entry.getAmount(),
            BigDecimal::add
        );
    } else {
        throw new IllegalArgumentException("invalid entry type");
    }
}

Set<String> currencies = new HashSet<>();
currencies.addAll(debitMap.keySet());
currencies.addAll(creditMap.keySet());

for (String currency : currencies) {
    BigDecimal debit = debitMap.getOrDefault(
        currency, BigDecimal.ZERO
    );

    BigDecimal credit = creditMap.getOrDefault(
        currency, BigDecimal.ZERO
    );

    if (debit.compareTo(credit) != 0) {
        throw new IllegalArgumentException(
            "ledger not balanced: " + currency
        );
    }
}
```

这只是业务层第一道校验。建议在事务提交前再次从数据库实际写入的分录汇总校验一次，避免组装、转换或持久化过程中的错误。

### **4.4 余额更新**

假设某个账务账户收到 1,000 USD 贷方分录：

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
VALUES (
    10001,
    'USD',
    '',
    0,
    1000,
    0,
    NOW(3)
)
ON DUPLICATE KEY UPDATE
    credit_total = credit_total + 1000,
    version = version + 1,
    updated_at = NOW(3);
```

生产代码不能直接把固定的 1,000 写在 SQL 中，而应该使用参数绑定，并由记账服务根据分录方向批量汇总后更新。

对于一笔交易涉及同一账务账户的多条分录，先在内存按账户、币种、网络、借贷方向聚合，再批量更新，减少锁竞争。

### **4.5 记账事务伪代码**

```
@Transactional(rollbackFor = Exception.class)
public LedgerResult post(LedgerRequest request) {

    // 1. 参数校验
    validateRequest(request);

    // 2. 分币种借贷平衡校验
    validateBalanced(request.getEntries());

    // 3. 幂等检查
    LedgerTransaction existing =
        transactionMapper.findByBusinessKey(
            request.getLegalEntity(),
            request.getBusinessType(),
            request.getBusinessNo()
        );

    if (existing != null) {
        validateSameRequest(existing, request);
        return buildResult(existing);
    }

    // 4. 获取所有账务账户
    List<LedgerAccount> accounts =
        accountMapper.findAccounts(request.getEntries());

    validateAccounts(accounts, request);

    // 5. 按固定顺序锁定余额行
    balanceMapper.lockBalances(
        sortedBalanceKeys(request)
    );

    // 6. 插入交易主表
    LedgerTransaction transaction =
        transactionMapper.insert(request);

    // 7. 插入分录
    entryMapper.batchInsert(
        transaction.getId(),
        request.getEntries()
    );

    // 8. 更新账务余额
    balanceMapper.applyEntries(
        aggregateEntries(request.getEntries())
    );

    // 9. 更新同事务内的 Account/Funds 余额及操作状态
    accountBalanceMapper.applyIfRequired(request);
    fundsOperationMapper.markLedgerPosted(request);

    // 10. 写 Outbox
    outboxMapper.insert(
        buildLedgerPostedEvent(transaction)
    );

    return buildResult(transaction);
}
```

注意几个实现细节：

1. 业务唯一键必须有数据库唯一索引。并发请求可能同时通过应用层幂等查询，最终仍要依赖唯一约束兜底。
2. 唯一键冲突时，应回滚当前事务，再读取已存在的交易并比对请求指纹。不能把不同金额的请求误认为同一笔成功请求。
3. `lockBalances` 必须按固定顺序锁定多行，降低死锁概率。
4. 余额表更新、分录插入和账务主表插入必须在同一事务内。
5. 数据库提交失败或超时，调用方不能假定失败。应使用相同幂等键查询交易结果。

### **4.6 同一事务中的 Account 与 Ledger**

这里需要区分两个场景。

**场景 A：同库同事务**

```
BEGIN
  更新 Account Balance
  更新 Funds Operation
  插入 Ledger Transaction
  插入 Ledger Entry
  更新 Ledger Balance
  插入 Outbox
COMMIT
```

任何一步失败，整个事务回滚。这是第一阶段最简单、最容易保证一致性的实现。

**场景 B：Account 与 Ledger 分库**

```
Funds Operation
      |
      v
Ledger Posting
      |
      v
Ledger Commit
      |
      v
Outbox Event
      |
      v
Account Projection Update
```

此时 Ledger 提交成功、Account 更新失败是允许出现的中间状态，但不能丢失，必须依靠 Outbox 重试和投影重建恢复。

如果 Account 余额还承担并发扣款的可用资金校验职责，就不能让它长期落后于 Ledger。需要额外设计资金预留、账户分片顺序处理或集中式资金事务边界，不能简单地把异步 Account Projection 当作实时扣款依据。

## **5. 典型业务的复式记账模板**

这一部分是 Ledger 能否覆盖整个支付平台的关键。建议采用**业务事件 → 记账模板 → 具体分录**的方式，不允许各业务模块自由拼装任意科目。

### **5.1 法币入金**

用户通过 ACH 向平台入金 1,000 USD，银行资金已达到平台允许入账的确认条件。

| 科目     | 借贷     | 金额    |
| ------ | ------ | ----- |
| 支付渠道应收 | DEBIT  | 1,000 |
| 用户资金负债 | CREDIT | 1,000 |

如果渠道已经实际结算到银行账户，则可根据真实资金路径借记银行存款，而不是继续保留渠道应收。

如果 ACH 尚有退回风险，业务策略可以先将入金记为待确认资金、限制可用性；不能因为收到一条支付成功通知就把它当作不可撤销的现金。

### **5.2 用户资金冻结**

用户发起 100 USD 提现，先冻结 100 USD。

这里有两种实现方式：

- **方式一：仅在 Funds/Account 记录冻结**。Ledger 不产生正式会计分录，因为用户负债总额没有变化。
- **方式二：采用冻结明细科目**。在用户可用负债与用户冻结负债之间做内部重分类。

如果采用方式二：

| 科目       | 借贷     | 金额  |
| -------- | ------ | --- |
| 用户可用资金负债 | DEBIT  | 100 |
| 用户冻结资金负债 | CREDIT | 100 |

这种做法便于独立核对冻结负债，但要确保可用负债和冻结负债之和仍然等于用户总负债。

建议在业务层明确选择一种模式，不能既在 Account 里减少可用余额、又在 Ledger 里重复减少用户总负债。

### **5.3 用户提现成功**

假设冻结的 100 USD 最终支付成功，平台银行账户实际支付 100 USD：

| 科目       | 借贷     | 金额  |
| -------- | ------ | --- |
| 用户冻结资金负债 | DEBIT  | 100 |
| 银行存款     | CREDIT | 100 |

如果此前没有采用冻结明细科目，则应借记用户资金负债。

### **5.4 用户提现失败**

如果外部渠道明确确认提现失败：

采用冻结明细科目时：

| 科目       | 借贷     | 金额  |
| -------- | ------ | --- |
| 用户冻结资金负债 | DEBIT  | 100 |
| 用户可用资金负债 | CREDIT | 100 |

这是一笔解冻的重分类分录。

如果仅在 Funds 中冻结，失败时只需在资金账户中释放冻结金额，不必生成会计分录。

**特别注意：渠道超时不等于提现失败。** 如果渠道实际已经付款但回调丢失，贸然解冻会造成用户资金重复支出。必须先查询渠道最终状态或进入人工核实。

### **5.5 银行卡消费**

用户银行卡授权 100 USD：

- Account/Funds 冻结 100 USD。
- 如果采用冻结明细科目，可做可用负债转冻结负债的重分类。
- 不应仅因为授权成功就确认最终商户清算金额。

最终清算金额为 95 USD：

| 科目       | 借贷     | 金额 |
| -------- | ------ | -- |
| 用户冻结资金负债 | DEBIT  | 95 |
| 商户待结算负债  | CREDIT | 95 |

剩余 5 USD 释放：

| 科目       | 借贷     | 金额 |
| -------- | ------ | -- |
| 用户冻结资金负债 | DEBIT  | 5  |
| 用户可用资金负债 | CREDIT | 5  |

如果原授权为 100 USD，最终清算为 105 USD，则必须处理 5 USD 的额外授权、可用余额不足策略或卡组织允许的特殊清算规则，不能让清算简单突破账户资金控制。

### **5.6 退款**

商户或平台确认向用户退回 20 USD：

| 科目             | 借贷     | 金额 |
| -------------- | ------ | -- |
| 商户待结算负债 / 商户应收 | DEBIT  | 20 |
| 用户资金负债         | CREDIT | 20 |

具体借记哪一个科目，取决于退款资金由谁承担、原清算是否已经完成，以及商户结算款是否已支付。

退款是一个新的业务事件，必须有独立的退款订单号和账务交易号，不能直接修改原消费分录。

### **5.7 法币与稳定币兑换**

用户用 1,000 USD 兑换 1,000 USDC。

必须按币种分别平衡，不能直接把 USD 借方与 USDC 贷方放在同一笔分录中当作平衡。

USD 账簿：

| 科目                 | 借贷     | 金额    |
| ------------------ | ------ | ----- |
| 用户 USD 资金负债        | DEBIT  | 1,000 |
| 平台 USD 库存 / 兑换清算科目 | CREDIT | 1,000 |

USDC 账簿：

| 科目                  | 借贷     | 金额    |
| ------------------- | ------ | ----- |
| 平台 USDC 库存 / 兑换清算科目 | DEBIT  | 1,000 |
| 用户 USDC 资金负债        | CREDIT | 1,000 |

这两组分录必须属于同一个兑换业务事件，并通过 `business_no` 或统一 `exchange_order_no` 关联。汇率、报价、手续费、交易对手和成交数量还需要作为业务审计信息持久化。

如果兑换由外部做市商执行，则还要把做市商应收应付和结算状态纳入记账模板，不能假设平台库存一定已经同步交割。

## **6. MySQL 主从架构与账务一致性**

这是账务系统最容易被误解的部分：

**MySQL 主从复制解决的是数据复制与可用性问题，不会自动保证业务账务正确，也不能单独证明已确认交易在故障切换后绝不丢失。**

### **6.1 推荐的数据库部署结构**

**Ledger Primary（主库）**

唯一写入口｜事务提交｜账务权威读取

Binlog / GTID 复制

**Replica 1**

只读查询、报表

**Replica 2**

备份、灾备候选

建议配合独立备份、Binlog 归档、故障切换仲裁和旧主隔离机制。

核心要求：

1. 所有账务写入只能进入当前主库。
2. 扣款、冻结、余额校验等强一致读必须访问主库，或访问有严格一致性保证的同一事务数据。
3. 从库只用于允许延迟的查询、报表和分析。
4. 从库延迟不能被业务误认为余额已经更新。
5. 主库故障切换必须防止旧主重新接受写入，即避免双主脑裂。
6. 备份和 Binlog 必须能够支持指定时间点恢复。

### **6.2 MySQL 关键持久化配置**

核心配置建议：

```
[mysqld]

# InnoDB 数据持久化
innodb_flush_log_at_trx_commit = 1

# Binlog 每次提交同步到磁盘
sync_binlog = 1

# 开启 GTID
gtid_mode = ON
enforce_gtid_consistency = ON

# 建议使用 ROW 格式
binlog_format = ROW

# 半同步复制插件需单独安装并启用
# rpl_semi_sync_source_enabled = ON
# rpl_semi_sync_replica_enabled = ON
```

其中：

| 配置                                 | 作用                      |
| ---------------------------------- | ----------------------- |
| `innodb_flush_log_at_trx_commit=1` | 提交时将 InnoDB redo log 刷盘 |
| `sync_binlog=1`                    | 每次事务提交同步 Binlog         |
| GTID                               | 方便跟踪事务复制位置和故障切换         |
| ROW                                | 以行变更记录 Binlog，减少语句复制歧义  |
| 半同步复制                              | 尽量确保至少一个副本收到事务相关日志后再确认  |

注意，半同步复制并不天然等于 RPO=0。半同步插件可能因超时退化为异步复制；“副本收到日志”也不等于“副本已经完成持久化并具备安全接管能力”。

因此，真正要实现已确认账务不丢失，需要明确：

- 事务提交确认策略和复制确认策略。
- 半同步超时后的行为：对于账务写入，不能静默降级后仍按强一致标准确认。
- 故障切换时，候选副本必须包含所有已确认事务。
- 切换前必须隔离旧主，并确保它无法继续对外写入。
- 对灾备机房的复制延迟、网络分区、机房整体故障进行演练。
- 在无法确认事务是否安全复制时，宁可暂停账务写入，也不能冒险切换到可能丢数据的副本。

如果业务明确要求跨机房 RPO=0，单纯的异步或普通半同步主从配置不足以作为完整方案，需要采用具有强复制确认和仲裁语义的数据库架构，或者通过经过验证的同步复制方案实现。

### **6.3 主从读取的一致性问题**

例如：

1. 用户充值 1,000 USD。
2. 主库提交成功。
3. API 返回成功。
4. 用户立即查询余额。
5. 查询被路由到从库。
6. 从库尚未应用该事务，查询结果仍然是旧余额。

这就是典型的读后写不一致。

解决方案：

- 资金操作后的余额查询，短时间内路由主库。
- 对必须强一致的业务接口，始终读主库。
- 报表和历史列表允许读从库，但需要明确数据可能延迟。
- 不要通过 Redis 缓存的旧余额判断能否扣款。

### **6.4 故障切换的安全规则**

假设主库 M1 故障，M2 准备提升为主库：

1. 暂停账务写入入口。
2. 通过数据库管理和网络隔离手段确认 M1 不再接受写入。
3. 检查 M2 已经应用所有已确认事务。
4. 通过 GTID 集合、复制状态及持久化日志确认数据完整性。
5. 将 M2 提升为新主库。
6. 更新服务连接路由。
7. 执行账务完整性检查和关键余额抽查。
8. 恢复账务写入。
9. M1 恢复后必须先作为副本重建或追平，不能直接重新接入写入。

如果不能确认 M2 包含全部已确认交易，应保持写入停止，先完成数据恢复和账务核验。

## **7. 账务恢复机制**

账务系统的恢复不能只靠重启服务。必须有可执行的恢复任务和明确的状态判定。

### **7.1 常见故障场景**

| 故障场景              | 可能结果       | 恢复策略         |
| ----------------- | ---------- | ------------ |
| 事务提交前服务宕机         | 事务回滚       | 上游相同幂等键重试    |
| 数据库提交成功，API 返回前宕机 | 调用方不知道是否成功 | 根据业务唯一键查询结果  |
| 提交成功，Kafka 发送前宕机  | 下游未收到事件    | Outbox 扫描重发  |
| Kafka 重复投递        | 下游重复消费     | 消费幂等         |
| 从库延迟              | 读到旧余额      | 强一致查询读主库     |
| 主库故障              | 服务不可写      | 安全切换和事务完整性核验 |
| 余额快照损坏            | 余额与分录不一致   | 从分录重建余额      |
| 业务订单成功但未记账        | 业务与账务不一致   | 自动补记或人工处理    |
| Ledger 已记账但业务订单失败 | 账务与业务状态不一致 | 根据业务事实冲正或补偿  |

### **7.2 Outbox 恢复任务**

后台任务定期扫描待发布事件：

```
SELECT id, event_id, event_type, payload
FROM ledger_outbox
WHERE publish_status IN ('NEW', 'RETRY')
  AND (
      next_retry_at IS NULL
      OR next_retry_at <= NOW(3)
  )
ORDER BY id
LIMIT 500;
```

建议处理流程：

1. 抢占一批事件，使用租约或状态更新避免多个 Worker 重复抢占。
2. 发布 Kafka。
3. 收到 Broker 确认后，将 Outbox 标记为 `PUBLISHED`。
4. 发布失败，增加重试次数并设置退避时间。
5. 超过重试阈值，进入告警和人工处理队列。

即使 Kafka 发布成功，但 Outbox 状态更新失败，也可能再次发送。因此消费端仍必须按 `event_id` 幂等处理。

### **7.3 余额重建**

余额表损坏或需要验证时，可以通过已过账分录重新汇总：

```
SELECT
    ledger_account_id,
    currency,
    network,

    SUM(
        CASE
            WHEN entry_type = 'DEBIT'
            THEN amount
            ELSE 0
        END
    ) AS debit_total,

    SUM(
        CASE
            WHEN entry_type = 'CREDIT'
            THEN amount
            ELSE 0
        END
    ) AS credit_total

FROM ledger_entry

GROUP BY
    ledger_account_id,
    currency,
    network;
```

生产环境中必须先确定统计范围，例如：

- 账期开始余额；
- 账期内增量分录；
- 已过账状态；
- 已确认的冲正分录。

如果分录量很大，不能每次全表扫描。应采用期初余额 + 增量分录、账期快照和分批重建。

重建时不要直接覆盖正在被业务写入的余额表。可以先写入影子余额表，核对无误后在受控窗口切换，或采用带版本号的增量追平方案。

### **7.4 业务订单与账务恢复**

建议有独立的 `Ledger Recovery Job`，定期检查：

```
Payment Order SUCCESS
       |
       v
是否存在对应 Ledger Transaction？
       |
   +---+---+
   |       |
  存在     不存在
   |       |
核对金额   查询外部资金事实
和币种     与业务状态
   |       |
一致？     可确认入账？
   |       |
完成      自动补记 / 人工审核
```

恢复任务不能只根据订单状态盲目补记账务。必须确认资金事实，例如银行流水、渠道最终状态、链上交易确认或卡清算文件。

### **7.5 冲正机制**

错误账务必须通过反向分录冲正，不允许直接改历史记录。

原交易：

| 科目     | 借贷     | 金额    |
| ------ | ------ | ----- |
| 银行存款   | DEBIT  | 1,000 |
| 用户资金负债 | CREDIT | 1,000 |

冲正交易：

| 科目     | 借贷     | 金额    |
| ------ | ------ | ----- |
| 用户资金负债 | DEBIT  | 1,000 |
| 银行存款   | CREDIT | 1,000 |

冲正应满足：

- 新交易有独立交易号。
- 通过 `reversal_of` 关联原交易。
- 原交易和冲正交易都保留。
- 冲正必须有业务原因、操作人、审批记录。
- 原交易不能被删除或覆盖。
- 对已经发生后续资金使用的余额，冲正前必须执行资金风险检查，不能机械地把账户扣成负数。

## **8. 对账机制设计**

对账不是简单比较两张表的余额，而是要从多个独立数据源确认资金流转是否完整。

建议将对账拆成六类：

| 对账类型    | 对账双方                           | 主要检查问题          |
| ------- | ------------------------------ | --------------- |
| 业务账务对账  | Payment/Exchange/Card 与 Ledger | 业务成功是否有对应账务     |
| 分录平衡对账  | Ledger Transaction 与 Entry     | 是否借贷平衡          |
| 余额一致性对账 | Ledger Entry 与 Ledger Balance  | 余额快照是否正确        |
| 账户一致性对账 | Ledger 与 Account/Funds         | 用户余额、冻结余额是否一致   |
| 外部资金对账  | Ledger/Treasury 与银行、渠道         | 真实资金是否到账、是否重复支付 |
| 链上资产对账  | Ledger/Treasury 与链上钱包          | 链上资产是否与内部账务匹配   |

### **8.1 第一层：Ledger 分录平衡对账**

这是最基础的完整性检查。

检查每一笔已过账交易，按币种汇总借贷金额：

```
SELECT
    transaction_id,
    currency,

    SUM(
        CASE
            WHEN entry_type = 'DEBIT'
            THEN amount
            ELSE 0
        END
    ) AS debit_amount,

    SUM(
        CASE
            WHEN entry_type = 'CREDIT'
            THEN amount
            ELSE 0
        END
    ) AS credit_amount

FROM ledger_entry

GROUP BY
    transaction_id,
    currency

HAVING debit_amount <> credit_amount;
```

正常情况下，查询结果应为空。

如果有结果，说明存在账务完整性问题，应该立即告警并停止相关交易类型的自动过账，不能仅仅把差额补到某个“平衡科目”就结束处理。

### **8.2 第二层：Ledger Transaction 与 Entry 对账**

检查是否存在没有分录的账务主记录：

```
SELECT
    t.id,
    t.transaction_no,
    t.business_type,
    t.business_no,
    t.transaction_status
FROM ledger_transaction t
LEFT JOIN ledger_entry e
    ON t.id = e.transaction_id
WHERE t.transaction_status = 'POSTED'
GROUP BY
    t.id,
    t.transaction_no,
    t.business_type,
    t.business_no,
    t.transaction_status
HAVING COUNT(e.id) = 0;
```

检查是否存在没有对应账务主记录的分录：

```
SELECT e.id, e.transaction_id
FROM ledger_entry e
LEFT JOIN ledger_transaction t
    ON e.transaction_id = t.id
WHERE t.id IS NULL;
```

第二条查询正常情况下也应为空。对于有意保留的未过账草稿，应使用独立的草稿表或明确状态管理，不能混入正式分录表。

### **8.3 第三层：Ledger Balance 与 Entry 对账**

从分录重新汇总借贷金额，与余额快照比较。

```
SELECT
    b.ledger_account_id,
    b.currency,
    b.network,

    b.debit_total AS balance_debit,
    COALESCE(e.debit_total, 0) AS entry_debit,

    b.credit_total AS balance_credit,
    COALESCE(e.credit_total, 0) AS entry_credit

FROM ledger_account_balance b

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
ON b.ledger_account_id = e.ledger_account_id
AND b.currency = e.currency
AND b.network = e.network

WHERE
    b.debit_total <> COALESCE(e.debit_total, 0)
    OR b.credit_total <> COALESCE(e.credit_total, 0);
```

这个 SQL 适合小规模数据或测试环境。生产环境需要加入期初余额和账期范围，避免全量扫描历史分录。

还必须反向检查：分录中有账户，但余额表不存在对应记录。否则仅从余额表出发的 `LEFT JOIN` 会漏掉这类异常。

### **8.4 第四层：Account 与 Ledger 对账**

这里要特别注意两者余额的含义可能不同：

- Ledger 记录会计负债余额。
- Account 记录用户的总余额、可用余额、冻结余额和待入账金额。
- Ledger 如果采用冻结明细科目，冻结余额也需要纳入对应科目映射。
- 如果 Ledger 不对冻结单独记账，则 Account 的冻结金额不能直接与 Ledger 的某个科目余额比较。

推荐为每一种业务账户建立明确的映射关系：

```
Account Asset
   |
   +-- total_balance
   |
   +-- available_balance
   |
   +-- frozen_balance
   |
   +-- pending_in_balance
   |
   +-- pending_out_balance

Ledger
   |
   +-- User Liability
   |
   +-- Frozen Liability（可选）
   |
   +-- Pending Liability（按业务会计政策定义）
```

例如采用冻结明细科目：

\\[ AccountTotal = AccountAvailable + AccountFrozen \\]

\\[ LedgerUserLiability = LedgerAvailableLiability + LedgerFrozenLiability \\]

对账时按账户、币种、网络、法律实体和账户类型进行匹配。

注意，`pending_in_balance`、`pending_out_balance` 不一定属于用户已确认的账面负债，必须根据业务政策明确其会计归属，不能无条件加到用户总余额中。

建议差异分类：

| 差异类型              | 可能原因           | 处理                   |
| ----------------- | -------------- | -------------------- |
| Account 大于 Ledger | 余额投影提前更新或漏记账   | 暂停相关资金操作，查找缺失分录      |
| Ledger 大于 Account | 投影消费失败、消息延迟    | 重放 Outbox 或重建投影      |
| Frozen 不一致        | Hold 状态或释放流程异常 | 对照 Funds Hold 和账务重分类 |
| Pending 不一致       | 渠道状态与业务映射不一致   | 查询外部最终状态             |
| 币种不一致             | 资产映射或网络识别错误    | 冻结异常资产处理流程           |

### **8.5 第五层：与银行、支付渠道对账**

以银行流水为外部独立数据源。

典型流程：

```
银行流水 / 渠道清算文件
          |
          v
    文件接收与校验
          |
          v
     标准化流水
          |
          v
   匹配 Payment Order
          |
          v
     匹配 Ledger
          |
     +----+----+
     |         |
    匹配      未匹配
     |         |
   完成       差异池
               |
        +------+------+
        |             |
      自动补单       人工处理
```

至少要保存以下外部流水信息：

| 字段                        | 说明         |
| ------------------------- | ---------- |
| `external_transaction_id` | 银行或渠道流水号   |
| `channel_code`            | 渠道编码       |
| `account_reference`       | 平台收款账户标识   |
| `currency`                | 币种         |
| `amount`                  | 金额         |
| `direction`               | 入账或出账      |
| `value_date`              | 银行价值日期     |
| `booking_date`            | 银行记账日期     |
| `status`                  | 外部流水状态     |
| `raw_reference`           | 原始文件或消息的引用 |

建议建立 `external_statement` 和 `external_statement_line` 表，并对 `channel_code + external_transaction_id` 设置唯一约束，避免同一份文件重复导入导致重复记账。

核心差异包括：

- 银行有流水，Payment 没有订单：未识别入金。
- Payment 成功，银行无流水：可能是订单状态提前更新或资金尚未结算。
- 银行有流水，Ledger 无分录：疑似漏记账。
- Ledger 有分录，银行没有对应流水：疑似虚假入账或外部资金尚未发生。
- 金额不同：手续费、汇率、部分结算或渠道扣费差异。
- 同一流水匹配多笔订单：重复识别风险。

未识别入金应进入 `Unallocated Funds`，而不是直接分配给某个用户。

### **8.6 第六层：链上资产对账**

链上资产对账必须考虑：

- `chain_id`
- `tx_hash`
- `event_index`（同一交易可能有多笔 Token Transfer 事件）
- `block_number`
- `confirmation_status`
- `wallet_address`
- `asset_contract`
- `amount`
- `network_fee`

链上事件的唯一性不能只依赖 `tx_hash`，建议至少使用：

```
chain_id + tx_hash + event_index
```

链上对账重点检查：

1. 链上充值已达到确认条件，但 Ledger 没有入账。
2. Ledger 已给用户入账，但链上并没有对应转账。
3. 链上提现已广播，但内部仍停留在待签名或待广播状态。
4. 内部提现已完成，但链上交易失败或被替换。
5. 钱包实际资产与平台内部客户资产负债不一致。
6. 链上手续费与内部记录不一致。

尤其要区分：

**客户资产负债核对**与**钱包资产核对**。

客户资产负债是平台欠客户多少；钱包资产是平台实际控制多少链上资产。两者需要按法律实体、链、资产、托管位置和资产可用性逐项核对，而不能只比较美元折算总值。

## **9. 对账任务与差异处理模型**

### **9.1 对账任务表**

```
CREATE TABLE ledger_reconciliation_task (
    id                  BIGINT NOT NULL,

    task_no             VARCHAR(64) NOT NULL,

    reconciliation_type VARCHAR(32) NOT NULL,

    legal_entity        VARCHAR(64) NOT NULL,

    currency            VARCHAR(16) DEFAULT NULL,

    source_system       VARCHAR(32) NOT NULL,
    target_system       VARCHAR(32) NOT NULL,

    period_start        DATETIME(3) NOT NULL,
    period_end          DATETIME(3) NOT NULL,

    task_status         VARCHAR(16) NOT NULL,

    total_count         BIGINT NOT NULL DEFAULT 0,
    matched_count       BIGINT NOT NULL DEFAULT 0,
    difference_count    BIGINT NOT NULL DEFAULT 0,

    started_at          DATETIME(3) DEFAULT NULL,
    finished_at         DATETIME(3) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_task_no (task_no),

    KEY idx_type_period (
        reconciliation_type,
        period_start,
        period_end
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

### **9.2 差异明细表**

```
CREATE TABLE ledger_reconciliation_difference (
    id                  BIGINT NOT NULL,

    task_id             BIGINT NOT NULL,

    difference_no       VARCHAR(64) NOT NULL,

    difference_type     VARCHAR(32) NOT NULL,

    business_type       VARCHAR(32) DEFAULT NULL,
    business_no         VARCHAR(64) DEFAULT NULL,

    source_reference    VARCHAR(128) DEFAULT NULL,
    target_reference    VARCHAR(128) DEFAULT NULL,

    currency            VARCHAR(16) NOT NULL,

    source_amount       DECIMAL(36,18) DEFAULT NULL,
    target_amount       DECIMAL(36,18) DEFAULT NULL,
    difference_amount   DECIMAL(36,18) DEFAULT NULL,

    difference_status   VARCHAR(24) NOT NULL,

    owner_team          VARCHAR(64) DEFAULT NULL,
    resolution_note     VARCHAR(1024) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,
    resolved_at         DATETIME(3) DEFAULT NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_difference_no (difference_no),

    KEY idx_task_status (
        task_id,
        difference_status
    ),

    KEY idx_business (
        business_type,
        business_no
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

### **9.3 差异处理状态机**

```
DETECTED
   |
   v
ANALYZING
   |
   +---------------------+
   |          |          |
   v          v          v
AUTO_FIXED  MANUAL_FIX  FALSE_POSITIVE
   |          |          |
   |          v          |
   |       APPROVED      |
   |          |          |
   +----------+----------+
              |
              v
          RESOLVED
```

差异处理不能只记录一个“已解决”状态。必须记录：

- 差异原因；
- 原始数据和证据；
- 处理方案；
- 操作人员；
- 审批人员；
- 是否产生补记账或冲正；
- 处理前后账务变化；
- 复核结果。

如果涉及金额调整，必须通过新的 Ledger Transaction 解决，不能直接修改历史分录。

## **10. 关键一致性与故障测试**

Ledger 上线前应当进行故障注入测试，而不是只测试正常支付流程。

### **10.1 核心测试用例**

| 测试场景      | 测试动作                 | 预期结果                 |
| --------- | -------------------- | -------------------- |
| 重复请求      | 相同幂等键并发请求 100 次      | 只有一笔成功记账             |
| 幂等键冲突     | 相同幂等键，不同金额           | 拒绝请求并告警              |
| 业务单号冲突    | 相同业务号，不同请求内容         | 拒绝重复记账               |
| 借贷不平      | 借方 100、贷方 99         | 事务拒绝提交               |
| 跨币种不平     | USD 借 100、USDT 贷 100 | 拒绝提交                 |
| 并发更新      | 1,000 个请求更新同一账户      | 余额与所有分录一致            |
| 死锁        | 两笔交易反向锁定多个账户         | 自动回滚重试，不能重复记账        |
| 提交后宕机     | DB 提交后服务立即停止         | 重试能够查询原交易            |
| Kafka 不可用 | 提交账务时 Kafka 停止       | 账务提交不丢失，Outbox 积压可恢复 |
| 从库延迟      | 人为延迟复制               | 扣款接口仍从主库校验           |
| 主库故障      | 提交过程中切断主库            | 恢复后没有已确认交易丢失或重复      |
| 余额表破坏     | 修改测试环境余额快照           | 能通过分录重建              |
| 账务漏记      | 构造业务成功但无 Ledger 交易   | 对账任务发现并进入恢复流程        |

### **10.2 并发资金安全测试**

例如用户有 10,000 USD，1,000 个并发请求，每个请求扣款 20 USD。

理论上最多允许：

\\[ 10000 / 20 = 500 \\]

并发扣款压力测试的理论资金边界示例。

03006009001,200并发请求最大成功笔数理论剩余余额（USD）

测试结果必须满足：

- 成功扣款不超过 500 笔。
- 用户余额不能小于零。
- 每笔成功扣款都有完整 Ledger Transaction。
- 每笔交易都借贷平衡。
- Account、Funds 和 Ledger 结果一致。
- 失败请求不能产生部分账务分录。

### **10.3 必须模拟的宕机位置**

建议至少在以下位置注入故障：

1. 插入 `ledger_transaction` 后。
2. 插入部分 `ledger_entry` 后。
3. 更新 `ledger_account_balance` 后。
4. 写入 Outbox 后、事务提交前。
5. 数据库提交成功后、API 返回前。
6. Kafka 发布成功后、Outbox 更新前。
7. 主库提交成功、从库尚未追平时。

预期结果是：同一笔业务最终只能出现一笔有效账务交易；分录完整、借贷平衡；余额可以准确重建；所有下游事件可以最终投递。

## **11. 推荐的生产架构与实施顺序**

### **11.1 Ledger 服务内部模块划分**

建议不要把 Ledger 做成一个简单的 `LedgerService`，而是按职责拆分：

| 子模块                   | 职责             |
| --------------------- | -------------- |
| Ledger API            | 接收业务记账请求       |
| Posting Engine        | 记账模板、分录生成、借贷平衡 |
| Account Mapping       | 业务账户与会计科目映射    |
| Balance Manager       | 账务余额维护、余额锁定    |
| Idempotency Manager   | 业务唯一键、幂等校验     |
| Reversal Manager      | 冲正、调整、差错处理     |
| Outbox Publisher      | 账务事件可靠发布       |
| Recovery Worker       | 失败恢复、补记账、消息重发  |
| Reconciliation Engine | 多维对账、差异识别      |
| Audit Manager         | 操作审计、账务追踪      |

建议模块间通过明确接口交互，Posting Engine 是唯一允许正式生成账务分录的入口。业务模块不能直接操作 `ledger_entry`。

### **11.2 关键 API 设计**

| API                                                 | 说明        |
| --------------------------------------------------- | --------- |
| `POST /ledger/transactions`                         | 创建并过账账务交易 |
| `GET /ledger/transactions/{transactionNo}`          | 查询账务交易    |
| `GET /ledger/accounts/{accountNo}/balance`          | 查询账务账户余额  |
| `GET /ledger/accounts/{accountNo}/entries`          | 查询账户分录    |
| `POST /ledger/transactions/{transactionNo}/reverse` | 冲正交易      |
| `POST /ledger/reconciliation/tasks`                 | 创建对账任务    |
| `GET /ledger/reconciliation/tasks/{taskNo}`         | 查询对账结果    |

正式的过账接口应当要求：

- 幂等键；
- 业务类型和业务编号；
- 法律实体；
- 交易币种；
- 分录明细；
- 请求指纹；
- 业务发生时间；
- 操作来源及审计信息。

记账成功返回 Ledger Transaction 编号和过账状态。若数据库提交结果不确定，调用方使用相同幂等键查询，不得另起一笔新交易。

### **11.3 建议的实施优先级**

**P0：先把账记对**

最高优先级

- 科目体系和账户映射
- Ledger Transaction / Entry
- 分币种复式记账
- 数据库唯一约束和幂等
- 余额快照原子更新
- 同库事务提交

  **P1：确保故障后能恢复**

  第二优先级
- Outbox 和 Kafka 消费幂等
- MySQL 主从与故障切换
- 余额重建
- 冲正机制
- 业务账务自动恢复

  **P2：确保资金全链路一致**

  第三优先级
- Account-Ledger 对账
- 银行与渠道对账
- 链上资产对账
- 客户资产负债核对
- 差异工单、审批与审计

### **11.4 最终需要坚持的五条原则**

1. **Ledger Entry 是账务事实，不能修改或删除。**
2. **每笔账务交易必须按币种借贷平衡。**
3. **Ledger Transaction、Entry、Balance 和必要的 Funds/Account 更新必须在明确的事务边界内完成。**
4. **MySQL 主从复制、Kafka 和 Redis 都不能替代账务幂等、事务和恢复机制。**
5. **账务对账必须能够发现多记、少记、重复记账、余额快照错误及外部资金差异。**

## **12. 本阶段需要进一步确认的架构决策**

有三个决策会直接影响后续 Payment Core 和 Card Issuing 的设计：

| 决策                    | 推荐方案             | 原因             |
| --------------------- | ---------------- | -------------- |
| Ledger 与 Account 是否同库 | 第一阶段同库、同事务边界     | 降低资金操作的一致性复杂度  |
| 冻结是否生成会计分录            | 可配置，优先明确冻结明细科目模式 | 便于区分可用负债和冻结负债  |
| 余额快照是否可重建             | 必须可重建            | 避免余额表成为不可恢复的单点 |

**我建议下一步先把本设计中的数据库模型和事务实现落地成可运行的 Demo。** 特别是以下四个场景：

1. 用户充值：银行资金应收 → 用户资金负债。
2. 用户提现：冻结 → 外部执行 → 最终扣款或释放。
3. 用户兑换：USD 和 USDC 两个币种分别平衡。
4. 重复请求和服务宕机：验证幂等、Outbox 和账务恢复。

这四个场景跑通后，再进入第三份文档 **Payment Core 详细设计**，把渠道状态机、路由、退款、超时恢复与 Ledger 的接口契约真正连接起来。

说明：上述 SQL 以 MySQL 5.7/8.0 通用基础语法为目标；正式部署前还需要针对分区、索引、隔离级别、复制拓扑和数据规模做专项验证。