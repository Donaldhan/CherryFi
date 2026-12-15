package com.cherryfi.card;

import com.cherryfi.common.constant.CardEventType;
import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.CardAuthorizationStatus;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.MockConstant;
import com.cherryfi.common.constant.SubjectCode;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 发卡核心服务：授权冻结、清算扣款、退款与撤销。
 *
 * <p>授权只做 HOLD 与负债重分类，不清算；清算消耗冻结资金并记商户待结算负债；
 * 部分清算时释放剩余冻结。处理商交易 ID 与清算 ID 均落库唯一，保证重复通知幂等。</p>
 */
@Service
public class CardService {

    private final JdbcTemplate jdbc;
    private final AccountService accountService;
    private final FundsService fundsService;

    public CardService(JdbcTemplate jdbc, AccountService accountService, FundsService fundsService) {
        this.jdbc = jdbc;
        this.accountService = accountService;
        this.fundsService = fundsService;
    }

    @Transactional
    public Map<String, Object> createCardAccount(long userId, long accountId, long assetId, long legalEntityId) {
        accountService.accountRow(accountId);
        String cardAccountNo = IdGen.no(IdPrefix.CARD_ACCOUNT.code());
        jdbc.update("INSERT INTO card_account (card_account_no, user_id, account_id, asset_id, legal_entity_id, status, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'ACTIVE', NOW(3), NOW(3))",
                cardAccountNo, userId, accountId, assetId, legalEntityId);
        return cardAccount(cardAccountNo);
    }

    @Transactional
    public Map<String, Object> createCard(long cardAccountId, long productId) {
        Map<String, Object> cardAccount = cardAccountById(cardAccountId);
        Map<String, Object> product = jdbc.queryForMap("SELECT * FROM card_product WHERE id = ?", productId);
        LocalDateTime now = LocalDateTime.now();
        String cardNo = IdGen.no(IdPrefix.CARD.code());
        String maskedPan = "4*** **** **** " + String.format("%04d", Math.abs(cardNo.hashCode()) % 10000);
        jdbc.update("INSERT INTO card (card_no, card_product_id, card_account_id, user_id, card_type, masked_pan, "
                        + "expiry_month, expiry_year, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', NOW(3), NOW(3))",
                cardNo, productId, cardAccountId, cardAccount.get("user_id"), product.get("card_type"),
                maskedPan, now.getMonthValue(), now.getYear() + 3);
        return card(cardNo);
    }

