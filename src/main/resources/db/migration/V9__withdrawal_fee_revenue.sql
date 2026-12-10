-- =====================================================================
-- V9 提币手续费收入与提币 Gas 建模
-- 用户支付的 fee 属于平台收入，不应随本金贷记 1002；
-- 提币消耗的链上 Gas 由平台自付，跨币种（如 ETH）单独计量。
-- =====================================================================

INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type,
                            normal_side, currency_mode, status, created_at, updated_at)
VALUES (4002, '4002', '提币手续费收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));

ALTER TABLE withdrawal_order
    ADD COLUMN gas_asset_id BIGINT DEFAULT NULL COMMENT 'Gas 支付资产 ID（跨币种，如 ERC20 提币消耗的 ETH）' AFTER fee_amount,
    ADD COLUMN gas_fee_amount DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT 'Gas 费用数量，按 gas_asset_id 计量' AFTER gas_asset_id,
    ADD COLUMN gas_payer_address VARCHAR(128) DEFAULT NULL COMMENT 'Gas 付款地址（平台热钱包地址）' AFTER gas_fee_amount;
