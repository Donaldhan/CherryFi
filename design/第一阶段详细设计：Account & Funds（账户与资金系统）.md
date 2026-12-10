# **第一阶段详细设计：Account & Funds（账户与资金系统）**

按照刚才确定的顺序，建议采用**逐个模块深入设计、明确上下游接口、最后形成端到端资金链路**的方式推进。

第一步先设计 Account & Funds。它是支付、数字资产托管、兑换、银行卡消费以及未来 UTA、理财账户共同依赖的资金基础设施。

本阶段重点解决六个问题：

1. 用户和企业的账户应该如何建模？
2. 多币种、多账户类型如何组织？
3. 总余额、可用余额、冻结余额、在途余额如何定义？
4. 冻结、扣款、释放、转账如何实现？
5. 高并发余额变更如何保证不超扣、不重复扣？
6. Account、Funds 与 Ledger 如何划分职责，如何保证数据一致？

# **一、Account & Funds 的职责边界**

首先明确：Account 和 Funds 虽然可以属于同一个业务域，但它们承担不同职责。

**Account：账户管理**

管理账户主体、账户类型、币种资产、账户状态及余额查询。

**Funds：资金操作**

管理资金冻结、释放、扣款、转入、转出及资金操作生命周期。

**Ledger：权威账务**

记录每一笔资金变化的复式分录，提供不可随意修改的账务依据。

三者之间的关系：

| 模块       | 核心职责          | 是否直接修改余额  |
| -------- | ------------- | --------- |
| Account  | 账户及余额查询       | 更新余额投影    |
| Funds    | 资金生命周期和余额变更协调 | 通过受控事务更新  |
| Ledger   | 权威账务记录        | 维护账务余额及分录 |
| Payment  | 支付业务状态        | 不直接修改余额   |
| Card     | 卡交易业务状态       | 不直接修改余额   |
| Exchange | 兑换业务状态        | 不直接修改余额   |

**核心设计原则：任何业务模块都不能绕过 Funds 直接修改用户资金余额。**

Account 的余额是面向业务查询的余额投影，Ledger 是权威账务记录。Funds 负责组织资金操作，确保余额变更与账务入账具有明确的一致性机制。

这里还有一个关键设计选择：不要让 Account、Funds、Ledger 各自独立提交后再依赖 Kafka 保证一致。涉及资金变更的关键路径必须有明确的事务边界和恢复机制。

# **二、账户模型设计**

## **2.1 账户主体模型**

平台同时支持个人用户和企业用户，因此不能简单地把账户绑定到 user_id。

建议抽象统一账户主体：

```
Account Holder
     |
     +------ USER
     |
     +------ ORGANIZATION
```

核心模型：

- User：个人用户。
- Organization：企业主体。
- Account Holder：账户持有人统一抽象。
- Account：账户。
- Account Asset：账户持有的具体资产。

例如：

```
User A
  |
  +--- Funding Account
  |       +--- USD
  |       +--- EUR
  |       +--- USDT
  |
  +--- Card Account
  |       +--- USD
  |
  +--- Investment Account
          +--- USD

Organization B
  |
  +--- Corporate Funding Account
  |       +--- USD
  |       +--- EUR
  |
  +--- Employee Card Accounts
          +--- USD
```

建议企业员工卡在权限层面关联企业账户和员工身份。是否给每张卡建立独立的资金账户，需要根据卡产品的资金模型决定；不能简单地认为每张卡都必须有独立的客户负债账户。

## **2.2 账户类型**

建议采用账户类型配置，不要通过大量硬编码账户类型来扩展业务。

| account_type | 说明     | 使用场景       |
| ------------ | ------ | ---------- |
| FUNDING      | 资金账户   | 用户充值、提现、转账 |
| PAYMENT      | 支付账户   | 支付业务资金管理   |
| CARD         | 卡消费账户  | 银行卡消费      |
| TRADING      | 交易账户   | 预留 CEX UTA |
| INVESTMENT   | 理财账户   | 预留理财       |
| MT5          | MT5 账户 | 预留证券交易     |
| CORPORATE    | 企业资金账户 | 企业资金管理     |

其中，账户类型与 Ledger 科目类型不是同一个概念。

