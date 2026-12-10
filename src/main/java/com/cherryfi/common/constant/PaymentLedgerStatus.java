package com.cherryfi.common.constant;

/**
 * 支付订单账务状态，对应 {@code payment_order.ledger_status}。
 */
public enum PaymentLedgerStatus implements CodedEnum {

    NOT_POSTED("NOT_POSTED"),
    PENDING("PENDING"),
    POSTED("POSTED"),
    RELEASED("RELEASED");

    private final String code;

    PaymentLedgerStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
