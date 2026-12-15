-- 模型配置按租户隔离：provider/model/setting/audit 全部带租户边界。
-- 不迁移旧的无租户全局配置；旧行直接清理，避免留下跨租户共享数据。
ALTER TABLE ai_model DROP CONSTRAINT uq_ai_model_provider_model;
ALTER TABLE ai_provider DROP CONSTRAINT uq_ai_provider_code;

DELETE FROM ai_model;
DELETE FROM ai_provider;
DELETE FROM ai_config_audit;

DROP TABLE ai_setting;
CREATE TABLE ai_setting (
    tenant_id   BIGINT       NOT NULL,
    setting_key VARCHAR(64)  NOT NULL,
    value_json  VARCHAR(2048),
    updated_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, setting_key)
);

ALTER TABLE ai_provider ADD COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE ai_model ADD COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE ai_config_audit ADD COLUMN tenant_id BIGINT NOT NULL;

ALTER TABLE ai_provider ADD CONSTRAINT uq_ai_provider_code UNIQUE (tenant_id, code);
ALTER TABLE ai_model ADD CONSTRAINT uq_ai_model_provider_model UNIQUE (tenant_id, provider_id, model_id);