例如：

- 一个用户的 USD Funding Account 是业务账户。
- Ledger 中对应的是用户 USD 资金负债科目。
- 平台银行 USD 账户对应的是平台资产科目。

两者必须通过明确的映射关系连接，而不能共用一张表来表示。

## **2.3 账户层级**

建议支持账户组和子账户：

```
Account Group
    |
    +---- Funding Account
    |
    +---- Card Account
    |
    +---- Investment Account
    |
    +---- Trading Account
```

账户组主要用于业务组织、账户权限和统一展示，不建议将其直接作为余额记账主体。

账户组可以拥有：

- 账户类型。
- 账户归属主体。
- 法律实体。
- 默认币种。
- 账户状态。
- 权限策略。
- 业务用途。

## **2.4 多币种账户模型**

建议采用：

**一个 Account 对应多个 Account Asset，一个 Account Asset 对应一个币种或链上资产标识。**

例如：

```
account_id = 10001

account_asset:
  10001 + USD
  10001 + EUR
  10001 + USDT-ERC20
  10001 + USDT-TRC20
  10001 + BTC
```

资产标识不能只使用 symbol。

建议 Asset 维度至少包括：

| 字段               | 说明            |
| ---------------- | ------------- |
| asset_id         | 内部资产 ID       |
| asset_code       | 资产代码          |
| asset_type       | FIAT / CRYPTO |
| network          | 区块链网络，法币为空    |
| contract_address | 合约地址          |
| decimals         | 最小单位精度        |
| status           | 资产状态          |

例如：

```
USD          -> FIAT
EUR          -> FIAT
BTC          -> BITCOIN
ETH          -> ETHEREUM
USDT-ERC20   -> ETHEREUM
USDT-TRC20   -> TRON
USDC-ERC20   -> ETHEREUM
SOL          -> SOLANA
```

对于法币，同一个 USD 可以有不同银行和法律实体资金存放位置，但这些是 Treasury 维度，不应该因此创建多个 USD 用户资产。

# **三、余额模型设计**

这是账户系统最重要的设计。

## **3.1 余额字段**

建议账户资产余额表包含：

| 字段                  | 含义    |
| ------------------- | ----- |
| total_balance       | 账户总余额 |
| available_balance   | 可用余额  |
| frozen_balance      | 冻结余额  |
| pending_in_balance  | 待入账资金 |
| pending_out_balance | 待出账资金 |
| version             | 乐观锁版本 |
| updated_at          | 更新时间  |

但需要特别明确：在途余额不能无条件计入用户可用资产。

例如：

用户通过 ACH 入金 1,000 USD。

银行通知平台收到入金请求，并不意味着平台已经获得不可撤销的 1,000 USD。

因此可以有以下状态：

- Pending Deposit：等待确认。
- Settled Deposit：资金已经结算。
- Available Deposit：根据风险策略允许使用。

业务上是否提前给予可用额度，需要单独设计风险敞口，不能仅仅修改 pending_in_balance 就自动增加可用余额。

## **3.2 余额计算公式**

对于普通账户：

\\[ Total = Available + Frozen \\]

如果引入在途资金，则要把余额口径明确区分。

建议：

\\[ CustomerBalance = Available + Frozen \\]

\\[ PendingIn \neq Available \\]

\\[ PendingOut \neq Frozen \\]

其中：

- PendingIn 是尚未确认为客户可用资金的入金。
- PendingOut 是已经发起但尚未完成的出金业务。
- Frozen 是已明确限制用户支配的资金。

如果业务允许提前使用尚未最终结算的入金，则应该另外记录垫资或风险敞口，不能把未结算资金与已确认客户负债混为一谈。

## **3.3 余额示例**

假设用户初始有 1,000 USD。

## **USD 账户余额**

# **1,000.00 USD**

可用余额

**800.00 USD**

冻结余额

**200.00 USD**

总余额

**1,000.00 USD**

例如：

1. 用户有 1,000 USD。
2. 发起银行卡消费授权 100 USD。
3. 冻结 100 USD。
4. 可用余额变成 900 USD。
5. 实际清算 95 USD。
6. 最终扣除 95 USD。
7. 释放剩余 5 USD。

