package com.cherryfi.card;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.CardFeeType;
import com.cherryfi.common.constant.DisputeStatus;
import com.cherryfi.common.constant.DisputeType;
import com.cherryfi.common.constant.EntryType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.IdPrefix;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.InstructionStatus;
import com.cherryfi.common.constant.SettlementStatus;
import com.cherryfi.common.constant.SubjectCode;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 卡结算与争议服务。
 *
 * <p>清算确认应收应付与各类费用（借 2003 / 贷 2004、5003、4004、4005、1102）；
 * 结算只做净额交割：借 2004（本金 + 处理商费用 + 卡组织费用）、贷 1102（交换费应收）、
 * 贷 1001（净额）。批次按处理商 + 法律实体 + 币种 + 结算日归集，
 * 清算通过 settlement_batch_id 归属，一笔清算只能进一个批次。</p>
 */
@Service
public class CardSettlementService {

    private final JdbcTemplate jdbc;
    private final FundsService fundsService;

    public CardSettlementService(JdbcTemplate jdbc, FundsService fundsService) {
        this.jdbc = jdbc;
        this.fundsService = fundsService;
    }

    /**
     * 按维度归集未结算清算，生成结算批次与明细。
     *
     * <p>费用已在清算阶段按经济实质确认，批次只做汇总与净额：
     * 净额 = 清算本金 + 处理商费用 + 卡组织费用 − 交换费应收。</p>
     */
    @Transactional
    public Map<String, Object> createBatch(String processorCode, String settlementDate, String currency,
                                           long legalEntityId, String idempotencyKey) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_settlement_batch WHERE idempotency_key = ?", idempotencyKey);
        if (!existing.isEmpty()) {
            return withIdempotent(existing.get(0));
        }
        List<Map<String, Object>> clearings = jdbc.queryForList(
                "SELECT cc.clearing_no, cc.amount, COALESCE(f.fee_total, 0) AS item_fee FROM card_clearing cc "
                        + "JOIN card_account ca ON ca.id = cc.card_account_id "
                        + "LEFT JOIN (SELECT clearing_no, SUM(fee_amount) AS fee_total FROM card_clearing_fee "
                        + "  WHERE fee_type IN ('PROCESSOR_FEE', 'SCHEME_FEE') GROUP BY clearing_no) f "
                        + "  ON f.clearing_no = cc.clearing_no "
                        + "WHERE cc.processor_code = ? AND cc.currency = ? AND ca.legal_entity_id = ? "
                        + "AND cc.settlement_batch_id IS NULL",
                processorCode, currency, legalEntityId);
        if (clearings.isEmpty()) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_EMPTY, "无可结算的清算记录");
        }
        Map<String, BigDecimal> feeTotals = feeTotals(processorCode, currency, legalEntityId);
        BigDecimal processorFee = feeTotals.getOrDefault(CardFeeType.PROCESSOR_FEE.code(), BigDecimal.ZERO);
        BigDecimal schemeFee = feeTotals.getOrDefault(CardFeeType.SCHEME_FEE.code(), BigDecimal.ZERO);
        BigDecimal interchange = feeTotals.getOrDefault(CardFeeType.INTERCHANGE.code(), BigDecimal.ZERO);
        BigDecimal gross = BigDecimal.ZERO;
        for (Map<String, Object> row : clearings) {
            gross = gross.add(new BigDecimal(String.valueOf(row.get("amount"))));
        }
        BigDecimal net = gross.add(processorFee).add(schemeFee).subtract(interchange);
        if (net.signum() <= 0) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_NET_INVALID,
                    "结算净额必须大于零，当前为 " + net + "（交换费超过应收）");
        }
        String batchNo = IdGen.no(IdPrefix.CARD_SETTLEMENT_BATCH.code());
        jdbc.update("INSERT INTO card_settlement_batch (batch_no, processor_code, legal_entity_id, currency, "
                        + "settlement_date, gross_amount, fee_amount, scheme_fee_amount, interchange_amount, "
                        + "net_amount, item_count, status, idempotency_key, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED', ?, 0, NOW(3), NOW(3))",
                batchNo, processorCode, legalEntityId, currency, settlementDate, gross, processorFee, schemeFee,
                interchange, net, clearings.size(), idempotencyKey);
        Long batchId = jdbc.queryForObject(
                "SELECT id FROM card_settlement_batch WHERE batch_no = ?", Long.class, batchNo);
        for (Map<String, Object> row : clearings) {
            String clearingNo = String.valueOf(row.get("clearing_no"));
            BigDecimal amount = new BigDecimal(String.valueOf(row.get("amount")));
            BigDecimal itemFee = new BigDecimal(String.valueOf(row.get("item_fee")));
            int bound = jdbc.update("UPDATE card_clearing SET settlement_batch_id = ? "
                    + "WHERE clearing_no = ? AND settlement_batch_id IS NULL", batchId, clearingNo);
            if (bound == 0) {
                throw new BizException(ErrorCode.CARD_CLEARING_SETTLED, "清算已被其他批次归集: " + clearingNo);
            }
            jdbc.update("INSERT INTO card_settlement_item (batch_id, batch_no, clearing_no, amount, fee_amount, "
                            + "net_amount, created_at) VALUES (?, ?, ?, ?, ?, ?, NOW(3))",
                    batchId, batchNo, clearingNo, amount, itemFee, amount.add(itemFee));
        }
        return batch(batchNo);
    }

    /**
     * 汇总批次内各类清算费用：处理商费用、卡组织费用、交换费应收。
     */
    private Map<String, BigDecimal> feeTotals(String processorCode, String currency, long legalEntityId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT f.fee_type, SUM(f.fee_amount) AS fee_total FROM card_clearing_fee f "
                        + "JOIN card_clearing cc ON cc.clearing_no = f.clearing_no "
                        + "JOIN card_account ca ON ca.id = cc.card_account_id "
                        + "WHERE cc.processor_code = ? AND cc.currency = ? AND ca.legal_entity_id = ? "
                        + "AND cc.settlement_batch_id IS NULL GROUP BY f.fee_type",
                processorCode, currency, legalEntityId);
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            totals.put(String.valueOf(row.get("fee_type")), new BigDecimal(String.valueOf(row.get("fee_total"))));
        }
        return totals;
    }

    /**
     * 生成结算指令，金额默认取批次净额。
     */
    @Transactional
    public Map<String, Object> instruct(String batchNo, Long treasuryAccountId) {
        Map<String, Object> batch = batch(batchNo);
        String status = String.valueOf(batch.get("status"));
        if (SettlementStatus.SETTLED.code().equals(status)) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_STATUS_CONFLICT, "批次已结算，不能再生成指令");
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_settlement_instruction WHERE batch_no = ? ORDER BY id DESC LIMIT 1", batchNo);
        if (SettlementStatus.INSTRUCTED.code().equals(status) && !existing.isEmpty()) {
            return withIdempotent(existing.get(0));
        }
        int rows = jdbc.update("UPDATE card_settlement_batch SET status = ?, version = version + 1, "
                        + "updated_at = NOW(3) WHERE batch_no = ? AND status = ?",
                SettlementStatus.INSTRUCTED.code(), batchNo, SettlementStatus.CREATED.code());
        if (rows == 0) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_STATUS_CONFLICT, "批次状态不允许生成指令: " + status);
        }
        BigDecimal net = new BigDecimal(String.valueOf(batch.get("net_amount")));
        String instructionNo = IdGen.no(IdPrefix.CARD_SETTLEMENT_INSTRUCTION.code());
        jdbc.update("INSERT INTO card_settlement_instruction (instruction_no, batch_id, batch_no, "
                        + "treasury_account_id, amount, currency, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'CREATED', NOW(3), NOW(3))",
                instructionNo, batch.get("id"), batchNo, treasuryAccountId, net, batch.get("currency"));
        return instruction(instructionNo);
    }

    /**
     * 确认结算完成：冲销 2004 应付、扣减银行存款 1001，并确认卡组织费用 5003。
     */
    @Transactional
    public Map<String, Object> complete(String batchNo, String externalRef) {
        Map<String, Object> batch = batch(batchNo);
        if (SettlementStatus.SETTLED.code().equals(String.valueOf(batch.get("status")))) {
            return batch;
        }
        int rows = jdbc.update("UPDATE card_settlement_batch SET status = ?, settled_at = NOW(3), "
                        + "version = version + 1, updated_at = NOW(3) WHERE batch_no = ? AND status IN (?, ?)",
                SettlementStatus.SETTLED.code(), batchNo,
                SettlementStatus.CREATED.code(), SettlementStatus.INSTRUCTED.code());
        if (rows == 0) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_STATUS_CONFLICT, "批次状态不允许结算完成");
        }
        long legalEntityId = ((Number) batch.get("legal_entity_id")).longValue();
        String currency = String.valueOf(batch.get("currency"));
        String entity = entityCode(legalEntityId);
        long assetId = assetId(currency);
        BigDecimal gross = new BigDecimal(String.valueOf(batch.get("gross_amount")));
        BigDecimal processorFee = new BigDecimal(String.valueOf(batch.get("fee_amount")));
        BigDecimal schemeFee = new BigDecimal(String.valueOf(batch.get("scheme_fee_amount")));
        BigDecimal interchange = new BigDecimal(String.valueOf(batch.get("interchange_amount")));
        BigDecimal payable = gross.add(processorFee).add(schemeFee);
        BigDecimal net = payable.subtract(interchange);
        List<FundsService.PlatformLine> lines = new ArrayList<>();
        lines.add(new FundsService.PlatformLine(SubjectCode.CARD_SCHEME_PAYABLE.code(), EntryType.DEBIT.code(),
                payable, "冲销卡组织待结算应付"));
        if (interchange.signum() > 0) {
            lines.add(new FundsService.PlatformLine(SubjectCode.CARD_SCHEME_RECEIVABLE.code(),
                    EntryType.CREDIT.code(), interchange, "收回卡组织交换费应收"));
        }
        lines.add(new FundsService.PlatformLine(SubjectCode.BANK_DEPOSIT.code(), EntryType.CREDIT.code(),
                net, "银行存款支付结算净额"));
        fundsService.platformPost(entity, assetId, BusinessType.CARD_SETTLEMENT.code(), batchNo,
                IdempotencyKeyPrefix.CARD_SETTLEMENT.code() + batchNo,
                "卡结算净额交割 " + net + " " + currency, lines);
        Map<String, Object> instruction = latestInstruction(((Number) batch.get("id")).longValue());
        if (instruction == null) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_STATUS_CONFLICT, "批次缺少结算指令");
        }
        Number treasuryAccountId = (Number) instruction.get("treasury_account_id");
        if (treasuryAccountId != null) {
            int updated = jdbc.update("UPDATE treasury_account_balance SET book_balance = book_balance - ?, "
                            + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                            + "WHERE treasury_account_id = ? AND currency = ? AND available_balance >= ?",
                    net, net, treasuryAccountId.longValue(), currency, net);
            if (updated == 0) {
                throw new BizException(ErrorCode.TREASURY_INSUFFICIENT, "结算资金账户余额不足");
            }
        }
        String reference = externalRef == null || externalRef.isBlank()
                ? IdempotencyKeyPrefix.CARD_SETTLEMENT.code() + batchNo : externalRef;
        jdbc.update("UPDATE card_settlement_instruction SET status = ?, external_ref = ?, executed_at = NOW(3), "
                        + "updated_at = NOW(3) WHERE instruction_no = ?",
                InstructionStatus.CONFIRMED.code(), reference, instruction.get("instruction_no"));
        jdbc.update("INSERT IGNORE INTO external_transaction (institution_code, external_transaction_id, "
                        + "transaction_type, direction, currency, amount, fee_amount, payment_reference, "
                        + "transaction_time, reconcile_status, created_at) "
                        + "VALUES (?, ?, 'CARD_SETTLEMENT', 'DEBIT', ?, ?, ?, ?, NOW(3), 'MATCHED', NOW(3))",
                String.valueOf(batch.get("processor_code")), reference, currency, net,
                processorFee.add(schemeFee), batchNo);
        return batch(batchNo);
    }

    public Map<String, Object> batch(String batchNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM card_settlement_batch WHERE batch_no = ?", batchNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_NOT_FOUND, "结算批次不存在: " + batchNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("items", jdbc.queryForList(
                "SELECT clearing_no, amount, fee_amount, net_amount FROM card_settlement_item "
                        + "WHERE batch_no = ? ORDER BY id", batchNo));
        result.put("instructions", jdbc.queryForList(
                "SELECT instruction_no, treasury_account_id, amount, currency, external_ref, status, executed_at "
                        + "FROM card_settlement_instruction WHERE batch_no = ? ORDER BY id", batchNo));
        return result;
    }

    public List<Map<String, Object>> batches() {
        return jdbc.queryForList("SELECT * FROM card_settlement_batch ORDER BY id DESC LIMIT 200");
    }

    public Map<String, Object> instruction(String instructionNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM card_settlement_instruction WHERE instruction_no = ?", instructionNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.CARD_SETTLEMENT_NOT_FOUND, "结算指令不存在: " + instructionNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    /**
     * 创建拒付/争议记录，金额不得超过已清算金额。
     */
    @Transactional
    public Map<String, Object> createDispute(String authorizationNo, String processorDisputeId, String type,
                                             BigDecimal amount, String reason, String idempotencyKey) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_dispute WHERE idempotency_key = ? OR processor_dispute_id = ?",
                idempotencyKey, processorDisputeId);
        if (!existing.isEmpty()) {
            return withIdempotent(existing.get(0));
        }
        List<Map<String, Object>> auths = jdbc.queryForList(
                "SELECT * FROM card_authorization WHERE authorization_no = ?", authorizationNo);
        if (auths.isEmpty()) {
            throw new BizException(ErrorCode.AUTHORIZATION_NOT_FOUND, "授权不存在: " + authorizationNo);
        }
        Map<String, Object> auth = auths.get(0);
        BigDecimal captured = new BigDecimal(String.valueOf(auth.get("captured_amount")));
        if (amount.compareTo(captured) > 0) {
            throw new BizException(ErrorCode.INVALID_AMOUNT, "争议金额超过已清算金额");
        }
        String disputeNo = IdGen.no(IdPrefix.CARD_DISPUTE.code());
        jdbc.update("INSERT INTO card_dispute (dispute_no, processor_dispute_id, authorization_no, clearing_no, "
                        + "account_id, type, amount, currency, reason, status, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, NOW(3), NOW(3))",
                disputeNo, processorDisputeId, authorizationNo,
                firstClearingNo(authorizationNo), auth.get("account_id"), type, amount,
                auth.get("billing_currency"), reason, idempotencyKey);
        return dispute(disputeNo);
    }

    /**
     * 争议结案：LOST 时从用户可用余额追偿并补回银行存款，WON 仅关闭。
     */
    @Transactional
    public Map<String, Object> resolveDispute(String disputeNo, String outcome) {
        if (!DisputeStatus.WON.code().equals(outcome) && !DisputeStatus.LOST.code().equals(outcome)) {
            throw new BizException(ErrorCode.DISPUTE_STATUS_INVALID, "结案结果只能是 WON 或 LOST");
        }
        Map<String, Object> dispute = dispute(disputeNo);
        if (!DisputeStatus.OPEN.code().equals(String.valueOf(dispute.get("status")))) {
            throw new BizException(ErrorCode.DISPUTE_STATUS_INVALID, "争议已结案: " + disputeNo);
        }
        int rows = jdbc.update("UPDATE card_dispute SET status = ?, resolved_at = NOW(3), updated_at = NOW(3) "
                + "WHERE dispute_no = ? AND status = ?", outcome, disputeNo, DisputeStatus.OPEN.code());
        if (rows == 0) {
            throw new BizException(ErrorCode.DISPUTE_STATUS_INVALID, "争议状态更新失败: " + disputeNo);
        }
        if (DisputeStatus.LOST.code().equals(outcome)) {
            long accountId = ((Number) dispute.get("account_id")).longValue();
            BigDecimal amount = new BigDecimal(String.valueOf(dispute.get("amount")));
            long assetId = assetId(String.valueOf(dispute.get("currency")));
            fundsService.debit(accountId, assetId, amount, BusinessType.CARD_DISPUTE.code(), disputeNo,
                    IdempotencyKeyPrefix.CARD_DISPUTE.code() + disputeNo, SubjectCode.BANK_DEPOSIT.code());
        }
        return dispute(disputeNo);
    }

    public Map<String, Object> dispute(String disputeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM card_dispute WHERE dispute_no = ?", disputeNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.DISPUTE_NOT_FOUND, "争议不存在: " + disputeNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> disputes() {
        return jdbc.queryForList("SELECT * FROM card_dispute ORDER BY id DESC LIMIT 200");
    }

    private Map<String, Object> latestInstruction(long batchId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM card_settlement_instruction WHERE batch_id = ? ORDER BY id DESC LIMIT 1", batchId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String firstClearingNo(String authorizationNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT clearing_no FROM card_clearing WHERE authorization_no = ? ORDER BY id LIMIT 1",
                authorizationNo);
        return rows.isEmpty() ? null : String.valueOf(rows.get(0).get("clearing_no"));
    }

    private String entityCode(long legalEntityId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT entity_code FROM legal_entity WHERE id = ?", legalEntityId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.LEGAL_ENTITY_NOT_FOUND, "法律实体不存在: " + legalEntityId);
        }
        return String.valueOf(rows.get(0).get("entity_code"));
    }

    private long assetId(String currency) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM asset_master WHERE asset_code = ? AND status = 'ACTIVE' ORDER BY id LIMIT 1",
                currency);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.ASSET_NOT_FOUND, "资产不存在: " + currency);
        }
        return ((Number) rows.get(0).get("id")).longValue();
    }

    private Map<String, Object> withIdempotent(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>(row);
        result.put("idempotent", true);
        return result;
    }
}
