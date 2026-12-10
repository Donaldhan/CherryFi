# **Treasury & Reconciliation 详细设计文档 V1.0**

第五阶段进入资金管理与全链路对账设计。

前面四个阶段已经建立了 Account & Funds、Ledger、Payment Core 和 Card Issuing。本阶段要解决的是一个更高层次的问题：

**平台账面上有多少资金、实际托管了多少资金、对外有多少应收应付、资金是否真正完成交割，以及客户资产是否得到足额保障。**

这里需要明确一个核心区别：

- **Ledger** 回答：平台在账务上应该有多少资产、负债、收入和费用。
- **Treasury** 回答：平台实际控制多少银行资金、链上资产和可用流动性。
- **Clearing** 回答：平台与银行、Processor、做市商等外部机构之间形成了多少应收应付。
- **Settlement** 回答：这些应收应付是否已经通过银行转账或链上交易完成交割。
- **Reconciliation** 回答：业务记录、账务记录、外部机构记录和实际资产是否一致。

本设计继续沿用已经确定的资金基线：Account/Funds/Ledger 第一阶段同库同事务；冻结使用独立负债科目；Ledger Entry 不可变，余额快照可以重建。

# Treasury & Reconciliation 详细设计文档 V1.0

## 1. 设计目标与系统边界

### 1.1 建设目标

Treasury & Reconciliation 是国际支付平台的资金管理与核对中心。

平台同时管理法币和数字资产，资金分布在多个银行账户、支付渠道、Processor、做市商和区块链钱包中。

随着业务增长，可能出现以下情况：

- 用户账户已经入账，但银行资金尚未最终结算。
- 银行已经收到款项，但平台没有识别对应用户。
- 链上充值已经确认，但用户账户尚未入账。
- 用户提现已经扣款，但链上交易广播失败。
- 卡片清算已经形成应付款，但 Processor 尚未完成结算。
- 做市商已经完成兑换，但对应资金尚未交割。
- Ledger 显示有资产，但实际银行账户或钱包余额不足。
- 银行账户资金充足，但部分资金受到监管或合同限制，无法用于日常支付。

Treasury & Reconciliation 的目标是建立统一的资金视图和自动化核对体系。

主要建设目标：

1. 统一管理平台银行账户、链上钱包和外部机构资金账户。
2. 管理平台资金头寸和流动性。
3. 管理内部资金调拨及外部资金划转。
4. 跟踪 Clearing 与 Settlement 全生命周期。
5. 接入银行流水、Processor 对账单、做市商流水和链上数据。
6. 实现业务订单、Ledger、外部流水和实际资产多层对账。
7. 自动识别多记、少记、重复入账、漏记和资金短缺。
8. 建立对账差异处理、补记、冲正和审计机制。
9. 实现客户资产与客户负债的覆盖率核对。
10. 为财务、资金运营和管理层提供统一资金报表。

### 1.2 系统边界

Treasury 不负责替代 Ledger，也不负责直接修改用户余额。

| 模块                | 核心职责              |
| ----------------- | ----------------- |
| Account & Funds   | 用户和商户资金账户及余额控制    |
| Ledger            | 权威复式账务记录          |
| Payment           | 支付订单和渠道交易         |
| Card Issuing      | 卡授权、清算、退款和拒付      |
| Custody           | 链上钱包、地址、签名和链上资产管理 |
| Clearing          | 外部应收应付核算          |
| Settlement        | 银行或链上资金实际交割       |
| Treasury          | 平台资金账户、资金头寸和流动性管理 |
| Reconciliation    | 多系统、多机构和实际资产核对    |
| Risk & Compliance | 风险控制、监管限制和资金合规    |

### 1.3 总体架构

```
                  External Institutions
                           |
          +----------------+----------------+
          |                |                |
        Banks          Processors        Market Makers
          |                |                |
          +----------------+----------------+
                           |
                    External Data Hub
                           |
          +----------------+----------------+
          |                |                |
     Bank Statement   Processor Files   OTC Statements
          |                |                |
          +----------------+----------------+
                           |
                    Reconciliation
                           |
       +-------------------+-------------------+
       |                   |                   |
 Business Reconciliation  Ledger Reconciliation  Asset Reconciliation
       |                   |                   |
       +-------------------+-------------------+
                           |
                     Difference Center
                           |
                  Investigation / Repair
                           |
                     Ledger / Funds
                           |
                     Treasury
                           |
              Cash Position / Liquidity
                           |
                Funding / Settlement
```

链上资金数据通过独立的 Blockchain Data Adapter 接入：

```
Blockchain
    |
    v
RPC / Indexer
    |
    v
Chain Transaction & Wallet Balance
    |
    v
Custody
    |
    v
Reconciliation
```

### 1.4 设计原则

- Ledger 是账务事实的权威来源。
- 银行流水、Processor 对账单和链上数据是外部资金事实。
- Treasury 资金账户是平台实际资金位置的业务视图。
- Account Balance 不能替代 Ledger Balance。
- Ledger Balance 不能直接替代银行或链上实际余额。
- 不同币种必须分别核对，不能用美元估值总额掩盖某种币种短缺。
- 客户资产、平台自有资产和受限资金必须分开。
- 所有资金调拨和账务调整必须有业务依据及审计记录。
- 对账差异不能通过直接修改历史分录消除，只能通过有依据的补记或冲正处理。

---

## 2. Treasury 资金账户管理

### 2.1 资金账户分类

Treasury 管理的平台资金账户可以分为以下几类。

| 账户类型                 | 说明               | 示例             |
| -------------------- | ---------------- | -------------- |
| BANK_OPERATING       | 运营银行账户           | 平台日常运营账户       |
| BANK_CLIENT          | 客户资金托管账户         | 客户法币托管资金       |
| BANK_SETTLEMENT      | 外部结算账户           | Processor 结算账户 |
| BANK_RESERVE         | 备付或储备账户          | 风险准备金          |
| BANK_FEE             | 手续费收款账户          | 平台收入账户         |
| WALLET_HOT           | 热钱包              | 高频链上提现         |
| WALLET_WARM          | 温钱包              | 日常归集和资金调拨      |
| WALLET_COLD          | 冷钱包              | 长期资产存储         |
| PROCESSOR_BALANCE    | Processor 内部资金账户 | 卡结算余额          |
| MARKET_MAKER_BALANCE | 做市商资金账户          | OTC 结算余额       |

需要注意：Processor Balance 和 Market Maker Balance 不一定代表平台能够直接提取的现金。它们可能是对外部机构的应收款、预存资金或受合同限制的余额。

### 2.2 法币资金账户

建议每个银行账户都维护独立的资金档案。

例如：

```
Legal Entity A
    |
    +-- USD Client Bank Account
    |
    +-- EUR Client Bank Account
    |
    +-- USD Settlement Bank Account
    |
    +-- GBP Operating Bank Account
```

每个账户至少记录：

- Legal Entity。
- Bank Name。
- Bank Account Reference。
- Currency。
- Account Type。
- Country / Jurisdiction。
- Bank Account Status。
- Restricted Flag。
- Reconciliation Configuration。
- External Account Reference。

完整银行账号等敏感信息应加密存储，普通业务日志不得打印完整账号。

### 2.3 数字资产资金账户

数字资产需要同时区分：

- 链。
- Token。
- 钱包。
- 地址。
- 托管机构。
- 钱包用途。
- 资金归属。
- 资产可用性。

例如：

```
Custody
  |
  +-- Ethereum
  |     |
  |     +-- USDC Hot Wallet
  |     +-- USDC Warm Wallet
  |     +-- ETH Gas Wallet
  |
  +-- Tron
  |     |
  |     +-- USDT Hot Wallet
  |     +-- TRX Gas Wallet
  |
  +-- Bitcoin
        |
        +-- BTC Hot Wallet
        +-- BTC Cold Wallet
```

同一 Token 在不同链上必须视为不同资产。

例如：

```
USDT-ERC20
USDT-TRC20
USDT-Solana
```

