-- =====================================================================
-- V5 发卡系统（Card Issuing）
-- 授权只冻结资金，清算才最终扣款；授权、清算、退款、拒付相互独立。
-- =====================================================================

CREATE TABLE card_product (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '卡产品主键',
    product_code VARCHAR(64)  NOT NULL COMMENT '产品编码',
    product_name VARCHAR(128) NOT NULL COMMENT '产品名称',
    card_type    VARCHAR(32)  NOT NULL COMMENT '卡类型：VIRTUAL/PHYSICAL/CORPORATE',
    currency     VARCHAR(16)  NOT NULL COMMENT '结算币种',
    network      VARCHAR(32)  NOT NULL COMMENT '卡组织：VISA/MASTERCARD',
    bin          VARCHAR(16)  DEFAULT NULL COMMENT 'BIN 号段',
    issuer_code  VARCHAR(64)  DEFAULT NULL COMMENT 'Issuer/BIN Sponsor 编码',
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态',
    config       JSON         DEFAULT NULL COMMENT '卡产品配置',
    created_at   DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at   DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_code (product_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡产品';

CREATE TABLE card_account (
    id              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '卡账户主键',
    card_account_no VARCHAR(64) NOT NULL COMMENT '卡账户编号',
    user_id         BIGINT      NOT NULL COMMENT '用户 ID',
    account_id      BIGINT      NOT NULL COMMENT '绑定的资金账户 ID',
    asset_id        BIGINT      NOT NULL COMMENT '结算资产 ID',
    legal_entity_id BIGINT      NOT NULL COMMENT '法律实体 ID',
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE/FROZEN/CLOSED',
    created_at      DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3) NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_card_account_no (card_account_no),
    KEY idx_user (user_id),
    KEY idx_account (account_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡账户与资金账户绑定关系';

CREATE TABLE card (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '卡片主键',
    card_no         VARCHAR(64)  NOT NULL COMMENT '平台卡片编号（非 PAN）',
    card_product_id BIGINT       NOT NULL COMMENT '卡产品 ID',
    card_account_id BIGINT       NOT NULL COMMENT '卡账户 ID',
    user_id         BIGINT       NOT NULL COMMENT '持卡人用户 ID',
    card_type       VARCHAR(32)  NOT NULL COMMENT '卡类型',
    masked_pan      VARCHAR(32)  NOT NULL COMMENT '脱敏卡号',
    expiry_month    INT          NOT NULL COMMENT '有效期月',
    expiry_year     INT          NOT NULL COMMENT '有效期年',
    status          VARCHAR(32)  NOT NULL COMMENT '状态：PENDING/ACTIVE/FROZEN/CANCELLED/EXPIRED',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_card_no (card_no),
    KEY idx_card_account (card_account_id),
    KEY idx_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡片元数据，不保存完整 PAN/CVV';

CREATE TABLE card_authorization (
    id                       BIGINT        NOT NULL AUTO_INCREMENT COMMENT '授权主键',
    authorization_no         VARCHAR(64)   NOT NULL COMMENT '平台授权编号',
    processor_code           VARCHAR(32)   NOT NULL COMMENT '卡处理商编码',
    processor_transaction_id VARCHAR(128)  NOT NULL COMMENT '处理商授权交易 ID',
    network_reference_id     VARCHAR(128)  DEFAULT NULL COMMENT '卡组织参考号',
    card_id                  BIGINT        NOT NULL COMMENT '卡片 ID',
    card_account_id          BIGINT        NOT NULL COMMENT '卡账户 ID',
    account_id               BIGINT        NOT NULL COMMENT '资金账户 ID',
    asset_id                 BIGINT        NOT NULL COMMENT '资产 ID',
    merchant_id              VARCHAR(128)  DEFAULT NULL COMMENT '商户 ID',
    merchant_name            VARCHAR(256)  DEFAULT NULL COMMENT '商户名称',
    mcc                      VARCHAR(8)    DEFAULT NULL COMMENT '商户类别码',
    merchant_country         VARCHAR(8)    DEFAULT NULL COMMENT '商户国家',
    transaction_currency     VARCHAR(16)   NOT NULL COMMENT '交易币种',
    transaction_amount       DECIMAL(36,18) NOT NULL COMMENT '交易金额',
    billing_currency         VARCHAR(16)   NOT NULL COMMENT '结算币种',
    authorized_amount        DECIMAL(36,18) NOT NULL COMMENT '授权金额',
    captured_amount          DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '累计清算金额',
    reversed_amount          DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '累计撤销金额',
    refunded_amount          DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '累计退款金额',
    remaining_hold_amount    DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '剩余冻结金额',
    hold_id                  BIGINT        DEFAULT NULL COMMENT '资金冻结记录 ID',
    hold_no                  VARCHAR(64)   DEFAULT NULL COMMENT '资金冻结单号',
    authorization_code       VARCHAR(64)   DEFAULT NULL COMMENT '授权码',
    authorization_status     VARCHAR(32)   NOT NULL COMMENT '授权状态：AUTHORIZED/PARTIALLY_CAPTURED/CLEARED/REVERSED/DECLINED/EXPIRED',
    risk_result              VARCHAR(32)   DEFAULT NULL COMMENT '风控结果',
    response_code            VARCHAR(32)   DEFAULT NULL COMMENT '处理商响应码',
    authorization_time       DATETIME(3)   DEFAULT NULL COMMENT '授权时间',
    expire_time              DATETIME(3)   DEFAULT NULL COMMENT '授权过期时间',
    idempotency_key          VARCHAR(128)  NOT NULL COMMENT '授权幂等键',
    version                  BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    created_at               DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at               DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_authorization_no (authorization_no),
    UNIQUE KEY uk_processor_transaction (processor_code, processor_transaction_id),
    KEY idx_card_id (card_id),
    KEY idx_card_account_id (card_account_id),
    KEY idx_authorization_status (authorization_status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡授权，授权仅冻结资金不代表最终清算';

CREATE TABLE card_authorization_event (
    id                  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '授权事件主键',
    authorization_id    BIGINT        NOT NULL COMMENT '授权 ID',
    authorization_no    VARCHAR(64)   NOT NULL COMMENT '授权编号',
    event_type          VARCHAR(32)   NOT NULL COMMENT '事件类型：INITIAL_AUTHORIZATION/INCREMENTAL_AUTHORIZATION/PARTIAL_REVERSAL/FULL_REVERSAL/CAPTURE/EXPIRATION/AUTHORIZATION_ADJUSTMENT',
    processor_event_id  VARCHAR(128)  NOT NULL COMMENT '处理商事件 ID',
    amount              DECIMAL(36,18) NOT NULL COMMENT '事件金额',
    currency            VARCHAR(16)   NOT NULL COMMENT '事件币种',
    event_time          DATETIME(3)   DEFAULT NULL COMMENT '事件时间',
    idempotency_key     VARCHAR(128)  NOT NULL COMMENT '事件幂等键',
    created_at          DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_processor_event (processor_event_id),
    KEY idx_authorization (authorization_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '授权生命周期事件';

CREATE TABLE card_clearing (
    id                    BIGINT        NOT NULL AUTO_INCREMENT COMMENT '清算主键',
    clearing_no           VARCHAR(64)   NOT NULL COMMENT '平台清算编号',
    processor_code        VARCHAR(32)   NOT NULL COMMENT '卡处理商编码',
    processor_clearing_id VARCHAR(128)  NOT NULL COMMENT '处理商清算 ID',
    authorization_no      VARCHAR(64)   NOT NULL COMMENT '授权编号',
    card_id               BIGINT        NOT NULL COMMENT '卡片 ID',
    card_account_id       BIGINT        NOT NULL COMMENT '卡账户 ID',
    account_id            BIGINT        NOT NULL COMMENT '资金账户 ID',
    currency              VARCHAR(16)   NOT NULL COMMENT '币种',
    amount                DECIMAL(36,18) NOT NULL COMMENT '清算金额',
    fee_amount            DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '清算手续费',
    status                VARCHAR(32)   NOT NULL COMMENT '状态：RECEIVED/POSTED/FAILED',
    clearing_time         DATETIME(3)   DEFAULT NULL COMMENT '清算时间',
    created_at            DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at            DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_clearing_no (clearing_no),
    UNIQUE KEY uk_processor_clearing (processor_code, processor_clearing_id),
    KEY idx_authorization (authorization_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡清算，清算金额可小于授权金额';

CREATE TABLE card_refund (
    id                  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '卡退款主键',
    refund_no           VARCHAR(64)   NOT NULL COMMENT '退款编号',
    authorization_no    VARCHAR(64)   NOT NULL COMMENT '关联授权编号',
    clearing_no         VARCHAR(64)   DEFAULT NULL COMMENT '关联清算编号',
    card_id             BIGINT        NOT NULL COMMENT '卡片 ID',
    account_id          BIGINT        NOT NULL COMMENT '资金账户 ID',
    currency            VARCHAR(16)   NOT NULL COMMENT '币种',
    amount              DECIMAL(36,18) NOT NULL COMMENT '退款金额',
    reason              VARCHAR(256)  DEFAULT NULL COMMENT '退款原因',
    status              VARCHAR(32)   NOT NULL COMMENT '状态：CREATED/PROCESSING/SUCCEEDED/FAILED',
    processor_refund_id VARCHAR(128)  DEFAULT NULL COMMENT '处理商退款 ID',
    idempotency_key     VARCHAR(128)  NOT NULL COMMENT '幂等键',
    created_at          DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at          DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_no (refund_no),
    UNIQUE KEY uk_refund_idempotency (idempotency_key),
    KEY idx_authorization (authorization_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡退款';

CREATE TABLE card_chargeback (
    id                BIGINT        NOT NULL AUTO_INCREMENT COMMENT '拒付主键',
    chargeback_no     VARCHAR(64)   NOT NULL COMMENT '拒付编号',
    authorization_no  VARCHAR(64)   NOT NULL COMMENT '关联授权编号',
    card_id           BIGINT        NOT NULL COMMENT '卡片 ID',
    account_id        BIGINT        NOT NULL COMMENT '资金账户 ID',
    currency          VARCHAR(16)   NOT NULL COMMENT '币种',
    amount            DECIMAL(36,18) NOT NULL COMMENT '拒付金额',
    reason_code       VARCHAR(64)   DEFAULT NULL COMMENT '拒付原因码',
    status            VARCHAR(32)   NOT NULL COMMENT '状态：RECEIVED/UNDER_REVIEW/ACCEPTED/REJECTED/CLOSED',
    processor_case_id VARCHAR(128)  DEFAULT NULL COMMENT '处理商案件 ID',
    created_at        DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at        DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_chargeback_no (chargeback_no),
    KEY idx_authorization (authorization_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '卡拒付/争议案件';

CREATE TABLE card_processor_event (
    id                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '处理商事件主键',
    processor_code      VARCHAR(32)  NOT NULL COMMENT '处理商编码',
    processor_event_id  VARCHAR(128) NOT NULL COMMENT '处理商事件 ID',
    event_type          VARCHAR(64)  NOT NULL COMMENT '事件类型',
    business_reference  VARCHAR(128) DEFAULT NULL COMMENT '业务参考号',
    payload_hash        VARCHAR(128) DEFAULT NULL COMMENT '载荷摘要',
    payload_location    VARCHAR(256) DEFAULT NULL COMMENT '脱敏载荷存储位置',
    signature_status    VARCHAR(32)  NOT NULL DEFAULT 'UNVERIFIED' COMMENT '签名状态',
    process_status      VARCHAR(32)  NOT NULL DEFAULT 'RECEIVED' COMMENT '处理状态',
    received_at         DATETIME(3)  NOT NULL COMMENT '接收时间',
    processed_at        DATETIME(3)  DEFAULT NULL COMMENT '处理时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_processor_event (processor_code, processor_event_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '处理商事件统一接收表';

CREATE TABLE card_outbox (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'Outbox 主键',
    event_id        VARCHAR(64)  NOT NULL COMMENT '事件唯一 ID',
    aggregate_type  VARCHAR(32)  NOT NULL COMMENT '聚合类型',
    aggregate_id    VARCHAR(64)  NOT NULL COMMENT '聚合 ID',
    event_type      VARCHAR(64)  NOT NULL COMMENT '事件类型',
    payload         JSON         NOT NULL COMMENT '事件载荷',
    publish_status  VARCHAR(16)  NOT NULL DEFAULT 'NEW' COMMENT '发布状态',
    retry_count     INT          NOT NULL DEFAULT 0 COMMENT '重试次数',
    next_retry_at   DATETIME(3)  DEFAULT NULL COMMENT '下次重试时间',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    published_at    DATETIME(3)  DEFAULT NULL COMMENT '发布时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_event_id (event_id),
    KEY idx_publish_status (publish_status, next_retry_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '发卡域 Outbox';
