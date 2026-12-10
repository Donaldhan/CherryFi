package com.cherryfi.common.constant;

/**
 * 平台链上地址用途，对应 {@code wallet_address.address_type} 与 {@code wallet.wallet_type}。
 */
public enum WalletAddressType implements CodedEnum {

    DEPOSIT("DEPOSIT"),
    SWEEP("SWEEP");

    private final String code;

    WalletAddressType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
