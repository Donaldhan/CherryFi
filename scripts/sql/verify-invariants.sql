-- =====================================================================
-- 核心资金一致性不变量校验
-- 用法: mysql -h127.0.0.1 -P3306 -uroot -proot cherryfi < scripts/sql/verify-invariants.sql
-- 期望: 所有 violations = 0
-- =====================================================================

SELECT 'account_balance_equation' AS check_name, COUNT(*) AS violations
FROM account_balance
WHERE total_balance <> available_balance + frozen_balance;

SELECT 'negative_balances' AS check_name, COUNT(*) AS violations
FROM account_balance
WHERE total_balance < 0 OR available_balance < 0 OR frozen_balance < 0;

SELECT 'hold_amount_bounds' AS check_name, COUNT(*) AS violations
FROM account_hold
WHERE consumed_amount < 0
   OR released_amount < 0
   OR consumed_amount + released_amount > hold_amount;

SELECT 'ledger_currency_imbalance' AS check_name, COUNT(*) AS violations
FROM (
    SELECT transaction_id, currency
    FROM ledger_entry
    GROUP BY transaction_id, currency
    HAVING SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END)
         <> SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END)
) t;

SELECT 'posted_transaction_without_entry' AS check_name, COUNT(*) AS violations
FROM (
    SELECT t.id
    FROM ledger_transaction t
    LEFT JOIN ledger_entry e ON e.transaction_id = t.id
    WHERE t.transaction_status = 'POSTED'
    GROUP BY t.id
    HAVING COUNT(e.id) = 0
) t;

SELECT 'entry_without_transaction' AS check_name, COUNT(*) AS violations
FROM ledger_entry e
LEFT JOIN ledger_transaction t ON t.id = e.transaction_id
WHERE t.id IS NULL;

SELECT 'ledger_balance_vs_entry' AS check_name, COUNT(*) AS violations
FROM (
    SELECT b.ledger_account_id, b.currency, b.network
    FROM ledger_account_balance b
    LEFT JOIN (
        SELECT ledger_account_id, currency, network,
               SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END) AS debit_total,
               SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END) AS credit_total
        FROM ledger_entry
        GROUP BY ledger_account_id, currency, network
    ) e ON e.ledger_account_id = b.ledger_account_id
       AND e.currency = b.currency
       AND e.network = b.network
    WHERE b.debit_total <> COALESCE(e.debit_total, 0)
       OR b.credit_total <> COALESCE(e.credit_total, 0)
) diff;

SELECT 'ledger_trial_balance' AS check_name, COUNT(*) AS violations
FROM (
    SELECT la.legal_entity, e.currency, e.network
    FROM ledger_entry e JOIN ledger_account la ON la.id = e.ledger_account_id
    GROUP BY la.legal_entity, e.currency, e.network
    HAVING SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE 0 END)
         <> SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE 0 END)
) t;

SELECT 'account_vs_ledger_liability' AS check_name, COUNT(*) AS violations
FROM (
    SELECT ab.account_id, ab.asset_id
    FROM account_balance ab
    JOIN asset_master am ON am.id = ab.asset_id
    LEFT JOIN (
        SELECT la.owner_id AS account_id, la.currency, la.network,
               SUM(CASE WHEN ls.normal_side = 'CREDIT'
                        THEN lb.credit_total - lb.debit_total
                        ELSE lb.debit_total - lb.credit_total END) AS ledger_total
        FROM ledger_account la
        JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id
        JOIN ledger_subject ls ON ls.id = la.subject_id
        WHERE la.owner_type = 'USER' AND la.subject_id IN (2001, 2003)
        GROUP BY la.owner_id, la.currency, la.network
    ) l ON l.account_id = CAST(ab.account_id AS CHAR)
       AND l.currency = am.asset_code
       AND l.network = am.network
    WHERE ab.total_balance <> COALESCE(l.ledger_total, 0)
) diff;

SELECT 'card_authorization_amount_bounds' AS check_name, COUNT(*) AS violations
FROM card_authorization
WHERE captured_amount < 0
   OR refunded_amount < 0
   OR remaining_hold_amount < 0
   OR captured_amount + remaining_hold_amount + reversed_amount > authorized_amount + 0.000000000000000001;

SELECT 'payment_refund_bounds' AS check_name, COUNT(*) AS violations
FROM payment_order
WHERE refunded_amount > payment_amount;

SELECT 'settlement_negative_amounts' AS check_name, COUNT(*) AS violations
FROM settlement_order
WHERE amount <= 0 OR fee_amount < 0;

