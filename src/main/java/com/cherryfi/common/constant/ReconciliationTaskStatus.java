package com.cherryfi.common.constant;

/**
 * 对账任务状态，对应 {@code reconciliation_task.status}。
 */
public enum ReconciliationTaskStatus implements CodedEnum {

    CREATED("CREATED"),
    RUNNING("RUNNING"),
    COMPLETED("COMPLETED");

    private final String code;

    ReconciliationTaskStatus(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
