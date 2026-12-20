-- Per-round PRECHECK temporary reference value index (PostgreSQL).
CREATE TABLE precheck_reference_values (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_id        BIGINT       NOT NULL,
    task_id       BIGINT       NOT NULL,
    source_type   VARCHAR(16)  NOT NULL,
    source_row_id BIGINT       NOT NULL,
    def_code      VARCHAR(64)  NOT NULL,
    field_code    VARCHAR(64)  NOT NULL,
    field_value   TEXT         NOT NULL,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_precheck_reference_value UNIQUE (job_id, source_type, source_row_id, field_code)
);
CREATE INDEX idx_precheck_ref_lookup ON precheck_reference_values(job_id, def_code, field_code);
CREATE INDEX idx_precheck_ref_task ON precheck_reference_values(task_id);
ALTER TABLE precheck_reference_values ADD CONSTRAINT fk_precheck_ref_job
    FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE;
ALTER TABLE precheck_reference_values ADD CONSTRAINT fk_precheck_ref_task
    FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE;