最终余额：

- Available：905 USD。
- Frozen：0 USD。
- Total：905 USD。

这里要注意：冻结并没有减少用户总余额，只是改变了资金可支配状态。

# **四、MySQL 核心表结构设计**

建议 Account & Funds 首期使用 MySQL 8.x。以下是核心表的逻辑设计，可以作为后续生成可执行 SQL 的基础。

## **4.1 account：账户主表**

```
CREATE TABLE account (
    id                  BIGINT NOT NULL AUTO_INCREMENT,
    account_no          VARCHAR(64) NOT NULL,
    holder_type         VARCHAR(32) NOT NULL,
    holder_id           BIGINT NOT NULL,
    account_type        VARCHAR(32) NOT NULL,
    legal_entity_id     BIGINT NOT NULL,
    account_group_id    BIGINT DEFAULT NULL,
    status              VARCHAR(32) NOT NULL,
    version             BIGINT NOT NULL DEFAULT 0,
    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_account_no (account_no),
    KEY idx_holder (holder_type, holder_id),
    KEY idx_account_group (account_group_id)
) ENGINE=InnoDB;
```

核心字段解释：

| 字段               | 说明                         |
| ---------------- | -------------------------- |
| account_no       | 账户业务编号                     |
| holder_type      | USER / ORGANIZATION        |
| holder_id        | 用户或企业 ID                   |
| account_type     | FUNDING / CARD / TRADING 等 |
| legal_entity_id  | 所属法律实体                     |
| account_group_id | 所属账户组                      |
| status           | 账户状态                       |
| version          | 账户版本                       |

这里建议 `holder_type + holder_id` 采用普通组合索引，而不是假设不同 holder_type 下的 holder_id 唯一。

## **4.2 account_asset：账户资产表**

```
CREATE TABLE account_asset (
    id                  BIGINT NOT NULL AUTO_INCREMENT,
    account_id          BIGINT NOT NULL,
    asset_id            BIGINT NOT NULL,
    status              VARCHAR(32) NOT NULL,
    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_account_asset (account_id, asset_id),
    KEY idx_asset (asset_id)
) ENGINE=InnoDB;
```

一个账户可以拥有多个资产。

## **4.3 account_balance：余额表**

```
CREATE TABLE account_balance (
    id                  BIGINT NOT NULL AUTO_INCREMENT,
    account_id          BIGINT NOT NULL,
    asset_id            BIGINT NOT NULL,

    total_balance       DECIMAL(36, 18) NOT NULL DEFAULT 0,
    available_balance   DECIMAL(36, 18) NOT NULL DEFAULT 0,
    frozen_balance      DECIMAL(36, 18) NOT NULL DEFAULT 0,

    pending_in_balance  DECIMAL(36, 18) NOT NULL DEFAULT 0,
    pending_out_balance DECIMAL(36, 18) NOT NULL DEFAULT 0,

    version             BIGINT NOT NULL DEFAULT 0,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_account_asset (account_id, asset_id)
) ENGINE=InnoDB;
```

注意：

- 余额表是高频访问表。
- 每个账户资产一条余额记录。
- 不应该因为每次交易都创建一条余额记录。
- 余额表需要与 Ledger 余额定期核对。
- 对于不同资产，应采用对应资产精度进行金额校验。

`DECIMAL(36,18)` 是一种统一存储方案，不代表所有资产都允许 18 位小数。实际业务应由 Asset 的 decimals 控制输入校验和舍入规则。

如果后续需要极高吞吐，也可以使用整数最小单位存储，但需要考虑 BTC、ETH、法币不同精度及金额换算。

## **4.4 account_hold：资金冻结表**

冻结记录必须独立保存，不能只依赖余额表的 frozen_balance。

