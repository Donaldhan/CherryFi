package com.cherryfi.ledger;

import com.cherryfi.common.constant.IdPrefix;
import com.cherryfi.common.constant.OperationType;

import com.cherryfi.common.constant.LedgerAccountNo;

import com.cherryfi.common.constant.EntryType;
import com.cherryfi.common.constant.ErrorCode;
import com.cherryfi.common.constant.LedgerTransactionStatus;

import com.cherryfi.common.BizException;
import com.cherryfi.common.IdGen;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账务核心服务：唯一允许生成复式分录的入口。
 *
 * <p>核心约束：</p>
 * <ul>
 *   <li>每笔交易按币种借贷平衡，金额必须大于零。</li>
 *   <li>业务唯一键 (legal_entity, business_type, business_no, business_event_type) 落库唯一，防止重复记账。</li>
 *   <li>分录不可修改，错误通过冲正交易处理。</li>
 *   <li>账务余额快照随分录在同一事务内更新，可由分录重建。</li>
 * </ul>
 */
@Service
public class LedgerService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public LedgerService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public record EntryLine(String accountNo, String currency, String network, String entryType,
                            BigDecimal amount, String description) {
    }

    public record PostCommand(String businessType, String businessNo, String businessEventType,
                              String idempotencyKey, String transactionType, String legalEntity,
                              String currency, String description, Long reversalOf, List<EntryLine> entries) {
    }

    /**
     * 幂等创建并过账一笔账务交易。
     */
    @Transactional
    public Map<String, Object> post(PostCommand cmd) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, transaction_no, transaction_status FROM ledger_transaction "
                        + "WHERE legal_entity = ? AND business_type = ? AND business_no = ? AND business_event_type = ?",
                cmd.legalEntity(), cmd.businessType(), cmd.businessNo(),
                cmd.businessEventType() == null ? "" : cmd.businessEventType());
        if (!existing.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>(existing.get(0));
            result.put("idempotent", true);
            return result;
        }
        return doPost(cmd);
    }

    private Map<String, Object> doPost(PostCommand cmd) {
        List<EntryLine> entries = cmd.entries();
        if (entries == null || entries.size() < 2) {
            throw new BizException(ErrorCode.LEDGER_INVALID, "账务交易至少需要两条分录");
        }
        validateBalanced(entries);
        List<Map<String, Object>> accounts = resolveAccounts(entries);

        long transactionId = IdGen.nextId();
        String transactionNo = IdGen.no(IdPrefix.LEDGER_TRANSACTION.code());
        jdbc.update("INSERT INTO ledger_transaction (id, transaction_no, business_type, business_no, "
                        + "business_event_type, idempotency_key, transaction_type, legal_entity, currency, "
                        + "transaction_status, reversal_of, description, business_time, posted_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'POSTED', ?, ?, NOW(3), NOW(3), NOW(3), NOW(3))",
                transactionId, transactionNo, cmd.businessType(), cmd.businessNo(),
                cmd.businessEventType() == null ? "" : cmd.businessEventType(),
                cmd.idempotencyKey(), cmd.transactionType(), cmd.legalEntity(), cmd.currency(),
                cmd.reversalOf(), cmd.description());

        Map<String, BigDecimal[]> delta = new HashMap<>();
        int lineNo = 1;
        for (int i = 0; i < entries.size(); i++) {
            EntryLine line = entries.get(i);
            Map<String, Object> account = accounts.get(i);
            long ledgerAccountId = ((Number) account.get("id")).longValue();
            long subjectId = ((Number) account.get("subject_id")).longValue();
            jdbc.update("INSERT INTO ledger_entry (id, transaction_id, transaction_no, line_no, ledger_account_id, "
                            + "subject_id, currency, network, entry_type, amount, business_type, business_no, "
                            + "legal_entity, description, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(3))",
                    IdGen.nextId(), transactionId, transactionNo, lineNo++, ledgerAccountId, subjectId,
                    line.currency(), line.network() == null ? "" : line.network(), line.entryType(),
                    line.amount(), cmd.businessType(), cmd.businessNo(), cmd.legalEntity(), line.description());

            String key = ledgerAccountId + "|" + line.currency() + "|" + (line.network() == null ? "" : line.network());
            BigDecimal[] amounts = delta.computeIfAbsent(key, k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
            if (EntryType.DEBIT.code().equals(line.entryType())) {
                amounts[0] = amounts[0].add(line.amount());
            } else {
                amounts[1] = amounts[1].add(line.amount());
            }
        }
        applyBalanceDelta(delta);
        writeOutbox(transactionNo, cmd);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("transactionId", transactionId);
        result.put("transactionNo", transactionNo);
        result.put("status", LedgerTransactionStatus.POSTED.code());
        result.put("idempotent", false);
        return result;
    }

    private void validateBalanced(List<EntryLine> entries) {
        Map<String, BigDecimal> debit = new HashMap<>();
        Map<String, BigDecimal> credit = new HashMap<>();
        for (EntryLine line : entries) {
            if (line.accountNo() == null || line.currency() == null || line.amount() == null) {
                throw new BizException(ErrorCode.LEDGER_INVALID, "分录缺少账户、币种或金额");
            }
            if (line.amount().signum() <= 0) {
                throw new BizException(ErrorCode.LEDGER_INVALID, "分录金额必须大于零");
            }
            if (EntryType.DEBIT.code().equals(line.entryType())) {
                debit.merge(line.currency(), line.amount(), BigDecimal::add);
            } else if (EntryType.CREDIT.code().equals(line.entryType())) {
                credit.merge(line.currency(), line.amount(), BigDecimal::add);
            } else {
                throw new BizException(ErrorCode.LEDGER_INVALID, "非法分录方向: " + line.entryType());
            }
        }
        var currencies = new java.util.HashSet<String>();
        currencies.addAll(debit.keySet());
        currencies.addAll(credit.keySet());
        for (String currency : currencies) {
            BigDecimal d = debit.getOrDefault(currency, BigDecimal.ZERO);
            BigDecimal c = credit.getOrDefault(currency, BigDecimal.ZERO);
            if (d.compareTo(c) != 0) {
                throw new BizException(ErrorCode.LEDGER_NOT_BALANCED, "币种 " + currency + " 借贷不平: 借 " + d + " 贷 " + c);
            }
        }
    }

    private List<Map<String, Object>> resolveAccounts(List<EntryLine> entries) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (EntryLine line : entries) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, subject_id, currency, network, status FROM ledger_account WHERE account_no = ?",
                    line.accountNo());
            if (rows.isEmpty()) {
                throw new BizException(ErrorCode.LEDGER_ACCOUNT_NOT_FOUND, "账务账户不存在: " + line.accountNo());
            }
            Map<String, Object> account = rows.get(0);
            String accountCurrency = String.valueOf(account.get("currency"));
            String accountNetwork = String.valueOf(account.get("network"));
            String lineNetwork = line.network() == null ? "" : line.network();
            if (!accountCurrency.equals(line.currency()) || !accountNetwork.equals(lineNetwork)) {
                throw new BizException(ErrorCode.LEDGER_DIMENSION_MISMATCH,
                        "分录币种/网络与账务账户不一致: " + line.accountNo());
            }
            result.add(account);
        }
        return result;
    }

    @SuppressWarnings("deprecation")
    private void applyBalanceDelta(Map<String, BigDecimal[]> delta) {
        delta.forEach((key, amounts) -> {
            String[] parts = key.split("\\|", -1);
            long ledgerAccountId = Long.parseLong(parts[0]);
            String currency = parts[1];
            String network = parts[2];
            jdbc.update("INSERT INTO ledger_account_balance (ledger_account_id, currency, network, debit_total, "
                            + "credit_total, version, updated_at) VALUES (?, ?, ?, ?, ?, 0, NOW(3)) "
                            + "ON DUPLICATE KEY UPDATE debit_total = debit_total + VALUES(debit_total), "
                            + "credit_total = credit_total + VALUES(credit_total), version = version + 1, updated_at = NOW(3)",
                    ledgerAccountId, currency, network, amounts[0], amounts[1]);
        });
    }

    private void writeOutbox(String transactionNo, PostCommand cmd) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transactionNo", transactionNo);
        payload.put("businessType", cmd.businessType());
        payload.put("businessNo", cmd.businessNo());
        payload.put("businessEventType", cmd.businessEventType());
        payload.put("legalEntity", cmd.legalEntity());
        payload.put("entryCount", cmd.entries().size());
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.OUTBOX_SERIALIZE_FAILED, "事件序列化失败");
        }
        jdbc.update("INSERT INTO ledger_outbox (event_id, aggregate_type, aggregate_id, event_type, payload, "
                        + "publish_status, retry_count, created_at) VALUES (?, 'LEDGER', ?, 'LEDGER_POSTED', ?, 'NEW', 0, NOW(3))",
                IdGen.no(IdPrefix.EVENT.code()), transactionNo, json);
    }

    /**
     * 按账务账户编号获取余额，返回借贷累计与按正常方向计算的余额。
     */
    public Map<String, Object> getBalance(String accountNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT la.account_no, la.currency, la.network, ls.subject_code, ls.subject_name, ls.subject_type, "
                        + "ls.normal_side, COALESCE(b.debit_total, 0) AS debit_total, "
                        + "COALESCE(b.credit_total, 0) AS credit_total "
                        + "FROM ledger_account la JOIN ledger_subject ls ON ls.id = la.subject_id "
                        + "LEFT JOIN ledger_account_balance b ON b.ledger_account_id = la.id "
                        + "AND b.currency = la.currency AND b.network = la.network WHERE la.account_no = ?", accountNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.LEDGER_ACCOUNT_NOT_FOUND, "账务账户不存在: " + accountNo);
        }
        Map<String, Object> row = new LinkedHashMap<>(rows.get(0));
        BigDecimal debit = new BigDecimal(String.valueOf(row.get("debit_total")));
        BigDecimal credit = new BigDecimal(String.valueOf(row.get("credit_total")));
        BigDecimal balance = EntryType.DEBIT.code().equals(row.get("normal_side")) ? debit.subtract(credit) : credit.subtract(debit);
        row.put("balance", balance);
        return row;
    }

    public Map<String, Object> getTransaction(String transactionNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ledger_transaction WHERE transaction_no = ?", transactionNo);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.TRANSACTION_NOT_FOUND, "账务交易不存在: " + transactionNo);
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("entries", jdbc.queryForList(
                "SELECT id, line_no, ledger_account_id, subject_id, currency, network, entry_type, amount, description "
                        + "FROM ledger_entry WHERE transaction_no = ? ORDER BY line_no", transactionNo));
        return result;
    }

    public List<Map<String, Object>> listEntries(String accountNo) {
        return jdbc.queryForList(
                "SELECT e.id, e.transaction_no, e.line_no, e.currency, e.network, e.entry_type, e.amount, "
                        + "e.business_type, e.business_no, e.created_at FROM ledger_entry e "
                        + "JOIN ledger_account la ON la.id = e.ledger_account_id WHERE la.account_no = ? "
                        + "ORDER BY e.id DESC LIMIT 200", accountNo);
    }

    /**
     * 冲正：生成反向分录的新交易，原交易标记 REVERSED，历史分录不修改。
     */
    @Transactional
    public Map<String, Object> reverse(String transactionNo, String reason) {
        Map<String, Object> tx = getTransaction(transactionNo);
        if (!LedgerTransactionStatus.POSTED.code().equals(tx.get("transaction_status"))) {
            throw new BizException(ErrorCode.TRANSACTION_NOT_POSTED, "只有 POSTED 交易可以冲正");
        }
        List<Map<String, Object>> entryRows = (List<Map<String, Object>>) tx.get("entries");
        List<EntryLine> reversed = new ArrayList<>();
        for (Map<String, Object> e : entryRows) {
            String accountNo = jdbc.queryForObject("SELECT account_no FROM ledger_account WHERE id = ?",
                    String.class, ((Number) e.get("ledger_account_id")).longValue());
            reversed.add(new EntryLine(accountNo,
                    String.valueOf(e.get("currency")),
                    String.valueOf(e.get("network")),
                    EntryType.DEBIT.code().equals(e.get("entry_type")) ? EntryType.CREDIT.code() : EntryType.DEBIT.code(),
                    new BigDecimal(String.valueOf(e.get("amount"))),
                    "reversal: " + reason));
        }
        PostCommand cmd = new PostCommand(
                String.valueOf(tx.get("business_type")),
                String.valueOf(tx.get("business_no")),
                OperationType.REVERSAL.code(),
                "REV:" + transactionNo,
                OperationType.REVERSAL.code(),
                String.valueOf(tx.get("legal_entity")),
                (String) tx.get("currency"),
                reason,
                ((Number) tx.get("id")).longValue(),
                reversed);
        Map<String, Object> result = doPost(cmd);
        jdbc.update("UPDATE ledger_transaction SET transaction_status = 'REVERSED', updated_at = NOW(3) "
                + "WHERE id = ?", ((Number) tx.get("id")).longValue());
        result.put("reversedTransactionNo", transactionNo);
        return result;
    }

    public List<Map<String, Object>> listBalancesByPrefix(String accountNoPrefix) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT la.account_no, la.currency, la.network, ls.subject_code, ls.subject_name, ls.subject_type, "
                        + "ls.normal_side, COALESCE(b.debit_total, 0) AS debit_total, "
                        + "COALESCE(b.credit_total, 0) AS credit_total "
                        + "FROM ledger_account la JOIN ledger_subject ls ON ls.id = la.subject_id "
                        + "LEFT JOIN ledger_account_balance b ON b.ledger_account_id = la.id "
                        + "AND b.currency = la.currency AND b.network = la.network "
                        + "WHERE la.account_no LIKE CONCAT(?, '%') ORDER BY la.account_no", accountNoPrefix);
        for (Map<String, Object> row : rows) {
            BigDecimal debit = new BigDecimal(String.valueOf(row.get("debit_total")));
            BigDecimal credit = new BigDecimal(String.valueOf(row.get("credit_total")));
            row.put("balance", EntryType.DEBIT.code().equals(row.get("normal_side")) ? debit.subtract(credit) : credit.subtract(debit));
        }
        return rows;
    }

    /**
     * 确保账务账户存在（幂等）。
     */
    public String ensureAccount(String accountNo, String ownerType, String ownerId, String subjectCode,
                                String legalEntity, String currency, String network, String accountType) {
        List<String> rows = jdbc.queryForList("SELECT account_no FROM ledger_account WHERE account_no = ?",
                String.class, accountNo);
        if (!rows.isEmpty()) {
            return accountNo;
        }
        Long subjectId = jdbc.queryForObject("SELECT id FROM ledger_subject WHERE subject_code = ?",
                Long.class, subjectCode);
        try {
            jdbc.update("INSERT INTO ledger_account (account_no, subject_id, owner_type, owner_id, account_type, "
                            + "legal_entity, currency, network, status, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', NOW(3), NOW(3))",
                    accountNo, subjectId, ownerType, ownerId, accountType, legalEntity, currency,
                    network == null ? "" : network);
        } catch (DuplicateKeyException ignore) {
            // 并发创建，账户已存在即为目标状态
        }
        return accountNo;
    }

    public String platformAccountNo(String subjectCode, String legalEntity, String currency, String network) {
        return LedgerAccountNo.platform(subjectCode, legalEntity, currency, network);
    }
}
