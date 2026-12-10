# **Card Issuing 详细设计文档 V1.0**

本阶段设计第四个核心模块：**Card Issuing（发卡系统）**。

本设计沿用已经确认的资金架构基线：

1. **Account、Funds、Ledger 第一阶段同库、同 MySQL 事务边界**，核心资金变更原子提交。
2. **冻结采用独立冻结负债明细科目**，通过可用负债与冻结负债之间的重分类分录实现。
3. **Ledger Entry 是不可变账务事实**，余额快照必须能够从分录重建。

本设计最重要的原则是：**卡授权是资金预留，不是最终扣款；清算是最终资金义务确认，不能简单地把授权金额当作最终消费金额。**

发卡系统必须同时管理卡片生命周期、授权生命周期和资金生命周期。三者相互关联，但不能合并成一个状态机。

# Card Issuing 详细设计文档 V1.0

## 1. 设计目标与系统边界

### 1.1 建设目标

Card Issuing 负责平台发卡业务的完整生命周期，主要包括：

- 卡产品管理：虚拟卡、实体卡、预付卡、借记卡等。
- 卡账户管理：卡片与用户资金账户之间的关联。
- 卡片生命周期：申请、制卡、激活、冻结、解冻、挂失、注销。
- 卡组织与 Processor 接入：处理授权、撤销、清算、退款和争议事件。
- 实时授权：余额检查、风控检查、资金冻结、授权响应。
- 授权生命周期：预授权、增量授权、部分撤销、授权完成、授权过期。
- 清算处理：Capture、Clearing、Settlement。
- 退款与拒付：Refund、Reversal、Chargeback、Dispute。
- 卡交易风控：MCC、交易限额、地域、3DS、设备及实时风险评分。
- 对账：授权与清算、Processor 与 Ledger、卡组织结算与银行资金的多层核对。

### 1.2 系统架构

Card Issuing 不单独建设一套余额系统，而是复用 Account、Funds 和 Ledger。

```
                  Card Network
                 Visa / Mastercard
                        |
                        |
                 Issuing Processor
                        |
              +---------+---------+
              |                   |
       Authorization API     Clearing Webhook
              |                   |
              +---------+---------+
                        |
                 Card Issuing
                        |
        +---------------+----------------+
        |               |                |
   Card Management  Authorization    Clearing
        |               |                |
        |               |                |
        +---------------+----------------+
                        |
                 Risk & Compliance
                        |
              +---------+----------+
              |                    |
           Account                Funds
              |                    |
              +---------+----------+
                        |
                      Ledger
                        |
                 Reconciliation
                        |
              Treasury / Settlement
```

### 1.3 模块职责

| 模块                  | 主要职责                 |
| ------------------- | -------------------- |
| Card Product        | 卡产品、费率、币种、国家、卡类型     |
| Card Management     | 卡片申请、激活、冻结、注销        |
| Card Account        | 卡账户、消费账户关联、卡片限额      |
| Authorization       | 实时授权、授权响应、资金冻结       |
| Clearing            | 清算文件、Capture、最终扣款    |
| Reversal            | 授权撤销、冲正、释放冻结         |
| Refund              | 退款订单和退款入账            |
| Chargeback          | 拒付、争议、证据和资金调整        |
| Card Risk           | MCC、国家、交易限额、3DS、实时风控 |
| Processor Adapter   | 不同 Processor 的协议适配   |
| Card Reconciliation | 授权、清算、账务和结算对账        |

### 1.4 不属于本模块的职责

- 用户身份和 KYC：由 Identity & Compliance 负责。
- 资金余额权威管理：由 Account & Funds 负责。
- 复式记账：由 Ledger 负责。
- 银行资金头寸：由 Treasury 负责。
- 卡组织与 Processor 的实际资金结算：由 Clearing / Settlement / Treasury 协同完成。

Card Issuing 可以维护卡消费余额的业务视图，但不能绕过 Account & Funds 直接修改余额。

---

## 2. 卡产品与卡账户模型

### 2.1 Card Product

Card Product 定义发卡产品的属性和规则。

例如：

- USD Virtual Card
- EUR Physical Card
- USD Corporate Card
- USD Prepaid Card

主要配置：

| 字段                    | 说明                 |
| --------------------- | ------------------ |
| product_id            | 产品 ID              |
| product_code          | 产品编码               |
| card_type             | VIRTUAL / PHYSICAL |
| funding_type          | PREPAID / DEBIT    |
| currency              | 卡片结算或消费账户币种        |
| supported_countries   | 支持发行的国家            |
| supported_mcc         | MCC 白名单            |
| blocked_mcc           | MCC 黑名单            |
| daily_limit           | 日消费限额              |
| monthly_limit         | 月消费限额              |
| single_limit          | 单笔消费限额             |
| atm_enabled           | 是否允许 ATM           |
| online_enabled        | 是否允许线上交易           |
| international_enabled | 是否允许跨境交易           |
| status                | 产品状态               |

需要注意：

**Card Product 的消费币种不一定等于商户交易币种，也不一定等于卡组织最终清算币种。**

例如，用户持有 USD 余额，商户使用 EUR 收款，Processor 可能按照卡组织规则将 EUR 转换为 USD 进行授权或清算。

因此需要明确区分：

- Transaction Currency：商户交易币种。
- Billing Currency：卡账户计价币种。
- Settlement Currency：Processor 或卡组织结算币种。

不同币种之间的汇率、手续费和舍入规则必须明确。

### 2.2 Card Account

Card Account 是卡消费账户的逻辑实体，关联 Account & Funds 中的实际资金账户。

一个用户可以有多个 Card Account：

```
User
 |
 +-- Card Account USD
 |       |
 |       +-- Virtual Card 1
 |       +-- Physical Card 1
 |
 +-- Card Account EUR
         |
         +-- Virtual Card 2
```

建议初期采用一个 Card Account 对应一个资金账户及一种结算币种。

Card Account 不保存独立的权威余额，只保存关联关系和消费控制配置。

主要字段：

| 字段                | 说明                       |
| ----------------- | ------------------------ |
| id                | 卡账户 ID                   |
| account_holder_id | 用户或企业 ID                 |
| account_id        | Account & Funds 账户 ID    |
| currency          | 账户币种                     |
| product_id        | 产品 ID                    |
| status            | ACTIVE / FROZEN / CLOSED |
| daily_limit       | 日限额                      |
| monthly_limit     | 月限额                      |
| created_at        | 创建时间                     |

### 2.3 Card

Card 表示实际发行的卡片。

主要字段：

| 字段                | 说明                 |
| ----------------- | ------------------ |
| id                | 内部卡 ID             |
| card_token        | 内部卡 Token          |
| processor_card_id | Processor 卡片 ID    |
| card_account_id   | 关联卡账户              |
| card_product_id   | 卡产品                |
| masked_pan        | 脱敏卡号               |
| card_type         | VIRTUAL / PHYSICAL |
| expiry_month      | 到期月份               |
| expiry_year       | 到期年份               |
| status            | 卡片状态               |
| activated_at      | 激活时间               |
| created_at        | 创建时间               |

