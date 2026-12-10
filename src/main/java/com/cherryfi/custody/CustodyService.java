package com.cherryfi.custody;

import com.cherryfi.common.constant.IdPrefix;
import com.cherryfi.common.constant.LedgerImpact;

import com.cherryfi.common.constant.ChainStatus;

import com.cherryfi.common.constant.AssetType;
import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.ChainEventType;
import com.cherryfi.common.constant.DefaultValue;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.HolderType;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.MockConstant;
import com.cherryfi.common.constant.SubjectCode;
import com.cherryfi.common.constant.WalletAddressType;
import com.cherryfi.common.constant.WithdrawalStatus;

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
 * Custody 服务：链上充值与提币 Mock。
 *
 * <p>演示环境不连接区块链节点、不接签名服务，由本服务模拟链上事件的完整生命周期：</p>
 * <ul>
 *   <li><b>充值</b>：按 {@code (chain_id, tx_hash, event_index)} 幂等写入链上交易/事件与充值单，
 *       通过 Funds 入账（借方 1002 链上钱包资产），并写外部流水；</li>
 *   <li><b>提币</b>：创建提币单并冻结 {@code amount + fee_amount}，模拟广播写入 {@code tx_hash}，
 *       确认时本金贷记 1002、用户手续费贷记 4002 收入；平台自付 Gas 记 5002 费用；失败时释放冻结。</li>
 *   <li><b>归集</b>：平台自有地址之间的链上划转，只记录链上交易与地址余额，不改变客户负债和 1002 总额，
 *       因此归集本金<b>不产生账务分录</b>；Gas 由平台自付，单独记为 5002 费用（跨币种，如 ERC20 归集消耗 ETH）。</li>
 * </ul>
 * <p>所有资金变更仍统一经 FundsService，在同一 MySQL 事务内完成余额、分录与外部流水。</p>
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

    // ------------------------------------------------------------------
    // 链上充值
    // ------------------------------------------------------------------

    /**
     * 模拟一笔已确认的链上充值。
     *
     * @param chainId    链 ID，必须与资产网络一致，如 ETHEREUM / BITCOIN / TRON / SOLANA
     * @param txHash     链上交易哈希
     * @param eventIndex 交易内事件序号，与 txHash 共同构成幂等键
     */
    @Transactional
    public Map<String, Object> simulateDeposit(long accountId, long assetId, BigDecimal amount, String chainId,
                                               String txHash, int eventIndex, Long blockNumber,
                                               String fromAddress, String toAddress) {
        Map<String, Object> asset = requireChainAccount(accountId, assetId, chainId);
        String currency = String.valueOf(asset.get("asset_code"));

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM deposit_order WHERE chain_id = ? AND tx_hash = ? AND event_index = ?",
                chainId, txHash, eventIndex);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            result.put("ledgerTransactionNo", ledgerNoOf(BusinessType.CHAIN_DEPOSIT.code(), String.valueOf(result.get("deposit_no"))));
            return result;
        }

        Map<String, Object> account = accountService.accountRow(accountId);
        long userId = ((Number) account.get("holder_id")).longValue();
        String depositNo = IdGen.no(IdPrefix.CHAIN_DEPOSIT.code());
        String to = toAddress == null || toAddress.isBlank() ? MockConstant.DEPOSIT_ADDRESS_PREFIX + accountId : toAddress;
        String eventType = hasContractAddress(assetId) ? ChainEventType.TOKEN_TRANSFER.code() : ChainEventType.NATIVE_TRANSFER.code();
        // 充值地址由平台控制，登记后可参与 CHAIN 对账勾稽
        ensurePlatformAddress(chainId, assetId, to, WalletAddressType.DEPOSIT.code());

        jdbc.update("INSERT INTO blockchain_transaction (chain_id, tx_hash, event_index, block_number, from_address, "
                        + "to_address, asset_id, amount, fee_amount, confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'CONFIRMED', NOW(3), NOW(3))",
                chainId, txHash, eventIndex, blockNumber, fromAddress, to, assetId, amount, MockConstant.CONFIRMATIONS);
        jdbc.update("INSERT INTO blockchain_event (chain_id, tx_hash, event_index, event_type, asset_id, "
                        + "from_address, to_address, amount, block_number, confirmation_status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', NOW(3))",
                chainId, txHash, eventIndex, eventType, assetId, fromAddress, to, amount, blockNumber);
        jdbc.update("INSERT INTO deposit_order (deposit_no, user_id, account_id, asset_id, wallet_address_id, "
                        + "chain_id, tx_hash, event_index, amount, confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, 'CREDITED', NOW(3), NOW(3))",
                depositNo, userId, accountId, assetId, chainId, txHash, eventIndex, amount, MockConstant.CONFIRMATIONS);

        // 链上资产入账：借 1002 链上钱包资产，贷用户可用资金负债 2001
        fundsService.credit(accountId, assetId, amount, BusinessType.CHAIN_DEPOSIT.code(), depositNo,
                IdempotencyKeyPrefix.CHAIN_DEPOSIT.code() + chainId + ":" + txHash + ":" + eventIndex, SubjectCode.CHAIN_WALLET_ASSET.code());
        // 同步一条外部流水，链上充值在 BANK/CHAIN 维度可直接匹配
        jdbc.update("INSERT INTO external_transaction (institution_code, external_transaction_id, transaction_type, "
                        + "direction, currency, amount, fee_amount, payment_reference, transaction_time, reconcile_status, "
                        + "created_at) VALUES (?, ?, 'CHAIN_DEPOSIT', 'CREDIT', ?, ?, 0, ?, NOW(3), 'MATCHED', NOW(3))",
                MockConstant.CHAIN_INSTITUTION_PREFIX + chainId, chainId + ":" + txHash + ":" + eventIndex, currency, amount, depositNo);

        Map<String, Object> result = deposit(depositNo);
        result.put("idempotent", false);
        result.put("ledgerTransactionNo", ledgerNoOf(BusinessType.CHAIN_DEPOSIT.code(), depositNo));
        return result;
    }

    public Map<String, Object> deposit(String depositNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.*, am.asset_code, am.network FROM deposit_order d JOIN asset_master am ON am.id = d.asset_id "
                        + "WHERE d.deposit_no = ?", depositNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.DEPOSIT_NOT_FOUND, "充值订单不存在: " + depositNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> deposits(long accountId) {
        return jdbc.queryForList(
                "SELECT d.deposit_no, d.chain_id, d.tx_hash, d.event_index, d.amount, d.confirmation_count, d.status, "
                        + "am.asset_code, d.created_at FROM deposit_order d JOIN asset_master am ON am.id = d.asset_id "
                        + "WHERE d.account_id = ? ORDER BY d.id DESC LIMIT 100", accountId);
    }

    // ------------------------------------------------------------------
    // 链上提币
    // ------------------------------------------------------------------

    /**
     * 创建链上提币单：冻结 {@code amount + feeAmount}，等待模拟广播。
     *
     * <p>幂等键落在冻结操作的 {@code funds_operation.idempotency_key} 上，重复请求返回同一提币单。
     * 用户手续费属于平台收入；Gas 由平台热钱包自付，可跨币种（如 ETH），在创建时登记。</p>
     */
    @Transactional
    public Map<String, Object> createWithdrawal(long accountId, long assetId, BigDecimal amount, BigDecimal feeAmount,
                                                String chainId, String toAddress, BigDecimal gasFeeAmount,
                                                Long gasAssetId, String gasPayerAddress, String idempotencyKey) {
        Map<String, Object> asset = requireChainAccount(accountId, assetId, chainId);
        String holdKey = IdempotencyKeyPrefix.CHAIN_WITHDRAWAL_HOLD.code() + idempotencyKey;
        List<Map<String, Object>> existingOps = jdbc.queryForList(
                "SELECT business_no FROM funds_operation WHERE idempotency_key = ?", holdKey);
        if (!existingOps.isEmpty()) {
            Map<String, Object> result = withdrawal(String.valueOf(existingOps.get(0).get("business_no")));
            result.put("idempotent", true);
            return result;
        }

        BigDecimal gasFee = gasFeeAmount == null ? BigDecimal.ZERO : gasFeeAmount;
        if (gasFee.signum() < 0) {
            throw new BizException(ErrorCode.INVALID_GAS_FEE, "Gas 费用不能为负数");
        }
        String gasPayer = null;
        if (gasFee.signum() > 0) {
            if (gasAssetId == null) {
                throw new BizException(ErrorCode.GAS_ASSET_REQUIRED, "支付 Gas 时必须指定 gasAssetId");
            }
            requireChainAsset(gasAssetId, chainId);
            gasPayer = gasPayerAddress == null || gasPayerAddress.isBlank()
                    ? MockConstant.HOT_WALLET_PREFIX + chainId : gasPayerAddress;
        }

        Map<String, Object> account = accountService.accountRow(accountId);
        long userId = ((Number) account.get("holder_id")).longValue();
        String withdrawalNo = IdGen.no(IdPrefix.CHAIN_WITHDRAWAL.code());
        BigDecimal total = amount.add(feeAmount);
        Map<String, Object> hold = fundsService.hold(accountId, assetId, BusinessType.CHAIN_WITHDRAWAL.code(), withdrawalNo,
                total, holdKey);
        jdbc.update("INSERT INTO withdrawal_order (withdrawal_no, user_id, account_id, asset_id, chain_id, "
                        + "to_address, amount, fee_amount, gas_asset_id, gas_fee_amount, gas_payer_address, hold_no, "
                        + "status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'FROZEN', NOW(3), NOW(3))",
                withdrawalNo, userId, accountId, assetId, chainId, toAddress, amount, feeAmount,
                gasFee.signum() > 0 ? gasAssetId : null, gasFee, gasPayer, hold.get("holdNo"));

        Map<String, Object> result = withdrawal(withdrawalNo);
        result.put("assetCode", asset.get("asset_code"));
        result.put("idempotent", false);
        return result;
    }

    /**
     * 模拟签名与广播：写入 tx_hash，状态 FROZEN → BROADCASTED。
     */
    @Transactional
    public Map<String, Object> broadcast(String withdrawalNo, String txHash) {
        Map<String, Object> order = withdrawal(withdrawalNo);
        String status = String.valueOf(order.get("status"));
        if (List.of(WithdrawalStatus.BROADCASTED.code(), WithdrawalStatus.CONFIRMED.code()).contains(status)) {
            if (!txHash.equals(order.get("tx_hash"))) {
                throw new BizException(ErrorCode.WITHDRAWAL_TX_CONFLICT, "提币单已绑定其他链上交易: " + order.get("tx_hash"));
            }
            order.put("idempotent", true);
            return order;
        }
        if (!WithdrawalStatus.FROZEN.code().equals(status)) {
            throw new BizException(ErrorCode.WITHDRAWAL_STATUS_INVALID, "当前状态不可广播: " + status);
        }
        int rows = jdbc.update("UPDATE withdrawal_order SET tx_hash = ?, signing_request_id = ?, "
                + "status = 'BROADCASTED', updated_at = NOW(3) WHERE withdrawal_no = ? AND status = 'FROZEN'",
                txHash, "SIGN-" + withdrawalNo, withdrawalNo);
        if (rows == 0) {
            throw new BizException(ErrorCode.WITHDRAWAL_STATUS_CONFLICT, "提币单状态已被并发修改");
        }
        return withdrawal(withdrawalNo);
    }

    /**
     * 模拟链上确认：本金贷记 1002、用户手续费贷记 4002 收入；平台自付 Gas 单独记 借 5002 / 贷 1002。
     */
    @Transactional
    public Map<String, Object> confirmWithdrawal(String withdrawalNo) {
        Map<String, Object> order = withdrawal(withdrawalNo);
        if (WithdrawalStatus.CONFIRMED.code().equals(order.get("status"))) {
            order.put("idempotent", true);
            return order;
        }
        if (!WithdrawalStatus.BROADCASTED.code().equals(order.get("status"))) {
            throw new BizException(ErrorCode.WITHDRAWAL_STATUS_INVALID, "只有已广播的提币单可以确认: " + order.get("status"));
        }
        long accountId = ((Number) order.get("account_id")).longValue();
        long assetId = ((Number) order.get("asset_id")).longValue();
        String chainId = String.valueOf(order.get("chain_id"));
        String txHash = String.valueOf(order.get("tx_hash"));
        BigDecimal amount = new BigDecimal(String.valueOf(order.get("amount")));
        BigDecimal fee = new BigDecimal(String.valueOf(order.get("fee_amount")));
        String currency = String.valueOf(order.get("asset_code"));
        String entity = String.valueOf(accountService.accountRow(accountId).get("entity_code"));

        // 借用户冻结负债(amount+fee) / 贷 1002 本金 / 贷 4002 手续费收入
        fundsService.commitWithFee(String.valueOf(order.get("hold_no")), amount, fee,
                IdempotencyKeyPrefix.CHAIN_WITHDRAWAL_COMMIT.code() + withdrawalNo, SubjectCode.CHAIN_WALLET_ASSET.code(), SubjectCode.WITHDRAWAL_FEE_REVENUE.code());
        ensurePlatformAddress(chainId, assetId, MockConstant.HOT_WALLET_PREFIX + chainId, WalletAddressType.SWEEP.code());

        Long gasAssetId = order.get("gas_asset_id") == null
                ? null : ((Number) order.get("gas_asset_id")).longValue();
        BigDecimal gasFee = new BigDecimal(String.valueOf(
                order.get("gas_fee_amount") == null ? 0 : order.get("gas_fee_amount")));
        String gasPayer = order.get("gas_payer_address") == null
                ? null : String.valueOf(order.get("gas_payer_address"));
        if (gasFee.signum() > 0) {
            // Gas 由平台热钱包以链原生币支付，单独记费用，不占用用户手续费
            ensurePlatformAddress(chainId, gasAssetId, gasPayer, WalletAddressType.SWEEP.code());
            fundsService.chargeChainGas(BusinessType.CHAIN_WITHDRAWAL_GAS.code(), withdrawalNo, gasAssetId, gasFee, entity,
                    IdempotencyKeyPrefix.CHAIN_WITHDRAWAL_GAS.code() + withdrawalNo);
        }

        jdbc.update("INSERT INTO blockchain_transaction (chain_id, tx_hash, event_index, block_number, from_address, "
                        + "to_address, asset_id, amount, fee_amount, gas_asset_id, gas_fee_amount, gas_payer_address, "
                        + "confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, 0, NULL, ?, ?, ?, ?, 0, ?, ?, ?, ?, 'CONFIRMED', NOW(3), NOW(3))",
                chainId, txHash, MockConstant.HOT_WALLET_PREFIX + chainId, order.get("to_address"), assetId, amount,
                gasAssetId, gasFee, gasPayer, MockConstant.CONFIRMATIONS);
        jdbc.update("INSERT INTO external_transaction (institution_code, external_transaction_id, transaction_type, "
                        + "direction, currency, amount, fee_amount, payment_reference, transaction_time, reconcile_status, "
                        + "created_at) VALUES (?, ?, 'CHAIN_WITHDRAWAL', 'DEBIT', ?, ?, 0, ?, NOW(3), 'MATCHED', NOW(3))",
                MockConstant.CHAIN_INSTITUTION_PREFIX + chainId, chainId + ":" + txHash + ":0", currency, amount, withdrawalNo);
        jdbc.update("UPDATE withdrawal_order SET status = 'CONFIRMED', updated_at = NOW(3) "
                + "WHERE withdrawal_no = ? AND status = 'BROADCASTED'", withdrawalNo);
        return withdrawal(withdrawalNo);
    }

    /**
     * 模拟链上失败：释放全部冻结，状态置为 FAILED。
     */
    @Transactional
    public Map<String, Object> failWithdrawal(String withdrawalNo) {
        Map<String, Object> order = withdrawal(withdrawalNo);
        if (WithdrawalStatus.FAILED.code().equals(order.get("status"))) {
            order.put("idempotent", true);
            return order;
        }
        if (!List.of(WithdrawalStatus.FROZEN.code(), WithdrawalStatus.BROADCASTED.code()).contains(String.valueOf(order.get("status")))) {
            throw new BizException(ErrorCode.WITHDRAWAL_STATUS_INVALID, "当前状态不可标记失败: " + order.get("status"));
        }
        BigDecimal total = new BigDecimal(String.valueOf(order.get("amount")))
                .add(new BigDecimal(String.valueOf(order.get("fee_amount"))));
        fundsService.release(String.valueOf(order.get("hold_no")), total, IdempotencyKeyPrefix.CHAIN_WITHDRAWAL_RELEASE.code() + withdrawalNo);
        jdbc.update("UPDATE withdrawal_order SET status = 'FAILED', updated_at = NOW(3) WHERE withdrawal_no = ?",
                withdrawalNo);
        return withdrawal(withdrawalNo);
    }

    public Map<String, Object> withdrawal(String withdrawalNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT w.*, am.asset_code, am.network FROM withdrawal_order w JOIN asset_master am ON am.id = w.asset_id "
                        + "WHERE w.withdrawal_no = ?", withdrawalNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.WITHDRAWAL_NOT_FOUND, "提币订单不存在: " + withdrawalNo);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    public List<Map<String, Object>> withdrawals(long accountId) {
        return jdbc.queryForList(
                "SELECT w.withdrawal_no, w.chain_id, w.to_address, w.amount, w.fee_amount, w.tx_hash, w.status, "
                        + "am.asset_code, w.created_at FROM withdrawal_order w JOIN asset_master am ON am.id = w.asset_id "
                        + "WHERE w.account_id = ? ORDER BY w.id DESC LIMIT 100", accountId);
    }

    // ------------------------------------------------------------------
    // 钱包归集
    // ------------------------------------------------------------------

    /**
     * 模拟一笔平台自有地址之间的链上归集（如充值地址 → 热钱包）。
     *
     * <p>归集本金不改变客户负债与 1002 链上钱包资产总额，因此不记账；但 Gas 由平台自付，
     * 归集 ERC20/TRC20 时消耗的是链原生币（如 ETH），需要跨币种单独记为费用：
     * 借 5002 链上网络手续费 / 贷 1002 链上钱包资产（gas 资产）。</p>
     */
    @Transactional
    public Map<String, Object> sweep(long assetId, String chainId, String fromAddress, String toAddress,
                                     BigDecimal amount, BigDecimal gasFeeAmount, Long gasAssetId,
                                     String gasPayerAddress, String legalEntityCode,
                                     String txHash, Long blockNumber) {
        Map<String, Object> asset = requireChainAsset(assetId, chainId);
        if (fromAddress.equals(toAddress)) {
            throw new BizException(ErrorCode.INVALID_SWEEP, "归集转出与转入地址不能相同");
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT * FROM blockchain_transaction WHERE chain_id = ? AND tx_hash = ? AND event_index = 0",
                chainId, txHash);
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("assetCode", asset.get("asset_code"));
            result.put("idempotent", true);
            result.put("ledgerImpact", LedgerImpact.NONE.code());
            return result;
        }
        BigDecimal gasFee = gasFeeAmount == null ? BigDecimal.ZERO : gasFeeAmount;
        if (gasFee.signum() < 0) {
            throw new BizException(ErrorCode.INVALID_GAS_FEE, "Gas 费用不能为负数");
        }
        String gasPayer = null;
        String gasCurrency = null;
        String entity = null;
        if (gasFee.signum() > 0) {
            if (gasAssetId == null) {
                throw new BizException(ErrorCode.GAS_ASSET_REQUIRED, "支付 Gas 时必须指定 gasAssetId");
            }
            Map<String, Object> gasAsset = requireChainAsset(gasAssetId, chainId);
            gasCurrency = String.valueOf(gasAsset.get("asset_code"));
            gasPayer = gasPayerAddress == null || gasPayerAddress.isBlank() ? fromAddress : gasPayerAddress;
            entity = requireLegalEntity(legalEntityCode);
        }
        BigDecimal fromBalance = addressNet(assetId, chainId, fromAddress);
        if (fromBalance.compareTo(amount) < 0) {
            throw new BizException(ErrorCode.SWEEP_EXCEEDED,
                    "归集金额超过地址余额: 余额=" + fromBalance + ", 请求=" + amount);
        }
        String eventType = hasContractAddress(assetId) ? ChainEventType.TOKEN_TRANSFER.code() : ChainEventType.NATIVE_TRANSFER.code();
        // 归集双方均为平台地址，登记后地址余额可参与 CHAIN 对账
        ensurePlatformAddress(chainId, assetId, fromAddress, WalletAddressType.SWEEP.code());
        ensurePlatformAddress(chainId, assetId, toAddress, WalletAddressType.SWEEP.code());
        jdbc.update("INSERT INTO blockchain_transaction (chain_id, tx_hash, event_index, block_number, from_address, "
                        + "to_address, asset_id, amount, fee_amount, gas_asset_id, gas_fee_amount, gas_payer_address, "
                        + "confirmation_count, status, created_at, updated_at) "
                        + "VALUES (?, ?, 0, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, 'CONFIRMED', NOW(3), NOW(3))",
                chainId, txHash, blockNumber, fromAddress, toAddress, assetId, amount,
                gasAssetId, gasFee, gasPayer, MockConstant.CONFIRMATIONS);
        jdbc.update("INSERT INTO blockchain_event (chain_id, tx_hash, event_index, event_type, asset_id, "
                        + "from_address, to_address, amount, block_number, confirmation_status, created_at) "
                        + "VALUES (?, ?, 0, ?, ?, ?, ?, ?, ?, 'CONFIRMED', NOW(3))",
                chainId, txHash, eventType, assetId, fromAddress, toAddress, amount, blockNumber);

        String gasLedgerTransactionNo = null;
        if (gasFee.signum() > 0) {
            // Gas 付款地址属于平台，登记后其原生币流出参与 CHAIN 对账
            ensurePlatformAddress(chainId, gasAssetId, gasPayer, WalletAddressType.SWEEP.code());
            fundsService.chargeChainGas(BusinessType.CHAIN_SWEEP_GAS.code(), chainId + ":" + txHash, gasAssetId, gasFee, entity,
                    IdempotencyKeyPrefix.CHAIN_SWEEP_GAS.code() + chainId + ":" + txHash);
            List<String> gasLtx = jdbc.queryForList("SELECT transaction_no FROM ledger_transaction "
                            + "WHERE business_type = 'CHAIN_SWEEP_GAS' AND business_no = ? ORDER BY id DESC LIMIT 1",
                    String.class, chainId + ":" + txHash);
            gasLedgerTransactionNo = gasLtx.isEmpty() ? null : gasLtx.get(0);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chainId", chainId);
        result.put("txHash", txHash);
        result.put("assetId", assetId);
        result.put("assetCode", asset.get("asset_code"));
        result.put("fromAddress", fromAddress);
        result.put("toAddress", toAddress);
        result.put("amount", amount);
        result.put("gasAssetId", gasAssetId);
        result.put("gasAssetCode", gasCurrency);
        result.put("gasFeeAmount", gasFee);
        result.put("gasPayerAddress", gasPayer);
        result.put("gasLedgerTransactionNo", gasLedgerTransactionNo);
        result.put("status", ChainStatus.CONFIRMED.code());
        result.put("ledgerImpact", LedgerImpact.NONE.code());
        result.put("idempotent", false);
        return result;
    }

    /**
     * 地址余额视图：按 {@code blockchain_transaction} 汇总流入减流出，仅用于演示归集前后分布。
     * Gas 由付款地址以链原生币支付，计入该 gas 资产的流出。
     */
    public Map<String, Object> addressBalance(long assetId, String chainId, String address) {
        Map<String, Object> asset = requireChainAsset(assetId, chainId);
        BigDecimal inflow = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM blockchain_transaction "
                        + "WHERE chain_id = ? AND asset_id = ? AND status = 'CONFIRMED' AND to_address = ?",
                BigDecimal.class, chainId, assetId, address);
        BigDecimal outflow = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM blockchain_transaction "
                        + "WHERE chain_id = ? AND asset_id = ? AND status = 'CONFIRMED' AND from_address = ?",
                BigDecimal.class, chainId, assetId, address);
        outflow = outflow.add(gasOutflow(assetId, chainId, address));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("address", address);
        result.put("chainId", chainId);
        result.put("assetId", assetId);
        result.put("assetCode", asset.get("asset_code"));
        result.put("inflow", inflow);
        result.put("outflow", outflow);
        result.put("balance", inflow.subtract(outflow));
        return result;
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    /**
     * 校验链上账户上下文：资产为 CRYPTO、链与资产网络一致、用户账户且已开通该资产。
     */
    private Map<String, Object> requireChainAccount(long accountId, long assetId, String chainId) {
        Map<String, Object> asset = requireChainAsset(assetId, chainId);
        Map<String, Object> account = accountService.accountRow(accountId);
        if (!HolderType.USER.code().equals(String.valueOf(account.get("holder_type")))) {
            throw new BizException(ErrorCode.INVALID_ACCOUNT_HOLDER, "链上业务只能操作用户账户");
        }
        accountService.requireActiveAccount(accountId);
        accountService.requireAssetOpen(accountId, assetId);
        return asset;
    }

    /**
     * 登记平台控制的链上地址，作为 CHAIN 对账的地址归属来源。
     * 重复登记幂等，地址唯一性由查询 + 唯一键兜底。
     */
    private void ensurePlatformAddress(String chainId, long assetId, String address, String addressType) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM wallet_address "
                + "WHERE chain_id = ? AND address = ? AND memo_tag IS NULL", Integer.class, chainId, address);
        if (exists != null && exists > 0) {
            return;
        }
        String walletNo = MockConstant.WALLET_NO_PREFIX + addressType + "-" + chainId + "-" + assetId;
        List<Long> walletIds = jdbc.queryForList("SELECT id FROM wallet WHERE wallet_no = ?", Long.class, walletNo);
        Long walletId;
        if (!walletIds.isEmpty()) {
            walletId = walletIds.get(0);
        } else {
            try {
                jdbc.update("INSERT INTO wallet (wallet_no, wallet_type, chain_id, asset_id, custody_provider, "
                                + "status, created_at, updated_at) VALUES (?, ?, ?, ?, 'MOCK', 'ACTIVE', NOW(3), NOW(3))",
                        walletNo, addressType, chainId, assetId);
            } catch (DuplicateKeyException ignore) {
                // 并发登记，钱包已存在
            }
            walletId = jdbc.queryForObject("SELECT id FROM wallet WHERE wallet_no = ?", Long.class, walletNo);
        }
        try {
            jdbc.update("INSERT INTO wallet_address (wallet_id, chain_id, address, memo_tag, address_type, status, "
                            + "created_at) VALUES (?, ?, ?, NULL, ?, 'ACTIVE', NOW(3))",
                    walletId, chainId, address, addressType);
        } catch (DuplicateKeyException ignore) {
            // 地址已登记
        }
    }

    /**
     * 校验资产为数字资产且链与资产网络一致。
     */
    private Map<String, Object> requireChainAsset(long assetId, String chainId) {
        Map<String, Object> asset = accountService.asset(assetId);
        String currency = String.valueOf(asset.get("asset_code"));
        String network = String.valueOf(asset.get("network"));
        if (!AssetType.CRYPTO.code().equals(String.valueOf(asset.get("asset_type")))) {
            throw new BizException(ErrorCode.CHAIN_ASSET_REQUIRED, "链上业务仅支持数字资产: " + currency);
        }
        if (!network.equals(chainId)) {
            throw new BizException(ErrorCode.CHAIN_MISMATCH,
                    "资产 " + currency + " 属于网络 " + network + "，与请求的 " + chainId + " 不一致");
        }
        return asset;
    }

    /**
     * 校验并返回法律实体编码；Gas 记账必须落在真实存在的实体上。
     */
    private String requireLegalEntity(String legalEntityCode) {
        String entity = legalEntityCode == null || legalEntityCode.isBlank() ? DefaultValue.LEGAL_ENTITY : legalEntityCode;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM legal_entity WHERE entity_code = ?",
                Integer.class, entity);
        if (count == null || count == 0) {
            throw new BizException(ErrorCode.LEGAL_ENTITY_NOT_FOUND, "法律实体不存在: " + entity);
        }
        return entity;
    }

    /**
     * 地址净余额 = 确认态链上交易流入 - 流出 - 该地址支付的 Gas（同资产）。
     */
    private BigDecimal addressNet(long assetId, String chainId, String address) {
        BigDecimal inflow = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM blockchain_transaction "
                        + "WHERE chain_id = ? AND asset_id = ? AND status = 'CONFIRMED' AND to_address = ?",
                BigDecimal.class, chainId, assetId, address);
        BigDecimal outflow = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM blockchain_transaction "
                        + "WHERE chain_id = ? AND asset_id = ? AND status = 'CONFIRMED' AND from_address = ?",
                BigDecimal.class, chainId, assetId, address);
        return inflow.subtract(outflow).subtract(gasOutflow(assetId, chainId, address));
    }

    /**
     * 地址以指定资产支付的 Gas 合计。
     */
    private BigDecimal gasOutflow(long assetId, String chainId, String address) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(gas_fee_amount), 0) FROM blockchain_transaction "
                        + "WHERE chain_id = ? AND gas_asset_id = ? AND status = 'CONFIRMED' AND gas_payer_address = ?",
                BigDecimal.class, chainId, assetId, address);
    }

    private String ledgerNoOf(String businessType, String businessNo) {
        List<String> rows = jdbc.queryForList(
                "SELECT transaction_no FROM ledger_transaction WHERE business_no = ? AND business_type = ? "
                        + "ORDER BY id DESC LIMIT 1", String.class, businessNo, businessType);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean hasContractAddress(long assetId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM asset_master WHERE id = ? "
                + "AND contract_address IS NOT NULL AND contract_address <> ''", Integer.class, assetId);
        return count != null && count > 0;
    }
}
