-- =====================================================================
-- V1 身份、组织与账户资金（Identity / Organization / Account & Funds）
-- =====================================================================

CREATE TABLE legal_entity (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '法律实体主键',
    entity_code     VARCHAR(64)  NOT NULL COMMENT '法律实体编码，账务维度使用',
    entity_name     VARCHAR(128) NOT NULL COMMENT '法律实体名称',
    jurisdiction    VARCHAR(32)  NOT NULL COMMENT '注册/监管辖区，如 US、EU、GB',
    base_currency   VARCHAR(16)  NOT NULL COMMENT '记账本位币',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE/INACTIVE',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_entity_code (entity_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '法律实体表，客户资金与账务按法律实体隔离';

CREATE TABLE app_user (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户主键',
    user_no         VARCHAR(64)  NOT NULL COMMENT '用户业务编号',
    email           VARCHAR(128) DEFAULT NULL COMMENT '邮箱',
    phone           VARCHAR(32)  DEFAULT NULL COMMENT '手机号',
    kyc_status      VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT 'KYC 状态：PENDING/VERIFIED/REJECTED',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '用户状态：ACTIVE/FROZEN/CLOSED',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_no (user_no),
    KEY idx_email (email)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '个人用户表';

CREATE TABLE organization (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '企业主键',
    org_no          VARCHAR(64)  NOT NULL COMMENT '企业业务编号',
    org_name        VARCHAR(128) NOT NULL COMMENT '企业名称',
    legal_entity_id BIGINT       NOT NULL COMMENT '归属法律实体 ID',
    kyb_status      VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT 'KYB 状态',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '企业状态',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_org_no (org_no),
    KEY idx_legal_entity (legal_entity_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '企业客户表';

CREATE TABLE organization_member (
    id              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '成员主键',
    org_id          BIGINT      NOT NULL COMMENT '企业 ID',
    user_id         BIGINT      NOT NULL COMMENT '用户 ID',
    member_role     VARCHAR(32) NOT NULL COMMENT '成员角色：OWNER/ADMIN/EMPLOYEE',
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '成员状态',
    created_at      DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3) NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_org_user (org_id, user_id),
    KEY idx_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '企业成员关系表';

CREATE TABLE asset_master (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '资产主键',
    asset_code      VARCHAR(32)  NOT NULL COMMENT '资产代码：USD/EUR/GBP/BTC/ETH/USDT/USDC 等',
    asset_name      VARCHAR(64)  NOT NULL COMMENT '资产名称',
    asset_type      VARCHAR(16)  NOT NULL COMMENT '资产类型：FIAT/CRYPTO',
    network         VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '区块链网络，法币为空字符串',
    contract_address VARCHAR(128) DEFAULT NULL COMMENT '合约地址，原生资产为空',
    decimals        INT          NOT NULL COMMENT '最小单位精度',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '资产状态',
    created_at      DATETIME(3)  NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)  NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_asset_code_network (asset_code, network)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '资产主数据，资产与网络是两个维度';

CREATE TABLE account (
    id              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '账户主键',
    account_no      VARCHAR(64) NOT NULL COMMENT '账户业务编号',
    holder_type     VARCHAR(32) NOT NULL COMMENT '账户主体类型：USER/ORGANIZATION',
    holder_id       BIGINT      NOT NULL COMMENT '主体 ID',
    account_type    VARCHAR(32) NOT NULL COMMENT '账户类型：FUNDING/PAYMENT/CARD/TRADING/INVESTMENT/MT5/CORPORATE',
    legal_entity_id BIGINT      NOT NULL COMMENT '归属法律实体 ID',
    account_group_id BIGINT     DEFAULT NULL COMMENT '账户组 ID',
    status          VARCHAR(32) NOT NULL COMMENT '账户状态：ACTIVE/FROZEN/RESTRICTED/CLOSED/PENDING_REVIEW',
    version         BIGINT      NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    created_at      DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3) NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_no (account_no),
    KEY idx_holder (holder_type, holder_id),
    KEY idx_account_group (account_group_id),
    KEY idx_legal_entity (legal_entity_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '统一账户主表，账户不直接等于账务科目';

CREATE TABLE account_asset (
    id              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '账户资产主键',
    account_id      BIGINT      NOT NULL COMMENT '账户 ID',
    asset_id        BIGINT      NOT NULL COMMENT '资产 ID',
    status          VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' COMMENT '资产状态：ACTIVE/DISABLED',
    created_at      DATETIME(3) NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3) NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_asset (account_id, asset_id),
    KEY idx_asset (asset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '账户资产表，一个账户可持有多个币种/链上资产';

CREATE TABLE account_balance (
    id                  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '余额主键',
    account_id          BIGINT        NOT NULL COMMENT '账户 ID',
    asset_id            BIGINT        NOT NULL COMMENT '资产 ID',
    total_balance       DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '总余额',
    available_balance   DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '可用余额',
    frozen_balance      DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '冻结余额',
    pending_in_balance  DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '在途入金，不计入可用余额',
    pending_out_balance DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '在途出金，不等于冻结余额',
    version             BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    updated_at          DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_asset (account_id, asset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '账户余额投影，必须满足 Total = Available + Frozen';

CREATE TABLE account_hold (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '冻结主键',
    hold_no         VARCHAR(64)   NOT NULL COMMENT '冻结业务编号',
    account_id      BIGINT        NOT NULL COMMENT '账户 ID',
    asset_id        BIGINT        NOT NULL COMMENT '资产 ID',
    business_type   VARCHAR(32)   NOT NULL COMMENT '业务类型：PAYMENT_WITHDRAWAL/CARD_AUTHORIZATION 等',
    business_no     VARCHAR(64)   NOT NULL COMMENT '业务编号',
    hold_amount     DECIMAL(36,18) NOT NULL COMMENT '原始冻结金额',
    consumed_amount DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '已消耗（扣款）金额',
    released_amount DECIMAL(36,18) NOT NULL DEFAULT 0 COMMENT '已释放金额',
    status          VARCHAR(32)   NOT NULL COMMENT '状态：ACTIVE/PARTIALLY_CONSUMED/CONSUMED/PARTIALLY_RELEASED/RELEASED/EXPIRED',
    version         BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    expired_at      DATETIME(3)   DEFAULT NULL COMMENT '冻结过期时间，不等于自动释放时间',
    created_at      DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_hold_no (hold_no),
    UNIQUE KEY uk_business_hold (business_type, business_no),
    KEY idx_account (account_id, asset_id),
    KEY idx_status_expiry (status, expired_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '资金冻结表，剩余冻结 = 冻结 - 已消耗 - 已释放';

CREATE TABLE funds_operation (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '资金操作主键',
    operation_no    VARCHAR(64)   NOT NULL COMMENT '资金操作编号',
    idempotency_key VARCHAR(128)  NOT NULL COMMENT '幂等键，数据库唯一约束兜底',
    business_type   VARCHAR(32)   NOT NULL COMMENT '业务类型',
    business_no     VARCHAR(64)   NOT NULL COMMENT '业务编号',
    operation_type  VARCHAR(32)   NOT NULL COMMENT '操作类型：HOLD/RELEASE/COMMIT/CREDIT/DEBIT/TRANSFER/ADJUSTMENT',
    account_id      BIGINT        NOT NULL COMMENT '账户 ID',
    asset_id        BIGINT        NOT NULL COMMENT '资产 ID',
    amount          DECIMAL(36,18) NOT NULL COMMENT '操作金额',
    status          VARCHAR(32)   NOT NULL COMMENT '状态：CREATED/PROCESSING/SUCCESS/FAILED/COMPLETED/REVERSED',
    error_code      VARCHAR(64)   DEFAULT NULL COMMENT '错误码',
    created_at      DATETIME(3)   NOT NULL COMMENT '创建时间（UTC）',
    updated_at      DATETIME(3)   NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_operation_no (operation_no),
    UNIQUE KEY uk_idempotency (idempotency_key),
    KEY idx_business (business_type, business_no),
    KEY idx_account (account_id, asset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '资金操作记录，所有资金变更的统一审计入口';
