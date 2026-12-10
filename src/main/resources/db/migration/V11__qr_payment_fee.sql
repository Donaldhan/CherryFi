-- =====================================================================
-- V11: 稳定币扫码支付手续费与商户待结算
-- 业务定位：用户在平台内用 USDT/USDC 余额扫码支付商户收款码，
--           平台按费率向商户收取收款手续费并确认收入。
-- 账务：借 2001 用户可用 / 贷 2002 商户待结算(净额) / 贷 4003 商户收款手续费收入
--       商户待结算按商户独立开立 2002 明细账户，与卡清算共用的平台 2002 隔离。
-- =====================================================================

INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type,
                            normal_side, currency_mode, status, created_at, updated_at)
VALUES (4003, '4003', '商户收款手续费收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));

ALTER TABLE qr_payment_order
    ADD COLUMN fee_rate   DECIMAL(12, 8)  NOT NULL DEFAULT 0 COMMENT '商户收款费率，如 0.006 表示 0.6%' AFTER amount,
    ADD COLUMN fee_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '平台向商户收取的收款手续费' AFTER fee_rate,
    ADD COLUMN net_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '商户净入账金额 = amount - fee_amount' AFTER fee_amount,
    ADD KEY idx_merchant_asset (merchant_id, asset_id, status);
