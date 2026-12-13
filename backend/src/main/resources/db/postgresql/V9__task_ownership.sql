-- B5a：任务业务所有权。历史无 owner 行保持 NULL，读取 fail-closed；新写入必须写当前身份。
ALTER TABLE tasks ADD COLUMN tenant_id BIGINT;
ALTER TABLE tasks ADD COLUMN user_id BIGINT;

ALTER TABLE tasks DROP CONSTRAINT IF EXISTS uq_tasks_ai_create_run;
ALTER TABLE tasks DROP CONSTRAINT IF EXISTS uq_tasks_ai_create_key;

ALTER TABLE tasks ADD CONSTRAINT uq_tasks_ai_create_run
    UNIQUE (tenant_id, user_id, ai_create_run);
ALTER TABLE tasks ADD CONSTRAINT uq_tasks_ai_create_key
    UNIQUE (tenant_id, user_id, ai_create_key);
