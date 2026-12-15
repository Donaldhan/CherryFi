package com.cherryfi.common.constant;

/**
 * 业务类型，对应 {@code ledger_transaction.business_type} 与 {@code funds_operation.business_type}。
 */
public enum BusinessType implements CodedEnum {

    CHAIN_DEPOSIT("CHAIN_DEPOSIT"),
    CHAIN_WITHDRAWAL("CHAIN_WITHDRAWAL"),
    CHAIN_WITHDRAWAL_GAS("CHAIN_WITHDRAWAL_GAS"),
    CHAIN_SWEEP_GAS("CHAIN_SWEEP_GAS"),
    INTERNAL_TRANSFER("INTERNAL_TRANSFER"),
    FUNDING_TO_TRADING("FUNDING_TO_TRADING"),
    TRADING_TO_FUNDING("TRADING_TO_FUNDING"),
    QR_PAYMENT("QR_PAYMENT"),
    CARD_AUTHORIZATION("CARD_AUTHORIZATION"),
    CARD_CLEARING("CARD_CLEARING"),
    CARD_REFUND("CARD_REFUND"),
    CARD_SETTLEMENT("CARD_SETTLEMENT"),
    CARD_DISPUTE("CARD_DISPUTE"),
    PAYMENT_DEPOSIT("PAYMENT_DEPOSIT"),
    PAYMENT_WITHDRAWAL("PAYMENT_WITHDRAWAL"),
    PAYMENT_REFUND("PAYMENT_REFUND");

    private final String code;

    BusinessType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
