package com.cherryfi.common.constant;

/**
 * 冻结单状态，对应 {@code account_hold.status}。
 */
public enum HoldStatus implements CodedEnum {

    ACTIVE("ACTIVE"),
    PARTIALLY_RELEASED("PARTIALLY_RELEASED"),
    RELEASED("RELEASED"),
    PARTIALLY_CONSUMED("PARTIALLY_CONSUMED"),
    CONSUMED("CONSUMED");

    private final String code;

    HoldStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
