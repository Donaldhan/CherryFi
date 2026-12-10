package com.cherryfi.common;

import com.cherryfi.common.constant.ErrorCode;

/**
 * 业务异常。用于表达资金不足、状态非法、幂等冲突等可预期错误。
 */
public class BizException extends RuntimeException {

    private final String code;

    public BizException(String code, String message) {
        super(message);
        this.code = code;
    }

    public BizException(ErrorCode code, String message) {
        this(code.code(), message);
    }

    public String getCode() {
        return code;
    }
}