不能只用 `USDT` 作为唯一资产标识。

推荐资产唯一标识：

```
asset_id
+ network_id
+ contract_address
```

对于原生资产，需要明确其原生资产标识及网络。

### 2.4 Treasury Account 与 Ledger Account 的关系

Treasury Account 表示实际资金位置。

Ledger Account 表示会计核算科目。

两者不是同一个概念。

例如：

```
Treasury Account:
USD Client Bank Account 001

Ledger Account:
银行存款-客户资金托管账户-USD
```

再例如：

```
Treasury Account:
Ethereum USDC Hot Wallet

Ledger Account:
数字资产-托管钱包-ETHEREUM-USDC
```

两者需要建立映射关系。

映射时至少考虑：

- Legal Entity。
- Currency / Asset。
- Network。
- Custody Provider。
- Account Purpose。
- Accounting Subject。

一个 Treasury Account 可能对应多个 Ledger Account 细分科目；多个实际账户也可能映射到同一上层会计科目。

因此映射需要支持一对多和多对一的受控关系，不能简单假设一一对应。

---

## 3. Treasury 资金头寸管理

### 3.1 什么是资金头寸？

资金头寸（Cash Position / Asset Position）表示平台在某个时点实际控制的资金情况。

例如：

```
USD：

客户资金银行账户：10,000,000 USD
Processor 预存余额： 1,000,000 USD
银行结算在途：       500,000 USD
受限资金：         2,000,000 USD
```

不能简单把以上金额全部当作可用资金。

Treasury 至少需要区分：

- Ledger Book Balance：账面余额。
- External Balance：外部机构报告的余额。
- Available Balance：可用余额。
- Pending Balance：在途资金。
- Restricted Balance：受限资金。
- Reserved Balance：已预留给业务的资金。
- Encumbered Balance：已经被质押、担保或其他义务占用的资金。

### 3.2 资金头寸计算

对于银行账户：

```
Available Cash
    = External Book Balance
    - Restricted Balance
    - Reserved Balance
    - Other Encumbrances
```

实际计算还需要考虑银行提供的可用余额和账面余额差异。

例如，银行可能已经记录一笔转账，但该笔资金仍处于冻结或待结算状态。

因此 Treasury 应保留银行提供的原始字段，而不是用一个公式覆盖所有银行业务规则。

对于数字资产：

```
Wallet Total Balance
    = Confirmed On-chain Balance

Wallet Available Balance
    = Total Balance
    - Locked Amount
    - Pending Outgoing Amount
    - Required Reserve
```

这里还需要考虑：

- 未达到确认数的充值。
- 已广播但未确认的提现。
- 链重组风险。
- UTXO 锁定。
- Token 合约冻结或黑名单。
- Gas 费用。
- MPC 签名待处理交易。

### 3.3 多维度头寸

资金头寸必须按多个维度统计：

```
Legal Entity
    |
    +-- Jurisdiction
          |
          +-- Currency / Asset
                |
                +-- Bank / Custodian
                      |
                      +-- Account / Wallet
                            |
                            +-- Available / Restricted / Pending
```

例如，USD 头寸：

| 资金位置           | 账面金额      | 受限金额      | 可用金额      |
| -------------- | --------- | --------- | --------- |
| 客户资金银行账户 A     | 5,000,000 | 1,000,000 | 4,000,000 |
| Processor 账户 B | 1,000,000 | 200,000   | 800,000   |
| 结算银行账户 C       | 2,000,000 | 0         | 2,000,000 |
| 合计             | 8,000,000 | 1,200,000 | 6,800,000 |

但这里的 6,800,000 USD 也不能自动视为可以自由调拨的资金。

还要考虑账户法律属性、客户资金隔离要求、结算用途和司法辖区限制。

**客户资金托管账户与平台运营账户即使都属于平台控制，也不能因此随意互相调拨。**

### 3.4 客户资金覆盖率

对于客户资金，建议建立独立覆盖率指标。

```
Customer Asset Coverage Ratio
    = Eligible Customer Assets
      / Customer Liabilities
```

例如：

```
客户 USD 负债：10,000,000 USD

符合条件的客户资产：10,200,000 USD

覆盖率：102%
```

但不能只计算一个全平台美元估值。

应该按以下维度独立核对：

- Legal Entity。
- Jurisdiction。
- Currency / Asset。
- Custody Location。
- Asset Eligibility。
- Encumbrance Status。

例如：

```
USD 客户负债：10,000,000 USD
USD 合格客户资产：10,200,000 USD

USDC 客户负债：5,000,000 USDC
USDC 合格客户资产：4,900,000 USDC
```

即使将两者按市场价格折算后总价值大于客户总负债，也不能说明 USDC 资产已经足额覆盖。

还要明确客户资产的法律归属和可用性。受限资产、尚未确认的链上资产、无法即时提取的第三方托管余额，不应未经政策批准就计入可用客户资产。

### 3.5 头寸快照

建议按固定周期生成资金头寸快照：

- 实时或分钟级：核心资金账户。
- 每小时：银行和 Processor 账户。
- 每日：完整资金头寸。
- 每日或每个账期：客户资产负债覆盖情况。

每个快照需要记录：

```
snapshot_id
legal_entity
currency
asset_id
treasury_account_id
external_balance
ledger_balance
available_balance
restricted_balance
pending_balance
snapshot_time
source_time
```

`source_time` 表示外部机构数据对应的时间，`snapshot_time` 表示平台实际生成快照的时间。

二者必须分开，避免把延迟数据误认为实时数据。

---

## 4. Settlement 结算系统设计

### 4.1 Clearing 与 Settlement 的关系

需要严格区分：

**Clearing：确定双方应该支付多少。**

**Settlement：实际完成资金交割。**

例如用户通过银行卡消费 100 USD：

```
用户消费 100 USD
       |
       v
Card Clearing
       |
       v
确认平台应付 Processor 100 USD
       |
       v
Settlement Order
       |
       v
平台银行账户转出 100 USD
       |
       v
银行确认付款成功
       |
       v
Settlement Completed
```

Clearing 成功不代表 Settlement 成功。

### 4.2 Settlement 类型

建议支持：

| 类型                   | 说明           |
| -------------------- | ------------ |
| BANK_TRANSFER        | 银行转账         |
| PROCESSOR_SETTLEMENT | Processor 结算 |
| CHAIN_TRANSFER       | 链上资金划转       |
| OTC_SETTLEMENT       | 做市商结算        |
| INTERNAL_TRANSFER    | 平台内部资金调拨     |
| REFUND_SETTLEMENT    | 退款资金结算       |
| FEE_SETTLEMENT       | 手续费结算        |

### 4.3 Settlement 状态机

```
CREATED
   |
   v
VALIDATING
   |
   v
APPROVED
   |
   v
PROCESSING
   |
   +----------------+
   |                |
   v                v
SUCCESS           UNKNOWN
                    |
                    v
                 QUERYING
                    |
              +-----+-----+
              |           |
              v           v
           SUCCESS      FAILED
```

补充状态：

- REJECTED：业务或合规检查拒绝。
- CANCELLED：执行前取消。
- MANUAL_REVIEW：无法自动确认。
- REVERSED：原结算已经成功，之后又发生独立的反向资金事件。

UNKNOWN 特别重要。

例如平台调用银行转账 API：

```
平台发起转账
      |
      v
银行已经处理
      |
      v
响应网络超时
```

平台不知道银行是否已经完成付款。

此时不能重新发起一笔新付款。

必须使用银行提供的交易查询接口、原始幂等参考号或银行流水确认原交易状态。

### 4.4 Settlement 核心流程

以法币出金为例：

```
Payment Order
      |
      v
Funds HOLD
      |
      v
Risk / Compliance Check
      |
      v
Settlement Order
      |
      v
Treasury Account Check
      |
      v
Bank Transfer Request
      |
      v
Bank Processing
      |
      +-------------------+
      |                   |
      v                   v
   SUCCESS              UNKNOWN
      |                   |
      v                   v
Funds COMMIT          Status Query
      |                   |
      v                   v
Ledger Posting        SUCCESS / FAILED
      |                   |
      v                   v
Payment Completed    Commit / Release
```