完整 PAN、CVV 等敏感卡数据应由符合 PCI DSS 要求的卡数据环境或 Processor 管理，业务数据库不应明文存储 CVV。卡数据访问、加密、脱敏和审计需要单独设计。

### 2.4 卡片生命周期

```
             CREATED
                |
                v
             ISSUING
                |
                v
              ACTIVE
                |
       +--------+--------+
       |                 |
       v                 v
     FROZEN            EXPIRED
       |
       v
     ACTIVE

ACTIVE / FROZEN
       |
       v
    BLOCKED
       |
       v
    CLOSED
```

状态说明：

| 状态      | 说明                 |
| ------- | ------------------ |
| CREATED | 已创建申请              |
| ISSUING | 正在向 Processor 申请发行 |
| ACTIVE  | 正常使用               |
| FROZEN  | 临时冻结               |
| BLOCKED | 永久阻断或挂失            |
| EXPIRED | 已过期                |
| CLOSED  | 已注销                |

状态转换规则：

- CREATED → ISSUING：提交发行请求。
- ISSUING → ACTIVE：Processor 确认发行并完成激活条件。
- ACTIVE → FROZEN：用户主动冻结、风控冻结或运营冻结。
- FROZEN → ACTIVE：满足解冻条件。
- ACTIVE / FROZEN → BLOCKED：挂失、盗刷或合规要求。
- ACTIVE / BLOCKED → CLOSED：完成注销流程。

卡片冻结不等于冻结用户的全部资金。

例如用户有 1,000 USD，其中 200 USD 已经被其他卡交易授权冻结。用户冻结卡片后，不能直接将 200 USD 授权资金释放，仍然需要等待授权撤销、清算或其他明确的生命周期事件。

---

## 3. Processor 与卡组织接入

### 3.1 接入层设计

平台通常通过 Issuing Processor 接入 Visa、Mastercard 等卡组织。

建议采用统一 Adapter 层：

```
Card Issuing
      |
Processor Gateway
      |
      +-- Processor A Adapter
      |
      +-- Processor B Adapter
      |
      +-- Processor C Adapter
```

不同 Processor 的请求和响应协议可能不同，但内部使用统一领域模型。

### 3.2 统一授权接口

```
public interface CardProcessorAdapter {

    AuthorizationResponse authorize(
        AuthorizationRequest request
    );

    ReversalResponse reverse(
        ReversalRequest request
    );

    CardIssueResponse issueCard(
        CardIssueRequest request
    );

    CardStatusResponse getCardStatus(
        String processorCardId
    );

    ClearingFileResult parseClearingFile(
        InputStream input
    );

    RefundResponse refund(
        RefundRequest request
    );
}
```

实际接入时需要根据 Processor 的能力区分：

- 实时 HTTP 授权回调。
- ISO 8583 消息。
- Processor Webhook。
- 清算文件 SFTP。
- REST API。
- 批量结算文件。

不建议将不同 Processor 的原始协议直接暴露给业务服务。

### 3.3 标准化授权请求

```
public class AuthorizationRequest {

    private String processorCode;

    private String processorTransactionId;

    private String networkReferenceId;

    private String cardToken;

    private String merchantId;

    private String merchantName;

    private String mcc;

    private String merchantCountry;

    private String transactionCurrency;

    private BigDecimal transactionAmount;

    private String billingCurrency;

    private BigDecimal billingAmount;

    private String transactionType;

    private Instant transactionTime;

}
```

这里需要特别注意：

`transactionAmount` 和 `billingAmount` 不一定相等。

例如：

```
商户消费：100 EUR

卡账户币种：USD

授权汇率：1 EUR = 1.10 USD

授权金额：110 USD
```

后续清算汇率可能发生变化，最终扣款金额可能是 111 USD。

因此授权和清算都需要保留原始币种、原始金额、转换币种、转换汇率和最终入账金额。

### 3.4 标准化授权响应

```
public class AuthorizationResponse {

    private boolean approved;

    private String responseCode;

    private String authorizationCode;

    private String authorizationId;

    private BigDecimal approvedAmount;

    private String approvedCurrency;

    private String declineReason;

}
```

内部响应码建议统一：

| 响应码                | 含义           |
| ------------------ | ------------ |
| APPROVED           | 授权成功         |
| INSUFFICIENT_FUNDS | 余额不足         |
| CARD_BLOCKED       | 卡片冻结或阻断      |
| LIMIT_EXCEEDED     | 超过限额         |
| MCC_RESTRICTED     | MCC 不允许      |
| COUNTRY_RESTRICTED | 国家或地区受限      |
| RISK_DECLINED      | 风控拒绝         |
| INVALID_CARD       | 卡片无效         |
| SYSTEM_ERROR       | 系统错误         |
| PROCESSOR_ERROR    | Processor 异常 |

Processor 的原始错误码应保存，以便运营分析和问题排查。

---

## 4. 实时授权核心设计

这是整个 Card Issuing 最重要的模块。

### 4.1 授权处理流程

```
Card Network
     |
     v
Processor Authorization Request
     |
     v
Request Authentication
     |
     v
Card Lookup
     |
     v
Card Status Check
     |
     v
MCC / Country / Limit Check
     |
     v
Real-time Risk Check
     |
     v
Exchange Rate / Amount Calculation
     |
     v
Funds HOLD
     |
     v
Ledger Reclassification
     |
     v
Authorization Record
     |
     v
Commit MySQL Transaction
     |
     v
Return APPROVED
```

如果任何必要检查失败，则拒绝授权。

### 4.2 授权时为什么要冻结资金？

假设用户卡账户有 1,000 USD。

用户发起一笔 200 USD 的消费授权。

如果只查询余额并返回成功，而不立即冻结资金，那么用户可以同时发起多笔消费：

```
初始余额：1,000 USD

交易 A 查询余额：1,000 USD
交易 B 查询余额：1,000 USD
交易 C 查询余额：1,000 USD

A 授权：800 USD
B 授权：800 USD
C 授权：800 USD
```

三个请求都可能通过，最终形成 2,400 USD 的授权承诺。

所以授权必须执行原子性的：

**余额检查 + 资金冻结 + 授权记录创建。**

### 4.3 授权冻结的账务处理

假设：

```
用户可用余额：1,000 USD
授权金额：200 USD
```

Account Balance：

| 字段                | 授权前   | 授权后   |
| ----------------- | ----- | ----- |
| total_balance     | 1,000 | 1,000 |
| available_balance | 1,000 | 800   |
| frozen_balance    | 0     | 200   |

Ledger 使用独立冻结负债科目。

授权冻结分录：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| 用户可用资金负债  | 200 | 0   |
| 用户卡授权冻结负债 | 0   | 200 |

这里是负债内部重分类：

```
用户可用资金负债减少 200
用户卡授权冻结负债增加 200
```

平台总负债不变。

### 4.4 原子事务实现

建议第一阶段将以下操作放在同一个 MySQL 事务中：

