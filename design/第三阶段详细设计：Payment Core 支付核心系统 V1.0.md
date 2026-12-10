# **第三份详细设计：Payment Core 支付核心系统 V1.0**

本阶段按照已经确定的总体架构和前两份设计继续推进，设计 **Payment Core（支付核心系统）**。

本设计沿用两个既定原则：

1. **Account/Funds 与 Ledger 第一阶段同库、同 MySQL 事务边界**：资金余额、冻结、账务分录和 Outbox 原子提交。
2. **Ledger 采用独立冻结负债明细科目**：冻结和解冻属于可用负债与冻结负债之间的重分类，不重复减少客户总负债；Ledger Balance 可从不可变 Entry 重建。

Payment Core 不负责维护第二套余额，也不直接操作银行账户或区块链私钥。它负责支付业务订单、支付指令、渠道交易、渠道路由、支付状态、退款和异常恢复，并通过 Funds/Ledger 完成资金操作。

**本阶段设计范围**

核心模型

支付订单、支付尝试、渠道交易、退款订单

支付流程

法币入金、数字资产入金、法币出金、数字资产出金

渠道能力

Adapter、Router、回调、查询、错误码映射

资金安全

幂等、冻结、扣款、释放、账务关联

异常恢复

超时、重复通知、乱序、人工审核、自动补偿

运营核对

渠道对账、退款、清算、结算

## **1. 系统职责与整体架构**

### **1.1 Payment Core 的职责边界**

| 模块               | 核心职责          | 不负责       |
| ---------------- | ------------- | --------- |
| Payment Order    | 记录用户支付意图及业务状态 | 账户余额计算    |
| Payment Attempt  | 管理一次渠道执行尝试    | 最终账务余额    |
| Channel Adapter  | 屏蔽不同渠道 API 差异 | 业务资金决策    |
| Payment Router   | 选择渠道和执行策略     | 账务记账      |
| Callback Handler | 验签、去重、接收渠道事件  | 直接无条件增加余额 |
| Refund           | 退款申请、执行、状态跟踪  | 修改历史分录    |
| Funds            | 冻结、扣款、解冻、入账   | 渠道接入      |
| Ledger           | 记录复式账务事实      | 支付业务状态机   |
| Reconciliation   | 发现业务、渠道和账务差异  | 自动猜测并修改资金 |

### **1.2 整体架构**

**Client / Merchant / Internal Service**

REST API · Webhook · SDK · Admin Console

**Payment Core**

Payment Order · Attempt · Refund · State Machine

**Payment Router**

成本、成功率、可用性、限额、币种

**Channel Adapter**

标准化请求、响应、回调和查询

**Bank / PSP**

ACH · SEPA · Wire · FPS

**Card / Acquirer**

Visa · Mastercard · PSP

**Blockchain**

BTC · EVM · TRON · Solana

**Account / Funds + Ledger**

冻结、扣款、入账、解冻、复式分录、Outbox

**Reconciliation / Clearing / Settlement**

渠道流水、银行流水、链上交易、差异处理

### **1.3 核心设计原则**

- Payment Order 是支付业务事实，Attempt 是一次渠道执行事实。
- 一笔 Payment Order 可以有多次 Attempt，但同一时刻只能有符合策略的一次有效执行。
- 渠道返回成功不代表内部账务已经成功；支付业务状态和 Ledger 状态分开管理。
- 渠道超时不等于支付失败，必须进入状态查询和恢复流程。
- 所有影响资金的操作必须通过 Funds/Ledger。
- 外部渠道调用不能放在 MySQL 长事务中。
- 渠道请求、回调、消息消费、定时恢复均需要幂等。
- 支付渠道的最终性具有差异：ACH、银行卡、Wire、SEPA、链上交易不能套用同一种成功定义。

## **2. 支付业务模型**

支付系统最重要的建模原则是：**支付订单、渠道执行、资金操作、账务分录不能混为一张表或一个状态。**

例如，用户发起一笔 100 USD 提现：

1. 创建一笔 Payment Order。
2. 冻结用户 100 USD。
3. 创建渠道 Attempt。
4. 调用银行渠道。
5. 银行处理成功。
6. Funds 消耗冻结资金，Ledger 记录最终扣款。
7. Payment Order 更新为成功。

其中，Payment Order 表示用户的业务请求，Attempt 表示实际向银行发起的一次执行，Funds/Ledger 表示内部资金事实。

### **2.1 核心领域对象**

| 对象                 | 说明           | 关系                     |
| ------------------ | ------------ | ---------------------- |
| Payment Order      | 支付业务订单       | 一个订单可以有多个 Attempt      |
| Payment Attempt    | 单次渠道执行尝试     | 关联一个渠道及一次外部请求          |
| Payment Channel    | 支付渠道配置       | 可被多个订单使用               |
| Channel Event      | 渠道回调、通知或查询结果 | 一个 Attempt 可以有多个事件     |
| Funds Operation    | 内部资金操作       | 关联 Payment Order 的资金阶段 |
| Ledger Transaction | 账务记账事务       | 关联具体业务事件               |
| Refund Order       | 退款订单         | 关联原支付订单                |
| Unallocated Fund   | 未识别资金        | 后续通过人工或自动匹配归属          |

### **2.2 Payment Order 类型**

建议使用 `direction + payment_type` 区分支付方向和具体业务：

| Direction | Payment Type      | 业务含义      |
| --------- | ----------------- | --------- |
| INBOUND   | FIAT_DEPOSIT      | 法币入金      |
| INBOUND   | CRYPTO_DEPOSIT    | 数字资产充值    |
| INBOUND   | CARD_DEPOSIT      | 银行卡入金     |
| OUTBOUND  | FIAT_WITHDRAWAL   | 法币提现      |
| OUTBOUND  | CRYPTO_WITHDRAWAL | 数字资产提现    |
| OUTBOUND  | CARD_PAYOUT       | 卡支付或卡出款场景 |
| INTERNAL  | INTERNAL_TRANSFER | 平台内部资金转账  |

注意：银行卡消费授权和清算应由独立的 Card Issuing 模块管理。本表中的 CARD_DEPOSIT 是银行卡入金，不是卡授权交易。

### **2.3 金额模型**

支付金额不能只设计一个 `amount` 字段。

建议区分：

| 字段               | 含义          | 示例      |
| ---------------- | ----------- | ------- |
| requested_amount | 用户请求金额      | 100 USD |
| payment_amount   | 实际支付金额      | 100 USD |
| channel_amount   | 渠道执行金额      | 100 USD |
| fee_amount       | 渠道或平台手续费    | 2 USD   |
| net_amount       | 用户实际入账或收款金额 | 98 USD  |
| settled_amount   | 渠道最终结算金额    | 100 USD |
| refunded_amount  | 累计退款金额      | 20 USD  |

金额统一使用最小货币单位整数，或者精确 DECIMAL，禁止使用 `FLOAT/DOUBLE`。

例如：

- USD：2 位小数，100 USD 表示 10000 cents。
- JPY：通常 0 位小数。
- BTC：需要按照资产精度处理。
- ETH：按照链上资产 decimals 处理。

对于数字资产，建议额外保存 `asset_id`、`network`、`contract_address`、`decimals`，不能仅凭 `currency_code` 判断资产。

## **3. 支付状态机设计**

### **3.1 Payment Order 状态**

建议定义以下状态：

| 状态            | 含义         | 是否允许资金操作     |
| ------------- | ---------- | ------------ |
| CREATED       | 已创建        | 否            |
| RISK_PENDING  | 等待风控审核     | 否            |
| READY         | 已通过审核，等待执行 | 根据方向冻结或等待入账  |
| PROCESSING    | 渠道处理中      | 取决于支付方向      |
| UNKNOWN       | 渠道结果未知     | 保持资金保护措施     |
| SUCCEEDED     | 支付业务成功     | 按业务完成记账      |
| FAILED        | 确认失败       | 可按规则释放冻结     |
| EXPIRED       | 超过业务有效期    | 必须确认外部未执行    |
| CANCELLED     | 已取消        | 必须确认外部未执行    |
| MANUAL_REVIEW | 需要人工处理     | 不允许自动释放不确定资金 |
| RETURNED      | 已发生退回或撤回   | 需要独立的退回账务事件  |

这里需要特别注意：`SUCCEEDED` 并不代表所有支付方式都绝对不可撤销。例如 ACH 可能在入账后发生退回。因此，业务成功与资金最终不可撤销是两个不同概念。

退款状态也不建议混入 Payment Order 的普通执行状态，而应通过 Refund Order 独立管理。

### **3.2 状态流转**

