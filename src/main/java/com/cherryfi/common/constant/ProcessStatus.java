package com.cherryfi.common.constant;

/**
 * 事件处理状态，对应 {@code payment_channel_event.process_status}。
 */
public enum ProcessStatus implements CodedEnum {

    PROCESSED("PROCESSED"),
    PENDING("PENDING");

    private final String code;

    ProcessStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