1. 校验授权幂等键。
2. 查询并锁定 Card Account 对应的 Account Balance。
3. 检查卡状态和账户状态。
4. 校验可用余额。
5. 校验限额和授权金额。
6. 更新 Account Balance。
7. 创建 Funds Operation。
8. 创建 Account Hold。
9. 创建 Card Authorization。
10. 创建 Ledger Transaction。
11. 创建 Ledger Entry。
12. 更新 Ledger Balance。
13. 创建 Outbox Event。
14. 提交事务。

核心资金更新伪代码：

```
@Transactional
public AuthorizationResult authorize(
        AuthorizationRequest request) {

    // 1. 幂等检查
    Authorization existing =
        authorizationRepository.findByUniqueKey(
            request.getProcessorCode(),
            request.getProcessorTransactionId()
        );

    if (existing != null) {
        return existing.toResult();
    }

    // 2. 查询卡片
    Card card = cardRepository.findByToken(
        request.getCardToken()
    );

    validateCard(card);

    // 3. 风控检查
    riskService.validate(request, card);

    // 4. 计算实际冻结金额
    Money holdAmount =
        amountCalculator.calculateBillingAmount(request);

    // 5. 原子冻结
    FundsHoldResult holdResult =
        fundsService.hold(
            card.getCardAccountId(),
            holdAmount,
            "CARD_AUTHORIZATION",
            request.getProcessorTransactionId()
        );

    if (!holdResult.isSuccess()) {
        return AuthorizationResult.declined(
            "INSUFFICIENT_FUNDS"
        );
    }

    // 6. 创建授权记录
    Authorization authorization =
        authorizationRepository.create(
            request,
            holdResult.getHoldId(),
            holdAmount
        );

    // 7. 事务内完成 Ledger 记账
    ledgerService.postCardAuthorization(
        authorization,
        holdAmount
    );

    // 8. 写入 Outbox
    outboxRepository.save(
        CardAuthorizationApprovedEvent.of(authorization)
    );

    return AuthorizationResult.approved(authorization);
}
```

注意：`fundsService.hold()`、`ledgerService.postCardAuthorization()` 必须参与同一个数据库事务，不能各自在独立事务中提交。

如果采用 Spring，必须确认事务传播行为、数据源、事务管理器和数据库连接确实相同。仅仅给多个方法添加 `@Transactional`，不代表天然具备同一事务边界。

### 4.5 并发控制

推荐在 `account_balance` 上使用行锁，或使用条件更新。

条件更新示例：

```
UPDATE account_balance
SET
    available_balance = available_balance - 20000,
    frozen_balance = frozen_balance + 20000,
    version = version + 1,
    updated_at = NOW()
WHERE account_id = ?
  AND asset_id = ?
  AND available_balance >= 20000;
```

其中金额使用最小货币单位整数，例如 USD 200.00 对应 20,000 cents。

判断影响行数：

- 1 行：冻结成功。
- 0 行：余额不足或账户状态不符合条件。

对于多行资金更新，使用固定的账户锁定顺序，避免死锁。

### 4.6 实时授权的性能设计

卡授权是同步链路，Processor 通常要求在有限响应时间内得到结果。

建议：

- 卡片、产品、限额等低频配置可以缓存。
- 余额权威检查必须访问可靠的资金存储，不能只查 Redis。
- 风控服务需要明确超时策略。
- 关键资金事务尽量短小。
- 不在授权同步链路执行耗时的外部调用。
- Outbox、Kafka、通知和统计异步处理。
- 数据库连接池和锁等待需要重点监控。

尤其要区分：

**可以缓存风控规则，但不能用缓存余额直接批准资金授权。**

如果 Processor 提供 Stand-in Processing（代授权）能力，还要明确离线授权额度、风险承担方、事后补录和超额责任。不能假设平台的在线资金冻结一定覆盖所有离线授权。

---

## 5. Authorization 授权生命周期

### 5.1 授权状态机

```
             RECEIVED
                 |
                 v
             PROCESSING
                 |
          +------+------+
          |             |
          v             v
       APPROVED       DECLINED
          |
          v
       AUTHORIZED
          |
     +----+--------------------+
     |         |              |
     v         v              v
 PARTIAL    REVERSED        EXPIRED
 CAPTURED
     |
     v
 PARTIALLY_CAPTURED
     |
     +----------+
                |
                v
           COMPLETED
```

状态说明：

| 状态                 | 含义        |
| ------------------ | --------- |
| RECEIVED           | 收到授权请求    |
| PROCESSING         | 授权处理中     |
| DECLINED           | 授权拒绝      |
| AUTHORIZED         | 授权成功      |
| PARTIALLY_CAPTURED | 部分金额已清算   |
| PARTIAL_REVERSED   | 部分授权金额已撤销 |
| REVERSED           | 授权全部撤销    |
| EXPIRED            | 授权到期      |
| COMPLETED          | 授权生命周期完成  |
| MANUAL_REVIEW      | 需要人工处理    |

实际实现中，建议不要只使用一个 status 表达所有情况。

可以将授权状态拆成多个维度：

- 授权决策：APPROVED / DECLINED。
- 资金冻结状态：HELD / PARTIALLY_RELEASED / CONSUMED / RELEASED。
- 清算状态：NOT_CAPTURED / PARTIALLY_CAPTURED / FULLY_CAPTURED。
- 关闭状态：OPEN / COMPLETED / EXPIRED / REVERSED。

这样可以避免一个授权既有部分清算、又有部分撤销时，单一枚举难以表达真实状态。

### 5.2 授权金额和清算金额不一致

这是发卡系统必须解决的问题。

例如：

```
初始余额：1,000 USD

第一次授权：200 USD

授权冻结后：
可用余额：800 USD
冻结余额：200 USD

最终清算：180 USD
```

最终应当：

- 实际消费 180 USD。
- 释放未使用的 20 USD。
- 账户总余额减少 180 USD。

资金变化：

```
授权阶段：
Available  1,000 -> 800
Frozen         0 -> 200

清算阶段：
Frozen       200 -> 0
Total      1,000 -> 820
Available    800 -> 820
```

Ledger 分录：

第一步，授权时：

| 科目        | 借方  | 贷方  |
| --------- | --- | --- |
| 用户可用资金负债  | 200 | 0   |
| 用户卡授权冻结负债 | 0   | 200 |

第二步，最终清算 180 USD：

| 科目               | 借方  | 贷方  |
| ---------------- | --- | --- |
| 用户卡授权冻结负债        | 180 | 0   |
| 应付 Processor 清算款 | 0   | 180 |

第三步，释放剩余 20 USD：

| 科目        | 借方 | 贷方 |
| --------- | -- | -- |
| 用户卡授权冻结负债 | 20 | 0  |
| 用户可用资金负债  | 0  | 20 |

最终：

- 用户负债减少 180 USD。
- Processor 清算应付款增加 180 USD。
- 用户可用余额恢复 20 USD。

这里的 Processor 应付款是平台对外清算义务，不代表平台已经完成银行付款。

### 5.3 最终清算金额大于授权金额

