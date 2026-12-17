ALTER TABLE rl_import
    ADD COLUMN file_name varchar(255),
    ADD COLUMN file_key varchar(255),
    ADD CONSTRAINT rl_import_file_chk CHECK (
        file_key IS NULL OR (status = 'SUCCESS' AND btrim(file_key) <> '' AND file_name IS NOT NULL AND btrim(file_name) <> '')
    );
