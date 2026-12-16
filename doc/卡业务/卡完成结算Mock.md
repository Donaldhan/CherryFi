是的，你的理解是正确的。**CherryFi 当前的卡结算流程本质上是 Mock 结算：通过内部调用&#x20;**`complete()`**&#x20;模拟银行转账成功，并同步完成本地账务处理。**

真实生产环境中，应该以银行或资金渠道的实际执行结果作为结算完成的依据。

## **1. Mock 场景与真实场景的区别**

**当前 CherryFi：Mock 流程**

1. 创建结算批次 Batch
2. 生成结算指令 Instruction
3. 内部调用 `complete()`

   模拟外部转账成功
4. 更新批次和指令状态

   写入 Ledger、扣减 Treasury、创建 External Transaction

**真实生产：银行转账流程**

1. 创建结算批次 Batch
2. 生成结算指令 Instruction
3. 提交银行转账请求，获得外部交易 ID
4. 银行异步处理转账
5. 银行回调或主动查询确认结果

   验证交易 ID、金额、币种和最终状态
6. 本地确认结算

   更新 Ledger、Treasury 和批次状态

## **2. 真实场景中，回调后如何记账？**

假设：

- 结算本金：1,000 USD
- 处理商费用：10 USD
- 卡组织费用：5 USD
- Interchange：3 USD
- 银行实际转账：1,012 USD

银行确认转账成功后，系统才执行：

```
借：2004 CARD_SCHEME_PAYABLE       1,015
贷：1102 CARD_SCHEME_RECEIVABLE        3
贷：1001 BANK_DEPOSIT              1,012
```

同时更新：

| 对象                         | 变化          |
| -------------------------- | ----------- |
| Settlement Batch           | SETTLED     |
| Settlement Instruction     | CONFIRMED   |
| Treasury book_balance      | -1,012      |
| Treasury available_balance | 根据预留机制释放/扣减 |
| External Transaction       | 记录银行真实交易 ID |
| Ledger                     | 写入结算分录      |

这里需要强调：如果银行已经完成转账但回调丢失，系统不能因为没收到回调就重复转账。应该通过银行查询接口或银行流水对账恢复状态。

## **3. 生产环境建议的完整状态流转**

建议把批次、指令和外部交易分开管理：

| 对象                   | 状态流转                                                  |
| -------------------- | ----------------------------------------------------- |
| Batch                | CREATED → INSTRUCTED → SETTLED                        |
| Instruction          | CREATED → SUBMITTED → PROCESSING → CONFIRMED / FAILED |
| External Transaction | PENDING → SUCCESS / FAILED                            |
| Reconciliation       | PENDING → MATCHED / UNMATCHED                         |

其中：

- `SUBMITTED`：银行已接收请求，不代表支付成功。
- `PROCESSING`：银行处理中。
- `CONFIRMED`：银行确认成功。
- `FAILED`：银行确认失败。
- `MATCHED`：银行流水与内部交易核对一致。

## **4. 一个重要的架构细节：回调不应直接成为唯一依据**

生产系统建议：

```
Settlement Instruction
        |
        v
Outbox
        |
        v
Bank Transfer API
        |
        v
Bank Processing
        |
        +------ Callback
        |
        +------ Query API
        |
        +------ Bank Statement
                    |
                    v
              Result Verification
                    |
                    v
              Settlement Service
                    |
          +---------+----------+
          |         |          |
          v         v          v
        Ledger   Treasury    Batch
        Posting  Update      SETTLED
```

尤其要保证：

1. 银行回调验签，防止伪造结果。
2. 通过银行交易 ID 和内部指令号实现幂等。
3. 金额、币种、收款方和法律实体必须匹配。
4. 回调重复到达不能重复记账。
5. 银行超时不能直接判定失败。
6. Ledger、Treasury 和 Batch 状态更新必须处于可靠的一致性边界内。
7. 定时主动查询和银行流水对账用于补偿丢失回调。

**还有一个重要区别：银行转账成功与银行流水对账成功是两个事件。** 银行 API 或回调确认成功后，可以先确认交割并记账；之后再通过银行对账单完成独立核对。如果银行回调本身不具备最终性，则需要结合银行状态查询和对账文件确认。

**最终可以这样记忆：**

- Clearing：确认应该支付多少钱。
- Batch：汇总应该支付多少钱。
- Instruction：创建支付任务。
- Bank Transfer：真正把钱转出去。
- Callback / Query：确认银行是否支付成功。
- Ledger Posting：确认本地账务变化。
- Reconciliation：核对本地记录与银行真实流水。

这就是从 CherryFi 的 Mock 结算模型走向真实国际支付平台结算模型的关键区别。