\#chatgpt-mermaid-\_r_2i5\_{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;fill:rgb(13, 13, 13);}@keyframes edge-animation-frame{from{stroke-dashoffset:0;}}@keyframes dash{to{stroke-dashoffset:0;}}#chatgpt-mermaid-\_r_2i5\_ .edge-animation-slow{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 50s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2i5\_ .edge-animation-fast{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 20s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2i5\_ .error-icon{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2i5\_ .error-text{fill:rgb(13, 13, 13);stroke:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .edge-thickness-normal{stroke-width:1px;}#chatgpt-mermaid-\_r_2i5\_ .edge-thickness-thick{stroke-width:3.5px;}#chatgpt-mermaid-\_r_2i5\_ .edge-pattern-solid{stroke-dasharray:0;}#chatgpt-mermaid-\_r_2i5\_ .edge-thickness-invisible{stroke-width:0;fill:none;}#chatgpt-mermaid-\_r_2i5\_ .edge-pattern-dashed{stroke-dasharray:3;}#chatgpt-mermaid-\_r_2i5\_ .edge-pattern-dotted{stroke-dasharray:2;}#chatgpt-mermaid-\_r_2i5\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ .marker.cross{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ svg{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;}#chatgpt-mermaid-\_r_2i5\_ p{margin:0;}#chatgpt-mermaid-\_r_2i5\_ defs [id$="-barbEnd"]{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ g.stateGroup text{fill:rgb(83, 154, 248);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_2i5\_ g.stateGroup text{fill:rgb(13, 13, 13);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_2i5\_ g.stateGroup .state-title{font-weight:bolder;fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ g.stateGroup rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2i5\_ g.stateGroup line{stroke:rgb(143, 143, 143);stroke-width:1;}#chatgpt-mermaid-\_r_2i5\_ .transition{stroke:rgb(143, 143, 143);stroke-width:1;fill:none;}#chatgpt-mermaid-\_r_2i5\_ .stateGroup .composit{fill:transparent;border-bottom:1px;}#chatgpt-mermaid-\_r_2i5\_ .stateGroup .alt-composit{fill:#e0e0e0;border-bottom:1px;}#chatgpt-mermaid-\_r_2i5\_ .state-note{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2i5\_ .state-note text{fill:rgb(13, 13, 13);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_2i5\_ .stateLabel .box{stroke:none;stroke-width:0;fill:rgb(222, 234, 251);opacity:0.5;}#chatgpt-mermaid-\_r_2i5\_ .edgeLabel .label rect{fill:rgb(222, 234, 251);opacity:0.5;}#chatgpt-mermaid-\_r_2i5\_ .edgeLabel{background-color:rgb(252, 252, 252);text-align:center;}#chatgpt-mermaid-\_r_2i5\_ .edgeLabel p{background-color:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2i5\_ .edgeLabel rect{opacity:0.5;background-color:rgb(252, 252, 252);fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2i5\_ .edgeLabel .label text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .label div .edgeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .stateLabel text{fill:rgb(13, 13, 13);font-size:10px;font-weight:bold;}#chatgpt-mermaid-\_r_2i5\_ .node circle.state-start{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ .node .fork-join{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ .node circle.state-end{fill:rgb(83, 154, 248);stroke:transparent;stroke-width:1.5;}#chatgpt-mermaid-\_r_2i5\_ .end-state-inner{fill:transparent;stroke-width:1.5;}#chatgpt-mermaid-\_r_2i5\_ .node rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_2i5\_ .node polygon{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_2i5\_ [id$="-barbEnd"]{fill:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2i5\_ .statediagram-cluster rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_2i5\_ .cluster-label,#chatgpt-mermaid-\_r_2i5\_ .nodeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .statediagram-cluster rect.outer{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-state .divider{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2i5\_ .statediagram-state .title-state{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-cluster.statediagram-cluster .inner{fill:transparent;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-cluster.statediagram-cluster-alt .inner{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2i5\_ .statediagram-cluster .inner{rx:0;ry:0;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-state rect.basic{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-state rect.divider{stroke-dasharray:10,10;fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2i5\_ .note-edge{stroke-dasharray:5;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-note rect{fill:rgb(243, 243, 243);stroke:rgb(107, 198, 127);stroke-width:1px;rx:0;ry:0;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-note rect{fill:rgb(243, 243, 243);stroke:rgb(107, 198, 127);stroke-width:1px;rx:0;ry:0;}#chatgpt-mermaid-\_r_2i5\_ .statediagram-note text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .statediagram-note .nodeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ .statediagram .edgeLabel{color:red;}#chatgpt-mermaid-\_r_2i5\_ [id$="-dependencyStart"],#chatgpt-mermaid-\_r_2i5\_ [id$="-dependencyEnd"]{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);stroke-width:1;}#chatgpt-mermaid-\_r_2i5\_ .statediagramTitleText{text-anchor:middle;font-size:18px;fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].statediagram-cluster rect{fill:rgb(222, 234, 251);stroke:url(#chatgpt-mermaid-\_r_2i5\_-gradient);stroke-width:1;}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].statediagram-cluster rect.outer{rx:5px;ry:5px;filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ .node .neo-node{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node rect,#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].cluster rect,#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node polygon{stroke:url(#chatgpt-mermaid-\_r_2i5\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].swimlane.cluster rect{filter:none;}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node path{stroke:url(#chatgpt-mermaid-\_r_2i5\_-gradient);stroke-width:1px;}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node .outer-path{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node .neo-line path{stroke:rgb(83, 154, 248);filter:none;}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node circle{stroke:url(#chatgpt-mermaid-\_r_2i5\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].node circle .state-start{fill:#000000;}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].icon-shape .icon{fill:url(#chatgpt-mermaid-\_r_2i5\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ [data-look="neo"].icon-shape .icon-neo path{stroke:url(#chatgpt-mermaid-\_r_2i5\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2i5\_ :root{--mermaid-font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";}CREATEDRISK_PENDINGREADYFAILEDPROCESSINGSUCCEEDEDUNKNOWNMANUAL_REVIEWEXPIREDCANCELLEDRETURNED

其中 `UNKNOWN` 是非常关键的状态。

例如：

```
平台向银行发送提现请求
        |
        v
银行实际受理成功
        |
        v
银行响应在网络中丢失
        |
        v
平台请求超时
```

此时平台不能认为提现失败。

正确处理：

1. Payment Order 更新为 `UNKNOWN`。
2. 保留用户资金冻结。
3. 通过原渠道交易号或幂等请求号查询交易。
4. 查询结果成功，进入成功处理。
5. 查询结果明确失败，释放冻结资金。
6. 长时间无法确认，进入人工审核。

**禁止在 UNKNOWN 状态下直接释放资金，也禁止未经确认就向另一个渠道重新发起提现。**

### **3.3 Attempt 状态**

Payment Order 和 Attempt 的状态必须分离。

Attempt 建议使用：

```
CREATED
SUBMITTING
ACCEPTED
PROCESSING
SUCCEEDED
FAILED
UNKNOWN
CANCELLED
```

例如：

```
Payment Order: PROCESSING

Attempt 1:
  Channel: Bank A
  Status: FAILED

Attempt 2:
  Channel: Bank B
  Status: SUCCEEDED

Payment Order:
  Status: SUCCEEDED
```

但这只适用于 Attempt 1 已经被确认失败的场景。如果 Attempt 1 是 UNKNOWN，不能简单地创建 Attempt 2 并切换渠道，否则可能出现两家银行都执行成功，造成重复付款。

### **3.4 状态机控制原则**

所有状态变更必须通过统一的状态迁移服务：

```
boolean transition(
    PaymentOrder order,
    PaymentStatus expectedStatus,
    PaymentStatus targetStatus,
    String eventId
);
```

建议使用版本号进行并发控制：

```
UPDATE payment_order
SET status = ?,
    version = version + 1,
    updated_at = NOW()
WHERE id = ?
  AND status = ?
  AND version = ?;
```

更新行数为 0，说明状态已被其他线程改变，需要重新读取并判断事件是否重复或冲突。

## **4. MySQL 数据模型设计**

第一阶段 Payment Core 与 Account/Funds、Ledger 可以部署在同一 MySQL 集群，但业务表应按模块划分，资金操作通过既定事务边界协调。

### **4.1 payment_order：支付订单**

