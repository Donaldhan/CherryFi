package com.cherryfi.custody;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.funds.FundsService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Custody 服务：链上充值 Mock 接入。
 *
 * <p>演示环境不连接区块链节点，由本服务模拟“链上监听器已发现并达到确认数”的事件：</p>
 * <ol>
 *   <li>按 {@code (chain_id, tx_hash, event_index)} 幂等写入链上交易与标准化事件；</li>
 *   <li>生成 {@code deposit_order} 充值订单；</li>
 *   <li>通过 Funds 入账（借方为链上钱包资产 1002），并在同一事务内写复式分录；</li>
 *   <li>写入 {@code external_transaction} 外部流水，供 Treasury/Reconciliation 使用。</li>
 * </ol>
 */
@Service
public class CustodyService {

    private final JdbcTemplate jdbc;
    private final AccountService accountService;
    private final FundsService fundsService;

    public CustodyService(JdbcTemplate jdbc, AccountService accountService, FundsService fundsService) {
        this.jdbc = jdbc;
        this.accountService = accountService;
        this.fundsService = fundsService;
    }

    /**
     * 模拟一笔已确认的链上充值。
     *
     * @param chainId     链 ID，必须与资产网络一致，如 ETHEREUM / BITCOIN / TRON / SOLANA
     * @param txHash      链上交易哈希
     * @param eventIndex  交易内事件序号，与 txHash 共同构成幂等键
     */
    @Transactional
    public Map<String, Object> simulateDeposit(long accountId, long assetId, BigDecimal amount, String chainId,
                                               String txHash, int eventIndex, Long blockNumber,
                                               String fromAddress, String toAddress) {
        Map<String, Object> asset = accountService.asset(assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        String network = String.valueOf(asset.get("network"));
        if (!"CRYPTO".equals(String.valueOf(asset.get("asset_type")))) {
            throw new BizException("CHAIN_ASSET_REQUIRED", "链上充值仅支持数字资产: " + currency);
        }
        if (!network.equals(chainId)) {
            throw new BizException("CHAIN_MISMATCH",
                    "资产 " + currency + " 属于网络 " + network + "，与请求的 " + chainId + " 不一致");
        }
        Map<String, Object> account = accountService.accountRow(accountId);
        if (!"USER".equals(String.valueOf(account.get("holder_type")))) {
            throw new BizException("INVALID_ACCOUNT_HOLDER", "链上充值只能入账到用户账户");
        }
        accountService.requireActiveAccount(accountId);
        accountService.requireAssetOpen(accountId, assetId);

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM deposit_order WHERE chain_id = ? AND tx_hash = ? AND event_index = ?",
                chainId, txHash, eventIndex);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            result.put("ledgerTransactionNo", ledgerNoOf(String.valueOf(result.get("deposit_no"))));
            return result;
        }

        long userId = ((Number) account.get("holder_id")).longValue();
        String depositNo = IdGen.no("CHD");
        String to = toAddress == null || toAddress.isBlank() ? "MOCK-DEPOSIT-" + accountId : toAddress;
        String eventType = hasContractAddress(assetId) ? "TOKEN_TRANSFER" : "NATIVE_TRANSFER";

        jdbc.update("INSERT INTO blockchain_transaction (chain_id, tx_hash, event_index, block_number, from_address, "
                        + "to_address, asset_id, amount, fee_amount, confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 12, 'CONFIRMED', NOW(3), NOW(3))",
                chainId, txHash, eventIndex, blockNumber, fromAddress, to, assetId, amount);
        jdbc.update("INSERT INTO blockchain_event (chain_id, tx_hash, event_index, event_type, asset_id, "
                        + "from_address, to_address, amount, block_number, confirmation_status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', NOW(3))",
                chainId, txHash, eventIndex, eventType, assetId, fromAddress, to, amount, blockNumber);
        jdbc.update("INSERT INTO deposit_order (deposit_no, user_id, account_id, asset_id, wallet_address_id, "
                        + "chain_id, tx_hash, event_index, amount, confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, 12, 'CREDITED', NOW(3), NOW(3))",
                depositNo, userId, accountId, assetId, chainId, txHash, eventIndex, amount);

        // 链上资产入账：借 1002 链上钱包资产，贷用户可用资金负债 2001
        fundsService.credit(accountId, assetId, amount, "CHAIN_DEPOSIT", depositNo,
                "CHAIN-DEP:" + chainId + ":" + txHash + ":" + eventIndex, "1002");
        // 同步一条外部流水，链上充值在 BANK/CHAIN 维度可直接匹配
        jdbc.update("INSERT INTO external_transaction (institution_code, external_transaction_id, transaction_type, "
                        + "direction, currency, amount, fee_amount, payment_reference, transaction_time, reconcile_status, "
                        + "created_at) VALUES (?, ?, 'CHAIN_DEPOSIT', 'CREDIT', ?, ?, 0, ?, NOW(3), 'MATCHED', NOW(3))",
                "CHAIN_" + chainId, chainId + ":" + txHash + ":" + eventIndex, currency, amount, depositNo);

        Map<String, Object> result = deposit(depositNo);
        result.put("idempotent", false);
        result.put("ledgerTransactionNo", ledgerNoOf(depositNo));
        return result;
    }

    public Map<String, Object> deposit(String depositNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.*, am.asset_code, am.network FROM deposit_order d JOIN asset_master am ON am.id = d.asset_id "
                        + "WHERE d.deposit_no = ?", depositNo);
        if (rows.isEmpty()) {
            throw new BizException("DEPOSIT_NOT_FOUND", "充值订单不存在: " + depositNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> deposits(long accountId) {
        return jdbc.queryForList(
                "SELECT d.deposit_no, d.chain_id, d.tx_hash, d.event_index, d.amount, d.confirmation_count, d.status, "
                        + "am.asset_code, d.created_at FROM deposit_order d JOIN asset_master am ON am.id = d.asset_id "
                        + "WHERE d.account_id = ? ORDER BY d.id DESC LIMIT 100", accountId);
    }

    private String ledgerNoOf(String depositNo) {
        List<String> rows = jdbc.queryForList(
                "SELECT transaction_no FROM ledger_transaction WHERE business_no = ? AND business_type = 'CHAIN_DEPOSIT' "
                        + "ORDER BY id DESC LIMIT 1", String.class, depositNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean hasContractAddress(long assetId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM asset_master WHERE id = ? "
                + "AND contract_address IS NOT NULL AND contract_address <> ''", Integer.class, assetId);
        return count != null && count > 0;
    }
}
