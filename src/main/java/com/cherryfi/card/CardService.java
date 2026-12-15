package com.cherryfi.card;

import com.cherryfi.common.constant.CardEventType;
import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.CardAuthorizationStatus;
import com.cherryfi.common.constant.CardFeeType;
import com.cherryfi.common.constant.EntryType;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 发卡核心服务：授权冻结、清算扣款、退款与撤销。
 *
 * <p>授权只做 HOLD 与负债重分类，不清算；清算消耗冻结资金并记卡组织待结算负债，
 * 同时按费用承担方确认持卡人手续费收入、卡组织/处理商费用与交换费应收；
 * 部分清算时可按需释放剩余冻结。处理商交易 ID 与清算 ID 均落库唯一，保证重复通知幂等。</p>
 */
@Service
public class CardService {

    /** 清算费用入参：type 为 {@link CardFeeType} 编码，amount 为账单币种金额。 */
    public record CardFeeRequest(String type, BigDecimal amount) {
    }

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
        return clearing(authorizationNo, processorCode, processorClearingId, amount, null, null, null,
                releaseRemaining);
    }

    /**
     * 清算：消耗冻结资金、按费用承担方拆分记账，可按需释放剩余冻结金额。
     *
     * <p>账单币种金额为清算本金（应付卡组织），交易币种与账单币种不一致时按汇率折算。
     * 费用按承担方分别处理：持卡人承担的费用与本金一起消耗冻结资金并确认收入；
     * 平台承担的处理商/卡组织费用确认 5003 支出并计入 2004 应付；交换费确认 1102 应收与 4005 收入。</p>
     */
    @Transactional
    public Map<String, Object> clearing(String authorizationNo, String processorCode, String processorClearingId,
                                        BigDecimal amount, BigDecimal transactionAmount, String transactionCurrency,
                                        List<CardFeeRequest> fees, boolean releaseRemaining) {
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
        Map<CardFeeType, BigDecimal> feeAmounts = feeAmounts(fees);
        BigDecimal userFee = sumBySource(feeAmounts, CardFeeType.Source.USER_HOLD);
        BigDecimal platformFee = sumBySource(feeAmounts, CardFeeType.Source.PLATFORM_EXPENSE);
        BigDecimal remaining = new BigDecimal(String.valueOf(auth.get("remaining_hold_amount")));
        BigDecimal totalDebit = billingAmount.add(userFee);
        if (totalDebit.compareTo(remaining) > 0) {
            throw new BizException(ErrorCode.CLEARING_EXCEEDED, "清算本金与用户手续费合计超过剩余冻结: " + remaining);
        }
        String holdNo = String.valueOf(auth.get("hold_no"));
        String clearingNo = IdGen.no(IdPrefix.CARD_CLEARING.code());
        fundsService.commitWithFees(holdNo, billingAmount, userFee,
                IdempotencyKeyPrefix.CARD_CLEAR.code() + clearingNo, SubjectCode.CARD_SCHEME_PAYABLE.code(),
                BusinessType.CARD_CLEARING.code(), clearingNo, feeLedgerLines(feeAmounts));
        BigDecimal leftover = remaining.subtract(totalDebit);
        if (releaseRemaining && leftover.signum() > 0) {
            fundsService.release(holdNo, leftover, IdempotencyKeyPrefix.CARD_RELEASE.code() + clearingNo);
        }
        BigDecimal newRemaining = releaseRemaining ? BigDecimal.ZERO : leftover;
        String status = newRemaining.signum() == 0 ? CardAuthorizationStatus.CLEARED.code() : CardAuthorizationStatus.PARTIALLY_CAPTURED.code();
        jdbc.update("UPDATE card_authorization SET captured_amount = captured_amount + ?, "
                        + "remaining_hold_amount = ?, authorization_status = ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE authorization_no = ?", billingAmount, newRemaining, status, authorizationNo);
        jdbc.update("INSERT INTO card_clearing (clearing_no, processor_code, processor_clearing_id, authorization_no, "
                        + "card_id, card_account_id, account_id, currency, amount, cardholder_fee, total_amount, "
                        + "transaction_amount, fx_rate, fee_amount, status, clearing_time, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'POSTED', NOW(3), NOW(3), NOW(3))",
                clearingNo, processorCode, processorClearingId, authorizationNo, auth.get("card_id"),
                auth.get("card_account_id"), auth.get("account_id"), billingCurrency, billingAmount, userFee,
                totalDebit, transactionAmountUsed, fxRate, platformFee);
        for (Map.Entry<CardFeeType, BigDecimal> entry : feeAmounts.entrySet()) {
            CardFeeType type = entry.getKey();
            jdbc.update("INSERT INTO card_clearing_fee (clearing_no, authorization_no, fee_type, fee_payer, "
                            + "fee_bearer, subject_code, fee_direction, fee_amount, currency, fee_status, "
                            + "created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'POSTED', NOW(3), NOW(3))",
                    clearingNo, authorizationNo, type.code(), type.payer(), type.bearer(), type.subjectCode(),
                    type.direction(), entry.getValue(), billingCurrency);
        }
        recordAuthorizationEvent(authorizationNo, CardEventType.CAPTURE.code(), MockConstant.EVENT_PREFIX + processorClearingId, billingAmount, billingCurrency);
        return clearing(clearingNo);
    }

    /**
     * 解析并校验清算费用入参：类型必须已知、金额必须大于零、同一清算内类型不可重复。
     */
    private Map<CardFeeType, BigDecimal> feeAmounts(List<CardFeeRequest> fees) {
        Map<CardFeeType, BigDecimal> amounts = new LinkedHashMap<>();
        if (fees == null) {
            return amounts;
        }
        for (CardFeeRequest fee : fees) {
            CardFeeType type = CardFeeType.of(fee.type());
            if (type == null) {
                throw new BizException(ErrorCode.CARD_FEE_TYPE_INVALID, "不支持的费用类型: " + fee.type());
            }
            if (fee.amount() == null || fee.amount().signum() <= 0) {
                throw new BizException(ErrorCode.INVALID_AMOUNT, "费用金额必须大于零: " + fee.type());
            }
            if (amounts.put(type, fee.amount()) != null) {
                throw new BizException(ErrorCode.CARD_FEE_TYPE_INVALID, "费用类型重复: " + fee.type());
            }
        }
        return amounts;
    }

    private BigDecimal sumBySource(Map<CardFeeType, BigDecimal> fees, CardFeeType.Source source) {
        BigDecimal total = BigDecimal.ZERO;
        for (Map.Entry<CardFeeType, BigDecimal> entry : fees.entrySet()) {
            if (entry.getKey().source() == source) {
                total = total.add(entry.getValue());
            }
        }
        return total;
    }

    /**
     * 费用明细转平台侧分录：持卡人承担贷记收入；平台承担借记费用并贷记应付；交换费借记应收并贷记收入。
     */
    private List<FundsService.PlatformLine> feeLedgerLines(Map<CardFeeType, BigDecimal> fees) {
        List<FundsService.PlatformLine> lines = new ArrayList<>();
        for (Map.Entry<CardFeeType, BigDecimal> entry : fees.entrySet()) {
            CardFeeType type = entry.getKey();
            BigDecimal feeAmount = entry.getValue();
            switch (type.source()) {
                case USER_HOLD -> lines.add(new FundsService.PlatformLine(type.subjectCode(),
                        EntryType.CREDIT.code(), feeAmount, "持卡人承担手续费/汇率差"));
                case PLATFORM_EXPENSE -> {
                    lines.add(new FundsService.PlatformLine(type.subjectCode(), EntryType.DEBIT.code(), feeAmount,
                            "平台承担卡组织/处理商费用"));
                    lines.add(new FundsService.PlatformLine(SubjectCode.CARD_SCHEME_PAYABLE.code(),
                            EntryType.CREDIT.code(), feeAmount, "计入卡组织待结算应付"));
                }
                case SCHEME_RECEIVABLE -> {
                    lines.add(new FundsService.PlatformLine(SubjectCode.CARD_SCHEME_RECEIVABLE.code(),
                            EntryType.DEBIT.code(), feeAmount, "卡组织交换费应收"));
                    lines.add(new FundsService.PlatformLine(type.subjectCode(), EntryType.CREDIT.code(), feeAmount,
                            "交换费收入"));
                }
                default -> throw new BizException(ErrorCode.CARD_FEE_TYPE_INVALID, "未知费用来源: " + type.code());
            }
        }
        return lines;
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
                "SELECT clearing_no, processor_clearing_id, amount, cardholder_fee, total_amount, fee_amount, "
                        + "status, created_at FROM card_clearing "
                        + "WHERE authorization_no = ? ORDER BY id", authorizationNo));
        result.put("fees", jdbc.queryForList(
                "SELECT clearing_no, fee_type, fee_payer, fee_bearer, fee_amount, currency, fee_status "
                        + "FROM card_clearing_fee WHERE authorization_no = ? ORDER BY id", authorizationNo));
        result.put("refunds", jdbc.queryForList(
                "SELECT refund_no, amount, status, created_at FROM card_refund WHERE authorization_no = ? ORDER BY id",
                authorizationNo));
        return result;
    }

    private Map<String, Object> clearing(String clearingNo) {
        Map<String, Object> result = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT * FROM card_clearing WHERE clearing_no = ?", clearingNo));
        result.put("fees", jdbc.queryForList(
                "SELECT fee_type, fee_payer, fee_bearer, subject_code, fee_amount, currency, fee_status "
                        + "FROM card_clearing_fee WHERE clearing_no = ? ORDER BY id", clearingNo));
        return result;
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
