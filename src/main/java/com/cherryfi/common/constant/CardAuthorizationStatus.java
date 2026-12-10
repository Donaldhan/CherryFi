package com.cherryfi.common.constant;

/**
 * 卡授权状态，对应 {@code card_authorization.authorization_status}。
 */
public enum CardAuthorizationStatus implements CodedEnum {

    AUTHORIZED("AUTHORIZED"),
    PARTIALLY_CAPTURED("PARTIALLY_CAPTURED"),
    CLEARED("CLEARED"),
    REVERSED("REVERSED");

    private final String code;

    CardAuthorizationStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
