package com.cherryfi.common.constant;

/**
 * 支付订单方向，对应 {@code payment_order.direction}。
 */
public enum PaymentDirection implements CodedEnum {

    INBOUND("INBOUND"),
    OUTBOUND("OUTBOUND");

    private final String code;

    PaymentDirection(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