SELECT 'chain_deposit_amount_bounds' AS check_name, COUNT(*) AS violations
FROM deposit_order
WHERE amount <= 0 OR confirmation_count < 0;

SELECT 'chain_deposit_without_ledger' AS check_name, COUNT(*) AS violations
FROM deposit_order d
WHERE d.status = 'CREDITED'
  AND NOT EXISTS (
      SELECT 1 FROM ledger_transaction t
      WHERE t.business_type = 'CHAIN_DEPOSIT' AND t.business_no = d.deposit_no
  );

SELECT 'blockchain_event_without_transaction' AS check_name, COUNT(*) AS violations
FROM blockchain_event e
LEFT JOIN blockchain_transaction t
       ON t.chain_id = e.chain_id AND t.tx_hash = e.tx_hash AND t.event_index = e.event_index
WHERE t.id IS NULL;

SELECT 'chain_withdrawal_amount_bounds' AS check_name, COUNT(*) AS violations
FROM withdrawal_order
WHERE amount <= 0 OR fee_amount < 0;

SELECT 'blockchain_tx_amount_bounds' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction
WHERE amount <= 0 OR fee_amount < 0;

SELECT 'chain_withdrawal_lifecycle' AS check_name, COUNT(*) AS violations
FROM withdrawal_order
WHERE (status IN ('FROZEN', 'BROADCASTED', 'CONFIRMED') AND hold_no IS NULL)
   OR (status IN ('BROADCASTED', 'CONFIRMED') AND tx_hash IS NULL);

SELECT 'chain_withdrawal_without_ledger' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.status = 'CONFIRMED'
  AND NOT EXISTS (
      SELECT 1 FROM ledger_transaction t
      WHERE t.business_type = 'CHAIN_WITHDRAWAL' AND t.business_no = w.withdrawal_no
  );

SELECT 'chain_gas_amount_bounds' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction
WHERE gas_fee_amount < 0
   OR (gas_fee_amount > 0 AND gas_asset_id IS NULL)
   OR (gas_fee_amount > 0 AND gas_payer_address IS NULL);

SELECT 'chain_gas_asset_network' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction t
JOIN asset_master am ON am.id = t.gas_asset_id
WHERE t.gas_fee_amount > 0
  AND am.network <> t.chain_id;

SELECT 'chain_gas_without_ledger' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction t
WHERE t.status = 'CONFIRMED'
  AND t.gas_fee_amount > 0
  AND NOT EXISTS (
      SELECT 1 FROM withdrawal_order w
      WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash
  )
  AND NOT EXISTS (
      SELECT 1 FROM ledger_transaction lt
      WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
        AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash)
  );

SELECT 'chain_withdrawal_fee_revenue' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.status = 'CONFIRMED'
  AND w.fee_amount > 0
  AND NOT EXISTS (
      SELECT 1 FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'CHAIN_WITHDRAWAL'
        AND e.business_no = w.withdrawal_no
        AND la.subject_id = 4002
  );

SELECT 'chain_withdrawal_gas_bounds' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.gas_fee_amount < 0
   OR (w.gas_fee_amount > 0 AND (w.gas_asset_id IS NULL OR w.gas_payer_address IS NULL));

SELECT 'chain_withdrawal_gas_without_ledger' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.status = 'CONFIRMED'
  AND w.gas_fee_amount > 0
  AND NOT EXISTS (
      SELECT 1 FROM ledger_transaction lt
      WHERE lt.business_type = 'CHAIN_WITHDRAWAL_GAS'
        AND lt.business_no = w.withdrawal_no
  );

-- 提币手续费：确认收入金额必须等于单据 fee_amount（总额法，4002 贷方减借方）
SELECT 'chain_withdrawal_fee_amount_mismatch' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.status = 'CONFIRMED'
  AND w.fee_amount > 0
  AND COALESCE((
      SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE -e.amount END)
      FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'CHAIN_WITHDRAWAL'
        AND e.business_no = w.withdrawal_no
        AND la.subject_id = 4002
  ), 0) <> w.fee_amount;

-- 提币手续费：4002 分录币种/网络必须与提币资产一致
SELECT 'chain_withdrawal_fee_currency' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
JOIN asset_master am ON am.id = w.asset_id
WHERE w.status = 'CONFIRMED'
  AND w.fee_amount > 0
  AND EXISTS (
      SELECT 1 FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'CHAIN_WITHDRAWAL'
        AND e.business_no = w.withdrawal_no
        AND la.subject_id = 4002
        AND (e.currency <> am.asset_code OR e.network <> am.network)
  );

