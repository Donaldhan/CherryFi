-- =====================================================================
-- V14 卡业务汇率差价收入科目
-- 卡交易币种折算产生的汇率差属于卡业务收入，原先复用 4001 兑换收入会与兑换业务混账，
-- 独立为 4006 后可按业务线核对收入构成。
-- =====================================================================

INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type,
                            normal_side, currency_mode, status, created_at, updated_at)
VALUES (4006, '4006', '卡汇率差价收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));