package com.cherryfi.common.constant;

/**
 * 卡授权事件类型，对应 {@code card_authorization_event.event_type}。
 */
public enum CardEventType implements CodedEnum {

    INITIAL_AUTHORIZATION("INITIAL_AUTHORIZATION"),
    CAPTURE("CAPTURE"),
    FULL_REVERSAL("FULL_REVERSAL");

    private final String code;

    CardEventType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