注意：上图是业务逻辑示意。对于已经发起但状态不确定的银行转账，资金必须保持冻结，不能仅因为请求超时就执行 Release。

### 4.5 Settlement 与 Ledger

例如平台向 Processor 支付 100 USD。

在确认清算义务时：

| 科目               | 借方  | 贷方  |
| ---------------- | --- | --- |
| 用户卡授权冻结负债        | 100 | 0   |
| 应付 Processor 清算款 | 0   | 100 |

实际付款成功时：

| 科目               | 借方  | 贷方  |
| ---------------- | --- | --- |
| 应付 Processor 清算款 | 100 | 0   |
| 银行存款-结算账户        | 0   | 100 |

如果银行转账失败，则不能因为失败通知就删除应付款。

需要根据失败的实际原因决定：

- 继续重试原结算。
- 取消尚未发生的付款指令。
- 将应付款重新分类。
- 如果原交易已经记账但后续确实需要冲正，新增反向分录。

### 4.6 Settlement 批次

大量小额付款可以聚合为一个 Settlement Batch。

例如：

```
Settlement Batch 20261210-001

Payment A：100 USD
Payment B：200 USD
Payment C：300 USD

Batch Amount：600 USD
```

建议支持：

- Batch 创建。
- Batch 审核。
- Batch 执行。
- Batch 结果确认。
- Batch 与银行流水核对。
- 单笔付款失败处理。

批次成功不代表批次内每笔付款都成功。

需要记录批次与明细之间的关联，并支持部分成功。

---

## 5. 资金调拨与流动性管理

### 5.1 资金调拨场景

平台日常需要在不同账户之间调拨资金。

例如：

- 银行运营账户向结算账户补充资金。
- Processor 账户补充预存资金。
- 热钱包向温钱包归集。
- 温钱包向热钱包补充提现资金。
- 不同银行之间调拨资金。
- 不同托管机构之间转移资产。

### 5.2 调拨类型

建议区分：

**内部账务调拨：**

仅在平台内部账户之间转移，不涉及外部真实资金移动。

**外部资金调拨：**

需要调用银行或区块链执行实际资金转移。

例如平台两个银行账户：

```
Bank A：1,000,000 USD
Bank B：  100,000 USD
```

调拨 200,000 USD：

```
Bank A -> Bank B
```

必须区分：

- 调拨指令已创建。
- 银行已受理。
- 银行资金已扣除。
- 目标银行账户已到账。
- 调拨已完成。

不能只根据银行受理通知就认定资金已经到达目标账户。

### 5.3 资金调拨状态机

```
CREATED
   |
   v
APPROVED
   |
   v
PROCESSING
   |
   +----------+
   |          |
   v          v
SUCCESS     UNKNOWN
               |
               v
            QUERYING
               |
         +-----+-----+
         |           |
         v           v
      SUCCESS      FAILED
```

### 5.4 流动性预测

Treasury 不仅要知道当前有多少钱，还要预测未来的资金需求。

建议收集：

- 用户提现申请。
- 银行出金指令。
- 卡片清算应付款。
- Processor 预存款要求。
- 做市商保证金要求。
- 预计充值和入金。
- 链上提现需求。
- Gas 费用需求。
- 资金调拨在途金额。

例如：

```
未来 24 小时 USD 资金需求：

用户提现：          1,000,000 USD
卡片清算：            500,000 USD
Processor 补款：      200,000 USD
预计退款：            100,000 USD

合计：              1,800,000 USD
```

假设可用资金只有 1,500,000 USD，则存在 300,000 USD 的潜在资金缺口。

Treasury 应提前发出流动性预警。

### 5.5 流动性风险控制

建议设置：

- 最低账户余额。
- 最低热钱包余额。
- Processor 预存款下限。
- 单银行集中度限制。
- 单托管机构集中度限制。
- 单链资产敞口限制。
- 单日资金调拨限额。
- 大额资金双人审批。
- 紧急资金调拨审批。
- 资金短缺熔断。

需要区分客户资金与平台自有资金的调度权限。客户资金不能因为平台自身流动性不足而被随意挪用。

---

## 6. External Data Hub 外部数据接入

### 6.1 数据来源

Reconciliation 依赖多个外部数据源。

| 数据源        | 数据内容        | 接入方式               |
| ---------- | ----------- | ------------------ |
| 银行         | 余额、收款、付款、费用 | API、SFTP、ISO 20022 |
| Processor  | 卡交易、清算、退款   | API、Webhook、文件     |
| 做市商        | RFQ、成交、结算   | API、文件             |
| 区块链        | 交易、区块、钱包余额  | RPC、Indexer        |
| 托管机构       | 钱包余额、提现记录   | API、文件             |
| 内部 Payment | 支付订单、渠道状态   | 数据库、Outbox         |
| Ledger     | 分录、科目余额     | 数据库、快照             |
| Account    | 用户资金余额      | 数据库、接口             |

### 6.2 银行流水

建议支持不同银行格式：

- ISO 20022 camt.052：账户报告。
- ISO 20022 camt.053：银行对账单。
- ISO 20022 camt.054：借贷通知。
- MT940：传统银行对账单格式。
- BAI2：银行余额和交易报告。
- 银行自定义 CSV、Excel 文件。

具体支持哪些格式取决于合作银行。

### 6.3 外部流水标准化

不同机构的原始数据格式不一致，需要统一成标准模型。

建议标准字段：

```
external_transaction_id
external_account_id
institution_code
transaction_type
direction
currency
amount
fee_amount
balance_after
counterparty_reference
payment_reference
bank_reference
processor_reference
transaction_time
value_date
status
raw_data_reference
```

必须保留：

- 原始文件或原始报文。
- 原始字段。
- 标准化结果。
- 解析版本。
- 文件哈希。
- 数据来源。
- 接收时间。
- 业务发生时间。

原始外部流水应作为证据保留，不允许为了适配业务字段而覆盖原始数据。

### 6.4 数据接入幂等

文件级：

```
institution_code
+ file_id
+ file_checksum
```

交易级：

```
institution_code
+ external_transaction_id
```

如果机构没有提供唯一交易 ID，需要根据可用字段构建候选指纹，并结合金额、时间、账户、方向和参考号进行匹配。

但候选指纹不能作为绝对唯一事实，因为真实业务中可能存在相同金额、相同时间的多笔交易。

### 6.5 数据接入状态

```
RECEIVED
   |
   v
VALIDATING
   |
   v
PARSED
   |
   v
NORMALIZED
   |
   v
READY_FOR_RECON
   |
   v
RECONCILED
```

异常状态：

- INVALID_FILE
- PARSE_FAILED
- DUPLICATE
- PARTIAL_SUCCESS
- MANUAL_REVIEW

文件解析失败不能直接删除文件，应保留原始文件并进入异常处理。

---

## 7. Reconciliation 对账总体设计

### 7.1 对账分类

建议建设七类对账。

| 对账类型                                    | 核对对象                                | 主要目的        |
| --------------------------------------- | ----------------------------------- | ----------- |
| Business Reconciliation                 | 业务订单与业务事件                           | 业务是否完整      |
| Account-Ledger Reconciliation           | Account 与 Ledger                    | 用户余额是否一致    |
| Bank Reconciliation                     | 银行流水与 Ledger                        | 法币实际资金是否一致  |
| Processor Reconciliation                | Processor 与 Card / Payment / Ledger | 外部渠道交易是否一致  |
| Blockchain Reconciliation               | 链上交易与 Custody / Ledger              | 链上资产是否一致    |
| OTC Reconciliation                      | 做市商成交与 Exchange / Ledger            | 兑换成交和结算是否一致 |
| Customer Asset Liability Reconciliation | 客户资产与客户负债                           | 客户资产是否足额覆盖  |

