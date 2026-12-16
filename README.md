# CherryFi — 国际化法币与数字资产金融平台核心

基于 `design/` 目录下的需求与五阶段详细设计实现的**模块化单体**核心服务，覆盖：

- Account & Funds（账户与资金）
- Ledger（复式记账、账务余额、冲正、Outbox）
- Payment Core（入金、出金、回调、退款）
- Card Issuing（授权、清算、结算、退款、撤销、拒付）
- Treasury & Reconciliation（资金头寸、结算、外部流水、多维对账）
- Custody（链上充值/提币/归集 Mock：链上事件 → 充值单/提币单 → 1002 记账 → 外部流水与地址余额）

Exchange、Identity 中的 KYC/KYB 在本期作为**预留表结构与接口**；Custody 的链上监听、签名、归集不连接真实节点，由 `/custody/deposits/mock` 模拟。银行、卡组织、Processor 同样以 Mock 适配器代替。

---

## 1. 架构与工程结构

```text
Client / Admin / Internal Service
              │  REST / JSON
              ▼
┌─────────────────────────────────────────────────────────┐
│                    CherryFi Application                  │
│  account │ funds │ ledger │ payment │ card │ treasury    │
│  custody（链上充值 Mock） │ reconciliation（对账引擎）      │
└───────────────┬─────────────────────────────────────────┘
                │ 同一 MySQL 本地事务
                ▼
         MySQL 8.0（单库多域）
                │
                ├── Outbox ──> Kafka（演示环境以日志发布器代替）
                └── 外部适配器 Mock（银行 / 卡处理商 / 链）
```

| 层次 | 技术 |
| --- | --- |
| 语言/框架 | Java 17、Spring Boot 3.3 |
| 数据访问 | Spring JDBC + Flyway |
| 数据库 | MySQL 8.0（Docker Compose） |
| 部署 | 单进程模块化单体，按包边界隔离领域 |
| 验证 | Shell 端到端 + SQL 不变量 + 并发脚本 |

```text
src/main/java/com/cherryfi/
├── common/            # ID、幂等、错误模型、Outbox 发布器
├── account/           # 账户、账户资产、余额查询
├── funds/             # HOLD/RELEASE/COMMIT/CREDIT/DEBIT/TRANSFER
├── ledger/            # 科目、账务账户、交易、分录、余额、冲正
├── payment/           # 支付订单、渠道尝试、回调、退款
├── card/              # 卡产品、卡账户、授权、清算、结算、退款、拒付
├── custody/           # 链上充值 Mock：链上事件、充值单、入账
├── treasury/          # 资金账户、结算、外部流水、头寸快照
└── reconciliation/    # 对账任务、差异识别
src/main/resources/db/migration/
├── V1__identity_and_account.sql
├── V2__ledger.sql
├── V3__payment.sql
├── V4__custody_and_exchange.sql
├── V5__card_issuing.sql
├── V6__treasury_and_reconciliation.sql
└── V7__seed_data.sql
scripts/
├── verify-core.sh          # 核心资金链路验证
├── verify-concurrency.sh   # 并发防超扣验证
├── sql/verify-invariants.sql
└── run-all.sh
```

---

## 2. 业务领域划分

| 领域 | 职责 | 数据所有权 | 是否直接改余额 |
| --- | --- | --- | --- |
| Identity & Organization | 用户、企业、成员 | `app_user`、`organization` 等 | 否 |
| Account & Funds | 账户主体、账户资产、余额投影、冻结、资金生命周期 | `account*`、`funds_operation` | **是，唯一入口** |
| Ledger | 复式记账、科目、分录、账务余额、冲正 | `ledger_*` | 维护账务余额 |
| Payment Core | 支付订单、渠道尝试、回调、退款、稳定币扫码支付 | `payment_*`、`refund_order`、`qr_payment_order` | 否，通过 Funds |
| Card Issuing | 卡产品、卡账户、授权、清算、结算、退款、拒付 | `card_*` | 否，通过 Funds |
| Treasury | 平台实际资金账户、头寸、结算、外部流水 | `treasury_*`、`settlement_order`、`external_*` | 维护平台资金视图 |
| Reconciliation | 业务、账务、账户、外部多维对账与差异 | `reconciliation_*` | 否，只发现差异 |
| Custody | 链上事件、充值单、提币单、钱包归集、充提记账（Mock） | `wallet*`、`blockchain_*`、`deposit_order`、`withdrawal_order` | 否，通过 Funds；归集本金不记账、Gas 记 5002 |
| Exchange（预留） | 报价、兑换、成交、流动性 | `exchange_*`、`liquidity_provider` | 预留 |

**核心边界**：Account ≠ Ledger，Ledger ≠ Treasury，Payment ≠ Clearing，Card ≠ Account。任何业务模块都不得绕过 Funds 直接修改用户余额。

---

## 3. 核心模型

### 3.1 资金账户与余额

- `account`：统一账户主体（USER / ORGANIZATION），账户类型支持 FUNDING / PAYMENT / CARD / TRADING / UNIFIED_TRADING 等。
- `account_asset`：一个账户持有多个法币或链上资产；资产与网络是两个维度（USDT-ERC20 ≠ USDT-TRC20）。
- `account_balance`：余额投影，满足 `total_balance = available_balance + frozen_balance`。
- `account_hold`：独立冻结记录，`remaining = hold_amount - consumed_amount - released_amount`。
- `funds_operation`：所有资金变更的审计入口，`idempotency_key` 落唯一约束。

### 3.2 账务模型

```mermaid
erDiagram
    ledger_subject ||--o{ ledger_account : maps
    ledger_account ||--o{ ledger_entry : posts
    ledger_transaction ||--o{ ledger_entry : contains
    ledger_account ||--o{ ledger_account_balance : snapshot
    ledger_transaction ||--o{ ledger_outbox : emits

    ledger_transaction {
        bigint id PK
        varchar transaction_no
        varchar business_type
        varchar business_no
        varchar business_event_type
        varchar transaction_status
        bigint reversal_of
    }
    ledger_entry {
        bigint id PK
        bigint transaction_id
        bigint ledger_account_id
        varchar entry_type
        decimal amount
        varchar currency
    }
    ledger_account_balance {
        bigint ledger_account_id PK
        varchar currency PK
        decimal debit_total
        decimal credit_total
    }
```

关键约束：

- **明细账**为 `ledger_account` + `ledger_entry` + `ledger_account_balance`；**总账**未物化，按 `subject_id` 从分录/明细余额汇总推导，`GL_DETAIL` 对账负责两层勾稽。
- 每笔 `ledger_transaction` 按**币种**借贷平衡，金额必须大于零。
- 业务唯一键 `(legal_entity, business_type, business_no, business_event_type)` 防止重复记账。
- `ledger_entry` 不可 UPDATE/DELETE，错误通过**反向分录冲正**。
- `ledger_account_balance` 是快照，可由分录重建。

