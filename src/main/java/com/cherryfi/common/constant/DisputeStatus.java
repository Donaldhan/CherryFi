package com.cherryfi.common.constant;

/**
 * 卡争议状态，对应 {@code card_dispute.status}。
 */
public enum DisputeStatus implements CodedEnum {

    OPEN("OPEN"),
    WON("WON"),
    LOST("LOST");

    private final String code;

    DisputeStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