```
CREATE TABLE account_hold (
    id                  BIGINT NOT NULL AUTO_INCREMENT,
    hold_no             VARCHAR(64) NOT NULL,

    account_id          BIGINT NOT NULL,
    asset_id            BIGINT NOT NULL,

    business_type       VARCHAR(32) NOT NULL,
    business_no         VARCHAR(64) NOT NULL,

    hold_amount         DECIMAL(36, 18) NOT NULL,
    consumed_amount     DECIMAL(36, 18) NOT NULL DEFAULT 0,
    released_amount     DECIMAL(36, 18) NOT NULL DEFAULT 0,

    status              VARCHAR(32) NOT NULL,

    version             BIGINT NOT NULL DEFAULT 0,
    expired_at          DATETIME(3) DEFAULT NULL,
    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_hold_no (hold_no),
    UNIQUE KEY uk_business_hold (
        business_type,
        business_no
    ),
    KEY idx_account (account_id, asset_id),
    KEY idx_status_expiry (status, expired_at)
) ENGINE=InnoDB;
```

`consumed_amount` 和 `released_amount` 用于支持部分扣款和部分释放。

例如：

- 冻结 100 USD。
- 最终消费 95 USD。
- 释放 5 USD。

对应：

```
hold_amount     = 100
consumed_amount = 95
released_amount = 5
```

剩余冻结金额：

\\[ Remaining = Hold - Consumed - Released \\]

这里的唯一约束适用于一笔业务只产生一个冻结单的设计。如果某类业务允许多次追加冻结，应该增加冻结序号或独立 hold_request_id，而不是直接复用这个唯一键。

## **4.5 funds_operation：资金操作记录**

```
CREATE TABLE funds_operation (
    id                  BIGINT NOT NULL AUTO_INCREMENT,
    operation_no        VARCHAR(64) NOT NULL,

    idempotency_key     VARCHAR(128) NOT NULL,
    business_type       VARCHAR(32) NOT NULL,
    business_no         VARCHAR(64) NOT NULL,

    operation_type      VARCHAR(32) NOT NULL,
    account_id          BIGINT NOT NULL,
    asset_id            BIGINT NOT NULL,

    amount              DECIMAL(36, 18) NOT NULL,

    status              VARCHAR(32) NOT NULL,
    error_code          VARCHAR(64) DEFAULT NULL,

    created_at          DATETIME(3) NOT NULL,
    updated_at          DATETIME(3) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_operation_no (operation_no),
    UNIQUE KEY uk_idempotency (idempotency_key),
    KEY idx_business (business_type, business_no),
    KEY idx_account (account_id, asset_id)
) ENGINE=InnoDB;
```

资金操作类型：

```
HOLD
RELEASE
COMMIT
TRANSFER
CREDIT
DEBIT
ADJUSTMENT
```

其中 `CREDIT`、`DEBIT` 等操作必须受到业务授权和账务规则约束，不能提供给普通业务服务任意调用。

# **五、Funds 核心操作设计**

建议统一提供六类资金操作：

| 操作       | 作用       | 余额变化                   |
| -------- | -------- | ---------------------- |
| HOLD     | 冻结资金     | Available 减少，Frozen 增加 |
| RELEASE  | 释放资金     | Frozen 减少，Available 增加 |
| COMMIT   | 消耗冻结资金   | Total、Frozen 减少        |
| CREDIT   | 增加资金     | Total、Available 增加     |
| DEBIT    | 直接扣减可用资金 | Total、Available 减少     |
| TRANSFER | 内部转账     | 转出账户减少，转入账户增加          |

## **5.1 HOLD：冻结**

假设：

```
Available = 1000
Frozen    = 0
Total     = 1000
```

请求冻结 100：

```
Available = 900
Frozen    = 100
Total     = 1000
```

核心 SQL：

```
UPDATE account_balance
SET
    available_balance = available_balance - 100,
    frozen_balance = frozen_balance + 100,
    version = version + 1,
    updated_at = NOW(3)
WHERE account_id = ?
  AND asset_id = ?
  AND available_balance >= 100;
```

检查受影响行数：

- 1：冻结成功。
- 0：余额不足、账户资产不存在，或者并发更新导致条件不满足。

实际实现中还需要区分余额不足和账户状态异常。

冻结表的创建、余额更新、资金操作记录和 Outbox 事件应处于一致的事务边界内。

## **5.2 RELEASE：释放**

假设：

```
Available = 900
Frozen    = 100
```

释放 100：

```
Available = 1000
Frozen    = 0
```

核心 SQL：

