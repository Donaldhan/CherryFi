package com.cherryfi.common.constant;

/**
 * 卡争议类型，对应 {@code card_dispute.type}。
 */
public enum DisputeType implements CodedEnum {

    CHARGEBACK("CHARGEBACK"),
    RETRIEVAL("RETRIEVAL");

    private final String code;

    DisputeType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
