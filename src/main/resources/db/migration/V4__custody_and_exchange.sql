-- =====================================================================
-- V4 数字资产托管（Custody）与兑换（Exchange）预留表
-- 本期代码不实现外部链上/做市商对接，仅保留与主体资金模型一致的数据结构。
-- =====================================================================

CREATE TABLE wallet (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '钱包主键',
    wallet_no        VARCHAR(64)  NOT NULL COMMENT '钱包编号',
    wallet_type      VARCHAR(32)  NOT NULL COMMENT '钱包类型：HOT/WARM/COLD/SWEEP/DEPOSIT',
    chain_id         VARCHAR(32)  NOT NULL COMMENT '链 ID',
    asset_id         BIGINT       NOT NULL COMMENT '资产 ID',
    custody_provider VARCHAR(64)  DEFAULT NULL COMMENT '托管服务商',
    status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态',
    created_at       DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at       DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_wallet_no (wallet_no),
    KEY idx_chain_asset (chain_id, asset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '链上钱包';

CREATE TABLE wallet_address (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '地址主键',
    wallet_id    BIGINT       NOT NULL COMMENT '钱包 ID',
    chain_id     VARCHAR(32)  NOT NULL COMMENT '链 ID',
    address      VARCHAR(128) NOT NULL COMMENT '链上地址',
    memo_tag     VARCHAR(64)  DEFAULT NULL COMMENT 'Memo/Tag',
    address_type VARCHAR(32)  NOT NULL COMMENT '地址类型：DEPOSIT/SWEEP/WITHDRAW',
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态',
    created_at   DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_chain_address (chain_id, address, memo_tag),
    KEY idx_wallet (wallet_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '充值/归集/提现地址';

CREATE TABLE blockchain_transaction (
    id                 BIGINT        NOT NULL AUTO_INCREMENT COMMENT '链上交易主键',
    chain_id           VARCHAR(32)   NOT NULL COMMENT '链 ID',
    tx_hash            VARCHAR(128)  NOT NULL COMMENT '交易哈希',
    event_index        INT           NOT NULL DEFAULT 0 COMMENT '交易内事件序号',
    block_number       BIGINT        DEFAULT NULL COMMENT '区块高度',
    from_address       VARCHAR(128)  DEFAULT NULL COMMENT '付款地址',
    to_address         VARCHAR(128)  DEFAULT NULL COMMENT '收款地址',
    asset_id           BIGINT        NOT NULL COMMENT '资产 ID',
    amount             DECIMAL(36,18) NOT NULL COMMENT '数量',
    fee_amount         DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '链上手续费',
    confirmation_count INT           NOT NULL DEFAULT 0 COMMENT '确认数',
    status             VARCHAR(32)   NOT NULL COMMENT '状态：DETECTED/CONFIRMED/FAILED/REORGED',
    created_at         DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at         DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_chain_tx_event (chain_id, tx_hash, event_index),
    KEY idx_block (chain_id, block_number)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '链上交易原始记录';

CREATE TABLE blockchain_event (
    id                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '链上事件主键',
    chain_id            VARCHAR(32)  NOT NULL COMMENT '链 ID',
    tx_hash             VARCHAR(128) NOT NULL COMMENT '交易哈希',
    event_index         INT          NOT NULL COMMENT '事件序号',
    event_type          VARCHAR(32)  NOT NULL COMMENT '事件类型：NATIVE_TRANSFER/TOKEN_TRANSFER/CONTRACT_EVENT',
    asset_id            BIGINT       NOT NULL COMMENT '资产 ID',
    from_address        VARCHAR(128) DEFAULT NULL COMMENT '付款地址',
    to_address          VARCHAR(128) DEFAULT NULL COMMENT '收款地址',
    amount              DECIMAL(36,18) NOT NULL COMMENT '数量',
    block_number        BIGINT       DEFAULT NULL COMMENT '区块高度',
    confirmation_status VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT '确认状态',
    created_at          DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_chain_event (chain_id, tx_hash, event_index),
    KEY idx_to_address (to_address)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '链上标准化事件，唯一键含 event_index';

CREATE TABLE deposit_order (
    id                 BIGINT        NOT NULL AUTO_INCREMENT COMMENT '充值订单主键',
    deposit_no         VARCHAR(64)   NOT NULL COMMENT '充值单号',
    user_id            BIGINT        NOT NULL COMMENT '用户 ID',
    account_id         BIGINT        NOT NULL COMMENT '入账账户 ID',
    asset_id           BIGINT        NOT NULL COMMENT '资产 ID',
    wallet_address_id  BIGINT        DEFAULT NULL COMMENT '充值地址 ID',
    chain_id           VARCHAR(32)   NOT NULL COMMENT '链 ID',
    tx_hash            VARCHAR(128)  DEFAULT NULL COMMENT '交易哈希',
    event_index        INT           NOT NULL DEFAULT 0 COMMENT '事件序号',
    amount             DECIMAL(36,18) NOT NULL COMMENT '充值数量',
    confirmation_count INT           NOT NULL DEFAULT 0 COMMENT '确认数',
    status             VARCHAR(32)   NOT NULL COMMENT '状态：DETECTED/CONFIRMING/CONFIRMED/CREDITED/FAILED',
    created_at         DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at         DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_deposit_no (deposit_no),
    UNIQUE KEY uk_chain_tx_event (chain_id, tx_hash, event_index)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '链上充值订单';

CREATE TABLE withdrawal_order (
    id               BIGINT        NOT NULL AUTO_INCREMENT COMMENT '提现订单主键',
    withdrawal_no    VARCHAR(64)   NOT NULL COMMENT '提现单号',
    user_id          BIGINT        NOT NULL COMMENT '用户 ID',
    account_id       BIGINT        NOT NULL COMMENT '扣款账户 ID',
    asset_id         BIGINT        NOT NULL COMMENT '资产 ID',
    chain_id         VARCHAR(32)   NOT NULL COMMENT '链 ID',
    to_address       VARCHAR(128)  NOT NULL COMMENT '目标地址',
    amount           DECIMAL(36,18) NOT NULL COMMENT '提现数量',
    fee_amount       DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '网络手续费',
    hold_no          VARCHAR(64)   DEFAULT NULL COMMENT '冻结单号',
    tx_hash          VARCHAR(128)  DEFAULT NULL COMMENT '链上交易哈希',
    signing_request_id VARCHAR(64) DEFAULT NULL COMMENT '签名请求 ID',
    status           VARCHAR(32)   NOT NULL COMMENT '状态：CREATED/APPROVING/FROZEN/SIGNING/BROADCASTED/CONFIRMED/FAILED',
    created_at       DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at       DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_withdrawal_no (withdrawal_no),
    UNIQUE KEY uk_withdrawal_signing (withdrawal_no, signing_request_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '链上提现订单';

CREATE TABLE liquidity_provider (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '流动性提供商主键',
    provider_code VARCHAR(64)  NOT NULL COMMENT '提供商编码',
    provider_name VARCHAR(128) NOT NULL COMMENT '名称',
    mode          VARCHAR(32)  NOT NULL COMMENT '模式：PRINCIPAL/EXTERNAL',
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态',
    created_at    DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at    DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_provider_code (provider_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '做市商/流动性提供商';

CREATE TABLE exchange_quote (
    id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '报价主键',
    quote_no      VARCHAR(64)   NOT NULL COMMENT '报价单号',
    user_id       BIGINT        NOT NULL COMMENT '用户 ID',
    from_asset_id BIGINT        NOT NULL COMMENT '卖出资产 ID',
    to_asset_id   BIGINT        NOT NULL COMMENT '买入资产 ID',
    mode          VARCHAR(32)   NOT NULL COMMENT '模式：PRINCIPAL/EXTERNAL',
    rate          DECIMAL(36,18) NOT NULL COMMENT '汇率',
    from_amount   DECIMAL(36,18) NOT NULL COMMENT '卖出数量',
    to_amount     DECIMAL(36,18) NOT NULL COMMENT '买入数量',
    fee_amount    DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '手续费',
    status        VARCHAR(32)   NOT NULL COMMENT '状态：ACTIVE/EXPIRED/CONSUMED',
    expires_at    DATETIME(3)   DEFAULT NULL COMMENT '报价过期时间',
    created_at    DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_quote_no (quote_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '兑换报价';

CREATE TABLE exchange_order (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '兑换订单主键',
    order_no       VARCHAR(64)   NOT NULL COMMENT '兑换订单号',
    quote_no       VARCHAR(64)   NOT NULL COMMENT '报价单号',
    user_id        BIGINT        NOT NULL COMMENT '用户 ID',
    account_id     BIGINT        NOT NULL COMMENT '账户 ID',
    from_asset_id  BIGINT        NOT NULL COMMENT '卖出资产 ID',
    to_asset_id    BIGINT        NOT NULL COMMENT '买入资产 ID',
    from_amount    DECIMAL(36,18) NOT NULL COMMENT '卖出数量',
    to_amount      DECIMAL(36,18) NOT NULL COMMENT '买入数量',
    status         VARCHAR(32)   NOT NULL COMMENT '状态：CREATED/HOLDING/PROCESSING/SUCCEEDED/FAILED',
    hold_no        VARCHAR(64)   DEFAULT NULL COMMENT '卖出资产冻结单号',
    execution_id   VARCHAR(128)  DEFAULT NULL COMMENT '外部成交 ID',
    ledger_status  VARCHAR(32)   NOT NULL DEFAULT 'NOT_POSTED' COMMENT '账务状态',
    idempotency_key VARCHAR(128) NOT NULL COMMENT '幂等键',
    created_at     DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at     DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    UNIQUE KEY uk_exchange_idempotency (idempotency_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '兑换订单，USD 与 USDC 需分别平衡';

CREATE TABLE exchange_execution (
    id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '成交主键',
    execution_no  VARCHAR(64)   NOT NULL COMMENT '成交编号',
    order_no      VARCHAR(64)   NOT NULL COMMENT '兑换订单号',
    provider_id   BIGINT        DEFAULT NULL COMMENT '流动性提供商 ID',
    execution_id  VARCHAR(128)  NOT NULL COMMENT '外部成交 ID',
    executed_rate DECIMAL(36,18) NOT NULL COMMENT '成交汇率',
    from_amount   DECIMAL(36,18) NOT NULL COMMENT '卖出数量',
    to_amount     DECIMAL(36,18) NOT NULL COMMENT '买入数量',
    status        VARCHAR(32)   NOT NULL COMMENT '状态',
    executed_at   DATETIME(3)   DEFAULT NULL COMMENT '成交时间',
    created_at    DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_execution_no (execution_no),
    UNIQUE KEY uk_provider_execution (provider_id, execution_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '外部成交记录';
