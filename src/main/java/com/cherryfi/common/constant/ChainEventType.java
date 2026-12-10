package com.cherryfi.common.constant;

/**
 * 链上事件类型，对应 {@code blockchain_event.event_type}。
 */
public enum ChainEventType implements CodedEnum {

    TOKEN_TRANSFER("TOKEN_TRANSFER"),
    NATIVE_TRANSFER("NATIVE_TRANSFER");

    private final String code;

    ChainEventType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
