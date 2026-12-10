package com.cherryfi.payment;

import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.AssetType;
import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.MockConstant;
import com.cherryfi.common.constant.PaymentDirection;
import com.cherryfi.common.constant.PaymentLedgerStatus;
import com.cherryfi.common.constant.PaymentStatus;
import com.cherryfi.common.constant.PaymentType;
import com.cherryfi.common.constant.ProcessStatus;
import com.cherryfi.common.constant.SubjectCode;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 支付核心服务：支付订单、渠道尝试、回调、提现与退款。
 *
 * <p>支付业务状态、资金状态和账务状态分离；渠道超时/结果未知时保留冻结，不直接释放。
 * 本实现以模拟渠道适配器代替真实银行接口。</p>
 */
@Service
public class PaymentService {

    private final JdbcTemplate jdbc;
    private final AccountService accountService;
    private final FundsService fundsService;

    public PaymentService(JdbcTemplate jdbc, AccountService accountService, FundsService fundsService) {
        this.jdbc = jdbc;
        this.accountService = accountService;
        this.fundsService = fundsService;
    }

    /**
     * 创建法币/数字资产入金订单。入金在 confirm 前不增加用户余额。
     */
    @Transactional
    public Map<String, Object> createDeposit(long userId, long accountId, long assetId, BigDecimal amount,
                                             String channelCode, String idempotencyKey) {
        Map<String, Object> account = accountService.accountRow(accountId);
        String entity = String.valueOf(account.get("entity_code"));
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM payment_order WHERE legal_entity = ? AND idempotency_key = ?", entity, idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        Map<String, Object> asset = accountService.asset(assetId);
        accountService.requireAssetOpen(accountId, assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        String network = String.valueOf(asset.get("network"));
        String paymentType = AssetType.CRYPTO.code().equals(asset.get("asset_type")) ? PaymentType.CRYPTO_DEPOSIT.code() : PaymentType.FIAT_DEPOSIT.code();
        String paymentNo = IdGen.no(IdPrefix.PAYMENT.code());
        jdbc.update("INSERT INTO payment_order (payment_no, legal_entity, user_id, direction, payment_type, status, "
                        + "source_account_id, destination_account_id, asset_id, currency_code, network, requested_amount, "
                        + "payment_amount, fee_amount, net_amount, refunded_amount, external_reference, risk_status, "
                        + "ledger_status, idempotency_key, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'INBOUND', ?, 'READY', NULL, ?, ?, ?, ?, ?, ?, 0, ?, 0, ?, 'APPROVED', "
                        + "'NOT_POSTED', ?, 0, NOW(3), NOW(3))",
                paymentNo, entity, userId, paymentType, accountId, assetId, currency, network,
                amount, amount, amount, channelCode, idempotencyKey);
        return order(paymentNo);
    }

    /**
     * 模拟渠道确认入金成功：通过 Funds 入账，并写入账务。
     */
    @Transactional
    public Map<String, Object> confirmDeposit(String paymentNo) {
        Map<String, Object> order = order(paymentNo);
        if (PaymentStatus.SUCCEEDED.code().equals(order.get("status"))) {
            return withLedgerNo(order);
        }
        if (!List.of(PaymentStatus.READY.code(), PaymentStatus.PROCESSING.code(), PaymentStatus.RISK_PENDING.code()).contains(String.valueOf(order.get("status")))) {
            throw new BizException(ErrorCode.PAYMENT_STATUS_INVALID, "当前状态不可确认: " + order.get("status"));
        }
        long accountId = ((Number) order.get("destination_account_id")).longValue();
        long assetId = ((Number) order.get("asset_id")).longValue();
        BigDecimal amount = new BigDecimal(String.valueOf(order.get("payment_amount")));
        fundsService.credit(accountId, assetId, amount, BusinessType.PAYMENT_DEPOSIT.code(), paymentNo,
                IdempotencyKeyPrefix.PAYMENT_DEPOSIT.code() + paymentNo, SubjectCode.PAYMENT_RECEIVABLE.code());
        updateOrderStatus(paymentNo, PaymentStatus.SUCCEEDED.code(), PaymentLedgerStatus.POSTED.code(), String.valueOf(order.get("status")));
        return withLedgerNo(order(paymentNo));
    }

    /**
     * 创建出金订单：先冻结资金，再提交渠道尝试。
     */
    @Transactional
    public Map<String, Object> createWithdrawal(long userId, long accountId, long assetId, BigDecimal amount,
                                                String channelCode, String idempotencyKey) {
        Map<String, Object> account = accountService.accountRow(accountId);
        String entity = String.valueOf(account.get("entity_code"));
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM payment_order WHERE legal_entity = ? AND idempotency_key = ?", entity, idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        Map<String, Object> asset = accountService.asset(assetId);
        accountService.requireAssetOpen(accountId, assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        String network = String.valueOf(asset.get("network"));
        String paymentType = AssetType.CRYPTO.code().equals(asset.get("asset_type")) ? PaymentType.CRYPTO_WITHDRAWAL.code() : PaymentType.FIAT_WITHDRAWAL.code();
        String paymentNo = IdGen.no(IdPrefix.PAYMENT.code());
        jdbc.update("INSERT INTO payment_order (payment_no, legal_entity, user_id, direction, payment_type, status, "
                        + "source_account_id, destination_account_id, asset_id, currency_code, network, requested_amount, "
                        + "payment_amount, fee_amount, net_amount, refunded_amount, risk_status, ledger_status, "
                        + "idempotency_key, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'OUTBOUND', ?, 'RISK_PENDING', ?, NULL, ?, ?, ?, ?, ?, 0, ?, 0, 'APPROVED', "
                        + "'NOT_POSTED', ?, 0, NOW(3), NOW(3))",
                paymentNo, entity, userId, paymentType, accountId, assetId, currency, network,
                amount, amount, amount, idempotencyKey);
        Map<String, Object> hold = fundsService.hold(accountId, assetId, BusinessType.PAYMENT_WITHDRAWAL.code(), paymentNo,
                amount, IdempotencyKeyPrefix.PAYMENT_WITHDRAWAL_HOLD.code() + paymentNo);
        jdbc.update("UPDATE payment_order SET status = 'PROCESSING', funds_hold_no = ?, version = version + 1, "
                + "updated_at = NOW(3) WHERE payment_no = ?", hold.get("holdNo"), paymentNo);
        jdbc.update("INSERT INTO payment_attempt (attempt_no, payment_no, channel_code, attempt_sequence, status, "
                        + "request_id, request_amount, submitted_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 1, 'ACCEPTED', ?, ?, NOW(3), NOW(3), NOW(3))",
                IdGen.no(IdPrefix.PAYMENT_ATTEMPT.code()), paymentNo, channelCode == null ? MockConstant.MOCK_CHANNEL : channelCode,
                IdGen.no(IdPrefix.PAYMENT_REQUEST.code()), amount);
        return order(paymentNo);
    }

    /**
     * 模拟渠道最终结果。success=true 消耗冻结并记账；false 释放冻结。
     */
    @Transactional
    public Map<String, Object> settleWithdrawal(String paymentNo, boolean success) {
        Map<String, Object> order = order(paymentNo);
        if (List.of(PaymentStatus.SUCCEEDED.code(), PaymentStatus.FAILED.code()).contains(String.valueOf(order.get("status")))) {
            return withLedgerNo(order);
        }
        if (!PaymentDirection.OUTBOUND.code().equals(order.get("direction"))) {
            throw new BizException(ErrorCode.PAYMENT_TYPE_INVALID, "只有出金订单可以结算");
        }
        String holdNo = (String) order.get("funds_hold_no");
        if (holdNo == null) {
            throw new BizException(ErrorCode.HOLD_NOT_FOUND, "出金订单缺少冻结单");
        }
        BigDecimal amount = new BigDecimal(String.valueOf(order.get("payment_amount")));
        if (success) {
            fundsService.commit(holdNo, amount, IdempotencyKeyPrefix.PAYMENT_WITHDRAWAL_COMMIT.code() + paymentNo, SubjectCode.BANK_DEPOSIT.code());
            updateOrderStatus(paymentNo, PaymentStatus.SUCCEEDED.code(), PaymentLedgerStatus.POSTED.code(), String.valueOf(order.get("status")));
            jdbc.update("UPDATE payment_attempt SET status = 'SUCCEEDED', completed_at = NOW(3), updated_at = NOW(3) "
                    + "WHERE payment_no = ?", paymentNo);
        } else {
            fundsService.release(holdNo, amount, IdempotencyKeyPrefix.PAYMENT_WITHDRAWAL_RELEASE.code() + paymentNo);
            updateOrderStatus(paymentNo, PaymentStatus.FAILED.code(), PaymentLedgerStatus.RELEASED.code(), String.valueOf(order.get("status")));
            jdbc.update("UPDATE payment_attempt SET status = 'FAILED', error_code = 'CHANNEL_REJECTED', "
                    + "completed_at = NOW(3), updated_at = NOW(3) WHERE payment_no = ?", paymentNo);
        }
        return withLedgerNo(order(paymentNo));
    }

    /**
     * 入金退款：扣减用户可用余额，累计退款金额不得超过原支付金额。
     */
    @Transactional
    public Map<String, Object> refund(String paymentNo, BigDecimal amount, String reason, String idempotencyKey) {
        Map<String, Object> order = order(paymentNo);
        if (!PaymentStatus.SUCCEEDED.code().equals(order.get("status"))) {
            throw new BizException(ErrorCode.PAYMENT_STATUS_INVALID, "只有成功订单可以退款");
        }
        if (!PaymentDirection.INBOUND.code().equals(order.get("direction"))) {
            throw new BizException(ErrorCode.REFUND_NOT_SUPPORTED, "当前仅演示入金退款");
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM refund_order WHERE idempotency_key = ?", idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        BigDecimal paymentAmount = new BigDecimal(String.valueOf(order.get("payment_amount")));
        BigDecimal refunded = new BigDecimal(String.valueOf(order.get("refunded_amount")));
        if (refunded.add(amount).compareTo(paymentAmount) > 0) {
            throw new BizException(ErrorCode.REFUND_EXCEEDED, "退款金额超过原始可退款金额");
        }
        String refundNo = IdGen.no(IdPrefix.REFUND.code());
        long accountId = ((Number) order.get("destination_account_id")).longValue();
        long assetId = ((Number) order.get("asset_id")).longValue();
        String currency = String.valueOf(order.get("currency_code"));
        jdbc.update("INSERT INTO refund_order (refund_no, payment_no, refund_type, status, refund_amount, refund_fee, "
                        + "currency, asset_id, account_id, idempotency_key, ledger_status, reason, version, created_at, updated_at) "
                        + "VALUES (?, ?, 'USER_REQUEST', 'PROCESSING', ?, 0, ?, ?, ?, ?, 'NOT_POSTED', ?, 0, NOW(3), NOW(3))",
                refundNo, paymentNo, amount, currency, assetId, accountId, idempotencyKey, reason);
        fundsService.debit(accountId, assetId, amount, BusinessType.PAYMENT_REFUND.code(), refundNo,
                IdempotencyKeyPrefix.PAYMENT_REFUND.code() + refundNo, SubjectCode.PAYMENT_RECEIVABLE.code());
        jdbc.update("UPDATE payment_order SET refunded_amount = refunded_amount + ?, version = version + 1, "
                + "updated_at = NOW(3) WHERE payment_no = ?", amount, paymentNo);
        jdbc.update("UPDATE refund_order SET status = 'SUCCEEDED', ledger_status = 'POSTED', updated_at = NOW(3) "
                + "WHERE refund_no = ?", refundNo);
        return refundOrder(refundNo);
    }

    /**
     * 渠道回调：按 channel_code + event_id 去重，成功事件触发入账。
     */
    @Transactional
    public Map<String, Object> callback(String channelCode, String eventId, String paymentNo, String eventStatus) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, process_status FROM payment_channel_event WHERE channel_code = ? AND event_id = ?",
                channelCode, eventId);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("duplicated", true);
            result.put("processStatus", existing.get(0).get("process_status"));
            return result;
        }
        jdbc.update("INSERT INTO payment_channel_event (channel_code, event_id, payment_no, event_type, event_status, "
                        + "signature_valid, process_status, received_at) VALUES (?, ?, ?, 'PAYMENT_NOTIFICATION', ?, 1, "
                        + "'PROCESSED', NOW(3))",
                channelCode, eventId, paymentNo, eventStatus);
        if (PaymentStatus.SUCCEEDED.code().equalsIgnoreCase(eventStatus)) {
            confirmDeposit(paymentNo);
        } else if (PaymentStatus.FAILED.code().equalsIgnoreCase(eventStatus) || PaymentStatus.RETURNED.code().equalsIgnoreCase(eventStatus)) {
            Map<String, Object> order = order(paymentNo);
            if (!PaymentStatus.SUCCEEDED.code().equals(order.get("status"))) {
                updateOrderStatus(paymentNo, PaymentStatus.FAILED.code(), String.valueOf(order.get("ledger_status")),
                        String.valueOf(order.get("status")));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("duplicated", false);
        result.put("processStatus", ProcessStatus.PROCESSED.code());
        return result;
    }

    public Map<String, Object> order(String paymentNo) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM payment_order WHERE payment_no = ?",
                paymentNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.PAYMENT_NOT_FOUND, "支付订单不存在: " + paymentNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> attempts(String paymentNo) {
        return jdbc.queryForList("SELECT attempt_no, channel_code, attempt_sequence, status, request_id, "
                + "channel_transaction_id, request_amount, error_code, created_at FROM payment_attempt "
                + "WHERE payment_no = ? ORDER BY attempt_sequence", paymentNo);
    }

    public List<Map<String, Object>> refunds(String paymentNo) {
        return jdbc.queryForList("SELECT refund_no, refund_type, status, refund_amount, currency, ledger_status, "
                + "created_at FROM refund_order WHERE payment_no = ? ORDER BY id", paymentNo);
    }

    private Map<String, Object> refundOrder(String refundNo) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM refund_order WHERE refund_no = ?", refundNo);
        return new LinkedHashMap<>(rows.get(0));
    }

    private void updateOrderStatus(String paymentNo, String status, String ledgerStatus, String expectedStatus) {
        int rows = jdbc.update("UPDATE payment_order SET status = ?, ledger_status = ?, version = version + 1, "
                        + "updated_at = NOW(3) WHERE payment_no = ? AND status = ?",
                status, ledgerStatus, paymentNo, expectedStatus);
        if (rows == 0) {
            throw new BizException(ErrorCode.PAYMENT_STATUS_CONFLICT, "支付订单状态已被并发修改");
        }
    }

    private Map<String, Object> withLedgerNo(Map<String, Object> order) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT transaction_no FROM ledger_transaction WHERE business_no = ? AND business_type = ? "
                        + "ORDER BY id DESC LIMIT 1",
                order.get("payment_no"), PaymentDirection.INBOUND.code().equals(order.get("direction")) ? BusinessType.PAYMENT_DEPOSIT.code() : BusinessType.PAYMENT_WITHDRAWAL.code());
        if (!rows.isEmpty()) {
            order.put("ledgerTransactionNo", rows.get(0).get("transaction_no"));
        }
        return order;
    }
}
