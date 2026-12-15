package com.cherryfi.common.constant;

/**
 * 会计科目编号。
 *
 * <p>权威数据仍来自 {@code ledger_subject} 表，本枚举只收敛 Java 代码中的科目字面量。
 * 编号含义见 README「常量字典」。</p>
 *
 * <p>{@link Scope} 描述科目的持有主体口径，决定明细账户按谁开立：</p>
 * <ul>
 *   <li>{@link Scope#USER}：用户科目，只能按用户开立明细账户（2001、2003）；</li>
 *   <li>{@link Scope#MERCHANT}：商户科目，只能按商户开立明细账户（2002）；</li>
 *   <li>{@link Scope#PLATFORM}：平台科目，只能开立平台明细账户（{@code PLATFORM_<科目号>}）。</li>
 * </ul>
 * <p>平台账户不得持有用户或商户科目，{@code FundsService} 在开立平台账户时按此校验。</p>
 */
public enum SubjectCode implements CodedEnum {

    BANK_DEPOSIT("1001", Scope.PLATFORM),
    CHAIN_WALLET_ASSET("1002", Scope.PLATFORM),
    PAYMENT_RECEIVABLE("1101", Scope.PLATFORM),
    CARD_SCHEME_RECEIVABLE("1102", Scope.PLATFORM),
    EXCHANGE_INVENTORY("1301", Scope.PLATFORM),
    USER_AVAILABLE_LIABILITY("2001", Scope.USER),
    MERCHANT_PAYABLE("2002", Scope.MERCHANT),
    USER_FROZEN_LIABILITY("2003", Scope.USER),
    CARD_SCHEME_PAYABLE("2004", Scope.PLATFORM),
    REFUND_PAYABLE("2101", Scope.PLATFORM),
    EXCHANGE_CLEARING_PAYABLE("2301", Scope.PLATFORM),
    EXCHANGE_REVENUE("4001", Scope.PLATFORM),
    WITHDRAWAL_FEE_REVENUE("4002", Scope.PLATFORM),
    MERCHANT_FEE_REVENUE("4003", Scope.PLATFORM),
    CARD_TRANSACTION_FEE_REVENUE("4004", Scope.PLATFORM),
    INTERCHANGE_REVENUE("4005", Scope.PLATFORM),
    CARD_FX_SPREAD_REVENUE("4006", Scope.PLATFORM),
    PAYMENT_FEE_EXPENSE("5001", Scope.PLATFORM),
    CHAIN_NETWORK_FEE("5002", Scope.PLATFORM),
    CARD_SCHEME_FEE_EXPENSE("5003", Scope.PLATFORM);

    /** 科目持有主体口径。 */
    public enum Scope {
        USER,
        MERCHANT,
        PLATFORM
    }

    private final String code;
    private final Scope scope;

    SubjectCode(String code, Scope scope) {
        this.code = code;
        this.scope = scope;
    }

    @Override
    public String code() {
        return code;
    }

    public Scope scope() {
        return scope;
    }

    public boolean isPlatform() {
        return scope == Scope.PLATFORM;
    }

    /**
     * 按科目编号查找，未知编号返回 {@code null} 由调用方给出业务错误码。
     */
    public static SubjectCode of(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        for (SubjectCode subject : values()) {
            if (subject.code.equals(code.trim())) {
                return subject;
            }
        }
        return null;
    }
}