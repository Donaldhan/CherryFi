package com.cherryfi.common.constant;

/**
 * 账务影响标识，用于接口返回（如归集不产生分录时返回 NONE）。
 */
public enum LedgerImpact implements CodedEnum {

    NONE("NONE"),
    POSTED("POSTED");

    private final String code;

    LedgerImpact(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
