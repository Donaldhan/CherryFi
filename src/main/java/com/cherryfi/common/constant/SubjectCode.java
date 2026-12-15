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
 *
 * <p>{@link #normalSide()} 是科目的正常余额方向，与 {@code ledger_subject.normal_side} 同源：
 * 资产与费用类为借方，负债与收入类为贷方。它用于 Java 侧推导余额正负与“确认收入/费用”的分录方向；
 * 但不适用于冲正、退费等反向场景，那些场景必须由调用方显式指定借贷方向。</p>
 */
public enum SubjectCode implements CodedEnum {

    BANK_DEPOSIT("1001", Scope.PLATFORM, EntryType.DEBIT),
    CHAIN_WALLET_ASSET("1002", Scope.PLATFORM, EntryType.DEBIT),
    PAYMENT_RECEIVABLE("1101", Scope.PLATFORM, EntryType.DEBIT),
    CARD_SCHEME_RECEIVABLE("1102", Scope.PLATFORM, EntryType.DEBIT),
    EXCHANGE_INVENTORY("1301", Scope.PLATFORM, EntryType.DEBIT),
    USER_AVAILABLE_LIABILITY("2001", Scope.USER, EntryType.CREDIT),
    MERCHANT_PAYABLE("2002", Scope.MERCHANT, EntryType.CREDIT),
    USER_FROZEN_LIABILITY("2003", Scope.USER, EntryType.CREDIT),
    CARD_SCHEME_PAYABLE("2004", Scope.PLATFORM, EntryType.CREDIT),
    REFUND_PAYABLE("2101", Scope.PLATFORM, EntryType.CREDIT),
    EXCHANGE_CLEARING_PAYABLE("2301", Scope.PLATFORM, EntryType.CREDIT),
    EXCHANGE_REVENUE("4001", Scope.PLATFORM, EntryType.CREDIT),
    WITHDRAWAL_FEE_REVENUE("4002", Scope.PLATFORM, EntryType.CREDIT),
    MERCHANT_FEE_REVENUE("4003", Scope.PLATFORM, EntryType.CREDIT),
    CARD_TRANSACTION_FEE_REVENUE("4004", Scope.PLATFORM, EntryType.CREDIT),
    INTERCHANGE_REVENUE("4005", Scope.PLATFORM, EntryType.CREDIT),
    CARD_FX_SPREAD_REVENUE("4006", Scope.PLATFORM, EntryType.CREDIT),
    PAYMENT_FEE_EXPENSE("5001", Scope.PLATFORM, EntryType.DEBIT),
    CHAIN_NETWORK_FEE("5002", Scope.PLATFORM, EntryType.DEBIT),
    CARD_SCHEME_FEE_EXPENSE("5003", Scope.PLATFORM, EntryType.DEBIT);

    /** 科目持有主体口径。 */
    public enum Scope {
        USER,
        MERCHANT,
        PLATFORM
    }

    private final String code;
    private final Scope scope;
    private final EntryType normalSide;

    SubjectCode(String code, Scope scope, EntryType normalSide) {
        this.code = code;
        this.scope = scope;
        this.normalSide = normalSide;
    }

    @Override
    public String code() {
        return code;
    }

    public Scope scope() {
        return scope;
    }

    /**
     * 正常余额方向，对应 {@code ledger_subject.normal_side}。
     */
    public EntryType normalSide() {
        return normalSide;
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