#### 科目归属

`SubjectCode` 按持有主体分为三类，明细账户必须与科目归属匹配：平台账户使用用户/商户科目会被直接拒绝（返回 `LEDGER_INVALID`），避免科目归属口径失真。

| 归属 | 科目（正常余额方向） | 明细账户开立方式 |
| --- | --- | --- |
| 用户 | `2001` 用户可用资金负债（贷）、`2003` 用户冻结资金负债（贷） | 按资金账户开立，账户号 `LA-USER-<accountId>-<assetId>-<科目>` |
| 商户 | `2002` 商户待结算负债（贷） | 按商户开立，账户号 `LA-MERCHANT-2002-<merchantId>-<实体>-<币种>` |
| 平台 | `1001` 银行存款（借）、`1002` 链上钱包资产（借）、`1101` 支付渠道应收（借）、`1102` 卡组织应收款（借）、`1301` 平台兑换库存（借）、`2004` 卡组织/处理商待结算负债（贷）、`2101` 退款待支付负债（贷）、`2301` 兑换清算负债（贷）、`4001` 兑换收入（贷）、`4002` 提币手续费收入（贷）、`4003` 商户收款手续费收入（贷）、`4004` 卡交易手续费收入（贷）、`4005` 交换费收入（贷）、`4006` 卡汇率差价收入（贷）、`5001` 支付手续费支出（借）、`5002` 链上网络手续费（借）、`5003` 卡组织及处理商手续费支出（借） | 按法律实体 + 币种 + 网络开立，账户号 `LA-PLATFORM-<科目>-<实体>-<币种>`，账户类型 `PLATFORM_<科目>` |

正常余额方向由 `SubjectCode.normalSide()` 提供，与 `ledger_subject.normal_side` 同源：资产与费用类为借方，负债与收入类为贷方。它用于推导余额正负与“确认收入/费用”的分录方向，冲正、退费等反向场景仍需调用方显式指定方向。

`1301` / `2101` / `2301` 已随 V7 建入 `ledger_subject`，当前无业务流程引用，仅作为兑换与退款排队的科目预留；`4006` 由 V14 引入，把卡汇率差价与 `4001` 兑换收入分开，便于按业务线核对收入构成。

通用资金接口同样遵循该口径：`/funds/holds/{holdNo}/commit` 与 `/funds/debits` 的 `creditSubjectCode` 默认 `1001`，传入用户或商户科目（`2001`/`2003`/`2002`）会返回 `LEDGER_INVALID` 并整体回滚。

### 3.3 冻结会计模型（正式基线）

冻结与解冻采用独立负债明细科目重分类，不改变客户总负债：

| 动作 | 借方 | 贷方 |
| --- | --- | --- |
| 冻结 | 用户可用资金负债 `2001` | 用户冻结资金负债 `2003` |
| 解冻 | 用户冻结资金负债 `2003` | 用户可用资金负债 `2001` |
| 冻结扣款 | 用户冻结资金负债 `2003` | 银行 `1001` / 卡组织待结算 `2004` |
| 入金 | 支付渠道应收 `1101` | 用户可用资金负债 `2001` |
| 卡清算（本金） | 用户冻结资金负债 `2003` | 卡组织待结算 `2004` |
| 卡清算（持卡人手续费/汇率差） | 用户冻结资金负债 `2003` | 卡交易手续费收入 `4004` / 卡汇率差价收入 `4006` |
| 卡清算（平台承担的处理商/卡组织费用） | 卡组织及处理商手续费支出 `5003` | 卡组织待结算 `2004` |
| 卡清算（交换费应收） | 卡组织应收款 `1102` | 交换费收入 `4005` |
| 卡退款 | 卡组织待结算 `2004`（已结算则银行 `1001`） | 用户可用资金负债 `2001` |
| 卡结算（净额交割） | 卡组织待结算 `2004`（本金 + 平台费用） | 卡组织应收 `1102`（交换费）/ 银行 `1001`（净额） |
| 卡拒付 `LOST` | 用户可用资金负债 `2001` | 银行 `1001` |
| 内部转账 | 转出方可用负债 `2001` | 转入方可用负债 `2001` |

因此：

```text
Account Total = Available + Frozen
Ledger 用户总负债 = 可用资金负债 + 冻结资金负债
```

### 3.4 支付与卡

- `payment_order`：支付业务事实；`payment_attempt`：一次渠道执行；`payment_channel_event`：回调事件；`qr_payment_order`：稳定币扫码收款码与支付单。
- 支付状态、资金状态、账务状态、外部执行状态相互独立；`UNKNOWN ≠ FAILED`。
- `card_authorization`：授权只冻结；`card_clearing`：清算才实际扣款并记卡组织待结算 `2004`；`card_refund`、`card_chargeback` 独立关联原始交易。
- `card_clearing_fee`：清算费用明细，每笔清算每种费用类型一条，记录承担方、收取方、科目、方向与金额；费用按经济实质在清算阶段确认，不在结算阶段才记录。
- `card_settlement_batch` / `card_settlement_item` / `card_settlement_instruction`：结算是清算之后的外部资金交割，按处理商 + 法律实体 + 币种 + 结算日归集，一笔清算只能进一个批次；结算只做净额交割 `借 2004 / 贷 1102 / 贷 1001`，`2004` 与 `1102` 归零。
- `card_dispute`：拒付/争议；`LOST` 时从用户可用余额追偿并补回银行存款。
- `fx_rate`：交易币种对账单币种汇率，跨币种清算时用于折算本金。

卡业务完整链路：授权冻结（`2001 → 2003`）→ 清算（`2003 → 2004` 本金、`2003 → 4004/4006` 持卡人费用、`5003 → 2004` 平台费用、`1102 → 4005` 交换费）→ 结算批次归集 → 生成结算指令 → 结算完成（`2004 → 1102/1001` 净额）。清算确认应收应付与各类费用，结算只履行净额交割；两者都不改变用户钱包余额。

#### 卡手续费口径

费用按经济实质与确认时点记账，**全部在清算阶段确认**，不推迟到结算：

