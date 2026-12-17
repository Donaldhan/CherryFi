
* 当前用户冻结和释放的操作都会进账本，这在实际业务中是合理的，因为冻结和释放都是资金状态的变更，需要记录在账本中；但在大体量用户下，平凡的冻结和解冻会给账本造成压力，建议冻结扣减后，再进入账本；

[账务账户建模的核心](./账务账户建模的核心.md)      
[平台银行存款的会计总账口径](./平台银行存款的会计总账口径.md)      
[账务全景](./账务全景.md)       
[全业务场景 Ledger 全业务场景Ledger分录与数据库变更对照手册](./全业务场景Ledger分录与数据库变更对照手册.md)     


# 模型


[账本和账户之间的关系](./模型/账本和账户之间的关系.md)   
[账本和账户之间的完整sql](./模型/账本和账户之间的完整sql.md)   

[法币入金、出金，链上充值、提币与账户余额及账本](./模型/法币入金、出金，链上充值、提币与账户余额及账本.md)  
[法币入金、出金，链上充值、提币与账户余额及账本sql](./模型/法币入金、出金，链上充值、提币与账户余额及账本sql.md)

[二维码支付](./模型/二维码支付.md)  
[二维码支付SQL](./模型/二维码支付SQL.md)


[钱包归集](./模型/钱包归集.md)  
[钱包归集sql](./模型/钱包归集sql.md)   


[平台资金内部调度](./模型/平台资金内部调度.md)   
[平台资金内部调度sql](./模型/平台资金内部调度sql.md)  


# 入金

## 法币入金
创建法币/数字资产入金订单：/payments/deposits
确认入金：/payments/{paymentNo}/confirm，实际业务与入账一致；
com.cherryfi.funds.FundsService.credit

[法币入金](法币/法币入金.md)

## 链上充值
模拟链上入金：/custody/deposits/mock

[链上充值链路](充值提币/链上充值链路.md)

### 归集

[归集](./归集.md)   

模拟一笔平台自有地址之间的链上归集（如充值地址 → 热钱包）。
归集本金不改变客户负债与 1002 链上钱包资产总额，因此不记账；但 Gas 由平台自付，
归集 ERC20/TRC20 时消耗的是链原生币（如 ETH），需要跨币种单独记为费用：
借 5002 链上网络手续费 / 贷 1002 链上钱包资产（gas 资产）

com.cherryfi.custody.CustodyController.sweep


## 模拟入金
入账：/funds/credits   
[入账链路](./入账链路.md)  


## 内部转账
[资金交易与内部账户转账](./资金交易与内部账户转账.md)   
com.cherryfi.funds.FundsController.transfer

资金账户 → 统一交易账户划转：仅允许同持有人、同法律实体、同资产，
账户类型必须为 FUNDING → TRADING/UNIFIED_TRADING。
com.cherryfi.funds.FundsController.fundingToTrading

统一交易账户 → 资金账户划转（交易账户出金回资金账户）
com.cherryfi.funds.FundsController.tradingToFunding

[内部转账](./内部转账.md)

[账户fund和trading之前的转账](./账户fund和trading之前的转账.md)


# 冻结
冻结，消耗冻结（扣款），释放

[冻结](./冻结.md)
[冻结是否需要进账本](./冻结是否需要进账本.md)


**如果 Ledger 定位为严格意义上的会计总账，冻结不一定需要产生会计分录；如果 Ledger 同时承担资金状态审计和可用/冻结负债核算职责，那么冻结进入账本也合理**   

**最重要的是，不要把“冻结不进总账”理解为“冻结不需要记录”**

com.cherryfi.funds.FundsController.hold
com.cherryfi.funds.FundsController.commit
com.cherryfi.funds.FundsController.release


# 出金

## 法币出金

[法币出金](法币/法币出金.md)
创建出金订单，冻结资金
/payments/withdrawals
com.cherryfi.funds.FundsService.hold

模拟渠道最终结果。success=true 消耗冻结并记账；false 释放冻结。
com.cherryfi.payment.PaymentController.settle

