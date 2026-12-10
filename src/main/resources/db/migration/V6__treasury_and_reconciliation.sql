-- =====================================================================
-- V6 资金头寸、清算结算与对账（Treasury / Settlement / Reconciliation）
-- Ledger 记录对客户负债与业务应收应付，Treasury 记录平台实际持有资金。
-- =====================================================================

CREATE TABLE treasury_account (
    id                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '资金账户主键',
    account_no          VARCHAR(64)  NOT NULL COMMENT '资金账户编号',
    legal_entity_id     BIGINT       NOT NULL COMMENT '法律实体 ID',
    account_name        VARCHAR(128) NOT NULL COMMENT '账户名称',
    account_type        VARCHAR(32)  NOT NULL COMMENT '类型：BANK_CUSTOMER_FUNDS/BANK_OPERATING/CARD_SETTLEMENT/CRYPTO_CUSTODY',
    institution_code    VARCHAR(64)  DEFAULT NULL COMMENT '银行/托管机构编码',
    external_account_ref VARCHAR(128) DEFAULT NULL COMMENT '外部账户引用',
    currency            VARCHAR(16)  NOT NULL COMMENT '币种',
    network_id          VARCHAR(64)  DEFAULT NULL COMMENT '链 ID',
    asset_id            BIGINT       DEFAULT NULL COMMENT '资产 ID',
    custody_provider    VARCHAR(64)  DEFAULT NULL COMMENT '托管服务商',
    jurisdiction        VARCHAR(32)  DEFAULT NULL COMMENT '辖区',
    restricted_flag     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否受限资金',
    status              VARCHAR(32)  NOT NULL COMMENT '状态：ACTIVE/FROZEN/CLOSED',
    created_at          DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at          DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_no (account_no),
    KEY idx_entity_currency (legal_entity_id, currency)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '平台实际资金账户（银行/托管钱包）';

CREATE TABLE treasury_account_balance (
    id                     BIGINT        NOT NULL AUTO_INCREMENT COMMENT '余额主键',
    treasury_account_id    BIGINT        NOT NULL COMMENT '资金账户 ID',
    currency               VARCHAR(16)   NOT NULL COMMENT '币种',
    book_balance           DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '账面余额',
    available_balance      DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '可用余额',
    restricted_balance     DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '受限余额',
    pending_in_balance     DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '在途入金',
    pending_out_balance    DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '在途出金',
    version                BIGINT        NOT NULL DEFAULT 0 COMMENT '版本号',
    updated_at             DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_currency (treasury_account_id, currency)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '资金账户余额视图，不替代银行/链上权威余额';

CREATE TABLE treasury_position_snapshot (
    id                  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '快照主键',
    snapshot_no         VARCHAR(64)   NOT NULL COMMENT '快照编号',
    legal_entity_id     BIGINT        NOT NULL COMMENT '法律实体 ID',
    treasury_account_id BIGINT        NOT NULL COMMENT '资金账户 ID',
    currency            VARCHAR(16)   NOT NULL COMMENT '币种',
    external_balance    DECIMAL(36,18) DEFAULT NULL COMMENT '外部/银行/链上余额',
    ledger_balance      DECIMAL(36,18) DEFAULT NULL COMMENT '对应账务余额',
    available_balance   DECIMAL(36,18) DEFAULT NULL COMMENT '可用余额',
    restricted_balance  DECIMAL(36,18) DEFAULT NULL COMMENT '受限余额',
    pending_balance     DECIMAL(36,18) DEFAULT NULL COMMENT '在途余额',
    source_time         DATETIME(3)   DEFAULT NULL COMMENT '外部数据时间',
    snapshot_time       DATETIME(3)   NOT NULL COMMENT '快照时间',
    created_at          DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_snapshot (snapshot_no, treasury_account_id, currency),
    KEY idx_snapshot_time (snapshot_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '资金头寸快照，按实体/账户/币种记录';

CREATE TABLE settlement_order (
    id                BIGINT        NOT NULL AUTO_INCREMENT COMMENT '结算单主键',
    settlement_no     VARCHAR(64)   NOT NULL COMMENT '结算单号',
    settlement_type   VARCHAR(32)   NOT NULL COMMENT '类型：BANK_TRANSFER/CARD_SETTLEMENT/LP_SETTLEMENT/INTERNAL_TRANSFER',
    legal_entity_id   BIGINT        NOT NULL COMMENT '法律实体 ID',
    source_account_id BIGINT        DEFAULT NULL COMMENT '转出资金账户 ID',
    target_account_id BIGINT        DEFAULT NULL COMMENT '转入资金账户 ID',
    external_reference VARCHAR(128) DEFAULT NULL COMMENT '外部参考号',
    currency          VARCHAR(16)   NOT NULL COMMENT '币种',
    amount            DECIMAL(36,18) NOT NULL COMMENT '结算金额',
    fee_amount        DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '结算手续费',
    status            VARCHAR(32)   NOT NULL COMMENT '状态：CREATED/SUBMITTED/PROCESSING/SETTLED/FAILED/CANCELLED',
    idempotency_key   VARCHAR(128)  NOT NULL COMMENT '幂等键',
    submitted_at      DATETIME(3)   DEFAULT NULL COMMENT '提交时间',
    completed_at      DATETIME(3)   DEFAULT NULL COMMENT '完成时间',
    created_at        DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at        DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_settlement_no (settlement_no),
    UNIQUE KEY uk_idempotency (idempotency_key),
    KEY idx_status_created (status, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '结算单，负责实际资金交割';

CREATE TABLE external_statement_file (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '对账文件主键',
    institution_code  VARCHAR(64)  NOT NULL COMMENT '机构编码',
    account_ref       VARCHAR(128) DEFAULT NULL COMMENT '账户引用',
    file_id           VARCHAR(128) NOT NULL COMMENT '机构文件 ID',
    file_name         VARCHAR(256) DEFAULT NULL COMMENT '文件名',
    file_checksum     VARCHAR(128) NOT NULL COMMENT '文件校验和',
    file_format       VARCHAR(32)  DEFAULT NULL COMMENT '文件格式',
    file_status       VARCHAR(32)  NOT NULL COMMENT '处理状态',
    record_count      INT          NOT NULL DEFAULT 0 COMMENT '记录总数',
    success_count     INT          NOT NULL DEFAULT 0 COMMENT '成功数',
    failure_count     INT          NOT NULL DEFAULT 0 COMMENT '失败数',
    statement_date    DATE         DEFAULT NULL COMMENT '对账日期',
    received_at       DATETIME(3)  NOT NULL COMMENT '接收时间',
    processed_at      DATETIME(3)  DEFAULT NULL COMMENT '处理完成时间',
    created_at        DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_institution_file (institution_code, file_id, file_checksum)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '外部对账文件批次';

CREATE TABLE external_transaction (
    id                     BIGINT        NOT NULL AUTO_INCREMENT COMMENT '外部流水主键',
    institution_code       VARCHAR(64)   NOT NULL COMMENT '机构编码',
    external_transaction_id VARCHAR(128) NOT NULL COMMENT '外部流水号',
    external_account_ref   VARCHAR(128)  DEFAULT NULL COMMENT '外部账户引用',
    transaction_type       VARCHAR(32)   DEFAULT NULL COMMENT '外部交易类型',
    direction              VARCHAR(16)   NOT NULL COMMENT '方向：DEBIT/CREDIT',
    currency               VARCHAR(16)   NOT NULL COMMENT '币种',
    amount                 DECIMAL(36,18) NOT NULL COMMENT '金额',
    fee_amount             DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '外部手续费',
    counterparty_reference VARCHAR(128)  DEFAULT NULL COMMENT '对手方参考',
    payment_reference      VARCHAR(128)  DEFAULT NULL COMMENT '平台支付参考号',
    transaction_time       DATETIME(3)   DEFAULT NULL COMMENT '交易时间',
    value_date             DATE          DEFAULT NULL COMMENT '起息日',
    source_file_id         BIGINT        DEFAULT NULL COMMENT '来源文件 ID',
    raw_data_reference     VARCHAR(256)  DEFAULT NULL COMMENT '原始数据引用',
    reconcile_status       VARCHAR(32)   NOT NULL DEFAULT 'PENDING' COMMENT '对账状态：PENDING/MATCHED/UNMATCHED/DIFFERENCE',
    created_at             DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_external_tx (institution_code, external_transaction_id),
    KEY idx_payment_reference (payment_reference),
    KEY idx_transaction_time (transaction_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '标准化外部流水，重复导入不会重复入账';

CREATE TABLE reconciliation_task (
    id               BIGINT      NOT NULL AUTO_INCREMENT COMMENT '对账任务主键',
    task_no          VARCHAR(64) NOT NULL COMMENT '任务编号',
    task_type        VARCHAR(32) NOT NULL COMMENT '类型：LEDGER_BALANCE/TX_ENTRY/ACCOUNT_LEDGER/BUSINESS_LEDGER/BANK/CHAIN/PROCESSOR/ALL',
    legal_entity_id  BIGINT      DEFAULT NULL COMMENT '法律实体 ID',
    currency         VARCHAR(16) DEFAULT NULL COMMENT '币种',
    business_date    DATE        DEFAULT NULL COMMENT '业务日期',
    source_system    VARCHAR(64) DEFAULT NULL COMMENT '源系统',
    target_system    VARCHAR(64) DEFAULT NULL COMMENT '目标系统',
    status           VARCHAR(32) NOT NULL COMMENT '状态：CREATED/RUNNING/COMPLETED/FAILED',
    total_count      BIGINT      NOT NULL DEFAULT 0 COMMENT '核对总数',
    matched_count    BIGINT      NOT NULL DEFAULT 0 COMMENT '匹配数',
    unmatched_count  BIGINT      NOT NULL DEFAULT 0 COMMENT '未匹配数',
    difference_count BIGINT      NOT NULL DEFAULT 0 COMMENT '差异数',
    started_at       DATETIME(3) DEFAULT NULL COMMENT '开始时间',
    finished_at      DATETIME(3) DEFAULT NULL COMMENT '完成时间',
    created_at       DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_task_no (task_no),
    KEY idx_type_date (task_type, business_date)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '对账任务';

CREATE TABLE reconciliation_match (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '匹配主键',
    task_id          BIGINT       NOT NULL COMMENT '对账任务 ID',
    source_record_id VARCHAR(128) NOT NULL COMMENT '源记录 ID',
    target_record_id VARCHAR(128) NOT NULL COMMENT '目标记录 ID',
    match_rule       VARCHAR(64)  NOT NULL COMMENT '匹配规则',
    match_score      DECIMAL(8,4) DEFAULT NULL COMMENT '匹配得分',
    match_status     VARCHAR(32)  NOT NULL COMMENT '匹配状态',
    matched_at       DATETIME(3)  NOT NULL COMMENT '匹配时间',
    PRIMARY KEY (id),
    KEY idx_task (task_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '对账匹配关系，支持一对多/多对一';

CREATE TABLE reconciliation_difference (
    id                     BIGINT        NOT NULL AUTO_INCREMENT COMMENT '差异主键',
    difference_no          VARCHAR(64)   NOT NULL COMMENT '差异编号',
    task_id                BIGINT        NOT NULL COMMENT '对账任务 ID',
    difference_type        VARCHAR(32)   NOT NULL COMMENT '差异类型',
    severity               VARCHAR(16)   NOT NULL COMMENT '严重级别：INFO/WARN/ERROR/CRITICAL',
    business_no            VARCHAR(128)  DEFAULT NULL COMMENT '业务编号',
    ledger_transaction_id  BIGINT        DEFAULT NULL COMMENT '账务交易 ID',
    external_transaction_id BIGINT       DEFAULT NULL COMMENT '外部流水 ID',
    currency               VARCHAR(16)   DEFAULT NULL COMMENT '币种',
    expected_amount        DECIMAL(36,18) DEFAULT NULL COMMENT '应有金额',
    actual_amount          DECIMAL(36,18) DEFAULT NULL COMMENT '实际金额',
    difference_amount      DECIMAL(36,18) DEFAULT NULL COMMENT '差异金额',
    status                 VARCHAR(32)   NOT NULL COMMENT '状态：DETECTED/ANALYZING/AUTO_FIXED/MANUAL_FIX/FALSE_POSITIVE/APPROVED/RESOLVED',
    reason                 VARCHAR(512)  DEFAULT NULL COMMENT '差异原因',
    resolution_action      VARCHAR(64)   DEFAULT NULL COMMENT '处理动作',
    resolved_by            VARCHAR(64)   DEFAULT NULL COMMENT '处理人',
    approved_by            VARCHAR(64)   DEFAULT NULL COMMENT '审批人',
    resolved_at            DATETIME(3)   DEFAULT NULL COMMENT '解决时间',
    created_at             DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_difference_no (difference_no),
    KEY idx_task_status (task_id, status),
    KEY idx_business_no (business_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '对账差异明细';
