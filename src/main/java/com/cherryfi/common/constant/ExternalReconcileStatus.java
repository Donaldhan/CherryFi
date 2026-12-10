package com.cherryfi.common.constant;

/**
 * 外部流水对账状态，对应 {@code external_transaction.reconcile_status}。
 */
public enum ExternalReconcileStatus implements CodedEnum {

    MATCHED("MATCHED"),
    PENDING("PENDING");

    private final String code;

    ExternalReconcileStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