| 费用类型 | 承担方 | 收取方 | 科目与方向 | 资金来源 |
| --- | --- | --- | --- | --- |
| `CARDHOLDER_FEE` | 用户 | 平台 | `4004` 贷 | 与本金一起消耗冻结资金 |
| `FX_SPREAD` | 用户 | 平台 | `4006` 贷 | 与本金一起消耗冻结资金 |
| `PROCESSOR_FEE` | 平台 | 处理商 | `5003` 借 → `2004` 贷 | 增加对处理商应付 |
| `SCHEME_FEE` | 平台 | 卡组织 | `5003` 借 → `2004` 贷 | 增加对卡组织应付 |
| `INTERCHANGE` | 卡组织 | 平台 | `1102` 借 → `4005` 贷 | 发卡侧交换费应收 |

```bash
curl -X POST http://localhost:8080/api/v1/cards/authorizations/{authorizationNo}/clearing \
  -H 'Content-Type: application/json' \
  -d '{"processorCode":"PROC1","processorClearingId":"CLR-001","amount":"24","releaseRemaining":true,
       "fees":[{"type":"PROCESSOR_FEE","amount":"0.2"},{"type":"SCHEME_FEE","amount":"0.1"},
               {"type":"INTERCHANGE","amount":"0.3"},{"type":"FX_SPREAD","amount":"0.5"}]}'
```

- 用户承担的费用累加到 `card_clearing.cardholder_fee`，`total_amount = amount + cardholder_fee`；卡退款只退本金，手续费不退；
- 平台承担的费用累加到 `card_clearing.fee_amount`，并逐条写入 `card_clearing_fee`（承担方、收取方、科目、方向、金额）；
- 结算批次自动汇总三类费用，`net_amount = gross_amount + fee_amount + scheme_fee_amount - interchange_amount`，净额必须大于零才能建批次，否则返回 `CARD_SETTLEMENT_NET_INVALID`（本期不做反向收款）；
- 同一授权可多次清算，每笔清算按 `CARD_CLEARING + clearing_no` 独立记账；`releaseRemaining` 默认 `false`，避免提前释放剩余冻结导致后续清算失败。

### 3.5 资金与对账

- `treasury_account` / `treasury_account_balance`：平台银行/托管账户与业务视图。
- `settlement_order`：结算单（实际资金交割）。
- `external_transaction`：标准化外部流水，`(institution_code, external_transaction_id)` 唯一。
- `reconciliation_task` / `reconciliation_difference`：任务与差异状态机（DETECTED → ANALYZING → RESOLVED）。

### 3.6 链上充值（Custody Mock）

| 表 | 说明 |
| --- | --- |
| `wallet` / `wallet_address` | 热/温/冷钱包与地址归属登记；充值地址自动登记为 `DEPOSIT`，热钱包/归集地址登记为 `SWEEP`，用于 `CHAIN` 对账 |
| `blockchain_transaction` | 链上原始交易，`(chain_id, tx_hash, event_index)` 唯一；`gas_asset_id` / `gas_fee_amount` / `gas_payer_address` 记录跨币种归集 Gas |
| `blockchain_event` | 标准化事件，与上表同键，`event_type` 区分原生/Token 转账 |
| `deposit_order` | 充值订单，状态 `DETECTED → CONFIRMING → CONFIRMED → CREDITED` |
| `withdrawal_order` | 提币订单，状态 `FROZEN → BROADCASTED → CONFIRMED / FAILED` |

一次 Mock 链上充值的处理顺序：

```text
POST /custody/deposits/mock
  1. 校验资产为 CRYPTO、chainId 与 asset_master.network 一致、账户已开通该资产
  2. blockchain_transaction + blockchain_event（确认数=12，CONFIRMED）
  3. deposit_order（CREDITED）
  4. Funds.credit：借 1002 链上钱包资产 / 贷 2001 用户可用资金负债
  5. external_transaction（CHAIN_{chainId}，MATCHED）
  6. 同一事务提交；重复 tx_hash + event_index 直接返回原充值单
```

链上提币的处理顺序：

```text
POST /custody/withdrawals
  1. 校验资产为 CRYPTO、chainId 与 network 一致、账户已开通资产、目标地址非空
  2. Funds.hold 冻结 amount + fee_amount（幂等键落在 funds_operation）
  3. withdrawal_order（FROZEN，记录 hold_no；可选登记 gas_asset_id / gas_fee_amount）

POST /custody/withdrawals/{no}/broadcast  {"txHash": "0x..."}
  4. 模拟签名与广播：写入 tx_hash、signing_request_id，状态 BROADCASTED

POST /custody/withdrawals/{no}/confirm
  5. Funds.commitWithFee：借 2003(amount+fee) / 贷 1002(amount) / 贷 4002 提币手续费收入(fee)
  6. 若登记了 Gas：Funds.chargeChainGas → 借 5002 链上网络手续费 / 贷 1002(gas 资产)
  7. 写 blockchain_transaction（本金出账，fee_amount=0，Gas 单独字段）与 external_transaction（DEBIT，MATCHED）
  8. withdrawal_order → CONFIRMED

POST /custody/withdrawals/{no}/fail
  9. 释放全部冻结，withdrawal_order → FAILED
```

用户手续费与链上 Gas 是两个独立概念：手续费是平台对用户的定价（收入），Gas 是平台支付给矿工的成本，**都由平台承担 Gas，不从用户手续费中直接抵扣**：

| 事项 | 分录 | 说明 |
| --- | --- | --- |
| 用户提币 40 USDC，收 0.5 手续费 | 借 2003 用户冻结负债 40.5 / 贷 1002 40 / 贷 4002 0.5 | 手续费留在平台，不流出链上 |
| 提币 Gas 0.002 ETH（平台自付） | 借 5002 链上网络手续费 / 贷 1002 链上钱包资产 | 平台成本，与用户手续费无关 |

即采用**总额法**：`fee` 确认收入、Gas 确认费用，两者差额为该笔提币对平台的净贡献。若把 `fee` 与本金一起贷记 `1002`，会低估链上资产并漏记收入。

钱包归集的处理顺序：

```text
POST /custody/sweeps
  1. 校验资产为 CRYPTO、chainId 与 network 一致、from ≠ to、金额 ≤ 转出地址余额
  2. 写入 blockchain_transaction + blockchain_event（内部划转，CONFIRMED）
  3. 归集本金不调用 Funds/Ledger，不写 external_transaction
  4. Gas 若由平台支付（跨币种，如 ERC20 归集消耗 ETH）：
     Funds.chargeChainGas → 借 5002 链上网络手续费 / 贷 1002 链上钱包资产（gas 资产）
  5. 地址余额通过 blockchain_transaction 流入 - 流出推导
```

归集是平台自有地址之间的划转（充值地址 → 热钱包），**归集本金不改变客户负债与 1002 链上钱包资产总额**，因此不产生账务分录；若对本金错误记账会导致重复计提资产。

Gas 由**平台自付**，不从用户充值金额中扣除，属于平台运营成本：

