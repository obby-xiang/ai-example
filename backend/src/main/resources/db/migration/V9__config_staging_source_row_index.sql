-- Precheck-time staging records the 1-based source Excel row number (header row = 1).
ALTER TABLE config_staging_rows ADD COLUMN source_row_index INT;
