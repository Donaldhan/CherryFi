package com.cherryfi.common.constant;

/**
 * 风控结果，对应 {@code payment_order.risk_status} 与 {@code card_authorization.risk_result}。
 */
public enum RiskStatus implements CodedEnum {

    APPROVED("APPROVED"),
    PENDING("PENDING"),
    REJECTED("REJECTED");

    private final String code;

    RiskStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
