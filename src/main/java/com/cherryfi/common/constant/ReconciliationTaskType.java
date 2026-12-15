package com.cherryfi.common.constant;

/**
 * 对账任务类型，对应 {@code reconciliation_task.task_type} 与创建任务入参。
 */
public enum ReconciliationTaskType implements CodedEnum {

    LEDGER_BALANCE("LEDGER_BALANCE"),
    TX_ENTRY("TX_ENTRY"),
    ACCOUNT_LEDGER("ACCOUNT_LEDGER"),
    BUSINESS_LEDGER("BUSINESS_LEDGER"),
    BANK("BANK"),
    CHAIN("CHAIN"),
    GL_DETAIL("GL_DETAIL"),
    TRIAL_BALANCE("TRIAL_BALANCE"),
    MERCHANT_PAYABLE("MERCHANT_PAYABLE"),
    CARD_SETTLEMENT("CARD_SETTLEMENT"),
    ALL("ALL");

    private final String code;

    ReconciliationTaskType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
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