订单成功，扣减冻结资金
com.cherryfi.funds.FundsService.commit

订单失败，释放冻结资金
com.cherryfi.funds.FundsService.release



## 链上提币
[链上提币](充值提币/链上提币.md)

创建链上提币单（冻结 amount + fee；可选 gasAssetId/gasFeeAmount）
/custody/withdrawals


模拟广播、确认、失败
/custody/withdrawals/{no}/broadcast、/confirm、/fail



com.cherryfi.funds.FundsService.commitWithFee


# 二维码支付

[二维码支付](./二维码支付.md)  
/payments/qr/orders、/payments/qr/orders/{qrNo}/pay
创建稳定币收款码、扫码支付



扫码支付：扣减付款账户可用余额，确认商户待结算负债并确认平台手续费收入
com.cherryfi.payment.QrPaymentService.pay


com.cherryfi.funds.FundsService.merchantCollect
com.cherryfi.funds.FundsService.merchantCollect



# 退款

[入金退款](./入金退款.md)

入金退款：扣减用户可用余额，累计退款金额不得超过原支付金额
com.cherryfi.payment.PaymentController.refund
com.cherryfi.payment.PaymentService.refund
com.cherryfi.funds.FundsService.debit


# 冲正
冲正：生成反向分录的新交易，原交易标记 REVERSED，历史分录不修改
/ledger/transactions/{transactionNo}/reverse
com.cherryfi.ledger.LedgerController.reverse
com.cherryfi.ledger.LedgerService.reverse



# 发卡

/cards/accounts、/cards
com.cherryfi.card.CardService.createCardAccount
com.cherryfi.card.CardController.createCard


## 授权

卡授权不是扣款，而是通过资金冻结机制，为后续可能发生的清算预留资金；账本上体现为用户可用负债向用户冻结负债的重分类

com.cherryfi.card.CardController.authorize
com.cherryfi.funds.FundsService.hold

[卡授权](卡业务/卡授权.md)

## 撤销授权

授权撤销：释放全部剩余冻结
[卡取消授权](卡业务/卡取消授权.md)   
com.cherryfi.card.CardController.reversal
com.cherryfi.funds.FundsService.release


## 清算


[卡清算](卡业务/卡清算.md)  

清算：消耗冻结资金、按费用承担方拆分记账，可按需释放剩余冻结金额。
    

 * 账单币种金额为清算本金（应付卡组织），交易币种与账单币种不一致时按汇率折算。
 * 费用按承担方分别处理：持卡人承担的费用与本金一起消耗冻结资金并确认收入；
 * 平台承担的处理商/卡组织费用确认 5003 支出并计入 2004 应付；交换费确认 1102 应收与 4005 收入

com.cherryfi.card.CardController.clearing
com.cherryfi.card.CardService.clearing(java.lang.String, java.lang.String, java.lang.String, java.math.BigDecimal, boolean)

com.cherryfi.card.CardService.feeLedgerLines
com.cherryfi.funds.FundsService.commitWithFee   
com.cherryfi.funds.FundsService.release



## 退款

[卡退款](卡业务/卡退款.md)

卡退款：向用户可用余额回补资金，累计退款不得超过已清算金额。
com.cherryfi.card.CardService.refund(java.lang.String, java.math.BigDecimal, java.lang.String, java.lang.String)
com.cherryfi.funds.FundsService.credit

## 卡结算批次、结算指令、结算完成（净额交割）

### 卡结算批次

[卡批次结算](卡业务/卡批次结算.md)

按维度归集未结算清算，生成结算批次与明细。
费用已在清算阶段按经济实质确认，批次只做汇总与净额：
净额 = 清算本金 + 处理商费用 + 卡组织费用 − 交换费应收。</p>
com.cherryfi.card.CardSettlementController.createBatch

### 结算指令
[卡结算指令](卡业务/卡结算指令.md)
生成结算指令，金额默认取批次净额
com.cherryfi.card.CardSettlementController.instruct

