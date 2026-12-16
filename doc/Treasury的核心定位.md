你的理解**基本正确**，但有一个关键点需要区分：

`treasury_account_balance` 不应简单理解为外部银行账户实时余额，而应理解为**平台对外部银行资金账户的内部余额映射（内部资金子账）**。

它记录平台认为自己在某个银行账户、某种币种下有多少资金，以及这些资金中有多少可用、多少受限。

## **1. Treasury 的核心定位**

可以把它理解为平台资金账户的内部镜像：

| 字段                   | 含义                  |
| -------------------- | ------------------- |
| `book_balance`       | 平台内部记录的账户账面余额       |
| `available_balance`  | 当前可用于支付、调拨等业务的余额    |
| `restricted_balance` | 受限资金，例如被冻结或暂不可使用的资金 |

但它不一定等于银行当前真实余额。

例如：

- 银行实际余额：100 万 USD
- 平台 `book_balance`：100 万 USD
- 平台 `available_balance`：80 万 USD
- 平台 `restricted_balance`：20 万 USD

如果银行已经扣款，但平台尚未收到回调或导入银行流水，两边可能暂时不一致。因此还需要通过银行流水对账发现差异。

## **2. 哪些业务应该影响 Treasury 余额？**

你的判断是对的：**只要业务实际引起平台外部资金账户的资金变动，就应该反映到 Treasury 余额中。**

| 业务场景      | 是否影响 Treasury | 余额变化           |
| --------- | ------------- | -------------- |
| 法币入金      | 是             | 银行账户增加         |
| 法币出金      | 是             | 银行账户减少         |
| 商户结算      | 是             | 平台银行账户减少       |
| 内部平台调拨    | 是             | 转出账户减少，转入账户增加  |
| 卡组织结算     | 是             | 平台银行账户减少       |
| 银行手续费     | 是             | 平台银行账户减少       |
| 银行账户间资金归集 | 是             | 转出账户减少，转入账户增加  |
| 用户内部转账    | 通常否           | 仅用户账本之间变化      |
| 用户冻结/解冻   | 否             | 仅用户资金可用/冻结状态变化 |

这里有一个重要区别：

**业务订单创建，不代表 Treasury 余额立即变化。**

例如法币出金：

1. 创建出金订单。
2. 冻结用户资金。
3. 向银行提交出金指令。
4. 银行实际执行成功。
5. 收到可靠成功确认。
6. 更新 Treasury 余额，同时完成相应资金账务处理。

第 2 步只改变用户资金状态；第 4～5 步才涉及平台外部资金的实际变化。

## **3. 每种业务都应该有自己的业务明细表**

这个理解也正确。

建议采用三层结构：

**业务单据层**

Withdrawal / Deposit / Merchant Settlement / Card Settlement / Treasury Transfer

记录业务意图、金额、币种、状态、业务幂等键

**资金执行与变动明细层**

Treasury Movement / External Transaction / Bank Instruction

记录资金实际执行、银行流水、账户变动及外部交易编号

**资金余额与会计账务层**

Treasury Account Balance / Ledger Entries / Ledger Account Balance

记录平台资金账户余额及会计分录、科目余额

例如可以这样划分业务表：

| 业务            | 业务明细表（建议）                                       |
| ------------- | ----------------------------------------------- |
| 法币入金          | `deposit_order`                                 |
| 法币出金          | `withdrawal_order`                              |
| 商户结算          | `merchant_settlement_order`                     |
| 卡组织结算         | `card_settlement`、`card_settlement_instruction` |
| 内部资金调拨        | `treasury_settlement_order`                     |
| 银行手续费         | `bank_fee_transaction`                          |
| 银行外部流水        | `external_transaction`                          |
| Treasury 余额变动 | `treasury_movement`                             |

这些是建议的生产系统划分，不代表 CherryFi 已经全部实现。

## **4. 还需要一张统一的 Treasury Movement 明细表**

我认为这是 CherryFi 当前设计值得补充的地方。

因为仅靠 `treasury_account_balance`，你只能看到当前余额，无法完整回答：

- 余额为什么增加？
- 余额为什么减少？
- 对应哪一笔出金或商户结算？
- 对应哪一笔银行流水？
- 是否已经完成 Ledger 记账？
- 是否已经与银行对账？

建议增加统一资金变动表：

`treasury_movement`

| 字段                        | 含义                                           |
| ------------------------- | -------------------------------------------- |
| `movement_id`             | 资金变动 ID                                      |
| `treasury_account_id`     | Treasury 账户                                  |
| `business_type`           | DEPOSIT / WITHDRAWAL / SETTLEMENT / TRANSFER |
| `business_id`             | 对应业务单据 ID                                    |
| `currency`                | 币种                                           |
| `direction`               | CREDIT / DEBIT                               |
| `amount`                  | 变动金额                                         |
| `balance_before`          | 变动前余额                                        |
| `balance_after`           | 变动后余额                                        |
| `external_transaction_id` | 对应银行流水 ID                                    |
| `ledger_transaction_id`   | 对应 Ledger 事务 ID                              |
| `idempotency_key`         | 幂等键                                          |
| `created_at`              | 创建时间                                         |

需要注意：内部调拨应该产生一条转出 Movement 和一条转入 Movement；两条记录通过同一个业务单据关联。

## **5. 最终需要保证三套数据一致**

这是整个 Treasury 设计最重要的原则：

| 数据体系        | 解决的问题               |
| ----------- | ------------------- |
| 业务订单        | 业务是否发起、执行到什么状态      |
| Treasury 子账 | 平台各外部资金账户内部记录的余额是多少 |
| Ledger 总账   | 平台资金资产、负债、收入、费用如何核算 |
| 银行外部流水      | 银行实际上发生了什么资金变化      |

这四套数据之间需要建立关联，并通过对账保证一致性。

例如一笔成功的法币出金：

- `withdrawal_order`：订单状态成功。
- `treasury_movement`：平台银行账户减少。
- `treasury_account_balance`：账面余额和可用余额减少。
- `ledger_entry`：借记用户冻结负债，贷记银行存款资产。
- `external_transaction`：关联银行真实扣款流水。

**一个重要的架构原则：不要把业务订单、Treasury 余额、Ledger 分录和银行流水混在同一张表里。** 它们代表不同的事实，各自维护自己的生命周期，通过业务 ID、外部流水 ID 和 Ledger 事务 ID 建立关联。

对于 CherryFi，下一步最值得做的是补齐 `treasury_movement`，并建立 Treasury、Ledger、External Transaction 三方对账机制。