package com.cherryfi.common.constant;

/**
 * 账户状态，对应 {@code account.status} 与 {@code account_asset.status}。
 */
public enum AccountStatus implements CodedEnum {

    ACTIVE("ACTIVE"),
    FROZEN("FROZEN"),
    CLOSED("CLOSED");

    private final String code;

    AccountStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
