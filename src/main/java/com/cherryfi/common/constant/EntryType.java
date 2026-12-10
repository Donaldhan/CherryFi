package com.cherryfi.common.constant;

/**
 * 账务分录方向，同时用于 {@code ledger_entry.entry_type} 与 {@code ledger_subject.normal_side}。
 */
public enum EntryType implements CodedEnum {

    DEBIT("DEBIT"),
    CREDIT("CREDIT");

    private final String code;

    EntryType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }

    public boolean isDebit() {
        return this == DEBIT;
    }
}