例如：

```
授权金额：100 USD
最终清算金额：120 USD
```

常见原因：

- 餐饮小费。
- 酒店押金或附加消费。
- 汇率变化。
- 商户补录。
- 部分业务的延迟请款。
- 允许超额清算的卡组织规则。

如果最终清算金额大于冻结金额，不能直接假设用户还有足够余额。

需要按照平台与 Processor 的合同、卡组织规则和风险政策定义处理方式。

推荐处理顺序：

1. 消耗原有授权冻结金额。
2. 对超出部分尝试执行额外资金扣款。
3. 如果余额充足，扣除额外可用余额。
4. 如果余额不足，根据合同和业务规则记录用户负余额、应收款或平台风险敞口。
5. 对卡片或账户采取风险控制措施。
6. 进入差异对账和必要的人工处理。

例如：

```
授权冻结：100 USD
最终清算：120 USD
用户可用余额：50 USD
```

最终需要承担 120 USD 的外部清算义务，但用户只有 100 USD 冻结资金和 50 USD 可用资金。

可以扣除 20 USD 可用资金，剩余 100 USD 已由冻结资金覆盖。

如果用户可用余额只有 10 USD，则仍存在 10 USD 的资金缺口。

**重要：清算是已经形成的外部资金义务，不能简单因为用户余额不足就丢弃清算记录。**

系统必须将缺口记入明确的风险敞口、用户应收或平台损失科目，并进行后续追偿和核对。具体科目应由会计政策确定。

### 5.4 部分清算

例如：

```
授权：200 USD

第一次清算：100 USD
第二次清算：60 USD
剩余冻结：40 USD
```

系统需要支持：

- 一笔授权对应多笔 Capture。
- 每笔 Capture 独立幂等。
- 累计清算金额不能超过授权允许金额，除非符合超额清算规则。
- 只有确认授权结束，才能释放剩余资金。

建议记录：

```
authorized_amount
captured_amount
reversed_amount
remaining_hold_amount
```

基本计算：

```
remaining_hold_amount
    = authorized_amount
    - captured_amount
    - reversed_amount
```

上述公式适用于同一计价币种、金额调整已被规范化的简单情形。

实际系统还应记录增量授权、汇率调整、超额清算和额外扣款，不能只依赖一个简单公式。

### 5.5 增量授权

某些场景会发生初始授权后追加金额。

例如：

```
初始授权：100 USD
增量授权：50 USD
总授权：150 USD
```

增量授权必须关联原始授权记录，并独立保存请求、响应和金额。

处理流程：

```
Original Authorization
        |
        v
Incremental Authorization
        |
        v
Risk Check
        |
        v
Additional Funds Hold
        |
        v
Ledger Reclassification
        |
        v
Update Authorized Amount
```

不能直接覆盖原始授权金额。

应当保留：

- 初始授权金额。
- 每笔增量授权金额。
- 累计授权金额。
- 每笔增量授权对应的冻结记录。

如果增量授权失败，原授权仍然有效，不能错误地撤销原授权。

### 5.6 授权撤销与 Reversal

Reversal 通常用于撤销全部或部分授权。

例如：

```
原授权：200 USD
撤销：200 USD
```

处理：

- 更新授权状态。
- 释放对应冻结金额。
- 写入 Ledger 反向重分类分录。
- 保存 Processor Reversal Reference。

部分撤销：

```
原授权：200 USD
部分撤销：50 USD
剩余授权：150 USD
```

只释放 50 USD 对应的冻结金额。

Reversal 必须具备独立幂等键，不能因为 Processor 重复发送同一个撤销通知而重复释放资金。

### 5.7 授权超时与过期

需要区分三种情况：

**情况一：授权请求超时，但平台尚未确认是否成功。**

不能直接释放资金或将其判定为失败。应使用原始 Processor Transaction ID 查询状态，或等待 Processor 回调。

**情况二：授权成功，之后收到正常撤销。**

根据撤销金额释放冻结资金。

**情况三：授权超过有效期。**

按照 Processor 的授权有效期、卡组织规则和产品策略处理。过期不代表未来绝对不会出现延迟清算。

建议保留授权历史，并对过期授权采用明确的晚到清算策略。若过期后收到清算，不能因为原授权已过期就直接丢弃。

---

## 6. Clearing 与 Capture 清算设计

### 6.1 两个概念的区别

Capture 和 Clearing 在不同 Processor 的业务接口中可能有不同定义。

一般可以理解为：

- Capture：商户或收单侧确认实际消费金额，请求完成授权资金的扣取。
- Clearing：卡组织或 Processor 形成正式清算数据，确认交易金额和资金结算义务。
- Settlement：资金在 Processor、卡组织、银行及平台之间实际交割。

具体事件名称和顺序必须以实际 Processor 接口及合同为准。

### 6.2 清算处理流程

```
Processor Clearing Notification / File
                 |
                 v
          Verify Signature
                 |
                 v
          Parse Clearing Data
                 |
                 v
          Clearing Idempotency
                 |
                 v
          Find Authorization
                 |
                 v
          Calculate Final Amount
                 |
                 v
          Match Existing Hold
                 |
                 v
          Capture Funds
                 |
                 v
          Ledger Posting
                 |
                 v
          Clearing Record
                 |
                 v
          Reconciliation
```

清算处理通常是异步批量链路，不要求像实时授权一样在极短时间内返回响应。

但必须保证：

- 清算记录不丢失。
- 重复文件不重复扣款。
- 同一清算记录不重复入账。
- 清算金额和授权金额之间的差异可以解释。
- 处理失败后可以恢复。

### 6.3 清算表设计

建议清算记录独立于授权记录。

```
CREATE TABLE card_clearing (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    clearing_no VARCHAR(64) NOT NULL,

    processor_code VARCHAR(32) NOT NULL,

    processor_clearing_id VARCHAR(128) NOT NULL,

    authorization_id BIGINT,

    card_id BIGINT NOT NULL,

    transaction_currency VARCHAR(16) NOT NULL,

    transaction_amount DECIMAL(24, 8) NOT NULL,

    billing_currency VARCHAR(16) NOT NULL,

    billing_amount DECIMAL(24, 8) NOT NULL,

    settlement_currency VARCHAR(16),

    settlement_amount DECIMAL(24, 8),

    clearing_type VARCHAR(32) NOT NULL,

    status VARCHAR(32) NOT NULL,

    source_file_id BIGINT,

    clearing_time DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    updated_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_processor_clearing (
        processor_code,
        processor_clearing_id
    ),

    KEY idx_authorization_id (authorization_id),

    KEY idx_card_id (card_id)

) ENGINE=InnoDB;
```

金额字段的精度、币种小数位和汇率精度应根据支持的资产范围确定。对需要严格精确计算的金额，应用层应使用整数最小单位或定点数，不使用浮点数。

### 6.4 清算文件重复处理

例如 Processor 每天发送一份清算文件：

```
clearing_20261210.csv
```

由于网络异常或任务重试，平台可能重复收到文件。

建议两层幂等：

