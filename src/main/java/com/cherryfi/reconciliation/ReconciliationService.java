package com.cherryfi.reconciliation;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 对账服务：从多个独立数据维度发现差异，但不对历史分录做直接修改。
 *
 * <p>支持：借贷平衡、交易-分录完整性、账户-账务一致性、业务-账务一致性、外部流水未匹配。</p>
 */
@Service
public class ReconciliationService {

    private final JdbcTemplate jdbc;

    public ReconciliationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Diff(String type, String severity, String businessNo, String currency,
                        BigDecimal expected, BigDecimal actual) {
    }

    @Transactional
    public Map<String, Object> createTask(String taskType, Long legalEntityId, String currency, String businessDate) {
        String taskNo = IdGen.no("RCN");
        jdbc.update("INSERT INTO reconciliation_task (task_no, task_type, legal_entity_id, currency, business_date, "
                        + "source_system, target_system, status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'MULTI_SOURCE', 'LEDGER', 'CREATED', NOW(3))",
                taskNo, taskType, legalEntityId, currency, businessDate);
        return task(taskNo);
    }

    @Transactional
    public Map<String, Object> run(String taskNo) {
        Map<String, Object> task = task(taskNo);
        long taskId = ((Number) task.get("id")).longValue();
        jdbc.update("DELETE FROM reconciliation_difference WHERE task_id = ?", taskId);
        jdbc.update("UPDATE reconciliation_task SET status = 'RUNNING', started_at = NOW(3) WHERE id = ?", taskId);
        String type = String.valueOf(task.get("task_type"));
        List<Diff> diffs = new ArrayList<>();
        if ("ALL".equals(type) || "LEDGER_BALANCE".equals(type)) {
            checkLedgerBalance(diffs);
        }
        if ("ALL".equals(type) || "TX_ENTRY".equals(type)) {
            checkTransactionEntry(diffs);
        }
        if ("ALL".equals(type) || "ACCOUNT_LEDGER".equals(type)) {
            checkAccountLedger(diffs);
        }
        if ("ALL".equals(type) || "BUSINESS_LEDGER".equals(type)) {
            checkBusinessLedger(diffs);
        }
        if ("ALL".equals(type) || "BANK".equals(type)) {
            checkUnmatchedExternal(diffs);
        }
        for (Diff diff : diffs) {
            BigDecimal difference = diff.expected() != null && diff.actual() != null
                    ? diff.actual().subtract(diff.expected()) : null;
            jdbc.update("INSERT INTO reconciliation_difference (difference_no, task_id, difference_type, severity, "
                            + "business_no, currency, expected_amount, actual_amount, difference_amount, status, reason, "
                            + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DETECTED', ?, NOW(3))",
                    IdGen.no("DIF"), taskId, diff.type(), diff.severity(), diff.businessNo(), diff.currency(),
                    diff.expected(), diff.actual(), difference, "对账引擎自动发现");
        }
        jdbc.update("UPDATE reconciliation_task SET status = 'COMPLETED', total_count = ?, matched_count = 0, "
                        + "unmatched_count = ?, difference_count = ?, finished_at = NOW(3) WHERE id = ?",
                diffs.size(), diffs.size(), diffs.size(), taskId);
        return task(taskNo);
    }

