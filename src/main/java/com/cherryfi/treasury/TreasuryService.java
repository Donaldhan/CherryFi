package com.cherryfi.treasury;

import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.SettlementStatus;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Treasury 服务：平台实际资金账户、头寸快照、结算单与外部流水接入。
 */
@Service
public class TreasuryService {

    private final JdbcTemplate jdbc;

    public TreasuryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> accounts(Long legalEntityId) {
        String sql = "SELECT ta.id, ta.account_no, ta.legal_entity_id, ta.account_name, ta.account_type, "
                + "ta.institution_code, ta.currency, ta.network_id, ta.restricted_flag, ta.status, "
                + "COALESCE(b.book_balance, 0) AS book_balance, COALESCE(b.available_balance, 0) AS available_balance, "
                + "COALESCE(b.restricted_balance, 0) AS restricted_balance "
                + "FROM treasury_account ta LEFT JOIN treasury_account_balance b ON b.treasury_account_id = ta.id";
        if (legalEntityId == null) {
            return jdbc.queryForList(sql + " ORDER BY ta.id");
        }
        return jdbc.queryForList(sql + " WHERE ta.legal_entity_id = ? ORDER BY ta.id", legalEntityId);
    }

    @Transactional
    public Map<String, Object> createSettlement(String settlementType, long legalEntityId, String currency,
                                                BigDecimal amount, Long sourceAccountId, Long targetAccountId,
                                                String idempotencyKey) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM settlement_order WHERE idempotency_key = ?", idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        String settlementNo = IdGen.no(IdPrefix.SETTLEMENT.code());
        jdbc.update("INSERT INTO settlement_order (settlement_no, settlement_type, legal_entity_id, source_account_id, "
                        + "target_account_id, currency, amount, fee_amount, status, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 0, 'CREATED', ?, NOW(3), NOW(3))",
                settlementNo, settlementType, legalEntityId, sourceAccountId, targetAccountId, currency, amount,
                idempotencyKey);
        return settlement(settlementNo);
    }

    @Transactional
    public Map<String, Object> completeSettlement(String settlementNo) {
        Map<String, Object> settlement = settlement(settlementNo);
        if (SettlementStatus.SETTLED.code().equals(settlement.get("status"))) {
            return settlement;
        }
        String currency = String.valueOf(settlement.get("currency"));
        BigDecimal amount = new BigDecimal(String.valueOf(settlement.get("amount")));
        Number source = (Number) settlement.get("source_account_id");
        Number target = (Number) settlement.get("target_account_id");
        if (source != null) {
            int rows = jdbc.update("UPDATE treasury_account_balance SET book_balance = book_balance - ?, "
                            + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                            + "WHERE treasury_account_id = ? AND currency = ? AND available_balance >= ?",
                    amount, amount, source.longValue(), currency, amount);
            if (rows == 0) {
                throw new BizException(ErrorCode.TREASURY_INSUFFICIENT, "资金来源账户余额不足");
            }
        }
        if (target != null) {
            jdbc.update("UPDATE treasury_account_balance SET book_balance = book_balance + ?, "
                            + "available_balance = available_balance + ?, version = version + 1, updated_at = NOW(3) "
                            + "WHERE treasury_account_id = ? AND currency = ?",
                    amount, amount, target.longValue(), currency);
        }
        jdbc.update("UPDATE settlement_order SET status = 'SETTLED', completed_at = NOW(3), updated_at = NOW(3) "
                + "WHERE settlement_no = ?", settlementNo);
        // 结算完成后形成一条内部外部流水，便于后续银行对账
        jdbc.update("INSERT INTO external_transaction (institution_code, external_transaction_id, transaction_type, "
                        + "direction, currency, amount, fee_amount, payment_reference, transaction_time, reconcile_status, "
                        + "created_at) VALUES ('INTERNAL_SETTLEMENT', ?, 'SETTLEMENT', 'DEBIT', ?, ?, 0, ?, NOW(3), "
                        + "'MATCHED', NOW(3))",
                settlementNo, currency, amount, settlementNo);
        return settlement(settlementNo);
    }

    @Transactional
    public Map<String, Object> importExternalTransaction(String institutionCode, String externalTransactionId,
                                                         String direction, String currency, BigDecimal amount,
                                                         String paymentReference) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM external_transaction WHERE institution_code = ? AND external_transaction_id = ?",
                institutionCode, externalTransactionId);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        jdbc.update("INSERT INTO external_transaction (institution_code, external_transaction_id, direction, currency, "
                        + "amount, fee_amount, payment_reference, transaction_time, reconcile_status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 0, ?, NOW(3), 'PENDING', NOW(3))",
                institutionCode, externalTransactionId, direction, currency, amount, paymentReference);
        return jdbc.queryForMap("SELECT * FROM external_transaction WHERE institution_code = ? "
                + "AND external_transaction_id = ?", institutionCode, externalTransactionId);
    }

    public List<Map<String, Object>> externalTransactions(String reconcileStatus) {
        if (reconcileStatus == null) {
            return jdbc.queryForList("SELECT * FROM external_transaction ORDER BY id DESC LIMIT 200");
        }
        return jdbc.queryForList("SELECT * FROM external_transaction WHERE reconcile_status = ? ORDER BY id DESC LIMIT 200",
                reconcileStatus);
    }

    /**
     * 生成资金头寸快照。external_balance 取资金账户账面余额，ledger_balance 保留用于后续与账务科目核对。
     */
    @Transactional
    public List<Map<String, Object>> snapshotPositions(long legalEntityId) {
        String snapshotNo = IdGen.no(IdPrefix.SNAPSHOT.code());
        List<Map<String, Object>> accounts = accounts(legalEntityId);
        for (Map<String, Object> account : accounts) {
            jdbc.update("INSERT INTO treasury_position_snapshot (snapshot_no, legal_entity_id, treasury_account_id, "
                            + "currency, external_balance, ledger_balance, available_balance, restricted_balance, "
                            + "pending_balance, source_time, snapshot_time, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, NULL, ?, ?, 0, NOW(3), NOW(3), NOW(3))",
                    snapshotNo, legalEntityId, account.get("id"), account.get("currency"),
                    account.get("book_balance"), account.get("available_balance"), account.get("restricted_balance"));
        }
        return jdbc.queryForList("SELECT * FROM treasury_position_snapshot WHERE snapshot_no = ? ORDER BY id",
                snapshotNo);
    }

    public Map<String, Object> settlement(String settlementNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM settlement_order WHERE settlement_no = ?", settlementNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.SETTLEMENT_NOT_FOUND, "结算单不存在: " + settlementNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> settlements() {
        return jdbc.queryForList("SELECT * FROM settlement_order ORDER BY id DESC LIMIT 200");
    }
}
