package com.cherryfi.common.constant;

/**
 * 账务交易状态，对应 {@code ledger_transaction.transaction_status}。
 */
public enum LedgerTransactionStatus implements CodedEnum {

    POSTED("POSTED"),
    REVERSED("REVERSED");

    private final String code;

    LedgerTransactionStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
