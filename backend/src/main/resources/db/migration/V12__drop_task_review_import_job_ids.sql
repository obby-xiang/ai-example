-- 预检静默消费暂存后不再绑定 IMPORT 作业；删除旧复核导入作业绑定列。
ALTER TABLE tasks DROP COLUMN rejected_import_job_id;
ALTER TABLE tasks DROP COLUMN review_import_job_id;
