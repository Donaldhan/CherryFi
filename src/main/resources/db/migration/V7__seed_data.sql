-- =====================================================================
-- V7 初始数据：法律实体、资产、会计科目、资金账户、支付渠道、卡产品、演示用户
-- =====================================================================

INSERT INTO legal_entity (id, entity_code, entity_name, jurisdiction, base_currency, status, created_at, updated_at) VALUES
(1, 'US_ENTITY', 'CherryFi US LLC', 'US', 'USD', 'ACTIVE', NOW(3), NOW(3)),
(2, 'EU_ENTITY', 'CherryFi Europe B.V.', 'EU', 'EUR', 'ACTIVE', NOW(3), NOW(3)),
(3, 'UK_ENTITY', 'CherryFi UK Ltd', 'GB', 'GBP', 'ACTIVE', NOW(3), NOW(3));

INSERT INTO app_user (id, user_no, email, phone, kyc_status, status, created_at, updated_at) VALUES
(1001, 'U1001', 'alice@example.com', '+1-555-0101', 'VERIFIED', 'ACTIVE', NOW(3), NOW(3)),
(1002, 'U1002', 'bob@example.com', '+1-555-0102', 'VERIFIED', 'ACTIVE', NOW(3), NOW(3)),
(1003, 'U1003', 'carol@example.com', '+44-555-0103', 'PENDING', 'ACTIVE', NOW(3), NOW(3));

INSERT INTO organization (id, org_no, org_name, legal_entity_id, kyb_status, status, created_at, updated_at) VALUES
(2001, 'ORG2001', 'Demo Trading Corp', 1, 'VERIFIED', 'ACTIVE', NOW(3), NOW(3));

INSERT INTO organization_member (id, org_id, user_id, member_role, status, created_at, updated_at) VALUES
(1, 2001, 1001, 'OWNER', 'ACTIVE', NOW(3), NOW(3)),
(2, 2001, 1002, 'EMPLOYEE', 'ACTIVE', NOW(3), NOW(3));

-- 资产：资产与网络是两个维度，USDT-ERC20 与 USDT-TRC20 不能合并
INSERT INTO asset_master (id, asset_code, asset_name, asset_type, network, contract_address, decimals, status, created_at, updated_at) VALUES
(1, 'USD', 'US Dollar', 'FIAT', '', NULL, 2, 'ACTIVE', NOW(3), NOW(3)),
(2, 'EUR', 'Euro', 'FIAT', '', NULL, 2, 'ACTIVE', NOW(3), NOW(3)),
(3, 'GBP', 'British Pound', 'FIAT', '', NULL, 2, 'ACTIVE', NOW(3), NOW(3)),
(4, 'BTC', 'Bitcoin', 'CRYPTO', 'BITCOIN', NULL, 8, 'ACTIVE', NOW(3), NOW(3)),
(5, 'ETH', 'Ether', 'CRYPTO', 'ETHEREUM', NULL, 18, 'ACTIVE', NOW(3), NOW(3)),
(6, 'USDT', 'Tether USD (ERC20)', 'CRYPTO', 'ETHEREUM', '0xdac17f958d2ee523a2206206994597c13d831ec7', 6, 'ACTIVE', NOW(3), NOW(3)),
(7, 'USDT', 'Tether USD (TRC20)', 'CRYPTO', 'TRON', 'TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t', 6, 'ACTIVE', NOW(3), NOW(3)),
(8, 'USDC', 'USD Coin (ERC20)', 'CRYPTO', 'ETHEREUM', '0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48', 6, 'ACTIVE', NOW(3), NOW(3)),
(9, 'SOL', 'Solana', 'CRYPTO', 'SOLANA', NULL, 9, 'ACTIVE', NOW(3), NOW(3));

