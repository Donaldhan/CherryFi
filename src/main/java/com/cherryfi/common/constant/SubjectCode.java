package com.cherryfi.common.constant;

/**
 * 会计科目编号。
 *
 * <p>权威数据仍来自 {@code ledger_subject} 表，本枚举只收敛 Java 代码中的科目字面量。
 * 编号含义见 README「常量字典」。</p>
 */
public enum SubjectCode implements CodedEnum {

    BANK_DEPOSIT("1001"),
    CHAIN_WALLET_ASSET("1002"),
    PAYMENT_RECEIVABLE("1101"),
    CARD_SCHEME_RECEIVABLE("1102"),
    USER_AVAILABLE_LIABILITY("2001"),
    MERCHANT_PAYABLE("2002"),
    USER_FROZEN_LIABILITY("2003"),
    CARD_SCHEME_PAYABLE("2004"),
    EXCHANGE_REVENUE("4001"),
    WITHDRAWAL_FEE_REVENUE("4002"),
    MERCHANT_FEE_REVENUE("4003"),
    CARD_TRANSACTION_FEE_REVENUE("4004"),
    INTERCHANGE_REVENUE("4005"),
    PAYMENT_FEE_EXPENSE("5001"),
    CHAIN_NETWORK_FEE("5002"),
    CARD_SCHEME_FEE_EXPENSE("5003");

    private final String code;

    SubjectCode(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
