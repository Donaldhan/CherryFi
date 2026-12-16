package com.cherryfi.common.constant;

/**
 * 对账任务类型，对应 {@code reconciliation_task.task_type} 与创建任务入参。
 *
 * <p>{@link #description()} 是该检查项的中文口径说明，仅用于日志、排障与文档展示，
 * 不参与任务创建与执行判断；语义与 README「对账」一节逐项对应。</p>
 */
public enum ReconciliationTaskType implements CodedEnum {

    LEDGER_BALANCE("LEDGER_BALANCE", "明细账余额快照与分录汇总核对"),
    TX_ENTRY("TX_ENTRY", "已过账交易与分录存在性核对"),
    ACCOUNT_LEDGER("ACCOUNT_LEDGER", "资金账户余额与用户负债科目核对"),
    BUSINESS_LEDGER("BUSINESS_LEDGER", "业务单据与账务分录一致性核对"),
    BANK("BANK", "外部银行流水匹配核对"),
    CHAIN("CHAIN", "链上地址余额与链上钱包资产核对"),
    GL_DETAIL("GL_DETAIL", "总账与明细账勾稽核对"),
    TRIAL_BALANCE("TRIAL_BALANCE", "借贷发生额试算平衡核对"),
    MERCHANT_PAYABLE("MERCHANT_PAYABLE", "商户待结算负债与扫码收款核对"),
    CARD_SETTLEMENT("CARD_SETTLEMENT", "卡清算费用与结算批次勾稽核对"),
    ALL("ALL", "全量执行全部检查");

    private final String code;
    private final String description;

    ReconciliationTaskType(String code, String description) {
        this.code = code;
        this.description = description;
    }

    @Override
    public String code() {
        return code;
    }

    /**
     * 检查项中文说明，仅用于展示。
     */
    public String description() {
        return description;
    }

    public static boolean supports(String type) {
        for (ReconciliationTaskType value : values()) {
            if (value.code.equals(type)) {
                return true;
            }
        }
        return false;
    }
}