第一层：文件级幂等。

```
processor_code + file_id + file_checksum
```

第二层：交易级幂等。

```
processor_code + processor_clearing_id
```

文件级幂等不能代替交易级幂等，因为同一批交易可能被拆分到多个文件，或者 Processor 重新生成文件。

### 6.5 Clearing 与 Ledger 的关系

清算成功后，按最终清算金额生成 Ledger 分录。

例如最终消费 180 USD：

| 科目               | 借方  | 贷方  |
| ---------------- | --- | --- |
| 用户卡授权冻结负债        | 180 | 0   |
| 应付 Processor 清算款 | 0   | 180 |

如果实际清算金额高于授权冻结金额，超出部分需要根据实际扣款结果，分别核算用户可用资金负债、用户应收或平台承担的风险敞口。

Processor 清算款真正支付时，再由 Settlement / Treasury 记录实际银行资金变化。

不能在收到清算文件时就把银行存款直接当作已扣减，除非确实发生了银行资金交割。

---

## 7. Refund 退款设计

### 7.1 退款基本原则

退款不能简单删除原交易或回滚原始 Ledger Entry。

退款是一笔新的资金事件，需要：

- 关联原始交易。
- 创建独立退款订单。
- 独立记录 Processor 退款请求。
- 独立记录退款成功或失败。
- 独立生成新的 Ledger 分录。

例如：

```
原消费：100 USD
退款：30 USD
```

用户收到 30 USD，平台对 Processor 的应收或资金结算关系也需要根据实际退款机制核算。

### 7.2 退款状态机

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

退款需要支持：

- 全额退款。
- 部分退款。
- 多次部分退款。
- 退款失败重试。
- Processor 异步退款通知。
- 原始交易已清算但退款尚未完成。
- 退款金额与原始消费币种、结算币种不同。

### 7.3 退款金额控制

例如：

```
原始消费：100 USD

第一次退款：30 USD
第二次退款：20 USD

累计退款：50 USD
剩余可退款：50 USD
```

约束：

```
total_refund_amount <= refundable_amount
```

需要在事务中锁定原始交易的可退款金额，防止并发退款超额。

如果存在拒付、冲正或其他退款，需要统一计算剩余可退款金额，不能只累计 Refund 表而忽略其他资金调整。

### 7.4 退款 Ledger 分录

假设原始消费已经清算，退款 30 USD：

| 科目             | 借方 | 贷方 |
| -------------- | -- | -- |
| 退款支出 / 原交易冲减科目 | 30 | 0  |
| 用户可用资金负债       | 0  | 30 |

具体会计科目取决于平台采用的收入、费用和清算核算政策。退款如果先由 Processor 扣减平台结算款，应先形成相应的 Processor 应收应付关系，再与用户入账关联。

**退款成功的业务通知、用户账户入账和 Processor 资金结算，是三个需要分别追踪的事实。**

---

## 8. Chargeback 拒付与争议处理

### 8.1 Chargeback 与 Refund 的区别

Refund 是平台主动发起的退款。

Chargeback 是持卡人通过发卡行或卡组织发起的争议交易处理流程。

常见原因：

- 未授权交易。
- 商品或服务未交付。
- 重复扣款。
- 金额错误。
- 商户欺诈。
- 交易争议。

Chargeback 可能发生在交易完成很久之后。

### 8.2 拒付生命周期

```
CHARGEBACK_RECEIVED
         |
         v
     UNDER_REVIEW
         |
    +----+------+
    |           |
    v           v
 ACCEPTED    REPRESENTMENT
                |
                v
          PRE_ARBITRATION
                |
                v
            ARBITRATION
                |
          +-----+-----+
          |           |
          v           v
       WON           LOST
```

实际状态和阶段取决于卡组织和 Processor 的争议处理流程。

### 8.3 拒付数据模型

建议建立：

- `card_chargeback`
- `card_dispute_evidence`
- `card_dispute_event`
- `card_chargeback_adjustment`

记录：

| 字段                   | 说明             |
| -------------------- | -------------- |
| chargeback_id        | 拒付 ID          |
| original_clearing_id | 原清算记录          |
| processor_case_id    | Processor 案件编号 |
| reason_code          | 拒付原因           |
| dispute_amount       | 争议金额           |
| currency             | 币种             |
| status               | 拒付状态           |
| deadline             | 证据提交截止时间       |
| representment_status | 举证状态           |
| final_result         | 最终裁决           |
| created_at           | 创建时间           |

### 8.4 拒付资金处理

收到拒付时，不能简单把原始消费记录删除。

根据 Processor 的实际资金处理方式，可能需要：

- 暂时借记平台的 Processor 结算款。
- 对用户账户进行临时冻结或借记。
- 将争议金额记入拒付应收、争议暂记或其他科目。
- 记录争议手续费。
- 最终根据裁决结果进行确认、冲回或调整。

如果平台先承担资金损失，但仍在向用户追偿，需要区分平台损失、用户应收和争议暂记，不能混成普通退款。

---

## 9. Card Risk 风控设计

### 9.1 风控维度

| 风控维度           | 示例           |
| -------------- | ------------ |
| Card Status    | 卡片是否激活、冻结、注销 |
| Account Status | 用户资金账户是否可用   |
| MCC            | 是否允许特定商户类别   |
| Country        | 是否允许特定国家或地区  |
| Currency       | 是否支持交易币种     |
| Amount         | 单笔金额限制       |
| Daily Limit    | 日消费限额        |
| Monthly Limit  | 月消费限额        |
| Velocity       | 短时间内交易频率     |
| Device         | 设备指纹、设备风险    |
| Merchant       | 商户黑白名单       |
| Geographic     | 地理位置异常       |
| AML            | 用户及交易风险      |
| 3DS            | 强客户认证状态      |

### 9.2 MCC 控制

MCC 是 Merchant Category Code，用于描述商户类别。

例如：

- 餐饮。
- 酒店。
- 航空。
- 博彩。
- 金融服务。
- 数字资产相关服务。

建议支持：

```
产品级 MCC 策略
用户级 MCC 策略
卡片级 MCC 策略
```

规则优先级建议：

```
监管 / 合规强制规则
        >
平台全局风控规则
        >
用户级限制
        >
卡片级限制
        >
产品默认规则
```

明确的禁止规则优先于允许规则。

### 9.3 限额设计

限额至少包括：

- 单笔限额。
- 每日限额。
- 每月限额。
- ATM 取现限额。
- 线上交易限额。
- 跨境交易限额。
- MCC 分类限额。
- 单卡限额。
- 用户所有卡累计限额。
- 企业主体累计限额。

日限额统计必须考虑交易时区和业务日期边界。

对于并发交易，不能只通过 Redis 查询累计金额后再异步更新，否则会出现并发超限。

推荐采用数据库原子额度占用、专门的限额计数服务，或其他具备原子预留语义的方案。对于授权撤销、清算金额变化，需要同步调整额度占用。

### 9.4 3DS

3DS 主要用于线上银行卡交易的持卡人认证。

流程：