    /**
     * 实时授权：幂等创建授权并冻结资金。
     */
    @Transactional
    public Map<String, Object> authorize(String processorCode, String processorTransactionId, String cardNo,
                                         BigDecimal amount, String currency, String merchantName, String mcc) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_authorization WHERE processor_code = ? AND processor_transaction_id = ?",
                processorCode, processorTransactionId);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        Map<String, Object> card = card(cardNo);
        Map<String, Object> cardAccount = cardAccountById(((Number) card.get("card_account_id")).longValue());
        long accountId = ((Number) cardAccount.get("account_id")).longValue();
        long assetId = ((Number) cardAccount.get("asset_id")).longValue();
        Map<String, Object> asset = accountService.asset(assetId);
        String billingCurrency = String.valueOf(asset.get("asset_code"));
        String authNo = IdGen.no(IdPrefix.CARD_AUTHORIZATION.code());
        Map<String, Object> hold = fundsService.hold(accountId, assetId, BusinessType.CARD_AUTHORIZATION.code(), authNo, amount,
                IdempotencyKeyPrefix.CARD_HOLD.code() + authNo);
        Long holdId = jdbc.queryForObject("SELECT id FROM account_hold WHERE hold_no = ?",
                Long.class, hold.get("holdNo"));
        jdbc.update("INSERT INTO card_authorization (authorization_no, processor_code, processor_transaction_id, "
                        + "card_id, card_account_id, account_id, asset_id, merchant_name, mcc, transaction_currency, "
                        + "transaction_amount, billing_currency, authorized_amount, captured_amount, reversed_amount, "
                        + "refunded_amount, remaining_hold_amount, hold_id, hold_no, authorization_status, risk_result, "
                        + "authorization_time, idempotency_key, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, ?, ?, ?, 'AUTHORIZED', 'APPROVED', "
                        + "NOW(3), ?, 0, NOW(3), NOW(3))",
                authNo, processorCode, processorTransactionId, card.get("id"), card.get("card_account_id"),
                accountId, assetId, merchantName, mcc, currency == null ? billingCurrency : currency,
                amount, billingCurrency, amount, amount, holdId, hold.get("holdNo"),
                IdempotencyKeyPrefix.CARD_AUTHORIZATION.code() + processorTransactionId);
        recordAuthorizationEvent(authNo, CardEventType.INITIAL_AUTHORIZATION.code(), MockConstant.EVENT_PREFIX + processorTransactionId, amount,
                billingCurrency);
        return authorization(authNo);
    }

    /**
     * 清算：消耗冻结资金，可按需释放剩余冻结金额。
     */
    @Transactional
    public Map<String, Object> clearing(String authorizationNo, String processorCode, String processorClearingId,
                                        BigDecimal amount, boolean releaseRemaining) {
        return clearing(authorizationNo, processorCode, processorClearingId, amount, null, null, releaseRemaining);
    }

    /**
     * 清算：消耗冻结资金，可按需释放剩余冻结金额；交易币种与账单币种不一致时按汇率折算。
     */
    @Transactional
    public Map<String, Object> clearing(String authorizationNo, String processorCode, String processorClearingId,
                                        BigDecimal amount, BigDecimal transactionAmount, String transactionCurrency,
                                        boolean releaseRemaining) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_clearing WHERE processor_code = ? AND processor_clearing_id = ?",
                processorCode, processorClearingId);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        Map<String, Object> auth = authorization(authorizationNo);
        if (!List.of(CardAuthorizationStatus.AUTHORIZED.code(), CardAuthorizationStatus.PARTIALLY_CAPTURED.code()).contains(String.valueOf(auth.get("authorization_status")))) {
            throw new BizException(ErrorCode.AUTHORIZATION_STATUS_INVALID, "授权状态不可清算");
        }
        String billingCurrency = String.valueOf(auth.get("billing_currency"));
        BigDecimal billingAmount = amount;
        BigDecimal fxRate = null;
        BigDecimal transactionAmountUsed = null;
        if (transactionAmount != null && transactionCurrency != null
                && !transactionCurrency.equals(billingCurrency)) {
            fxRate = fxRate(transactionCurrency, billingCurrency);
            billingAmount = transactionAmount.multiply(fxRate).setScale(18, java.math.RoundingMode.HALF_UP);
            transactionAmountUsed = transactionAmount;
        }
        BigDecimal remaining = new BigDecimal(String.valueOf(auth.get("remaining_hold_amount")));
        if (billingAmount.compareTo(remaining) > 0) {
            throw new BizException(ErrorCode.CLEARING_EXCEEDED, "清算金额超过剩余冻结: " + remaining);
        }
        String holdNo = String.valueOf(auth.get("hold_no"));
        String clearingNo = IdGen.no(IdPrefix.CARD_CLEARING.code());
        fundsService.commit(holdNo, billingAmount, IdempotencyKeyPrefix.CARD_CLEAR.code() + clearingNo, SubjectCode.CARD_SCHEME_PAYABLE.code());
        BigDecimal leftover = remaining.subtract(billingAmount);
        if (releaseRemaining && leftover.signum() > 0) {
            fundsService.release(holdNo, leftover, IdempotencyKeyPrefix.CARD_RELEASE.code() + clearingNo);
        }
        BigDecimal newRemaining = releaseRemaining ? BigDecimal.ZERO : leftover;
        String status = newRemaining.signum() == 0 ? CardAuthorizationStatus.CLEARED.code() : CardAuthorizationStatus.PARTIALLY_CAPTURED.code();
        jdbc.update("UPDATE card_authorization SET captured_amount = captured_amount + ?, "
                        + "remaining_hold_amount = ?, authorization_status = ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE authorization_no = ?", billingAmount, newRemaining, status, authorizationNo);
        jdbc.update("INSERT INTO card_clearing (clearing_no, processor_code, processor_clearing_id, authorization_no, "
                        + "card_id, card_account_id, account_id, currency, amount, transaction_amount, fx_rate, "
                        + "fee_amount, status, clearing_time, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'POSTED', NOW(3), NOW(3), NOW(3))",
                clearingNo, processorCode, processorClearingId, authorizationNo, auth.get("card_id"),
                auth.get("card_account_id"), auth.get("account_id"), billingCurrency, billingAmount,
                transactionAmountUsed, fxRate);
        recordAuthorizationEvent(authorizationNo, CardEventType.CAPTURE.code(), MockConstant.EVENT_PREFIX + processorClearingId, billingAmount, billingCurrency);
        return clearing(clearingNo);
    }

    /**
     * 查询交易币种对账单币种的汇率，缺失时拒绝清算。
     */
    private BigDecimal fxRate(String baseCurrency, String quoteCurrency) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT rate FROM fx_rate WHERE base_currency = ? AND quote_currency = ? AND status = 'ACTIVE' "
                        + "ORDER BY effective_date DESC LIMIT 1", baseCurrency, quoteCurrency);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.FX_RATE_NOT_FOUND, "缺少汇率: " + baseCurrency + "/" + quoteCurrency);
        }
        return new BigDecimal(String.valueOf(rows.get(0).get("rate")));
    }

    /**
     * 卡退款：向用户可用余额回补资金，累计退款不得超过已清算金额。
     */
    @Transactional
    public Map<String, Object> refund(String authorizationNo, BigDecimal amount, String idempotencyKey, String reason) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM card_refund WHERE idempotency_key = ?", idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        Map<String, Object> auth = authorization(authorizationNo);
        BigDecimal captured = new BigDecimal(String.valueOf(auth.get("captured_amount")));
        BigDecimal refunded = new BigDecimal(String.valueOf(auth.get("refunded_amount")));
        if (amount.compareTo(captured.subtract(refunded)) > 0) {
            throw new BizException(ErrorCode.REFUND_EXCEEDED, "退款金额超过可退款清算金额");
        }
        String refundNo = IdGen.no(IdPrefix.CARD_REFUND.code());
        long accountId = ((Number) auth.get("account_id")).longValue();
        long assetId = ((Number) auth.get("asset_id")).longValue();
        String currency = String.valueOf(auth.get("billing_currency"));
        jdbc.update("INSERT INTO card_refund (refund_no, authorization_no, card_id, account_id, currency, amount, "
                        + "reason, status, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 'PROCESSING', ?, NOW(3), NOW(3))",
                refundNo, authorizationNo, auth.get("card_id"), accountId, currency, amount, reason, idempotencyKey);
        String refundDebitSubject = hasSettledClearing(authorizationNo)
                ? SubjectCode.BANK_DEPOSIT.code() : SubjectCode.CARD_SCHEME_PAYABLE.code();
        fundsService.credit(accountId, assetId, amount, BusinessType.CARD_REFUND.code(), refundNo,
                IdempotencyKeyPrefix.CARD_REFUND.code() + refundNo, refundDebitSubject);
        jdbc.update("UPDATE card_authorization SET refunded_amount = refunded_amount + ?, version = version + 1, "
                + "updated_at = NOW(3) WHERE authorization_no = ?", amount, authorizationNo);
        jdbc.update("UPDATE card_refund SET status = 'SUCCEEDED', updated_at = NOW(3) WHERE refund_no = ?", refundNo);
        return refund(refundNo);
    }

    /**
     * 授权撤销：释放全部剩余冻结。
     */
    @Transactional
    public Map<String, Object> reverseAuthorization(String authorizationNo) {
        Map<String, Object> auth = authorization(authorizationNo);
        if (!List.of(CardAuthorizationStatus.AUTHORIZED.code(), CardAuthorizationStatus.PARTIALLY_CAPTURED.code()).contains(String.valueOf(auth.get("authorization_status")))) {
            throw new BizException(ErrorCode.AUTHORIZATION_STATUS_INVALID, "授权状态不可撤销");
        }
        BigDecimal remaining = new BigDecimal(String.valueOf(auth.get("remaining_hold_amount")));
        if (remaining.signum() > 0) {
            fundsService.release(String.valueOf(auth.get("hold_no")), remaining,
                    IdempotencyKeyPrefix.CARD_REVERSAL.code() + authorizationNo);
        }
        jdbc.update("UPDATE card_authorization SET reversed_amount = reversed_amount + ?, remaining_hold_amount = 0, "
                        + "authorization_status = 'REVERSED', version = version + 1, updated_at = NOW(3) "
                        + "WHERE authorization_no = ?", remaining, authorizationNo);
        recordAuthorizationEvent(authorizationNo, CardEventType.FULL_REVERSAL.code(), MockConstant.REVERSAL_PREFIX + authorizationNo, remaining,
                String.valueOf(auth.get("billing_currency")));
        return authorization(authorizationNo);
    }

    public Map<String, Object> card(String cardNo) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM card WHERE card_no = ?", cardNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.CARD_NOT_FOUND, "卡片不存在: " + cardNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("authorizations", jdbc.queryForList(
                "SELECT authorization_no, merchant_name, authorized_amount, captured_amount, refunded_amount, "
                        + "remaining_hold_amount, authorization_status, created_at FROM card_authorization "
                        + "WHERE card_id = ? ORDER BY id DESC", result.get("id")));
        return result;
    }

    public Map<String, Object> authorization(String authorizationNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM card_authorization WHERE authorization_no = ?", authorizationNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.AUTHORIZATION_NOT_FOUND, "授权不存在: " + authorizationNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("clearings", jdbc.queryForList(
                "SELECT clearing_no, processor_clearing_id, amount, status, created_at FROM card_clearing "
                        + "WHERE authorization_no = ? ORDER BY id", authorizationNo));
        result.put("refunds", jdbc.queryForList(
                "SELECT refund_no, amount, status, created_at FROM card_refund WHERE authorization_no = ? ORDER BY id",
                authorizationNo));
        return result;
    }

    private Map<String, Object> clearing(String clearingNo) {
        return new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT * FROM card_clearing WHERE clearing_no = ?", clearingNo));
    }

    private Map<String, Object> refund(String refundNo) {
        return new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT * FROM card_refund WHERE refund_no = ?", refundNo));
    }

    private Map<String, Object> cardAccount(String cardAccountNo) {
        return new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT * FROM card_account WHERE card_account_no = ?", cardAccountNo));
    }

    private Map<String, Object> cardAccountById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM card_account WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.CARD_ACCOUNT_NOT_FOUND, "卡账户不存在: " + id);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    /**
     * 判断授权下是否已有完成结算的清算记录，用于决定退款借方科目。
     */
    private boolean hasSettledClearing(String authorizationNo) {
        Integer settled = jdbc.queryForObject(
                "SELECT COUNT(*) FROM card_clearing cc JOIN card_settlement_batch b ON b.id = cc.settlement_batch_id "
                        + "WHERE cc.authorization_no = ? AND b.status = 'SETTLED'", Integer.class, authorizationNo);
        return settled != null && settled > 0;
    }

    private void recordAuthorizationEvent(String authorizationNo, String eventType, String processorEventId,
                                          BigDecimal amount, String currency) {
        Long authorizationId = jdbc.queryForObject(
                "SELECT id FROM card_authorization WHERE authorization_no = ?", Long.class, authorizationNo);
        jdbc.update("INSERT INTO card_authorization_event (authorization_id, authorization_no, event_type, "
                        + "processor_event_id, amount, currency, event_time, idempotency_key, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, NOW(3), ?, NOW(3))",
                authorizationId, authorizationNo, eventType, processorEventId, amount, currency,
                IdempotencyKeyPrefix.CARD_EVENT.code() + processorEventId);
    }
}