-- 提币 Gas：5002 费用金额必须等于单据 gas_fee_amount
SELECT 'chain_withdrawal_gas_amount_mismatch' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
WHERE w.status = 'CONFIRMED'
  AND w.gas_fee_amount > 0
  AND COALESCE((
      SELECT SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END)
      FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'CHAIN_WITHDRAWAL_GAS'
        AND e.business_no = w.withdrawal_no
        AND la.subject_id = 5002
  ), 0) <> w.gas_fee_amount;

-- 提币 Gas：5002 分录币种/网络必须与 gas 资产一致
SELECT 'chain_withdrawal_gas_currency' AS check_name, COUNT(*) AS violations
FROM withdrawal_order w
JOIN asset_master gam ON gam.id = w.gas_asset_id
WHERE w.status = 'CONFIRMED'
  AND w.gas_fee_amount > 0
  AND EXISTS (
      SELECT 1 FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'CHAIN_WITHDRAWAL_GAS'
        AND e.business_no = w.withdrawal_no
        AND la.subject_id = 5002
        AND (e.currency <> gam.asset_code OR e.network <> gam.network)
  );

-- 归集 Gas：5002 费用金额必须等于链上交易 gas_fee_amount（排除提币交易）
SELECT 'chain_sweep_gas_amount_mismatch' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction t
WHERE t.status = 'CONFIRMED'
  AND t.gas_fee_amount > 0
  AND NOT EXISTS (
      SELECT 1 FROM withdrawal_order w
      WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash
  )
  AND COALESCE((
      SELECT SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END)
      FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      JOIN ledger_transaction lt ON lt.id = e.transaction_id
      WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
        AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash)
        AND la.subject_id = 5002
  ), 0) <> t.gas_fee_amount;

-- 归集 Gas：5002 分录币种/网络必须与 gas 资产一致
SELECT 'chain_sweep_gas_currency' AS check_name, COUNT(*) AS violations
FROM blockchain_transaction t
JOIN asset_master gam ON gam.id = t.gas_asset_id
WHERE t.status = 'CONFIRMED'
  AND t.gas_fee_amount > 0
  AND NOT EXISTS (
      SELECT 1 FROM withdrawal_order w
      WHERE w.chain_id = t.chain_id AND w.tx_hash = t.tx_hash
  )
  AND EXISTS (
      SELECT 1 FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      JOIN ledger_transaction lt ON lt.id = e.transaction_id
      WHERE lt.business_type = 'CHAIN_SWEEP_GAS'
        AND lt.business_no = CONCAT(t.chain_id, ':', t.tx_hash)
        AND la.subject_id = 5002
        AND (e.currency <> gam.asset_code OR e.network <> gam.network)
  );

-- 扫码支付：金额必须大于零，且资产必须为稳定币 USDT/USDC
SELECT 'qr_payment_amount_bounds' AS check_name, COUNT(*) AS violations
FROM qr_payment_order q
JOIN asset_master am ON am.id = q.asset_id
WHERE q.amount <= 0
   OR am.asset_type <> 'CRYPTO'
   OR am.asset_code NOT IN ('USDT', 'USDC');

-- 扫码支付：PAID 订单必须有 QR_PAYMENT 账务交易
SELECT 'qr_payment_without_ledger' AS check_name, COUNT(*) AS violations
FROM qr_payment_order q
WHERE q.status = 'PAID'
  AND NOT EXISTS (
      SELECT 1 FROM ledger_transaction t
      WHERE t.business_type = 'QR_PAYMENT' AND t.business_no = q.qr_no
  );

-- 扫码支付：2002 商户待结算 + 4003 手续费收入贷方合计必须等于订单金额
SELECT 'qr_payment_amount_mismatch' AS check_name, COUNT(*) AS violations
FROM qr_payment_order q
WHERE q.status = 'PAID'
  AND COALESCE((
      SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE -e.amount END)
      FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'QR_PAYMENT'
        AND e.business_no = q.qr_no
        AND la.subject_id IN (2002, 4003)
  ), 0) <> q.amount;

-- 扫码支付：4003 手续费收入贷方净额必须等于订单 fee_amount
SELECT 'qr_payment_fee_mismatch' AS check_name, COUNT(*) AS violations
FROM qr_payment_order q
WHERE q.status = 'PAID'
  AND COALESCE((
      SELECT SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE -e.amount END)
      FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'QR_PAYMENT'
        AND e.business_no = q.qr_no
        AND la.subject_id = 4003
  ), 0) <> q.fee_amount;