```
Cardholder
    |
    v
Merchant
    |
    v
3DS Server / Directory Server
    |
    v
ACS Authentication
    |
    v
Authentication Result
    |
    v
Authorization
```

需要明确：

- 3DS Authentication 不等于资金授权成功。
- 通过 3DS 不代表可以跳过余额检查。
- 是否需要 Challenge 由风险、商户、卡组织和适用规则决定。
- 3DS 认证结果需要与授权请求关联。
- 需要记录 ECI、CAVV 等适用的认证数据及其验证状态。

3DS 通常发生在线上交易认证阶段，不能把它设计成所有卡授权都必须经过的同步外部调用。

### 9.5 风控超时策略

建议按风险等级区分：

- 合规、制裁等强制检查不可绕过。
- 高风险交易默认拒绝或进入适用的安全降级策略。
- 非关键风控特征服务超时，可以使用受控的降级策略。
- 风控超时和系统异常必须有独立响应码。
- 所有降级决策需要记录审计日志。

---

## 10. MySQL 数据模型设计

除 Card、Card Account、Card Product、Authorization、Clearing、Refund 和 Chargeback 外，还建议建立以下核心表。

### 10.1 card_product

保存产品配置。

### 10.2 card_account

保存卡账户与 Account 的关联。

### 10.3 card

保存卡片元数据和生命周期状态。

### 10.4 card_authorization

```
CREATE TABLE card_authorization (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,

    authorization_no VARCHAR(64) NOT NULL,

    processor_code VARCHAR(32) NOT NULL,

    processor_transaction_id VARCHAR(128) NOT NULL,

    network_reference_id VARCHAR(128),

    card_id BIGINT NOT NULL,

    card_account_id BIGINT NOT NULL,

    account_id BIGINT NOT NULL,

    merchant_id VARCHAR(128),

    merchant_name VARCHAR(256),

    mcc VARCHAR(8),

    merchant_country VARCHAR(8),

    transaction_currency VARCHAR(16) NOT NULL,

    transaction_amount DECIMAL(24, 8) NOT NULL,

    billing_currency VARCHAR(16) NOT NULL,

    authorized_amount DECIMAL(24, 8) NOT NULL,

    captured_amount DECIMAL(24, 8) NOT NULL DEFAULT 0,

    reversed_amount DECIMAL(24, 8) NOT NULL DEFAULT 0,

    remaining_hold_amount DECIMAL(24, 8) NOT NULL DEFAULT 0,

    hold_id BIGINT,

    authorization_code VARCHAR(64),

    authorization_status VARCHAR(32) NOT NULL,

    risk_result VARCHAR(32),

    response_code VARCHAR(32),

    authorization_time DATETIME(3),

    expire_time DATETIME(3),

    created_at DATETIME(3) NOT NULL,

    updated_at DATETIME(3) NOT NULL,

    UNIQUE KEY uk_processor_transaction (
        processor_code,
        processor_transaction_id
    ),

    KEY idx_card_id (card_id),

    KEY idx_card_account_id (card_account_id),

    KEY idx_authorization_status (authorization_status)

) ENGINE=InnoDB;
```

金额字段在正式实现时应统一币种精度及最小单位规则。对部分清算、部分撤销和多次增量授权，建议另建明细表记录每个金额事件，而不是仅依赖主表累计字段。

### 10.5 card_authorization_event

保存授权生命周期事件：

- INITIAL_AUTHORIZATION
- INCREMENTAL_AUTHORIZATION
- PARTIAL_REVERSAL
- FULL_REVERSAL
- CAPTURE
- EXPIRATION
- AUTHORIZATION_ADJUSTMENT

字段建议：

```
id
authorization_id
event_type
processor_event_id
amount
currency
event_time
idempotency_key
payload_reference
created_at
```

对同一事件建立唯一约束，防止重复处理。

### 10.6 card_refund

保存退款订单。

### 10.7 card_chargeback

保存拒付案件。

### 10.8 card_processor_event

建议建立统一 Processor 事件接收表：

```
id
processor_code
processor_event_id
event_type
business_reference
payload_hash
payload_location
signature_status
process_status
received_at
processed_at
```

对事件 ID 建立唯一约束。

原始请求和响应需要经过敏感数据脱敏，不能将完整卡号、CVV 等敏感数据写入普通日志。

### 10.9 card_outbox

授权、清算、退款和拒付事件通过 Outbox 发布到 Kafka。

事件发布失败不能影响已经完成的核心资金事务；消费者通过 event_id 幂等处理。

---

## 11. Card Issuing 与 Account / Funds / Ledger 的一致性

### 11.1 核心数据关系

```
Card
  |
  v
Card Account
  |
  v
Account Asset
  |
  v
Account Balance
  |
  v
Account Hold
  |
  v
Ledger Transaction
  |
  v
Ledger Entry
```

### 11.2 授权一致性

授权成功必须同时满足：

```
Card Authorization = APPROVED
Funds Hold = SUCCESS
Account Balance = Updated
Ledger Transaction = POSTED
Ledger Entry = Balanced
Outbox Event = Created
```

这些核心数据必须在同一 MySQL 事务中提交。

不能出现：

```
Card Authorization = APPROVED
Funds Hold = FAILED
```

也不能出现：

```
Account Balance = Frozen
Ledger Entry = Missing
```

### 11.3 清算一致性

清算时：

```
Clearing Record
       |
       v
Authorization Match
       |
       v
Funds Commit / Hold Consumption
       |
       v
Ledger Posting
       |
       v
Account Balance Update
       |
       v
Outbox Event
```

清算记录可以先被接收并持久化，再异步完成资金处理，但必须明确区分 RECEIVED、PROCESSING、POSTED 和异常状态。

如果清算入账失败，不能将清算记录标记为成功，也不能直接重新消费而不做幂等检查。

### 11.4 关键幂等键

| 业务         | 幂等键                                       |
| ---------- | ----------------------------------------- |
| 初始授权       | processor_code + processor_transaction_id |
| 增量授权       | processor_code + processor_event_id       |
| Reversal   | processor_code + reversal_id              |
| Clearing   | processor_code + processor_clearing_id    |
| Refund     | processor_code + refund_id                |
| Chargeback | processor_code + chargeback_id            |
| 文件处理       | processor_code + file_id + checksum       |

Ledger 的业务唯一键应支持事件级记账，不能只用原始交易号限制一笔业务的全部记账事件。

例如一笔卡消费可以有：

```
CARD_AUTHORIZATION
CARD_INCREMENTAL_AUTHORIZATION
CARD_PARTIAL_REVERSAL
CARD_CAPTURE
CARD_REFUND
CARD_CHARGEBACK
```

每种事件都需要独立的幂等标识。

---

## 12. Clearing、Settlement 与 Treasury 的边界

三者不能混为一谈。

| 模块         | 核心问题       | 示例                     |
| ---------- | ---------- | ---------------------- |
| Clearing   | 应收应付金额是多少  | Processor 应付平台 100 USD |
| Settlement | 实际交割是否完成   | 平台银行账户支付 100 USD       |
| Treasury   | 平台资金头寸是否充足 | USD 结算账户余额是否足够         |

