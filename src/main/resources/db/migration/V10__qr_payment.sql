-- =====================================================================
-- V10: 稳定币扫码支付（USDT / USDC）
-- 业务定位：用户用平台内稳定币可用余额扫描商户收款码完成支付，
--           平台内部记账 借 2001 用户可用负债 / 贷 2002 商户待结算负债，
--           不产生链上交易，不影响 1002 链上钱包资产与 CHAIN 对账。
-- =====================================================================

CREATE TABLE qr_payment_order (
    id                    BIGINT         NOT NULL AUTO_INCREMENT COMMENT '扫码支付单主键（自增）',
    qr_no                 VARCHAR(64)    NOT NULL COMMENT '收款码/扫码支付单号（对外展示与账务业务号）',
    legal_entity          VARCHAR(32)    NOT NULL COMMENT '法律实体编码，如 US_ENTITY',
    merchant_id           BIGINT         DEFAULT NULL COMMENT '商户 ID（Mock，无商户主数据时为空）',
    merchant_name         VARCHAR(256)   NOT NULL COMMENT '商户名称，展示在收款码上',
    asset_id              BIGINT         NOT NULL COMMENT '支付资产 ID，仅支持稳定币 USDT/USDC',
    currency              VARCHAR(16)    NOT NULL COMMENT '支付币种代码（冗余资产 asset_code，便于对账）',
    network               VARCHAR(32)    NOT NULL DEFAULT '' COMMENT '资产网络（冗余资产 network，便于对账）',
    amount                DECIMAL(36, 18) NOT NULL COMMENT '应付金额，按 currency 计量',
    status                VARCHAR(16)    NOT NULL COMMENT '状态：CREATED 待支付 / PAID 已支付 / EXPIRED 已过期',
    payer_account_id      BIGINT         DEFAULT NULL COMMENT '付款账户 ID，支付成功后回填',
    ledger_transaction_no VARCHAR(64)    DEFAULT NULL COMMENT '支付成功后的账务交易编号，便于追溯',
    idempotency_key       VARCHAR(128)   NOT NULL COMMENT '创建收款码的幂等键',
    version               INT            NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    paid_at               DATETIME(3)    DEFAULT NULL COMMENT '支付完成时间',
    created_at            DATETIME(3)    NOT NULL COMMENT '创建时间（UTC）',
    updated_at            DATETIME(3)    NOT NULL COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_qr_no (qr_no),
    UNIQUE KEY uk_idempotency (legal_entity, idempotency_key),
    KEY idx_merchant_status (merchant_id, status),
    KEY idx_asset_status (asset_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '稳定币扫码支付单：平台内余额支付，不产生链上交易';
