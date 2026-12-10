确认，三个架构决策全部采用推荐方案，作为支付平台 **Ledger V1.0 的正式设计基线**，后续 Payment Core、Card Issuing 和 Treasury 设计均遵循这套约定。

## **一、正式确定的三个决策**

| 决策项                    | 最终方案                  | 约束             |
| ---------------------- | --------------------- | -------------- |
| Ledger 与 Account/Funds | 第一阶段同库、同 MySQL 事务     | 核心资金更新原子提交     |
| 资金冻结                   | 独立冻结负债明细科目            | 冻结和解冻通过复式重分类分录 |
| Ledger Balance         | 可从不可变 Ledger Entry 重建 | 分录是事实，余额表是快照   |

## **二、具体实施约定**

### **1. Account、Funds、Ledger 同库事务**

一次完整资金操作：

```
BEGIN TRANSACTION

1. 校验业务幂等键
2. 锁定 Account Balance
3. 校验可用余额
4. 更新 Account Balance
5. 更新 Funds Operation / Hold
6. 写入 Ledger Transaction
7. 写入 Ledger Entry
8. 更新 Ledger Account Balance
9. 写入 Outbox

COMMIT
```

任何步骤失败，整个事务回滚。

第一阶段不采用 Account 更新成功、再异步 Kafka 记账的方案。

### **2. 冻结采用独立负债科目**

用户有 1,000 USD，冻结 200 USD：

冻结前：

| 科目       | 余额    |
| -------- | ----- |
| 用户可用资金负债 | 1,000 |
| 用户冻结资金负债 | 0     |
| 用户总负债    | 1,000 |

冻结分录：

| 科目       | 借方  | 贷方  |
| -------- | --- | --- |
| 用户可用资金负债 | 200 | 0   |
| 用户冻结资金负债 | 0   | 200 |

冻结后：

| 科目       | 余额    |
| -------- | ----- |
| 用户可用资金负债 | 800   |
| 用户冻结资金负债 | 200   |
| 用户总负债    | 1,000 |

因此：

\\[ Total=Available+Frozen \\]

冻结和解冻只改变资金的可用性分类，不改变用户总负债。

### **3. Ledger Balance 必须可重建**

正式确定以下数据关系：

```
Ledger Transaction
       |
       v
   Ledger Entry
       |
       v
Ledger Account Balance
```

- `ledger_transaction`：记录业务记账事件。
- `ledger_entry`：不可变的复式记账事实。
- `ledger_account_balance`：根据分录维护的余额快照。

定期执行：

```
Ledger Entry 汇总
       |
       v
计算账户借方/贷方累计额
       |
       v
与 Ledger Balance 比较
       |
       +----一致----> 正常
       |
       +----不一致--> 告警、修复、审计
```

不允许直接修改历史分录来修复余额。

## **三、后续设计统一遵循的原则**

**架构决策已确认**

1. Account、Funds、Ledger 第一阶段同库同事务。
2. 冻结与解冻采用独立负债科目重分类。
3. Ledger Entry 是权威账务事实。
4. Ledger Balance 和 Account Balance 都必须有核对及恢复机制。
5. Outbox 负责可靠发布事件，不承担账务正确性的最终保障。

下一阶段设计 **Payment Core** 时，我会直接沿用这三个决策，不再重新讨论或改变它们。