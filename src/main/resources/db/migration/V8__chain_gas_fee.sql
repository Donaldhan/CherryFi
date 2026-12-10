-- =====================================================================
-- V8 链上归集 Gas 费用建模
-- 归集本金属于平台自有地址间的内部划转，不产生账务分录；
-- 但 ERC20/TRC20 归集消耗的是链原生币（如 ETH），需要跨币种单独计量与记账。
-- =====================================================================

ALTER TABLE blockchain_transaction
    ADD COLUMN gas_asset_id BIGINT DEFAULT NULL COMMENT 'Gas 支付资产 ID（跨币种，如 ERC20 归集消耗的 ETH）' AFTER fee_amount,
    ADD COLUMN gas_fee_amount DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT 'Gas 费用数量，按 gas_asset_id 计量' AFTER gas_asset_id,
    ADD COLUMN gas_payer_address VARCHAR(128) DEFAULT NULL COMMENT 'Gas 付款地址（平台地址，参与 CHAIN 对账）' AFTER gas_fee_amount;

CREATE INDEX idx_gas_asset ON blockchain_transaction (chain_id, gas_asset_id);
