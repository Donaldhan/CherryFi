package com.cherryfi.common.constant;

/**
 * 接口层默认值，避免 Controller 中散落魔法字符串。
 */
public final class DefaultValue {

    public static final String LEGAL_ENTITY = "US_ENTITY";
    public static final String CARD_CURRENCY = "USD";
    public static final String CHANNEL_ACH_INBOUND = "ACH_INBOUND";
    public static final String CHANNEL_WIRE_OUTBOUND = "WIRE_OUTBOUND";

    private DefaultValue() {
    }
}
