-- =====================================================================
-- V12: 卡清算结算（Card Settlement）、卡组织费用与拒付争议
-- 业务定位：清算只确认应收应付（借 2003 / 贷 2004），结算完成与
--           卡组织/处理商的实际资金交割（借 2004 / 贷 1001）。
-- 科目：2004 卡组织/处理商待结算负债（新增）
--       5003 卡组织及处理商手续费支出（新增）
--       2002 商户待结算负债保留给扫码/商户收款，不再承接卡清算。
-- =====================================================================

INSERT INTO ledger_subject (id, subject_code, subject_name, parent_id, subject_level, subject_type,
                            normal_side, currency_mode, status, created_at, updated_at)
VALUES (2004, '2004', '卡组织/处理商待结算负债', NULL, 1, 'LIABILITY', 'CREDIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3)),
       (5003, '5003', '卡组织及处理商手续费支出', NULL, 1, 'EXPENSE', 'DEBIT', 'MULTI', 'ACTIVE', NOW(3), NOW(3));

CREATE TABLE card_settlement_batch (
    id                 BIGINT         NOT NULL AUTO_INCREMENT COMMENT '结算批次主键',
    batch_no           VARCHAR(64)    NOT NULL COMMENT '平台结算批次号',
    processor_code     VARCHAR(32)    NOT NULL COMMENT '卡处理商编码',
    legal_entity_id    BIGINT         NOT NULL COMMENT '法律实体 ID',
    currency           VARCHAR(16)    NOT NULL COMMENT '结算币种',
    settlement_date    DATE           NOT NULL COMMENT '结算日期',
    gross_amount       DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '清算合计金额（应付卡组织）',
    fee_amount         DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '处理商从清算款中扣留的手续费（含在 gross 内）',
    scheme_fee_amount  DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '卡组织额外费用，结算时计入 5003',
    net_amount         DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '实际支付给处理商金额 = gross - fee',
    item_count         INT            NOT NULL DEFAULT 0 COMMENT '归集的清算笔数',
    status             VARCHAR(32)    NOT NULL COMMENT '状态：CREATED/INSTRUCTED/SETTLED/FAILED',
    idempotency_key    VARCHAR(128)   NOT NULL COMMENT '创建批次幂等键',
    version            INT            NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    settled_at         DATETIME(3)    DEFAULT NULL COMMENT '结算完成时间',
    created_at         DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at         DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_batch_no (batch_no),
    UNIQUE KEY uk_batch_idem (idempotency_key),
    KEY idx_batch_dim (processor_code, legal_entity_id, currency, settlement_date),
    KEY idx_status (status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡结算批次，按处理商/实体/币种/结算日归集清算';

CREATE TABLE card_settlement_item (
    id          BIGINT         NOT NULL AUTO_INCREMENT COMMENT '结算明细主键',
    batch_id    BIGINT         NOT NULL COMMENT '结算批次 ID',
    batch_no    VARCHAR(64)    NOT NULL COMMENT '结算批次号',
    clearing_no VARCHAR(64)    NOT NULL COMMENT '清算编号',
    amount      DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '清算金额',
    fee_amount  DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '该笔清算手续费',
    net_amount  DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '该笔净额',
    created_at  DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_item_clearing (clearing_no),
    KEY idx_item_batch (batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡结算明细，一笔清算只能被一个批次归集';

CREATE TABLE card_settlement_instruction (
    id                  BIGINT         NOT NULL AUTO_INCREMENT COMMENT '结算指令主键',
    instruction_no      VARCHAR(64)    NOT NULL COMMENT '结算指令号',
    batch_id            BIGINT         NOT NULL COMMENT '结算批次 ID',
    batch_no            VARCHAR(64)    NOT NULL COMMENT '结算批次号',
    treasury_account_id BIGINT         DEFAULT NULL COMMENT '出款资金账户 ID',
    amount              DECIMAL(36, 18) NOT NULL DEFAULT 0 COMMENT '指令金额',
    currency            VARCHAR(16)    NOT NULL COMMENT '币种',
    external_ref        VARCHAR(128)   DEFAULT NULL COMMENT '处理商/银行外部流水号',
    status              VARCHAR(32)    NOT NULL COMMENT '状态：CREATED/SENT/CONFIRMED/FAILED',
    executed_at         DATETIME(3)    DEFAULT NULL COMMENT '执行时间',
    created_at          DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at          DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_instruction_no (instruction_no),
    UNIQUE KEY uk_external_ref (external_ref),
    KEY idx_instruction_batch (batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡结算指令，跟踪外部资金交割';

ALTER TABLE card_clearing
    ADD COLUMN transaction_amount DECIMAL(36, 18) DEFAULT NULL COMMENT '交易币种金额' AFTER amount,
    ADD COLUMN fx_rate            DECIMAL(20, 10) DEFAULT NULL COMMENT '交易币种对账单币种汇率' AFTER transaction_amount,
    ADD COLUMN settlement_batch_id BIGINT        DEFAULT NULL COMMENT '所属结算批次 ID',
    ADD KEY idx_settlement_batch (settlement_batch_id);

CREATE TABLE card_dispute (
    id                   BIGINT         NOT NULL AUTO_INCREMENT COMMENT '争议主键',
    dispute_no           VARCHAR(64)    NOT NULL COMMENT '平台争议编号',
    processor_dispute_id VARCHAR(128)   NOT NULL COMMENT '处理商争议 ID',
    authorization_no     VARCHAR(64)    NOT NULL COMMENT '授权编号',
    clearing_no          VARCHAR(64)    DEFAULT NULL COMMENT '清算编号',
    account_id           BIGINT         NOT NULL COMMENT '追偿资金账户 ID',
    type                 VARCHAR(32)    NOT NULL COMMENT '争议类型：CHARGEBACK/RETRIEVAL',
    amount               DECIMAL(36, 18) NOT NULL COMMENT '争议金额',
    currency             VARCHAR(16)    NOT NULL COMMENT '币种',
    reason               VARCHAR(255)   DEFAULT NULL COMMENT '争议原因',
    status               VARCHAR(32)    NOT NULL COMMENT '状态：OPEN/WON/LOST',
    idempotency_key      VARCHAR(128)   NOT NULL COMMENT '幂等键',
    resolved_at          DATETIME(3)    DEFAULT NULL COMMENT '结案时间',
    created_at           DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at           DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_dispute_no (dispute_no),
    UNIQUE KEY uk_processor_dispute (processor_dispute_id),
    UNIQUE KEY uk_dispute_idem (idempotency_key),
    KEY idx_dispute_auth (authorization_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡拒付/争议，LOST 时从用户可用余额追偿';

CREATE TABLE fx_rate (
    id             BIGINT         NOT NULL AUTO_INCREMENT COMMENT '汇率主键',
    base_currency  VARCHAR(16)    NOT NULL COMMENT '基础币种（交易币种）',
    quote_currency VARCHAR(16)    NOT NULL COMMENT '报价币种（账单币种）',
    rate           DECIMAL(20, 10) NOT NULL COMMENT '1 基础币种 = rate 报价币种',
    effective_date DATE           NOT NULL COMMENT '生效日期',
    status         VARCHAR(16)    NOT NULL COMMENT '状态：ACTIVE/INACTIVE',
    created_at     DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at     DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_fx_pair_date (base_currency, quote_currency, effective_date)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '交易币种与账单币种折算汇率';

INSERT INTO fx_rate (base_currency, quote_currency, rate, effective_date, status, created_at, updated_at)
VALUES ('USD', 'USD', 1.0000000000, '2026-01-01', 'ACTIVE', NOW(3), NOW(3)),
       ('EUR', 'USD', 1.1000000000, '2026-01-01', 'ACTIVE', NOW(3), NOW(3));