### 7.2 对账的三个核心维度

每笔资金业务至少需要核对三个层次：

```
Business
   |
   v
Ledger
   |
   v
External Financial Evidence
```

例如用户充值 1,000 USD：

1. Payment Order：充值订单是否成功？
2. Ledger：是否正确增加用户负债并记录银行存款或渠道应收？
3. Bank Statement：银行是否实际收到对应资金？

只核对前两层，无法证明平台实际收到资金。

只核对银行流水和 Ledger，也无法证明这笔资金已经正确归属给用户。

### 7.3 对账时点

对账可以分为：

- 实时对账：关键资金事件的即时核验。
- 准实时对账：分钟级任务。
- 日终对账：银行和 Processor 文件核对。
- 月末对账：财务账期核对。
- 专项对账：异常资金、历史差异、监管检查。

实时核验与批量对账互相补充，不应该因为每天有日终对账，就允许实时资金错误持续存在。

---

## 8. Business Reconciliation 业务对账

### 8.1 业务对账目标

确保每笔应该产生资金变化的业务，都有相应的账务事件。

例如：

```
Payment Order SUCCESS
       |
       v
Ledger Transaction POSTED
```

需要检查：

- 业务成功但没有 Ledger 记录。
- Ledger 有记录但没有对应业务。
- 同一业务重复记账。
- 业务金额与记账金额不一致。
- 业务币种与记账币种不一致。
- 退款金额超过原始交易可退款金额。
- 提现成功但资金没有最终扣减。
- 业务失败但用户资金仍然冻结。

### 8.2 对账规则示例

规则一：支付成功但没有记账。

```
SELECT
    p.payment_no,
    p.currency,
    p.amount,
    p.status
FROM payment_order p
LEFT JOIN ledger_transaction l
    ON l.business_no = p.payment_no
   AND l.business_type = 'PAYMENT'
   AND l.business_event_type = 'PAYMENT_SUCCESS'
WHERE p.status = 'SUCCESS'
  AND l.id IS NULL;
```

实际 SQL 需要根据 Payment 和 Ledger 的事件级幂等键设计调整。

规则二：账务记录找不到业务订单。

```
SELECT
    l.id,
    l.business_no,
    l.business_type,
    l.business_event_type
FROM ledger_transaction l
LEFT JOIN payment_order p
    ON p.payment_no = l.business_no
WHERE l.business_type = 'PAYMENT'
  AND p.id IS NULL;
```

这类差异可能是历史数据、业务数据清理或业务编号关联错误，不能未经调查直接冲正。

规则三：业务金额和 Ledger 金额不一致。

需要先将业务事件映射到正确的 Ledger Transaction / Entry，并根据事件类型比较金额、币种和手续费。

不能简单比较一笔业务所有 Ledger Entry 的金额总和，因为借贷分录本身需要平衡，且可能存在冻结、手续费、汇率差额和多阶段记账。

### 8.3 业务对账事件

建议将所有资金业务统一抽象为：

```
business_type
business_no
business_event_type
event_id
amount
currency
occurred_at
```

这样可以支持：

```
PAYMENT_CREATED
PAYMENT_SUCCESS
PAYMENT_REFUND
PAYMENT_REVERSED

CARD_AUTHORIZATION
CARD_CAPTURE
CARD_REVERSAL
CARD_REFUND
CARD_CHARGEBACK

DEPOSIT_CONFIRMED
WITHDRAWAL_COMMITTED
EXCHANGE_EXECUTED
```

Ledger 使用事件级唯一键，避免同一业务多个合法资金阶段被错误地限制成只能记账一次。

---

## 9. Account-Ledger Reconciliation

### 9.1 对账目标

Account 是用户资金控制和查询视图。

Ledger 是权威复式账务记录。

二者需要保持一致。

根据之前确定的冻结科目设计：

```
Account Total Balance
    = Ledger 用户资金负债总额

Account Available Balance
    = Ledger 用户可用资金负债余额

Account Frozen Balance
    = Ledger 用户冻结资金负债余额
```

以上映射需要按账户、币种、资产和法律实体维度核对。

### 9.2 账户余额对账

建议每日核对：

```
Account Balance
       |
       v
Ledger Account Balance
       |
       v
Ledger Entry Recalculation
```

至少进行两组核对：

第一组：

Account Balance 与 Ledger Balance 比较。

第二组：

Ledger Balance 与 Ledger Entry 累计结果比较。

这样可以发现：

- Account 更新成功但 Ledger 更新失败。
- Ledger Entry 存在但 Ledger Balance 更新错误。
- Ledger Balance 被错误修改。
- 账户余额投影数据损坏。
- 账户缺少对应币种记录。

### 9.3 双向核对

不能只从 Account 出发查询 Ledger。

还必须从 Ledger 出发查找没有对应 Account Asset / Account Balance 的记录。

否则会漏掉：

```
Ledger 有余额
Account 没有记录
```

也不能只对比 Total Balance。

必须分别核对：

- Total。
- Available。
- Frozen。
- 每种币种。
- 每种链上资产。
- 每个账户。

### 9.4 余额重建

如果 Ledger Balance 与 Ledger Entry 不一致：

1. 生成差异记录。
2. 确定重建范围和截止账务时间。
3. 从可信期初余额和不可变 Ledger Entry 重新计算。
4. 写入影子余额表。
5. 比较影子余额与当前余额。
6. 审核后切换。
7. 记录重建任务、操作者和结果。

生产环境不应在持续写入期间直接覆盖正在使用的余额表。

---

## 10. Bank Reconciliation 银行对账

### 10.1 对账目标

银行对账是核实法币实际资金的重要环节。

需要核对：

```
Bank Statement
       |
       v
Treasury Account
       |
       v
Ledger Bank Account
       |
       v
Payment / Settlement
```

### 10.2 银行流水匹配

匹配优先级：

1. 银行交易唯一 ID。
2. 平台付款或收款 Reference。
3. End-to-End ID / Payment Reference。
4. 对手方账号及交易方向。
5. 币种和金额。
6. 交易时间和价值日期。

对于无法唯一匹配的流水，进入候选匹配或人工处理。

不能只使用金额和日期匹配。

### 10.3 银行入金对账

例如用户充值 1,000 USD：

银行流水：

```
Bank Credit:
+1,000 USD
Reference: PAY123
```

平台 Payment：

```
Payment No: PAY123
Amount: 1,000 USD
Status: SUCCESS
```

Ledger：

```
借：银行存款 / 渠道应收       1,000
贷：用户可用资金负债         1,000
```

需要核对：

- 银行流水存在。
- Payment Order 存在。
- Ledger Entry 存在。
- 金额一致。
- 币种一致。
- Reference 一致。
- 银行实际入账状态符合业务可用资金政策。

如果银行已经收到款项，但无法识别用户，应进入 Unallocated Funds。

如果 Payment 已成功，但银行流水尚未出现，需要根据渠道特性判断是否属于正常在途、数据延迟或异常入账。

### 10.4 银行出金对账

例如平台向用户支付 500 USD：

银行流水：

```
Bank Debit:
-500 USD
Reference: WD123
```

平台 Payment：

```
Withdrawal No: WD123
Status: SUCCESS
```

Ledger：

```
借：用户可用资金负债         500
贷：银行存款 / 结算资金      500
```

这里需要明确业务记账时间与银行实际付款时间的区别。

如果平台采用先扣用户资金、后执行银行转账的流程，则中间可能出现：

```
借：用户可用资金负债
贷：待结算资金 / 应付用户款
```

待银行付款成功后，再：

```
借：待结算资金 / 应付用户款
贷：银行存款
```

这样可以将用户资金扣减与银行实际交割分开核算。

### 10.5 银行对账差异