```
UPDATE account_balance
SET
    available_balance = available_balance + 100,
    frozen_balance = frozen_balance - 100,
    version = version + 1,
    updated_at = NOW(3)
WHERE account_id = ?
  AND asset_id = ?
  AND frozen_balance >= 100;
```

但仅检查 frozen_balance 不够，还必须检查对应 hold 的剩余冻结金额，防止一个冻结单被重复释放。

## **5.3 COMMIT：扣款**

COMMIT 是消耗冻结资金，不是再次从可用余额扣款。

假设：

```
Available = 900
Frozen    = 100
Total     = 1000
```

扣除冻结资金 95：

```
Available = 900
Frozen    = 5
Total     = 905
```

核心 SQL：

```
UPDATE account_balance
SET
    total_balance = total_balance - 95,
    frozen_balance = frozen_balance - 95,
    version = version + 1,
    updated_at = NOW(3)
WHERE account_id = ?
  AND asset_id = ?
  AND frozen_balance >= 95
  AND total_balance >= 95;
```

同时更新对应 hold：

```
hold_amount     = 100
consumed_amount = 95
released_amount = 0
```

随后释放剩余 5。

如果一次 COMMIT 需要扣除全部冻结金额，则需要在同一个数据库事务中完成扣款和 hold 状态变更。

## **5.4 CREDIT：增加资金**

例如用户充值 100 USD：

```
Available = 1000
Frozen    = 0
Total     = 1000
```

增加 100：

```
Available = 1100
Frozen    = 0
Total     = 1100
```

但需要区分业务阶段：

- 链上交易已确认。
- 银行资金已结算。
- 支付机构通知已收到。
- 风控已放行。

只有满足业务入账条件后，才执行对应 CREDIT。

如果资金处于在途状态，应进入独立的在途科目或业务状态，不应直接把它作为已确认可用资金。

## **5.5 TRANSFER：内部转账**

例如：

```
Account A = 1000 USD
Account B = 200 USD
```

转账 100 USD：

```
Account A = 900 USD
Account B = 300 USD
```

必须在同一个数据库事务中：

1. 校验 A、B 账户状态。
2. 锁定两条余额记录。
3. 检查 A 的可用余额。
4. 扣减 A。
5. 增加 B。
6. 生成资金操作记录。
7. 记录 Ledger 记账请求或完成同库账务事务。
8. 写入 Outbox。
9. 提交事务。

如果 Account 和 Ledger 在不同数据库，不能假设一次本地事务能够同时保证两边成功，具体方案见后文。

# **六、资金操作状态机**

Funds 不应该只有一个 SUCCESS / FAILED 状态。

建议定义：

```
CREATED
   |
   v
PROCESSING
   |
   +----------+
   |          |
   v          v
SUCCESS     FAILED
   |
   v
COMPLETED
```

更具体地说：

| 状态         | 含义          |
| ---------- | ----------- |
| CREATED    | 已创建资金操作     |
| PROCESSING | 正在执行        |
| SUCCESS    | 资金操作成功      |
| FAILED     | 资金操作失败      |
| COMPLETED  | 对应账务和余额处理完成 |
| REVERSED   | 已完成冲正       |

但应注意，业务状态和账务状态应独立。

例如：

```
Payment Order = SUCCESS
Funds Operation = SUCCESS
Ledger Posting = FAILED
```

此时不能因为 Payment 已成功就直接认为整个资金链路已经完整。

应该进入待恢复状态，直到 Ledger 入账成功或完成经授权的补偿处理。

# **七、并发控制与防止超扣**

这是账户资金系统中非常重要的部分。

假设账户只有 100 USD。

两个请求同时发起：

- 请求 A：扣款 80 USD。
- 请求 B：扣款 80 USD。

如果使用普通查询再更新：

```
SELECT available_balance
FROM account_balance
WHERE account_id = 10001;
```

两个请求都可能读取到 100 USD。

随后都认为余额足够，最终出现超扣风险。

## **7.1 推荐方案：条件更新**

```
UPDATE account_balance
SET
    available_balance = available_balance - 80,
    total_balance = total_balance - 80,
    version = version + 1
WHERE account_id = 10001
  AND asset_id = 1
  AND available_balance >= 80;
```

两个请求同时执行：

