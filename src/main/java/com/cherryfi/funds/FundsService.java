package com.cherryfi.funds;

import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.LedgerAccountNo;

import com.cherryfi.common.constant.AccountType;
import com.cherryfi.common.constant.BusinessEventType;
import com.cherryfi.common.constant.BusinessType;
import com.cherryfi.common.constant.EntryType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.HolderType;
import com.cherryfi.common.constant.IdempotencyKeyPrefix;
import com.cherryfi.common.constant.LedgerAccountType;
import com.cherryfi.common.constant.OperationType;
import com.cherryfi.common.constant.SubjectCode;

import com.cherryfi.account.AccountService;
import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.cherryfi.ledger.LedgerService;
import com.cherryfi.ledger.LedgerService.EntryLine;
import com.cherryfi.ledger.LedgerService.PostCommand;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 资金操作服务：所有资金余额变更的唯一入口。
 *
 * <p>HOLD/RELEASE/COMMIT/CREDIT/DEBIT/TRANSFER 在同一 MySQL 事务内完成：</p>
 * <ol>
 *   <li>幂等校验并写入 funds_operation；</li>
 *   <li>条件更新 account_balance，防止超扣；</li>
 *   <li>更新 account_hold；</li>
 *   <li>通过 LedgerService 写入复式分录并更新账务余额；</li>
 *   <li>写入 Outbox 后提交。</li>
 * </ol>
 * <p>任何一步失败整体回滚；业务模块不得绕过本服务直接修改余额。</p>
 */
@Service
public class FundsService {

    private final JdbcTemplate jdbc;
    private final AccountService accountService;
    private final LedgerService ledgerService;

    public FundsService(JdbcTemplate jdbc, AccountService accountService, LedgerService ledgerService) {
        this.jdbc = jdbc;
        this.accountService = accountService;
        this.ledgerService = ledgerService;
    }

