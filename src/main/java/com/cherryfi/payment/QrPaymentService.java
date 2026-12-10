package com.cherryfi.payment;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 稳定币扫码支付：用户用平台内 USDT/USDC 可用余额扫描商户收款码完成支付。
 *
 * <p>属于平台内部负债转移，账务为 {@code 借 2001 用户可用负债 / 贷 2002 商户待结算负债}，
 * 不产生链上交易，因此不改变 1002 链上钱包资产，也不进入 CHAIN 对账口径。</p>
 *
 * <p>扫码支付的稳定币来自链上充值/Custody 入账后形成的平台余额；真实链上收款需另走
 * 充值 + 归集流程，不在本模拟范围内。</p>
 */
@Service
public class QrPaymentService {

    /** 扫码支付仅支持稳定币，避免把法币或波动币种纳入商户收单口径。 */
    private static final Set<String> SUPPORTED_ASSETS = Set.of("USDT", "USDC");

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
     */
    @Transactional
    public Map<String, Object> createOrder(Long merchantId, String merchantName, long assetId, BigDecimal amount,
                                           String legalEntity, String idempotencyKey) {
        if (amount == null || amount.signum() <= 0) {
            throw new BizException("QR_AMOUNT_INVALID", "扫码支付金额必须大于零");
        }
        if (merchantName == null || merchantName.isBlank()) {
            throw new BizException("QR_MERCHANT_REQUIRED", "商户名称不能为空");
        }
        Map<String, Object> asset = accountService.asset(assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        if (!"CRYPTO".equals(String.valueOf(asset.get("asset_type")))
                || !SUPPORTED_ASSETS.contains(currency)) {
            throw new BizException("QR_ASSET_UNSUPPORTED", "扫码支付仅支持稳定币 USDT/USDC: " + currency);
        }
        String entity = legalEntity == null || legalEntity.isBlank() ? "US_ENTITY" : legalEntity;
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM qr_payment_order WHERE legal_entity = ? AND idempotency_key = ?",
                entity, idempotencyKey);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        String qrNo = IdGen.no("QRP");
        jdbc.update("INSERT INTO qr_payment_order (qr_no, legal_entity, merchant_id, merchant_name, asset_id, "
                        + "currency, network, amount, status, idempotency_key, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'CREATED', ?, 0, NOW(3), NOW(3))",
                qrNo, entity, merchantId, merchantName, assetId, currency, String.valueOf(asset.get("network")),
                amount, idempotencyKey);
        Map<String, Object> result = order(qrNo);
        result.put("idempotent", false);
        return result;
    }

    /**
     * 扫码支付：扣减付款账户可用余额，并确认商户待结算负债。
     *
     * <p>订单状态条件更新先行，确保同一收款码只会被成功扣款一次；
     * 已支付订单重复调用返回原结果，不重复扣款。</p>
     */
    @Transactional
    public Map<String, Object> pay(String qrNo, long payerAccountId) {
        Map<String, Object> order = order(qrNo);
        if ("PAID".equals(String.valueOf(order.get("status")))) {
            return paidResult(order);
        }
        if (!"CREATED".equals(String.valueOf(order.get("status")))) {
            throw new BizException("QR_NOT_PAYABLE", "当前状态不可支付: " + order.get("status"));
        }
        long assetId = ((Number) order.get("asset_id")).longValue();
        BigDecimal amount = new BigDecimal(String.valueOf(order.get("amount")));
        accountService.requireActiveAccount(payerAccountId);
        accountService.requireAssetOpen(payerAccountId, assetId);
        int rows = jdbc.update("UPDATE qr_payment_order SET status = 'PAID', payer_account_id = ?, "
                        + "version = version + 1, updated_at = NOW(3) WHERE qr_no = ? AND status = 'CREATED'",
                payerAccountId, qrNo);
        if (rows == 0) {
            Map<String, Object> latest = order(qrNo);
            if ("PAID".equals(String.valueOf(latest.get("status")))) {
                return paidResult(latest);
            }
            throw new BizException("QR_PAYMENT_CONFLICT", "扫码支付单状态已被并发修改");
        }
        fundsService.debit(payerAccountId, assetId, amount, "QR_PAYMENT", qrNo, "QR-PAY:" + qrNo, "2002");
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
            throw new BizException("QR_NOT_FOUND", "扫码支付单不存在: " + qrNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    private Map<String, Object> paidResult(Map<String, Object> order) {
        Map<String, Object> result = new LinkedHashMap<>(order);
        result.put("idempotent", true);
        return result;
    }
}
