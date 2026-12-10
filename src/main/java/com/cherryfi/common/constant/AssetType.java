package com.cherryfi.common.constant;

/**
 * 资产类型，对应 {@code asset_master.asset_type}。
 */
public enum AssetType implements CodedEnum {

    CRYPTO("CRYPTO"),
    FIAT("FIAT");

    private final String code;

    AssetType(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }
}