- 第一个请求更新成功，余额变为 20。
- 第二个请求执行时，数据库重新检查条件。
- 由于余额不足，更新行数为 0。

因此不会发生超扣。

**对于单账户余额扣减，优先推荐条件更新。**

## **7.2 悲观锁方案**

也可以使用：

```
BEGIN;

SELECT *
FROM account_balance
WHERE account_id = 10001
  AND asset_id = 1
FOR UPDATE;

-- 校验余额
-- 执行资金变更

COMMIT;
```

优点：

- 逻辑直观。
- 适合多字段复杂校验。
- 可以在事务内完成多个关联表操作。

缺点：

- 增加锁等待。
- 容易产生锁竞争。
- 多账户操作容易产生死锁。
- 长事务会降低吞吐。

## **7.3 乐观锁方案**

```
UPDATE account_balance
SET
    available_balance = available_balance - 80,
    version = version + 1
WHERE account_id = 10001
  AND asset_id = 1
  AND version = 10
  AND available_balance >= 80;
```

如果受影响行数为 0，则重新读取并判断是否重试。

适合：

- 冲突概率较低的余额变更。
- 不涉及复杂多账户操作的场景。

如果某些账户交易特别频繁，乐观锁可能导致大量冲突和重试，不能认为它总是优于条件更新。

## **7.4 不同业务的并发策略**

| 场景     | 建议方案           |
| ------ | -------------- |
| 单账户冻结  | 条件更新           |
| 单账户扣款  | 条件更新           |
| 单账户释放  | 条件更新 + Hold 校验 |
| 双账户转账  | 事务 + 行锁        |
| 批量转账   | 分批处理 + 单笔事务    |
| 企业多卡预算 | 账户余额锁 + 额度约束   |
| 高频热点账户 | 串行化分片或账户级队列    |

多账户事务应按固定账户 ID 顺序加锁，例如先锁 ID 小的账户，再锁 ID 大的账户，以减少死锁。

# **八、Account & Funds 与 Ledger 的一致性方案**

这里是整个设计最需要谨慎处理的地方。

## **8.1 不建议的设计**

```
Funds Service
    |
    v
Update Account Balance
    |
    v
Publish Kafka
    |
    v
Ledger Service
    |
    v
Post Ledger
```

问题在于：

如果 Account 余额更新成功，但 Ledger 入账失败，那么就会出现：

```
Account Balance = 900
Ledger Balance   = 1000
```

如果 Kafka 消息丢失或者消费者异常，差异可能长期存在。

对于资金系统，这是不能接受的设计。

## **8.2 方案 A：同库本地事务**

如果 Account、Funds 和 Ledger 在初期部署时可以共享同一个 MySQL 数据库，那么可以采用本地事务。

```
BEGIN;

1. 检查资金操作幂等键
2. 更新 Account Balance
3. 更新 Account Hold
4. 写入 Ledger Transaction
5. 写入 Ledger Entry
6. 更新 Ledger Balance
7. 写入 Outbox

COMMIT;
```

这样余额变化、账务分录、Outbox 事件在同一个事务中提交。

优点：

- 一致性强。
- 实现简单。
- 不需要分布式事务。
- 恢复机制明确。

缺点：

- Account 和 Ledger 的物理数据库边界不够独立。
- 后续服务拆分需要迁移数据及事务边界。

但对于资金核心，我认为初期可以优先采用这种方案。

## **8.3 方案 B：不同数据库，预留资金变更流程**

如果 Account 和 Ledger 使用不同数据库，则需要设计明确的跨服务流程。

```
Funds
  |
  v
Create Operation
  |
  v
Ledger Posting Request
  |
  v
Ledger Commit
  |
  v
Funds Balance Commit
  |
  v
Completed
```

这里必须定义清楚：

- 哪个系统是最终权威。
- 哪一步可以对外返回成功。
- 中间状态如何恢复。
- 如果一边成功、一边失败如何处理。
- 重复请求如何防止重复扣款。

对于普通客户扣款，建议以 Ledger 成功记账为必要条件，才对外确认资金操作完成。

如果 Ledger 已经记账，而 Account 更新失败，应该重试 Account 投影更新，而不是重新记账。

