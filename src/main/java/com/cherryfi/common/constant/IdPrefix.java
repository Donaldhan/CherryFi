package com.cherryfi.common.constant;

/**
 * 业务编号前缀，供 {@code IdGen.no(prefix)} 使用。
 */
public enum IdPrefix implements CodedEnum {

    ACCOUNT("ACC"),
    HOLD("HOLD"),
    FUNDS_OPERATION("FOP"),
    TRANSFER("TRF"),
    CHAIN_DEPOSIT("CHD"),
    CHAIN_WITHDRAWAL("CWD"),
    QR_PAYMENT("QRP"),
    PAYMENT("PAY"),
    PAYMENT_ATTEMPT("ATT"),
    PAYMENT_REQUEST("REQ"),
    REFUND("REF"),
    CARD("CARD"),
    CARD_ACCOUNT("CA"),
    CARD_AUTHORIZATION("AUTH"),
    CARD_CLEARING("CLR"),
    CARD_REFUND("CRF"),
    CARD_SETTLEMENT_BATCH("CSB"),
    CARD_SETTLEMENT_INSTRUCTION("CSI"),
    CARD_DISPUTE("DSP"),
    LEDGER_TRANSACTION("LTX"),
    RECONCILIATION_TASK("RCN"),
    DIFFERENCE("DIF"),
    SETTLEMENT("SET"),
    SNAPSHOT("SNAP"),
    EVENT("EVT");

    private final String code;

    IdPrefix(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
