package com.cherryfi.common;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局唯一 ID 生成器。
 *
 * <p>账务主键采用带时间戳的雪花式 long ID；业务编号采用“前缀 + 时间 + 序列 + 随机数”，
 * 满足演示环境的唯一性要求，生产环境可替换为 ID 服务。</p>
 */
public final class IdGen {

    private static final long EPOCH = 1704067200000L; // 2024-01-01T00:00:00Z
    private static final DateTimeFormatter NO_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final AtomicInteger SEQ = new AtomicInteger(0);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static long lastMillis = -1L;
    private static long sequence = 0L;

    private IdGen() {
    }

    public static synchronized long nextId() {
        long now = System.currentTimeMillis();
        if (now == lastMillis) {
            sequence = (sequence + 1) & 0xFFF;
            if (sequence == 0) {
                while (now <= lastMillis) {
                    now = System.currentTimeMillis();
                }
            }
        } else {
            sequence = 0L;
            lastMillis = now;
        }
        return ((now - EPOCH) << 12) | sequence;
    }

    public static String no(String prefix) {
        int seq = SEQ.updateAndGet(v -> v >= 9999 ? 0 : v + 1);
        return prefix + LocalDateTime.now().format(NO_FORMAT) + String.format("%04d", seq)
                + String.format("%03d", RANDOM.nextInt(1000));
    }
}