如果 Account 先更新成功，而 Ledger 失败，则必须进入明确的未完成状态，不能继续允许依赖该余额的后续资金操作。

## **8.4 建议的实际落地方式**

我建议采用渐进式架构：

**第一阶段：Account、Funds、Ledger 逻辑独立，物理上可以共用一个 MySQL 事务边界。**

**第二阶段：通过 Outbox 将账务事件同步到其他服务。**

**第三阶段：如果业务规模和团队边界要求，再拆分数据库，并设计可恢复的资金操作协议。**

不要为了微服务拆分而提前牺牲账务一致性。

# **九、资金操作接口设计**

建议 Funds 对外提供统一接口，业务系统不能直接操作余额。

## **9.1 冻结接口**

```
POST /api/v1/funds/holds
```

请求：

```
{
  "account_id": 10001,
  "asset_id": 1,
  "business_type": "CARD_AUTHORIZATION",
  "business_no": "AUTH202612090001",
  "amount": "100.00",
  "idempotency_key": "CARD_AUTH_202612090001"
}
```

响应：

```
{
  "operation_no": "FOP202612090001",
  "hold_no": "HOLD202612090001",
  "status": "SUCCESS"
}
```

## **9.2 释放接口**

```
POST /api/v1/funds/holds/{hold_no}/release
```

请求：

```
{
  "amount": "5.00",
  "idempotency_key": "RELEASE_202612090001"
}
```

## **9.3 冻结扣款接口**

```
POST /api/v1/funds/holds/{hold_no}/commit
```

请求：

```
{
  "amount": "95.00",
  "idempotency_key": "COMMIT_202612090001"
}
```

## **9.4 余额查询接口**

```
GET /api/v1/accounts/{account_id}/assets/{asset_id}/balance
```

响应：

```
{
  "account_id": 10001,
  "asset_id": 1,
  "total_balance": "1000.00",
  "available_balance": "900.00",
  "frozen_balance": "100.00",
  "version": 10
}
```

余额查询需要区分实时权威查询与缓存查询。对于扣款前的资金校验，应由 Funds 在权威事务中再次检查余额，不能依赖客户端之前查询到的余额。

# **十、账户系统如何支持支付、兑换和发卡**

同一套 Funds 操作可以支持不同业务，不需要每种业务开发独立的资金冻结模块。

| 业务场景   | 冻结     | 最终扣款    | 释放   |
| ------ | ------ | ------- | ---- |
| 法币出金   | 提交出金申请 | 银行付款确认  | 付款失败 |
| 数字资产提现 | 提现申请   | 链上转账确认  | 提现失败 |
| 兑换     | 用户确认报价 | 外部成交成功  | 成交失败 |
| 银行卡消费  | 授权批准   | 清算确认    | 授权撤销 |
| 企业支付   | 付款申请   | 收款方付款确认 | 付款失败 |
| 理财申购   | 申购申请   | 申购成功    | 申购失败 |

但这并不意味着所有业务都完全采用同一种外部执行状态机。

例如：

- 卡授权是同步实时决策。
- 银行出金可能有数小时或数天的状态不确定性。
- 链上提现可能需要等待网络确认。
- 兑换可能需要等待外部做市商成交。

Funds 统一资金操作，但业务执行过程仍由各业务域负责。

# **十一、账户状态与资金限制**

建议账户状态：

| 状态             | 含义   | 资金操作      |
| -------------- | ---- | --------- |
| ACTIVE         | 正常   | 正常操作      |
| FROZEN         | 账户冻结 | 禁止新的资金操作  |
| RESTRICTED     | 部分限制 | 按权限策略允许操作 |
| CLOSED         | 已关闭  | 禁止正常交易    |
| PENDING_REVIEW | 等待审核 | 根据风险策略限制  |

还需要区分：

- Account Status：账户状态。
- Asset Status：某个资产的状态。
- Hold Status：冻结状态。
- Business Status：业务订单状态。
- Ledger Status：账务状态。

例如：

一个用户的账户整体是 ACTIVE，但其 USDT-TRC20 资产可以因为网络维护而暂时 DISABLED。

不要用一个账户状态字段控制所有业务能力。

# **十二、异常恢复与定时任务**

