package com.cherryfi.common.constant;

/**
 * 结算单状态，对应 {@code settlement_order.status}。
 */
public enum SettlementStatus implements CodedEnum {

    CREATED("CREATED"),
    SETTLED("SETTLED");

    private final String code;

    SettlementStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