-- 扫码支付：分录币种/网络必须与订单资产一致
SELECT 'qr_payment_currency' AS check_name, COUNT(*) AS violations
FROM qr_payment_order q
WHERE q.status = 'PAID'
  AND EXISTS (
      SELECT 1 FROM ledger_entry e
      JOIN ledger_account la ON la.id = e.ledger_account_id
      WHERE e.business_type = 'QR_PAYMENT'
        AND e.business_no = q.qr_no
        AND la.subject_id IN (2002, 4003)
        AND (e.currency <> q.currency OR e.network <> q.network)
  );

-- 扫码支付：商户独立 2002 明细账户贷方净额必须等于该商户 PAID 订单净额合计
SELECT 'qr_merchant_payable' AS check_name, COUNT(*) AS violations
FROM (
    SELECT q.merchant_id, q.currency, q.network, SUM(q.net_amount) AS paid
    FROM qr_payment_order q
    WHERE q.status = 'PAID'
    GROUP BY q.merchant_id, q.currency, q.network
) q
WHERE q.paid <> COALESCE((
    SELECT SUM(lb.credit_total - lb.debit_total)
    FROM ledger_account la
    JOIN ledger_account_balance lb ON lb.ledger_account_id = la.id
      AND lb.currency = la.currency AND lb.network = la.network
    WHERE la.owner_type = 'MERCHANT' AND la.subject_id = 2002
      AND la.owner_id = CAST(q.merchant_id AS CHAR)
      AND la.currency = q.currency AND la.network = q.network
), 0);

-- 卡结算：批次净额等式 net = gross + 处理商费用 + 卡组织费用 - 交换费应收
SELECT 'card_settlement_net_equation' AS check_name, COUNT(*) AS violations
FROM card_settlement_batch
WHERE net_amount <> gross_amount + fee_amount + scheme_fee_amount - interchange_amount;

-- 卡结算：明细合计必须等于批次 gross
SELECT 'card_settlement_item_total' AS check_name, COUNT(*) AS violations
FROM (
    SELECT b.id, b.gross_amount, COALESCE(SUM(i.amount), 0) AS item_total
    FROM card_settlement_batch b
    LEFT JOIN card_settlement_item i ON i.batch_id = b.id
    GROUP BY b.id, b.gross_amount
) t
WHERE t.item_total <> t.gross_amount;

-- 卡结算：SETTLED 批次必须有 CARD_SETTLEMENT 账务
SELECT 'card_settlement_settled_without_ledger' AS check_name, COUNT(*) AS violations
FROM card_settlement_batch b
WHERE b.status = 'SETTLED'
  AND NOT EXISTS (
    SELECT 1 FROM ledger_transaction lt
    WHERE lt.business_type = 'CARD_SETTLEMENT' AND lt.business_no = b.batch_no
  );

-- 卡结算：2004 卡组织待结算负债不得出现借方余额
SELECT 'card_scheme_payable_non_negative' AS check_name, COUNT(*) AS violations
FROM (
    SELECT la.id,
           SUM(CASE WHEN le.entry_type = 'CREDIT' THEN le.amount ELSE -le.amount END) AS bal
    FROM ledger_account la
    JOIN ledger_entry le ON le.ledger_account_id = la.id
    WHERE la.subject_id = 2004
    GROUP BY la.id
) t
WHERE t.bal < 0;

-- 卡清算：用户实际扣款 = 清算本金 + 持卡人承担费用
SELECT 'card_clearing_total_equation' AS check_name, COUNT(*) AS violations
FROM card_clearing
WHERE total_amount <> amount + cardholder_fee;

-- 卡清算：费用金额必须大于零
SELECT 'card_clearing_fee_positive' AS check_name, COUNT(*) AS violations
FROM card_clearing_fee
WHERE fee_amount <= 0;

-- 卡清算：费用类型必须映射到固定科目
SELECT 'card_fee_subject_mapping' AS check_name, COUNT(*) AS violations
FROM card_clearing_fee
WHERE (fee_type = 'CARDHOLDER_FEE' AND subject_code <> '4004')
   OR (fee_type = 'FX_SPREAD' AND subject_code <> '4006')
   OR (fee_type IN ('PROCESSOR_FEE', 'SCHEME_FEE') AND subject_code <> '5003')
   OR (fee_type = 'INTERCHANGE' AND subject_code <> '4005');

