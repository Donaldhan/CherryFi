-- =====================================================================
-- V2 账务核心（Ledger）
-- 设计基线：Ledger Entry 是不可变事实；Ledger Balance 是可由分录重建的快照；
-- 冻结/解冻通过“可用资金负债 <-> 冻结资金负债”重分类完成。
-- =====================================================================

CREATE TABLE ledger_subject (
    id              BIGINT       NOT NULL COMMENT '科目主键（与科目编码一致，便于核对）',
    subject_code    VARCHAR(64)  NOT NULL COMMENT '科目编码，如 1001/2001',
    subject_name    VARCHAR(128) NOT NULL COMMENT '科目名称',
    parent_id       BIGINT       DEFAULT NULL COMMENT '上级科目 ID',
    subject_level   TINYINT      NOT NULL COMMENT '科目层级：1-4',
    subject_type    VARCHAR(16)  NOT NULL COMMENT '科目类型：ASSET/LIABILITY/EQUITY/REVENUE/EXPENSE',
    normal_side     VARCHAR(8)   NOT NULL COMMENT '正常余额方向：DEBIT/CREDIT',
    currency_mode   VARCHAR(16)  NOT NULL DEFAULT 'MULTI' COMMENT '币种模式：MULTI/SINGLE',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE/INACTIVE',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_subject_code (subject_code),
    KEY idx_parent_id (parent_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '会计科目表，科目一旦使用不允许修改类型与余额方向';

CREATE TABLE ledger_account (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '账务账户主键',
    account_no      VARCHAR(64)  NOT NULL COMMENT '账务账户编号，业务侧按此号记账',
    subject_id      BIGINT       NOT NULL COMMENT '所属科目 ID',
    owner_type      VARCHAR(32)  NOT NULL COMMENT '归属类型：USER/ORGANIZATION/PLATFORM/CHANNEL/MERCHANT',
    owner_id        VARCHAR(64)  NOT NULL COMMENT '归属对象 ID',
    account_type    VARCHAR(32)  NOT NULL COMMENT '账务账户类型',
    legal_entity    VARCHAR(64)  NOT NULL COMMENT '法律实体编码',
    currency        VARCHAR(16)  NOT NULL COMMENT '币种/资产代码',
    network         VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '区块链网络，法币为空字符串',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_no (account_no),
    UNIQUE KEY uk_owner_subject_asset (owner_type, owner_id, subject_id, legal_entity, currency, network),
    KEY idx_subject_id (subject_id),
    KEY idx_owner (owner_type, owner_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '明细账务账户，一个科目可对应多个用户/平台明细账户';

CREATE TABLE ledger_transaction (
    id                  BIGINT       NOT NULL COMMENT '账务交易主键（应用侧生成，非自增）',
    transaction_no      VARCHAR(64)  NOT NULL COMMENT '账务交易编号',
    business_type       VARCHAR(32)  NOT NULL COMMENT '业务类型：DEPOSIT/WITHDRAWAL/CARD_AUTHORIZATION/TRANSFER 等',
    business_no         VARCHAR(64)  NOT NULL COMMENT '业务编号',
    business_event_type VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '业务事件类型：HOLD/COMMIT/RELEASE/POST/REVERSAL 等',
    idempotency_key     VARCHAR(128) NOT NULL COMMENT '账务幂等键',
    transaction_type    VARCHAR(32)  NOT NULL COMMENT '账务交易类型',
    legal_entity        VARCHAR(64)  NOT NULL COMMENT '法律实体编码',
    currency            VARCHAR(16)  DEFAULT NULL COMMENT '交易主币种（多币种分录按分录自身币种平衡）',
    transaction_status  VARCHAR(16)  NOT NULL COMMENT '状态：POSTED/REVERSED',
    reversal_of         BIGINT       DEFAULT NULL COMMENT '被冲正的原始交易 ID',
    description         VARCHAR(512) DEFAULT NULL COMMENT '描述',
    business_time       DATETIME(3)  DEFAULT NULL COMMENT '业务发生时间',
    posted_at           DATETIME(3)  DEFAULT NULL COMMENT '过账时间',
    created_at          DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at          DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_transaction_no (transaction_no),
    UNIQUE KEY uk_business (legal_entity, business_type, business_no, business_event_type),
    UNIQUE KEY uk_idempotency (legal_entity, idempotency_key),
    KEY idx_status_created (transaction_status, created_at),
    KEY idx_reversal_of (reversal_of)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '账务交易主表，一笔交易按币种借贷平衡';

CREATE TABLE ledger_entry (
    id                BIGINT        NOT NULL COMMENT '分录主键（应用侧生成）',
    transaction_id    BIGINT        NOT NULL COMMENT '账务交易 ID',
    transaction_no    VARCHAR(64)   NOT NULL COMMENT '账务交易编号',
    line_no           INT           NOT NULL COMMENT '交易内行号',
    ledger_account_id BIGINT        NOT NULL COMMENT '账务账户 ID',
    subject_id        BIGINT        NOT NULL COMMENT '科目 ID',
    currency          VARCHAR(16)   NOT NULL COMMENT '币种',
    network           VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '网络',
    entry_type        VARCHAR(8)    NOT NULL COMMENT '借贷方向：DEBIT/CREDIT',
    amount            DECIMAL(36,18) NOT NULL COMMENT '金额，必须大于零',
    business_type     VARCHAR(32)   NOT NULL COMMENT '业务类型',
    business_no       VARCHAR(64)   NOT NULL COMMENT '业务编号',
    legal_entity      VARCHAR(64)   NOT NULL COMMENT '法律实体编码',
    description       VARCHAR(512)  DEFAULT NULL COMMENT '分录描述',
    created_at        DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_transaction_line (transaction_id, line_no),
    KEY idx_account_time (ledger_account_id, created_at, id),
    KEY idx_business (business_type, business_no),
    KEY idx_transaction (transaction_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '复式记账分录，不可 UPDATE/DELETE，错误通过冲正处理';

CREATE TABLE ledger_account_balance (
    ledger_account_id BIGINT        NOT NULL COMMENT '账务账户 ID',
    currency          VARCHAR(16)   NOT NULL COMMENT '币种',
    network           VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '网络',
    debit_total       DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '借方累计发生额',
    credit_total      DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '贷方累计发生额',
    version           BIGINT        NOT NULL DEFAULT 0 COMMENT '版本号',
    updated_at        DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (ledger_account_id, currency, network)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '账务余额快照，可从 ledger_entry 重建';

CREATE TABLE ledger_outbox (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'Outbox 主键',
    event_id        VARCHAR(64)  NOT NULL COMMENT '事件唯一 ID',
    aggregate_type  VARCHAR(32)  NOT NULL COMMENT '聚合类型：LEDGER/PAYMENT/CARD/SETTLEMENT',
    aggregate_id    VARCHAR(64)  NOT NULL COMMENT '聚合 ID',
    event_type      VARCHAR(64)  NOT NULL COMMENT '事件类型',
    payload         JSON         NOT NULL COMMENT '事件载荷',
    publish_status  VARCHAR(16)  NOT NULL DEFAULT 'NEW' COMMENT '发布状态：NEW/RETRY/PUBLISHED',
    retry_count     INT          NOT NULL DEFAULT 0 COMMENT '重试次数',
    next_retry_at   DATETIME(3)  DEFAULT NULL COMMENT '下次重试时间',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    published_at    DATETIME(3)  DEFAULT NULL COMMENT '发布时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_event_id (event_id),
    KEY idx_publish_status (publish_status, next_retry_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '事务性 Outbox，解决数据库提交与事件发布的一致性';

CREATE TABLE ledger_period (
    id              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '账期主键',
    period_code     VARCHAR(32) NOT NULL COMMENT '账期编码，如 2026-12',
    period_start    DATETIME(3) NOT NULL COMMENT '账期开始',
    period_end      DATETIME(3) NOT NULL COMMENT '账期结束',
    status          VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT '状态：OPEN/CLOSED',
    closed_at       DATETIME(3) DEFAULT NULL COMMENT '关账时间',
    created_at      DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_period_code (period_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '会计账期，关账后禁止回写';

CREATE TABLE ledger_idempotency_record (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '幂等记录主键',
    idempotency_key VARCHAR(128) NOT NULL COMMENT '幂等键',
    legal_entity    VARCHAR(64)  NOT NULL COMMENT '法律实体编码',
    request_hash    VARCHAR(128) NOT NULL COMMENT '请求指纹，防止同键不同内容',
    transaction_no  VARCHAR(64)  DEFAULT NULL COMMENT '对应账务交易号',
    status          VARCHAR(16)  NOT NULL DEFAULT 'SUCCESS' COMMENT '处理状态',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_entity_idempotency (legal_entity, idempotency_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '账务幂等记录，保留请求指纹与处理结果';