```
CREATE TABLE payment_order (
    id BIGINT NOT NULL AUTO_INCREMENT,
    payment_no VARCHAR(64) NOT NULL,
    legal_entity VARCHAR(32) NOT NULL,

    user_id BIGINT DEFAULT NULL,
    merchant_id BIGINT DEFAULT NULL,

    direction VARCHAR(16) NOT NULL,
    payment_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,

    source_account_id BIGINT DEFAULT NULL,
    destination_account_id BIGINT DEFAULT NULL,

    asset_id VARCHAR(64) NOT NULL,
    currency_code VARCHAR(16) NOT NULL,
    network VARCHAR(32) DEFAULT NULL,

    requested_amount DECIMAL(36, 18) NOT NULL,
    payment_amount DECIMAL(36, 18) NOT NULL,
    fee_amount DECIMAL(36, 18) NOT NULL DEFAULT 0,
    net_amount DECIMAL(36, 18) NOT NULL,

    refunded_amount DECIMAL(36, 18) NOT NULL DEFAULT 0,

    external_reference VARCHAR(128) DEFAULT NULL,
    funds_hold_no VARCHAR(64) DEFAULT NULL,

    risk_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    ledger_status VARCHAR(32) NOT NULL DEFAULT 'NOT_POSTED',

    idempotency_key VARCHAR(128) NOT NULL,

    expire_at DATETIME(3) DEFAULT NULL,
    version BIGINT NOT NULL DEFAULT 0,

    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_no (payment_no),
    UNIQUE KEY uk_legal_idempotency (
        legal_entity, idempotency_key
    ),
    KEY idx_user_created (user_id, created_at),
    KEY idx_merchant_created (merchant_id, created_at),
    KEY idx_status_updated (status, updated_at),
    KEY idx_external_reference (external_reference)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

说明：

- `payment_no`：平台支付订单号。
- `idempotency_key`：防止客户端重复创建支付订单。
- `external_reference`：渠道或外部业务关联号。
- `funds_hold_no`：关联 Funds 冻结操作。
- `ledger_status`：只反映本订单相关账务处理状态，不替代 Ledger 自身状态。
- `version`：状态并发控制。
- `legal_entity`：平台法律实体维度，便于多司法辖区隔离和账务核算。

金额使用 `DECIMAL(36,18)` 是通用示例。实际部署时应根据币种精度、最大金额和计算规则收敛精度；若使用最小单位整数，应同时保存币种精度元数据。

### **4.2 payment_attempt：支付渠道执行记录**

```
CREATE TABLE payment_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT,
    attempt_no VARCHAR(64) NOT NULL,
    payment_no VARCHAR(64) NOT NULL,

    channel_code VARCHAR(64) NOT NULL,
    channel_account_id VARCHAR(64) DEFAULT NULL,

    attempt_sequence INT NOT NULL,

    status VARCHAR(32) NOT NULL,

    request_id VARCHAR(128) NOT NULL,
    channel_transaction_id VARCHAR(128) DEFAULT NULL,

    request_amount DECIMAL(36, 18) NOT NULL,
    response_amount DECIMAL(36, 18) DEFAULT NULL,
    fee_amount DECIMAL(36, 18) DEFAULT NULL,

    request_snapshot JSON DEFAULT NULL,
    response_snapshot JSON DEFAULT NULL,

    error_code VARCHAR(64) DEFAULT NULL,
    error_message VARCHAR(512) DEFAULT NULL,

    submitted_at DATETIME(3) DEFAULT NULL,
    completed_at DATETIME(3) DEFAULT NULL,

    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    UNIQUE KEY uk_attempt_no (attempt_no),
    UNIQUE KEY uk_request_id (channel_code, request_id),
    UNIQUE KEY uk_payment_sequence (payment_no, attempt_sequence),
    KEY idx_channel_transaction (
        channel_code, channel_transaction_id
    ),
    KEY idx_payment_status (payment_no, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

`request_snapshot` 和 `response_snapshot` 仅保存必要的审计信息。需要对银行卡号、个人身份信息、账户信息等敏感字段进行脱敏或令牌化，不应将完整支付凭证、CVV 或密钥写入数据库日志。

### **4.3 payment_channel：渠道配置**

```
CREATE TABLE payment_channel (
    id BIGINT NOT NULL AUTO_INCREMENT,
    channel_code VARCHAR(64) NOT NULL,
    channel_name VARCHAR(128) NOT NULL,

    channel_type VARCHAR(32) NOT NULL,
    direction VARCHAR(16) NOT NULL,

    country_code VARCHAR(8) NOT NULL,
    currency_code VARCHAR(16) NOT NULL,

    status VARCHAR(16) NOT NULL,

    priority INT NOT NULL DEFAULT 100,
    success_rate DECIMAL(8, 6) DEFAULT NULL,
    cost_rate DECIMAL(12, 8) DEFAULT NULL,

    min_amount DECIMAL(36, 18) DEFAULT NULL,
    max_amount DECIMAL(36, 18) DEFAULT NULL,

    timeout_ms INT NOT NULL DEFAULT 10000,

    config JSON DEFAULT NULL,

    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_code (channel_code),
    KEY idx_route (
        country_code, currency_code, direction, status
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

实际生产中，渠道密钥、API Secret、证书和签名私钥不应存入普通配置 JSON，应通过 KMS、Secrets Manager 或 HSM 体系管理。

### **4.4 payment_channel_event：渠道事件记录**

```
CREATE TABLE payment_channel_event (
    id BIGINT NOT NULL AUTO_INCREMENT,

    channel_code VARCHAR(64) NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    channel_transaction_id VARCHAR(128) DEFAULT NULL,

    payment_no VARCHAR(64) DEFAULT NULL,
    attempt_no VARCHAR(64) DEFAULT NULL,

    event_type VARCHAR(64) NOT NULL,
    event_status VARCHAR(32) NOT NULL,

    signature_valid TINYINT NOT NULL DEFAULT 0,
    payload_hash VARCHAR(128) DEFAULT NULL,
    payload JSON DEFAULT NULL,

    process_status VARCHAR(32) NOT NULL DEFAULT 'RECEIVED',
    process_error VARCHAR(512) DEFAULT NULL,

    received_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    processed_at DATETIME(3) DEFAULT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_event (channel_code, event_id),
    KEY idx_channel_tx (
        channel_code, channel_transaction_id
    ),
    KEY idx_process_status (process_status, received_at),
    KEY idx_payment_no (payment_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

如果渠道没有稳定的事件 ID，需要根据渠道能力设计替代去重键，例如渠道交易号、事件类型、事件版本和规范化载荷摘要的组合。不能简单地只按原始 JSON 哈希去重，因为同一业务事件可能因字段顺序或时间戳不同而产生不同摘要。

### **4.5 refund_order：退款订单**

```
CREATE TABLE refund_order (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(64) NOT NULL,
    payment_no VARCHAR(64) NOT NULL,

    refund_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,

    refund_amount DECIMAL(36, 18) NOT NULL,
    refund_fee DECIMAL(36, 18) NOT NULL DEFAULT 0,

    channel_code VARCHAR(64) DEFAULT NULL,
    channel_refund_id VARCHAR(128) DEFAULT NULL,

    idempotency_key VARCHAR(128) NOT NULL,

    ledger_status VARCHAR(32) NOT NULL DEFAULT 'NOT_POSTED',

    reason VARCHAR(256) DEFAULT NULL,

    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_no (refund_no),
    UNIQUE KEY uk_refund_idempotency (idempotency_key),
    UNIQUE KEY uk_channel_refund (
        channel_code, channel_refund_id
    ),
    KEY idx_payment_no (payment_no, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

### **4.6 其他建议表**

| 表名                                  | 用途               |
| ----------------------------------- | ---------------- |
| `payment_outbox`                    | Payment 领域事件可靠发布 |
| `payment_idempotency_record`        | API 幂等请求及响应结果    |
| `payment_unallocated_fund`          | 未识别入金            |
| `payment_channel_statement`         | 渠道对账文件批次         |
| `payment_channel_statement_item`    | 渠道对账明细           |
| `payment_reconciliation_difference` | 支付对账差异           |
| `payment_manual_operation_log`      | 人工审核及操作审计        |

注意：上述 SQL 是核心字段示例。生产环境还需要统一金额精度、外键策略、分库分表键、数据保留周期和敏感数据加密方案。若采用 MySQL 5.7，需要特别处理 JSON 能力、索引长度和约束兼容问题；不能依赖 5.7 的 `CHECK` 约束执行资金规则。

## **5. 渠道适配器与支付路由**

### **5.1 Channel Adapter 设计**

不同支付渠道的接口差异很大：

- ACH：异步处理，可能出现退回。
- SEPA：银行转账，状态和结算时效依赖具体通道。
- Wire：银行电汇，可能通过银行流水而不是实时 API 确认。
- FPS：英国快速支付系统，需关注银行侧处理结果。
- Card PSP：通常有授权、捕获、退款等不同操作。
- Blockchain：需要处理交易广播、确认数、重组和链上失败。

不能让 Payment Core 直接依赖每家渠道的原始 API。

建议定义统一接口：

```
public interface PaymentChannelAdapter {

    ChannelSubmitResult submit(
        ChannelPaymentRequest request
    );

    ChannelQueryResult query(
        ChannelQueryRequest request
    );

    ChannelCancelResult cancel(
        ChannelCancelRequest request
    );

    ChannelRefundResult refund(
        ChannelRefundRequest request
    );

    ChannelVerifyResult verifyCallback(
        CallbackRequest request
    );

    ChannelCallbackEvent parseCallback(
        CallbackRequest request
    );
}
```

其中：

- `submit`：提交支付请求。
- `query`：查询渠道交易状态。
- `cancel`：取消尚未完成的交易，不能假设所有渠道都支持。
- `refund`：发起退款。
- `verifyCallback`：验证回调签名。
- `parseCallback`：把渠道原始通知转换为平台统一事件。

统一响应结构：

```
public class ChannelSubmitResult {

    private String channelTransactionId;

    private ChannelStatus status;

    private BigDecimal amount;

    private String currency;

    private String errorCode;

    private String errorMessage;

    private boolean retryable;
}
```

建议统一渠道状态：

```
public enum ChannelStatus {

    ACCEPTED,
    PROCESSING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    UNKNOWN,
    RETURNED
}
```

注意：`ACCEPTED` 只表示渠道接受请求，不一定意味着资金已经完成支付或结算。

### **5.2 渠道错误码标准化**

各渠道错误码不能直接暴露给业务层，应转换为平台错误分类：

| 标准错误分类              | 示例     | 处理方式       |
| ------------------- | ------ | ---------- |
| INVALID_REQUEST     | 参数错误   | 不重试        |
| INSUFFICIENT_FUNDS  | 资金不足   | 失败         |
| ACCOUNT_INVALID     | 银行账户无效 | 失败或要求用户修正  |
| RISK_REJECTED       | 风控拒绝   | 人工或终止      |
| CHANNEL_UNAVAILABLE | 渠道不可用  | 可考虑切换渠道    |
| RATE_LIMITED        | 请求限流   | 按策略退避      |
| TIMEOUT             | 请求超时   | 进入 UNKNOWN |
| DUPLICATE_REQUEST   | 重复请求   | 查询原交易      |
| COMPLIANCE_REJECTED | 合规拒绝   | 按合规策略处理    |
| UNKNOWN_ERROR       | 未知异常   | 查询渠道状态     |

最重要的是区分：

- **明确拒绝**：渠道没有接受请求，可以考虑重试或切换渠道。
- **请求已受理**：等待后续结果。
- **结果未知**：先查询，不能盲目重试。
- **明确成功**：进入资金完成流程。

### **5.3 Payment Router 路由引擎**

Payment Router 负责从可用渠道中选择执行通道。

建议路由输入参数：

```
Country
Legal Entity
Currency
Payment Direction
Payment Type
Amount
Payment Method
Risk Level
Customer Tier
Channel Availability
Channel Success Rate
Channel Cost
Channel Limit
```

路由过程：

\#chatgpt-mermaid-\_r_2ke\_{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;fill:rgb(13, 13, 13);}@keyframes edge-animation-frame{from{stroke-dashoffset:0;}}@keyframes dash{to{stroke-dashoffset:0;}}#chatgpt-mermaid-\_r_2ke\_ .edge-animation-slow{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 50s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2ke\_ .edge-animation-fast{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 20s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2ke\_ .error-icon{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2ke\_ .error-text{fill:rgb(13, 13, 13);stroke:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .edge-thickness-normal{stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .edge-thickness-thick{stroke-width:3.5px;}#chatgpt-mermaid-\_r_2ke\_ .edge-pattern-solid{stroke-dasharray:0;}#chatgpt-mermaid-\_r_2ke\_ .edge-thickness-invisible{stroke-width:0;fill:none;}#chatgpt-mermaid-\_r_2ke\_ .edge-pattern-dashed{stroke-dasharray:3;}#chatgpt-mermaid-\_r_2ke\_ .edge-pattern-dotted{stroke-dasharray:2;}#chatgpt-mermaid-\_r_2ke\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2ke\_ .marker.cross{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2ke\_ svg{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;}#chatgpt-mermaid-\_r_2ke\_ p{margin:0;}#chatgpt-mermaid-\_r_2ke\_ .label{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .cluster-label text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .cluster-label span{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .cluster-label span p{background-color:transparent;}#chatgpt-mermaid-\_r_2ke\_ .label text,#chatgpt-mermaid-\_r_2ke\_ span{fill:rgb(13, 13, 13);color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .node rect,#chatgpt-mermaid-\_r_2ke\_ .node circle,#chatgpt-mermaid-\_r_2ke\_ .node ellipse,#chatgpt-mermaid-\_r_2ke\_ .node polygon,#chatgpt-mermaid-\_r_2ke\_ .node path{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .rough-node .label text,#chatgpt-mermaid-\_r_2ke\_ .node .label text,#chatgpt-mermaid-\_r_2ke\_ .image-shape .label,#chatgpt-mermaid-\_r_2ke\_ .icon-shape .label{text-anchor:middle;}#chatgpt-mermaid-\_r_2ke\_ .node .katex path{fill:#000;stroke:#000;stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .rough-node .label,#chatgpt-mermaid-\_r_2ke\_ .node .label,#chatgpt-mermaid-\_r_2ke\_ .image-shape .label,#chatgpt-mermaid-\_r_2ke\_ .icon-shape .label{text-align:center;}#chatgpt-mermaid-\_r_2ke\_ .node.clickable{cursor:pointer;}#chatgpt-mermaid-\_r_2ke\_ .root .anchor path{fill:rgb(143, 143, 143)!important;stroke-width:0;stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2ke\_ .arrowheadPath{fill:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2ke\_ .edgePath .path{stroke:rgb(143, 143, 143);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .flowchart-link{stroke:rgb(143, 143, 143);fill:none;}#chatgpt-mermaid-\_r_2ke\_ .edgeLabel{background-color:rgb(252, 252, 252);text-align:center;}#chatgpt-mermaid-\_r_2ke\_ .edgeLabel p{background-color:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2ke\_ .edgeLabel rect{opacity:0.5;background-color:rgb(252, 252, 252);fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2ke\_ .labelBkg{background-color:rgba(252, 252, 252, 0.5);}#chatgpt-mermaid-\_r_2ke\_ .cluster rect{fill:rgb(243, 243, 243);stroke:rgba(0, 0, 0, 0.1);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .cluster text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ .cluster span{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ div.mermaidTooltip{position:absolute;text-align:center;max-width:200px;padding:2px;font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:12px;background:rgb(243, 243, 243);border:1px solid rgba(0, 0, 0, 0.1);border-radius:2px;pointer-events:none;z-index:100;}#chatgpt-mermaid-\_r_2ke\_ .flowchartTitleText{text-anchor:middle;font-size:18px;fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2ke\_ rect.text{fill:none;stroke-width:0;}#chatgpt-mermaid-\_r_2ke\_ .icon-shape,#chatgpt-mermaid-\_r_2ke\_ .image-shape{background-color:rgb(252, 252, 252);text-align:center;}#chatgpt-mermaid-\_r_2ke\_ .icon-shape p,#chatgpt-mermaid-\_r_2ke\_ .image-shape p{background-color:rgb(252, 252, 252);padding:2px;}#chatgpt-mermaid-\_r_2ke\_ .icon-shape .label rect,#chatgpt-mermaid-\_r_2ke\_ .image-shape .label rect{opacity:0.5;background-color:rgb(252, 252, 252);fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2ke\_ .label-icon{display:inline-block;height:1em;overflow:visible;vertical-align:-0.125em;}#chatgpt-mermaid-\_r_2ke\_ .node .label-icon path{fill:currentColor;stroke:revert;stroke-width:revert;}#chatgpt-mermaid-\_r_2ke\_ .node .neo-node{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node rect,#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].cluster rect,#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node polygon{stroke:url(#chatgpt-mermaid-\_r_2ke\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].swimlane.cluster rect{filter:none;}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node path{stroke:url(#chatgpt-mermaid-\_r_2ke\_-gradient);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node .outer-path{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node .neo-line path{stroke:rgb(83, 154, 248);filter:none;}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node circle{stroke:url(#chatgpt-mermaid-\_r_2ke\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].node circle .state-start{fill:#000000;}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].icon-shape .icon{fill:url(#chatgpt-mermaid-\_r_2ke\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2ke\_ [data-look="neo"].icon-shape .icon-neo path{stroke:url(#chatgpt-mermaid-\_r_2ke\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2ke\_ .node text{font-size:14px;font-weight:600;letter-spacing:normal;fill:rgb(0, 79, 153);}#chatgpt-mermaid-\_r_2ke\_ .edgeLabels text{font-size:13px;font-weight:600;letter-spacing:-0.08px;fill:rgb(0, 79, 153);}#chatgpt-mermaid-\_r_2ke\_ .node tspan[font-weight="normal"],#chatgpt-mermaid-\_r_2ke\_ .edgeLabels tspan[font-weight="normal"]{font-weight:600;}#chatgpt-mermaid-\_r_2ke\_ .edgeLabel .label rect{opacity:1;rx:13px;ry:13px;fill:rgb(245, 250, 255);stroke:rgb(206, 219, 229);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .node rect,#chatgpt-mermaid-\_r_2ke\_ .node circle,#chatgpt-mermaid-\_r_2ke\_ .node ellipse,#chatgpt-mermaid-\_r_2ke\_ .node polygon,#chatgpt-mermaid-\_r_2ke\_ .node path{fill:rgb(229, 243, 255);stroke:rgba(0, 0, 0, 0.1);stroke-width:1px;}#chatgpt-mermaid-\_r_2ke\_ .node rect{rx:16px;ry:16px;}#chatgpt-mermaid-\_r_2ke\_ .mermaid-decision .label-container{fill:rgb(245, 250, 255);stroke:rgb(206, 219, 229);stroke-dasharray:2,2;}#chatgpt-mermaid-\_r_2ke\_ .edgePaths .flowchart-link{stroke:rgb(143, 143, 143);stroke-width:1px;stroke-linecap:round;stroke-linejoin:round;}#chatgpt-mermaid-\_r_2ke\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2ke\_ :root{--mermaid-font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";}Payment OrderLoad Route PolicyFilter Country and CurrencyFilter Legal Entity andMethodCheck Amount and ChannelLimitsCheck Risk and ChannelAvailabilityAvailable Channels?Reject or Manual ReviewCalculate Route ScoreSelect ChannelCreate Payment AttemptSubmit to ChannelNoYes

可以使用加权评分模型：

\\[ Score(c)=w_1S_c-w_2C_c+w_3A_c-w_4R_c \\]

其中：

- \\(S_c\\)：渠道成功率。
- \\(C_c\\)：渠道成本。
- \\(A_c\\)：渠道可用性。
- \\(R_c\\)：风险或失败惩罚。
- \\(w_1,w_2,w_3,w_4\\)：业务配置权重。

注意，这只是路由策略的一个简化模型。实际系统还需要考虑金额区间、渠道额度、商户合同费率、国家限制、客户风险等级、流动性和 SLA。

### **5.4 路由策略配置**

例如：

| 条件              | 渠道优先级                       |
| --------------- | --------------------------- |
| USD + ACH + 美国  | Bank A → Bank B             |
| USD + Wire + 美国 | Bank C → Bank A             |
| EUR + SEPA + 欧洲 | PSP A → PSP B               |
| GBP + FPS + 英国  | PSP C → PSP D               |
| 数字资产 BTC        | Custody Provider A → 自营节点服务 |

渠道优先级不能仅靠固定数字决定。建议同时设置：

- 成本上限。
- 成功率下限。
- 单渠道每日限额。
- 单币种余额限额。
- 单商户限额。
- 熔断阈值。
- 恢复探测阈值。
- 司法辖区和合规准入规则。

### **5.5 渠道熔断**

当渠道出现连续失败、超时比例升高或延迟异常时，路由器应该暂停将新订单分配给该渠道。

建议状态：

```
CLOSED      正常
OPEN        熔断
HALF_OPEN   半开探测
```

需要注意：

**熔断只影响新订单路由，不代表已经提交到该渠道的订单失败。**

已进入 UNKNOWN 的订单仍必须查询原渠道，不能因为渠道熔断就释放冻结资金。

## **6. 核心支付流程设计**

### **6.1 法币入金流程**

以用户通过 ACH 向平台充值 100 USD 为例。

LedgerFundsRiskBank/PSPPayment CoreUserLedgerFundsRiskBank/PSPPayment CoreUser#chatgpt-mermaid-\_r_2kp\_{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;fill:rgb(13, 13, 13);}@keyframes edge-animation-frame{from{stroke-dashoffset:0;}}@keyframes dash{to{stroke-dashoffset:0;}}#chatgpt-mermaid-\_r_2kp\_ .edge-animation-slow{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 50s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2kp\_ .edge-animation-fast{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 20s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2kp\_ .error-icon{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2kp\_ .error-text{fill:rgb(13, 13, 13);stroke:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2kp\_ .edge-thickness-normal{stroke-width:1px;}#chatgpt-mermaid-\_r_2kp\_ .edge-thickness-thick{stroke-width:3.5px;}#chatgpt-mermaid-\_r_2kp\_ .edge-pattern-solid{stroke-dasharray:0;}#chatgpt-mermaid-\_r_2kp\_ .edge-thickness-invisible{stroke-width:0;fill:none;}#chatgpt-mermaid-\_r_2kp\_ .edge-pattern-dashed{stroke-dasharray:3;}#chatgpt-mermaid-\_r_2kp\_ .edge-pattern-dotted{stroke-dasharray:2;}#chatgpt-mermaid-\_r_2kp\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2kp\_ .marker.cross{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2kp\_ svg{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;}#chatgpt-mermaid-\_r_2kp\_ p{margin:0;}#chatgpt-mermaid-\_r_2kp\_ .actor{stroke:rgb(83, 154, 248);fill:rgb(222, 234, 251);stroke-width:1;}#chatgpt-mermaid-\_r_2kp\_ rect.actor.outer-path[data-look="neo"]{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ rect.note[data-look="neo"]{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ text.actor>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2kp\_ .actor-line{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2kp\_ .innerArc{stroke-width:1.5;stroke-dasharray:none;}#chatgpt-mermaid-\_r_2kp\_ .messageLine0{stroke-width:1.5;stroke-dasharray:none;stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2kp\_ .messageLine1{stroke-width:1.5;stroke-dasharray:2,2;stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2kp\_ [id$="-arrowhead"] path{fill:rgb(97, 97, 97);stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2kp\_ .sequenceNumber{fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2kp\_ [id$="-sequencenumber"]{fill:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2kp\_ [id$="-crosshead"] path{fill:rgb(97, 97, 97);stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2kp\_ .messageText{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2kp\_ .labelBox{stroke:rgba(0, 0, 0, 0.1);fill:rgb(252, 252, 252);filter:none;}#chatgpt-mermaid-\_r_2kp\_ .labelText,#chatgpt-mermaid-\_r_2kp\_ .labelText>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2kp\_ .loopText,#chatgpt-mermaid-\_r_2kp\_ .loopText>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2kp\_ .sectionTitle,#chatgpt-mermaid-\_r_2kp\_ .sectionTitle>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2kp\_ .loopLine{stroke-width:2px;stroke-dasharray:2,2;stroke:rgba(0, 0, 0, 0.1);fill:rgba(0, 0, 0, 0.1);}#chatgpt-mermaid-\_r_2kp\_ .note{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2kp\_ .noteText,#chatgpt-mermaid-\_r_2kp\_ .noteText>tspan{fill:rgb(13, 13, 13);stroke:none;font-weight:normal;}#chatgpt-mermaid-\_r_2kp\_ .activation0{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2kp\_ .activation1{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2kp\_ .activation2{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2kp\_ .actorPopupMenu{position:absolute;}#chatgpt-mermaid-\_r_2kp\_ .actorPopupMenuPanel{position:absolute;fill:rgb(222, 234, 251);box-shadow:0px 8px 16px 0px rgba(0,0,0,0.2);filter:drop-shadow(3px 5px 2px rgb(0 0 0 / 0.4));}#chatgpt-mermaid-\_r_2kp\_ .actor-man circle,#chatgpt-mermaid-\_r_2kp\_ line{fill:rgb(222, 234, 251);stroke-width:2px;}#chatgpt-mermaid-\_r_2kp\_ g rect.rect{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2kp\_ .node .neo-node{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node rect,#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].cluster rect,#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node polygon{stroke:url(#chatgpt-mermaid-\_r_2kp\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].swimlane.cluster rect{filter:none;}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node path{stroke:url(#chatgpt-mermaid-\_r_2kp\_-gradient);stroke-width:1px;}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node .outer-path{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node .neo-line path{stroke:rgb(83, 154, 248);filter:none;}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node circle{stroke:url(#chatgpt-mermaid-\_r_2kp\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].node circle .state-start{fill:#000000;}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].icon-shape .icon{fill:url(#chatgpt-mermaid-\_r_2kp\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ [data-look="neo"].icon-shape .icon-neo path{stroke:url(#chatgpt-mermaid-\_r_2kp\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2kp\_ :root{--mermaid-font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";}Create DepositCreate Payment OrderCreate Deposit InstructionAcceptedPayment NotificationVerify and DeduplicateQuery Payment StatusConfirmedRisk ReviewApprovedCredit User AccountPost Ledger EntriesCommitFunds CompletedDeposit Succeeded

实际流程中，平台可能通过虚拟账户、收款账户或银行流水识别入金，不一定需要平台主动调用银行创建支付指令。

入金确认前应区分：

1. 收到支付通知。
2. 银行或 PSP 已接受付款。
3. 资金已进入渠道或平台银行账户。
4. 资金已完成结算。
5. 资金通过风险审核，可以向用户提供可用余额。

这几个阶段不能简单合并。

#### **账务示例**

假设收到 100 USD，先确认渠道应收：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| PSP 应收款   | 100 | 0   |
| 客户资金负债—可用 | 0   | 100 |

银行实际结算到账后：

| 科目         | 借方  | 贷方  |
| ---------- | --- | --- |
| 客户资金托管银行存款 | 100 | 0   |
| PSP 应收款    | 0   | 100 |

如果渠道手续费为 1 USD，应按照合同约定和真实结算金额核算，不应直接把客户入账金额、银行到账金额和渠道手续费混为一个数。

如果 ACH 资金尚存在退回风险，可以根据产品和风险政策决定是否允许用户使用资金，并保留相应的渠道风险敞口和负债管理机制。

#### **未识别入金**

例如银行收到 100 USD，但无法识别对应用户：

```
银行流水到账
     |
     v
Unallocated Fund
     |
     v
自动匹配收款参考号
     |
     +---- 匹配成功 ---> 关联 Payment Order
     |
     +---- 匹配失败 ---> 人工审核
```

禁止将无法识别的入金直接分配给某个用户账户。

### **6.2 数字资产充值流程**

数字资产充值的主要区别是链上事件识别和确认策略。

```
Blockchain Listener
        |
        v
Detect Transaction / Event
        |
        v
Resolve Deposit Address
        |
        v
Create Deposit Order
        |
        v
Check Chain Confirmation
        |
        v
Address / Transaction Screening
        |
        v
Risk Approved
        |
        v
Funds Credit
        |
        v
Ledger Posting
        |
        v
Deposit Completed
```

关键处理：

- 交易唯一键应包含 `chain_id + tx_hash + event_index`。
- EVM Token 转账需要区分同一交易中的不同 Log。
- Solana 需要区分交易内的相关指令和资产变化。
- BTC 需要处理 UTXO、交易输出和确认数。
- TRON 需要识别 TRC20 事件及相关资产精度。
- 需要考虑链重组、交易替换、失败交易和充值金额不足。
- 链上交易已确认不代表合规审核已完成。
- 对于需要归集的资产，用户入账与归集钱包操作应是两个独立业务过程。

确认策略应该按链、资产、金额、风险等级动态配置，而不是固定设置一个全平台统一确认数。

### **6.3 法币出金流程**

以用户提现 100 USD 为例。

BankLedgerFundsRiskPayment CoreUserBankLedgerFundsRiskPayment CoreUser#chatgpt-mermaid-\_r_2l8\_{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;fill:rgb(13, 13, 13);}@keyframes edge-animation-frame{from{stroke-dashoffset:0;}}@keyframes dash{to{stroke-dashoffset:0;}}#chatgpt-mermaid-\_r_2l8\_ .edge-animation-slow{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 50s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2l8\_ .edge-animation-fast{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 20s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_2l8\_ .error-icon{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2l8\_ .error-text{fill:rgb(13, 13, 13);stroke:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_2l8\_ .edge-thickness-normal{stroke-width:1px;}#chatgpt-mermaid-\_r_2l8\_ .edge-thickness-thick{stroke-width:3.5px;}#chatgpt-mermaid-\_r_2l8\_ .edge-pattern-solid{stroke-dasharray:0;}#chatgpt-mermaid-\_r_2l8\_ .edge-thickness-invisible{stroke-width:0;fill:none;}#chatgpt-mermaid-\_r_2l8\_ .edge-pattern-dashed{stroke-dasharray:3;}#chatgpt-mermaid-\_r_2l8\_ .edge-pattern-dotted{stroke-dasharray:2;}#chatgpt-mermaid-\_r_2l8\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2l8\_ .marker.cross{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2l8\_ svg{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;}#chatgpt-mermaid-\_r_2l8\_ p{margin:0;}#chatgpt-mermaid-\_r_2l8\_ .actor{stroke:rgb(83, 154, 248);fill:rgb(222, 234, 251);stroke-width:1;}#chatgpt-mermaid-\_r_2l8\_ rect.actor.outer-path[data-look="neo"]{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ rect.note[data-look="neo"]{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ text.actor>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2l8\_ .actor-line{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_2l8\_ .innerArc{stroke-width:1.5;stroke-dasharray:none;}#chatgpt-mermaid-\_r_2l8\_ .messageLine0{stroke-width:1.5;stroke-dasharray:none;stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2l8\_ .messageLine1{stroke-width:1.5;stroke-dasharray:2,2;stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2l8\_ [id$="-arrowhead"] path{fill:rgb(97, 97, 97);stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2l8\_ .sequenceNumber{fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_2l8\_ [id$="-sequencenumber"]{fill:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2l8\_ [id$="-crosshead"] path{fill:rgb(97, 97, 97);stroke:rgb(97, 97, 97);}#chatgpt-mermaid-\_r_2l8\_ .messageText{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2l8\_ .labelBox{stroke:rgba(0, 0, 0, 0.1);fill:rgb(252, 252, 252);filter:none;}#chatgpt-mermaid-\_r_2l8\_ .labelText,#chatgpt-mermaid-\_r_2l8\_ .labelText>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2l8\_ .loopText,#chatgpt-mermaid-\_r_2l8\_ .loopText>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2l8\_ .sectionTitle,#chatgpt-mermaid-\_r_2l8\_ .sectionTitle>tspan{fill:rgb(13, 13, 13);stroke:none;}#chatgpt-mermaid-\_r_2l8\_ .loopLine{stroke-width:2px;stroke-dasharray:2,2;stroke:rgba(0, 0, 0, 0.1);fill:rgba(0, 0, 0, 0.1);}#chatgpt-mermaid-\_r_2l8\_ .note{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_2l8\_ .noteText,#chatgpt-mermaid-\_r_2l8\_ .noteText>tspan{fill:rgb(13, 13, 13);stroke:none;font-weight:normal;}#chatgpt-mermaid-\_r_2l8\_ .activation0{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2l8\_ .activation1{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2l8\_ .activation2{fill:rgb(243, 243, 243);stroke:hsl(0, 0%, 85.2941176471%);}#chatgpt-mermaid-\_r_2l8\_ .actorPopupMenu{position:absolute;}#chatgpt-mermaid-\_r_2l8\_ .actorPopupMenuPanel{position:absolute;fill:rgb(222, 234, 251);box-shadow:0px 8px 16px 0px rgba(0,0,0,0.2);filter:drop-shadow(3px 5px 2px rgb(0 0 0 / 0.4));}#chatgpt-mermaid-\_r_2l8\_ .actor-man circle,#chatgpt-mermaid-\_r_2l8\_ line{fill:rgb(222, 234, 251);stroke-width:2px;}#chatgpt-mermaid-\_r_2l8\_ g rect.rect{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2l8\_ .node .neo-node{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node rect,#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].cluster rect,#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node polygon{stroke:url(#chatgpt-mermaid-\_r_2l8\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].swimlane.cluster rect{filter:none;}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node path{stroke:url(#chatgpt-mermaid-\_r_2l8\_-gradient);stroke-width:1px;}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node .outer-path{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node .neo-line path{stroke:rgb(83, 154, 248);filter:none;}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node circle{stroke:url(#chatgpt-mermaid-\_r_2l8\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].node circle .state-start{fill:#000000;}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].icon-shape .icon{fill:url(#chatgpt-mermaid-\_r_2l8\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ [data-look="neo"].icon-shape .icon-neo path{stroke:url(#chatgpt-mermaid-\_r_2l8\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_2l8\_ :root{--mermaid-font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";}Create WithdrawalValidate and Create OrderRisk ReviewApprovedHOLD 100 USDAvailable Liability to Frozen LiabilityCommitHold SuccessSubmit PayoutAcceptedPayout ResultQuery if RequiredConfirmed SuccessCOMMIT HoldConsume Frozen LiabilityCommitFunds CompletedWithdrawal Success

冻结阶段：

```
用户可用余额：100 USD
用户冻结余额：0 USD

HOLD 100 USD

用户可用余额：0 USD
用户冻结余额：100 USD
```

账务重分类：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| 客户资金负债—可用 | 100 | 0   |
| 客户资金负债—冻结 | 0   | 100 |

银行确认支付成功后：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| 客户资金负债—冻结 | 100 | 0   |
| 银行存款      | 0   | 100 |

如果渠道明确拒绝且确认没有执行，则释放冻结：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| 客户资金负债—冻结 | 100 | 0   |
| 客户资金负债—可用 | 0   | 100 |

如果银行请求超时、结果未知，则保持冻结，查询渠道状态，不允许直接释放。

### **6.4 数字资产提现流程**

与法币提现类似，但外部执行对象变成 Custody/Signer：

```
Withdrawal Order
      |
      v
Risk / Address Screening
      |
      v
Funds HOLD
      |
      v
Withdrawal Approval
      |
      v
Custody Transaction Build
      |
      v
MPC / HSM Signing
      |
      v
Broadcast Transaction
      |
      v
Chain Confirmation
      |
      v
Funds COMMIT
      |
      v
Ledger Posting
```

需要特别区分：

- 签名成功。
- 广播成功。
- 节点返回交易 Hash。
- 链上交易被打包。
- 达到最终确认策略。

如果广播请求超时，必须通过交易构建记录、签名记录、Nonce 或 UTXO 状态以及链上查询确认是否已广播，不能直接重新构建另一笔转账。

## **7. 资金操作与 Ledger 记账契约**

Payment Core 不能直接修改 `account_balance` 或 `ledger_account_balance`。

它应该调用 Funds 提供的标准接口：

```
public interface FundsService {

    FundsResult hold(HoldCommand command);

    FundsResult release(ReleaseCommand command);

    FundsResult commit(CommitCommand command);

    FundsResult credit(CreditCommand command);

    FundsResult debit(DebitCommand command);
}
```

### **7.1 支付阶段与资金动作映射**

| 支付场景   | 业务事件                     | Funds 动作        | Ledger 动作       |
| ------ | ------------------------ | --------------- | --------------- |
| 法币提现   | WITHDRAWAL_CREATED       | HOLD            | 可用负债转冻结负债       |
| 法币提现成功 | WITHDRAWAL_SETTLED       | COMMIT          | 冻结负债减少，银行资产减少   |
| 法币提现失败 | WITHDRAWAL_FAILED        | RELEASE         | 冻结负债转回可用负债      |
| 法币入金   | DEPOSIT_CONFIRMED        | CREDIT          | 客户负债增加          |
| 数字资产入金 | CRYPTO_DEPOSIT_CONFIRMED | CREDIT          | 数字资产托管资产及客户负债增加 |
| 内部转账   | INTERNAL_TRANSFER        | TRANSFER        | 转出和转入分录         |
| 退款     | REFUND_SETTLED           | CREDIT 或按业务归属处理 | 新的退款账务事件        |

这里的关键是：每次资金操作对应一个明确的业务事件，而不是仅用 `payment_no` 作为整个订单的唯一记账键。

### **7.2 Ledger 事件级幂等键**

建议记账业务键使用：

```
legal_entity
+ business_type
+ business_no
+ business_event_type
+ event_sequence
```

例如：

```
LE_US
PAYMENT
P202612100001
WITHDRAWAL_HOLD
1
```

后续同一订单可以继续发生：

```
WITHDRAWAL_SETTLED
WITHDRAWAL_FEE_POSTED
WITHDRAWAL_RETURNED
```

这样就不会因为一个 Payment Order 有多个合法资金阶段，而被 `(business_type, business_no)` 唯一约束错误阻止。

### **7.3 同库事务的边界**

第一阶段应确保以下数据在同一 MySQL 事务中完成：

```
BEGIN

1. 锁定 Payment Order
2. 校验状态和业务事件幂等键
3. 执行 Funds 操作
4. 更新 Account Balance
5. 更新 Hold / Funds Operation
6. 创建 Ledger Transaction
7. 写入 Ledger Entry
8. 更新 Ledger Balance
9. 写入 Payment Outbox
10. 更新 Payment Order / Ledger Status

COMMIT
```

这里需要区分两种情况：

- **内部资金事务**：Account/Funds 与 Ledger 同库同事务，可以保证原子提交。
- **外部渠道调用**：银行、PSP 和区块链不参与 MySQL 事务，必须通过持久化状态机、Outbox、查询和补偿实现最终一致性。

因此，不能把“支付成功”理解成“调用渠道接口成功”。只有外部支付事实和内部账务事实都满足业务完成条件，才能向用户返回最终成功。

## **8. 回调处理与幂等设计**

支付系统最大的风险之一，是外部渠道的通知重复、乱序、延迟以及通知丢失。

### **8.1 回调处理流程**

```
Channel Callback
       |
       v
Receive Raw Request
       |
       v
Verify Signature / Timestamp
       |
       v
Persist Channel Event
       |
       v
Deduplicate Event
       |
       v
Publish Internal Event
       |
       v
Load Payment Attempt
       |
       v
Validate Current State
       |
       v
Query Channel if Necessary
       |
       v
Execute State Transition
       |
       v
Funds / Ledger Operation
       |
       v
Update Payment Order
```

需要注意：

1. 先验签，再处理业务。
2. 先持久化事件，再异步处理。
3. 回调接口尽量快速返回渠道要求的 ACK。
4. 同一个渠道事件不能重复执行资金操作。
5. 乱序事件不能直接覆盖最新状态。
6. 金额、币种、渠道交易号必须与原 Attempt 匹配。
7. 如果回调状态与当前状态冲突，应主动查询渠道。
8. 渠道回调成功不代表资金操作一定成功，内部资金处理失败时必须恢复。

### **8.2 重复回调**

例如：

```
Channel Event E001
        |
        v
Payment Order P001
        |
        v
Funds CREDIT 100 USD
        |
        v
Ledger Posting Success
```

如果渠道再次发送 E001：

- `uk_channel_event` 唯一键阻止重复事件。
- 如果事件已经存在，返回已接收或已处理的 ACK。
- 不再执行第二次 Funds CREDIT。
- 即使事件 ID 不可靠，Funds 和 Ledger 仍必须以业务事件幂等键兜底。

**回调幂等和资金操作幂等必须是两层独立保护。**

### **8.3 回调乱序**

例如：

```
10:00:00  PROCESSING
10:00:05  SUCCEEDED
10:00:03  PROCESSING
```

如果最后收到的 PROCESSING 事件直接覆盖 SUCCEEDED，就会造成状态回退。

建议：

- 保存全部原始渠道事件。
- 渠道状态转换由统一状态机控制。
- 已确认终态不允许被普通中间态覆盖。
- 如果渠道支持事件序号，按序号判断新旧。
- 如果渠道不支持事件序号，发生冲突时调用 Query 接口确认。
- 对 ACH Return、Card Chargeback 等真正发生在成功之后的反向事件，创建新的业务事件，而不是把历史成功记录删除或简单回滚。

## **9. 退款系统设计**

退款必须作为独立业务订单，而不是直接修改原支付订单。

### **9.1 退款生命周期**

```
REFUND_CREATED
      |
      v
RISK_PENDING
      |
      v
REFUND_PROCESSING
      |
      +----> REFUND_UNKNOWN
      |
      +----> REFUND_FAILED
      |
      v
REFUND_SUCCEEDED
```

退款状态建议：

| 状态            | 含义     |
| ------------- | ------ |
| CREATED       | 已创建    |
| RISK_PENDING  | 等待风控   |
| PROCESSING    | 渠道处理中  |
| UNKNOWN       | 退款结果未知 |
| SUCCEEDED     | 退款成功   |
| FAILED        | 退款明确失败 |
| CANCELLED     | 退款已取消  |
| MANUAL_REVIEW | 需要人工处理 |

### **9.2 部分退款与多次退款**

假设原始支付订单：

```
Payment Amount = 100 USD
```

第一次退款：

```
Refund Amount = 30 USD
```

第二次退款：

```
Refund Amount = 20 USD
```

第三次退款最多只能是：

```
Refund Amount = 50 USD
```

核心约束：

\\[ \sum RefundAmount \leq RefundableAmount \\]

需要使用数据库事务和原支付订单行锁，防止并发退款超额。

示例：

```
SELECT *
FROM payment_order
WHERE payment_no = ?
FOR UPDATE;
```

校验：

```
payment.status = SUCCEEDED

payment.refunded_amount
+ new_refund_amount
<= payment.payment_amount
```

同时要考虑：

- 渠道是否支持部分退款。
- 渠道是否限制退款次数。
- 原支付是否已经发生退回或拒付。
- 是否允许超出原始交易金额退款。
- 退款手续费由谁承担。
- 是否需要从商户余额或平台准备金扣除退款金额。

### **9.3 退款账务**

退款不是修改原始入金分录，而是创建新的 Ledger Transaction。

例如，商户原本收到 100 USD，平台向用户退款 30 USD：

| 科目         | 借方 | 贷方 |
| ---------- | -- | -- |
| 商户资金负债     | 30 | 0  |
| 银行存款/退款应付款 | 0  | 30 |

具体科目应根据实际退款主体、渠道资金路径和结算关系确定。

如果商户余额不足，应采用明确的业务政策，例如退款前冻结商户保证金、使用平台准备金或拒绝自动退款进入人工处理；不能让账户余额无条件变负。

### **9.4 退款与原支付订单的关系**

原支付订单建议保留：

```
payment_amount
refunded_amount
refundable_amount
```

其中：

```
refundable_amount =
payment_amount - refunded_amount
```

实际实现时，还需要考虑原交易发生部分退回、拒付、费用扣除、退款处理中金额等情况。建议额外维护退款预占金额，避免两笔并发退款同时占用同一可退额度。

## **10. Clearing 与 Settlement 设计**

这两个概念在国际支付平台中非常重要，需要严格区分。

### **10.1 Clearing：清算**

Clearing 解决的是：

**平台和银行、PSP、商户、做市商之间，应该收多少钱、付多少钱。**

例如：

用户通过 PSP 完成 100 USD 入金，PSP 收取 2 USD 手续费：

```
用户支付：100 USD
PSP 手续费：2 USD
平台应收：98 USD
```

平台需要根据合同和渠道账单确认应收金额。

### **10.2 Settlement：结算**

Settlement 解决的是：

**实际资金是否已经从一方账户转移到另一方账户。**

例如：

```
Clearing:
  Platform Receivable = 98 USD

Settlement:
  Bank Account Received = 98 USD
```

如果银行实际只到账 97 USD，就产生 1 USD 差异，需要进入对账和差异处理流程。

### **10.3 Clearing / Settlement 模块职责**

| 模块             | 主要职责              |
| -------------- | ----------------- |
| Clearing       | 计算应收、应付、渠道费用和净额   |
| Settlement     | 跟踪实际付款、银行入账和交割状态  |
| Reconciliation | 对比订单、渠道账单、银行流水和账务 |
| Treasury       | 管理平台整体现金和数字资产头寸   |

Payment Core 负责支付业务事实，Clearing/Settlement 负责资金结算事实，两者通过支付订单、渠道交易号和结算批次关联。

## **11. 对账与差异处理**

支付系统不能只依赖回调判断交易结果。

建议建立以下对账体系：

| 对账类型                  | 核对对象             | 主要发现的问题        |
| --------------------- | ---------------- | -------------- |
| Payment-Ledger        | 支付订单与账务          | 业务成功未记账、重复记账   |
| Payment-Funds         | 支付订单与资金操作        | 冻结未释放、扣款失败     |
| Attempt-Channel       | 渠道 Attempt 与渠道交易 | 请求成功但平台未知      |
| Channel-Bank          | 渠道账单与银行流水        | 渠道应收未到账、手续费差异  |
| Deposit-Blockchain    | 充值订单与链上事件        | 漏监听、重复识别、金额不一致 |
| Withdrawal-Blockchain | 提现订单与链上交易        | 已广播未确认、链上失败    |
| Refund-Channel        | 退款订单与渠道退款        | 退款成功未入账        |
| Settlement-Ledger     | 结算批次与账务          | 应收应付与实际交割不一致   |

### **11.1 对账差异分类**

```
MISSING_PAYMENT
MISSING_LEDGER
DUPLICATE_LEDGER
AMOUNT_MISMATCH
CURRENCY_MISMATCH
CHANNEL_STATUS_MISMATCH
BANK_SETTLEMENT_MISSING
BLOCKCHAIN_TRANSACTION_MISSING
REFUND_MISMATCH
FUNDS_HOLD_STUCK
```

### **11.2 差异处理策略**

| 差异                     | 推荐处理                       |
| ---------------------- | -------------------------- |
| 支付成功但没有 Ledger         | 查询外部事实，确认后补记               |
| Ledger 有记录但支付订单失败      | 核查状态冲突，不能直接删除分录            |
| 渠道成功但平台 UNKNOWN        | 查询渠道，确认后恢复状态               |
| 银行到账但没有 Payment Order  | 进入 Unallocated Funds       |
| Payment Order 成功但银行未结算 | 核对渠道账单、结算周期和银行流水           |
| 冻结超时                   | 查询外部状态后决定 COMMIT 或 RELEASE |
| 重复退款                   | 根据原订单和渠道记录识别，阻止再次执行        |

### **11.3 自动恢复边界**

可以自动处理的情况：

- 已确认成功但状态未更新。
- 已确认失败且没有外部执行，允许释放冻结。
- Outbox 发布失败。
- 重复渠道事件。
- 已确认入账但内部业务事件未消费。

必须进入人工审核的情况：

- 银行与渠道金额不一致。
- 交易状态长期无法确认。
- 涉及合规冻结或制裁筛查。
- 发生重复出金或疑似资金损失。
- 账务与实际资产出现无法自动解释的差异。

原则：**自动恢复只能依据已经确认的外部事实，不能根据超时、猜测或单方业务状态直接补记资金。**

## **12. Outbox 与异步事件设计**

Payment Core 需要发布支付事件给通知、商户系统、风控、清算和数据平台。

建议采用 Transactional Outbox。

例如：

```
Payment Order Update
        |
        v
MySQL Transaction
        |
        +---- Update Payment Order
        |
        +---- Funds / Ledger Operation
        |
        +---- Insert Payment Outbox
        |
        v
Commit
        |
        v
Outbox Publisher
        |
        v
Kafka
        |
        +---- Notification
        +---- Merchant Webhook
        +---- Clearing
        +---- Data Platform
```

Outbox 事件示例：

```
{
  "eventId": "EVT202612100001",
  "eventType": "PAYMENT_SUCCEEDED",
  "paymentNo": "PAY202612100001",
  "businessEventType": "WITHDRAWAL_SETTLED",
  "assetId": "USD",
  "amount": "100.00",
  "occurredAt": "2026-12-10T10:00:00Z"
}
```

消费者必须按 `eventId` 或业务事件幂等键去重。

还要注意：

- Outbox 发布成功不代表消费者成功。
- Kafka 消费失败应支持重试和死信处理。
- 商户 Webhook 需要独立重试、签名、送达记录。
- Webhook 超时不能导致 Payment Order 回滚。
- 关键资金状态不能仅依赖 Kafka 消息作为唯一事实。

## **13. Payment Core API 设计**

建议先定义核心 API。

### **13.1 创建支付订单**

```
POST /api/v1/payments
```

请求：

```
{
  "idempotencyKey": "CLIENT-ORDER-10001",
  "direction": "OUTBOUND",
  "paymentType": "FIAT_WITHDRAWAL",
  "assetId": "USD",
  "amount": "100.00",
  "sourceAccountId": 100001,
  "destination": {
    "type": "BANK_ACCOUNT",
    "token": "BANK_TOKEN_001"
  }
}
```

响应：

```
{
  "paymentNo": "PAY202612100001",
  "status": "RISK_PENDING",
  "amount": "100.00",
  "currency": "USD"
}
```

### **13.2 查询支付订单**

```
GET /api/v1/payments/{paymentNo}
```

### **13.3 取消支付订单**

```
POST /api/v1/payments/{paymentNo}/cancel
```

只有在渠道尚未执行或已明确取消的情况下，才能完成取消并释放资金。

### **13.4 创建退款**

```
POST /api/v1/payments/{paymentNo}/refunds
```

请求：

```
{
  "idempotencyKey": "REFUND-ORDER-001",
  "amount": "30.00",
  "reason": "CUSTOMER_REQUEST"
}
```

### **13.5 查询退款**

```
GET /api/v1/refunds/{refundNo}
```

### **13.6 商户回调**

平台向商户发送：

```
{
  "eventId": "EVT202612100001",
  "eventType": "PAYMENT_SUCCEEDED",
  "paymentNo": "PAY202612100001",
  "amount": "100.00",
  "currency": "USD",
  "occurredAt": "2026-12-10T10:00:00Z"
}
```

商户回调需要：

- 签名验证。
- 时间戳及重放保护。
- 事件 ID 去重。
- 失败重试。
- 送达状态记录。
- 支持商户主动查询订单。

不要将敏感银行账户信息、个人身份信息、完整链上密钥信息放进普通 Webhook 载荷。

## **14. 异常恢复与定时任务**

支付系统需要专门的 Recovery Worker，而不是依赖人工查看数据库。

| 任务                        | 执行周期参考  | 处理内容          |
| ------------------------- | ------- | ------------- |
| Payment Unknown Recovery  | 1～5 分钟  | 查询 UNKNOWN 订单 |
| Payment Timeout Recovery  | 1～5 分钟  | 恢复超时 Attempt  |
| Callback Event Recovery   | 1 分钟    | 重试未处理事件       |
| Funds Hold Recovery       | 5 分钟    | 检查长期冻结        |
| Outbox Recovery           | 1 分钟    | 重新发布未成功事件     |
| Refund Recovery           | 5 分钟    | 查询未知退款        |
| Channel Reconciliation    | 按渠道周期   | 对账渠道流水        |
| Bank Statement Import     | 按银行周期   | 导入银行流水        |
| Unallocated Fund Matching | 5～30 分钟 | 匹配未识别资金       |
| Payment Ledger Check      | 每日或实时增量 | 检查支付与账务一致性    |

所有恢复任务应：

- 支持多实例并发运行。
- 支持租约、任务分片或行级抢占。
- 有最大重试次数和退避策略。
- 保留每次执行记录。
- 失败后能够人工接管。
- 不允许重复执行不可逆资金动作。

对于长期 UNKNOWN 的订单，应设置不同等级的告警和人工处理 SLA。

## **15. 安全与合规设计**

Payment Core 涉及大量个人资金和敏感支付信息，必须从系统层面控制风险。

### **15.1 支付安全**

- API 幂等。
- 请求签名与认证。
- 限流与防重放。
- 渠道回调验签。
- 敏感数据加密和脱敏。
- 资金操作权限控制。
- 商户和用户维度的交易限额。
- 关键操作审计。
- 支付订单与渠道交易号关联。
- 管理后台双人复核和职责分离。

### **15.2 风控合规**

支付流程应经过统一 Risk/Compliance 服务：

```
KYC / KYB
    |
    v
AML Screening
    |
    v
Sanctions Screening
    |
    v
Transaction Monitoring
    |
    v
Jurisdiction Policy
    |
    v
Payment Approval
```

数字资产场景还需要：

- 钱包地址风险筛查。
- 交易来源和去向分析。
- 适用时的 Travel Rule。
- 地址白名单。
- 提现冷却期。
- 大额提现审批。
- 异常链上行为监测。

合规规则应根据法律实体、用户所在地、支付渠道和资产类型分别配置，不能用一个全局开关控制全部地区。

## **16. 高可用与性能设计**

### **16.1 核心链路隔离**

建议将系统划分为：

| 服务                    | 主要特征     |
| --------------------- | -------- |
| Payment API           | 低延迟、面向用户 |
| Payment State Machine | 可靠状态迁移   |
| Channel Adapter       | 外部 IO 密集 |
| Callback Service      | 高并发、快速接收 |
| Recovery Worker       | 后台任务     |
| Reconciliation Worker | 批处理和数据核对 |
| Merchant Notification | 外部通知及重试  |

避免渠道响应慢导致支付 API 线程池被大量占用。

### **16.2 可用性设计**

- Payment API 多实例部署。
- MySQL 高可用和可靠主从切换。
- Kafka 多副本。
- Redis 只用于缓存、限流等辅助功能，不作为支付或账务的权威数据源。
- Channel Adapter 独立线程池和超时控制。
- 回调服务独立部署，避免与普通 API 相互影响。
- Recovery Worker 支持分片及任务抢占。
- 外部渠道按渠道级别隔离故障。

### **16.3 指标建议**

| 指标                        | 监控内容    |
| ------------------------- | ------- |
| Payment Success Rate      | 支付成功率   |
| Channel Success Rate      | 各渠道成功率  |
| Payment Latency           | 支付处理耗时  |
| Channel Latency           | 渠道响应时间  |
| Unknown Payment Count     | 未知状态订单数 |
| Stuck Hold Amount         | 长期冻结金额  |
| Duplicate Callback Count  | 重复回调数量  |
| Ledger Posting Failure    | 账务提交失败数 |
| Refund Pending Amount     | 待退款金额   |
| Reconciliation Difference | 对账差异金额  |

需要重点监控的不是单纯订单成功率，而是：

**支付成功但账务未成功、资金冻结长期未释放、渠道实际执行成功但平台状态未知。**

## **17. 测试设计**

支付系统的测试必须包含正常流程、并发、异常注入和恢复验证。

### **17.1 功能测试**

| 场景       | 预期结果        |
| -------- | ----------- |
| 法币入金成功   | 用户余额增加，账务平衡 |
| 法币入金失败   | 不增加可用余额     |
| 数字资产充值成功 | 识别链上交易并入账   |
| 法币提现成功   | 冻结资金被消耗     |
| 法币提现失败   | 冻结资金释放      |
| 数字资产提现成功 | 链上确认后完成扣款   |
| 部分退款     | 原订单退款累计金额正确 |
| 重复退款请求   | 不产生重复退款     |
| 渠道重复回调   | 只执行一次资金操作   |

### **17.2 并发测试**

例如，用户可用余额为 1,000 USD，同时发起 100 笔 20 USD 提现：

```
Initial Available Balance = 1,000 USD

100 concurrent withdrawal requests
Each request = 20 USD

Expected:
  At most 50 requests can HOLD successfully.

Final:
  Available Balance = 0 USD
  Frozen Balance = 1,000 USD
```

必须验证：

- 不出现负余额。
- 不出现超额冻结。
- 不出现重复 Ledger Transaction。
- Funds 与 Ledger 余额一致。

### **17.3 故障注入测试**

| 故障            | 验证目标          |
| ------------- | ------------- |
| 渠道请求超时但实际成功   | UNKNOWN 状态能恢复 |
| 回调重复 10 次     | 资金只入账一次       |
| 回调乱序          | 状态不会错误回退      |
| Ledger 事务提交失败 | Funds 不会单独成功  |
| MySQL 提交后服务崩溃 | Outbox 可以恢复   |
| Kafka 重复消费    | 下游业务幂等        |
| 渠道成功但回调丢失     | 定时查询能恢复       |
| 银行流水晚到        | 对账能发现并匹配      |
| 退款渠道超时        | 不产生重复退款       |
| 主库故障切换        | 已确认资金事务不丢失    |

## **18. 实施计划与交付边界**

建议分三个阶段落地。

### **P0：基础支付能力**

- Payment Order。
- Payment Attempt。
- Payment State Machine。
- Channel Adapter。
- 幂等和回调处理。
- Funds/Ledger 资金操作契约。
- 法币入金、出金。
- 基础渠道对账。
- UNKNOWN 状态恢复。

### **P1：完整支付能力**

- 多渠道路由。
- 路由熔断。
- 退款和部分退款。
- 数字资产充值、提现。
- Unallocated Funds。
- 银行流水导入。
- 渠道 Clearing/Settlement。
- 自动对账与差异处理。

### **P2：国际化与规模化**

- 多法律实体。
- 多国家支付渠道。
- B2B 商户批量支付。
- 多币种资金头寸管理。
- 高级路由策略。
- 商户 Webhook 平台。
- 复杂退款、退回和争议处理。
- 更完善的监管报表和审计能力。

### **本阶段设计的最终边界**

**Payment Core 管理支付业务事实**

订单、尝试、渠道、回调、退款、路由和恢复。

**Account/Funds 管理用户资金控制**

可用余额、冻结余额、扣款、入账和转账。

**Ledger 管理权威账务事实**

复式分录、科目余额、冲正和账务审计。

**Clearing/Settlement 管理外部资金交割**

应收应付、银行到账、渠道结算和资金交割。

**Reconciliation 管理差异发现与核对**

业务、账务、渠道、银行和链上事实的交叉核对。

**本阶段最重要的架构结论：**

1. Payment Order 和 Payment Attempt 必须分离，避免把业务订单和渠道执行混为一体。
2. UNKNOWN 是必须支持的正式状态，支付超时不能直接当作失败。
3. 渠道调用与内部资金事务不能放在同一个数据库事务中，必须通过持久化状态机恢复。
4. 渠道回调必须验签、持久化、去重和状态校验。
5. 一笔支付可以有多个账务事件，Ledger 幂等键必须细化到事件级。
6. 退款必须建立独立订单和独立账务记录。
7. 支付成功、渠道结算成功、银行实际到账是不同的业务事实。

## **下一阶段：Card Issuing 详细设计**

按照最初确定的设计顺序，下一份应进入 **第四份 Card Issuing 发卡系统详细设计文档**。

重点会围绕：

- Card Product、Card Account、Card 生命周期。
- 卡组织和 Processor 接入。
- 实时授权与余额冻结。
- 授权撤销、超时、增量授权。
- Clearing、Capture 和最终清算。
- 退款、Reversal、Chargeback。
- MCC、限额、3DS 和实时风控。
- Card Issuing 与 Account/Funds/Ledger 的资金一致性。

其中最关键的设计问题是：**如何在低延迟授权链路中，保证余额检查、资金冻结和授权响应具有原子性，同时正确处理授权金额与最终清算金额不一致。**