    @Transactional
    public Map<String, Object> hold(long accountId, long assetId, String businessType, String businessNo,
                                    BigDecimal amount, String idempotencyKey) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayHold(existing);
        }
        accountService.requireActiveAccount(accountId);
        String opNo = createOperation(idempotencyKey, businessType, businessNo, OperationType.HOLD.code(), accountId, assetId, amount);
        int rows = jdbc.update("UPDATE account_balance SET available_balance = available_balance - ?, "
                        + "frozen_balance = frozen_balance + ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND available_balance >= ?",
                amount, amount, accountId, assetId, amount);
        if (rows == 0) {
            throw new BizException(ErrorCode.INSUFFICIENT_FUNDS, "可用余额不足，无法冻结 " + amount);
        }
        String holdNo = IdGen.no(OperationType.HOLD.code());
        jdbc.update("INSERT INTO account_hold (hold_no, account_id, asset_id, business_type, business_no, "
                        + "hold_amount, consumed_amount, released_amount, status, version, expired_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0, 0, 'ACTIVE', 0, NULL, NOW(3), NOW(3))",
                holdNo, accountId, assetId, businessType, businessNo, amount);

        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(accountId);
        ensureUserAccounts(accountId, assetId, entity, asset);
        ledgerService.post(new PostCommand(businessType, businessNo, OperationType.HOLD.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, OperationType.HOLD.code(),
                entity, asset.code, "冻结资金 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(userAvailable(accountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "可用资金负债转冻结"),
                        new EntryLine(userFrozen(accountId, assetId), asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "冻结资金负债"))));
        completeOperation(opNo);
        Map<String, Object> result = operationResult(opNo);
        result.put("holdNo", holdNo);
        return result;
    }

    @Transactional
    public Map<String, Object> release(String holdNo, BigDecimal amount, String idempotencyKey) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        Map<String, Object> hold = requireHold(holdNo);
        long accountId = ((Number) hold.get("account_id")).longValue();
        long assetId = ((Number) hold.get("asset_id")).longValue();
        BigDecimal remaining = remaining(hold);
        if (amount.compareTo(remaining) > 0) {
            throw new BizException(ErrorCode.HOLD_EXCEEDED, "释放金额超过剩余冻结: " + remaining);
        }
        String opNo = createOperation(idempotencyKey, String.valueOf(hold.get("business_type")),
                String.valueOf(hold.get("business_no")), OperationType.RELEASE.code(), accountId, assetId, amount);
        int holdRows = jdbc.update("UPDATE account_hold SET released_amount = released_amount + ?, status = "
                        + "CASE WHEN hold_amount - consumed_amount - (released_amount + ?) = 0 THEN 'RELEASED' "
                        + "ELSE 'PARTIALLY_RELEASED' END, version = version + 1, updated_at = NOW(3) "
                        + "WHERE hold_no = ? AND (hold_amount - consumed_amount - released_amount) >= ?",
                amount, amount, holdNo, amount);
        if (holdRows == 0) {
            throw new BizException(ErrorCode.HOLD_EXCEEDED, "冻结单剩余金额不足");
        }
        int rows = jdbc.update("UPDATE account_balance SET available_balance = available_balance + ?, "
                        + "frozen_balance = frozen_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND frozen_balance >= ?",
                amount, amount, accountId, assetId, amount);
        if (rows == 0) {
            throw new BizException(ErrorCode.FROZEN_INSUFFICIENT, "冻结余额不足，无法释放");
        }
        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(accountId);
        ensureUserAccounts(accountId, assetId, entity, asset);
        ledgerService.post(new PostCommand(String.valueOf(hold.get("business_type")),
                String.valueOf(hold.get("business_no")), OperationType.RELEASE.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, OperationType.RELEASE.code(),
                entity, asset.code, "释放冻结资金 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(userFrozen(accountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "冻结资金负债转回可用"),
                        new EntryLine(userAvailable(accountId, assetId), asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "可用资金负债"))));
        completeOperation(opNo);
        return operationResult(opNo);
    }

    /**
     * 消耗冻结资金（最终扣款）。creditSubjectCode 决定贷方归属：提现记银行存款 1001，卡清算记卡组织待结算 2004。
     */
    @Transactional
    public Map<String, Object> commit(String holdNo, BigDecimal amount, String idempotencyKey,
                                      String creditSubjectCode) {
        return commitWithFee(holdNo, amount, BigDecimal.ZERO, idempotencyKey, creditSubjectCode, null);
    }

    /**
     * 消耗冻结资金并拆分本金与手续费：本金贷记 creditSubjectCode，手续费贷记 feeSubjectCode。
     *
     * <p>提币场景下用户支付的 fee 留在平台，属于收入而非资产流出，因此不能与本金一起贷记 1002。</p>
     */
    @Transactional
    public Map<String, Object> commitWithFee(String holdNo, BigDecimal amount, BigDecimal feeAmount,
                                             String idempotencyKey, String creditSubjectCode,
                                             String feeSubjectCode) {
        BigDecimal fee = feeAmount == null ? BigDecimal.ZERO : feeAmount;
        if (fee.signum() > 0 && (feeSubjectCode == null || feeSubjectCode.isBlank())) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "收取手续费时必须指定收入科目");
        }
        List<PlatformLine> lines = fee.signum() > 0
                ? List.of(new PlatformLine(feeSubjectCode, EntryType.CREDIT.code(), fee, "平台手续费收入"))
                : List.of();
        return commitCore(holdNo, amount, fee, idempotencyKey, creditSubjectCode, null, null, lines);
    }

    /**
     * 消耗冻结资金并按费用明细拆分记账（卡清算使用）。
     *
     * <p>principal 为清算本金，userFee 为持卡人承担的费用，两者共同消耗冻结资金；
     * extraLines 承载平台侧其余分录（手续费收入、卡组织费用、交换费应收），
     * 其借贷净额由账务层平衡校验兜底，业务参数不合法时整笔回滚。</p>
     */
    @Transactional
    public Map<String, Object> commitWithFees(String holdNo, BigDecimal principal, BigDecimal userFee,
                                              String idempotencyKey, String creditSubjectCode,
                                              String businessType, String businessNo,
                                              List<PlatformLine> extraLines) {
        return commitCore(holdNo, principal, userFee == null ? BigDecimal.ZERO : userFee, idempotencyKey,
                creditSubjectCode, businessType, businessNo, extraLines == null ? List.of() : extraLines);
    }

    /**
     * 冻结资金扣款核心逻辑。
     *
     * <p>businessType / businessNo 为空时沿用冻结单上的业务维度；卡清算显式传入
     * {@code CARD_CLEARING + clearingNo}，让同一授权的多次清算各自产生独立账务交易。</p>
     */
    private Map<String, Object> commitCore(String holdNo, BigDecimal amount, BigDecimal fee,
                                           String idempotencyKey, String creditSubjectCode,
                                           String businessType, String businessNo, List<PlatformLine> extraLines) {
        if (amount == null || amount.signum() <= 0 || fee.signum() < 0) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "扣款本金必须大于零，手续费不能为负");
        }
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        Map<String, Object> hold = requireHold(holdNo);
        long accountId = ((Number) hold.get("account_id")).longValue();
        long assetId = ((Number) hold.get("asset_id")).longValue();
        BigDecimal total = amount.add(fee);
        BigDecimal remaining = remaining(hold);
        if (total.compareTo(remaining) > 0) {
            throw new BizException(ErrorCode.HOLD_EXCEEDED, "扣款金额超过剩余冻结: " + remaining);
        }
        String bizType = businessType == null ? String.valueOf(hold.get("business_type")) : businessType;
        String bizNo = businessNo == null ? String.valueOf(hold.get("business_no")) : businessNo;
        String opNo = createOperation(idempotencyKey, bizType, bizNo, OperationType.COMMIT.code(), accountId, assetId, total);
        int holdRows = jdbc.update("UPDATE account_hold SET consumed_amount = consumed_amount + ?, status = "
                        + "CASE WHEN hold_amount - (consumed_amount + ?) - released_amount = 0 THEN 'CONSUMED' "
                        + "ELSE 'PARTIALLY_CONSUMED' END, version = version + 1, updated_at = NOW(3) "
                        + "WHERE hold_no = ? AND (hold_amount - consumed_amount - released_amount) >= ?",
                total, total, holdNo, total);
        if (holdRows == 0) {
            throw new BizException(ErrorCode.HOLD_EXCEEDED, "冻结单剩余金额不足");
        }
        int rows = jdbc.update("UPDATE account_balance SET total_balance = total_balance - ?, "
                        + "frozen_balance = frozen_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND frozen_balance >= ? AND total_balance >= ?",
                total, total, accountId, assetId, total, total);
        if (rows == 0) {
            throw new BizException(ErrorCode.FROZEN_INSUFFICIENT, "冻结余额不足，无法扣款");
        }
        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(accountId);
        ensureUserAccounts(accountId, assetId, entity, asset);
        List<EntryLine> entries = new java.util.ArrayList<>();
        entries.add(new EntryLine(userFrozen(accountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                total, "用户冻结资金负债"));
        entries.add(new EntryLine(ensurePlatform(creditSubjectCode, entity, asset), asset.code, asset.network,
                EntryType.CREDIT.code(), amount, "平台结算/银行科目"));
        for (PlatformLine line : extraLines) {
            if (line.amount() == null || line.amount().signum() <= 0) {
                throw new BizException(ErrorCode.INVALID_AMOUNT, "记账金额必须大于零: " + line.subjectCode());
            }
            entries.add(new EntryLine(ensurePlatform(line.subjectCode(), entity, asset), asset.code, asset.network,
                    line.entryType(), line.amount(), line.memo()));
        }
        ledgerService.post(new PostCommand(bizType, bizNo, OperationType.COMMIT.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, OperationType.COMMIT.code(),
                entity, asset.code, "冻结资金扣款 " + total + " " + asset.code, null, entries));
        completeOperation(opNo);
        return operationResult(opNo);
    }

    /**
     * 平台科目间记账（无用户账户参与），用于卡结算等平台自有资金交割。
     *
     * <p>支持多行分录：结算完成时借记 2004 应付、贷记 1102 交换费应收与 1001 银行存款。</p>
     */
    @Transactional
    public Map<String, Object> platformPost(String entity, long assetId, String businessType, String businessNo,
                                            String idempotencyKey, String description, List<PlatformLine> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "平台记账至少需要一条分录");
        }
        AssetInfo asset = asset(assetId);
        List<EntryLine> entries = new java.util.ArrayList<>();
        for (PlatformLine line : lines) {
            if (line.amount() == null || line.amount().signum() <= 0) {
                throw new BizException(ErrorCode.INVALID_AMOUNT, "记账金额必须大于零: " + line.subjectCode());
            }
            entries.add(new EntryLine(ensurePlatform(line.subjectCode(), entity, asset), asset.code, asset.network,
                    line.entryType(), line.amount(), line.memo()));
        }
        return ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.POST.code(),
                idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, EntryType.DEBIT.code(), entity,
                asset.code, description, null, entries));
    }

    /**
     * 增加资金（入金/退款）。debitSubjectCode 决定借方归属，默认支付渠道应收 1101。
     */
    @Transactional
    public Map<String, Object> credit(long accountId, long assetId, BigDecimal amount, String businessType,
                                      String businessNo, String idempotencyKey, String debitSubjectCode) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        accountService.requireActiveAccount(accountId);
        accountService.requireAssetOpen(accountId, assetId);
        String opNo = createOperation(idempotencyKey, businessType, businessNo, EntryType.CREDIT.code(), accountId, assetId, amount);
        jdbc.update("UPDATE account_balance SET total_balance = total_balance + ?, "
                        + "available_balance = available_balance + ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ?",
                amount, amount, accountId, assetId);
        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(accountId);
        ensureUserAccounts(accountId, assetId, entity, asset);
        String debitAccount = ensurePlatform(debitSubjectCode, entity, asset);
        ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.POST.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, EntryType.CREDIT.code(),
                entity, asset.code, "资金入账 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(debitAccount, asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "平台渠道应收/资产"),
                        new EntryLine(userAvailable(accountId, assetId), asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "用户可用资金负债"))));
        completeOperation(opNo);
        return operationResult(opNo);
    }

    /**
     * 直接扣减可用资金（退款、冲正外呼等场景）。
     */
    @Transactional
    public Map<String, Object> debit(long accountId, long assetId, BigDecimal amount, String businessType,
                                     String businessNo, String idempotencyKey, String creditSubjectCode) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        accountService.requireActiveAccount(accountId);
        String opNo = createOperation(idempotencyKey, businessType, businessNo, EntryType.DEBIT.code(), accountId, assetId, amount);
        int rows = jdbc.update("UPDATE account_balance SET total_balance = total_balance - ?, "
                        + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND available_balance >= ?",
                amount, amount, accountId, assetId, amount);
        if (rows == 0) {
            throw new BizException(ErrorCode.INSUFFICIENT_FUNDS, "可用余额不足，无法扣款");
        }
        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(accountId);
        ensureUserAccounts(accountId, assetId, entity, asset);
        String creditAccount = ensurePlatform(creditSubjectCode, entity, asset);
        ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.POST.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, EntryType.DEBIT.code(),
                entity, asset.code, "资金扣减 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(userAvailable(accountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "用户可用资金负债"),
                        new EntryLine(creditAccount, asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "平台渠道应收/结算科目"))));
        completeOperation(opNo);
        return operationResult(opNo);
    }

    /**
     * 平台承担链上 Gas 费用：借 5002 链上网络手续费 / 贷 1002 链上钱包资产。
     *
     * <p>Gas 由平台自有钱包支付，不涉及用户账户余额，因此不走 account_balance 与 funds_operation，
     * 只写账务分录；幂等由账务业务唯一键兜底。</p>
     */
    @Transactional
    public Map<String, Object> chargeChainGas(String businessType, String businessNo, long gasAssetId,
                                              BigDecimal amount, String legalEntity, String idempotencyKey) {
        if (amount == null || amount.signum() <= 0) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "Gas 费用必须大于零");
        }
        AssetInfo asset = asset(gasAssetId);
        String expenseAccount = ensurePlatform(SubjectCode.CHAIN_NETWORK_FEE.code(), legalEntity, asset);
        String assetAccount = ensurePlatform(SubjectCode.CHAIN_WALLET_ASSET.code(), legalEntity, asset);
        return ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.GAS_FEE.code(),
                idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX, BusinessEventType.GAS_FEE.code(), legalEntity, asset.code,
                "链上网络手续费 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(expenseAccount, asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "平台链上网络手续费"),
                        new EntryLine(assetAccount, asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "链上钱包资产支付 Gas"))));
    }

    /**
     * 商户扫码收款：扣减付款账户可用余额，确认商户待结算负债，并按费率确认平台收入。
     *
     * <p>账务为 {@code 借 2001 用户可用负债(amount) / 贷 2002 商户待结算(净额) /
     * 贷 4003 商户收款手续费收入(fee)}。商户待结算按商户独立开立 2002 明细账户，
     * 与卡清算使用的平台 2004 卡组织待结算分开，便于按商户核对应结未结。</p>
     */
    @Transactional
    public Map<String, Object> merchantCollect(long payerAccountId, long assetId, long merchantId,
                                               BigDecimal amount, BigDecimal feeAmount, String businessType,
                                               String businessNo, String idempotencyKey) {
        BigDecimal fee = feeAmount == null ? BigDecimal.ZERO : feeAmount;
        if (amount == null || amount.signum() <= 0) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "收款金额必须大于零");
        }
        if (fee.signum() < 0 || fee.compareTo(amount) >= 0) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "收款手续费不能为负且必须小于收款金额");
        }
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        accountService.requireActiveAccount(payerAccountId);
        accountService.requireAssetOpen(payerAccountId, assetId);
        String opNo = createOperation(idempotencyKey, businessType, businessNo, EntryType.DEBIT.code(),
                payerAccountId, assetId, amount);
        int rows = jdbc.update("UPDATE account_balance SET total_balance = total_balance - ?, "
                        + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND available_balance >= ?",
                amount, amount, payerAccountId, assetId, amount);
        if (rows == 0) {
            throw new BizException(ErrorCode.INSUFFICIENT_FUNDS, "可用余额不足，无法完成扫码支付");
        }
        AssetInfo asset = asset(assetId);
        String entity = accountService.legalEntityCodeOfAccount(payerAccountId);
        ensureUserAccounts(payerAccountId, assetId, entity, asset);
        List<EntryLine> entries = new java.util.ArrayList<>();
        entries.add(new EntryLine(userAvailable(payerAccountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                amount, "用户可用资金负债"));
        entries.add(new EntryLine(merchantPayable(merchantId, entity, asset), asset.code, asset.network, EntryType.CREDIT.code(),
                amount.subtract(fee), "商户待结算负债"));
        if (fee.signum() > 0) {
            entries.add(new EntryLine(ensurePlatform(SubjectCode.MERCHANT_FEE_REVENUE.code(), entity, asset), asset.code, asset.network,
                    EntryType.CREDIT.code(), fee, "商户收款手续费收入"));
        }
        ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.POST.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX,
                BusinessType.QR_PAYMENT.code(), entity, asset.code, "扫码支付 " + amount + " " + asset.code, null, entries));
        completeOperation(opNo);
        return operationResult(opNo);
    }

    /**
     * 商户待结算账户号：按商户维度独立开立 2002 明细账户。
     */
    private String merchantPayable(long merchantId, String entity, AssetInfo asset) {
        String accountNo = LedgerAccountNo.merchantPayable(merchantId, entity, asset.code, asset.network());
        return ledgerService.ensureAccount(accountNo, HolderType.MERCHANT.code(), String.valueOf(merchantId), SubjectCode.MERCHANT_PAYABLE.code(),
                entity, asset.code, asset.network, LedgerAccountType.MERCHANT_PAYABLE.code());
    }

    /**
     * 内部转账：两个账户必须同一法律实体、同一资产，按固定顺序更新以降低死锁概率。
     */
    @Transactional
    public Map<String, Object> transfer(long fromAccountId, long fromAssetId, long toAccountId, long toAssetId,
                                        BigDecimal amount, String idempotencyKey) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        if (fromAssetId != toAssetId) {
            throw new BizException(ErrorCode.TRANSFER_ASSET_MISMATCH, "内部转账暂只支持同一资产");
        }
        String fromEntity = accountService.legalEntityCodeOfAccount(fromAccountId);
        String toEntity = accountService.legalEntityCodeOfAccount(toAccountId);
        if (!fromEntity.equals(toEntity)) {
            throw new BizException(ErrorCode.TRANSFER_ENTITY_MISMATCH, "跨法律实体转账不允许直接执行");
        }
        accountService.requireActiveAccount(fromAccountId);
        accountService.requireActiveAccount(toAccountId);
        String businessNo = IdGen.no(IdPrefix.TRANSFER.code());
        String opNo = createOperation(idempotencyKey, BusinessType.INTERNAL_TRANSFER.code(), businessNo, OperationType.TRANSFER.code(),
                fromAccountId, fromAssetId, amount);
        int fromRows = jdbc.update("UPDATE account_balance SET total_balance = total_balance - ?, "
                        + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND available_balance >= ?",
                amount, amount, fromAccountId, fromAssetId, amount);
        if (fromRows == 0) {
            throw new BizException(ErrorCode.INSUFFICIENT_FUNDS, "转出账户可用余额不足");
        }
        jdbc.update("UPDATE account_balance SET total_balance = total_balance + ?, "
                        + "available_balance = available_balance + ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ?", amount, amount, toAccountId, toAssetId);
        AssetInfo asset = asset(fromAssetId);
        accountService.requireActiveAccount(toAccountId);
        ensureUserAccounts(fromAccountId, fromAssetId, fromEntity, asset);
        ensureUserAccounts(toAccountId, toAssetId, toEntity, asset);
        ledgerService.post(new PostCommand(BusinessType.INTERNAL_TRANSFER.code(), businessNo, BusinessEventType.POST.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX,
                OperationType.TRANSFER.code(), fromEntity, asset.code, "内部转账 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(userAvailable(fromAccountId, fromAssetId), asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "转出方可用资金负债"),
                        new EntryLine(userAvailable(toAccountId, toAssetId), asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "转入方可用资金负债"))));
        completeOperation(opNo);
        Map<String, Object> result = operationResult(opNo);
        result.put("businessNo", businessNo);
        return result;
    }

    /**
     * 资金账户 → 统一交易账户划转：仅允许同持有人、同法律实体、同资产，
     * 账户类型必须为 FUNDING → TRADING/UNIFIED_TRADING。
     */
    @Transactional
    public Map<String, Object> fundingToTrading(long fromAccountId, long toAccountId, long assetId,
                                                BigDecimal amount, String idempotencyKey) {
        return userAccountTransfer(fromAccountId, toAccountId, assetId, amount, idempotencyKey,
                BusinessType.FUNDING_TO_TRADING.code(), java.util.Set.of(AccountType.FUNDING.code()),
                java.util.Set.of(AccountType.TRADING.code(), AccountType.UNIFIED_TRADING.code()));
    }

    /**
     * 统一交易账户 → 资金账户划转（交易账户出金回资金账户）。
     */
    @Transactional
    public Map<String, Object> tradingToFunding(long fromAccountId, long toAccountId, long assetId,
                                                BigDecimal amount, String idempotencyKey) {
        return userAccountTransfer(fromAccountId, toAccountId, assetId, amount, idempotencyKey,
                BusinessType.TRADING_TO_FUNDING.code(), java.util.Set.of(AccountType.TRADING.code(), AccountType.UNIFIED_TRADING.code()),
                java.util.Set.of(AccountType.FUNDING.code()));
    }

    /**
     * 同一持有人账户间划转：不改变客户总负债，只做 2001 可用资金负债的账户间重分类。
     */
    private Map<String, Object> userAccountTransfer(long fromAccountId, long toAccountId, long assetId,
                                                    BigDecimal amount, String idempotencyKey, String businessType,
                                                    java.util.Set<String> allowedFromTypes,
                                                    java.util.Set<String> allowedToTypes) {
        Map<String, Object> existing = findOperation(idempotencyKey);
        if (existing != null) {
            return replayOperation(existing);
        }
        Map<String, Object> from = accountService.accountRow(fromAccountId);
        Map<String, Object> to = accountService.accountRow(toAccountId);
        if (!String.valueOf(from.get("holder_type")).equals(String.valueOf(to.get("holder_type")))
                || !String.valueOf(from.get("holder_id")).equals(String.valueOf(to.get("holder_id")))) {
            throw new BizException(ErrorCode.HOLDER_MISMATCH, "只能在同一持有人下的账户之间划转");
        }
        if (!String.valueOf(from.get("entity_code")).equals(String.valueOf(to.get("entity_code")))) {
            throw new BizException(ErrorCode.TRANSFER_ENTITY_MISMATCH, "跨法律实体划转不允许直接执行");
        }
        if (!allowedFromTypes.contains(String.valueOf(from.get("account_type")))) {
            throw new BizException(ErrorCode.ACCOUNT_TYPE_INVALID, "转出账户类型不支持: " + from.get("account_type"));
        }
        if (!allowedToTypes.contains(String.valueOf(to.get("account_type")))) {
            throw new BizException(ErrorCode.ACCOUNT_TYPE_INVALID, "转入账户类型不支持: " + to.get("account_type"));
        }
        accountService.requireActiveAccount(fromAccountId);
        accountService.requireActiveAccount(toAccountId);
        accountService.requireAssetOpen(fromAccountId, assetId);
        accountService.requireAssetOpen(toAccountId, assetId);

        String businessNo = IdGen.no(IdPrefix.TRANSFER.code());
        String opNo = createOperation(idempotencyKey, businessType, businessNo, OperationType.TRANSFER.code(),
                fromAccountId, assetId, amount);
        int fromRows = jdbc.update("UPDATE account_balance SET total_balance = total_balance - ?, "
                        + "available_balance = available_balance - ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ? AND available_balance >= ?",
                amount, amount, fromAccountId, assetId, amount);
        if (fromRows == 0) {
            throw new BizException(ErrorCode.INSUFFICIENT_FUNDS, "转出账户可用余额不足");
        }
        jdbc.update("UPDATE account_balance SET total_balance = total_balance + ?, "
                        + "available_balance = available_balance + ?, version = version + 1, updated_at = NOW(3) "
                        + "WHERE account_id = ? AND asset_id = ?", amount, amount, toAccountId, assetId);
        AssetInfo asset = asset(assetId);
        String entity = String.valueOf(from.get("entity_code"));
        ensureUserAccounts(fromAccountId, assetId, entity, asset);
        ensureUserAccounts(toAccountId, assetId, entity, asset);
        ledgerService.post(new PostCommand(businessType, businessNo, BusinessEventType.POST.code(), idempotencyKey + IdempotencyKeyPrefix.LEDGER_SUFFIX,
                OperationType.TRANSFER.code(), entity, asset.code, "资金账户/交易账户划转 " + amount + " " + asset.code, null,
                List.of(
                        new EntryLine(userAvailable(fromAccountId, assetId), asset.code, asset.network, EntryType.DEBIT.code(),
                                amount, "转出方可用资金负债"),
                        new EntryLine(userAvailable(toAccountId, assetId), asset.code, asset.network, EntryType.CREDIT.code(),
                                amount, "转入方可用资金负债"))));
        completeOperation(opNo);
        Map<String, Object> result = operationResult(opNo);
        result.put("businessNo", businessNo);
        return result;
    }

    public List<Map<String, Object>> operations(String businessType, String businessNo) {
        return jdbc.queryForList("SELECT operation_no, operation_type, account_id, asset_id, amount, status, "
                + "created_at FROM funds_operation WHERE business_type = ? AND business_no = ? ORDER BY id",
                businessType, businessNo);
    }

    public Map<String, Object> holdDetail(String holdNo) {
        Map<String, Object> hold = requireHold(holdNo);
        Map<String, Object> result = new LinkedHashMap<>(hold);
        result.put("remaining_amount", remaining(hold));
        return result;
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private record AssetInfo(long id, String code, String network, String type) {
    }

    /**
     * 平台侧分录行：subjectCode 决定科目，entryType 决定借贷方向。
     */
    public record PlatformLine(String subjectCode, String entryType, BigDecimal amount, String memo) {
    }

    private AssetInfo asset(long assetId) {
        Map<String, Object> row = accountService.asset(assetId);
        return new AssetInfo(assetId, String.valueOf(row.get("asset_code")),
                String.valueOf(row.get("network")), String.valueOf(row.get("asset_type")));
    }

    private String userAvailable(long accountId, long assetId) {
        return LedgerAccountNo.user(accountId, assetId, SubjectCode.USER_AVAILABLE_LIABILITY);
    }

    private String userFrozen(long accountId, long assetId) {
        return LedgerAccountNo.user(accountId, assetId, SubjectCode.USER_FROZEN_LIABILITY);
    }

    private void ensureUserAccounts(long accountId, long assetId, String entity, AssetInfo asset) {
        ledgerService.ensureAccount(userAvailable(accountId, assetId), HolderType.USER.code(), String.valueOf(accountId),
                SubjectCode.USER_AVAILABLE_LIABILITY.code(), entity, asset.code, asset.network, LedgerAccountType.USER_AVAILABLE_LIABILITY.code());
        ledgerService.ensureAccount(userFrozen(accountId, assetId), HolderType.USER.code(), String.valueOf(accountId),
                SubjectCode.USER_FROZEN_LIABILITY.code(), entity, asset.code, asset.network, LedgerAccountType.USER_FROZEN_LIABILITY.code());
    }

    /**
     * 开立平台明细账户。
     *
     * <p>平台账户只能持有平台科目：用户科目 2001/2003 与商户科目 2002 必须按用户/商户维度开立，
     * 混入平台账户会让科目归属口径失真，因此这里直接拒绝。</p>
     */
    private String ensurePlatform(String subjectCode, String entity, AssetInfo asset) {
        SubjectCode subject = SubjectCode.of(subjectCode);
        if (subject == null || !subject.isPlatform()) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "平台账户不能使用非平台科目: " + subjectCode);
        }
        String accountNo = ledgerService.platformAccountNo(subject.code(), entity, asset.code, asset.network);
        return ledgerService.ensureAccount(accountNo, HolderType.PLATFORM.code(), HolderType.PLATFORM.code(), subject.code(), entity,
                asset.code, asset.network, LedgerAccountType.platform(subject));
    }

    private Map<String, Object> findOperation(String idempotencyKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT operation_no, operation_type, business_type, business_no, account_id, asset_id, amount, status "
                        + "FROM funds_operation WHERE idempotency_key = ?", idempotencyKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String createOperation(String idempotencyKey, String businessType, String businessNo, String type,
                                   long accountId, long assetId, BigDecimal amount) {
        String opNo = IdGen.no(IdPrefix.FUNDS_OPERATION.code());
        try {
            jdbc.update("INSERT INTO funds_operation (operation_no, idempotency_key, business_type, business_no, "
                            + "operation_type, account_id, asset_id, amount, status, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PROCESSING', NOW(3), NOW(3))",
                    opNo, idempotencyKey, businessType, businessNo, type, accountId, assetId, amount);
        } catch (DuplicateKeyException e) {
            throw new BizException(ErrorCode.DUPLICATE_OPERATION, "资金操作已存在: " + idempotencyKey);
        }
        return opNo;
    }

    private void completeOperation(String opNo) {
        jdbc.update("UPDATE funds_operation SET status = 'COMPLETED', updated_at = NOW(3) WHERE operation_no = ?", opNo);
    }

    private Map<String, Object> operationResult(String opNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT operation_no, operation_type, business_type, business_no, account_id, asset_id, amount, status "
                        + "FROM funds_operation WHERE operation_no = ?", opNo);
        return new LinkedHashMap<>(rows.get(0));
    }

    private Map<String, Object> replayOperation(Map<String, Object> op) {
        Map<String, Object> result = new LinkedHashMap<>(op);
        result.put("idempotent", true);
        return result;
    }

    private Map<String, Object> replayHold(Map<String, Object> op) {
        Map<String, Object> result = replayOperation(op);
        List<Map<String, Object>> holds = jdbc.queryForList(
                "SELECT hold_no FROM account_hold WHERE business_type = ? AND business_no = ?",
                op.get("business_type"), op.get("business_no"));
        if (!holds.isEmpty()) {
            result.put("holdNo", holds.get(0).get("hold_no"));
        }
        return result;
    }

    private Map<String, Object> requireHold(String holdNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, hold_no, account_id, asset_id, business_type, business_no, hold_amount, consumed_amount, "
                        + "released_amount, status FROM account_hold WHERE hold_no = ?", holdNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.HOLD_NOT_FOUND, "冻结单不存在: " + holdNo);
        }
        return rows.get(0);
    }

    private BigDecimal remaining(Map<String, Object> hold) {
        BigDecimal holdAmount = new BigDecimal(String.valueOf(hold.get("hold_amount")));
        BigDecimal consumed = new BigDecimal(String.valueOf(hold.get("consumed_amount")));
        BigDecimal released = new BigDecimal(String.valueOf(hold.get("released_amount")));
        return holdAmount.subtract(consumed).subtract(released);
    }
}