| 差异               | 可能原因        | 处理方式              |
| ---------------- | ----------- | ----------------- |
| Bank 有、Payment 无 | 未识别入金       | Unallocated Funds |
| Payment 有、Bank 无 | 在途、延迟、失败    | 查询渠道或银行           |
| Bank 有、Ledger 无  | 漏记账         | 核验后补记             |
| Ledger 有、Bank 无  | 未结算、错误记账    | 调查并按事实调整          |
| 金额不一致            | 手续费、汇差、部分付款 | 拆分核算              |
| 重复流水             | 文件重复或外部重复   | 幂等去重              |
| 方向不一致            | 退款、退回、冲正    | 识别原交易和反向事件        |

### 10.6 ACH 退回和银行退汇

美国 ACH 等支付方式可能存在退回、拒付或后续资金回撤。

不能在收到初始入账通知时，就认为资金绝对不可撤销。

应当：

- 根据渠道最终性定义资金状态。
- 对存在退回风险的入金采用风险控制策略。
- 记录 ACH Return Code 等外部原因。
- 收到退回后创建新的资金事件。
- 通过新的 Ledger 分录处理资金回退。
- 对已使用的资金建立应收或风险敞口核算。

不能直接修改原始入金分录。

---

## 11. Blockchain Reconciliation 链上对账

### 11.1 对账目标

数字资产需要核对：

```
Blockchain
    |
    v
Wallet Address
    |
    v
Custody
    |
    v
Deposit / Withdrawal
    |
    v
Ledger
    |
    v
Treasury Position
```

核心问题：

- 平台钱包实际持有多少资产？
- 每笔链上入账是否被正确识别？
- 用户充值是否正确入账？
- 提现是否真正广播和确认？
- 钱包内部余额是否和链上余额一致？
- 归集交易是否重复识别？
- 链重组是否导致充值状态发生变化？

### 11.2 链上充值对账

以 Ethereum USDC 为例：

```
User Deposit Address
        |
        v
Blockchain Transfer
        |
        v
Indexer Detects Transaction
        |
        v
Confirmations Check
        |
        v
Risk / Compliance Check
        |
        v
Deposit Order
        |
        v
Ledger Posting
        |
        v
Account Credit
```

建议核对：

- `chain_id`。
- `tx_hash`。
- `event_index` 或日志索引。
- Token Contract。
- 收款地址。
- 金额。
- 区块高度。
- 区块哈希。
- 确认数。
- 充值订单。
- Ledger 记账记录。

交易唯一键应至少考虑：

```
chain_id + tx_hash + event_index
```

不能只用 tx_hash，因为一笔交易可能包含多个 Token Transfer 事件。

### 11.3 链上提现对账

核对：

- Withdrawal Order。
- Funds Hold。
- Signer Request。
- Signed Transaction。
- Broadcast Transaction。
- Tx Hash。
- 链上确认状态。
- 最终 Ledger Commit。
- 实际网络手续费。

需要区分：

```
CREATED
APPROVED
SIGNING
SIGNED
BROADCAST
CONFIRMING
CONFIRMED
FAILED
UNKNOWN
```

广播超时不等于交易失败。

如果交易已经广播但响应丢失，应通过交易哈希、nonce 或链上状态查询原交易。

### 11.4 链重组处理

区块链可能发生短暂链重组。

假设充值交易已经被 Indexer 识别，但所在区块随后被移出主链。

如果平台已经给用户入账，就可能产生实际资产缺口。

因此：

- 不同链采用不同确认策略。
- 低确认数不能一律视为最终确认。
- 保留区块高度和区块哈希。
- 检测 canonical block 变化。
- 记录充值确认状态变化。
- 对已入账但发生链重组的充值触发异常资金处理。
- 必要时冻结相关用户资金或形成风险应收。

不同链的最终性机制不同，不能统一使用一个固定确认数。

### 11.5 钱包余额核对

建议每日或按风险等级周期性核对：

```
On-chain Wallet Balance
    vs
Custody Wallet Balance
    vs
Treasury Wallet Position
    vs
Ledger Asset Balance
```

必须排除：

- 未确认交易。
- 内部转账重复统计。
- 已花费 UTXO。
- Gas 资产。
- Token 合约冻结余额。
- 受限地址余额。
- 归集过程中的重复计算。

BTC 等 UTXO 链不能简单按地址余额累计替代完整 UTXO 核对。

---

## 12. Processor 与 OTC 对账

### 12.1 Processor 对账

需要核对：

- Processor Transaction。
- Payment Order。
- Card Authorization。
- Card Clearing。
- Refund。
- Chargeback。
- Processor Fee。
- Processor Balance。
- Processor Settlement。
- 银行实际结算流水。

例如卡消费 100 USD，Processor 最终结算 98 USD，手续费 2 USD：

具体会计处理需要依据费用承担方和合同确定。

一种示意分录：

| 科目               | 借方  | 贷方 |
| ---------------- | --- | -- |
| 应收 Processor 清算款 | 100 | 0  |
| Processor 手续费    | 2   | 0  |
| 银行存款             | 0   | 98 |
| 其他结算调整           | 0   | 4  |

上述示例仅用于说明分拆核算，实际借贷关系必须根据平台在交易中是收款方、付款方还是费用承担方重新确定，不能机械套用。

### 12.2 OTC 对账

外部做市商需要核对：

- RFQ Request。
- Quote。
- Quote Acceptance。
- Trade Execution。
- Trade Confirmation。
- Settlement Instruction。
- 实际交割。
- 手续费。
- 汇率差异。

例如：

```
平台卖出：100,000 USDC
平台买入： 99,800 USD
```

需要核对：

- 交易方向。
- 交易币种。
- 交易数量。
- 报价。
- 成交价格。
- 手续费。
- 实际到账金额。
- 对手方结算状态。

特别注意：

**外部成交成功不代表资金已经到账。**

如果做市商已经确认成交，但资金未交割，需要记录未结算应收应付，并根据风险政策控制后续交易额度。

---

## 13. Reconciliation 差异中心

### 13.1 差异分类

建议建立统一差异类型：

| 差异类型              | 说明     |
| ----------------- | ------ |
| MISSING_BUSINESS  | 业务记录缺失 |
| MISSING_LEDGER    | 账务记录缺失 |
| MISSING_EXTERNAL  | 外部流水缺失 |
| DUPLICATE         | 重复记录   |
| AMOUNT_MISMATCH   | 金额不一致  |
| CURRENCY_MISMATCH | 币种不一致  |
| STATUS_MISMATCH   | 状态不一致  |
| TIMING_DIFFERENCE | 时间差异   |
| ACCOUNT_MISMATCH  | 账户不一致  |
| ASSET_SHORTFALL   | 资产短缺   |
| UNALLOCATED_FUNDS | 未识别资金  |
| SETTLEMENT_FAILED | 结算失败   |
| CHAIN_REORG       | 链重组异常  |

### 13.2 差异状态机

```
DISCOVERED
    |
    v
CLASSIFIED
    |
    v
INVESTIGATING
    |
    +---------------------+
    |          |          |
    v          v          v
AUTO_RESOLVED MANUAL_FIX  ESCALATED
               |          |
               v          v
           VERIFYING   INVESTIGATING
               |
               v
            RESOLVED
```

建议额外保留：

- IGNORE_WITH_REASON：经审批确认属于可接受差异。
- REOPENED：已经解决但后续重新发现问题。

忽略差异必须保留原因、审批人和有效期，不能直接删除。

### 13.3 差异处理原则

根据差异来源选择处理方式：

**业务记录缺失：**

查找原始支付、卡片或链上事件，必要时恢复业务记录。

**Ledger 缺失：**

核实外部资金事实、业务状态和原始资金事件后，通过正式记账流程补记。

**Ledger 多记：**

确认错误来源后，通过冲正或调整分录纠正。

**外部流水缺失：**

向银行、Processor 或托管机构查询，不应直接修改 Ledger。

**金额差异：**

识别手续费、汇率、部分清算、退款和资金在途等原因。

**资产短缺：**

立即告警，按法律实体和币种冻结相关风险操作，并启动资金风险处理流程。

