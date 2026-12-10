package com.cherryfi.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Outbox 发布器。
 *
 * <p>资金事务内只写 Outbox，事务提交后由本任务扫描并“发布”事件。演示环境以日志代替 Kafka，
 * 状态置为 PUBLISHED；生产环境应替换为 Kafka Producer，并保持事件 ID 幂等。</p>
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;

    public OutboxPublisher(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelay = 2000L)
    public void publish() {
        var ids = jdbc.queryForList(
                "SELECT id FROM ledger_outbox WHERE publish_status = 'NEW' ORDER BY id LIMIT 200",
                Long.class);
        for (Long id : ids) {
            try {
                var rows = jdbc.queryForList(
                        "SELECT event_id, aggregate_type, aggregate_id, event_type FROM ledger_outbox WHERE id = ?",
                        id);
                if (rows.isEmpty()) {
                    continue;
                }
                var row = rows.get(0);
                log.info("outbox published eventId={} aggregate={}:{} type={}",
                        row.get("event_id"), row.get("aggregate_type"), row.get("aggregate_id"), row.get("event_type"));
                jdbc.update("UPDATE ledger_outbox SET publish_status = 'PUBLISHED', published_at = NOW(3) "
                        + "WHERE id = ? AND publish_status = 'NEW'", id);
            } catch (Exception e) {
                log.warn("outbox publish failed id={}", id, e);
                jdbc.update("UPDATE ledger_outbox SET retry_count = retry_count + 1, "
                        + "next_retry_at = DATE_ADD(NOW(3), INTERVAL 5 SECOND) WHERE id = ?", id);
            }
        }
    }
}
