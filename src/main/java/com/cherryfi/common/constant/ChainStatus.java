package com.cherryfi.common.constant;

/**
 * 链上交易/事件确认状态，对应 {@code blockchain_transaction.status} 与
 * {@code blockchain_event.confirmation_status}。
 */
public enum ChainStatus implements CodedEnum {

    CONFIRMED("CONFIRMED");

    private final String code;

    ChainStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
