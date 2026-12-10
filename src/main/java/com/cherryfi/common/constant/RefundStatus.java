package com.cherryfi.common.constant;

/**
 * 退款单状态，对应 {@code refund_order.status} 与 {@code card_refund.status}。
 */
public enum RefundStatus implements CodedEnum {

    PROCESSING("PROCESSING"),
    SUCCEEDED("SUCCEEDED"),
    FAILED("FAILED");

    private final String code;

    RefundStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
