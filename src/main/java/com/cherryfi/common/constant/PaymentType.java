package com.cherryfi.common.constant;

/**
 * 支付订单业务类型，对应 {@code payment_order.payment_type}。
 */
public enum PaymentType implements CodedEnum {

    CRYPTO_DEPOSIT("CRYPTO_DEPOSIT"),
    FIAT_DEPOSIT("FIAT_DEPOSIT"),
    CRYPTO_WITHDRAWAL("CRYPTO_WITHDRAWAL"),
    FIAT_WITHDRAWAL("FIAT_WITHDRAWAL");

    private final String code;

    PaymentType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