-- 会计科目体系
INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type, normal_side, currency_mode, status, created_at, updated_at) VALUES
(1001, '1001', '银行存款', NULL, 1, 'ASSET', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(1002, '1002', '链上钱包资产', NULL, 1, 'ASSET', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(1101, '1101', '支付渠道应收', NULL, 1, 'ASSET', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(1301, '1301', '平台兑换库存', NULL, 1, 'ASSET', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(2001, '2001', '用户可用资金负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(2002, '2002', '商户待结算负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(2003, '2003', '用户冻结资金负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(2101, '2101', '退款待支付负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(2301, '2301', '兑换清算负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(4001, '4001', '兑换收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(5001, '5001', '支付手续费支出', NULL, 1, 'EXPENSE', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
(5002, '5002', '链上网络手续费', NULL, 1, 'EXPENSE', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));

-- 平台资金账户（Treasury）
INSERT INTO treasury_account (id, account_no, legal_entity_id, account_name, account_type, institution_code,
                              external_account_ref, currency, network_id, asset_id, custody_provider, jurisdiction,
                              restricted_flag, status, created_at, updated_at) VALUES
(1, 'TA-BANK-US-CUSTOMER-USD', 1, 'US 客户资金托管账户', 'BANK_CUSTOMER_FUNDS', 'BANK_OF_DEMO', 'DEMO-ACC-001', 'USD', NULL, 1, NULL, 'US', 0, 'ACTIVE', NOW(3), NOW(3)),
(2, 'TA-BANK-US-OPERATING-USD', 1, 'US 运营资金账户', 'BANK_OPERATING', 'BANK_OF_DEMO', 'DEMO-ACC-002', 'USD', NULL, 1, NULL, 'US', 0, 'ACTIVE', NOW(3), NOW(3)),
(3, 'TA-CARD-SETTLE-USD', 1, '卡业务结算账户', 'CARD_SETTLEMENT', 'BANK_OF_DEMO', 'DEMO-ACC-003', 'USD', NULL, 1, NULL, 'US', 0, 'ACTIVE', NOW(3), NOW(3)),
(4, 'TA-BANK-EU-CUSTOMER-EUR', 2, 'EU 客户资金托管账户', 'BANK_CUSTOMER_FUNDS', 'EU_BANK_DEMO', 'DEMO-ACC-004', 'EUR', NULL, 2, NULL, 'EU', 0, 'ACTIVE', NOW(3), NOW(3)),
(5, 'TA-WALLET-USDC-ETH', 1, 'USDC 托管钱包', 'CRYPTO_CUSTODY', 'CUSTODY_DEMO', '0xdemo-wallet', 'USDC', 'ETHEREUM', 8, 'CUSTODY_DEMO', 'US', 0, 'ACTIVE', NOW(3), NOW(3));

INSERT INTO treasury_account_balance (id, treasury_account_id, currency, book_balance, available_balance,
                                      restricted_balance, pending_in_balance, pending_out_balance, version, updated_at) VALUES
(1, 1, 'USD', 0, 0, 0, 0, 0, 0, NOW(3)),
(2, 2, 'USD', 0, 0, 0, 0, 0, 0, NOW(3)),
(3, 3, 'USD', 0, 0, 0, 0, 0, 0, NOW(3)),
(4, 4, 'EUR', 0, 0, 0, 0, 0, 0, NOW(3)),
(5, 5, 'USDC', 0, 0, 0, 0, 0, 0, NOW(3));

-- 支付渠道
INSERT INTO payment_channel (id, channel_code, channel_name, channel_type, direction, country_code, currency_code,
                             status, priority, success_rate, cost_rate, min_amount, max_amount, timeout_ms, config,
                             created_at, updated_at) VALUES
(1, 'ACH_INBOUND', 'US ACH 入金', 'FIAT_BANK', 'INBOUND', 'US', 'USD', 'ACTIVE', 10, 0.990000, 0.00200000, 1, 100000, 10000, JSON_OBJECT('settlement', 'T+1'), NOW(3), NOW(3)),
(2, 'WIRE_INBOUND', 'US Wire 入金', 'FIAT_BANK', 'INBOUND', 'US', 'USD', 'ACTIVE', 20, 0.995000, 0.01000000, 1, 10000000, 30000, JSON_OBJECT('settlement', 'T+0'), NOW(3), NOW(3)),
(3, 'WIRE_OUTBOUND', 'US Wire 出金', 'FIAT_BANK', 'OUTBOUND', 'US', 'USD', 'ACTIVE', 10, 0.995000, 0.01000000, 1, 10000000, 30000, JSON_OBJECT('settlement', 'T+0'), NOW(3), NOW(3)),
(4, 'SEPA_INBOUND', 'SEPA 入金', 'FIAT_BANK', 'INBOUND', 'EU', 'EUR', 'ACTIVE', 10, 0.990000, 0.00300000, 1, 100000, 10000, JSON_OBJECT('settlement', 'T+1'), NOW(3), NOW(3)),
(5, 'SEPA_INSTANT_OUTBOUND', 'SEPA Instant 出金', 'FIAT_BANK', 'OUTBOUND', 'EU', 'EUR', 'ACTIVE', 10, 0.980000, 0.00400000, 1, 50000, 5000, JSON_OBJECT('settlement', 'instant'), NOW(3), NOW(3)),
(6, 'FPS_INBOUND', 'UK FPS 入金', 'FIAT_BANK', 'INBOUND', 'GB', 'GBP', 'ACTIVE', 10, 0.980000, 0.00300000, 1, 50000, 5000, JSON_OBJECT('settlement', 'instant'), NOW(3), NOW(3)),
(7, 'FPS_OUTBOUND', 'UK FPS 出金', 'FIAT_BANK', 'OUTBOUND', 'GB', 'GBP', 'ACTIVE', 10, 0.980000, 0.00400000, 1, 50000, 5000, JSON_OBJECT('settlement', 'instant'), NOW(3), NOW(3)),
(8, 'SWIFT_OUTBOUND', 'SWIFT 跨境汇款', 'FIAT_BANK', 'OUTBOUND', 'US', 'USD', 'ACTIVE', 50, 0.950000, 0.02000000, 1, 50000000, 60000, JSON_OBJECT('settlement', 'T+1'), NOW(3), NOW(3));

-- 卡产品
INSERT INTO card_product (id, product_code, product_name, card_type, currency, network, bin, issuer_code, status, config, created_at, updated_at) VALUES
(1, 'CF-VIRTUAL-USD', 'CherryFi Virtual USD Card', 'VIRTUAL', 'USD', 'VISA', '400000', 'DEMO_ISSUER', 'ACTIVE', JSON_OBJECT('daily_limit', 5000), NOW(3), NOW(3));

-- 账期
INSERT INTO ledger_period (id, period_code, period_start, period_end, status, closed_at, created_at) VALUES
(1, '2026-12', '2026-12-01 00:00:00.000', '2027-01-01 00:00:00.000', 'OPEN', NULL, NOW(3));
