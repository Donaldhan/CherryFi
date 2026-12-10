# CherryFi — 国际化法币与数字资产金融平台核心

基于 `design/` 目录下的需求与五阶段详细设计实现的**模块化单体**核心服务，覆盖：

- Account & Funds（账户与资金）
- Ledger（复式记账、账务余额、冲正、Outbox）
- Payment Core（入金、出金、回调、退款）
- Card Issuing（授权、清算、退款、撤销）
- Treasury & Reconciliation（资金头寸、结算、外部流水、多维对账）

Exchange、Custody、Identity 中的 KYC/KYB 在本期作为**预留表结构与接口**，不实现外部链上、做市商、银行和卡组织的真实对接。

---

## 1. 架构与工程结构

```text
Client / Admin / Internal Service
              │  REST / JSON
              ▼
┌─────────────────────────────────────────────────────────┐
│                    CherryFi Application                  │
│  account │ funds │ ledger │ payment │ card │ treasury    │
│                          │                               │
│              reconciliation (对账引擎)                    │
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
├── card/              # 卡产品、卡账户、授权、清算、退款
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
| Payment Core | 支付订单、渠道尝试、回调、退款 | `payment_*`、`refund_order` | 否，通过 Funds |
| Card Issuing | 卡产品、卡账户、授权、清算、退款、拒付 | `card_*` | 否，通过 Funds |
| Treasury | 平台实际资金账户、头寸、结算、外部流水 | `treasury_*`、`settlement_order`、`external_*` | 维护平台资金视图 |
| Reconciliation | 业务、账务、账户、外部多维对账与差异 | `reconciliation_*` | 否，只发现差异 |
| Custody（预留） | 钱包、地址、链上交易、充提 | `wallet*`、`blockchain_*`、`deposit_order` 等 | 预留 |
| Exchange（预留） | 报价、兑换、成交、流动性 | `exchange_*`、`liquidity_provider` | 预留 |

**核心边界**：Account ≠ Ledger，Ledger ≠ Treasury，Payment ≠ Clearing，Card ≠ Account。任何业务模块都不得绕过 Funds 直接修改用户余额。

---

## 3. 核心模型

### 3.1 资金账户与余额

- `account`：统一账户主体（USER / ORGANIZATION），按账户类型扩展 FUNDING / PAYMENT / CARD 等。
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

- 每笔 `ledger_transaction` 按**币种**借贷平衡，金额必须大于零。
- 业务唯一键 `(legal_entity, business_type, business_no, business_event_type)` 防止重复记账。
- `ledger_entry` 不可 UPDATE/DELETE，错误通过**反向分录冲正**。
- `ledger_account_balance` 是快照，可由分录重建。

### 3.3 冻结会计模型（正式基线）

冻结与解冻采用独立负债明细科目重分类，不改变客户总负债：

| 动作 | 借方 | 贷方 |
| --- | --- | --- |
| 冻结 | 用户可用资金负债 `2001` | 用户冻结资金负债 `2003` |
| 解冻 | 用户冻结资金负债 `2003` | 用户可用资金负债 `2001` |
| 冻结扣款 | 用户冻结资金负债 `2003` | 银行 `1001` / 商户待结算 `2002` |
| 入金 | 支付渠道应收 `1101` | 用户可用资金负债 `2001` |
| 卡退款 | 商户待结算负债 `2002` | 用户可用资金负债 `2001` |
| 内部转账 | 转出方可用负债 `2001` | 转入方可用负债 `2001` |

因此：

```text
Account Total = Available + Frozen
Ledger 用户总负债 = 可用资金负债 + 冻结资金负债
```

### 3.4 支付与卡

- `payment_order`：支付业务事实；`payment_attempt`：一次渠道执行；`payment_channel_event`：回调事件。
- 支付状态、资金状态、账务状态、外部执行状态相互独立；`UNKNOWN ≠ FAILED`。
- `card_authorization`：授权只冻结；`card_clearing`：清算才实际扣款；`card_refund`、`card_chargeback` 独立关联原始交易。

### 3.5 资金与对账

- `treasury_account` / `treasury_account_balance`：平台银行/托管账户与业务视图。
- `settlement_order`：结算单（实际资金交割）。
- `external_transaction`：标准化外部流水，`(institution_code, external_transaction_id)` 唯一。
- `reconciliation_task` / `reconciliation_difference`：任务与差异状态机（DETECTED → ANALYZING → RESOLVED）。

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
| 外部流水 | `(institution_code, external_transaction_id)` 唯一 |

### 4.4 状态机与恢复

- 提现/支付：`READY → PROCESSING → SUCCEEDED / FAILED / UNKNOWN`，渠道超时进入 UNKNOWN 并保持冻结。
- 卡授权：`AUTHORIZED → PARTIALLY_CAPTURED → CLEARED / REVERSED`。
- 冻结过期**不等于**自动释放，必须先确认外部最终状态。
- Outbox 发布器扫描 `NEW` 事件，演示环境以日志代替 Kafka；消费端需按 `event_id` 幂等。

### 4.5 对账

`ReconciliationService` 内置以下检查：

1. 借贷平衡（按交易、币种）。
2. POSTED 交易是否缺分录、是否存在孤立分录。
3. 账务余额快照与分录汇总是否一致。
4. 账户余额与账务用户负债（`2001 + 2003`）是否一致。
5. 支付成功但未记账、卡已清算但无 COMMIT 账务。
6. 外部流水未匹配。

差异只记录、不直接修改历史分录；金额调整必须通过新的账务交易完成。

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
| POST | `/funds/transfers` | 内部转账 |
| GET | `/ledger/accounts/{accountNo}/balance`、`/entries` | 账务余额、分录 |
| GET | `/ledger/transactions/{transactionNo}` | 账务交易详情 |
| POST | `/ledger/transactions/{transactionNo}/reverse` | 冲正 |
| POST | `/payments/deposits`、`/payments/withdrawals` | 创建入金/出金订单 |
| POST | `/payments/{paymentNo}/confirm`、`/settle`、`/refunds` | 确认入金、出金结算、退款 |
| POST | `/payments/callbacks` | 渠道回调（去重） |
| POST | `/cards/accounts`、`/cards` | 创建卡账户、卡片 |
| POST | `/cards/authorizations`、`.../clearing`、`.../refunds`、`.../reversal` | 授权、清算、退款、撤销 |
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
bash scripts/run-all.sh
```