| 事项 | 分录 | 影响 |
| --- | --- | --- |
| 归集本金（如 100 USDC） | 无 | 平台内部地址划转，客户负债与 1002 总额不变 |
| Gas（如 0.002 ETH） | 借 5002 链上网络手续费 / 贷 1002 链上钱包资产 | 平台费用增加、1002 相应币种减少，客户负债不变 |

Gas 与归集资产通常是不同币种（USDC-ERC20 归集消耗 ETH），因此单独记录在 `gas_asset_id + gas_fee_amount`，不复用同币种的 `fee_amount`。Mock 不校验 Gas 钱包原生币余额（真实实现需先为热钱包充值原生币），但会登记 Gas 付款地址用于 `CHAIN` 对账。

因此链上充提与其他资金业务共用同一套余额与账务模型，对账可直接覆盖。

### 3.7 资金账户与统一交易账户（Mock）

统一交易账户以 `account.account_type = TRADING / UNIFIED_TRADING` 表示，与 `FUNDING` 账户属于同一持有人：

| 动作 | 接口 | 记账 |
| --- | --- | --- |
| 资金账户 → 交易账户 | `POST /funds/funding-to-trading` | 借 2001（资金账户）/ 贷 2001（交易账户） |
| 交易账户 → 资金账户 | `POST /funds/trading-to-funding` | 借 2001（交易账户）/ 贷 2001（资金账户） |

划转规则（由 `FundsService.userAccountTransfer` 统一校验）：

1. 同 `holder_type + holder_id`，禁止跨用户划转；
2. 同法律实体，同资产（跨资产需 Exchange 兑换，未实现）；
3. 账户类型必须匹配方向：`FUNDING → TRADING/UNIFIED_TRADING` 或反向；
4. 双方账户 `ACTIVE` 且已开通该资产；
5. 幂等键落在 `funds_operation`，重复请求返回同一业务号、不重复扣款。

由于只做用户可用负债的账户间重分类，**客户总负债不变**，交易账户余额立即可以参与冻结/扣款。`GET /accounts/{id}/trading-summary` 返回按资产聚合的可用/冻结/总额；不做跨资产折算，因此没有统一购买力、保证金率或风险度。

### 3.8 稳定币扫码支付（Mock）

`qr_payment_order` 表示商户收款码与用户扫码支付，仅支持稳定币 `USDT` / `USDC`（其他资产返回 `QR_ASSET_UNSUPPORTED`）：

| 表 | 说明 |
| --- | --- |
| `qr_payment_order` | 收款码/支付单，状态 `CREATED → PAID`（`EXPIRED` 预留）；`idempotency_key` 唯一约束用于创建幂等，`ledger_transaction_no` 回填账务交易；`fee_rate` / `fee_amount` / `net_amount` 记录商户收款费率与净入账 |

支付流程：

```text
POST /payments/qr/orders            创建收款码（校验资产为 USDT/USDC 稳定币，记录 feeRate）
POST /payments/qr/orders/{qrNo}/pay 扫码支付（payerAccountId 扣减可用余额）
  1. 订单条件更新 CREATED → PAID（同一收款码只会成功扣款一次）
  2. Funds.merchantCollect：
       借 2001 用户可用资金负债(amount)
       贷 2002 商户待结算负债(net = amount - fee)
       贷 4003 商户收款手续费收入(fee)
  3. 回填 ledger_transaction_no 与 paid_at
```

商户待结算按商户独立开立 2002 明细账户（`owner_type = MERCHANT`，账户号 `LA-MERCHANT-2002-{merchantId}-...`），因此可按商户核对应结未结；卡清算与卡结算已改用 `2004` 卡组织待结算，与商户收款口径彻底隔离。

扫码支付属于**平台内负债转移**：稳定币先通过链上充值进入用户可用余额，扫码时只在 `2001 → 2002 + 4003` 之间重分类，不产生链上交易，也不改变 `1002 链上钱包资产`，因此不进入 `CHAIN` 对账口径。已支付订单重复调用返回原结果（`idempotent=true`），不重复扣款；余额不足时事务整体回滚，订单仍为 `CREATED`。

---

## 4. 关键实现说明

### 4.1 同库同事务

一次资金操作在一个 MySQL 事务内完成：

```text
BEGIN
  1. 校验并写入 funds_operation（幂等键唯一）
  2. 条件更新 account_balance
  3. 更新 account_hold
  4. 写入 ledger_transaction / ledger_entry
  5. 更新 ledger_account_balance
  6. 写入 ledger_outbox
COMMIT
```

实现位置：[FundsService.java](src/main/java/com/cherryfi/funds/FundsService.java)、[LedgerService.java](src/main/java/com/cherryfi/ledger/LedgerService.java)。

### 4.2 并发防超扣

余额扣减使用条件更新，不使用“先查后改”：

```sql
UPDATE account_balance
SET available_balance = available_balance - ?,
    frozen_balance = frozen_balance + ?,
    version = version + 1
WHERE account_id = ? AND asset_id = ?
  AND available_balance >= ?;
```

受影响行数为 0 即拒绝，天然避免两个并发请求同时读旧余额。验证：`scripts/verify-concurrency.sh` 以 1000 USD 并发 120 笔 20 USD 扣款，断言最多成功 50 笔且余额不为负。

### 4.3 幂等

| 场景 | 幂等键 |
| --- | --- |
| 资金操作 | `funds_operation.idempotency_key` 唯一 |
| 账务交易 | `(legal_entity, idempotency_key)` 唯一 |
| 支付订单 | `(legal_entity, idempotency_key)` 唯一 |
| 渠道回调 | `(channel_code, event_id)` 唯一 |
| 卡授权 | `(processor_code, processor_transaction_id)` 唯一 |
| 卡清算 | `(processor_code, processor_clearing_id)` 唯一 |
| 卡结算批次 | `idempotency_key` 唯一（同一处理商/实体/币种/结算日可多次建批次）；清算 `settlement_batch_id` 仅可绑定一次 |
| 卡清算费用 | `(clearing_no, fee_type)` 唯一 |
| 卡清算账务 | `(legal_entity, CARD_CLEARING, clearing_no, COMMIT)` 唯一，同一授权的多笔清算各自独立记账 |
| 链上充值 | `(chain_id, tx_hash, event_index)` 唯一（`blockchain_transaction`、`blockchain_event`、`deposit_order` 三处） |
| 外部流水 | `(institution_code, external_transaction_id)` 唯一 |

### 4.4 状态机与恢复

