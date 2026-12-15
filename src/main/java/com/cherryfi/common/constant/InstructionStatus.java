package com.cherryfi.common.constant;

/**
 * 卡结算指令状态，对应 {@code card_settlement_instruction.status}。
 */
public enum InstructionStatus implements CodedEnum {

    CREATED("CREATED"),
    SENT("SENT"),
    CONFIRMED("CONFIRMED"),
    FAILED("FAILED");

    private final String code;

    InstructionStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