### 13.4 人工处理权限

差异处理需要角色分离：

- 发现差异：Reconciliation。
- 调查差异：Finance / Operations。
- 提交修复：业务或账务操作人员。
- 审批修复：授权审批人员。
- 执行记账：Ledger Service。
- 验证结果：Reconciliation。

不能允许一个操作人员自行发现差异、修改账务并审批自己的修复。

---

## 14. MySQL 数据模型设计

以下是核心表结构草案，实际实现时需要结合已有 Account、Ledger、Payment 和 Custody 表统一主键及字段规范。

### 14.1 treasury_account

```
CREATE TABLE treasury_account (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    account_no VARCHAR(64) NOT NULL,

    legal_entity_id BIGINT NOT NULL,

    account_name VARCHAR(128) NOT NULL,

    account_type VARCHAR(32) NOT NULL,

    institution_code VARCHAR(64),

    external_account_ref VARCHAR(128),

    currency VARCHAR(16) NOT NULL,

    network_id VARCHAR(64),

    asset_id BIGINT,

    custody_provider VARCHAR(64),

    jurisdiction VARCHAR(32),

    restricted_flag TINYINT NOT NULL DEFAULT 0,

    status VARCHAR(32) NOT NULL,

    created_at DATETIME(3) NOT NULL,

    updated_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_account_no (account_no),

    KEY idx_entity_currency (
        legal_entity_id,
        currency
    )

) ENGINE=InnoDB;
```

### 14.2 treasury_account_balance

```
CREATE TABLE treasury_account_balance (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    treasury_account_id BIGINT NOT NULL,

    currency VARCHAR(16) NOT NULL,

    book_balance DECIMAL(24, 8) NOT NULL DEFAULT 0,

    available_balance DECIMAL(24, 8) NOT NULL DEFAULT 0,

    restricted_balance DECIMAL(24, 8) NOT NULL DEFAULT 0,

    pending_in_balance DECIMAL(24, 8) NOT NULL DEFAULT 0,

    pending_out_balance DECIMAL(24, 8) NOT NULL DEFAULT 0,

    version BIGINT NOT NULL DEFAULT 0,

    updated_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_account_currency (
        treasury_account_id,
        currency
    )

) ENGINE=InnoDB;
```

注意：这里的余额是 Treasury 业务视图，不是外部银行或链上数据的权威替代品。

银行实际余额、银行可用余额、链上余额必须保留原始来源和更新时间。

### 14.3 treasury_position_snapshot

```
CREATE TABLE treasury_position_snapshot (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    snapshot_no VARCHAR(64) NOT NULL,

    legal_entity_id BIGINT NOT NULL,

    treasury_account_id BIGINT NOT NULL,

    currency VARCHAR(16) NOT NULL,

    external_balance DECIMAL(24, 8),

    ledger_balance DECIMAL(24, 8),

    available_balance DECIMAL(24, 8),

    restricted_balance DECIMAL(24, 8),

    pending_balance DECIMAL(24, 8),

    source_time DATETIME(3),

    snapshot_time DATETIME(3) NOT NULL,

    created_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_snapshot (
        snapshot_no,
        treasury_account_id,
        currency
    ),

    KEY idx_snapshot_time (snapshot_time)

) ENGINE=InnoDB;
```

### 14.4 settlement_order

```
CREATE TABLE settlement_order (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    settlement_no VARCHAR(64) NOT NULL,

    settlement_type VARCHAR(32) NOT NULL,

    legal_entity_id BIGINT NOT NULL,

    source_account_id BIGINT,

    target_account_id BIGINT,

    external_reference VARCHAR(128),

    currency VARCHAR(16) NOT NULL,

    amount DECIMAL(24, 8) NOT NULL,

    fee_amount DECIMAL(24, 8) NOT NULL DEFAULT 0,

    status VARCHAR(32) NOT NULL,

    idempotency_key VARCHAR(128) NOT NULL,

    submitted_at DATETIME(3),

    completed_at DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    updated_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_settlement_no (settlement_no),

    UNIQUE KEY uk_idempotency (idempotency_key),

    KEY idx_status_created (
        status,
        created_at
    )

) ENGINE=InnoDB;
```

### 14.5 external_statement_file

```
CREATE TABLE external_statement_file (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    institution_code VARCHAR(64) NOT NULL,

    account_ref VARCHAR(128),

    file_id VARCHAR(128) NOT NULL,

    file_name VARCHAR(256),

    file_checksum VARCHAR(128) NOT NULL,

    file_format VARCHAR(32),

    file_status VARCHAR(32) NOT NULL,

    record_count INT NOT NULL DEFAULT 0,

    success_count INT NOT NULL DEFAULT 0,

    failure_count INT NOT NULL DEFAULT 0,

    statement_date DATE,

    received_at DATETIME(3) NOT NULL,

    processed_at DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_institution_file (
        institution_code,
        file_id,
        file_checksum
    )

) ENGINE=InnoDB;
```

### 14.6 external_transaction

```
CREATE TABLE external_transaction (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    institution_code VARCHAR(64) NOT NULL,

    external_transaction_id VARCHAR(128) NOT NULL,

    external_account_ref VARCHAR(128),

    transaction_type VARCHAR(32),

    direction VARCHAR(16) NOT NULL,

    currency VARCHAR(16) NOT NULL,

    amount DECIMAL(24, 8) NOT NULL,

    fee_amount DECIMAL(24, 8) NOT NULL DEFAULT 0,

    counterparty_reference VARCHAR(128),

    payment_reference VARCHAR(128),

    transaction_time DATETIME(3),

    value_date DATE,

    source_file_id BIGINT,

    raw_data_reference VARCHAR(256),

    reconcile_status VARCHAR(32) NOT NULL,

    created_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_external_tx (
        institution_code,
        external_transaction_id
    ),

    KEY idx_payment_reference (payment_reference),

    KEY idx_transaction_time (transaction_time)

) ENGINE=InnoDB;
```

如果机构没有稳定的外部交易 ID，应使用独立的去重策略和人工复核，而不是为其虚构一个绝对唯一的交易编号。

### 14.7 reconciliation_task

```
CREATE TABLE reconciliation_task (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    task_no VARCHAR(64) NOT NULL,

    task_type VARCHAR(32) NOT NULL,

    legal_entity_id BIGINT,

    currency VARCHAR(16),

    business_date DATE,

    source_system VARCHAR(64),

    target_system VARCHAR(64),

    status VARCHAR(32) NOT NULL,

    total_count BIGINT NOT NULL DEFAULT 0,

    matched_count BIGINT NOT NULL DEFAULT 0,

    unmatched_count BIGINT NOT NULL DEFAULT 0,

    difference_count BIGINT NOT NULL DEFAULT 0,

    started_at DATETIME(3),

    finished_at DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_task_no (task_no),

    KEY idx_type_date (
        task_type,
        business_date
    )

) ENGINE=InnoDB;
```

### 14.8 reconciliation_difference

```
CREATE TABLE reconciliation_difference (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    difference_no VARCHAR(64) NOT NULL,

    task_id BIGINT NOT NULL,

    difference_type VARCHAR(32) NOT NULL,

    severity VARCHAR(16) NOT NULL,

    business_no VARCHAR(128),

    ledger_transaction_id BIGINT,

    external_transaction_id BIGINT,

    currency VARCHAR(16),

    expected_amount DECIMAL(24, 8),

    actual_amount DECIMAL(24, 8),

    difference_amount DECIMAL(24, 8),

    status VARCHAR(32) NOT NULL,

    reason VARCHAR(512),

    resolution_action VARCHAR(64),

    resolved_by VARCHAR(64),

    approved_by VARCHAR(64),

    resolved_at DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_difference_no (difference_no),

    KEY idx_task_status (
        task_id,
        status
    ),

    KEY idx_business_no (business_no)

) ENGINE=InnoDB;
```

### 14.9 reconciliation_match

建议额外建立匹配关系表：

