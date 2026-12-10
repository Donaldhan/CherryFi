package com.cherryfi.common.constant;

import java.util.Set;

/**
 * 平台支持的稳定币代码（扫码支付收单范围）。
 */
public enum Stablecoin implements CodedEnum {

    USDT("USDT"),
    USDC("USDC");

    private static final Set<String> CODES = Set.of(USDT.code, USDC.code);

    private final String code;

    Stablecoin(String code) {
        this.code = code;
    }

    @Override
    public String code() {
        return code;
    }

    public static boolean supports(String assetCode) {
        return assetCode != null && CODES.contains(assetCode);
    }
}
