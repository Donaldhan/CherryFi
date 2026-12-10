package com.cherryfi.common.constant;

/**
 * 账务账户类型，对应 {@code ledger_account.account_type}。
 *
 * <p>平台科目账户类型形如 {@code PLATFORM_1002}，由 {@link #PLATFORM_PREFIX} 拼接科目编号生成。</p>
 */
public enum LedgerAccountType implements CodedEnum {

    USER_AVAILABLE_LIABILITY("USER_AVAILABLE_LIABILITY"),
    USER_FROZEN_LIABILITY("USER_FROZEN_LIABILITY"),
    MERCHANT_PAYABLE("MERCHANT_PAYABLE");

    public static final String PLATFORM_PREFIX = "PLATFORM_";

    private final String code;

    LedgerAccountType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }

    public static String platform(SubjectCode subject) {
        return PLATFORM_PREFIX + subject.code();
    }
}
