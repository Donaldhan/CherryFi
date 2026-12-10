package com.cherryfi.common.constant;

/**
 * 支付订单状态，对应 {@code payment_order.status}。
 */
public enum PaymentStatus implements CodedEnum {

    READY("READY"),
    PROCESSING("PROCESSING"),
    RISK_PENDING("RISK_PENDING"),
    SUCCEEDED("SUCCEEDED"),
    FAILED("FAILED"),
    RETURNED("RETURNED");

    private final String code;

    PaymentStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