Funds 需要有专门的恢复任务。

| 任务                        | 检查内容           | 处理方式        |
| ------------------------- | -------------- | ----------- |
| Funds Operation Recovery  | 长时间 PROCESSING | 查询业务状态并恢复   |
| Hold Expiry Check         | 过期冻结           | 先核对业务状态，再释放 |
| Account Ledger Check      | 余额差异           | 生成差异记录      |
| Duplicate Operation Check | 重复操作           | 幂等拦截        |
| Negative Balance Check    | 异常负余额          | 告警并冻结风险操作   |
| Outbox Recovery           | 未发送事件          | 重新投递        |
| Account Asset Check       | 账户资产状态异常       | 修复或人工处理     |

特别注意：

**冻结过期时间不等于自动释放时间。**

例如银行卡授权可能存在延迟清算。即使本地授权记录超过预期时间，也必须先查询 Processor 的授权和清算状态，再决定是否释放冻结资金。

# **十三、Account & Funds 验收标准**

建议至少设计以下测试场景：

| 测试场景         | 预期结果      |
| ------------ | --------- |
| 余额充足，正常冻结    | 成功        |
| 余额不足，冻结      | 失败        |
| 同一个冻结请求重复提交  | 只冻结一次     |
| 同一个释放请求重复提交  | 只释放一次     |
| 两个并发扣款超过余额   | 最多一个成功    |
| 部分冻结扣款       | 正确扣减      |
| 部分冻结释放       | 正确释放      |
| 同一账户跨币种操作    | 不混淆币种     |
| 两个账户相互转账     | 不产生资金丢失   |
| Ledger 入账失败  | 进入恢复状态    |
| Account 更新失败 | 可以恢复余额投影  |
| 进程崩溃后恢复      | 不重复扣款     |
| Kafka 重复消息   | 不重复执行资金操作 |
| 账户冻结后发起扣款    | 按限制策略拒绝   |

另外建议增加并发压力测试：

假设账户余额 10,000 USD，同时发起 1,000 个 20 USD 的扣款请求。

理论上最多成功 500 笔，最终余额必须为 0 USD，不允许出现负余额，也不能出现成功扣款但没有对应账务记录的情况。

# **十四、本阶段最终架构决策**

## **Account & Funds 设计结论**

1. 统一 USER / ORGANIZATION 账户主体。
2. 一个 Account 支持多个币种或链上资产。
3. Account 管理账户，Funds 管理资金生命周期。
4. Ledger 是复式账务权威数据源。
5. 采用 Available / Frozen / Total 余额模型。
6. 冻结记录独立建表，支持部分扣款和部分释放。
7. 使用条件更新、乐观锁和事务行锁控制并发。
8. 业务唯一键和资金操作幂等必须落到数据库唯一约束。
9. 优先保证资金操作和账务记录在可靠事务边界内提交。
10. Kafka 用于事件传播，不作为资金一致性的唯一保障。

## **十五、下一阶段：Ledger 详细设计**

Account & Funds 的设计完成后，第二阶段应该深入 Ledger。

我建议下一阶段重点围绕下面的结构展开：

```
Ledger
  |
  +---- Ledger Account
  |
  +---- Ledger Transaction
  |
  +---- Ledger Entry
  |
  +---- Ledger Balance
  |
  +---- Ledger Posting Rule
  |
  +---- Ledger Reversal
  |
  +---- Ledger Reconciliation
```

尤其需要深入以下问题：

1. 如何设计 MySQL 账务表，支持多币种、复式记账和高并发？
2. 如何设计借贷科目及用户资金负债、平台银行资产、渠道应收、卡组织应付款等科目？
3. 如何保证一笔业务只记账一次？
4. MySQL 主从复制、半同步复制、故障切换时如何避免已确认账务丢失？
5. 如何处理业务成功但账务失败、账务成功但余额投影更新失败？
6. 如何通过日终对账、余额校验、流水核对发现多账、少账和错账？

**这里我建议把 Ledger 作为第二份独立的详细设计文档，优先把 MySQL 表结构、记账事务、恢复机制和对账机制做实。** 这会直接决定后续 Payment、Card Issuing、Exchange 等模块的资金安全基础。