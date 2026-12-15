-- =====================================================================
-- V13: 卡清算手续费（持卡人手续费 / 处理商与卡组织费用 / 交换费）
-- 业务定位：费用按经济实质与确认时点记账，不把全部费用推迟到结算。
--   持卡人承担（CARDHOLDER_FEE、FX_SPREAD）：清算时随冻结资金扣收并确认收入
--     借 2003 用户冻结资金负债 / 贷 4004 卡交易手续费收入、4001 兑换收入
--   平台承担（PROCESSOR_FEE、SCHEME_FEE）：清算时确认费用并计入卡组织应付
--     借 5003 卡组织及处理商手续费支出 / 贷 2004 卡组织/处理商待结算负债
--   交换费（INTERCHANGE）：发卡侧应收
--     借 1102 卡组织应收款 / 贷 4005 交换费收入
--   结算阶段只做净额交割：借 2004(本金+平台费用) / 贷 1102(交换费) / 贷 1001(净额)
-- 科目：1102 卡组织应收款（资产）、4004 卡交易手续费收入、4005 交换费收入
-- =====================================================================

INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type,
                            normal_side, currency_mode, status, created_at, updated_at)
VALUES (1102, '1102', '卡组织应收款', NULL, 1, 'ASSET', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
       (4004, '4004', '卡交易手续费收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
       (4005, '4005', '交换费收入', NULL, 1, 'REVENUE', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));

ALTER TABLE card_clearing
    MODIFY COLUMN amount DECIMAL(36, 18) NOT NULL COMMENT '清算本金（账单币种，应付卡组织）',
    MODIFY COLUMN fee_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '平台承担的处理商与卡组织费用合计',
    ADD COLUMN cardholder_fee DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '持卡人承担的手续费与汇率差合计' AFTER amount,
    ADD COLUMN total_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '用户实际扣款合计 = amount + cardholder_fee' AFTER cardholder_fee;

CREATE TABLE card_clearing_fee (
    id               BIGINT         NOT NULL AUTO_INCREMENT COMMENT '清算费用主键',
    clearing_no      VARCHAR(64)    NOT NULL COMMENT '清算编号',
    authorization_no VARCHAR(64)    NOT NULL COMMENT '授权编号（冗余，便于按授权勾稽）',
    fee_type         VARCHAR(32)    NOT NULL COMMENT '费用类型：CARDHOLDER_FEE/FX_SPREAD/PROCESSOR_FEE/SCHEME_FEE/INTERCHANGE',
    fee_payer        VARCHAR(32)    NOT NULL COMMENT '费用承担方：USER/PLATFORM/SCHEME',
    fee_bearer       VARCHAR(32)    NOT NULL COMMENT '费用收取方：PLATFORM/PROCESSOR/SCHEME',
    subject_code     VARCHAR(16)    NOT NULL COMMENT '该费用对应的会计科目',
    fee_direction    VARCHAR(16)    NOT NULL COMMENT '该科目在清算分录中的方向：CREDIT（收入/应收）或 DEBIT（费用支出）',
    fee_amount       DECIMAL(36, 18) NOT NULL COMMENT '费用金额（账单币种）',
    currency         VARCHAR(16)    NOT NULL COMMENT '币种',
    fee_status       VARCHAR(32)    NOT NULL COMMENT '状态：POSTED（清算已入账）',
    created_at       DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at       DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_clearing_fee (clearing_no, fee_type),
    KEY idx_fee_authorization (authorization_no),
    KEY idx_fee_type (fee_type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡清算费用明细，每笔清算每种费用类型一条';

ALTER TABLE card_settlement_batch
    MODIFY COLUMN fee_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '处理商费用合计（清算阶段确认，计入 2004 应付）',
    MODIFY COLUMN scheme_fee_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '卡组织费用合计（清算阶段确认，计入 2004 应付）',
    MODIFY COLUMN net_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '实际交割净额 = gross + fee + scheme - interchange',
    ADD COLUMN interchange_amount DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '交换费应收，结算时冲减 1102' AFTER scheme_fee_amount;