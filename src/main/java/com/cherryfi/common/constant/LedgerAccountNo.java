package com.cherryfi.common.constant;

/**
 * 账务账户号生成规则，避免账户号格式散落在各服务中。
 */
public final class LedgerAccountNo {

    private LedgerAccountNo() {
    }

    public static String user(long accountId, long assetId, SubjectCode subject) {
        return "LA-USER-" + accountId + "-" + assetId + "-" + subject.code();
    }

    public static String merchantPayable(long merchantId, String legalEntity, String currency, String network) {
        return "LA-MERCHANT-" + SubjectCode.MERCHANT_PAYABLE.code() + "-" + merchantId + "-" + legalEntity
                + "-" + currency + (network == null || network.isBlank() ? "" : "-" + network);
    }

    public static String platform(SubjectCode subject, String legalEntity, String currency, String network) {
        return platform(subject.code(), legalEntity, currency, network);
    }

    public static String platform(String subjectCode, String legalEntity, String currency, String network) {
        return "LA-PLATFORM-" + subjectCode + "-" + legalEntity + "-" + currency
                + (network == null || network.isBlank() ? "" : "-" + network);
    }
}
