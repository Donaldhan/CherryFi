package com.cherryfi.common.constant;

/**
 * 带持久化代码的枚举约定。
 *
 * <p>数据库仍存储字符串，枚举只作为 Java 侧唯一事实来源；写入时取 {@link #code()}，
 * 读取时用 {@code ENUM.CODE.code().equals(dbValue)} 做判断，避免解析异常影响存量数据。</p>
 */
public interface CodedEnum {

    String code();
}
