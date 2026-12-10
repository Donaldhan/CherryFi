package com.cherryfi.common.constant;

/**
 * 链上提币单状态，对应 {@code withdrawal_order.status}。
 */
public enum WithdrawalStatus implements CodedEnum {

    FROZEN("FROZEN"),
    BROADCASTED("BROADCASTED"),
    CONFIRMED("CONFIRMED"),
    FAILED("FAILED");

    private final String code;

    WithdrawalStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
