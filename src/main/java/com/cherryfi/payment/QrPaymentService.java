package com.cherryfi.payment;

import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.Stablecoin;

import com.cherryfi.common.constant.AssetType;
import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.DefaultValue;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.QrPaymentStatus;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 稳定币扫码支付：用户用平台内 USDT/USDC 可用余额扫描商户收款码完成支付。
 *
 * <p>属于平台内部负债转移，账务为 {@code 借 2001 用户可用负债(amount) /
 * 贷 2002 商户待结算(net) / 贷 4003 商户收款手续费收入(fee)}，不产生链上交易，
 * 因此不改变 1002 链上钱包资产，也不进入 CHAIN 对账口径。</p>
 *
 * <p>扫码支付的稳定币来自链上充值/Custody 入账后形成的平台余额；真实链上收款需另走
 * 充值 + 归集流程，不在本模拟范围内。</p>
 */
@Service
public class QrPaymentService {

    private final JdbcTemplate jdbc;
    private final AccountService accountService;
    private final FundsService fundsService;

    public QrPaymentService(JdbcTemplate jdbc, AccountService accountService, FundsService fundsService) {
        this.jdbc = jdbc;
        this.accountService = accountService;
        this.fundsService = fundsService;
    }

    /**
     * 创建商户收款码。幂等键为 (legal_entity, idempotency_key)。
     *
     * @param feeRate 商户收款费率，如 0.006 表示 0.6%；为零表示免手续费
     */
    @Transactional
    public Map<String, Object> createOrder(Long merchantId, String merchantName, long assetId, BigDecimal amount,
                                           BigDecimal feeRate, String legalEntity, String idempotencyKey) {
        if (merchantId == null) {
            throw new BizException(ErrorCode.QR_MERCHANT_REQUIRED, "扫码支付必须指定商户 ID");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new BizException(ErrorCode.QR_AMOUNT_INVALID, "扫码支付金额必须大于零");
        }
        if (merchantName == null || merchantName.isBlank()) {
            throw new BizException(ErrorCode.QR_MERCHANT_REQUIRED, "商户名称不能为空");
        }
        BigDecimal rate = feeRate == null ? BigDecimal.ZERO : feeRate;
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
            throw new BizException(ErrorCode.QR_FEE_RATE_INVALID, "商户收款费率必须在 [0, 1) 之间");
        }
        Map<String, Object> asset = accountService.asset(assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        if (!AssetType.CRYPTO.code().equals(String.valueOf(asset.get("asset_type")))
                || !Stablecoin.supports(currency)) {
            throw new BizException(ErrorCode.QR_ASSET_UNSUPPORTED, "扫码支付仅支持稳定币 USDT/USDC: " + currency);
        }
        String entity = legalEntity == null || legalEntity.isBlank() ? DefaultValue.LEGAL_ENTITY : legalEntity;
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM qr_payment_order WHERE legal_entity = ? AND idempotency_key = ?",
                entity, idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            result.put("qrContent", qrContent(existing.get(0)));
            return result;
        }
        BigDecimal fee = amount.multiply(rate).setScale(18, RoundingMode.HALF_UP);
        BigDecimal net = amount.subtract(fee);
        String qrNo = IdGen.no(IdPrefix.QR_PAYMENT.code());
        jdbc.update("INSERT INTO qr_payment_order (qr_no, legal_entity, merchant_id, merchant_name, asset_id, "
                        + "currency, network, amount, fee_rate, fee_amount, net_amount, status, idempotency_key, "
                        + "version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED', ?, 0, NOW(3), NOW(3))",
                qrNo, entity, merchantId, merchantName, assetId, currency, String.valueOf(asset.get("network")),
                amount, rate, fee, net, idempotencyKey);
        Map<String, Object> result = order(qrNo);
        result.put("idempotent", false);
        result.put("qrContent", qrContent(result));
        return result;
    }

    /**
     * 扫码支付：扣减付款账户可用余额，确认商户待结算负债并确认平台手续费收入。
     *
     * <p>订单状态条件更新先行，确保同一收款码只会被成功扣款一次；
     * 已支付订单重复调用返回原结果，不重复扣款。</p>
     */
    @Transactional
    public Map<String, Object> pay(String qrNo, long payerAccountId) {
        Map<String, Object> order = order(qrNo);
        if (QrPaymentStatus.PAID.code().equals(String.valueOf(order.get("status")))) {
            return paidResult(order);
        }
        if (!QrPaymentStatus.CREATED.code().equals(String.valueOf(order.get("status")))) {
            throw new BizException(ErrorCode.QR_NOT_PAYABLE, "当前状态不可支付: " + order.get("status"));
        }
        long assetId = ((Number) order.get("asset_id")).longValue();
        long merchantId = ((Number) order.get("merchant_id")).longValue();
        BigDecimal amount = new BigDecimal(String.valueOf(order.get("amount")));
        BigDecimal fee = new BigDecimal(String.valueOf(order.get("fee_amount")));
        accountService.requireActiveAccount(payerAccountId);
        accountService.requireAssetOpen(payerAccountId, assetId);
        int rows = jdbc.update("UPDATE qr_payment_order SET status = 'PAID', payer_account_id = ?, "
                        + "version = version + 1, updated_at = NOW(3) WHERE qr_no = ? AND status = 'CREATED'",
                payerAccountId, qrNo);
        if (rows == 0) {
            Map<String, Object> latest = order(qrNo);
            if (QrPaymentStatus.PAID.code().equals(String.valueOf(latest.get("status")))) {
                return paidResult(latest);
            }
            throw new BizException(ErrorCode.QR_PAYMENT_CONFLICT, "扫码支付单状态已被并发修改");
        }
        fundsService.merchantCollect(payerAccountId, assetId, merchantId, amount, fee, BusinessType.QR_PAYMENT.code(), qrNo,
                IdempotencyKeyPrefix.QR_PAYMENT.code() + qrNo);
        String ledgerNo = null;
        List<Map<String, Object>> ledgerRows = jdbc.queryForList(
                "SELECT transaction_no FROM ledger_transaction WHERE business_type = 'QR_PAYMENT' "
                        + "AND business_no = ? ORDER BY id DESC LIMIT 1", qrNo);
        if (!ledgerRows.isEmpty()) {
            ledgerNo = String.valueOf(ledgerRows.get(0).get("transaction_no"));
        }
        jdbc.update("UPDATE qr_payment_order SET ledger_transaction_no = ?, paid_at = NOW(3), updated_at = NOW(3) "
                + "WHERE qr_no = ?", ledgerNo, qrNo);
        return paidResult(order(qrNo));
    }

    public Map<String, Object> order(String qrNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM qr_payment_order WHERE qr_no = ?", qrNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.QR_NOT_FOUND, "扫码支付单不存在: " + qrNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    private Map<String, Object> paidResult(Map<String, Object> order) {
        Map<String, Object> result = new LinkedHashMap<>(order);
        result.put("idempotent", true);
        return result;
    }

    /**
     * 模拟二维码内容：真实实现为商户聚合码/动态码，这里仅返回可被扫码端识别的平台内串。
     */
    private String qrContent(Map<String, Object> order) {
        return "cherryfi://pay?qrNo=" + order.get("qr_no") + "&asset=" + order.get("currency")
                + "&amount=" + order.get("amount");
    }
}
