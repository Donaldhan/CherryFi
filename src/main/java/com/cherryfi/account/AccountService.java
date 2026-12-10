package com.cherryfi.account;

import com.cherryfi.common.constant.IdPrefix;

import com.cherryfi.common.constant.LedgerAccountNo;

import com.cherryfi.common.constant.AccountStatus;
import com.cherryfi.common.constant.AccountType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.HolderType;
import com.cherryfi.common.constant.LedgerAccountType;
import com.cherryfi.common.constant.SubjectCode;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账户域服务：账户主数据、账户资产、余额投影查询。
 *
 * <p>余额的写入只允许由 Funds 在受控事务内完成，本服务只负责账户与资产初始化及查询。</p>
 */
@Service
public class AccountService {

    private final JdbcTemplate jdbc;

    public AccountService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Map<String, Object> createAccount(String holderType, long holderId, String accountType,
                                             long legalEntityId, List<Long> assetIds) {
        if (!List.of(HolderType.USER.code(), HolderType.ORGANIZATION.code()).contains(holderType)) {
            throw new BizException(ErrorCode.INVALID_HOLDER_TYPE, "holderType 必须为 USER 或 ORGANIZATION");
        }
        Integer entityCount = jdbc.queryForObject("SELECT COUNT(*) FROM legal_entity WHERE id = ?",
                Integer.class, legalEntityId);
        if (entityCount == null || entityCount == 0) {
            throw new BizException(ErrorCode.LEGAL_ENTITY_NOT_FOUND, "法律实体不存在: " + legalEntityId);
        }
        String accountNo = IdGen.no(IdPrefix.ACCOUNT.code());
        jdbc.update("INSERT INTO account (account_no, holder_type, holder_id, account_type, legal_entity_id, "
                        + "account_group_id, status, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, NULL, 'ACTIVE', 0, NOW(3), NOW(3))",
                accountNo, holderType, holderId, accountType, legalEntityId);
        Long accountId = jdbc.queryForObject("SELECT id FROM account WHERE account_no = ?", Long.class, accountNo);

        for (Long assetId : assetIds.stream().distinct().toList()) {
            Map<String, Object> asset = asset(assetId);
            jdbc.update("INSERT INTO account_asset (account_id, asset_id, status, created_at, updated_at) "
                    + "VALUES (?, ?, 'ACTIVE', NOW(3), NOW(3))", accountId, assetId);
            jdbc.update("INSERT INTO account_balance (account_id, asset_id, total_balance, available_balance, "
                            + "frozen_balance, pending_in_balance, pending_out_balance, version, updated_at) "
                            + "VALUES (?, ?, 0, 0, 0, 0, 0, 0, NOW(3))", accountId, assetId);
            // 预创建用户账务账户：可用资金负债 2001、冻结资金负债 2003
            String entityCode = legalEntityCode(legalEntityId);
            ensureUserLedgerAccount(accountId, assetId, SubjectCode.USER_AVAILABLE_LIABILITY, LedgerAccountType.USER_AVAILABLE_LIABILITY.code(),
                    entityCode, String.valueOf(asset.get("asset_code")), String.valueOf(asset.get("network")));
            ensureUserLedgerAccount(accountId, assetId, SubjectCode.USER_FROZEN_LIABILITY, LedgerAccountType.USER_FROZEN_LIABILITY.code(),
                    entityCode, String.valueOf(asset.get("asset_code")), String.valueOf(asset.get("network")));
        }
        return detail(accountId);
    }

