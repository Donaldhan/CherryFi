package com.cherryfi.common;

import com.cherryfi.common.constant.ErrorCode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 请求参数读取与校验工具。所有金额必须为正数，禁止使用浮点类型。
 */
public final class Req {

    private Req() {
    }

    public static String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "缺少参数: " + key);
        }
        return String.valueOf(v).trim();
    }

    public static String strOr(Map<String, Object> body, String key, String defaultValue) {
        Object v = body.get(key);
        return v == null || String.valueOf(v).isBlank() ? defaultValue : String.valueOf(v).trim();
    }

    public static long lng(Map<String, Object> body, String key) {
        String v = str(body, key);
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "参数非法的数字: " + key);
        }
    }

    public static Long lngOrNull(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            return null;
        }
        return Long.parseLong(String.valueOf(v));
    }

    public static BigDecimal dec(Map<String, Object> body, String key) {
        String v = str(body, key);
        try {
            BigDecimal amount = new BigDecimal(v);
            if (amount.signum() <= 0) {
                throw new BizException(ErrorCode.INVALID_AMOUNT, "金额必须大于零: " + key);
            }
            if (amount.scale() > 18) {
                throw new BizException(ErrorCode.INVALID_AMOUNT, "金额精度超过 18 位: " + key);
            }
            return amount;
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.INVALID_AMOUNT, "金额格式非法: " + key);
        }
    }

    @SuppressWarnings("unchecked")
    public static List<Long> longList(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof List<?> list)) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "缺少数组参数: " + key);
        }
        return ((List<Object>) list).stream().map(o -> Long.parseLong(String.valueOf(o))).toList();
    }
}
