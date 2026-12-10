package com.cherryfi.common.constant;

/**
 * 持有人类型，对应 {@code account.holder_type} 与 {@code ledger_account.owner_type}。
 */
public enum HolderType implements CodedEnum {

    USER("USER"),
    ORGANIZATION("ORGANIZATION"),
    MERCHANT("MERCHANT"),
    PLATFORM("PLATFORM");

    private final String code;

    HolderType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