或分别执行：

```bash
bash scripts/verify-core.sh
bash scripts/verify-concurrency.sh
mysql -h127.0.0.1 -P3306 -uroot -proot cherryfi < scripts/sql/verify-invariants.sql
```

验证内容：

- 入金、冻结、部分扣款、释放、幂等重放、超释放拒绝；
- 内部转账、出金成功/失败、卡授权/清算/退款；
- 全量对账差异数为 0；
- 并发扣款不超扣、不出现负余额；
- SQL 层 11 项不变量全部为 0。

---

## 7. 初始数据

`V7__seed_data.sql` 提供：

- 3 个法律实体：`US_ENTITY`、`EU_ENTITY`、`UK_ENTITY`。
- 9 个资产：USD、EUR、GBP、BTC、ETH、USDT-ERC20、USDT-TRC20、USDC-ERC20、SOL。
- 12 个会计科目（资产、负债、收入、费用）。
- 5 个 Treasury 资金账户、8 个支付渠道、1 个 USD 虚拟卡产品。
- 演示用户 `1001/1002/1003` 与企业 `2001`。

---

## 8. 设计边界与后续扩展

本期明确不包含：

- 真实银行、卡组织、Processor、区块链、MPC/HSM、KMS 对接（以 Mock 适配器代替）。
- 真实 Kafka 集群（Outbox 表 + 日志发布器，接口保持可替换）。
- 完整 KYC/KYB/AML/制裁筛查流程。
- Exchange、Custody 的外部成交、链上监听、签名与归集逻辑。

扩展方向：

1. 将 Outbox 发布器替换为 Kafka Producer，并为消费端加入幂等表。
2. 按领域拆分数据库时，将 Account/Funds/Ledger 的本地事务改为可恢复的跨服务状态机。
3. 接入真实渠道 Adapter 与统一错误码映射。
4. 增加链上 `chain_id + tx_hash + event_index` 幂等监听与确认策略。
5. 增加账期关账、批量过账、余额影子表重建与差异工单审批。
