-- Current definition levels are GLOBAL/COUNTRY/TAX_UNIT; this additive migration stores catalog metadata only.
ALTER TABLE config_definitions
    ADD COLUMN deps VARCHAR(64);
ALTER TABLE config_definitions
    ADD COLUMN keyword VARCHAR(512);