```
id
task_id
source_record_id
target_record_id
match_rule
match_score
match_status
matched_at
```

支持一对一、一对多、多对一匹配关系。

例如一笔银行批量入账可能对应多个 Payment Order；一笔支付也可能因为分拆结算对应多条银行流水。

不能假设所有对账都是一对一。

---

## 15. 对账引擎设计

### 15.1 整体处理流程

```
External Data Ingestion
          |
          v
Data Normalization
          |
          v
Create Reconciliation Task
          |
          v
Load Source Records
          |
          v
Match by Rules
          |
    +-----+------+
    |            |
    v            v
 MATCHED      UNMATCHED
    |            |
    v            v
 VERIFY       Difference
    |            |
    v            v
 COMPLETED   Investigation
```

### 15.2 匹配策略

建议采用多级匹配：

**一级：精确 ID 匹配**

例如：

```
payment_reference
processor_transaction_id
tx_hash + event_index
settlement_reference
```

**二级：业务关联匹配**

例如：

```
business_no
account_id
external_reference
```

**三级：金额和时间窗口匹配**

例如：

```
currency
amount
direction
transaction_time
counterparty
```

**四级：人工复核**

对存在多个候选记录的情况，不应自动选择一个看似最接近的结果。

### 15.3 金额差异处理

金额匹配不能一律使用固定误差容忍值。

需要根据币种精度和业务规则确定：

- 货币最小单位。
- 手续费是否单独扣除。
- 汇率转换精度。
- 舍入规则。
- 部分支付。
- 部分清算。
- 网络手续费。
- 银行费用承担方式。

对同币种金额应尽可能使用最小单位整数或定点数精确比较。

跨币种交易不能直接比较原始金额，必须有明确的汇率和换算依据。

### 15.4 对账任务幂等

建议任务唯一键：

```
task_type
+ legal_entity_id
+ source_system
+ target_system
+ business_date
+ currency
```

同一任务重复触发时，应返回已有任务或按明确的版本策略创建新任务。

任务执行过程中应支持断点恢复，避免失败后重复生成差异记录。

### 15.5 对账数据量与性能

随着平台交易量增加，不建议每次都全表扫描历史数据。

建议：

- 交易表按业务日期分区或合理分片。
- 按账户、币种和业务日期建立索引。
- 外部流水按机构和日期导入。
- 使用增量对账处理新数据。
- 日终执行完整核对。
- 对账任务记录处理游标和批次。
- 对超大批次采用分片并行处理。
- 通过结果汇总表提供运营查询。

对账引擎不能为了性能丢弃无法匹配的数据，必须保证每条外部流水都能进入匹配、差异或明确忽略的状态。

---

## 16. 自动补记、冲正与人工调整

### 16.1 自动补记条件

只有满足以下条件，才允许自动补记：

1. 外部资金事实明确。
2. 对应业务订单明确。
3. 金额和币种一致。
4. 业务规则允许补记。
5. 不存在重复记账。
6. 补记事件具备唯一幂等键。
7. 满足权限及审批策略。

例如银行已经确认收到 1,000 USD，Payment Order 已确认成功，但 Ledger 缺少成功入账分录。

可以通过正式的 Ledger Posting API 补记。

### 16.2 冲正原则

Ledger Entry 不允许修改或删除。

如果发现错误分录：

```
Original Transaction
       |
       v
Reversal Transaction
       |
       v
Correct Transaction
```

例如原来错误地增加用户 100 USD：

原始分录：

| 科目     | 借方  | 贷方  |
| ------ | --- | --- |
| 银行存款   | 100 | 0   |
| 用户资金负债 | 0   | 100 |

冲正：

| 科目     | 借方  | 贷方  |
| ------ | --- | --- |
| 用户资金负债 | 100 | 0   |
| 银行存款   | 0   | 100 |

然后根据真实业务事实重新记账。

### 16.3 人工调整

人工调整必须关联：

- 原始业务单号。
- 对账差异编号。
- 调整原因。
- 调整科目。
- 调整币种和金额。
- 操作人员。
- 审批人员。
- 审计日志。
- 相关证据。

不能直接通过 SQL 修改 Ledger Entry 或 Account Balance 来消除差异。

---

## 17. 资金安全与操作审批

Treasury 具有较高的资金操作权限，需要单独的安全控制。

### 17.1 资金操作权限

建议按以下角色划分：

| 角色                      | 权限          |
| ----------------------- | ----------- |
| Treasury Operator       | 查询头寸、创建调拨申请 |
| Treasury Approver       | 审批资金调拨      |
| Finance Operator        | 处理财务核对      |
| Reconciliation Operator | 执行和调查对账     |
| Ledger Operator         | 提交受控账务调整    |
| Auditor                 | 查看审计记录      |
| Security Admin          | 管理敏感权限和审批策略 |

### 17.2 双人审批

以下操作建议采用双人或多级审批：

- 大额银行资金划转。
- 热钱包向外部地址提现。
- 热钱包向冷钱包调拨。
- 修改银行收款账户。
- 修改白名单地址。
- 大额账务调整。
- 关闭资金账户。
- 修改客户资金隔离配置。

### 17.3 数字资产操作安全

- MPC / HSM 签名。
- 独立 Signer。
- 地址白名单。
- 单笔和单日限额。
- 交易审批。
- 非工作时间策略。
- 热钱包余额限制。
- 冷热钱包分离。
- 异常提现熔断。
- 链上交易监控。

Treasury 可以创建资金调拨指令，但不应直接持有私钥或绕过独立 Signer。

---

## 18. 监控、告警和运营报表

### 18.1 关键监控指标

| 指标                               | 说明              |
| -------------------------------- | --------------- |
| treasury_cash_position           | 法币资金头寸          |
| treasury_asset_position          | 数字资产头寸          |
| treasury_available_balance       | 可用资金            |
| treasury_restricted_balance      | 受限资金            |
| treasury_pending_settlement      | 待结算金额           |
| treasury_liquidity_gap           | 流动性缺口           |
| settlement_success_rate          | 结算成功率           |
| settlement_unknown_count         | 结算状态未知数量        |
| reconciliation_match_rate        | 对账匹配率           |
| reconciliation_difference_count  | 对账差异数量          |
| reconciliation_difference_amount | 对账差异金额          |
| unallocated_funds_amount         | 未识别资金金额         |
| customer_asset_coverage_ratio    | 客户资产覆盖率         |
| wallet_balance_difference        | 钱包余额差异          |
| bank_balance_difference          | 银行余额差异          |
| processor_unsettled_amount       | Processor 未结算金额 |

### 18.2 告警等级

**P0：资金安全事故**

- 客户资产低于客户负债。
- 重要银行账户出现未经授权的资金流出。
- 链上钱包出现异常资金转出。
- 核心 Ledger 出现不平衡。
- 已确认资金丢失或严重短缺。

**P1：高风险资金差异**

- 大额银行流水无法匹配。
- Processor 长时间未结算。
- 大额提现长期处于 UNKNOWN。
- 钱包实际余额与 Ledger 差异。
- 客户资金账户流动性不足。

**P2：一般运营差异**

- 普通对账差异。
- 文件解析失败。
- 非关键流水延迟。
- 少量未识别入金。

### 18.3 运营报表

建议提供：

- 按币种资金头寸报表。
- 按法律实体资金头寸报表。
- 银行账户余额报表。
- 钱包资产分布报表。
- 客户资产负债覆盖报表。
- Processor 应收应付报表。
- 做市商未结算报表。
- 银行未达账项报表。
- 资金调拨报表。
- 对账差异处理报表。
- 资金流动性预测报表。

---

## 19. 高可用、恢复与灾备

### 19.1 数据可靠性

Treasury 和 Reconciliation 涉及关键资金数据。

建议：

- MySQL 主库高可靠部署。
- GTID 复制。
- ROW Binlog。
- 可靠持久化配置。
- 半同步复制或具备等效确认保证的复制架构。
- 自动故障切换必须保证已确认事务不丢失。
- 定期备份和恢复演练。
- 外部原始流水不可丢失。
- 文件存储需要校验和及版本管理。