例如：

```
用户消费：100 USD

Card Clearing：
确认应付 Processor：100 USD

Ledger：
借记用户卡授权冻结负债
贷记应付 Processor 清算款

Settlement：
从平台结算银行账户支付 100 USD

Treasury：
更新银行账户头寸和流动性状态
```

如果 Settlement 失败：

- Clearing 记录仍然存在。
- Processor 应付款仍然存在。
- 不应删除原清算分录。
- 后续通过重新付款、调整或其他结算处理解决。

---

## 13. 对账设计

卡业务至少需要五层对账。

### 13.1 授权与清算对账

检查：

- 已授权但长期没有清算。
- 清算金额超过授权金额。
- 已撤销授权却收到清算。
- 清算关联不到授权。
- 同一授权重复清算。
- 部分清算金额累计异常。

注意：授权和清算金额不一定相等，差异需要结合小费、汇率、增量授权、部分撤销等规则判断。

### 13.2 Card Authorization 与 Funds 对账

检查：

```
Authorization Approved
    是否存在对应 Hold？

Authorization Reversed
    是否已释放对应冻结？

Authorization Expired
    是否已按策略处理冻结？

Authorization Captured
    是否正确消耗冻结资金？
```

### 13.3 Account 与 Ledger 对账

按账户、币种进行核对：

```
Account Total Balance
    = Ledger 对应客户负债总额

Account Available Balance
    = Ledger 可用资金负债余额

Account Frozen Balance
    = Ledger 冻结资金负债余额
```

需要特别注意：

- Account Balance 是业务资金控制视图。
- Ledger Balance 是账务派生快照。
- 二者需要通过明确的科目映射进行核对。
- 不应直接拿平台银行存款余额与用户余额比较。

### 13.4 Processor 与 Clearing 对账

比较：

- Processor 交易流水。
- 平台 Clearing 记录。
- 平台 Ledger 分录。
- Processor 手续费。
- 退款及拒付调整。
- 清算币种和金额。

### 13.5 Settlement 与银行对账

比较：

- Processor Settlement Statement。
- 平台 Settlement Order。
- 银行实际流水。
- Treasury 资金头寸。
- 未结算应付款。

### 13.6 差异处理状态机

```
DISCOVERED
    |
    v
INVESTIGATING
    |
    +----------+
    |          |
    v          v
RESOLVED   MANUAL_REVIEW
               |
               v
            RESOLVED
```

所有自动补记和冲正必须基于 Processor、银行、卡组织等外部证据，不能仅凭本地业务状态推断资金事实。

---

## 14. 异常恢复与补偿机制

### 14.1 授权请求超时

典型场景：

```
平台收到授权请求
       |
       v
本地冻结成功
       |
       v
平台响应发送失败
       |
       v
Processor 不确定授权结果
```

需要：

1. 保留本地授权记录。
2. 根据 Processor 协议查询授权结果。
3. 如果确认授权成功，维持冻结。
4. 如果确认授权失败，释放冻结。
5. 如果仍无法确认，保持待确认状态，等待回调或后续查询。

不能因为 HTTP 超时就直接释放资金。

### 14.2 Processor 重复通知

依靠：

- Processor Event ID 唯一约束。
- 业务幂等键。
- Funds Operation 幂等。
- Ledger Event 幂等。
- Outbox Event ID 幂等。

重复通知只返回已处理结果，不能重复扣款或释放。

### 14.3 回调乱序

例如：

```
先收到 Clearing
后收到 Authorization Reversal
```

系统不能简单按通知到达时间覆盖状态。

需要：

- 使用 Processor 提供的事件时间、版本或业务关联信息。
- 保留完整事件历史。
- 根据合法状态转换处理。
- 对无法判定的乱序事件进入待处理队列。
- 必要时查询 Processor 最终状态。

### 14.4 清算到达时找不到授权

可能是：

- 授权记录缺失。
- Processor 提供了独立清算交易。
- 原始授权在其他系统或历史批次。
- 延迟清算。
- 授权关联信息不完整。

应保存清算记录，进入 UNMATCHED / MANUAL_REVIEW，不得直接丢弃。

### 14.5 Outbox 恢复

建议提供以下任务：

| 任务                        | 作用        |
| ------------------------- | --------- |
| Authorization Recovery    | 授权结果不确定恢复 |
| Hold Recovery             | 冻结状态核查    |
| Authorization Expiry      | 授权到期处理    |
| Clearing Recovery         | 清算失败重试    |
| Refund Recovery           | 退款状态查询    |
| Processor Event Recovery  | 回调事件恢复    |
| Outbox Recovery           | 事件重新发布    |
| Card Reconciliation       | 卡交易与账务对账  |
| Settlement Reconciliation | 结算与银行对账   |

所有任务必须幂等，并保留重试次数、错误原因、最近处理时间和人工介入标记。

---

## 15. API 设计

### 15.1 卡产品接口

```
POST /api/card-products
GET  /api/card-products/{productId}
PUT  /api/card-products/{productId}
```

### 15.2 卡片接口

```
POST /api/cards
GET  /api/cards/{cardId}
POST /api/cards/{cardId}/activate
POST /api/cards/{cardId}/freeze
POST /api/cards/{cardId}/unfreeze
POST /api/cards/{cardId}/block
POST /api/cards/{cardId}/close
```

### 15.3 卡授权接口

授权接口通常由 Processor 调用，不应与用户主动消费 API 混淆。

```
POST /internal/card/authorization
POST /internal/card/authorization/{id}/reverse
POST /internal/card/authorization/{id}/increment
```

### 15.4 清算接口

```
POST /internal/card/clearing/notify
POST /internal/card/clearing/import
GET  /internal/card/clearing/{id}
```

### 15.5 退款接口

```
POST /api/card-refunds
GET  /api/card-refunds/{refundId}
```

### 15.6 拒付接口

```
GET  /api/card-chargebacks
GET  /api/card-chargebacks/{id}
POST /api/card-chargebacks/{id}/evidence
POST /api/card-chargebacks/{id}/submit
```

用户接口、Processor 接口和内部服务接口需要不同的鉴权、签名校验、权限与审计策略。

---

## 16. 关键测试场景

### 16.1 授权测试

- 正常授权。
- 余额不足。
- 卡片冻结。
- 卡片注销。
- MCC 不允许。
- 超过单笔限额。
- 超过日限额。
- 风控拒绝。
- Processor 重复授权。
- 授权事务提交失败。
- 授权提交成功但响应超时。
- 并发授权导致余额竞争。

### 16.2 清算测试

- 清算金额等于授权金额。
- 清算金额小于授权金额。
- 清算金额大于授权金额。
- 多次部分清算。
- 增量授权后清算。
- 授权撤销后收到清算。
- 授权过期后收到延迟清算。
- 重复清算文件。
- 同一交易跨文件重复出现。
- 清算币种与授权币种不同。

### 16.3 退款测试