    public Map<String, Object> task(String taskNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM reconciliation_task WHERE task_no = ?", taskNo);
        if (rows.isEmpty()) {
            throw new BizException("TASK_NOT_FOUND", "对账任务不存在: " + taskNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("differences", jdbc.queryForList(
                "SELECT difference_no, difference_type, severity, business_no, currency, expected_amount, "
                        + "actual_amount, difference_amount, status, reason, created_at "
                        + "FROM reconciliation_difference WHERE task_id = ? ORDER BY id", result.get("id")));
        return result;
    }

    public List<Map<String, Object>> tasks() {
        return jdbc.queryForList("SELECT task_no, task_type, status, total_count, difference_count, created_at "
                + "FROM reconciliation_task ORDER BY id DESC LIMIT 100");
    }

    public List<Map<String, Object>> differences(String taskNo) {
        Long taskId = jdbc.queryForObject("SELECT id FROM reconciliation_task WHERE task_no = ?",
                Long.class, taskNo);
        return jdbc.queryForList("SELECT * FROM reconciliation_difference WHERE task_id = ? ORDER BY id", taskId);
    }

    // ------------------------------------------------------------------
    // 对账检查
    // ------------------------------------------------------------------

    private void checkLedgerBalance(List<Diff> diffs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT b.ledger_account_id, b.currency, b.debit_total, b.credit_total, "
                        + "COALESCE(e.d, 0) AS entry_debit, COALESCE(e.c, 0) AS entry_credit "
                        + "FROM ledger_account_balance b LEFT JOIN ("
                        + "  SELECT ledger_account_id, currency, network, "
                        + "         SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END) AS d, "
                        + "         SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END) AS c "
                        + "  FROM ledger_entry GROUP BY ledger_account_id, currency, network) e "
                        + "ON b.ledger_account_id = e.ledger_account_id AND b.currency = e.currency "
                        + "AND b.network = e.network "
                        + "WHERE b.debit_total <> COALESCE(e.d, 0) OR b.credit_total <> COALESCE(e.c, 0)");
        for (Map<String, Object> row : rows) {
            BigDecimal expected = dec(row.get("entry_debit")).add(dec(row.get("entry_credit")));
            BigDecimal actual = dec(row.get("debit_total")).add(dec(row.get("credit_total")));
            diffs.add(new Diff("LEDGER_BALANCE", "CRITICAL", "LA#" + row.get("ledger_account_id"),
                    String.valueOf(row.get("currency")), expected, actual));
        }
    }

    private void checkTransactionEntry(List<Diff> diffs) {
        List<Map<String, Object>> noEntry = jdbc.queryForList(
                "SELECT t.transaction_no, t.currency FROM ledger_transaction t LEFT JOIN ledger_entry e "
                        + "ON e.transaction_id = t.id WHERE t.transaction_status = 'POSTED' "
                        + "GROUP BY t.id, t.transaction_no, t.currency HAVING COUNT(e.id) = 0");
        for (Map<String, Object> row : noEntry) {
            diffs.add(new Diff("TX_WITHOUT_ENTRY", "CRITICAL", String.valueOf(row.get("transaction_no")),
                    String.valueOf(row.get("currency")), null, null));
        }
        List<Map<String, Object>> orphanEntry = jdbc.queryForList(
                "SELECT e.id, e.currency FROM ledger_entry e LEFT JOIN ledger_transaction t "
                        + "ON t.id = e.transaction_id WHERE t.id IS NULL");
        for (Map<String, Object> row : orphanEntry) {
            diffs.add(new Diff("ENTRY_WITHOUT_TX", "CRITICAL", "ENTRY#" + row.get("id"),
                    String.valueOf(row.get("currency")), null, null));
        }
    }

    private void checkAccountLedger(List<Diff> diffs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ab.account_id, ab.asset_id, am.asset_code, ab.total_balance, "
                        + "COALESCE((SELECT SUM(CASE WHEN ls.normal_side = 'CREDIT' "
                        + "    THEN lb.credit_total - lb.debit_total ELSE lb.debit_total - lb.credit_total END) "
                        + "  FROM ledger_account la JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id "
                        + "  JOIN ledger_subject ls ON ls.id = la.subject_id "
                        + "  WHERE la.owner_type = 'USER' AND la.owner_id = CAST(ab.account_id AS CHAR) "
                        + "    AND la.currency = am.asset_code AND la.network = am.network "
                        + "    AND la.subject_id IN (2001, 2003)), 0) AS ledger_total "
                        + "FROM account_balance ab JOIN asset_master am ON am.id = ab.asset_id");
        for (Map<String, Object> row : rows) {
            BigDecimal accountTotal = dec(row.get("total_balance"));
            BigDecimal ledgerTotal = dec(row.get("ledger_total"));
            if (accountTotal.compareTo(ledgerTotal) != 0) {
                diffs.add(new Diff("ACCOUNT_LEDGER_MISMATCH", "CRITICAL",
                        "ACCOUNT#" + row.get("account_id") + "/ASSET#" + row.get("asset_id"),
                        String.valueOf(row.get("asset_code")), ledgerTotal, accountTotal));
            }
        }
    }

    private void checkBusinessLedger(List<Diff> diffs) {
        List<Map<String, Object>> paymentRows = jdbc.queryForList(
                "SELECT payment_no, currency_code FROM payment_order WHERE status = 'SUCCEEDED' "
                        + "AND ledger_status <> 'POSTED'");
        for (Map<String, Object> row : paymentRows) {
            diffs.add(new Diff("PAYMENT_WITHOUT_LEDGER", "ERROR", String.valueOf(row.get("payment_no")),
                    String.valueOf(row.get("currency_code")), null, null));
        }
        List<Map<String, Object>> cardRows = jdbc.queryForList(
                "SELECT ca.authorization_no, ca.billing_currency, ca.captured_amount FROM card_authorization ca "
                        + "LEFT JOIN ledger_transaction lt ON lt.business_no = ca.authorization_no "
                        + "AND lt.business_type = 'CARD_AUTHORIZATION' AND lt.business_event_type = 'COMMIT' "
                        + "WHERE ca.captured_amount > 0 AND lt.id IS NULL");
        for (Map<String, Object> row : cardRows) {
            diffs.add(new Diff("CARD_CLEARING_WITHOUT_LEDGER", "ERROR",
                    String.valueOf(row.get("authorization_no")), String.valueOf(row.get("billing_currency")),
                    null, dec(row.get("captured_amount"))));
        }
    }

    private void checkUnmatchedExternal(List<Diff> diffs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT external_transaction_id, currency, amount FROM external_transaction "
                        + "WHERE reconcile_status = 'PENDING'");
        for (Map<String, Object> row : rows) {
            diffs.add(new Diff("EXTERNAL_UNMATCHED", "WARN", String.valueOf(row.get("external_transaction_id")),
                    String.valueOf(row.get("currency")), dec(row.get("amount")), BigDecimal.ZERO));
        }
    }

    private BigDecimal dec(Object value) {
        return value == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(value));
    }
}