- 提现/支付：`READY → PROCESSING → SUCCEEDED / FAILED / UNKNOWN`，渠道超时进入 UNKNOWN 并保持冻结。
- 卡授权：`AUTHORIZED → PARTIALLY_CAPTURED → CLEARED / REVERSED`。
- 冻结过期**不等于**自动释放，必须先确认外部最终状态。
- Outbox 发布器扫描 `NEW` 事件，演示环境以日志代替 Kafka；消费端需按 `event_id` 幂等。

### 4.5 对账

`ReconciliationService` 支持 10 类检查，`ALL` 表示全部执行；未知类型直接返回 `TASK_TYPE_UNSUPPORTED`。下表的中文口径与 `ReconciliationTaskType.description()` 逐项一致，代码侧可直接用于日志与排障展示：

| 类型 | 检查内容 |
| --- | --- |
| `LEDGER_BALANCE` | 账务余额快照与分录汇总是否一致（按账户 + 币种 + 网络） |
| `TX_ENTRY` | `POSTED` 交易是否缺分录、是否存在孤立分录 |
| `ACCOUNT_LEDGER` | 账户余额与账务用户负债（`2001 + 2003`）是否一致 |
| `BUSINESS_LEDGER` | 支付成功未记账、卡清算无 `CARD_CLEARING` 账务、链上充值 `CREDITED` 无 `CHAIN_DEPOSIT` 分录、链上提币 `CONFIRMED` 无 `CHAIN_WITHDRAWAL` 分录、提币手续费无 `4002` 收入分录、提币 Gas 无 `CHAIN_WITHDRAWAL_GAS` 费用分录、归集 Gas 无 `CHAIN_SWEEP_GAS` 费用分录、扫码支付 `PAID` 无 `QR_PAYMENT` 交易；并校验手续费/提币 Gas/归集 Gas/扫码支付的**分录金额与单据金额一致**、**分录币种与网络同资产定义一致** |
| `BANK` | 外部流水 `PENDING` 未匹配 |
| `CHAIN` | 平台登记地址（`wallet_address`）净余额与 `1002` 账务净额勾稽 |
| `GL_DETAIL` | 总账-明细账勾稽：按法律实体 + 币种 + 网络 + 科目，分录汇总的借贷发生额 vs 明细余额快照汇总 |
| `TRIAL_BALANCE` | 试算平衡：按法律实体 + 币种 + 网络，借方发生额合计必须等于贷方发生额合计 |
| `MERCHANT_PAYABLE` | 商户待结算勾稽：`qr_payment_order` 按商户 + 币种 + 网络汇总 `PAID` 净额，应与该商户 2002 明细账户的贷方净额一致 |
| `CARD_SETTLEMENT` | 卡清算费用与结算勾稽：批次明细合计等于 `gross`、净额等于 `gross + 处理商费用 + 卡组织费用 − 交换费`、`SETTLED` 批次必须有 `CARD_SETTLEMENT` 分录、`2004` 借方合计等于应付合计、每条费用按科目与方向找到同额分录、分录取值币种与批次一致 |

`CHAIN` 口径：平台地址流入按金额；提币流出按 `本金 + 实际链上 Gas` 计，用户手续费不进入链上流出（它只是平台收入）；归集本金发生在两个平台地址之间，净影响为 0；提币/归集 Gas 按 `gas_asset_id` 对应币种从平台地址流出中扣减，与 `借 5002 / 贷 1002` 的费用分录对应。充值地址在入账时自动登记为 `DEPOSIT`，热钱包与归集地址登记为 `SWEEP`，用户提币目标地址不登记。若同币种存在真实网络费，仍记在 `blockchain_transaction.fee_amount` 并计入流出。

任务统计口径：`total_count` 为实际执行的检查项数，`matched_count` 为无差异的检查项数，`unmatched_count` 为有差异的检查项数，`difference_count` 为差异明细条数。

差异只记录、不直接修改历史分录；金额调整必须通过新的账务交易完成。

### 4.6 链上充值的一致性

- 链上事件、充值单、余额、分录、外部流水在**同一 MySQL 事务**内写入，任一步失败整体回滚。
- 幂等以 `(chain_id, tx_hash, event_index)` 为准，而不是以 `deposit_no` 为准，重复回调不会重复入账。
- 入账借方固定为 `1002 链上钱包资产`，与法币入金的 `1101 支付渠道应收` 区分，便于按科目核对链上资产。
- 资产网络必须与 `asset_master.network` 一致（如 USDC-ERC20 只能走 `ETHEREUM`），防止跨链错记。
- 提币申请冻结 `amount + fee_amount`，幂等键落在 `funds_operation`，重复请求返回同一提币单且不重复冻结。
- 提币手续费按总额法确认收入（`4002`），只有本金贷记 `1002`；手续费属于平台留存，不是链上资产流出。
- 提币只有在 `BROADCASTED` 且已写入 `tx_hash` 后才能确认；确认/失败与余额、分录、链上交易、外部流水同一事务提交。
- 归集只写链上交易，不触碰 Funds/Ledger 的余额与用户负债；金额不得超过转出地址余额，幂等键为 `(chain_id, tx_hash, 0)`。
- 提币与归集的 Gas 均由平台自付，按 Gas 资产跨币种记账：借 `5002` / 贷 `1002`；Gas 与主交易在同一事务内落库，重复请求不会重复计提费用。
- 链上逻辑不区分具体稳定币：`USDT-ERC20`（asset 6）与 `USDC-ERC20`（asset 8）走同一套充值/提币/归集与校验，`CHAIN` 对账按 `currency + network` 分别勾稽。
- 扫码支付只在平台内负债科目之间转移：`2001 → 2002（净额）+ 4003（手续费）`，商户待结算使用独立 `2002` 明细账户；不写 `1002`、不写 `external_transaction`，`CHAIN` 对账不受影响。
- SQL 不变量额外校验：充值/提币/链上交易金额边界、`CREDITED` 充值单与 `CONFIRMED` 提币单必须有账务交易、提币手续费必须有 `4002` 收入分录、每个链上事件必须有原始交易、提币生命周期字段完整（`hold_no`、`tx_hash`）、Gas 金额/资产/费用分录完整性、扫码支付净额/手续费/币种与商户待结算一致性；手续费与 Gas 的**分录金额必须等于单据金额**、**分录币种/网络必须与资产定义一致**。

### 4.7 账户间划转的并发与安全

- 转出使用条件更新 `WHERE available_balance >= ?`，并发下不会透支。
- 转入与转出在同一事务内完成，并同时写 `funds_operation`、`ledger_transaction`、`ledger_entry`，不存在"余额已扣、分录未写"的中间态。
- `transfer`（通用内部转账）保持宽松语义用于平台内调拨；`funding-to-trading` / `trading-to-funding` 额外强制持有人、实体、账户类型与资产开通校验，避免用户跨账户或跨实体搬运资金。

