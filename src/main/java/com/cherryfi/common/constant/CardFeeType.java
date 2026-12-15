package com.cherryfi.common.constant;

/**
 * 卡清算费用类型，对应 {@code card_clearing_fee.fee_type}。
 *
 * <p>每种费用类型固定三件事：谁承担、谁收取、对应哪个会计科目以及资金从哪来，
 * 从而保证清算阶段可以按费用明细直接生成分录，不需要在结算阶段重新推导。</p>
 *
 * <ul>
 *   <li>{@code USER_HOLD}：持卡人承担，随冻结资金扣收并确认平台收入；</li>
 *   <li>{@code PLATFORM_EXPENSE}：平台承担，确认费用支出并增加卡组织/处理商应付；</li>
 *   <li>{@code SCHEME_RECEIVABLE}：卡组织应付平台，确认卡组织应收与交换费收入。</li>
 * </ul>
 */
public enum CardFeeType implements CodedEnum {

    CARDHOLDER_FEE("CARDHOLDER_FEE", "USER", "PLATFORM", SubjectCode.CARD_TRANSACTION_FEE_REVENUE.code(), Source.USER_HOLD),
    FX_SPREAD("FX_SPREAD", "USER", "PLATFORM", SubjectCode.CARD_FX_SPREAD_REVENUE.code(), Source.USER_HOLD),
    PROCESSOR_FEE("PROCESSOR_FEE", "PLATFORM", "PROCESSOR", SubjectCode.CARD_SCHEME_FEE_EXPENSE.code(), Source.PLATFORM_EXPENSE),
    SCHEME_FEE("SCHEME_FEE", "PLATFORM", "SCHEME", SubjectCode.CARD_SCHEME_FEE_EXPENSE.code(), Source.PLATFORM_EXPENSE),
    INTERCHANGE("INTERCHANGE", "SCHEME", "PLATFORM", SubjectCode.INTERCHANGE_REVENUE.code(), Source.SCHEME_RECEIVABLE);

    /** 费用资金的账务来源，决定清算时的分录方向。 */
    public enum Source {
        USER_HOLD,
        PLATFORM_EXPENSE,
        SCHEME_RECEIVABLE
    }

    private final String code;
    private final String payer;
    private final String bearer;
    private final String subjectCode;
    private final Source source;

    CardFeeType(String code, String payer, String bearer, String subjectCode, Source source) {
        this.code = code;
        this.payer = payer;
        this.bearer = bearer;
        this.subjectCode = subjectCode;
        this.source = source;
    }

    @Override
    public String code() {
        return code;
    }

    public String payer() {
        return payer;
    }

    public String bearer() {
        return bearer;
    }

    public String subjectCode() {
        return subjectCode;
    }

    public Source source() {
        return source;
    }

    /**
     * 该费用科目在清算分录中的方向：平台承担的费用记借方，其余收入/应收记贷方。
     */
    public String direction() {
        return source == Source.PLATFORM_EXPENSE ? EntryType.DEBIT.code() : EntryType.CREDIT.code();
    }

    /**
     * 按编码查找费用类型，未知编码返回 {@code null} 由调用方给出业务错误码。
     */
    public static CardFeeType of(String code) {
        for (CardFeeType type : values()) {
            if (type.code.equalsIgnoreCase(code)) {
                return type;
            }
        }
        return null;
    }
}