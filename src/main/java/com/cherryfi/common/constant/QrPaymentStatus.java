package com.cherryfi.common.constant;

/**
 * 稳定币扫码支付单状态，对应 {@code qr_payment_order.status}。
 */
public enum QrPaymentStatus implements CodedEnum {

    CREATED("CREATED"),
    PAID("PAID");

    private final String code;

    QrPaymentStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