---

## 5. API 一览

基础路径 `/api/v1`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/accounts` | 创建账户并初始化资产、账务账户 |
| GET | `/accounts/{id}`、`/accounts/{id}/balances` | 账户详情、余额 |
| POST | `/funds/holds` | 冻结 |
| POST | `/funds/holds/{holdNo}/release` | 释放 |
| POST | `/funds/holds/{holdNo}/commit` | 消耗冻结（扣款） |
| POST | `/funds/credits`、`/funds/debits` | 入账、扣减 |
| POST | `/funds/transfers` | 内部转账（平台内调拨） |
| POST | `/funds/funding-to-trading`、`/funds/trading-to-funding` | 资金账户与统一交易账户互转 |
| GET | `/accounts/{id}/trading-summary` | 交易账户按资产余额汇总 |
| GET | `/ledger/accounts/{accountNo}/balance`、`/entries` | 账务余额、分录 |
| GET | `/ledger/transactions/{transactionNo}` | 账务交易详情 |
| POST | `/ledger/transactions/{transactionNo}/reverse` | 冲正 |
| POST | `/payments/deposits`、`/payments/withdrawals` | 创建入金/出金订单 |
| POST | `/payments/{paymentNo}/confirm`、`/settle`、`/refunds` | 确认入金、出金结算、退款 |
| POST | `/payments/qr/orders`、`/payments/qr/orders/{qrNo}/pay` | 创建稳定币收款码、扫码支付 |
| GET | `/payments/qr/orders/{qrNo}` | 扫码支付单详情 |
| POST | `/payments/callbacks` | 渠道回调（去重） |
| POST | `/cards/accounts`、`/cards` | 创建卡账户、卡片 |
| POST | `/cards/authorizations`、`.../clearing`、`.../refunds`、`.../reversal` | 授权、清算（可带 `fees[]`）、退款、撤销 |
| POST/GET | `/cards/settlements`、`.../{batchNo}/instructions`、`.../{batchNo}/complete` | 卡结算批次、结算指令、结算完成（净额交割） |
| POST/GET | `/cards/disputes`、`.../{disputeNo}/resolve` | 拒付/争议创建与结案 |
| POST | `/custody/deposits/mock` | 模拟已确认的链上充值（链上事件 + 充值单 + 入账） |
| GET | `/custody/deposits/{depositNo}`、`/custody/deposits?accountId=` | 链上充值单详情、账户充值记录 |
| POST | `/custody/withdrawals` | 创建链上提币单（冻结 amount + fee；可选 gasAssetId/gasFeeAmount） |
| POST | `/custody/withdrawals/{no}/broadcast`、`/confirm`、`/fail` | 模拟广播、确认、失败 |
| GET | `/custody/withdrawals/{no}`、`/custody/withdrawals?accountId=` | 链上提币单详情、账户提币记录 |
| POST | `/custody/sweeps` | 模拟钱包归集（平台地址间划转不记账；可选 `gasAssetId/gasFeeAmount` 记 5002 费用） |
| GET | `/custody/addresses/{address}/balance?assetId=&chainId=` | 地址余额视图（流入 - 流出） |
| GET | `/treasury/accounts`、`/treasury/settlements`、`/treasury/external-transactions` | 资金账户、结算、外部流水 |
| POST | `/reconciliation/tasks`、`/tasks/{taskNo}/run` | 创建并执行对账 |

---

## 6. 快速开始

### 6.1 启动数据库

```bash
docker compose up -d
```

MySQL 8.0 暴露 `localhost:3306`，库名 `cherryfi`，账号 `root/root`。Flyway 会自动执行 `V1` ~ `V7` 建表与初始数据。

### 6.2 启动应用

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
mvn -DskipTests package
java -jar target/cherry-fi-1.0.0.jar
```

默认连接：

```bash
MYSQL_URL='jdbc:mysql://localhost:3306/cherryfi?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false'
MYSQL_USER=root
MYSQL_PASSWORD=root
```

健康检查：`curl http://localhost:8080/actuator/health`。

### 6.3 一键验证

```bash
# Docker（默认 auto：检测到 mysql 容器在运行则用 docker）
bash scripts/run-all.sh

# 本机 MySQL（示例：5.7 监听 3307、root 无密码）
DB_MODE=local \
MYSQL_URL='jdbc:mysql://127.0.0.1:3307/cherryfi?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false' \
MYSQL_USER=root MYSQL_PASSWORD= \
bash scripts/run-all.sh
```

`DB_MODE` 取值：

- `auto`（默认）：`docker compose ps` 中存在运行中的 `mysql` 容器则用 Docker，否则用本机 MySQL；
- `docker`：启动 compose MySQL 并等待容器健康；
- `local`：不启动容器，直接探活 `MYSQL_URL` 指向的本机实例，自动 `CREATE DATABASE IF NOT EXISTS cherryfi`，端口被占用时拒绝启动。

本机场景可用 `MYSQL_BIN` 指定客户端路径（如 `/opt/homebrew/opt/mysql@5.7/bin/mysql`），用 `APP_PORT` 覆盖应用端口（默认 8080）。SQL 不变量校验会同时检查执行退出码与 48 项检查的完整性，任何一项不满足都会判定验证失败。

### 6.4 常量字典

常量统一收敛在 `com.cherryfi.common.constant`。数据库仍存储字符串，API 请求/响应取值不变；SQL 脚本与 Flyway 迁移保留字面量以保持可独立执行，Java 侧以枚举为唯一来源。