    private void ensureUserLedgerAccount(long accountId, long assetId, SubjectCode subject, String accountType,
                                         String legalEntity, String currency, String network) {
        String accountNo = LedgerAccountNo.user(accountId, assetId, subject);
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ledger_account WHERE account_no = ?",
                Integer.class, accountNo);
        if (exists != null && exists > 0) {
            return;
        }
        Long subjectId = jdbc.queryForObject("SELECT id FROM ledger_subject WHERE subject_code = ?",
                Long.class, subject.code());
        jdbc.update("INSERT INTO ledger_account (account_no, subject_id, owner_type, owner_id, account_type, "
                        + "legal_entity, currency, network, status, created_at, updated_at) "
                        + "VALUES (?, ?, 'USER', ?, ?, ?, ?, ?, 'ACTIVE', NOW(3), NOW(3))",
                accountNo, subjectId, String.valueOf(accountId), accountType, legalEntity, currency, network);
    }

    public Map<String, Object> asset(long assetId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, asset_code, asset_name, asset_type, network, decimals FROM asset_master WHERE id = ?",
                assetId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.ASSET_NOT_FOUND, "资产不存在: " + assetId);
        }
        return rows.get(0);
    }

    public Map<String, Object> accountRow(long accountId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT a.id, a.account_no, a.holder_type, a.holder_id, a.account_type, a.legal_entity_id, "
                        + "a.status, a.version, le.entity_code FROM account a "
                        + "JOIN legal_entity le ON le.id = a.legal_entity_id WHERE a.id = ?", accountId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "账户不存在: " + accountId);
        }
        return rows.get(0);
    }

    public void requireActiveAccount(long accountId) {
        Map<String, Object> row = accountRow(accountId);
        if (!AccountStatus.ACTIVE.code().equals(row.get("status"))) {
            throw new BizException(ErrorCode.ACCOUNT_NOT_ACTIVE, "账户状态不允许资金操作: " + row.get("status"));
        }
    }

    /**
     * 校验账户已开通指定资产。未开通时禁止入账/出金，避免余额投影与账务分录不一致。
     */
    public void requireAssetOpen(long accountId, long assetId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM account_asset "
                + "WHERE account_id = ? AND asset_id = ? AND status = 'ACTIVE'", Integer.class, accountId, assetId);
        if (count == null || count == 0) {
            throw new BizException(ErrorCode.ASSET_NOT_OPEN, "账户未开通该资产: account=" + accountId + ", asset=" + assetId);
        }
    }

    public String legalEntityCode(long legalEntityId) {
        List<String> rows = jdbc.queryForList("SELECT entity_code FROM legal_entity WHERE id = ?",
                String.class, legalEntityId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.LEGAL_ENTITY_NOT_FOUND, "法律实体不存在: " + legalEntityId);
        }
        return rows.get(0);
    }

    public String legalEntityCodeOfAccount(long accountId) {
        return String.valueOf(accountRow(accountId).get("entity_code"));
    }

    public Map<String, Object> balance(long accountId, long assetId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT b.account_id, b.asset_id, am.asset_code, am.network, b.total_balance, b.available_balance, "
                        + "b.frozen_balance, b.pending_in_balance, b.pending_out_balance, b.version, b.updated_at "
                        + "FROM account_balance b JOIN asset_master am ON am.id = b.asset_id "
                        + "WHERE b.account_id = ? AND b.asset_id = ?", accountId, assetId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.BALANCE_NOT_FOUND, "账户资产余额不存在");
        }
        return rows.get(0);
    }

    public List<Map<String, Object>> balances(long accountId) {
        return jdbc.queryForList(
                "SELECT b.account_id, b.asset_id, am.asset_code, am.asset_type, am.network, b.total_balance, "
                        + "b.available_balance, b.frozen_balance, b.pending_in_balance, b.pending_out_balance, b.version "
                        + "FROM account_balance b JOIN asset_master am ON am.id = b.asset_id "
                        + "WHERE b.account_id = ? ORDER BY b.asset_id", accountId);
    }

    public Map<String, Object> detail(long accountId) {
        Map<String, Object> account = new LinkedHashMap<>(accountRow(accountId));
        account.put("balances", balances(accountId));
        return account;
    }

    /**
     * 统一交易账户汇总视图：按资产列出可用/冻结/总额，不做跨资产折算。
     */
    public Map<String, Object> tradingSummary(long accountId) {
        Map<String, Object> account = accountRow(accountId);
        String accountType = String.valueOf(account.get("account_type"));
        if (!List.of(AccountType.TRADING.code(), AccountType.UNIFIED_TRADING.code()).contains(accountType)) {
            throw new BizException(ErrorCode.NOT_TRADING_ACCOUNT, "账户不是交易账户: " + accountType);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accountId", accountId);
        result.put("accountNo", account.get("account_no"));
        result.put("accountType", accountType);
        result.put("holderType", account.get("holder_type"));
        result.put("holderId", account.get("holder_id"));
        result.put("balances", balances(accountId));
        return result;
    }

    public List<Map<String, Object>> listByHolder(String holderType, long holderId) {
        return jdbc.queryForList(
                "SELECT a.id, a.account_no, a.holder_type, a.holder_id, a.account_type, a.legal_entity_id, a.status "
                        + "FROM account a WHERE a.holder_type = ? AND a.holder_id = ? ORDER BY a.id",
                holderType, holderId);
    }
}