[卡结算指令单独存在的原因](卡业务/卡结算指令单独存在的原因.md)
**卡结算指令单独存在，是因为“算出应该支付多少钱”和“真正把钱支付出去”是两个不同的业务过程**


### 结算完成（净额交割）

[卡完成结算](卡业务/卡完成结算.md) 
确认结算完成：冲销 2004 应付、扣减银行存款 1001，并确认卡组织费用 5003
com.cherryfi.card.CardSettlementController.complete

**当前的卡结算流程本质上是 Mock 结算：通过内部调用 complete() 模拟银行转账成功，并同步完成本地账务处理**

## 拒付/争议创建与结案

### 创建拒付/争议记录

创建拒付/争议记录，金额不得超过已清算金额
com.cherryfi.card.CardSettlementController.createDispute



从国际支付平台架构角度，建议进一步把拒付拆成三个相互关联但独立的业务对象：
1. Dispute：争议生命周期、处理商编号、举证和判定。
2. Dispute Financial Event：银行扣款、用户追偿、平台损失、费用等资金事件。
3. Ledger Posting：最终确认的会计分录。

### 争议结案
争议结案：LOST 时从用户可用余额追偿并补回银行存款，WON 仅关闭
com.cherryfi.card.CardSettlementController.resolveDispute


# 平台内部资金调拨

[平台内部资金调拨](./平台内部资金调拨.md)     
[平台资金账户的余额子账](./平台资金账户的余额子账.md)     
[Treasury的核心定位](Treasury的核心定位.md)    

com.cherryfi.treasury.TreasuryController.createSettlement
com.cherryfi.treasury.TreasuryController.completeSettlement

# 对账

[当前对账存在的问题](对账/当前对账存在的问题.md)  
[海量及实时业务系统下如何对账](对账/海量及实时业务系统下如何对账.md)   
com.cherryfi.reconciliation.ReconciliationController.create
com.cherryfi.reconciliation.ReconciliationController.run


## 明细账余额快照与分录汇总核对
com.cherryfi.reconciliation.ReconciliationService.checkLedgerBalance
[对账-账本余额](对账/对账-账本余额.md) 

##  已过账交易与分录存在性核对
com.cherryfi.reconciliation.ReconciliationService.checkTransactionEntry

[已过账交易与分录存在性核对](对账/对账-已过账交易与分录存在性核对.md)  

## 资金账户余额与用户负债科目核对

com.cherryfi.reconciliation.ReconciliationService.checkAccountLedger
[对账-资金账户余额与用户负债科目核对](对账/对账-资金账户余额与用户负债科目核对.md)  


## 业务单据与账务分录一致性核对
com.cherryfi.reconciliation.ReconciliationService#checkBusinessLedger
[](对账/对账-业务单据与账务分录一致性核对.md)  


##  外部银行流水匹配核对
com.cherryfi.reconciliation.ReconciliationService.checkUnmatchedExternal
[外部银行流水匹配核对](对账/对账-外部银行流水匹配核对.md)


## 链上地址余额与链上钱包资产核对

com.cherryfi.reconciliation.ReconciliationService.checkChainBalance
[链上地址余额与链上钱包资产核对](对账/对账-链上地址余额与链上钱包资产核对.md)

## 总账与明细账勾稽核对

com.cherryfi.reconciliation.ReconciliationService.checkGeneralLedger
[总账与明细账勾稽核对](对账/对账-总账与明细账勾稽核对.md)


## 借贷发生额试算平衡核对
com.cherryfi.reconciliation.ReconciliationService.checkTrialBalance
[借贷发生额试算平衡核对](对账/对账-借贷发生额试算平衡核对.md)

## 商户待结算负债与扫码收款核对
com.cherryfi.reconciliation.ReconciliationService.checkMerchantPayable
[商户待结算负债与扫码收款核对](对账/对账-商户待结算负债与扫码收款核对.md)


## 卡清算费用与结算批次勾稽核对
com.cherryfi.reconciliation.ReconciliationService.checkCardSettlement
[卡清算费用与结算批次勾稽核对](对账/对账-卡清算费用与结算批次勾稽核对.md)