| 枚举 / 常量类 | 用途 | 关键取值 |
|---|---|---|
| `SubjectCode` | 会计科目（内置中文描述、归属与正常余额方向） | 用户：2001 用户可用负债、2003 用户冻结负债；商户：2002 商户待结算；平台：1001 银行存款、1002 链上钱包资产、1101 支付渠道应收、1102 卡组织应收款、1301 平台兑换库存、2004 卡组织待结算、2101 退款待支付负债、2301 兑换清算负债、4001 兑换收入、4002 提币手续费收入、4003 商户收款手续费收入、4004 卡交易手续费收入、4005 交换费收入、4006 卡汇率差价收入、5001 支付手续费支出、5002 链上网络手续费、5003 卡组织及处理商手续费支出；资产/费用记借方，负债/收入记贷方；`description()` 与 `ledger_subject.subject_name` 逐字一致 |
| `EntryType` | 借贷方向 | DEBIT / CREDIT |
| `CardFeeType` | 卡清算费用类型 | CARDHOLDER_FEE（用户→平台，4004）、FX_SPREAD（用户→平台，4006）、PROCESSOR_FEE / SCHEME_FEE（平台→处理商/卡组织，5003）、INTERCHANGE（卡组织→平台，4005）；枚举内置承担方、收取方与科目，分录方向由科目正常余额方向推导 |
| `BusinessType` | 业务类型 | CHAIN_DEPOSIT、CHAIN_WITHDRAWAL、CHAIN_WITHDRAWAL_GAS、CHAIN_SWEEP_GAS、INTERNAL_TRANSFER、FUNDING_TO_TRADING、TRADING_TO_FUNDING、QR_PAYMENT、CARD_AUTHORIZATION、CARD_CLEARING、CARD_REFUND、CARD_SETTLEMENT、CARD_DISPUTE、PAYMENT_DEPOSIT、PAYMENT_WITHDRAWAL、PAYMENT_REFUND |
| `BusinessEventType` / `OperationType` | 账务事件 / 资金操作 | HOLD、RELEASE、COMMIT、POST、GAS_FEE；HOLD、RELEASE、COMMIT、CREDIT、DEBIT、TRANSFER、REVERSAL |
| `HoldStatus` / `WithdrawalStatus` | 冻结单 / 提币单状态 | ACTIVE、PARTIALLY_RELEASED、RELEASED、PARTIALLY_CONSUMED、CONSUMED；FROZEN、BROADCASTED、CONFIRMED、FAILED |
| `PaymentStatus` / `PaymentLedgerStatus` | 支付单业务 / 账务状态 | READY、PROCESSING、RISK_PENDING、SUCCEEDED、FAILED、RETURNED；NOT_POSTED、PENDING、POSTED、RELEASED |
| `QrPaymentStatus` / `CardAuthorizationStatus` | 扫码单 / 卡授权状态 | CREATED、PAID；AUTHORIZED、PARTIALLY_CAPTURED、CLEARED、REVERSED |
| `ReconciliationTaskType` / `DifferenceType` | 对账类型 / 差异类型 | 10 类检查 + ALL，每类内置中文口径（`description()`，如 `TX_ENTRY` 已过账交易与分录存在性核对）；37 类差异，枚举内置默认严重级别 |
| `HolderType` / `AccountType` / `LedgerAccountType` | 持有人 / 账户 / 账务账户类型 | USER、ORGANIZATION、MERCHANT、PLATFORM；FUNDING、TRADING、UNIFIED_TRADING |
| `AssetType` / `Stablecoin` | 资产类型 / 稳定币范围 | CRYPTO、FIAT；USDT、USDC |
| `AccountStatus` / `ChainStatus` / `ExternalReconcileStatus` | 账户 / 链上 / 外部流水状态 | ACTIVE；CONFIRMED；MATCHED、PENDING |
| `IdempotencyKeyPrefix` / `IdPrefix` | 幂等键 / 业务编号前缀 | CHAIN-DEP:、CHAIN-WD-HOLD:、QR-PAY:、PAY-DEP:、CARD-HOLD: 等；ACC、HOLD、FOP、CWD、QRP、LTX 等 |
| `ErrorCode` | 业务错误码 | 与 API 错误响应 `code` 字段取值一致 |
| `LedgerAccountNo` / `MockConstant` / `DefaultValue` | 账户号规则 / 演示常量 / 默认值 | LA-USER-、LA-MERCHANT-、LA-PLATFORM-；确认数 12、热钱包前缀；US_ENTITY、USD |


或分别执行：

```bash
bash scripts/verify-core.sh
bash scripts/verify-concurrency.sh
mysql -h127.0.0.1 -P3306 -uroot -proot cherryfi < scripts/sql/verify-invariants.sql
```

验证内容：

- 法币入金确认、冻结、部分扣款、释放、幂等重放、超释放拒绝；
- 链上充值 Mock：`1002` 入账、账务过账、重复链上事件幂等、未开通资产被拒绝；
- 链上提币 Mock：冻结含手续费、广播、确认扣款、手续费计入 `4002` 收入、重复请求幂等、失败释放冻结；
- 链上提币 Gas（跨币种）：ETH 扣减、`借 5002 / 贷 1002` 费用分录、手续费与 Gas 分开记账；
- 钱包归集 Mock：地址余额变化、`1002` 总额不变、重复归集幂等、超地址余额被拒绝；
- 归集 Gas（跨币种）：ETH 余额扣减、`借 5002 / 贷 1002` 费用分录、本金不改变 `1002` USDC 总额、重复归集不重复扣 Gas、缺失 `gasAssetId` 被拒绝；
- USDT（ERC20）链上充值、提币（手续费 USDT + Gas ETH）、归集（含跨币种 Gas）：口径与 USDC 一致，`1002 USDT` 独立勾稽；
- USDT 扫码支付：USDT/USDC 收款码创建、支付后 `2001 → 2002 + 4003`、商户独立 2002 账户净额、按费率确认手续费收入、重复支付幂等、余额不足整体回滚、法币扫码被拒绝；
- 资金账户 ↔ 统一交易账户：转入/转回、客户总额不变、跨持有人/错误类型/未开通资产被拒绝；
- 科目归属：平台账户使用用户科目 `2001` 被拒绝（`LEDGER_INVALID`），失败后余额不变；
- 内部转账、出金成功/失败、卡授权/多次清算（持卡人手续费、处理商与卡组织费用、交换费、汇率差）/结算/退款、结算后退款借方切换、交易币种折算、拒付 `LOST` 追偿、未知费用类型被拒绝；
- 卡结算净额口径：`净额 = 清算本金 + 处理商费用 + 卡组织费用 − 交换费`，结算完成同时冲销 `2004` 与 `1102`；
- 全量对账执行 10 类检查、差异数为 0，`CHAIN` / `GL_DETAIL` / `TRIAL_BALANCE` / `MERCHANT_PAYABLE` / `CARD_SETTLEMENT` 差异均为 0，未知对账类型被拒绝；
- 并发扣款不超扣、不出现负余额；
- SQL 层 48 项不变量全部为 0（含手续费/Gas/扫码支付/卡清算费用科目映射、结算净额等式、科目归属、科目方向与科目名称校验）。

链上充值示例：

```bash
curl -sS -X POST http://localhost:8080/api/v1/custody/deposits/mock \
  -H 'Content-Type: application/json' \
  -d '{"accountId":1,"assetId":8,"amount":"100","chainId":"ETHEREUM",
       "txHash":"0xabc123","eventIndex":0,"blockNumber":19000000,
       "fromAddress":"0xfrom","toAddress":"0xto"}'
```

`assetId=8` 为 USDC-ERC20；账户创建时须在 `assetIds` 中包含该资产。

链上提币示例：

