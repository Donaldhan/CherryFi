package com.cherryfi.common.constant;

/**
 * 业务事件类型，对应 {@code ledger_transaction.business_event_type}。
 */
public enum BusinessEventType implements CodedEnum {

    HOLD("HOLD"),
    RELEASE("RELEASE"),
    COMMIT("COMMIT"),
    POST("POST"),
    GAS_FEE("GAS_FEE");

    private final String code;

    BusinessEventType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