-- 卡组织应收 1102 不得出现贷方余额
SELECT 'card_scheme_receivable_non_negative' AS check_name, COUNT(*) AS violations
FROM (
    SELECT la.id,
           SUM(CASE WHEN le.entry_type = 'DEBIT' THEN le.amount ELSE -le.amount END) AS bal
    FROM ledger_account la
    JOIN ledger_entry le ON le.ledger_account_id = la.id
    WHERE la.subject_id = 1102
    GROUP BY la.id
) t
WHERE t.bal < 0;

-- 科目归属：平台账户只能挂平台科目，用户账户只能挂 2001/2003，商户账户只能挂 2002
SELECT 'account_subject_scope' AS check_name, COUNT(*) AS violations
FROM (
    SELECT la.id
    FROM ledger_account la
    JOIN ledger_subject ls ON ls.id = la.subject_id
    WHERE (la.owner_type = 'PLATFORM'
           AND ls.subject_code NOT IN ('1001', '1002', '1101', '1102', '1301', '2004', '2101', '2301',
                                       '4001', '4002', '4003', '4004', '4005', '4006', '5001', '5002', '5003'))
       OR (la.owner_type = 'USER' AND ls.subject_code NOT IN ('2001', '2003'))
       OR (la.owner_type = 'MERCHANT' AND ls.subject_code <> '2002')
) t;

-- 科目方向：ledger_subject.normal_side 必须与 SubjectCode 枚举口径一致（资产/费用借，负债/收入贷）
SELECT 'subject_normal_side' AS check_name, COUNT(*) AS violations
FROM (
    SELECT '1001' AS subject_code, 'DEBIT' AS normal_side UNION ALL
    SELECT '1002', 'DEBIT' UNION ALL
    SELECT '1101', 'DEBIT' UNION ALL
    SELECT '1102', 'DEBIT' UNION ALL
    SELECT '1301', 'DEBIT' UNION ALL
    SELECT '2001', 'CREDIT' UNION ALL
    SELECT '2002', 'CREDIT' UNION ALL
    SELECT '2003', 'CREDIT' UNION ALL
    SELECT '2004', 'CREDIT' UNION ALL
    SELECT '2101', 'CREDIT' UNION ALL
    SELECT '2301', 'CREDIT' UNION ALL
    SELECT '4001', 'CREDIT' UNION ALL
    SELECT '4002', 'CREDIT' UNION ALL
    SELECT '4003', 'CREDIT' UNION ALL
    SELECT '4004', 'CREDIT' UNION ALL
    SELECT '4005', 'CREDIT' UNION ALL
    SELECT '4006', 'CREDIT' UNION ALL
    SELECT '5001', 'DEBIT' UNION ALL
    SELECT '5002', 'DEBIT' UNION ALL
    SELECT '5003', 'DEBIT'
) expected
LEFT JOIN ledger_subject ls ON ls.subject_code = expected.subject_code
WHERE ls.id IS NULL
   OR ls.normal_side <> expected.normal_side;

-- 科目名称：ledger_subject.subject_name 必须与 SubjectCode 枚举内置中文描述逐字一致
SELECT 'subject_name' AS check_name, COUNT(*) AS violations
FROM (
    SELECT '1001' AS subject_code, '银行存款' AS subject_name UNION ALL
    SELECT '1002', '链上钱包资产' UNION ALL
    SELECT '1101', '支付渠道应收' UNION ALL
    SELECT '1102', '卡组织应收款' UNION ALL
    SELECT '1301', '平台兑换库存' UNION ALL
    SELECT '2001', '用户可用资金负债' UNION ALL
    SELECT '2002', '商户待结算负债' UNION ALL
    SELECT '2003', '用户冻结资金负债' UNION ALL
    SELECT '2004', '卡组织/处理商待结算负债' UNION ALL
    SELECT '2101', '退款待支付负债' UNION ALL
    SELECT '2301', '兑换清算负债' UNION ALL
    SELECT '4001', '兑换收入' UNION ALL
    SELECT '4002', '提币手续费收入' UNION ALL
    SELECT '4003', '商户收款手续费收入' UNION ALL
    SELECT '4004', '卡交易手续费收入' UNION ALL
    SELECT '4005', '交换费收入' UNION ALL
    SELECT '4006', '卡汇率差价收入' UNION ALL
    SELECT '5001', '支付手续费支出' UNION ALL
    SELECT '5002', '链上网络手续费' UNION ALL
    SELECT '5003', '卡组织及处理商手续费支出'
) expected
LEFT JOIN ledger_subject ls ON ls.subject_code = expected.subject_code
WHERE ls.id IS NULL
   OR ls.subject_name <> expected.subject_name;