```bash
# 1. 创建提币单：冻结 40 + 0.5 用户手续费；可选登记平台自付的 0.002 ETH Gas
curl -sS -X POST http://localhost:8080/api/v1/custody/withdrawals \
  -H 'Content-Type: application/json' \
  -d '{"accountId":1,"assetId":8,"amount":"40","feeAmount":"0.5",
       "chainId":"ETHEREUM","toAddress":"0xto",
       "gasAssetId":5,"gasFeeAmount":"0.002","idempotencyKey":"wd-001"}'
# 2. 模拟签名并广播
curl -sS -X POST http://localhost:8080/api/v1/custody/withdrawals/{withdrawalNo}/broadcast \
  -H 'Content-Type: application/json' -d '{"txHash":"0xdef456"}'
# 3. 模拟链上确认（失败时改为 /fail）
curl -sS -X POST http://localhost:8080/api/v1/custody/withdrawals/{withdrawalNo}/confirm
```

确认后的账务：`借 2003 40.5 / 贷 1002 40 / 贷 4002 提币手续费收入 0.5`；Gas 另记 `借 5002 0.002 ETH / 贷 1002 0.002 ETH`。用户手续费是平台收入，不等于链上 Gas。

钱包归集示例（本金不产生账务分录；Gas 由平台自付，记 5002 费用）：

```bash
# 无 Gas 归集
curl -sS -X POST http://localhost:8080/api/v1/custody/sweeps \
  -H 'Content-Type: application/json' \
  -d '{"assetId":8,"chainId":"ETHEREUM","fromAddress":"MOCK-DEPOSIT-1",
       "toAddress":"MOCK-HOT-WALLET-ETHEREUM","amount":"100","txHash":"0xsweep001"}'

# 跨币种 Gas 归集：归集 USDC（assetId=8），消耗 0.002 ETH（gasAssetId=5）
curl -sS -X POST http://localhost:8080/api/v1/custody/sweeps \
  -H 'Content-Type: application/json' \
  -d '{"assetId":8,"chainId":"ETHEREUM","fromAddress":"MOCK-DEPOSIT-1",
       "toAddress":"MOCK-HOT-WALLET-ETHEREUM","amount":"100",
       "gasAssetId":5,"gasFeeAmount":"0.002","gasPayerAddress":"MOCK-DEPOSIT-1",
       "legalEntityCode":"US_ENTITY","txHash":"0xsweep002"}'

curl -sS "http://localhost:8080/api/v1/custody/addresses/MOCK-HOT-WALLET-ETHEREUM/balance?assetId=8&chainId=ETHEREUM"
```

稳定币扫码支付示例：

```bash
# 1. 创建收款码：USDT（assetId=6）30 元，商户费率 0.6%
curl -sS -X POST http://localhost:8080/api/v1/payments/qr/orders \
  -H 'Content-Type: application/json' \
  -d '{"merchantId":9001,"merchantName":"Demo Shop","assetId":6,"amount":"30",
       "feeRate":"0.006","idempotencyKey":"qr-001"}'
# 2. 用户扫码支付
curl -sS -X POST http://localhost:8080/api/v1/payments/qr/orders/{qrNo}/pay \
  -H 'Content-Type: application/json' -d '{"payerAccountId":1}'
```

支付后的账务：`借 2001 用户可用 30 / 贷 2002 商户待结算 29.82 / 贷 4003 商户收款手续费收入 0.18`。

---

## 7. 初始数据

`V7__seed_data.sql` 提供：

- 3 个法律实体：`US_ENTITY`、`EU_ENTITY`、`UK_ENTITY`。
- 9 个资产：USD、EUR、GBP、BTC、ETH、USDT-ERC20、USDT-TRC20、USDC-ERC20、SOL。
- 20 个会计科目（资产、负债、收入、费用，含 `1102` 卡组织应收款、`1301` 平台兑换库存、`2004` 卡组织待结算、`2101` 退款待支付负债、`2301` 兑换清算负债、`4002` 提币手续费收入、`4003` 商户收款手续费收入、`4004` 卡交易手续费收入、`4005` 交换费收入、`4006` 卡汇率差价收入与 `5003` 卡组织及处理商手续费支出；`4006` 由 V14 补充）。
- 5 个 Treasury 资金账户、8 个支付渠道、1 个 USD 虚拟卡产品。
- 演示用户 `1001/1002/1003` 与企业 `2001`。

---

## 8. 设计边界与后续扩展

本期明确不包含：

- 真实银行、卡组织、Processor、区块链节点、MPC/HSM、KMS 对接：银行/卡/链均以 Mock 适配器代替，链上充值通过 `/custody/deposits/mock` 模拟已确认事件。
- 链上提币的签名、广播、确认以 `/custody/withdrawals/*` 模拟；钱包归集以 `/custody/sweeps` 模拟链上划转（本金不记账，Gas 记 5002 费用）。`wallet*` 由 Mock 自动登记平台地址（`DEPOSIT/SWEEP`）用于 `CHAIN` 对账，真实节点监听、地址分配、托管钱包与归集调度未实现；Mock 不校验 Gas 钱包原生币余额。
- 真实 Kafka 集群（Outbox 表 + 日志发布器，接口保持可替换）。
- 完整 KYC/KYB/AML/制裁筛查流程。
- Exchange 的报价、成交、做市商对接。
- 总账科目层级上卷与账期关账余额结转；`ledger_period` 仅建表，未接入校验与结转。
- 统一交易账户的跨资产折算、保证金率、统一购买力与风控限额；当前仅支持同资产账户间划转与按资产余额汇总。

扩展方向：

1. 将 Outbox 发布器替换为 Kafka Producer，并为消费端加入幂等表。
2. 按领域拆分数据库时，将 Account/Funds/Ledger 的本地事务改为可恢复的跨服务状态机。
3. 接入真实渠道 Adapter 与统一错误码映射。
4. 以真实的节点监听器替换 `/custody/deposits/mock`：沿用 `chain_id + tx_hash + event_index` 幂等键，补充确认数策略与 REORG 回滚。
5. 接入真实签名服务与节点广播，在现有 `FROZEN → BROADCASTED → CONFIRMED/FAILED` 上补充 `APPROVING/SIGNING` 审批与 REORG 回滚。
6. 将 `wallet` / `wallet_address` 接入真实托管：地址分配、地址-用户绑定、归集阈值与自动归集调度。
7. 统一交易账户引入折价率/保证金模型，计算跨资产统一购买力并接入交易风控。
8. 实现科目层级上卷（`ledger_subject.parent_id`）与账期关账/余额结转，并扩展 `PERIOD` 对账校验。
9. 增加批量过账、余额影子表重建与差异工单审批。
