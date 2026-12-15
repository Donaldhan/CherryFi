package com.cherryfi.common.constant;

/**
 * 幂等键前缀，统一以冒号结尾，业务键直接拼接在后。
 */
public enum IdempotencyKeyPrefix implements CodedEnum {

    CHAIN_DEPOSIT("CHAIN-DEP:"),
    CHAIN_WITHDRAWAL_HOLD("CHAIN-WD-HOLD:"),
    CHAIN_WITHDRAWAL_COMMIT("CHAIN-WD-COMMIT:"),
    CHAIN_WITHDRAWAL_GAS("CHAIN-WD-GAS:"),
    CHAIN_WITHDRAWAL_RELEASE("CHAIN-WD-RELEASE:"),
    CHAIN_SWEEP_GAS("CHAIN-SWEEP-GAS:"),
    QR_PAYMENT("QR-PAY:"),
    PAYMENT_DEPOSIT("PAY-DEP:"),
    PAYMENT_WITHDRAWAL_HOLD("PAY-WD-HOLD:"),
    PAYMENT_WITHDRAWAL_COMMIT("PAY-WD-COMMIT:"),
    PAYMENT_WITHDRAWAL_RELEASE("PAY-WD-RELEASE:"),
    PAYMENT_REFUND("PAY-REF-LEDGER:"),
    CARD_HOLD("CARD-HOLD:"),
    CARD_AUTHORIZATION("CARD-AUTH:"),
    CARD_CLEAR("CARD-CLEAR:"),
    CARD_RELEASE("CARD-REL:"),
    CARD_REFUND("CARD-REF-LEDGER:"),
    CARD_REVERSAL("CARD-REV:"),
    CARD_SETTLEMENT("CARD-SETTLE:"),
    CARD_SETTLEMENT_FEE("CARD-SETTLE-FEE:"),
    CARD_DISPUTE("CARD-DISPUTE:"),
    CARD_EVENT("EVT:");

    /** 账务交易幂等键后缀，由业务幂等键拼接。 */
    public static final String LEDGER_SUFFIX = "-LEDGER";

    private final String code;

    IdempotencyKeyPrefix(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
