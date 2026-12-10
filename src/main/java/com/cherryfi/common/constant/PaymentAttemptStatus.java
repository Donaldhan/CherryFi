package com.cherryfi.common.constant;

/**
 * 支付渠道尝试状态，对应 {@code payment_attempt.status}。
 */
public enum PaymentAttemptStatus implements CodedEnum {

    ACCEPTED("ACCEPTED"),
    SUCCEEDED("SUCCEEDED"),
    FAILED("FAILED");

    private final String code;

    PaymentAttemptStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
