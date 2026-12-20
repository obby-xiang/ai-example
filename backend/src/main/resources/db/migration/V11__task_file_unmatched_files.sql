-- ZIP upload response facts retained for same-target replay.
ALTER TABLE task_files ADD COLUMN unmatched_files_json CLOB;