半同步复制并不天然等于 RPO=0，必须明确故障切换时的事务确认边界。

### 19.2 对账任务恢复

对账任务应该支持：

- 任务断点。
- 批次级幂等。
- 失败重试。
- 超时恢复。
- 人工重新执行。
- 历史任务重跑。
- 数据版本记录。

历史对账重跑不能重复生成新的资金分录。

### 19.3 灾备原则

灾备切换后需要优先核验：

1. Ledger 最后已确认事务。
2. Treasury 最后已确认资金调拨。
3. Settlement 未知状态订单。
4. 外部银行流水接收游标。
5. Processor 文件接收游标。
6. 区块链 Indexer 区块高度和区块哈希。
7. 未完成对账任务。
8. 未完成 Outbox 事件。

对外部资金操作，恢复后必须先查询原交易状态，再决定是否重试。

---

## 20. 核心测试方案

### 20.1 银行对账测试

- 银行流水正常匹配。
- 银行有流水、Payment 无订单。
- Payment 成功、银行无流水。
- Ledger 有记录、银行无流水。
- 银行流水重复。
- 银行手续费扣除。
- 部分付款。
- 银行退汇。
- ACH 退回。
- 多笔入金合并到账。
- 一笔支付拆分付款。

### 20.2 链上对账测试

- 正常充值。
- 充值多次确认。
- 重复充值事件。
- 同一 tx_hash 多个 Transfer Event。
- 充值金额与订单金额不一致。
- 链上提现成功。
- 提现广播超时。
- 交易失败。
- 交易替换。
- Nonce 冲突。
- 链重组。
- Token 合约异常。
- 热钱包与冷钱包归集。
- UTXO 变化。

### 20.3 Processor 对账测试

- 正常清算。
- 清算文件重复。
- Processor 手续费差异。
- Processor 部分结算。
- 退款。
- 拒付。
- 结算延迟。
- Processor 余额与平台 Ledger 不一致。

### 20.4 Treasury 头寸测试

- 银行资金账户余额变化。
- 多币种资金头寸。
- 受限资金。
- 资金调拨。
- 调拨超时。
- 调拨重复请求。
- 资金不足。
- 客户资产覆盖率不足。
- 多法律实体资金隔离。
- 热钱包余额低于阈值。

### 20.5 核心资金一致性测试

构造如下场景：

```
用户充值：1,000 USD

Payment：
SUCCESS

Ledger：
用户资金负债增加 1,000 USD

Bank：
实际到账 1,000 USD
```

模拟各种异常：

| 故障                     | 预期处理              |
| ---------------------- | ----------------- |
| 银行到账但 Payment 未创建      | Unallocated Funds |
| Payment 成功但 Ledger 未记账 | 业务对账发现并核验补记       |
| Ledger 记账但银行没有到账       | 识别在途或账务异常         |
| 银行文件重复                 | 文件和交易幂等           |
| Ledger Balance 被破坏     | 从不可变 Entry 重建     |
| Account 与 Ledger 不一致   | Account-Ledger 对账 |
| 资金调拨超时                 | 查询原交易状态           |
| 链上余额和 Ledger 不一致       | 钱包资产差异调查          |

---

## 21. 部署与实施阶段

### 21.1 服务拆分

建议初期保持领域边界清晰，不必一开始就拆成大量独立微服务。

```
treasury-account-service
treasury-position-service
settlement-service
external-data-ingestion-service
reconciliation-engine
reconciliation-difference-service
treasury-report-service
```

### 21.2 第一阶段 MVP

优先实现：

1. Treasury Account。
2. 银行账户及钱包账户登记。
3. Treasury 与 Ledger 科目映射。
4. 银行流水接入。
5. Settlement Order。
6. 银行对账。
7. Account-Ledger 对账。
8. 基础资金头寸快照。
9. 对账差异中心。
10. 自动补记和冲正的受控流程。

### 21.3 第二阶段

- Processor 对账。
- Card Clearing 对账。
- OTC 对账。
- 链上充值和提现对账。
- 钱包资产核对。
- 多币种资金头寸。
- 客户资产负债覆盖率。
- 资金调拨审批。
- 流动性预警。

### 21.4 第三阶段

- 多法律实体 Treasury。
- 多国家银行账户。
- 多托管机构。
- 资金流动性预测。
- 自动化资金调拨建议。
- 高级对账匹配引擎。
- 监管资金报表。
- 多区域灾备。
- 更复杂的风险和资金集中度管理。

---

## 22. 最终架构总结

完成五个阶段后，平台资金架构如下：

```
                  Payment / Card / Exchange
                            |
                            v
                      Account & Funds
                            |
                            v
                          Ledger
                            |
              +-------------+-------------+
              |                           |
              v                           v
           Clearing                   Treasury
              |                           |
              v                           v
          Settlement              Bank / Custody
              |                           |
              +-------------+-------------+
                            |
                            v
                     Reconciliation
                            |
             +--------------+--------------+
             |              |              |
             v              v              v
          Business        Ledger         External
          Records         Entries        Evidence
             |              |              |
             +--------------+--------------+
                            |
                            v
                    Difference Center
                            |
                            v
                 Investigation / Adjustment
```

### 22.1 五个阶段的职责归纳

| 阶段   | 模块                        | 解决的问题                |
| ---- | ------------------------- | -------------------- |
| 第一阶段 | Account & Funds           | 用户资金如何管理、冻结和扣减       |
| 第二阶段 | Ledger                    | 每笔资金变化如何进行复式记账       |
| 第三阶段 | Payment Core              | 支付订单、渠道执行和资金流转       |
| 第四阶段 | Card Issuing              | 卡授权、清算、退款和拒付         |
| 第五阶段 | Treasury & Reconciliation | 实际资金是否到账、是否足额、是否正确核算 |

### 22.2 最终架构原则

整个平台需要建立三条独立但关联的资金事实链：

**第一条：用户业务资金链**

```
Payment / Card / Exchange
           |
           v
      Account & Funds
```

回答用户资金是否可用、是否冻结、是否扣减。

**第二条：平台账务链**

```
Business Event
      |
      v
    Ledger
      |
      v
 Ledger Entry
```

回答平台应该确认多少资产、负债、收入和费用。

**第三条：外部实际资金链**

```
Bank / Processor / Blockchain / OTC
                  |
                  v
               Treasury
                  |
                  v
              Settlement
```

回答实际资金是否已经到达、转出、结算或仍在途中。

Reconciliation 负责验证这三条链是否一致。

**最终必须满足：每笔资金业务有业务依据，每笔账务有不可变分录，每笔外部资金变化有外部证据，每个差异有处理记录。**

这才构成一套完整的国际支付平台资金管理与账务核对体系。

## **完成五阶段后，建议再做一次整体架构收敛**

五份详细设计已经覆盖核心资金域。进入开发之前，我建议补充一份\*\*《国际支付平台核心资金链路与跨模块一致性设计 V1.0》\*\*，重点把五个模块连接起来，而不是再重复介绍模块职责。

建议重点验证以下四条端到端链路：

1. **法币入金**：银行到账 → Payment → 风控 → Account/Funds → Ledger → Treasury → 对账。
2. **数字资产提现**：Funds 冻结 → 审批 → MPC 签名 → 链上广播 → 确认 → Ledger 扣款 → 钱包对账。
3. **外部兑换**：RFQ → 报价确认 → 资金冻结 → 做市商成交 → 交割 → Ledger → 头寸更新。
4. **银行卡消费**：实时授权 → 冻结 → Clearing → 最终扣款 → Processor Settlement → 银行对账。

这份收敛设计最有价值的部分，是把每条链路的**状态机、事务边界、幂等键、账务分录、异常恢复和对账规则**放在同一张设计图中，检查模块交界处是否存在资金重复扣减、漏记账或资金状态无法恢复的问题。