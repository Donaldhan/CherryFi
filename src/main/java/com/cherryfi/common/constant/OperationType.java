package com.cherryfi.common.constant;

/**
 * 资金操作类型，对应 {@code funds_operation.operation_type}。
 */
public enum OperationType implements CodedEnum {

    HOLD("HOLD"),
    RELEASE("RELEASE"),
    COMMIT("COMMIT"),
    CREDIT("CREDIT"),
    DEBIT("DEBIT"),
    TRANSFER("TRANSFER"),
    REVERSAL("REVERSAL");

    private final String code;

    OperationType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
