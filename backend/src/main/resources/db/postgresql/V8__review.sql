-- Add review workflow fields; unassigned tasks keep review_status NULL.
ALTER TABLE tasks ADD COLUMN reviewer_id BIGINT;
ALTER TABLE tasks ADD COLUMN reviewer_name VARCHAR(128);
ALTER TABLE tasks ADD COLUMN review_status VARCHAR(32);
ALTER TABLE tasks ADD COLUMN reviewed_at TIMESTAMP;
ALTER TABLE tasks ADD COLUMN reject_reason VARCHAR(1024);
ALTER TABLE tasks ADD COLUMN rejected_at TIMESTAMP;
ALTER TABLE tasks ADD COLUMN rejected_import_job_id BIGINT;
ALTER TABLE tasks ADD COLUMN submitter_id BIGINT;
ALTER TABLE tasks ADD COLUMN review_precheck_job_id BIGINT;
ALTER TABLE tasks ADD COLUMN review_import_job_id BIGINT;