- 全额退款。
- 部分退款。
- 多次部分退款。
- 并发退款。
- 超额退款。
- 退款请求超时。
- 退款通知重复。
- 退款失败后重新提交。

### 16.4 拒付测试

- 正常拒付。
- 拒付金额部分争议。
- 拒付后提交证据。
- 拒付胜诉。
- 拒付败诉。
- 拒付手续费。
- 拒付与退款同时发生。
- 拒付与原始清算状态不一致。

### 16.5 资金一致性测试

重点测试：

```
1,000 USD 初始余额

并发发起 1,000 笔授权
每笔授权 2 USD

理论最大成功授权数：
500 笔

理论最大冻结金额：
1,000 USD

理论剩余可用余额：
0 USD
```

需要验证：

- 不发生超额冻结。
- 不发生重复冻结。
- 每笔成功授权都有对应 Hold。
- 每笔 Hold 都有对应 Ledger 分录。
- Ledger 借贷平衡。
- Account Balance 与 Ledger Balance 一致。
- 失败授权不会遗留无主冻结。
- 重复回调不会重复扣款。

### 16.6 故障注入

| 故障              | 预期行为              |
| --------------- | ----------------- |
| MySQL 提交前进程崩溃   | 事务回滚              |
| MySQL 提交成功后响应丢失 | 通过幂等键查询原结果        |
| Kafka 不可用       | Outbox 保留，恢复后继续发布 |
| Processor 回调重复  | 只处理一次             |
| Processor 回调乱序  | 依据事件和状态机处理        |
| 清算文件重复          | 文件级、交易级幂等         |
| Ledger 分录异常     | 核心事务回滚            |
| 主从切换            | 不丢失已确认账务事务        |
| 风控服务超时          | 按风险策略拒绝或安全降级      |

---

## 17. 核心监控指标

建议重点监控：

| 指标                             | 说明          |
| ------------------------------ | ----------- |
| card_auth_qps                  | 授权请求 QPS    |
| card_auth_latency_p95          | 授权 P95 延迟   |
| card_auth_latency_p99          | 授权 P99 延迟   |
| card_auth_approved_rate        | 授权成功率       |
| card_auth_declined_rate        | 授权拒绝率       |
| card_auth_system_error_rate    | 授权系统错误率     |
| card_hold_failure_rate         | 资金冻结失败率     |
| card_auth_unknown_count        | 授权结果不确定数量   |
| card_clearing_lag              | 清算延迟        |
| card_unmatched_clearing_count  | 未匹配清算数量     |
| card_duplicate_event_count     | 重复事件数量      |
| card_refund_pending_count      | 退款待处理数量     |
| card_chargeback_amount         | 拒付金额        |
| card_reconciliation_difference | 对账差异金额      |
| card_outbox_pending_count      | Outbox 积压数量 |

特别需要监控：

- 授权成功但没有 Hold 的记录数。
- Hold 成功但没有 Ledger 分录的记录数。
- 授权长期没有清算的记录数。
- 清算金额超过授权金额的记录数。
- 已清算但未完成资金核算的记录数。
- 用户冻结资金长期未释放的金额。

---

## 18. 部署架构与实施建议

建议按照职责拆分服务，但初期不必过度微服务化。

```
card-management-service
card-authorization-service
card-clearing-service
card-refund-service
card-dispute-service
processor-adapter-service
card-reconciliation-service
```

第一阶段可以将部分业务模块合并部署，但要保持清晰的领域边界和数据库表归属。

### 18.1 第一阶段 MVP

优先实现：

1. Card Product。
2. Card Account。
3. 虚拟卡发行和生命周期。
4. 一个 Processor Adapter。
5. 实时授权。
6. Account / Funds / Ledger 原子冻结。
7. 授权撤销。
8. 基础清算。
9. 部分及全额退款。
10. 授权与清算对账。
11. 基础 MCC 和限额控制。
12. Processor 回调幂等与恢复机制。

### 18.2 第二阶段

- 多 Processor 路由。
- 实体卡。
- 增量授权。
- 部分清算。
- 跨币种授权和清算。
- 3DS 集成。
- 企业卡和子卡。
- 更复杂的实时风控。
- 拒付和争议管理。

### 18.3 第三阶段

- 多国家、多法律实体发卡。
- 多币种卡账户。
- 多 Processor 智能路由。
- 更完整的卡组织结算与资金头寸管理。
- 高级风险模型。
- 自动化争议证据管理。
- 多区域高可用和灾备。

---

## 19. 架构评审结论

Card Issuing 的核心不是简单地管理卡片，而是管理一笔卡消费从授权到最终清算的完整资金生命周期。

需要坚持以下设计原则：

1. **授权不等于消费完成。** 授权阶段只冻结资金，不能直接作为最终消费扣款。
2. **余额检查与资金冻结必须原子化。** 授权成功响应之前，必须完成本地资金和账务事务提交。
3. **授权金额与清算金额必须分离。** 支持部分清算、增量授权、撤销、超额清算和汇率差异。
4. **所有资金变化必须经过 Funds 和 Ledger。** Card Issuing 不允许自行维护第二套权威余额。
5. **清算不能依赖授权记录是否仍处于有效状态。** 延迟清算、超额清算和独立清算都需要有明确处理机制。
6. **退款和拒付是独立资金事件。** 不能通过删除原交易或修改历史 Ledger Entry 实现。
7. **Processor 回调必须幂等、可恢复、可对账。** 超时不等于失败，重复不等于新交易。
8. **Clearing、Settlement 和 Treasury 职责分离。** 账务确认、应付款确认和银行资金交割是不同事实。

最终，Card Issuing 与整体平台的关系可以归纳为：

```
Card Issuing
    负责卡交易生命周期
          |
          v
Account & Funds
    负责用户资金控制
          |
          v
Ledger
    负责不可变复式账务
          |
          v
Clearing & Settlement
    负责外部清算与资金交割
          |
          v
Treasury & Reconciliation
    负责资金头寸与全链路核对
```

**最重要的架构判断：实时授权必须是一个短事务、强一致、可幂等的资金预留过程；清算则是一个可异步、可恢复、可对账的最终资金确认过程。**

## **设计中需要特别注意的三个实现细节**

上面的方案作为 Card Issuing V1.0 基线，正式落地时有三个容易被忽略的细节：

1. **授权事务与 Processor 响应之间存在分布式不确定性。** 数据库提交成功但响应丢失时，必须通过原始交易 ID 查询和幂等返回，不能重新冻结。
2. **清算金额大于授权金额时，平台仍可能负有对外支付义务。** 需要明确负余额、用户应收和平台风险承担的会计政策，不能简单拒绝清算。
3. **授权冻结不能只靠定时任务过期释放。** 延迟清算可能晚于预期授权有效期，必须结合 Processor 状态、卡组织规则和产品风险政策决定是否释放。

下一阶段按照最初顺序，应进入 **第五份 Treasury & Reconciliation 详细设计**，把银行账户、链上钱包、Processor 应收应付、清算结算和客户资产负债核对统一起来。