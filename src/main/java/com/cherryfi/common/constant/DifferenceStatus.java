package com.cherryfi.common.constant;

/**
 * 对账差异状态，对应 {@code reconciliation_difference.status}。
 */
public enum DifferenceStatus implements CodedEnum {

    DETECTED("DETECTED");

    private final String code;

    DifferenceStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
