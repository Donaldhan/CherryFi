
* 当前用户冻结和释放的操作都会进账本，这在实际业务中是合理的，因为冻结和释放都是资金状态的变更，需要记录在账本中；但在大体量用户下，平凡的冻结和解冻会给账本造成压力，建议冻结扣减后，再进入账本；

[账务账户建模的核心](./账务账户建模的核心.md) 

# 入金

## 法币入金
创建法币/数字资产入金订单：/payments/deposits
确认入金：/payments/{paymentNo}/confirm，实际业务与入账一致；

[法币入金](./法币入金.md)

## 链上充值
模拟链上入金：/custody/deposits/mock

[链上充值链路](./链上充值链路.md)

### 归集

[//]: # (TODO)

## 模拟入金
入账：/funds/credits   
[入账链路](./入账链路.md)  


## 内部转账

[//]: # (TODO)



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



# 二维码支付



# 退款


# 发卡





