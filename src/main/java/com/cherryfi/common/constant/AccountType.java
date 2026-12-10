package com.cherryfi.common.constant;

/**
 * 账户类型，对应 {@code account.account_type}。
 */
public enum AccountType implements CodedEnum {

    FUNDING("FUNDING"),
    TRADING("TRADING"),
    UNIFIED_TRADING("UNIFIED_TRADING");

    private final String code;

    AccountType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
