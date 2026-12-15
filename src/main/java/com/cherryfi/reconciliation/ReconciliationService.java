package com.cherryfi.reconciliation;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.common.constant.DifferenceType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.IdPrefix;
import com.cherryfi.common.constant.ReconciliationTaskType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 对账服务：从多个独立数据维度发现差异，但不对历史分录做直接修改。
 *
 * <p>支持 10 类检查：借贷平衡、交易-分录完整性、账户-账务一致性、业务-账务一致性、
 * 外部流水未匹配、链上地址余额勾稽、总账-明细账勾稽、试算平衡、商户待结算勾稽、
 * 卡清算费用与结算勾稽。</p>
 * <p>任务统计：{@code total_count} 为执行的检查项数，{@code matched_count} 为无差异的检查项数，
 * {@code difference_count} 为差异条数。</p>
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
        String type = taskType == null ? "" : taskType.toUpperCase();
        if (!ReconciliationTaskType.supports(type)) {
            throw new BizException(ErrorCode.TASK_TYPE_UNSUPPORTED, "不支持的对账类型: " + taskType);
        }
        String taskNo = IdGen.no(IdPrefix.RECONCILIATION_TASK.code());
        jdbc.update("INSERT INTO reconciliation_task (task_no, task_type, legal_entity_id, currency, business_date, "
                        + "source_system, target_system, status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'MULTI_SOURCE', 'LEDGER', 'CREATED', NOW(3))",
                taskNo, type, legalEntityId, currency, businessDate);
        return task(taskNo);
    }

    @Transactional
    public Map<String, Object> run(String taskNo) {
        Map<String, Object> task = task(taskNo);
        long taskId = ((Number) task.get("id")).longValue();
        jdbc.update("DELETE FROM reconciliation_difference WHERE task_id = ?", taskId);
        jdbc.update("UPDATE reconciliation_task SET status = 'RUNNING', started_at = NOW(3) WHERE id = ?", taskId);
        String type = String.valueOf(task.get("task_type"));
        if (!ReconciliationTaskType.supports(type)) {
            throw new BizException(ErrorCode.TASK_TYPE_UNSUPPORTED, "不支持的对账类型: " + type);
        }
        boolean all = ReconciliationTaskType.ALL.code().equals(type);
        List<Diff> diffs = new ArrayList<>();
        int checks = 0;
        int matchedChecks = 0;
        int before;

        if (all || ReconciliationTaskType.LEDGER_BALANCE.code().equals(type)) {
            before = diffs.size();
            checkLedgerBalance(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.TX_ENTRY.code().equals(type)) {
            before = diffs.size();
            checkTransactionEntry(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.ACCOUNT_LEDGER.code().equals(type)) {
            before = diffs.size();
            checkAccountLedger(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.BUSINESS_LEDGER.code().equals(type)) {
            before = diffs.size();
            checkBusinessLedger(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.BANK.code().equals(type)) {
            before = diffs.size();
            checkUnmatchedExternal(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.CHAIN.code().equals(type)) {
            before = diffs.size();
            checkChainBalance(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.GL_DETAIL.code().equals(type)) {
            before = diffs.size();
            checkGeneralLedger(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.TRIAL_BALANCE.code().equals(type)) {
            before = diffs.size();
            checkTrialBalance(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.MERCHANT_PAYABLE.code().equals(type)) {
            before = diffs.size();
            checkMerchantPayable(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }
        if (all || ReconciliationTaskType.CARD_SETTLEMENT.code().equals(type)) {
            before = diffs.size();
            checkCardSettlement(diffs);
            checks++;
            if (diffs.size() == before) {
                matchedChecks++;
            }
        }

        for (Diff diff : diffs) {
            BigDecimal difference = diff.expected() != null && diff.actual() != null
                    ? diff.actual().subtract(diff.expected()) : null;
            jdbc.update("INSERT INTO reconciliation_difference (difference_no, task_id, difference_type, severity, "
                            + "business_no, currency, expected_amount, actual_amount, difference_amount, status, reason, "
                            + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DETECTED', ?, NOW(3))",
                    IdGen.no(IdPrefix.DIFFERENCE.code()), taskId, diff.type(), diff.severity(), diff.businessNo(), diff.currency(),
                    diff.expected(), diff.actual(), difference, "对账引擎自动发现");
        }
        jdbc.update("UPDATE reconciliation_task SET status = 'COMPLETED', total_count = ?, matched_count = ?, "
                        + "unmatched_count = ?, difference_count = ?, finished_at = NOW(3) WHERE id = ?",
                checks, matchedChecks, checks - matchedChecks, diffs.size(), taskId);
        return task(taskNo);
    }

    public Map<String, Object> task(String taskNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM reconciliation_task WHERE task_no = ?", taskNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.TASK_NOT_FOUND, "对账任务不存在: " + taskNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("differences", jdbc.queryForList(
                "SELECT difference_no, difference_type, severity, business_no, currency, expected_amount, "
                        + "actual_amount, difference_amount, status, reason, created_at "
                        + "FROM reconciliation_difference WHERE task_id = ? ORDER BY id", result.get("id")));
        return result;
    }

    public List<Map<String, Object>> tasks() {
        return jdbc.queryForList("SELECT task_no, task_type, status, total_count, matched_count, unmatched_count, "
                + "difference_count, created_at FROM reconciliation_task ORDER BY id DESC LIMIT 100");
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
            diffs.add(new Diff(DifferenceType.LEDGER_BALANCE.code(), DifferenceType.LEDGER_BALANCE.severity(), "LA#" + row.get("ledger_account_id"),
                    String.valueOf(row.get("currency")), expected, actual));
        }
    }

    private void checkTransactionEntry(List<Diff> diffs) {
        List<Map<String, Object>> noEntry = jdbc.queryForList(
                "SELECT t.transaction_no, t.currency FROM ledger_transaction t LEFT JOIN ledger_entry e "
                        + "ON e.transaction_id = t.id WHERE t.transaction_status = 'POSTED' "
                        + "GROUP BY t.id, t.transaction_no, t.currency HAVING COUNT(e.id) = 0");
        for (Map<String, Object> row : noEntry) {
            diffs.add(new Diff(DifferenceType.TX_WITHOUT_ENTRY.code(), DifferenceType.TX_WITHOUT_ENTRY.severity(), String.valueOf(row.get("transaction_no")),
                    String.valueOf(row.get("currency")), null, null));
        }
        List<Map<String, Object>> orphanEntry = jdbc.queryForList(
                "SELECT e.id, e.currency FROM ledger_entry e LEFT JOIN ledger_transaction t "
                        + "ON t.id = e.transaction_id WHERE t.id IS NULL");
        for (Map<String, Object> row : orphanEntry) {
            diffs.add(new Diff(DifferenceType.ENTRY_WITHOUT_TX.code(), DifferenceType.ENTRY_WITHOUT_TX.severity(), "ENTRY#" + row.get("id"),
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
                diffs.add(new Diff(DifferenceType.ACCOUNT_LEDGER_MISMATCH.code(), DifferenceType.ACCOUNT_LEDGER_MISMATCH.severity(),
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
            diffs.add(new Diff(DifferenceType.PAYMENT_WITHOUT_LEDGER.code(), DifferenceType.PAYMENT_WITHOUT_LEDGER.severity(), String.valueOf(row.get("payment_no")),
                    String.valueOf(row.get("currency_code")), null, null));
        }
        List<Map<String, Object>> cardRows = jdbc.queryForList(
                "SELECT cc.clearing_no, cc.currency, cc.total_amount FROM card_clearing cc "
                        + "LEFT JOIN ledger_transaction lt ON lt.business_no = cc.clearing_no "
                        + "AND lt.business_type = 'CARD_CLEARING' AND lt.business_event_type = 'COMMIT' "
                        + "WHERE lt.id IS NULL");
        for (Map<String, Object> row : cardRows) {
            diffs.add(new Diff(DifferenceType.CARD_CLEARING_WITHOUT_LEDGER.code(), DifferenceType.CARD_CLEARING_WITHOUT_LEDGER.severity(),
                    String.valueOf(row.get("clearing_no")), String.valueOf(row.get("currency")),
                    null, dec(row.get("total_amount"))));
        }
        List<Map<String, Object>> depositRows = jdbc.queryForList(
                "SELECT d.deposit_no, am.asset_code, d.amount FROM deposit_order d "
                        + "JOIN asset_master am ON am.id = d.asset_id WHERE d.status = 'CREDITED' "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_transaction t "
                        + "  WHERE t.business_type = 'CHAIN_DEPOSIT' AND t.business_no = d.deposit_no)");
        for (Map<String, Object> row : depositRows) {
            diffs.add(new Diff(DifferenceType.CHAIN_DEPOSIT_WITHOUT_LEDGER.code(), DifferenceType.CHAIN_DEPOSIT_WITHOUT_LEDGER.severity(),
                    String.valueOf(row.get("deposit_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("amount"))));
        }
        List<Map<String, Object>> withdrawalRows = jdbc.queryForList(
                "SELECT w.withdrawal_no, am.asset_code, w.amount FROM withdrawal_order w "
                        + "JOIN asset_master am ON am.id = w.asset_id WHERE w.status = 'CONFIRMED' "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_transaction t "
                        + "  WHERE t.business_type = 'CHAIN_WITHDRAWAL' AND t.business_no = w.withdrawal_no)");
        for (Map<String, Object> row : withdrawalRows) {
            diffs.add(new Diff(DifferenceType.CHAIN_WITHDRAWAL_WITHOUT_LEDGER.code(), DifferenceType.CHAIN_WITHDRAWAL_WITHOUT_LEDGER.severity(),
                    String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("amount"))));
        }
        List<Map<String, Object>> feeRows = jdbc.queryForList(
                "SELECT w.withdrawal_no, am.asset_code, w.fee_amount FROM withdrawal_order w "
                        + "JOIN asset_master am ON am.id = w.asset_id "
                        + "WHERE w.status = 'CONFIRMED' AND w.fee_amount > 0 "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id WHERE e.business_type = 'CHAIN_WITHDRAWAL' "
                        + "  AND e.business_no = w.withdrawal_no AND la.subject_id = 4002)");
        for (Map<String, Object> row : feeRows) {
            diffs.add(new Diff(DifferenceType.WITHDRAWAL_FEE_WITHOUT_REVENUE.code(), DifferenceType.WITHDRAWAL_FEE_WITHOUT_REVENUE.severity(),
                    String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("fee_amount"))));
        }
        List<Map<String, Object>> feeAmountRows = jdbc.queryForList(
                "SELECT w.withdrawal_no, am.asset_code, w.fee_amount, "
                        + "COALESCE((SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount "
                        + "  ELSE -e.amount END) FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id WHERE e.business_type = 'CHAIN_WITHDRAWAL' "
                        + "  AND e.business_no = w.withdrawal_no AND la.subject_id = 4002), 0) AS revenue_amount "
                        + "FROM withdrawal_order w JOIN asset_master am ON am.id = w.asset_id "
                        + "WHERE w.status = 'CONFIRMED' AND w.fee_amount > 0");
        for (Map<String, Object> row : feeAmountRows) {
            BigDecimal expected = dec(row.get("fee_amount"));
            BigDecimal actual = dec(row.get("revenue_amount"));
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.WITHDRAWAL_FEE_AMOUNT_MISMATCH.code(), DifferenceType.WITHDRAWAL_FEE_AMOUNT_MISMATCH.severity(),
                        String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                        expected, actual));
            }
        }
        List<Map<String, Object>> feeCurrencyRows = jdbc.queryForList(
                "SELECT DISTINCT w.withdrawal_no, am.asset_code, w.fee_amount "
                        + "FROM withdrawal_order w JOIN asset_master am ON am.id = w.asset_id "
                        + "JOIN ledger_entry e ON e.business_type = 'CHAIN_WITHDRAWAL' "
                        + "  AND e.business_no = w.withdrawal_no "
                        + "JOIN ledger_account la ON la.id = e.ledger_account_id AND la.subject_id = 4002 "
                        + "WHERE w.status = 'CONFIRMED' AND w.fee_amount > 0 "
                        + "  AND (e.currency <> am.asset_code OR e.network <> am.network)");
        for (Map<String, Object> row : feeCurrencyRows) {
            diffs.add(new Diff(DifferenceType.WITHDRAWAL_FEE_CURRENCY_MISMATCH.code(), DifferenceType.WITHDRAWAL_FEE_CURRENCY_MISMATCH.severity(),
                    String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("fee_amount"))));
        }
        List<Map<String, Object>> withdrawalGasRows = jdbc.queryForList(
                "SELECT w.withdrawal_no, am.asset_code, w.gas_fee_amount FROM withdrawal_order w "
                        + "JOIN asset_master am ON am.id = w.gas_asset_id "
                        + "WHERE w.status = 'CONFIRMED' AND w.gas_fee_amount > 0 "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_transaction lt "
                        + "  WHERE lt.business_type = 'CHAIN_WITHDRAWAL_GAS' "
                        + "    AND lt.business_no = w.withdrawal_no)");
        for (Map<String, Object> row : withdrawalGasRows) {
            diffs.add(new Diff(DifferenceType.WITHDRAWAL_GAS_WITHOUT_LEDGER.code(), DifferenceType.WITHDRAWAL_GAS_WITHOUT_LEDGER.severity(),
                    String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("gas_fee_amount"))));
        }
        List<Map<String, Object>> withdrawalGasAmountRows = jdbc.queryForList(
                "SELECT w.withdrawal_no, gam.asset_code, w.gas_fee_amount, "
                        + "COALESCE((SELECT SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount "
                        + "  ELSE -e.amount END) FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id WHERE e.business_type = 'CHAIN_WITHDRAWAL_GAS' "
                        + "  AND e.business_no = w.withdrawal_no AND la.subject_id = 5002), 0) AS expense_amount "
                        + "FROM withdrawal_order w JOIN asset_master gam ON gam.id = w.gas_asset_id "
                        + "WHERE w.status = 'CONFIRMED' AND w.gas_fee_amount > 0");
        for (Map<String, Object> row : withdrawalGasAmountRows) {
            BigDecimal expected = dec(row.get("gas_fee_amount"));
            BigDecimal actual = dec(row.get("expense_amount"));
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.WITHDRAWAL_GAS_AMOUNT_MISMATCH.code(), DifferenceType.WITHDRAWAL_GAS_AMOUNT_MISMATCH.severity(),
                        String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                        expected, actual));
            }
        }
        List<Map<String, Object>> withdrawalGasCurrencyRows = jdbc.queryForList(
                "SELECT DISTINCT w.withdrawal_no, gam.asset_code, w.gas_fee_amount "
                        + "FROM withdrawal_order w JOIN asset_master gam ON gam.id = w.gas_asset_id "
                        + "JOIN ledger_entry e ON e.business_type = 'CHAIN_WITHDRAWAL_GAS' "
                        + "  AND e.business_no = w.withdrawal_no "
                        + "JOIN ledger_account la ON la.id = e.ledger_account_id AND la.subject_id = 5002 "
                        + "WHERE w.status = 'CONFIRMED' AND w.gas_fee_amount > 0 "
                        + "  AND (e.currency <> gam.asset_code OR e.network <> gam.network)");
        for (Map<String, Object> row : withdrawalGasCurrencyRows) {
            diffs.add(new Diff(DifferenceType.WITHDRAWAL_GAS_CURRENCY_MISMATCH.code(), DifferenceType.WITHDRAWAL_GAS_CURRENCY_MISMATCH.severity(),
                    String.valueOf(row.get("withdrawal_no")), String.valueOf(row.get("asset_code")),
                    null, dec(row.get("gas_fee_amount"))));
        }
        List<Map<String, Object>> gasRows = jdbc.queryForList(
                "SELECT t.chain_id, t.tx_hash, am.asset_code, t.gas_fee_amount "
                        + "FROM blockchain_transaction t JOIN asset_master am ON am.id = t.gas_asset_id "
                        + "WHERE t.status = 'CONFIRMED' AND t.gas_fee_amount > 0 "
                        + "AND NOT EXISTS (SELECT 1 FROM withdrawal_order w "
                        + "  WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash) "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_transaction lt "
                        + "  WHERE lt.business_type = 'CHAIN_SWEEP_GAS' "
                        + "    AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash))");
        for (Map<String, Object> row : gasRows) {
            diffs.add(new Diff(DifferenceType.SWEEP_GAS_WITHOUT_LEDGER.code(), DifferenceType.SWEEP_GAS_WITHOUT_LEDGER.severity(),
                    "CHAIN:" + row.get("chain_id") + ":" + row.get("tx_hash"),
                    String.valueOf(row.get("asset_code")), null, dec(row.get("gas_fee_amount"))));
        }
        List<Map<String, Object>> sweepGasAmountRows = jdbc.queryForList(
                "SELECT t.chain_id, t.tx_hash, gam.asset_code, t.gas_fee_amount, "
                        + "COALESCE((SELECT SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount "
                        + "  ELSE -e.amount END) FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id JOIN ledger_transaction lt "
                        + "  ON lt.id = e.transaction_id WHERE lt.business_type = 'CHAIN_SWEEP_GAS' "
                        + "  AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash) "
                        + "  AND la.subject_id = 5002), 0) AS expense_amount "
                        + "FROM blockchain_transaction t JOIN asset_master gam ON gam.id = t.gas_asset_id "
                        + "WHERE t.status = 'CONFIRMED' AND t.gas_fee_amount > 0 "
                        + "  AND NOT EXISTS (SELECT 1 FROM withdrawal_order w "
                        + "    WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash)");
        for (Map<String, Object> row : sweepGasAmountRows) {
            BigDecimal expected = dec(row.get("gas_fee_amount"));
            BigDecimal actual = dec(row.get("expense_amount"));
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.SWEEP_GAS_AMOUNT_MISMATCH.code(), DifferenceType.SWEEP_GAS_AMOUNT_MISMATCH.severity(),
                        "CHAIN:" + row.get("chain_id") + ":" + row.get("tx_hash"),
                        String.valueOf(row.get("asset_code")), expected, actual));
            }
        }
        List<Map<String, Object>> sweepGasCurrencyRows = jdbc.queryForList(
                "SELECT t.chain_id, t.tx_hash, gam.asset_code, t.gas_fee_amount "
                        + "FROM blockchain_transaction t JOIN asset_master gam ON gam.id = t.gas_asset_id "
                        + "WHERE t.status = 'CONFIRMED' AND t.gas_fee_amount > 0 "
                        + "  AND NOT EXISTS (SELECT 1 FROM withdrawal_order w "
                        + "    WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash) "
                        + "  AND EXISTS (SELECT 1 FROM ledger_entry e JOIN ledger_account la "
                        + "    ON la.id = e.ledger_account_id JOIN ledger_transaction lt "
                        + "    ON lt.id = e.transaction_id WHERE lt.business_type = 'CHAIN_SWEEP_GAS' "
                        + "    AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash) "
                        + "    AND la.subject_id = 5002 "
                        + "    AND (e.currency <> gam.asset_code OR e.network <> gam.network))");
        for (Map<String, Object> row : sweepGasCurrencyRows) {
            diffs.add(new Diff(DifferenceType.SWEEP_GAS_CURRENCY_MISMATCH.code(), DifferenceType.SWEEP_GAS_CURRENCY_MISMATCH.severity(),
                    "CHAIN:" + row.get("chain_id") + ":" + row.get("tx_hash"),
                    String.valueOf(row.get("asset_code")), null, dec(row.get("gas_fee_amount"))));
        }
        List<Map<String, Object>> qrRows = jdbc.queryForList(
                "SELECT q.qr_no, q.currency, q.amount FROM qr_payment_order q WHERE q.status = 'PAID' "
                        + "AND NOT EXISTS (SELECT 1 FROM ledger_transaction t WHERE t.business_type = 'QR_PAYMENT' "
                        + "  AND t.business_no = q.qr_no)");
        for (Map<String, Object> row : qrRows) {
            diffs.add(new Diff(DifferenceType.QR_PAYMENT_WITHOUT_LEDGER.code(), DifferenceType.QR_PAYMENT_WITHOUT_LEDGER.severity(),
                    String.valueOf(row.get("qr_no")), String.valueOf(row.get("currency")),
                    null, dec(row.get("amount"))));
        }
        List<Map<String, Object>> qrAmountRows = jdbc.queryForList(
                "SELECT q.qr_no, q.currency, q.amount, "
                        + "COALESCE((SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount "
                        + "  ELSE -e.amount END) FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id WHERE e.business_type = 'QR_PAYMENT' "
                        + "  AND e.business_no = q.qr_no AND la.subject_id IN (2002, 4003)), 0) AS credited "
                        + "FROM qr_payment_order q WHERE q.status = 'PAID'");
        for (Map<String, Object> row : qrAmountRows) {
            BigDecimal expected = dec(row.get("amount"));
            BigDecimal actual = dec(row.get("credited"));
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.QR_PAYMENT_AMOUNT_MISMATCH.code(), DifferenceType.QR_PAYMENT_AMOUNT_MISMATCH.severity(),
                        String.valueOf(row.get("qr_no")), String.valueOf(row.get("currency")),
                        expected, actual));
            }
        }
        List<Map<String, Object>> qrFeeRows = jdbc.queryForList(
                "SELECT q.qr_no, q.currency, q.fee_amount, "
                        + "COALESCE((SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount "
                        + "  ELSE -e.amount END) FROM ledger_entry e JOIN ledger_account la "
                        + "  ON la.id = e.ledger_account_id WHERE e.business_type = 'QR_PAYMENT' "
                        + "  AND e.business_no = q.qr_no AND la.subject_id = 4003), 0) AS fee_credited "
                        + "FROM qr_payment_order q WHERE q.status = 'PAID'");
        for (Map<String, Object> row : qrFeeRows) {
            BigDecimal expected = dec(row.get("fee_amount"));
            BigDecimal actual = dec(row.get("fee_credited"));
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.QR_PAYMENT_FEE_MISMATCH.code(), DifferenceType.QR_PAYMENT_FEE_MISMATCH.severity(),
                        String.valueOf(row.get("qr_no")), String.valueOf(row.get("currency")),
                        expected, actual));
            }
        }
        List<Map<String, Object>> qrCurrencyRows = jdbc.queryForList(
                "SELECT DISTINCT q.qr_no, q.currency, q.amount FROM qr_payment_order q "
                        + "JOIN ledger_entry e ON e.business_type = 'QR_PAYMENT' AND e.business_no = q.qr_no "
                        + "JOIN ledger_account la ON la.id = e.ledger_account_id AND la.subject_id IN (2002, 4003) "
                        + "WHERE q.status = 'PAID' "
                        + "  AND (e.currency <> q.currency OR e.network <> q.network)");
        for (Map<String, Object> row : qrCurrencyRows) {
            diffs.add(new Diff(DifferenceType.QR_PAYMENT_CURRENCY_MISMATCH.code(), DifferenceType.QR_PAYMENT_CURRENCY_MISMATCH.severity(),
                    String.valueOf(row.get("qr_no")), String.valueOf(row.get("currency")),
                    null, dec(row.get("amount"))));
        }
    }

    /**
     * 商户待结算勾稽：扫码支付成功的订单金额应等于商户 2002 明细账户的贷方净额。
     *
     * <p>商户待结算使用独立 2002 明细账户（owner_type = MERCHANT），与卡清算共用的
     * 平台 2002 隔离，因此可以按商户精确核对应结未结。</p>
     */
    private void checkMerchantPayable(List<Diff> diffs) {
        Map<String, BigDecimal> ledger = new LinkedHashMap<>();
        List<Map<String, Object>> ledgerRows = jdbc.queryForList(
                "SELECT la.owner_id AS merchant_id, la.currency, la.network, "
                        + "SUM(lb.credit_total - lb.debit_total) AS net "
                        + "FROM ledger_account la JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id "
                        + "  AND lb.currency = la.currency AND lb.network = la.network "
                        + "WHERE la.owner_type = 'MERCHANT' AND la.subject_id = 2002 "
                        + "GROUP BY la.owner_id, la.currency, la.network");
        for (Map<String, Object> row : ledgerRows) {
            ledger.put(merchantKey(row.get("merchant_id"), row.get("currency"), row.get("network")),
                    dec(row.get("net")));
        }
        List<Map<String, Object>> paidRows = jdbc.queryForList(
                "SELECT merchant_id, currency, network, SUM(net_amount) AS paid FROM qr_payment_order "
                        + "WHERE status = 'PAID' GROUP BY merchant_id, currency, network");
        Set<String> keys = new java.util.LinkedHashSet<>(ledger.keySet());
        for (Map<String, Object> row : paidRows) {
            String key = merchantKey(row.get("merchant_id"), row.get("currency"), row.get("network"));
            keys.add(key);
            BigDecimal expected = dec(row.get("paid"));
            BigDecimal actual = ledger.getOrDefault(key, BigDecimal.ZERO);
            if (expected.compareTo(actual) != 0) {
                diffs.add(new Diff(DifferenceType.MERCHANT_PAYABLE_MISMATCH.code(), DifferenceType.MERCHANT_PAYABLE_MISMATCH.severity(),
                        "MERCHANT:" + row.get("merchant_id"), String.valueOf(row.get("currency")),
                        expected, actual));
            }
            ledger.remove(key);
        }
        for (Map.Entry<String, BigDecimal> entry : ledger.entrySet()) {
            if (entry.getValue().signum() == 0) {
                continue;
            }
            String[] parts = entry.getKey().split("\\|", 3);
            diffs.add(new Diff(DifferenceType.MERCHANT_PAYABLE_MISMATCH.code(), DifferenceType.MERCHANT_PAYABLE_MISMATCH.severity(), "MERCHANT:" + parts[0],
                    parts[1], BigDecimal.ZERO, entry.getValue()));
        }
    }

    private String merchantKey(Object merchantId, Object currency, Object network) {
        return merchantId + "|" + currency + "|" + network;
    }

    /**
     * 卡结算对账：批次与清算明细、结算分录、币种三个维度勾稽。
     */
    private void checkCardSettlement(List<Diff> diffs) {
        List<Map<String, Object>> missing = jdbc.queryForList(
                "SELECT b.batch_no, b.currency, b.gross_amount FROM card_settlement_batch b "
                        + "WHERE b.status = 'SETTLED' AND NOT EXISTS (SELECT 1 FROM ledger_transaction lt "
                        + "WHERE lt.business_type = 'CARD_SETTLEMENT' AND lt.business_no = b.batch_no)");
        for (Map<String, Object> row : missing) {
            diffs.add(new Diff(DifferenceType.CARD_SETTLEMENT_WITHOUT_LEDGER.code(),
                    DifferenceType.CARD_SETTLEMENT_WITHOUT_LEDGER.severity(), "BATCH:" + row.get("batch_no"),
                    String.valueOf(row.get("currency")), dec(row.get("gross_amount")), BigDecimal.ZERO));
        }
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT b.batch_no, b.currency, b.gross_amount, COALESCE(SUM(i.amount), 0) AS item_total "
                        + "FROM card_settlement_batch b LEFT JOIN card_settlement_item i ON i.batch_id = b.id "
                        + "GROUP BY b.batch_no, b.currency, b.gross_amount "
                        + "HAVING COALESCE(SUM(i.amount), 0) <> b.gross_amount");
        for (Map<String, Object> row : items) {
            diffs.add(new Diff(DifferenceType.CARD_SETTLEMENT_ITEM_MISMATCH.code(),
                    DifferenceType.CARD_SETTLEMENT_ITEM_MISMATCH.severity(), "BATCH:" + row.get("batch_no"),
                    String.valueOf(row.get("currency")), dec(row.get("gross_amount")), dec(row.get("item_total"))));
        }
        List<Map<String, Object>> amounts = jdbc.queryForList(
                "SELECT b.batch_no, b.currency, b.gross_amount + b.fee_amount + b.scheme_fee_amount AS payable_amount, "
                        + "COALESCE(SUM(le.amount), 0) AS posted "
                        + "FROM card_settlement_batch b "
                        + "LEFT JOIN ledger_transaction lt ON lt.business_type = 'CARD_SETTLEMENT' "
                        + "  AND lt.business_no = b.batch_no "
                        + "LEFT JOIN ledger_entry le ON le.transaction_id = lt.id AND le.subject_id = 2004 "
                        + "  AND le.entry_type = 'DEBIT' "
                        + "WHERE b.status = 'SETTLED' "
                        + "GROUP BY b.batch_no, b.currency, b.gross_amount, b.fee_amount, b.scheme_fee_amount "
                        + "HAVING COALESCE(SUM(le.amount), 0) > 0 "
                        + "AND COALESCE(SUM(le.amount), 0) <> b.gross_amount + b.fee_amount + b.scheme_fee_amount");
        for (Map<String, Object> row : amounts) {
            diffs.add(new Diff(DifferenceType.CARD_SETTLEMENT_AMOUNT_MISMATCH.code(),
                    DifferenceType.CARD_SETTLEMENT_AMOUNT_MISMATCH.severity(), "BATCH:" + row.get("batch_no"),
                    String.valueOf(row.get("currency")), dec(row.get("payable_amount")), dec(row.get("posted"))));
        }
        List<Map<String, Object>> currencies = jdbc.queryForList(
                "SELECT b.batch_no, b.currency, le.currency AS entry_currency FROM card_settlement_batch b "
                        + "JOIN ledger_transaction lt ON lt.business_type = 'CARD_SETTLEMENT' "
                        + "  AND lt.business_no = b.batch_no "
                        + "JOIN ledger_entry le ON le.transaction_id = lt.id "
                        + "WHERE b.status = 'SETTLED' AND le.currency <> b.currency");
        for (Map<String, Object> row : currencies) {
            diffs.add(new Diff(DifferenceType.CARD_SETTLEMENT_CURRENCY_MISMATCH.code(),
                    DifferenceType.CARD_SETTLEMENT_CURRENCY_MISMATCH.severity(), "BATCH:" + row.get("batch_no"),
                    String.valueOf(row.get("currency")), BigDecimal.ONE, BigDecimal.ZERO));
        }
        List<Map<String, Object>> nets = jdbc.queryForList(
                "SELECT batch_no, currency, net_amount, gross_amount + fee_amount + scheme_fee_amount "
                        + "- interchange_amount AS calc_net FROM card_settlement_batch "
                        + "WHERE net_amount <> gross_amount + fee_amount + scheme_fee_amount - interchange_amount");
        for (Map<String, Object> row : nets) {
            diffs.add(new Diff(DifferenceType.CARD_SETTLEMENT_NET_MISMATCH.code(),
                    DifferenceType.CARD_SETTLEMENT_NET_MISMATCH.severity(), "BATCH:" + row.get("batch_no"),
                    String.valueOf(row.get("currency")), dec(row.get("calc_net")), dec(row.get("net_amount"))));
        }
        checkCardFees(diffs);
    }

    /**
     * 卡清算费用勾稽：同一清算、同一科目的费用合计必须与 CARD_CLEARING 账务中同方向的分录金额一致。
     *
     * <p>处理商费用与卡组织费用共用 5003，因此按科目聚合后比对，而不是逐条费用类型比对。</p>
     */
    private void checkCardFees(List<Diff> diffs) {
        List<Map<String, Object>> fees = jdbc.queryForList(
                "SELECT f.clearing_no, f.subject_code, f.currency, f.expected, "
                        + "CASE f.fee_direction WHEN 'CREDIT' THEN COALESCE(e.credit_posted, 0) "
                        + "  ELSE COALESCE(e.debit_posted, 0) END AS posted "
                        + "FROM (SELECT clearing_no, subject_code, fee_direction, currency, "
                        + "  SUM(fee_amount) AS expected FROM card_clearing_fee "
                        + "  GROUP BY clearing_no, subject_code, fee_direction, currency) f "
                        + "LEFT JOIN (SELECT e.business_no, ls.subject_code, "
                        + "  SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE -e.amount END) AS credit_posted, "
                        + "  SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END) AS debit_posted "
                        + "  FROM ledger_entry e JOIN ledger_subject ls ON ls.id = e.subject_id "
                        + "  WHERE e.business_type = 'CARD_CLEARING' "
                        + "  GROUP BY e.business_no, ls.subject_code) e "
                        + "  ON e.business_no = f.clearing_no AND e.subject_code = f.subject_code");
        for (Map<String, Object> row : fees) {
            BigDecimal expected = dec(row.get("expected"));
            BigDecimal actual = dec(row.get("posted"));
            if (actual.compareTo(expected) == 0) {
                continue;
            }
            DifferenceType type = actual.signum() == 0
                    ? DifferenceType.CARD_FEE_WITHOUT_LEDGER : DifferenceType.CARD_FEE_AMOUNT_MISMATCH;
            diffs.add(new Diff(type.code(), type.severity(),
                    row.get("clearing_no") + "/" + row.get("subject_code"),
                    String.valueOf(row.get("currency")), expected, actual));
        }
    }

    private void checkUnmatchedExternal(List<Diff> diffs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT external_transaction_id, currency, amount FROM external_transaction "
                        + "WHERE reconcile_status = 'PENDING'");
        for (Map<String, Object> row : rows) {
            diffs.add(new Diff(DifferenceType.EXTERNAL_UNMATCHED.code(), DifferenceType.EXTERNAL_UNMATCHED.severity(), String.valueOf(row.get("external_transaction_id")),
                    String.valueOf(row.get("currency")), dec(row.get("amount")), BigDecimal.ZERO));
        }
    }

    /**
     * 链上地址勾稽：平台登记地址（wallet_address）的净余额应等于 1002 链上钱包资产账务净额。
     *
     * <p>流入按金额计，流出按金额 + 网络手续费计，与提币确认时贷记 1002 的口径一致。
     * 归集发生在两个平台地址之间，净影响为 0；归集 Gas 由平台地址以链原生币支付，
     * 按 gas 资产币种单独扣减，与 5002/1002 的费用分录对应。</p>
     */
    private void checkChainBalance(List<Diff> diffs) {
        Map<String, BigDecimal> ledger = new LinkedHashMap<>();
        List<Map<String, Object>> ledgerRows = jdbc.queryForList(
                "SELECT la.currency, la.network, SUM(lb.debit_total - lb.credit_total) AS net "
                        + "FROM ledger_account la JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id "
                        + "AND lb.currency = la.currency AND lb.network = la.network "
                        + "WHERE la.subject_id = 1002 GROUP BY la.currency, la.network");
        for (Map<String, Object> row : ledgerRows) {
            ledger.put(key(row.get("currency"), row.get("network")), dec(row.get("net")));
        }
        Map<String, BigDecimal> chain = new LinkedHashMap<>();
        List<Map<String, Object>> chainRows = jdbc.queryForList(
                "SELECT t.chain_id, am.asset_code, "
                        + "SUM(CASE WHEN wa_in.address IS NOT NULL THEN t.amount ELSE 0 END) "
                        + "- SUM(CASE WHEN wa_out.address IS NOT NULL THEN t.amount + t.fee_amount ELSE 0 END) "
                        + "AS chain_net "
                        + "FROM blockchain_transaction t JOIN asset_master am ON am.id = t.asset_id "
                        + "LEFT JOIN (SELECT DISTINCT chain_id, address FROM wallet_address) wa_in "
                        + "  ON wa_in.chain_id = t.chain_id AND wa_in.address = t.to_address "
                        + "LEFT JOIN (SELECT DISTINCT chain_id, address FROM wallet_address) wa_out "
                        + "  ON wa_out.chain_id = t.chain_id AND wa_out.address = t.from_address "
                        + "WHERE t.status = 'CONFIRMED' GROUP BY t.chain_id, am.asset_code");
        for (Map<String, Object> row : chainRows) {
            chain.put(key(row.get("asset_code"), row.get("chain_id")), dec(row.get("chain_net")));
        }
        // 归集 Gas：仅统计由平台登记地址支付的跨币种 Gas，按 gas 资产币种冲减链上净额
        List<Map<String, Object>> gasRows = jdbc.queryForList(
                "SELECT t.chain_id, am.asset_code, SUM(t.gas_fee_amount) AS gas_total "
                        + "FROM blockchain_transaction t JOIN asset_master am ON am.id = t.gas_asset_id "
                        + "WHERE t.status = 'CONFIRMED' AND t.gas_fee_amount > 0 "
                        + "AND EXISTS (SELECT 1 FROM wallet_address wa WHERE wa.chain_id = t.chain_id "
                        + "  AND wa.address = t.gas_payer_address) "
                        + "GROUP BY t.chain_id, am.asset_code");
        for (Map<String, Object> row : gasRows) {
            chain.merge(key(row.get("asset_code"), row.get("chain_id")), dec(row.get("gas_total")).negate(),
                    BigDecimal::add);
        }
        Set<String> keys = new java.util.LinkedHashSet<>(ledger.keySet());
        keys.addAll(chain.keySet());
        for (String k : keys) {
            BigDecimal expected = ledger.getOrDefault(k, BigDecimal.ZERO);
            BigDecimal actual = chain.getOrDefault(k, BigDecimal.ZERO);
            if (expected.compareTo(actual) != 0) {
                String[] parts = k.split("\\|", 2);
                diffs.add(new Diff(DifferenceType.CHAIN_BALANCE_MISMATCH.code(), DifferenceType.CHAIN_BALANCE_MISMATCH.severity(), "CHAIN:" + parts[1],
                        parts[0], expected, actual));
            }
        }
    }

    /**
     * 总账-明细账勾稽：以分录汇总推算的总账余额，与明细账余额快照按科目汇总后比对。
     *
     * <p>两侧来源不同（分录事实 vs 余额快照更新路径），可发现快照漂移或漏更新。</p>
     */
    private void checkGeneralLedger(List<Diff> diffs) {
        Map<String, BigDecimal[]> generalLedger = new LinkedHashMap<>();
        List<Map<String, Object>> entryRows = jdbc.queryForList(
                "SELECT la.legal_entity, e.currency, e.network, la.subject_id, "
                        + "SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE 0 END) AS debit_total, "
                        + "SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE 0 END) AS credit_total "
                        + "FROM ledger_entry e JOIN ledger_account la ON la.id = e.ledger_account_id "
                        + "GROUP BY la.legal_entity, e.currency, e.network, la.subject_id");
        for (Map<String, Object> row : entryRows) {
            generalLedger.put(glKey(row), new BigDecimal[]{dec(row.get("debit_total")), dec(row.get("credit_total"))});
        }
        List<Map<String, Object>> detailRows = jdbc.queryForList(
                "SELECT la.legal_entity, la.currency, la.network, la.subject_id, "
                        + "SUM(lb.debit_total) AS debit_total, SUM(lb.credit_total) AS credit_total "
                        + "FROM ledger_account la JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id "
                        + "AND lb.currency = la.currency AND lb.network = la.network "
                        + "GROUP BY la.legal_entity, la.currency, la.network, la.subject_id");
        for (Map<String, Object> row : detailRows) {
            String key = glKey(row);
            BigDecimal[] gl = generalLedger.remove(key);
            BigDecimal glDebit = gl == null ? BigDecimal.ZERO : gl[0];
            BigDecimal glCredit = gl == null ? BigDecimal.ZERO : gl[1];
            BigDecimal detailDebit = dec(row.get("debit_total"));
            BigDecimal detailCredit = dec(row.get("credit_total"));
            String businessNo = "GL:" + row.get("legal_entity") + "/SUBJECT:" + row.get("subject_id");
            if (glDebit.compareTo(detailDebit) != 0) {
                diffs.add(new Diff(DifferenceType.GL_DETAIL_MISMATCH.code(), DifferenceType.GL_DETAIL_MISMATCH.severity(), businessNo + "/DEBIT",
                        String.valueOf(row.get("currency")), glDebit, detailDebit));
            }
            if (glCredit.compareTo(detailCredit) != 0) {
                diffs.add(new Diff(DifferenceType.GL_DETAIL_MISMATCH.code(), DifferenceType.GL_DETAIL_MISMATCH.severity(), businessNo + "/CREDIT",
                        String.valueOf(row.get("currency")), glCredit, detailCredit));
            }
        }
        for (Map.Entry<String, BigDecimal[]> entry : generalLedger.entrySet()) {
            String[] parts = entry.getKey().split("\\|", 4);
            if (entry.getValue()[0].signum() != 0) {
                diffs.add(new Diff(DifferenceType.GL_DETAIL_MISMATCH.code(), DifferenceType.GL_DETAIL_MISMATCH.severity(),
                        "GL:" + parts[0] + "/SUBJECT:" + parts[3] + "/DEBIT", parts[1], entry.getValue()[0],
                        BigDecimal.ZERO));
            }
            if (entry.getValue()[1].signum() != 0) {
                diffs.add(new Diff(DifferenceType.GL_DETAIL_MISMATCH.code(), DifferenceType.GL_DETAIL_MISMATCH.severity(),
                        "GL:" + parts[0] + "/SUBJECT:" + parts[3] + "/CREDIT", parts[1], entry.getValue()[1],
                        BigDecimal.ZERO));
            }
        }
    }

    /**
     * 试算平衡：按法律实体 + 币种 + 网络，借方发生额必须等于贷方发生额。
     */
    private void checkTrialBalance(List<Diff> diffs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT la.legal_entity, e.currency, e.network, "
                        + "SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE 0 END) AS debit_total, "
                        + "SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE 0 END) AS credit_total "
                        + "FROM ledger_entry e JOIN ledger_account la ON la.id = e.ledger_account_id "
                        + "GROUP BY la.legal_entity, e.currency, e.network "
                        + "HAVING debit_total <> credit_total");
        for (Map<String, Object> row : rows) {
            diffs.add(new Diff(DifferenceType.TRIAL_BALANCE_MISMATCH.code(), DifferenceType.TRIAL_BALANCE_MISMATCH.severity(),
                    "TRIAL:" + row.get("legal_entity") + "/" + row.get("network"),
                    String.valueOf(row.get("currency")), dec(row.get("debit_total")),
                    dec(row.get("credit_total"))));
        }
    }

    private String glKey(Map<String, Object> row) {
        return row.get("legal_entity") + "|" + row.get("currency") + "|" + row.get("network")
                + "|" + row.get("subject_id");
    }

    private String key(Object currency, Object network) {
        return currency + "|" + network;
    }

    private BigDecimal dec(Object value) {
        return value == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(value));
    }
}
